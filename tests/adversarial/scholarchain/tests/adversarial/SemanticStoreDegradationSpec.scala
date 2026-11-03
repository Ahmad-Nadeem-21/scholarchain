package scholarchain.tests.adversarial

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.EmbeddingDistanceMetric
import scholarchain.core.modelcall.{DeterministicTextEmbedder, EmbeddingModelIdentity}
import scholarchain.rag.embedding.PinnedQueryEmbedder
import scholarchain.rag.pipeline.PipelineResult
import scholarchain.storage.StorageError
import scholarchain.storage.vectors.{
  EmbeddingModels,
  RawVectorHit,
  ReadOnlyVectorConnection,
  RenderedVectorQuery,
  VectorLimits,
  VectorQuery,
  VectorQueryExecutor,
  VectorQueryResult
}
import scholarchain.tests.support.{
  Outcome,
  Phase9Benchmark,
  Phase9Graph,
  Phase9Pipeline,
  Phase9Vectors
}

/** T-B categories 10 and 11 across modules, over the real Spark rows, the real vector loader and
  * the real read-only query port:
  *
  *   - K. vector keys: a summary ID that occurs twice in a load is refused, and a store that
  *     returns a repeated key, a key of another run or another model version, a malformed key or a
  *     hit of the wrong kind is never served;
  *   - S. stale embedding model: a query embedder of another model ID, version, dimension or metric
  *     is refused with the TYPED `EmbeddingModelMismatch`, never answered with vectors of the other
  *     model, and the answer says so (`EMBEDDING_MODEL_MISMATCH`) while the graph facts stand;
  *   - D. missing profile, topic or paper metadata: Spark states "none" and invents no topic; a
  *     store with no context gives an explicit `NO_CONTEXT_FOUND` statement, not a made-up answer.
  */
