package scholarchain.storage.vectors

import scala.collection.mutable.ArrayBuffer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.VectorLoadSettings
import scholarchain.core.modelcall.{DeterministicTextEmbedder, ModelCallError, TextEmbedder}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{AttrValue, RetryPolicy}
import scholarchain.storage.neptune.NeptuneFixtures
import scholarchain.storage.s3.{ObjectRef, SummaryTextCheck}
import scholarchain.storage.vectors.VectorFixtures.*

/** The embedding work queue inside the vector load path (Phase 8, D-04), and the retry counts the
  * load puts into the RunLedger. The accepted semantics (D-03, D-39, D-40) are pinned by
  * `S3VectorsRunLoaderSpec`, which runs through the same queue; these tests add what the queue and
  * the ledger are for.
  */
class EmbeddingQueueLoadSpec extends AnyFunSuite:

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  /** A queue that remembers what was sent to it, and otherwise behaves as the in-process one. */
  private final class Recording(val inner: InMemoryEmbeddingWorkQueue =
    InMemoryEmbeddingWorkQueue.inProcess())
      extends EmbeddingWorkQueue:
    val sentItems: ArrayBuffer[EmbeddingWorkItem] = ArrayBuffer.empty
    def config: QueueConfig = inner.config
    def enqueue(items: Vector[EmbeddingWorkItem]) =
      sentItems ++= items
      inner.enqueue(items)
    def receive(max: Int) = inner.receive(max)
    def ack(r: ReceiptHandle) = inner.ack(r)
    def release(r: ReceiptHandle) = inner.release(r)
    def changeLease(r: ReceiptHandle, t: java.time.Duration) = inner.changeLease(r, t)
    def depth = inner.depth
    def deadLetters(max: Int) = inner.deadLetters(max)

  private def loader(
      d: Deployment,
      v: VectorRun,
      embedder: TextEmbedder = null,
      queue: () => EmbeddingWorkQueue = () => InMemoryEmbeddingWorkQueue.inProcess(),
      texts: SummaryTextCheck = null,
      maxRejects: Int = 0
  ): S3VectorsRunLoader =
    new S3VectorsRunLoader(
      v.run.store,
      v.source,
      d.l,
      d.admin,
      d.vectors,
      if embedder == null then d.embedder else embedder,
      d.dynamo,
      d.ledgerLayout,
      d.ledger,
      if texts == null then assumeTexts(d.l) else texts,
      RetryPolicy.NoWait,
      settings = VectorLoadSettings(maxRejects),
      workQueue = queue
    )

  private def idOf(v: VectorRun, documentType: String): String =
    v.rows.find(_.value("documentType").str == documentType).get("summaryId").str

  // ------------------------------------------------------------------ the queue in the load

  test("first load: one work message per record, references only, all acknowledged") {
    val d = new Deployment
    val v = vectorRun()
    val q = new Recording
    val r = ok(loader(d, v, queue = () => q).load(v.run.outputRoot).result)
    assert(q.sentItems.size == 5 && q.inner.sent == 5 && q.inner.acks == 5)
    assert(ok(q.depth) == QueueDepth(0, 0, 0))
    assert(r.embedCalls == 5 && d.embedder.calls == 5 && r.queueRedeliveries == 0)
    assert(r.queueDeadLettered == 0 && r.retries == 0)
    q.sentItems.foreach { i =>
      assert(i.runId == v.run.runId && i.model == Model)
      assert(i.textRef == ObjectRef("sc-test-text", s"summaries/${i.summaryId}.txt"))
      assert(i.messageBytes <= QueueLimits.Default.maxMessageBytes)
      Docs.foreach(doc => assert(!i.body.contains(doc.text), "the text is never in a message"))
    }
    assert(q.sentItems.map(_.summaryId).toSet == v.rows.map(_("summaryId").str).toSet)
  }

  test("an unchanged rerun enqueues nothing, and a new run with the same text enqueues nothing") {
    val d = new Deployment
    val v = vectorRun()
    ok(loader(d, v).load(v.run.outputRoot).result)
    val q = new Recording
    val again = ok(loader(d, v, queue = () => q).load(v.run.outputRoot).result)
    assert(q.sentItems.isEmpty && again.embedCalls == 0 && again.putCalls == 0)
    val v2 = vectorRun(attempt = 2)
    val q2 = new Recording
    val r2 = ok(loader(d, v2, queue = () => q2).load(v2.run.outputRoot).result)
    assert(q2.sentItems.isEmpty && r2.embedCalls == 0 && r2.counts.metadataRewritten == 5)
  }

  test("the work key carries the model: a load with another model sends its own fingerprint") {
    val m2 = modelOf(Model.modelId, "v2", Model.dimension)
    val d2 = new Deployment(model = m2)
    val v2 = vectorRun()
    val q = new Recording
    ok(loader(d2, v2, queue = () => q).load(v2.run.outputRoot).result)
    assert(q.sentItems.size == 5 && q.sentItems.forall(_.model == m2))
    assert(q.sentItems.forall(i => i.workKey == s"${i.summaryId}|${m2.fingerprint}"))
  }

  test("a refusal before the first put enqueues nothing and calls no embedder") {
    val d = new Deployment
    val v = vectorRun(status = "FAILED")
    val q = new Recording
    err(loader(d, v, queue = () => q).load(v.run.outputRoot).result)
    assert(q.sentItems.isEmpty && d.embedder.calls == 0 && d.vectors.putCalls == 0)
    // a text object that cannot be named refuses the load in the decide step, before any embedding
    val v2 = vectorRun()
    val noRef = new SummaryTextCheck:
      def environment = d.l.environment
      def runScope = d.l.runScope
      def verify(summaryId: String, textHash: String) = Right(())
      def textRef(summaryId: String) = Left(StorageError.InvalidArgument("no text layout"))
    val q2 = new Recording
    val e = err(loader(d, v2, queue = () => q2, texts = noRef).load(v2.run.outputRoot).result)
    assert(e.message.contains("no text layout"))
    assert(q2.sentItems.isEmpty && d.embedder.calls == 0 && d.vectors.putCalls == 0)
  }

  test("a queue too small for one put batch refuses the load before any work") {
    val d = new Deployment
    val v = vectorRun()
    val small = () => new InMemoryEmbeddingWorkQueue(QueueFixtures.config(maxDepth = 10))
    val e = err(loader(d, v, queue = small).load(v.run.outputRoot).result)
    assert(e.isInstanceOf[StorageError.InvalidArgument] && e.message.contains("put batch"))
    assert(d.embedder.calls == 0 && d.vectors.putCalls == 0 && d.vectors.listCalls == 0)
  }

  test("a message that dies on the dead-letter side is a rejected vector, counted in the ledger") {
    val d = new Deployment
    val v = vectorRun()
    val poison = Docs.last.text
    val throwing = QueueFixtures.throwingOn(new DeterministicTextEmbedder(Model), poison)
    // tolerance 0: the load fails after its writes, the pointer is held, the ledger says why
    val a = loader(d, v, embedder = throwing).load(v.run.outputRoot)
    assert(err(a.result).isInstanceOf[StorageError.IntegrityFailure])
    assert(a.rejections.size == 1 && a.rejections.head.stage == RejectStage.Embed)
    assert(a.rejections.head.code == "DeadLettered")
    assert(a.rejections.head.key.contains(idOf(v, "topic")))
    assert(d.pointers.current() == Right(None), "the pointer did not move")
    val failed = ok(d.ledger.get(v.run.runId)).get
    assert(failed.status == VectorLoadRecord.Failed && failed.queueRedeliveries == 2)
    assert(ok(d.ledger.latestAttempt).get.queueRedeliveries == 2)
    // tolerance 1: it advances, with the reject in the report and the ledger
    val d2 = new Deployment
    val b = ok(loader(d2, v, embedder = throwing, maxRejects = 1).load(v.run.outputRoot).result)
    assert(b.rejectedTotal == 1 && b.queueDeadLettered == 1 && b.queueRedeliveries == 2)
    assert(b.counts.created == 4)
    val loaded = ok(d2.ledger.get(v.run.runId)).get
    assert(loaded.status == VectorLoadRecord.Loaded && loaded.queueRedeliveries == 2)
    assert(loaded.rejectedVectors == 1)
  }

  // ------------------------------------------------------------------ retry counts in the ledger

  test("a completed load records its retries in the run record and the last attempt") {
    val d = new Deployment
    val v = vectorRun()
    d.embedder.failNext(2)
    val r = ok(loader(d, v).load(v.run.outputRoot).result)
    assert(r.retries == 2)
    val rec = ok(d.ledger.get(v.run.runId)).get
    assert(rec.status == VectorLoadRecord.Loaded && rec.retries == 2 && rec.queueRedeliveries == 0)
    val last = ok(d.ledger.latestAttempt).get
    assert(last.outcome == VectorLoadRecord.Loaded && last.retries == 2)
    assert(last.queueRedeliveries == 0)
  }

  test("a failed load records the retries it made before it failed") {
    val d = new Deployment
    val v = vectorRun()
    // the topic index is written last: the first four batches are put before this text is reached
    d.embedder.rejectText(Docs.last.text, ModelCallError.Transient("throttled for good"))
    val a = loader(d, v).load(v.run.outputRoot)
    assert(err(a.result).isInstanceOf[StorageError.Transient])
    val rec = ok(d.ledger.get(v.run.runId)).get
    assert(rec.status == VectorLoadRecord.Failed)
    assert(rec.retries == 3, "four tries in all, three of them retries")
    assert(ok(d.ledger.latestAttempt).get.retries == 3)
  }

  test("the ledger reads retries strictly: v3 only, both attributes, whole non-negative numbers") {
    val d = new Deployment
    val v = vectorRun()
    d.embedder.failNext(1)
    ok(loader(d, v).load(v.run.outputRoot).result)
    val rec = ok(d.ledger.get(v.run.runId)).get
    assert(VectorLoadRecord.Version == "dynamodb-vector-load-status-v3")
    assert(VectorLastAttempt.Version == "dynamodb-vector-last-attempt-v3")
    assert(VectorLoadRecord.fromItem(rec.toItem) == Right(rec))
    def bad(item: scholarchain.storage.dynamodb.DynamoItem) = VectorLoadRecord.fromItem(item).isLeft
    val attrs = rec.toItem.attributes
    assert(bad(scholarchain.storage.dynamodb.DynamoItem(attrs - "retries")))
    assert(bad(scholarchain.storage.dynamodb.DynamoItem(attrs - "queueRedeliveries")))
    assert(bad(scholarchain.storage.dynamodb.DynamoItem(attrs.updated(
      "retries",
      AttrValue.n(-1L)
    ))))
    assert(bad(scholarchain.storage.dynamodb.DynamoItem(attrs.updated(
      "retries",
      AttrValue.S("2")
    ))))
    assert(bad(scholarchain.storage.dynamodb.DynamoItem(attrs.updated(
      "recordVersion",
      AttrValue.S("dynamodb-vector-load-status-v2")
    ))))
    val last = ok(d.ledger.latestAttempt).get
    assert(VectorLastAttempt.fromItem(last.toItem) == Right(last))
    val la = last.toItem.attributes
    assert(
      VectorLastAttempt.fromItem(scholarchain.storage.dynamodb.DynamoItem(la - "retries")).isLeft
    )
    assert(VectorLastAttempt.fromItem(
      scholarchain.storage.dynamodb.DynamoItem(la - "queueRedeliveries")
    ).isLeft)
    assert(VectorLastAttempt.fromItem(scholarchain.storage.dynamodb.DynamoItem(la.updated(
      "recordVersion",
      AttrValue.S("dynamodb-vector-last-attempt-v2")
    ))).isLeft)
  }

  test("an unchanged rerun with retries makes no ledger write (idempotent)") {
    val d = new Deployment
    val v = vectorRun()
    ok(loader(d, v).load(v.run.outputRoot).result)
    val writes = d.dynamo.writeCount
    d.vectors.injectListFaults(2) // a rerun that has to retry its inventory
    val again = ok(loader(d, v).load(v.run.outputRoot).result)
    assert(again.retries >= 2 && again.putCalls == 0)
    assert(d.dynamo.writeCount == writes)
  }

  // ------------------------------------------------------------------ topic IDs in the metadata and the filter

  private val W2 = NeptuneFixtures.W2
  private def t(n: Int) = s"openalex:T$n"
  private val PaperTwo = Doc("paper", W2, None, "Paper two text.", Vector(W2, t(10001), t(10002)))
  private val ProfileTwo = Doc(
    "researcher-profile",
    NeptuneFixtures.R2,
    Some(Window),
    "Researcher two profile text.",
    Vector(NeptuneFixtures.R2, t(10002), t(10003))
  )
  private val ManyTopics = Doc(
    "paper",
    "dblp:journals/sc/Gamma13",
    None,
    "Paper with twenty topics.",
    (1 to 20).toVector.map(i => t(20000 + i))
  )

  private def topicRun: VectorRun =
    vectorRun(edit =
      run => rows => rows ++ Vector(PaperTwo, ProfileTwo, ManyTopics).map(row(_, run.runId))
    )

  private def idOfDoc(v: VectorRun, d: Doc): String =
    v.rows.find(r => r("entityId").str == d.entityId).get("summaryId").str

  private def ask(
      d: Deployment,
      port: VectorQueryPort,
      documentType: String,
      topics: Vector[String]
  ) =
    port.query(
      VectorQuery(
        documentType,
        d.vectorOf("any question"),
        d.model,
        20,
        topicIds = topics
      )
    )

  test("the load writes topicIds (and the truncation flag) into the filterable metadata") {
    val d = new Deployment
    val v = topicRun
    ok(loader(d, v).load(v.run.outputRoot).result)
    def stored(doc: Doc) =
      val t = ok(VectorIndexType.forDocumentType(doc.documentType))
      VectorMetadata.fromJson(
        d.vectors.stored(d.l.indexRef(t), idOfDoc(v, doc)).get.metadata.asInstanceOf[ujson.Obj]
      ).toOption.get
    assert(stored(PaperTwo).topicIds == Vector(
      t(10001),
      t(10002)
    ) && !stored(PaperTwo).topicIdsTruncated)
    assert(stored(ProfileTwo).topicIds == Vector(t(10002), t(10003)))
    assert(stored(Docs.last).topicIds == Vector(NeptuneFixtures.Topic1))
    val many = stored(ManyTopics)
    assert(many.topicIds.size == 16 && many.topicIdsTruncated && many.evidenceIds.size == 20)
    assert(stored(Docs.head).topicIds.isEmpty)
  }

  test("a topic filter is a typed any-of: the hits cite at least one of the asked topics") {
    val d = new Deployment
    val v = topicRun
    ok(loader(d, v).load(v.run.outputRoot).result)
    val port = ok(d.open())
    def keys(documentType: String, topics: Vector[String]) =
      ok(ask(d, port, documentType, topics)).hits.map(_.key).toSet
    val paperTwo = idOfDoc(v, PaperTwo)
    assert(keys("paper", Vector(t(10001))) == Set(paperTwo))
    assert(keys("paper", Vector(t(10002))) == Set(paperTwo))
    assert(keys("paper", Vector(t(10001), t(10002))) == Set(paperTwo), "any-of: one hit, once")
    assert(keys("paper", Vector(t(10001), t(20001))) == Set(paperTwo, idOfDoc(v, ManyTopics)))
    assert(keys("paper", Vector(t(99999))).isEmpty)
    assert(keys("paper", Vector.empty).size == 3, "no topic filter: every paper of the run")
    assert(keys("researcher-profile", Vector(t(10003))) == Set(idOfDoc(v, ProfileTwo)))
    assert(keys("topic", Vector(NeptuneFixtures.Topic1)) == Set(idOf(v, "topic")))
    // a cut list matches on the IDs it kept, and says so
    val cut = ok(ask(d, port, "paper", Vector(t(20016)))).hits
    assert(cut.map(_.key) == Vector(idOfDoc(v, ManyTopics)) && cut.head.metadata.topicIdsTruncated)
    assert(keys("paper", Vector(t(20017))).isEmpty, "the 17th topic is only in the evidence")
    assert(ok(ask(d, port, "paper", Vector(t(10001)))).dropped.total == 0)
  }

  test(
    "the rendered filter keeps the allowlist: one $eq per topic under an $or, one constraint each"
  ) {
    val d = new Deployment
    val v = topicRun
    ok(loader(d, v).load(v.run.outputRoot).result)
    val port = ok(d.open())
    ok(ask(d, port, "paper", Vector(t(10001))))
    val one = d.executor.received.last
    assert(one.constraints == 5, "runId, documentType, model id, model version, one topic")
    assert(ujson.write(one.filter).contains(s""""topicIds":{"$$eq":"${t(10001)}"}"""))
    ok(ask(d, port, "paper", Vector(t(10001), t(10002), t(10003))))
    val three = d.executor.received.last
    assert(three.constraints == 7)
    val clauses = three.filter("$and").arr
    assert(clauses.size == 5 && clauses.last.obj.keySet == Set("$or"))
    assert(clauses.last("$or").arr.map(_("topicIds")("$eq").str).toVector == Vector(
      t(10001),
      t(10002),
      t(10003)
    ))
  }

  test(
    "a topic filter that is not a topic ID, repeats, is too long or is on the wrong type is refused unsent"
  ) {
    val d = new Deployment
    val v = topicRun
    ok(loader(d, v).load(v.run.outputRoot).result)
    val port = ok(d.open())
    val before = d.executor.queryCalls
    def refused(documentType: String, topics: Vector[String]) =
      assert(
        err(ask(d, port, documentType, topics)).isInstanceOf[StorageError.InvalidArgument],
        topics.toString
      )
    refused("paper", Vector("openalex:W5")) // a work, not a topic
    refused("paper", Vector("T1"))
    refused("paper", Vector(""))
    refused("paper", Vector(t(1) + "\"}, {\"runId\": {\"$ne\": \"x"))
    refused("paper", Vector("$or"))
    refused("paper", Vector(t(1), t(1)))
    refused("paper", (1 to 17).toVector.map(t))
    refused("community", Vector(t(1)))
    refused("collaboration-path", Vector(t(1)))
    assert(
      err(port.query(VectorQuery("paper", d.vectorOf("q"), d.model, 5, topicIds = null)))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(d.executor.queryCalls == before, "nothing was sent")
    // 16 is the most
    assert(ask(d, port, "paper", (1 to 16).toVector.map(t)).isRight)
  }

  test("topic values count against the 100-constraint service limit, one each") {
    val tight = VectorLimits.Default.copy(maxFilterConstraints = 6)
    val d = new Deployment(limits = tight)
    val v = topicRun
    ok(loader(d, v).load(v.run.outputRoot).result)
    val port = ok(d.open())
    assert(ask(d, port, "paper", Vector(t(1), t(2))).isRight) // 4 + 2
    err(ask(d, port, "paper", Vector(t(1), t(2), t(3)))) match
      case StorageError.TooLarge(what, actual, limit) =>
        assert(what.contains("constraints") && actual == 7L && limit == 6L)
      case other => fail(s"expected TooLarge, got $other")
  }

  test("a store that ignores the topic filter has its stray hits dropped and counted") {
    val d = new Deployment
    val v = topicRun
    ok(loader(d, v).load(v.run.outputRoot).result)
    val port = ok(d.open())
    d.executor.ignoreFilter = true
    val res = ok(ask(d, port, "paper", Vector(t(10001))))
    assert(res.hits.map(_.key) == Vector(idOfDoc(v, PaperTwo)))
    assert(res.dropped.outsideRequest == 2 && res.dropped.total == 2)
  }

  test(
    "the rewritten metadata follows the evidence: a new run with other topics replaces topicIds"
  ) {
    val d = new Deployment
    val v1 = vectorRun(edit = run => rows => rows :+ row(PaperTwo, run.runId))
    ok(loader(d, v1).load(v1.run.outputRoot).result)
    // the same entity and text under a run whose evidence cites another topic: a rewrite, no embedding
    val moved = PaperTwo.copy(evidence = Vector(W2, t(10009)))
    val v2 = vectorRun(attempt = 2, edit = run => rows => rows :+ row(moved, run.runId))
    val r2 = ok(loader(d, v2).load(v2.run.outputRoot).result)
    assert(r2.embedCalls == 0 && r2.counts.metadataRewritten == 6)
    val port = ok(d.open())
    assert(ok(ask(d, port, "paper", Vector(t(10009)))).hits.map(_.key) == Vector(idOfDoc(
      v2,
      moved
    )))
    assert(ok(ask(d, port, "paper", Vector(t(10001)))).hits.isEmpty, "the old topic is gone")
  }
