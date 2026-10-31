package scholarchain.storage.vectors

import java.time.{Duration, Instant}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.modelcall.{EmbeddingModelIdentity, ModelCallError, TextEmbedder}
import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectRef
import scholarchain.storage.vectors.VectorFixtures.*

/** Work items for the queue tests: references only, built from the fixture documents. */
object QueueFixtures:
  lazy val RunId: String = vectorRun().run.runId

  /** A document of the given type with distinct text, so its summary ID is its own. */
  def doc(i: Int, documentType: String = "paper"): Doc =
    Doc(
      documentType,
      s"dblp:journals/sc/Gen$i",
      None,
      s"Generated summary text number $i.",
      Vector()
    )

  def summaryId(d: Doc): String = row(d, RunId)("summaryId").str

  def refOf(id: String): ObjectRef = ObjectRef("sc-test-text", s"summaries/$id.txt")

  def item(
      d: Doc,
      model: EmbeddingModelIdentity = Model,
      textHash: Option[String] = None
  ): EmbeddingWorkItem =
    val id = summaryId(d)
    EmbeddingWorkItem
      .of(
        VectorIndexType.forDocumentType(d.documentType).toOption.get,
        id,
        refOf(id),
        textHash.getOrElse(row(d, RunId)("textHash").str),
        model,
        RunId
      )
      .fold(e => throw new AssertionError(e.message), identity)

  def items(n: Int): Vector[EmbeddingWorkItem] = (1 to n).toVector.map(i => item(doc(i)))

  /** An embedder that throws on one text (a consumer failure), and is the inner one otherwise. */
  def throwingOn(inner: TextEmbedder, poison: String): TextEmbedder = new TextEmbedder:
    def model: EmbeddingModelIdentity = inner.model
    def embed(text: String): Either[ModelCallError, Vector[Float]] =
      if text == poison then throw new IllegalStateException("poison") else inner.embed(text)

  /** A queue config, or an assertion error. */
  def config(
      maxDepth: Int = 50,
      maxReceiveCount: Int = 3,
      visibility: Duration = Duration.ofSeconds(30),
      limits: QueueLimits = QueueLimits.Default
  ): QueueConfig =
    QueueConfig.of(maxDepth, maxReceiveCount, visibility, limits)
      .fold(e => throw new AssertionError(e.message), identity)

/** The embedding work queue port and its in-process fake: SQS-like semantics, bounded in batch,
  * message size and depth, with a lease, redelivery, a dead-letter side and idempotent re-enqueue.
  */
