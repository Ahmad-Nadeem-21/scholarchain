package scholarchain.storage.vectors

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{DeploymentEnvironment, EmbeddingModelSettings, QueryBounds}
import scholarchain.core.ids.ContentHash
import scholarchain.core.model.{EmbeddingDistanceMetric, RunScope, YearWindow}
import scholarchain.core.modelcall.{DeterministicTextEmbedder, EmbeddingModelIdentity}
import scholarchain.storage.{Fixtures, StorageError}
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.neptune.NeptuneFixtures
import scholarchain.storage.vectors.VectorFixtures.*

/** S4c: the read side of S3 Vectors against the in-memory index. Every refusal checks that ZERO
  * vector queries were executed (D-29 pattern); the run filter is checked on the request the
  * executor actually received and, separately, against a store that ignores filters.
  */
class VectorQuerySpec extends AnyFunSuite:

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private val AllTypes = VectorIndexType.values.toVector

  private def keyOf(v: VectorRun, documentType: String): String =
    v.rows.find(_.value("documentType").str == documentType).get("summaryId").str

  private def docOf(documentType: String): Doc = Docs.find(_.documentType == documentType).get

  private def q(d: Deployment, documentType: String, topK: Int = 5): VectorQuery =
    VectorQuery(documentType, d.vectorOf(docOf(documentType).text), d.model, topK)

  private def replaceDoc(documentType: String, doc: Doc): Fixtures.SparkRun => Vector[
    ujson.Obj
  ] => Vector[ujson.Obj] =
    run =>
      rows =>
        rows.map(r =>
          if r.value("documentType").str == documentType then row(doc, run.runId) else r
        )

  private def loaded(attempts: Int*): (Deployment, Vector[VectorRun]) =
    val d = new Deployment
    val runs = attempts.toVector.map(a => vectorRun(attempt = a))
    runs.foreach(d.loadOk)
    (d, runs)

  /** A refusal: the error, and no vector query reached the executor. */
  private def refusedWithoutQueries(d: Deployment, e: Either[StorageError, ?]): StorageError =
    val error = err(e)
    assert(d.executor.queryCalls == 0, "zero queries were executed")
    error

  // ------------------------------------------------------------------ open

  test("open: verifies five indexes, reads the pointer once, and pins the run and model") {
    val (d, runs) = loaded(1)
    val before = d.dynamo.callCount
    val port = ok(d.open())
    assert(port.pointer.runId == runs.head.run.runId && port.pointer.generation == 1L)
    assert(port.pointer.model == Model)
    assert(d.dynamo.callCount - before == 1, "exactly one pointer read on open")
    assert(d.executor.queryCalls == 0, "open sends no vector query")
    ok(port.query(q(d, "topic")))
    ok(port.query(q(d, "paper")))
    assert(d.dynamo.callCount - before == 1, "queries never read the pointer again")
  }

  test("open refuses when no load has completed (no pointer), with zero queries") {
    val d = new Deployment
    val e = refusedWithoutQueries(d, d.open())
    e match
      case n: StorageError.NoCurrentRun => assert(n.message.contains("no vector load"))
      case other => fail(s"expected NoCurrentRun, got $other")
  }

  test(
    "open refuses a missing index (naming it), a missing claim, and a foreign claim, zero queries"
  ) {
    val (loadedD, _) = loaded(1)
    // a reader whose view of the indexes lacks one of them
    val missing = admin()
    VectorIndexSpec.all(
      loadedD.l,
      Model
    ).filterNot(_.ref.name.startsWith("paper-abstract")).foreach(s =>
      missing.adopt(s.toInfo)
    )
    refusedWithoutQueries(loadedD, loadedD.open(adminUsed = missing)) match
      case m: StorageError.IndexMissing => assert(m.index.contains("paper-abstract-v1-dev-bounded"))
      case other => fail(s"expected IndexMissing, got $other")

    val unclaimed = admin()
    VectorIndexSpec.all(loadedD.l, Model).foreach(s =>
      unclaimed.adopt(s.toInfo.copy(tags = Map.empty))
    )
    assert(
      refusedWithoutQueries(loadedD, loadedD.open(adminUsed = unclaimed))
        .isInstanceOf[StorageError.TargetNotClaimed]
    )

    val foreign = admin()
    val full = layout(RunScope.Full)
    VectorIndexSpec.all(loadedD.l, Model).foreach { s =>
      val t = VectorIndexType.values.find(_.wire == s.tags(IndexScopeClaim.IndexTypeTag)).get
      foreign.adopt(s.toInfo.copy(tags = full.claimFor(t).toTags))
    }
    assert(
      refusedWithoutQueries(loadedD, loadedD.open(adminUsed = foreign))
        .isInstanceOf[StorageError.ScopeMismatch]
    )

    val staging = admin()
    val st = layout(env = DeploymentEnvironment.Staging)
    VectorIndexSpec.all(loadedD.l, Model).foreach { s =>
      val t = VectorIndexType.values.find(_.wire == s.tags(IndexScopeClaim.IndexTypeTag)).get
      staging.adopt(s.toInfo.copy(tags = st.claimFor(t).toTags))
    }
    assert(
      refusedWithoutQueries(loadedD, loadedD.open(adminUsed = staging))
        .isInstanceOf[StorageError.ScopeMismatch]
    )
  }

  test("open refuses an index whose dimension or metric is not the pinned run's model") {
    val (d, _) = loaded(1)
    val wrongDim = admin()
    VectorIndexSpec.all(d.l, Model).foreach(s => wrongDim.adopt(s.toInfo.copy(dimension = 16)))
    assert(
      refusedWithoutQueries(d, d.open(adminUsed = wrongDim)).isInstanceOf[StorageError.Invalid]
    )
    val wrongMetric = admin()
    VectorIndexSpec.all(d.l, Model).foreach(s =>
      wrongMetric.adopt(s.toInfo.copy(metric = DistanceMetric.Euclidean))
    )
    assert(
      refusedWithoutQueries(d, d.open(adminUsed = wrongMetric)).isInstanceOf[StorageError.Invalid]
    )
  }

  test("open refuses when the expected scope is not the scope the pointer records (zero queries)") {
    val (d, _) = loaded(1)
    // a reader that expects the FULL scope but is pointed at the bounded deployment's ledger table
    val fullLayout = layout(RunScope.Full)
    val reader = new DynamoVectorPointerReader(d.dynamo, d.ledgerLayout, fullLayout)
    val e = refusedWithoutQueries(
      d,
      d.open(
        pointerReader = reader,
        layoutUsed = fullLayout,
        keysUsed = Fixtures.layout(RunScope.Full),
        adminUsed = {
          val a = admin()
          provision(a, fullLayout)
          a
        }
      )
    )
    e match
      case m: StorageError.ScopeMismatch => assert(m.expected == "full" && m.recorded == "bounded")
      case other => fail(s"expected ScopeMismatch, got $other")
  }

  test("open refuses a key layout of another environment or scope than the vector layout") {
    val (d, _) = loaded(1)
    val envMix = d.open(keysUsed = Fixtures.layout(env = DeploymentEnvironment.Staging))
    assert(refusedWithoutQueries(d, envMix).isInstanceOf[StorageError.ScopeMismatch])
    val scopeMix = d.open(keysUsed = Fixtures.layout(RunScope.Full))
    assert(refusedWithoutQueries(d, scopeMix).isInstanceOf[StorageError.ScopeMismatch])
  }

  test("a malformed or throwing pointer source does not open a port") {
    val (d, _) = loaded(1)
    val key = VectorRunPointers.key(d.l)
    val table = d.ledgerLayout.runLedgerTable.toOption.get
    val good = d.dynamo.get(table, key).toOption.flatten.get
    val bad = scholarchain.storage.dynamodb.DynamoItem(
      good.attributes + ("generation" -> scholarchain.storage.dynamodb.AttrValue.S("1"))
    )
    d.dynamo.put(table, bad, scholarchain.storage.dynamodb.Condition.AttributeExists("runId"))
    assert(refusedWithoutQueries(d, d.open()).isInstanceOf[StorageError.Invalid])
    val transient = new VectorPointerReader:
      def environment = d.l.environment
      def runScope = d.l.runScope
      def current() = Left(StorageError.Transient("throttled"))
    assert(refusedWithoutQueries(d, d.open(pointerReader = transient)).transient)
  }

  test(
    "m3: a pointer source of another scope than the port's layout is refused with zero queries"
  ) {
    val (d, _) = loaded(1)
    // the bounded pointer over FULL-scope indexes would open and answer empty; now it is refused
    val full = layout(RunScope.Full)
    val fullAdmin = admin()
    provision(fullAdmin, full)
    e3(
      d,
      d.open(layoutUsed = full, keysUsed = Fixtures.layout(RunScope.Full), adminUsed = fullAdmin)
    ) match
      case m: StorageError.ScopeMismatch =>
        assert(m.expected == "full" && m.recorded == "bounded", m.message)
      case other => fail(s"expected ScopeMismatch, got $other")
    // the same for the environment
    val staging = layout(env = DeploymentEnvironment.Staging)
    val stagingAdmin = admin()
    provision(stagingAdmin, staging)
    e3(
      d,
      d.open(
        layoutUsed = staging,
        keysUsed = Fixtures.layout(env = DeploymentEnvironment.Staging),
        adminUsed = stagingAdmin
      )
    ) match
      case m: StorageError.ScopeMismatch =>
        assert(m.expected == "staging" && m.recorded == "dev", m.message)
      case other => fail(s"expected ScopeMismatch, got $other")
    // a reader whose ledger layout is another scope than its vector layout refuses on its read
    val mixed = new DynamoVectorPointerReader(d.dynamo, Fixtures.ledgerLayout(RunScope.Full), d.l)
    assert(refusedWithoutQueries(
      d,
      d.open(pointerReader = mixed)
    ).isInstanceOf[StorageError.ScopeMismatch])
    // positive control: the matching source opens
    ok(d.open())
  }

  private def e3(d: Deployment, r: Either[StorageError, ?]): StorageError =
    refusedWithoutQueries(d, r)

  test(
    "m2: after a same-run reload with another model failed midway, a query serves every current-model hit and the request carries the model clauses"
  ) {
    val limits = VectorLimits.Default.copy(maxPutBatch = 1)
    val d = new Deployment(limits = limits)
    val second = Doc(
      "researcher-profile",
      NeptuneFixtures.R2,
      Some(Window),
      "Profile of the second researcher.",
      Vector(NeptuneFixtures.R2)
    )
    val v = vectorRun(edit = run => rows => rows :+ row(second, run.runId))
    d.loadOk(v)
    // the same run again, embedded with a new model version; it fails on the second researcher put
    val m2 = ok(EmbeddingModels.of(Model.modelId, "v2", Model.dimension, Model.metric))
    val reloader = new S3VectorsRunLoader(
      v.run.store,
      v.source,
      d.l,
      d.admin,
      d.vectors,
      new DeterministicTextEmbedder(m2),
      d.dynamo,
      d.ledgerLayout,
      d.ledger,
      VectorFixtures.assumeTexts(d.l),
      RetryPolicy.NoWait
    )
    val before = AllTypes.indexOf(VectorIndexType.ResearcherProfile)
    d.vectors.failPutCall(
      d.vectors.putCalls + before + 2,
      StorageError.IntegrityFailure("injected")
    )
    assert(reloader.load(v.run.outputRoot).result.isLeft)
    val models = d.vectors.rowsOf(d.l.indexRef(VectorIndexType.ResearcherProfile)).toOption.get
      .map(_.metadata("embeddingModelVersion").str).toSet
    assert(models == Set(Model.modelVersion, "v2"), "the index holds both models under the run ID")
    val port = ok(d.open())
    assert(port.pointer.model == Model, "the pointer still names the current model")
    val res = ok(port.query(q(d, "researcher-profile", topK = 10)))
    assert(res.hits.size == 1, "the one vector still of the current model")
    assert(res.hits.forall(_.metadata.embeddingModelVersion == Model.modelVersion))
    assert(res.dropped.total == 0, "the model clauses did the work; the defensive drop saw nothing")
    val sent =
      d.executor.received.last.filter("$and").arr.map(_.obj.head).map((k, x) => k -> x("$eq").str)
    assert(sent.contains("embeddingModelId" -> Model.modelId))
    assert(sent.contains("embeddingModelVersion" -> Model.modelVersion))
  }

  // ------------------------------------------------------------------ serving

  test("every document type is routed to its own index and returns its vector with a text ref") {
    val (d, runs) = loaded(1)
    val port = ok(d.open())
    Docs.foreach { doc =>
      val t = ok(VectorIndexType.forDocumentType(doc.documentType))
      val r = ok(port.query(q(d, doc.documentType)))
      assert(d.executor.received.last.index == d.l.indexRef(t), doc.documentType)
      assert(r.runId == runs.head.run.runId && r.dropped.total == 0)
      assert(r.hits.size == 1, doc.documentType)
      val hit = r.hits.head
      assert(hit.key == keyOf(runs.head, doc.documentType))
      assert(hit.distance < 1e-6, "the vector of the same text is at distance 0")
      assert(hit.metadata.documentType == doc.documentType && hit.metadata.entityId == doc.entityId)
      assert(hit.metadata.runId == runs.head.run.runId)
      assert(hit.metadata.textHash == ContentHash.of(doc.text))
      assert(hit.metadata.embeddingModelId == Model.modelId)
      assert(hit.textRef == d.keys.summaryText(hit.key).toOption.get)
      assert(hit.textRef.key.endsWith(".txt") && hit.textRef.key.contains("/summaries/"))
    }
  }

  test("an unknown document type is refused before any query") {
    val (d, _) = loaded(1)
    val port = ok(d.open())
    val e = port.query(VectorQuery("institution", d.vectorOf("x"), Model, 5))
    assert(err(e).isInstanceOf[StorageError.InvalidArgument])
    assert(d.executor.queryCalls == 0)
  }

  test("the filter is built from typed fields: run, document type, entity and window") {
    val (d, runs) = loaded(1)
    val port = ok(d.open())
    ok(port.query(q(d, "researcher-profile")))
    def clauses(r: RenderedVectorQuery): Vector[(String, String)] =
      r.filter("$and").arr.toVector.map { c =>
        val (k, v) = c.obj.head
        k -> v("$eq").str
      }
    val plain = d.executor.received.last
    assert(
      clauses(plain) == Vector(
        "runId" -> runs.head.run.runId,
        "documentType" -> "researcher-profile",
        "embeddingModelId" -> Model.modelId,
        "embeddingModelVersion" -> Model.modelVersion
      )
    )
    assert(plain.constraints == 4 && plain.topK == 5)
    val full = q(d, "researcher-profile").copy(
      entityId = Some(NeptuneFixtures.R1),
      // a window of the pinned run's set (D-40 item 4: another window is refused, not rendered)
      window = Some(YearWindow(2010, 2014))
    )
    ok(port.query(full))
    val r = d.executor.received.last
    assert(
      clauses(r) == Vector(
        "runId" -> runs.head.run.runId,
        "documentType" -> "researcher-profile",
        "embeddingModelId" -> Model.modelId,
        "embeddingModelVersion" -> Model.modelVersion,
        "entityId" -> NeptuneFixtures.R1,
        "windowKey" -> "2010-2014"
      )
    )
    assert(r.constraints == 6 && r.constraints <= VectorLimits.Default.maxFilterConstraints)
    // a value is data: a hostile entity ID is refused, and a filter key cannot come from a caller
    val hostile = port.query(
      q(d, "researcher-profile").copy(entityId = Some("""x"}}, {"$or": [{"runId": {"$ne": "y"""))
    )
    assert(err(hostile).isInstanceOf[StorageError.InvalidArgument])
  }

  test("the entity and window filters narrow the answer to what was asked") {
    val d = new Deployment
    val second = Doc(
      "researcher-profile",
      NeptuneFixtures.R2,
      Some(Window),
      "Profile of the second researcher.",
      Vector(NeptuneFixtures.R2)
    )
    val v = vectorRun(edit = run => rows => rows :+ row(second, run.runId))
    d.loadOk(v)
    val port = ok(d.open())
    val both = ok(port.query(q(d, "researcher-profile")))
    assert(both.hits.map(_.metadata.entityId).toSet == Set(NeptuneFixtures.R1, NeptuneFixtures.R2))
    assert(both.hits.map(_.distance) == both.hits.map(_.distance).sorted, "best first")
    val one = ok(port.query(q(d, "researcher-profile").copy(entityId = Some(NeptuneFixtures.R2))))
    assert(one.hits.map(_.metadata.entityId) == Vector(NeptuneFixtures.R2))
    val topOne = ok(port.query(q(d, "researcher-profile", topK = 1)))
    assert(topOne.hits.size == 1 && topOne.hits.head.metadata.entityId == NeptuneFixtures.R1)
    val inWindow = ok(
      port.query(q(d, "researcher-profile").copy(window = Some(YearWindow(2010, 2014))))
    )
    assert(inWindow.hits.size == 2 && inWindow.dropped.total == 0)
    // D-40 item 4: a window the run does not serve is a typed refusal, not an empty answer
    val sent = d.executor.queryCalls
    val none = port.query(q(d, "researcher-profile").copy(window = Some(YearWindow(1990, 1994))))
    assert(err(none).isInstanceOf[StorageError.WindowNotServed])
    assert(d.executor.queryCalls == sent)
  }

  // ------------------------------------------------------------------ pinned run, old runs

  test("old-run keys still in the index are never served: run A, then run B that dropped a key") {
    val d = new Deployment
    val a = vectorRun(attempt = 1)
    d.loadOk(a)
    val oldTopic = keyOf(a, "topic")
    val revised = docOf("topic").copy(text = "Topic summary text, revised.")
    val b = vectorRun(attempt = 2, edit = replaceDoc("topic", revised))
    val newTopic = keyOf(b, "topic")
    assert(newTopic != oldTopic)
    val r = d.loadOk(b)
    val topicIndex = d.l.indexRef(VectorIndexType.TopicInstitutionSummary)
    assert(
      d.vectors.keys(topicIndex).toSet == Set(oldTopic, newTopic),
      "the old key is still stored"
    )
    assert(r.deletionPlan.deletions.map(_.key) == Vector(oldTopic))
    val port = ok(d.open())
    assert(port.pointer.runId == b.run.runId)
    // even a question that is exactly the old text finds only the current run's key
    val ask = VectorQuery("topic", d.vectorOf(docOf("topic").text), Model, 10)
    val res = ok(port.query(ask))
    assert(res.hits.map(_.key) == Vector(newTopic))
    assert(res.hits.forall(_.metadata.runId == b.run.runId))
    assert(res.dropped.total == 0, "the run filter did the work; the defensive drop saw nothing")
    val sent =
      d.executor.received.last.filter("$and").arr.map(_.obj.head).map((k, v) => k -> v("$eq").str)
    assert(sent.contains("runId" -> b.run.runId), "the request carried the run filter")
  }

  test("a port is pinned to the run it opened on; a completed later load needs a reopen") {
    val (d, runs) = loaded(1)
    val port = ok(d.open())
    val first = ok(port.query(q(d, "paper")))
    assert(first.hits.size == 1)
    // run B completes
    val b = vectorRun(attempt = 2)
    d.loadOk(b)
    assert(port.pointer.runId == runs.head.run.runId, "the old port does not move")
    val stale = ok(port.query(q(d, "paper")))
    assert(stale.hits.isEmpty && stale.dropped.total == 0, "nothing of the new run, never a mix")
    val reopened = ok(d.open())
    assert(reopened.pointer.runId == b.run.runId && reopened.pointer.generation == 2L)
    val fresh = ok(reopened.query(q(d, "paper")))
    assert(fresh.hits.size == 1 && fresh.hits.head.metadata.runId == b.run.runId)
  }

  test(
    "a failure on index k leaves all five indexes served from the previous run, a part of it, never a mix"
  ) {
    AllTypes.zipWithIndex.foreach { (failing, i) =>
      val k = i + 1
      val d = new Deployment
      val v1 = vectorRun(attempt = 1)
      d.loadOk(v1)
      val v2 = vectorRun(attempt = 2)
      d.vectors.failPutCall(d.vectors.putCalls + k, StorageError.IntegrityFailure("injected"))
      assert(d.load(v2).result.isLeft, failing.wire)
      val port = ok(d.open())
      assert(port.pointer.runId == v1.run.runId && port.pointer.generation == 1L)
      var served = 0
      Docs.foreach { doc =>
        val r = ok(port.query(q(d, doc.documentType)))
        // an index the failed load had already rewritten holds the new run ID: not served
        assert(r.hits.forall(_.metadata.runId == v1.run.runId), doc.documentType)
        assert(r.dropped.total == 0)
        served += r.hits.size
      }
      assert(served == 5 - (k - 1), s"index $k failed: the indexes after it still serve run 1")
    }
  }

  // ------------------------------------------------------------------ defensive drops

  test("a store that ignores the filter cannot make the port serve an old-run vector") {
    val d = new Deployment
    val a = vectorRun(attempt = 1)
    d.loadOk(a)
    val oldTopic = keyOf(a, "topic")
    val b = vectorRun(
      attempt = 2,
      edit = replaceDoc("topic", docOf("topic").copy(text = "Topic summary text, revised."))
    )
    d.loadOk(b)
    val port = ok(d.open())
    d.executor.ignoreFilter = true
    val res = ok(port.query(VectorQuery("topic", d.vectorOf(docOf("topic").text), Model, 10)))
    assert(d.executor.received.last.topK == 10)
    assert(!res.hits.map(_.key).contains(oldTopic), "the old-run vector is not served")
    assert(res.hits.map(_.key) == Vector(keyOf(b, "topic")))
    assert(res.dropped == DroppedHits(
      otherRun = 1,
      otherModel = 0,
      outsideRequest = 0,
      malformed = 0
    ))
  }

  test("a vector of another model, another entity, or unreadable metadata is dropped and counted") {
    val d = new Deployment
    val v = vectorRun()
    d.loadOk(v)
    val t = VectorIndexType.ResearcherProfile
    val ref = d.l.indexRef(t)
    val m2 = ok(EmbeddingModels.of(Model.modelId, "v2", Model.dimension, Model.metric))
    val run = v.run.runId
    def planted(key: String, entity: String, model: EmbeddingModelIdentity): VectorToPut =
      val meta = VectorMetadata(
        t.documentType,
        entity,
        Some(Window),
        run,
        Fixtures.Snapshot,
        "src",
        MetricVersion,
        model.modelId,
        model.modelVersion,
        Vector(entity),
        ContentHash.of("x")
      )
      VectorToPut(key, d.vectorOf(docOf("researcher-profile").text), meta)
    val sampleKey = keyOf(v, "researcher-profile")
    d.vectors.seed(ref, Vector(planted(sampleKey.dropRight(1) + "0", NeptuneFixtures.R1, m2)))
    d.vectors.seed(ref, Vector(planted(sampleKey.dropRight(1) + "1", NeptuneFixtures.R2, Model)))
    d.vectors.seedRaw(ref, sampleKey.dropRight(1) + "2", ujson.Obj("junk" -> "x"))
    d.vectors.seedRaw(ref, "not-a-summary-id", ujson.Obj("junk" -> "x"))
    val port = ok(d.open())
    d.executor.ignoreFilter = true
    val asked = q(d, "researcher-profile", topK = 20).copy(entityId = Some(NeptuneFixtures.R1))
    val res = ok(port.query(asked))
    assert(res.hits.map(_.key) == Vector(sampleKey), "only the vector that matches everything")
    assert(res.dropped.otherModel == 1, res.dropped.toString)
    assert(res.dropped.outsideRequest == 1, res.dropped.toString)
    assert(res.dropped.malformed == 2, res.dropped.toString)
    assert(res.dropped.otherRun == 0)
  }

  test("a store that returns more than topK hits, or a key twice, is refused") {
    val (d, _) = loaded(1)
    val rows = d.vectors.rowsOf(d.l.indexRef(VectorIndexType.ResearcherProfile)).toOption.get
    val hit = RawVectorHit(rows.head.key, 0.0, rows.head.metadata)
    def stub(hits: Vector[RawVectorHit]) = new VectorQueryExecutor:
      def connection = d.readOnly
      def limits = VectorLimits.Default
      def query(request: RenderedVectorQuery) = Right(hits)
    val twice = ok(d.open(executorUsed = stub(Vector(hit, hit))))
    assert(err(twice.query(q(
      d,
      "researcher-profile",
      5
    ))).isInstanceOf[StorageError.IntegrityFailure])
    val tooMany = ok(d.open(executorUsed = stub(Vector(hit, hit.copy(key = "other")))))
    assert(err(tooMany.query(q(d, "researcher-profile", 1))).isInstanceOf[StorageError.Invalid])
  }

  test("distance contract: exact match is exactly 0.0 for cosine and euclidean") {
    Seq(DistanceMetric.Cosine, DistanceMetric.Euclidean).foreach { metric =>
      val (d, _) = loaded(1)
      val exec = new InMemoryVectorQueryExecutor(d.vectors, d.readOnly, metric)
      val port = ok(d.open(executorUsed = exec))
      Docs.foreach { doc =>
        val r = ok(port.query(q(d, doc.documentType)))
        assert(r.hits.nonEmpty && r.hits.head.distance == 0.0, s"$metric ${doc.documentType}")
      }
    }
  }

  test("distance contract: float noise becomes 0.0; NaN, infinite and real negatives are dropped") {
    val (d, _) = loaded(1)
    val rows = d.vectors.rowsOf(d.l.indexRef(VectorIndexType.ResearcherProfile)).toOption.get
    def serve(distance: Double): VectorQueryResult =
      val stub = new VectorQueryExecutor:
        def connection = d.readOnly
        def limits = VectorLimits.Default
        def query(request: RenderedVectorQuery) =
          Right(Vector(RawVectorHit(rows.head.key, distance, rows.head.metadata)))
      ok(ok(d.open(executorUsed = stub)).query(q(d, "researcher-profile")))
    val noise = serve(-1e-12)
    assert(noise.hits.map(_.distance) == Vector(0.0) && noise.dropped.total == 0)
    assert(serve(-0.0).hits.map(_.distance) == Vector(0.0))
    assert(serve(0.25).hits.map(_.distance) == Vector(0.25))
    Seq(-1e-6, -1e-9, Double.NaN, Double.PositiveInfinity, Double.NegativeInfinity).foreach { x =>
      val r = serve(x)
      assert(r.hits.isEmpty && r.dropped.malformed == 1, s"distance $x: ${r.dropped}")
    }
  }

  // ------------------------------------------------------------------ model identity

  test(
    "a query vector from another model, version, dimension or metric is refused before it is sent"
  ) {
    val (d, _) = loaded(1)
    val port = ok(d.open())
    val base = q(d, "paper")
    def other(m: EmbeddingModelIdentity, vec: Vector[Float] = base.queryVector) =
      port.query(base.copy(model = m, queryVector = vec))
    val otherVersion =
      ok(EmbeddingModels.of(Model.modelId, "v2", Model.dimension, Model.metric))
    val otherId = ok(EmbeddingModels.of("other-model", "v1", Model.dimension, Model.metric))
    val otherMetric =
      ok(EmbeddingModels.of(
        Model.modelId,
        "v1",
        Model.dimension,
        EmbeddingDistanceMetric.Euclidean
      ))
    val bigger = ok(EmbeddingModels.of(Model.modelId, "v1", 16, Model.metric))
    List(otherVersion, otherId, otherMetric, bigger).foreach { m =>
      err(other(m, Vector.fill(m.dimension)(0.5f))) match
        case e: StorageError.EmbeddingModelMismatch =>
          assert(e.expected == Model.fingerprint && e.got == m.fingerprint)
        case x => fail(s"expected EmbeddingModelMismatch, got $x")
    }
    assert(d.executor.queryCalls == 0)
    assert(port.query(base).isRight, "the pinned model itself is accepted")
  }

  test("the pointer's model decides, whatever model the deployment is configured for today") {
    // run loaded with v1; the deployment later moves to a v2 embedder but has not loaded yet
    val (d, _) = loaded(1)
    val port = ok(d.open())
    val v2 = ok(EmbeddingModels.of(Model.modelId, "v2", Model.dimension, Model.metric))
    val e = port.query(q(d, "paper").copy(model = v2))
    assert(err(e).isInstanceOf[StorageError.EmbeddingModelMismatch])
    // after a v2 load and a reopen, v1 is the one refused
    val load2 = vectorRun(attempt = 2)
    val loader =
      new S3VectorsRunLoader(
        load2.run.store,
        load2.source,
        d.l,
        d.admin,
        d.vectors,
        new DeterministicTextEmbedder(v2),
        d.dynamo,
        d.ledgerLayout,
        d.ledger,
        VectorFixtures.assumeTexts(d.l),
        RetryPolicy.NoWait
      )
    ok(loader.load(load2.run.outputRoot).result)
    val reopened = ok(d.open())
    assert(reopened.pointer.model == v2)
    assert(err(reopened.query(q(d, "paper"))).isInstanceOf[StorageError.EmbeddingModelMismatch])
    val vec = DeterministicTextEmbedder.vectorFor(v2, docOf("paper").text, v2.dimension)
    val hit = ok(reopened.query(q(d, "paper").copy(model = v2, queryVector = vec)))
    assert(hit.hits.size == 1 && hit.hits.head.metadata.embeddingModelVersion == "v2")
  }

  // ------------------------------------------------------------------ bounds

  test("topK, vector, entity and window bounds are typed refusals with no query") {
    val (d, _) = loaded(1)
    val port = ok(d.open())
    val base = q(d, "researcher-profile")
    val bad = Vector(
      "topK 0" -> base.copy(topK = 0),
      "topK negative" -> base.copy(topK = -3),
      "topK over the configured bound" -> base.copy(topK = d.bounds.maxTopK + 1),
      "topK over the service limit" -> base.copy(topK = VectorLimits.Default.maxTopK + 1),
      "empty entity" -> base.copy(entityId = Some("")),
      "entity with a space" -> base.copy(entityId = Some("a b")),
      "entity over 256 characters" -> base.copy(entityId = Some("a" * 257)),
      "entity with a control character" -> base.copy(entityId = Some("a\u0000b")),
      "inverted window" -> base.copy(window = Some(YearWindow(2020, 2019))),
      "window on a paper" -> q(d, "paper").copy(window = Some(YearWindow(2015, 2019))),
      "short vector" -> base.copy(queryVector = base.queryVector.drop(1)),
      "NaN in the vector" -> base.copy(queryVector = base.queryVector.updated(0, Float.NaN)),
      "infinity in the vector" ->
        base.copy(queryVector = base.queryVector.updated(0, Float.PositiveInfinity)),
      "zero vector under cosine" -> base.copy(queryVector = Vector.fill(Model.dimension)(0f))
    )
    bad.foreach((what, query) =>
      assert(err(port.query(query)).isInstanceOf[StorageError.InvalidArgument], what)
    )
    assert(d.executor.queryCalls == 0)
    // the edges are accepted
    assert(port.query(base.copy(topK = 1)).isRight)
    assert(port.query(base.copy(topK = d.bounds.maxTopK)).isRight)
    assert(d.executor.queryCalls == 2)
  }

  test("the top-K bound comes from configuration and never exceeds the service limit") {
    assert(VectorQueryBounds.of(1).isRight)
    assert(VectorQueryBounds.of(VectorLimits.Default.maxTopK).isRight)
    assert(VectorQueryBounds.of(0).isLeft)
    assert(VectorQueryBounds.of(VectorLimits.Default.maxTopK + 1).isLeft)
    assert(VectorQueryBounds.fromConfig(QueryBounds(100, 25, 4)).map(_.maxTopK) == Right(25))
    assert(VectorQueryBounds.fromConfig(QueryBounds(100, 20000, 4)).isLeft)
    assert(VectorQueryBounds.fromConfig(null).isLeft)
    // a smaller service limit (the limit is data, not a literal in the port)
    val small = VectorLimits.Default.copy(maxTopK = 7)
    assert(VectorQueryBounds.of(8, small).isLeft && VectorQueryBounds.of(7, small).isRight)
  }

  test("an incomplete query is refused, not defaulted") {
    val (d, _) = loaded(1)
    val port = ok(d.open())
    assert(err(port.query(null)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(port.query(q(d, "paper").copy(documentType =
      null
    ))).isInstanceOf[StorageError.InvalidArgument])
    assert(d.executor.queryCalls == 0)
  }

  // ------------------------------------------------------------------ retries

  test("transient query faults are retried within the bounded policy and counted") {
    val (d, _) = loaded(1)
    val port = ok(d.open())
    d.executor.injectFaults(2)
    val before = d.executor.queryCalls
    assert(ok(port.query(q(d, "paper"))).hits.size == 1)
    assert(d.executor.queryCalls - before == 3 && port.retries == 2)
    d.executor.injectFaults(4)
    val failed = port.query(q(d, "paper"))
    assert(err(failed).transient)
    assert(port.exhaustedCalls == 1 && port.retries == 2 + 3)
  }

  test("a permanent query error is not retried") {
    val (d, _) = loaded(1)
    final class Failing extends VectorQueryExecutor:
      var calls = 0
      def connection = d.readOnly
      def limits = VectorLimits.Default
      def query(request: RenderedVectorQuery) =
        calls += 1
        Left(StorageError.IntegrityFailure("boom"))
    val failing = new Failing
    val port = ok(d.open(executorUsed = failing))
    assert(err(port.query(q(d, "paper"))).isInstanceOf[StorageError.IntegrityFailure])
    assert(failing.calls == 1 && port.retries == 0)
  }

  // ------------------------------------------------------------------ the fake

  test("the in-memory executor applies the documented semantics (pre-filter, order, bounds)") {
    val (d, _) = loaded(1)
    val ref = d.l.indexRef(VectorIndexType.ResearcherProfile)
    val vec = d.vectorOf("anything")
    def request(filter: ujson.Value, topK: Int = 3, constraints: Int = 1, v: Vector[Float] = vec) =
      RenderedVectorQuery(ref, v, topK, filter, constraints)
    val eqDoc = ujson.Obj("documentType" -> ujson.Obj("$eq" -> "researcher-profile"))
    assert(ok(d.executor.query(request(eqDoc))).size == 1)
    // a non-filterable key, an unknown operator, a bad vector size, and bad topK are validation errors
    val onText = ujson.Obj("textHash" -> ujson.Obj("$eq" -> "x"))
    assert(err(d.executor.query(request(onText))).isInstanceOf[StorageError.InvalidArgument])
    val op = ujson.Obj("documentType" -> ujson.Obj("$regex" -> "x"))
    assert(err(d.executor.query(request(op))).isInstanceOf[StorageError.InvalidArgument])
    assert(err(d.executor.query(request(
      eqDoc,
      v = vec.drop(1)
    ))).isInstanceOf[StorageError.InvalidArgument])
    assert(err(d.executor.query(request(
      eqDoc,
      topK = 0
    ))).isInstanceOf[StorageError.InvalidArgument])
    assert(
      err(d.executor.query(request(
        eqDoc,
        constraints = 101
      ))).isInstanceOf[StorageError.InvalidArgument]
    )
    // $or and $in
    val either = ujson.Obj(
      "$or" -> ujson.Arr(
        ujson.Obj("documentType" -> ujson.Obj("$eq" -> "nope")),
        ujson.Obj("documentType" -> ujson.Obj("$in" -> ujson.Arr("researcher-profile")))
      )
    )
    assert(ok(d.executor.query(request(either))).size == 1)
    // a vector without the key never matches $eq
    val absentKey = ujson.Obj("windowKey" -> ujson.Obj("$eq" -> "1900-1904"))
    assert(ok(d.executor.query(request(absentKey))).isEmpty)
    // an unknown index
    val unknown = RenderedVectorQuery(VectorIndexRef(VectorBucket, "nope-index"), vec, 1, eqDoc, 1)
    assert(err(d.executor.query(unknown)).isInstanceOf[StorageError.NotFound])
  }

  test("the fake ranks by the configured metric: cosine and Euclidean differ on scaled vectors") {
    val l = layout()
    val tiny = EmbeddingModels.of("m", "v1", 2, EmbeddingDistanceMetric.Cosine).toOption.get
    val euclid = EmbeddingModels.of("m", "v1", 2, EmbeddingDistanceMetric.Euclidean).toOption.get
    val ref = l.indexRef(VectorIndexType.PaperAbstract)
    def meta(i: Int) = VectorMetadata(
      "paper",
      s"e$i",
      None,
      "run_v1_" + "1" * 32,
      "s",
      "v",
      "m",
      "m",
      "v1",
      Vector(s"e$i"),
      ContentHash.of(s"t$i")
    )
    def store(dim: Int) =
      val s = new InMemoryVectorStore(Set(ref), dim)
      s.seed(
        ref,
        Vector(
          VectorToPut("near-direction-far", Vector(10f, 0f), meta(1)),
          VectorToPut("close-other-direction", Vector(0.8f, 0.8f), meta(2))
        )
      )
      s
    val conn = new Deployment().readOnly
    val any = ujson.Obj("documentType" -> ujson.Obj("$eq" -> "paper"))
    val query = RenderedVectorQuery(ref, Vector(1f, 0f), 2, any, 1)
    val byCosine =
      new InMemoryVectorQueryExecutor(store(2), conn, tiny.metric).query(query).toOption.get
    val byEuclid =
      new InMemoryVectorQueryExecutor(store(2), conn, euclid.metric).query(query).toOption.get
    assert(byCosine.map(_.key) == Vector("near-direction-far", "close-other-direction"))
    assert(byEuclid.map(_.key) == Vector("close-other-direction", "near-direction-far"))
    assert(math.abs(byCosine.head.distance) < 1e-9)
  }

  // ------------------------------------------------------------------ config adoption

  test("the embedding identity is built from core settings, mapping the metric by wire value") {
    val cosine = EmbeddingModelSettings(
      "amazon.titan-embed-text-v2:0",
      "2",
      1024,
      EmbeddingDistanceMetric.Cosine
    )
    val euclid = cosine.copy(distanceMetric = EmbeddingDistanceMetric.Euclidean)
    assert(
      EmbeddingModels.fromSettings(cosine) ==
        EmbeddingModels.of(
          "amazon.titan-embed-text-v2:0",
          "2",
          1024,
          EmbeddingDistanceMetric.Cosine
        )
    )
    assert(
      EmbeddingModels.fromSettings(euclid).map(_.metric) == Right(EmbeddingDistanceMetric.Euclidean)
    )
    // every core metric has a storage metric with the same wire value
    EmbeddingDistanceMetric.values.foreach(m =>
      assert(DistanceMetric.fromCore(m).map(_.wire) == Right(m.wire))
    )
    // storage's own stricter checks still apply to what core accepted
    assert(EmbeddingModels.fromSettings(cosine.copy(modelId = "bad id")).isLeft)
    assert(EmbeddingModels.fromSettings(cosine.copy(dimension = 5000)).isLeft)
    assert(EmbeddingModels.fromSettings(cosine.copy(modelVersion = "")).isLeft)
    assert(EmbeddingModels.fromSettings(null).isLeft)
    assert(DistanceMetric.fromCore(null).isLeft)
  }