class SemanticStoreDegradationSpec extends AnyFunSuite:

  private def entry(id: String) = Phase9Benchmark.entries.find(_.id == id).get
  private def dep = Phase9Vectors.standard
  private val runModel = Phase9Vectors.model

  private def modelOf(
      id: String = "p9-embed-model",
      version: String = "v1",
      dim: Int = 8,
      metric: EmbeddingDistanceMetric = EmbeddingDistanceMetric.Cosine
  ): EmbeddingModelIdentity =
    EmbeddingModels.of(id, version, dim, metric).fold(e => fail(e.message), identity)

  /** A store that returns what `f` makes of the real answer. */
  private final class Tampering(
      inner: VectorQueryExecutor,
      f: Vector[RawVectorHit] => Vector[RawVectorHit]
  ) extends VectorQueryExecutor:
    def connection: ReadOnlyVectorConnection = inner.connection
    def limits: VectorLimits = inner.limits
    def query(request: RenderedVectorQuery): Either[StorageError, Vector[RawVectorHit]] =
      inner.query(request).map(f)

  private def patched(h: RawVectorHit, key: String, value: ujson.Value): RawVectorHit =
    val o = ujson.read(ujson.write(h.metadata)).obj
    o(key) = value
    h.copy(metadata = o)

  private def profileQuery(topK: Int, model: EmbeddingModelIdentity = runModel): VectorQuery =
    val vector = new DeterministicTextEmbedder(model).embedChecked("graph mining collaboration")
      .fold(e => fail(e.toString), identity)
    VectorQuery("researcher-profile", vector, model, topK)

  private def queryThrough(
      f: Vector[RawVectorHit] => Vector[RawVectorHit],
      topK: Int = 50
  ): Either[StorageError, VectorQueryResult] =
    dep.openPort(new Tampering(_, f)).query(profileQuery(topK))

  // ================================================================== K. vector keys

  test("K. non-vacuity: the unchanged store serves several profile hits of the pinned run") {
    val r = dep.openPort().query(profileQuery(50)).fold(e => fail(e.message), identity)
    assert(r.hits.size >= 3, r.hits.size.toString)
    assert(r.dropped.total == 0, r.dropped.toString)
    assert(r.hits.map(_.key).distinct.size == r.hits.size)
    assert(r.hits.forall(_.metadata.runId == r.runId))
  }

  test("K. a summary ID that occurs twice in the table is refused at load, not first-wins") {
    val rows = Phase9Graph.summaryRows
    val profiles = rows.zipWithIndex.filter(_._1("documentType").str == "researcher-profile")
    assert(profiles.size >= 2)
    val dupOf = profiles(0)._1("summaryId").str
    val damaged = rows.updated(profiles(1)._2, rows(profiles(0)._2))
    assert(damaged.count(_("summaryId").str == dupOf) == 2, "non-vacuity: the ID occurs twice")
    val err = intercept[IllegalStateException](new Phase9Vectors.Dep(damaged))
    val m = err.getMessage.toLowerCase
    assert(m.contains("more than once") || m.contains("duplicate"), err.getMessage)
  }

  test("K. a store that returns a key twice is refused with an integrity failure, nothing served") {
    val r = queryThrough(hits => hits ++ hits.take(1))
    r match
      case Left(e: StorageError.IntegrityFailure) => assert(e.message.nonEmpty)
      case other => fail(s"expected IntegrityFailure, got $other")
  }

  test("K. a store that returns more hits than asked for is refused") {
    val r = dep.openPort(new Tampering(_, hs => hs :+ hs.head.copy(key = hs.head.key + "x")))
      .query(profileQuery(2))
    assert(r.isLeft, r.toString)
  }

  test("K. hits of ANOTHER run under the same keys are dropped and counted, never served") {
    val other = "run:v1:" + "e" * 32
    val r = queryThrough(_.map(patched(_, "runId", other))).fold(e => fail(e.message), identity)
    assert(r.hits.isEmpty, r.hits.map(_.key).toString)
    assert(r.dropped.otherRun >= 3 && r.dropped.total == r.dropped.otherRun, r.dropped.toString)
  }

  test("K. hits embedded by another model VERSION are dropped and counted, never served") {
    val r = queryThrough(_.map(patched(_, "embeddingModelVersion", "v0")))
      .fold(e => fail(e.message), identity)
    assert(r.hits.isEmpty, r.hits.map(_.key).toString)
    assert(r.dropped.otherModel >= 3 && r.dropped.total == r.dropped.otherModel, r.dropped.toString)
  }

  test("K. hits embedded by another model ID are dropped and counted, never served") {
    val r = queryThrough(_.map(patched(_, "embeddingModelId", "other-model")))
      .fold(e => fail(e.message), identity)
    assert(r.hits.isEmpty && r.dropped.otherModel >= 3, r.dropped.toString)
  }

  test("K. a mix of current and stale hits serves only the current ones") {
    val other = "run:v1:" + "e" * 32
    val r = queryThrough(hs => hs.head +: hs.tail.map(patched(_, "runId", other)))
      .fold(e => fail(e.message), identity)
    assert(r.hits.size == 1, r.hits.size.toString)
    assert(r.hits.head.metadata.runId == r.runId)
    assert(r.dropped.otherRun >= 2, r.dropped.toString)
  }

  test("K. a hit whose key is not a summary ID, or whose distance is not finite, is malformed") {
    val badKey = queryThrough(hs =>
      hs.zipWithIndex.map((h, i) => h.copy(key = s"not-a-summary-id-$i"))
    )
      .fold(e => fail(e.message), identity)
    assert(badKey.hits.isEmpty && badKey.dropped.malformed >= 3, badKey.dropped.toString)
    val nan = queryThrough(_.map(_.copy(distance = Double.NaN)))
      .fold(e => fail(e.message), identity)
    assert(nan.hits.isEmpty && nan.dropped.malformed >= 3, nan.dropped.toString)
    val inf = queryThrough(_.map(_.copy(distance = Double.PositiveInfinity)))
      .fold(e => fail(e.message), identity)
    assert(inf.hits.isEmpty, inf.hits.map(_.distance).toString)
  }

  test("K. a hit of another document type than the one asked for is not served") {
    val r = queryThrough(_.map(patched(_, "documentType", "paper")))
      .fold(e => fail(e.message), identity)
    assert(r.hits.isEmpty && r.dropped.outsideRequest >= 3, r.dropped.toString)
  }

  // ================================================================== S. stale embedding model

  test("S. a query embedder of another model is refused at construction with the typed mismatch") {
    Vector(
      "version" -> modelOf(version = "v2"),
      "model id" -> modelOf(id = "p9-embed-model-b"),
      "dimension" -> modelOf(dim = 16),
      "metric" -> modelOf(metric = EmbeddingDistanceMetric.Euclidean)
    ).foreach { (what, stale) =>
      assert(stale != runModel, what)
      PinnedQueryEmbedder.of(new DeterministicTextEmbedder(stale), runModel) match
        case Left(StorageError.EmbeddingModelMismatch(expected, got)) =>
          assert(expected == runModel.fingerprint, s"$what: $expected")
          assert(got == stale.fingerprint, s"$what: $got")
        case other => fail(s"$what: expected a mismatch, got $other")
    }
  }

  test("S. the port refuses a query vector of another model and sends nothing to the store") {
    val d = dep
    val port = d.openPort()
    Vector(
      "version" -> modelOf(version = "v2"),
      "model id" -> modelOf(id = "p9-embed-model-b"),
      "dimension" -> modelOf(dim = 16),
      "metric" -> modelOf(metric = EmbeddingDistanceMetric.Euclidean)
    ).foreach { (what, stale) =>
      val before = d.executor.queryCalls
      port.query(profileQuery(5, stale)) match
        case Left(StorageError.EmbeddingModelMismatch(expected, got)) =>
          assert(expected == runModel.fingerprint && got == stale.fingerprint, s"$what: $got")
        case other => fail(s"$what: expected a mismatch, got $other")
      assert(d.executor.queryCalls == before, s"$what: the store was queried")
    }
  }

  test("S. a model that keeps ID and version but changes the dimension is never served") {
    val wrongDim = modelOf(dim = 4)
    val q = VectorQuery(
      "researcher-profile",
      new DeterministicTextEmbedder(wrongDim).embedChecked("x").fold(
        e => fail(e.toString),
        identity
      ),
      runModel,
      5
    )
    // the query claims the run's model but its vector has another size
    val r = dep.openPort().query(q)
    assert(r.isLeft, s"a 4-dimensional vector was accepted for an 8-dimensional run: $r")
  }

  private lazy val staleOutcome: (Outcome, Int) =
    val d = dep
    val stale = modelOf(version = "v2")
    val port = d.openPort()
    val before = d.executor.queryCalls
    val e14 = entry("E14")
    val spec = Phase9Benchmark.spec(e14)
    val o = Phase9Pipeline.run(
      spec.copy(
        queryId = "q-tb-stale-model",
        claims = v => spec.claims(v).take(1),
        semantic = Some((_, lim, clock) => d.agentOver(port, stale, lim, clock = clock))
      )
    )
    (o, d.executor.queryCalls - before)

  test(
    "S. pipeline: a stale query model gives no semantic context, an explicit limitation, and the graph facts stand"
  ) {
    val (o, queries) = staleOutcome
    val a = o.result match
      case a: PipelineResult.Answered => a
      case other => fail(s"the graph answer was lost: ${other.getClass.getSimpleName}")
    assert(queries == 0, s"$queries vector queries reached the store")
    assert(o.bundle.get.semanticContext.isEmpty, "semantic items were served under the wrong model")
    assert(a.answer.summary.contains("EMBEDDING_MODEL_MISMATCH"), a.answer.summary)
    assert(a.answer.summary.contains("Limitation:"), a.answer.summary)
    val v = a.verification.get.verdicts
    assert(v.size == 1 && v.head.status.wire == "VERIFIED", v.map(_.status).toString)
    assert(a.answer.summary.contains("Shortest path in window 2020-2021: "), a.answer.summary)
  }

  test(
    "S. pipeline: the same question under the run's own model serves context and no limitation"
  ) {
    val o = Phase9Benchmark.outcomes("E14").toOption.get
    assert(o.bundle.get.semanticContext.nonEmpty, "non-vacuity: the benchmark serves context")
    assert(!o.result.asInstanceOf[PipelineResult.Answered].answer.summary.contains(
      "EMBEDDING_MODEL_MISMATCH"
    ))
  }

  // ================================================================== D. missing metadata

  private def evidenceIdsOf(r: ujson.Obj): Vector[String] = r("evidenceIds").arr.map(_.str).toVector

  private lazy val profiles: Vector[ujson.Obj] =
    Phase9Graph.summaryRows.filter(_("documentType").str == "researcher-profile")

  test("D. non-vacuity: some profiles have topics and some have none") {
    val withTopics = profiles.count(evidenceIdsOf(_).exists(_.startsWith("openalex:T")))
    assert(withTopics >= 1 && withTopics < profiles.size, s"$withTopics of ${profiles.size}")
  }

  test("D. a profile without topics says so, and no profile names a topic its evidence lacks") {
    profiles.foreach { r =>
      val text = r("text").str
      val hasTopic = evidenceIdsOf(r).exists(_.startsWith("openalex:T"))
      if hasTopic then
        assert(text.contains("Graph Mining"), text)
        assert(!text.contains("Frequent topics: none."), text)
      else
        assert(text.contains("Frequent topics: none."), s"${r("entityId").str}: $text")
        assert(!text.contains("Graph Mining"), text)
    }
  }

  test("D. no paper or topic summary invents an abstract") {
    val docs = Phase9Graph.summaryRows.filter(r =>
      Set("paper", "topic").contains(r("documentType").str)
    )
    assert(docs.nonEmpty)
    docs.foreach(r => assert(!r("text").str.toLowerCase.contains("abstract"), r("text").str))
  }

  test(
    "D. a store with no context at all gives NO_CONTEXT_FOUND and no model call, not an answer"
  ) {
    val d = dep
    val port = d.openPort(new Tampering(_, _ => Vector.empty))
    val spec = Phase9Benchmark.spec(entry("S01"))
    val o = Phase9Pipeline.run(
      spec.copy(
        queryId = "q-tb-no-context",
        claims = _ => Vector.empty,
        semantic = Some((_, lim, clock) => d.agentOver(port, runModel, lim, clock = clock))
      )
    )
    assert(o.synthesisPrompt.isEmpty, "the synthesis model was called without any context")
    o.result match
      case ab: PipelineResult.Abstained =>
        assert(ab.abstention.statements.exists(_.code == "NO_CONTEXT_FOUND"), ab.abstention.summary)
        assert(
          ab.abstention.summary.contains("No descriptive context was found"),
          ab.abstention.summary
        )
      case other => fail(s"expected an explicit abstention, got ${other.getClass.getSimpleName}")
  }

  test(
    "D. a store without profiles: no profile text reaches the model, and a made-up context ID is withheld"
  ) {
    val d = dep
    val port = d.openPort(
      new Tampering(_, _.filter(h => h.metadata("documentType").str != "researcher-profile"))
    )
    val spec = Phase9Benchmark.spec(entry("S01"))
    val o = Phase9Pipeline.run(
      spec.copy(
        queryId = "q-tb-no-profiles",
        claims = v =>
          Vector(
            scholarchain.tests.support.ClaimScript.record(
              "CONTEXT",
              Vector(scholarchain.tests.support.ClaimScript.Fabricated)
            )
          ),
        semantic = Some((_, lim, clock) => d.agentOver(port, runModel, lim, clock = clock))
      )
    )
    val sem = o.bundle.get.semanticContext
    assert(sem.nonEmpty, "non-vacuity: papers and topics are still served")
    assert(sem.forall(_.evidenceType.wire != "PROFILE"), sem.map(_.evidenceType.wire).toString)
    assert(o.view.get.semantic.forall(_.tpe != "PROFILE"))
    o.result match
      case a: PipelineResult.Answered =>
        val v = a.verification.get.verdicts.head
        assert(!v.stands, v.findings.toString)
        assert(!a.answer.summary.contains("ffffffff"), a.answer.summary)
      case other => fail(s"expected an answer, got ${other.getClass.getSimpleName}")
  }
end SemanticStoreDegradationSpec