class EmbeddingWorkQueueSpec extends AnyFunSuite:
  import QueueFixtures.*

  private final class Clock:
    var now: Instant = Instant.parse("2026-10-29T00:00:00Z")
    def advance(seconds: Long): Unit = now = now.plusSeconds(seconds)

  private def queue(c: QueueConfig = config(), clock: Clock = new Clock) =
    (new InMemoryEmbeddingWorkQueue(c, () => clock.now), clock)

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  // ------------------------------------------------------------------ the work item

  test("a work item holds references only: a JSON round trip, and no text key is accepted") {
    val i = item(doc(1))
    val j = i.toJson
    assert(j.value.keySet == Set(
      "version",
      "indexType",
      "summaryId",
      "textRef",
      "textHash",
      "modelId",
      "modelVersion",
      "dimension",
      "metric",
      "runId"
    ))
    assert(!i.body.contains(doc(1).text), "the text is never in the message")
    assert(EmbeddingWorkItem.fromJson(i.body) == Right(i))
    // a body that carries the text (or anything else) is refused, not ignored
    val withText = ujson.read(i.body).asInstanceOf[ujson.Obj]
    withText("text") = doc(1).text
    assert(err(EmbeddingWorkItem.fromJson(ujson.write(withText))).message.contains("unknown key"))
  }

  test("a work item is small: far under the message bound, which is far under the SQS limit") {
    val i = item(doc(1))
    assert(i.messageBytes < 1024, s"${i.messageBytes} bytes")
    assert(QueueLimits.Default.maxMessageBytes < 1048576)
    val tight = QueueLimits.Default.copy(maxMessageBytes = 100)
    val id = summaryId(doc(1))
    val e = EmbeddingWorkItem.of(
      VectorIndexType.PaperAbstract,
      id,
      refOf(id),
      row(doc(1), RunId)("textHash").str,
      Model,
      RunId,
      tight
    )
    assert(e.left.exists(_.isInstanceOf[StorageError.TooLarge]))
    assert(err(EmbeddingWorkItem.fromJson(i.body, tight)).isInstanceOf[StorageError.TooLarge])
  }

  test("a work item is validated: summary ID, hash, run ID, text reference and model") {
    val id = summaryId(doc(1))
    val hash = row(doc(1), RunId)("textHash").str
    def make(
        sid: String = id,
        h: String = hash,
        run: String = RunId,
        ref: ObjectRef = refOf(id),
        model: EmbeddingModelIdentity = Model
    ) = EmbeddingWorkItem.of(VectorIndexType.PaperAbstract, sid, ref, h, model, run)
    assert(make().isRight)
    assert(make(sid = "not-a-summary-id").isLeft)
    assert(make(h = "md5:abc").isLeft)
    assert(make(run = "run 1").isLeft)
    assert(make(ref = ObjectRef("", "")).isLeft)
    assert(make(ref = null).isLeft)
    assert(make(model = null).isLeft)
  }

  test("the work key is the vector key plus the model fingerprint") {
    val a = item(doc(1))
    val other = modelOf(Model.modelId, "v2", Model.dimension)
    val b = item(doc(1), other)
    assert(a.workKey == s"${a.summaryId}|${Model.fingerprint}")
    assert(a.workKey != b.workKey && a.vectorKey == b.vectorKey)
  }

  test("queue configuration is validated against the documented SQS limits") {
    def c(d: Int, m: Int, v: Duration) = QueueConfig.of(d, m, v)
    assert(c(10, 3, Duration.ofSeconds(30)).isRight)
    assert(c(0, 3, Duration.ofSeconds(30)).isLeft)
    assert(c(120001, 3, Duration.ofSeconds(30)).isLeft)
    assert(c(10, 0, Duration.ofSeconds(30)).isLeft)
    assert(c(10, 1001, Duration.ofSeconds(30)).isLeft)
    assert(c(10, 3, Duration.ofSeconds(43201)).isLeft)
    assert(c(10, 3, Duration.ofSeconds(-1)).isLeft)
    assert(c(10, 3, null).isLeft)
    assert(c(10, 3, Duration.ofSeconds(43200)).isRight && c(10, 1000, Duration.ZERO).isRight)
  }

  // ------------------------------------------------------------------ enqueue

  test("enqueue is bounded to one batch of 1 to 10 and all of a bad call is refused") {
    val (q, _) = queue()
    assert(err(q.enqueue(Vector.empty)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(q.enqueue(items(11))).isInstanceOf[StorageError.InvalidArgument])
    assert(ok(q.depth).pending == 0)
    assert(ok(q.enqueue(items(10))) == EnqueueResult(10, 0))
    assert(ok(q.depth) == QueueDepth(10, 0, 0))
  }

  test("re-enqueue is idempotent: the same work key while pending is one message") {
    val (q, _) = queue()
    val a = items(3)
    assert(ok(q.enqueue(a)) == EnqueueResult(3, 0))
    assert(ok(q.enqueue(a)) == EnqueueResult(0, 3), "the same three again: nothing added")
    assert(ok(q.enqueue(a.take(1) ++ a.take(1))) == EnqueueResult(0, 2))
    assert(ok(q.depth).pending == 3 && q.sent == 3)
    // also while leased
    val got = ok(q.receive(10))
    assert(got.size == 3)
    assert(ok(q.enqueue(a)) == EnqueueResult(0, 3))
    assert(ok(q.depth) == QueueDepth(0, 3, 0))
    // a repeat inside one call counts once
    val (q2, _) = queue()
    assert(ok(q2.enqueue(Vector(a.head, a.head, a(1)))) == EnqueueResult(2, 1))
  }

  test("after an acknowledgement the same work may be asked again; another model is other work") {
    val (q, _) = queue()
    val a = item(doc(1))
    ok(q.enqueue(Vector(a)))
    ok(q.ack(ok(q.receive(1)).head.receipt))
    assert(ok(q.depth).pending == 0)
    assert(ok(q.enqueue(Vector(a))) == EnqueueResult(1, 0))
    val other = item(doc(1), modelOf(Model.modelId, "v2", Model.dimension))
    assert(ok(q.enqueue(Vector(other))) == EnqueueResult(1, 0), "another model fingerprint")
    assert(ok(q.depth).pending == 2)
  }

  test("the same work key with another text hash is refused (a key never refers to other text)") {
    val (q, _) = queue()
    val a = item(doc(1))
    val b = item(doc(1), textHash = Some(row(doc(2), RunId)("textHash").str))
    assert(a.workKey == b.workKey && a.textHash != b.textHash)
    ok(q.enqueue(Vector(a)))
    assert(err(q.enqueue(Vector(b))).isInstanceOf[StorageError.IntegrityFailure])
    // inside one call too, and the call adds nothing
    val (q2, _) = queue()
    assert(err(q2.enqueue(Vector(a, b, item(doc(3))))).isInstanceOf[StorageError.IntegrityFailure])
    assert(ok(q2.depth).pending == 0)
  }

  test("depth is bounded: an enqueue that would pass it is refused as a whole") {
    val (q, _) = queue(config(maxDepth = 5))
    ok(q.enqueue(items(3)))
    val more = (4 to 6).toVector.map(i => item(doc(i)))
    err(q.enqueue(more)) match
      case StorageError.TooLarge(_, actual, limit) => assert(actual == 6L && limit == 5L)
      case other => fail(s"expected TooLarge, got $other")
    assert(ok(q.depth).pending == 3, "nothing of the refused call was added")
    assert(ok(q.enqueue(more.take(2))) == EnqueueResult(2, 0))
    // an acknowledgement frees room
    ok(q.ack(ok(q.receive(1)).head.receipt))
    assert(ok(q.enqueue(more.drop(2))) == EnqueueResult(1, 0))
  }

  // ------------------------------------------------------------------ receive, lease, ack

  test("receive is bounded to 1 to 10 and leases what it returns") {
    val (q, _) = queue()
    ok(q.enqueue(items(10)))
    assert(err(q.receive(0)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(q.receive(11)).isInstanceOf[StorageError.InvalidArgument])
    val got = ok(q.receive(4))
    assert(got.size == 4 && got.forall(r => r.receiveCount == 1 && !r.redelivered))
    assert(got.map(_.receipt).distinct.size == 4)
    assert(ok(q.depth) == QueueDepth(6, 4, 0), "backlog depth: visible and in flight")
    // leased messages are not handed out again
    val rest = ok(q.receive(10))
    assert(rest.size == 6 && rest.map(_.item).intersect(got.map(_.item)).isEmpty)
    assert(ok(q.receive(10)).isEmpty)
    assert(ok(q.depth) == QueueDepth(0, 10, 0))
  }

  test("ack completes one message; a receipt is good once and only while the lease lives") {
    val (q, _) = queue()
    ok(q.enqueue(items(2)))
    val Vector(a, b) = ok(q.receive(2)): @unchecked
    ok(q.ack(a.receipt))
    assert(ok(q.depth) == QueueDepth(0, 1, 0) && q.acks == 1)
    assert(err(q.ack(a.receipt)).isInstanceOf[StorageError.StaleState], "twice")
    assert(err(q.ack(ReceiptHandle("rh-nope"))).isInstanceOf[StorageError.StaleState])
    assert(err(q.ack(null)).isInstanceOf[StorageError.InvalidArgument])
    ok(q.ack(b.receipt))
    assert(ok(q.depth) == QueueDepth(0, 0, 0))
  }

  test("a lease that ends without an ack delivers the message again; the old receipt is stale") {
    val (q, clock) = queue(config(visibility = Duration.ofSeconds(30)))
    ok(q.enqueue(items(1)))
    val first = ok(q.receive(1)).head
    clock.advance(29)
    assert(ok(q.receive(1)).isEmpty && ok(q.depth) == QueueDepth(0, 1, 0), "still leased")
    clock.advance(1) // the lease ends exactly at the timeout
    assert(ok(q.depth) == QueueDepth(1, 0, 0))
    val second = ok(q.receive(1)).head
    assert(second.item == first.item && second.receiveCount == 2 && second.redelivered)
    assert(second.receipt != first.receipt)
    assert(err(q.ack(first.receipt)).isInstanceOf[StorageError.StaleState], "the lost lease")
    ok(q.ack(second.receipt))
    assert(ok(q.depth) == QueueDepth(0, 0, 0))
  }

  test("release ends a lease at once and keeps the receive count") {
    val (q, _) = queue()
    ok(q.enqueue(items(1)))
    val first = ok(q.receive(1)).head
    ok(q.release(first.receipt))
    assert(ok(q.depth) == QueueDepth(1, 0, 0))
    assert(err(q.release(first.receipt)).isInstanceOf[StorageError.StaleState])
    assert(ok(q.receive(1)).head.receiveCount == 2)
  }

  test("a message received maxReceiveCount times without an ack goes to the dead-letter side") {
    val (q, clock) = queue(config(maxReceiveCount = 3, visibility = Duration.ofSeconds(10)))
    val a = item(doc(1))
    ok(q.enqueue(Vector(a)))
    assert(ok(q.receive(1)).head.receiveCount == 1)
    clock.advance(10)
    val second = ok(q.receive(1)).head
    assert(second.receiveCount == 2)
    ok(q.release(second.receipt))
    assert(ok(q.receive(1)).head.receiveCount == 3)
    assert(ok(q.depth) == QueueDepth(0, 1, 0))
    clock.advance(10) // the third lease ends: no fourth delivery
    assert(ok(q.depth) == QueueDepth(0, 0, 1))
    assert(ok(q.receive(1)).isEmpty)
    val dead = ok(q.deadLetters(10))
    assert(dead.size == 1 && dead.head.item == a && dead.head.receiveCount == 3)
    assert(dead.head.reason.contains("3 times"))
  }

  test("a dead-lettered key may be asked again; the dead-letter side is never emptied") {
    val (q, _) = queue(config(maxReceiveCount = 1))
    val a = item(doc(1))
    ok(q.enqueue(Vector(a)))
    ok(q.release(ok(q.receive(1)).head.receipt))
    assert(ok(q.depth) == QueueDepth(0, 0, 1))
    assert(ok(q.enqueue(Vector(a))) == EnqueueResult(1, 0))
    assert(ok(q.receive(1)).head.receiveCount == 1, "a fresh message with a fresh count")
    assert(ok(q.deadLetters(10)).size == 1)
    assert(err(q.deadLetters(0)).isInstanceOf[StorageError.InvalidArgument])
  }

  test("transient faults are surfaced as Transient before the call does anything") {
    val (q, _) = queue()
    q.failNext(2)
    assert(err(q.enqueue(items(1))).transient)
    assert(err(q.depth).transient)
    assert(ok(q.enqueue(items(1))) == EnqueueResult(1, 0))
    assert(ok(q.depth).pending == 1, "the faulted enqueue added nothing")
  }

  test("the port and its fake have no delete, purge, clear or truncate (law 10)") {
    val bad =
      Set("delete", "remove", "clear", "truncate", "drop", "purge", "destroy", "wipe", "erase")
    val names =
      (classOf[EmbeddingWorkQueue].getMethods ++ classOf[InMemoryEmbeddingWorkQueue].getMethods)
        .map(_.getName.toLowerCase).toSet
    assert(
      names.forall(n => !bad.exists(n.contains)),
      names.filter(n => bad.exists(n.contains)).toString
    )
    // the one consuming call is named ack, per message
    assert(names.contains("ack") && names.contains("release") && names.contains("depth"))
  }
