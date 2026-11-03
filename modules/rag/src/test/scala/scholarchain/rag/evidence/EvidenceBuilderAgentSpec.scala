package scholarchain.rag.evidence

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{BundleId, ContentHash, EvidenceId, QueryId}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{
  AnswerClaim,
  CollaborationMetric,
  EvidenceItem,
  EvidenceType,
  QueryOperation as Op,
  VerificationStatus
}
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given
import scholarchain.rag.TestSupport
import scholarchain.rag.evidence.EvidenceFx.*
import scholarchain.rag.graph.{GraphEvidence, RankingOutcome, RankingResult, RetrievalReport}
import scholarchain.rag.pipeline.RunContext
import scholarchain.rag.plan.UnsupportedOperation
import scholarchain.rag.resolve.{FakeGraph, OperationReadiness}
import scholarchain.rag.retrieval.Deployment
import scholarchain.rag.semantic.*
import scholarchain.rag.verify.MetricGuard
import scholarchain.storage.dynamodb.EvidenceBundles

/** The evidence builder, on typed output of the real earlier stages (the real resolver, the
  * deterministic agents over a scripted graph port, the semantic stage over the real vector read
  * port) and on crafted reports for the cases a real stage cannot produce.
  */
class EvidenceBuilderAgentSpec extends AnyFunSuite:

  /** Incarnation query IDs (`qi:v1:...`, core `QueryId.forIncarnation`), as the pipeline passes. */
  private def incarnation(session: Char, createdAt: Long): String =
    QueryId.forIncarnation("qs:v1:" + session.toString * 32, createdAt).toOption.get

  private val QA: String = incarnation('a', 1000L)
  private val QB: String = incarnation('b', 1000L)

  private val Snap = Deployment.Snapshot
  private val Q = "How do Alda Quorvane and Sered Vask work on deep learning optimization?"
  private val Both = Vector("Alda Quorvane", "Sered Vask")
  private val VectorRun = "run:v1:" + "b" * 32
  private lazy val shared = new Vectors()

  private val rankingTargets = Vector(
    target(
      Op.ResearcherRanking,
      metric = Some(CollaborationMetric.PublicationCount),
      limit = Some(3)
    ),
    target(Op.BridgeRanking, metric = Some(CollaborationMetric.Bridge), limit = Some(3))
  )
  private val rankingOps = Vector(Op.ResearcherRanking, Op.BridgeRanking)

  /** One query run through the stages. */
  private final class Scn(
      ops: Vector[Op],
      targets: Vector[scholarchain.core.model.OperationTarget],
      queryId: String = QA,
      env: Map[String, String] = Map.empty,
      ragEnv: Map[String, String] = Map.empty,
      graphRun: String = TestSupport.RunId,
      snapshot: String = Snap,
      topics: Vector[String] = Vector.empty,
      names: Vector[String] = Both,
      vectors: Vectors = shared,
      unsupported: Vector[UnsupportedOperation] = Vector.empty,
      nameGraph: FakeGraph = EvidenceFx.names
  ):
    val lim = TestConfig.limits(env)
    val rag = TestConfig.rag(ragEnv)
    val run = RunContext(graphRun, snapshot)
    val g = graph(graphRun)
    val p = planned(
      queryId,
      Q,
      ops,
      targets,
      names,
      run,
      topics = topics,
      graph = nameGraph,
      unsupported = unsupported,
      lim = lim
    )
    val rep: RetrievalReport = retrieve(p, g, snapshot, lim)
    lazy val sem: SemanticReport = semantic(vectors, p, Some(rep), run, lim)
    def input(r: RetrievalReport = rep, s: SemanticReport = sem) = EvidenceInput(p, Some(r), s, run)
    def build(r: RetrievalReport = rep, s: SemanticReport = sem) =
      builder(lim, rag).build(input(r, s))
    def ok(r: RetrievalReport = rep, s: SemanticReport = sem): EvidenceBuildResult =
      build(r, s).fold(e => fail(e.message), identity)

  private def ids(items: Vector[EvidenceItem]) = items.map(_.evidenceId)

  private def withEvidence(
      rep: RetrievalReport,
      op: Op,
      items: Vector[EvidenceItem]
  ): RetrievalReport =
    val results = rep.results.map {
      case r: RankingResult if r.operation == op => r.copy(evidence = items)
      case other => other
    }
    rep.copy(results = results, evidence = results.flatMap(_.evidence).distinct)

  private def entry(
      n: Int,
      text: String,
      distance: Double,
      ops: Vector[Op] = Vector(Op.SemanticExplanation)
  ) =
    val entity = FakeGraph.rid(n)
    val item = SemanticContextItem(
      TestSupport.summaryId(entity, "researcher-profile", text),
      "researcher-profile",
      entity,
      Some(W1.key),
      VectorRun,
      TestSupport.model().fingerprint,
      s"s3://b/k$n.txt",
      ContentHash.of(text),
      n,
      distance,
      SemanticContext.UsageContextOnly,
      false,
      text
    )
    SemanticEntry(item, SemanticIndexKind.Profiles, Snap, ops, false)

  private def report(entries: Vector[SemanticEntry]): SemanticReport =
    SemanticReport.Empty.copy(
      vectorRunId = Some(VectorRun),
      entries = entries,
      upstream = UpstreamCheck.SameSnapshot(TestSupport.RunId, VectorRun, Snap)
    )

  private def explanationOnly(
      queryId: String = TestSupport.queryId("S"),
      env: Map[String, String] = Map.empty,
      ragEnv: Map[String, String] = Map.empty
  ) =
    new Scn(
      Vector(Op.SemanticExplanation),
      Vector(target(Op.SemanticExplanation)),
      queryId,
      env,
      ragEnv
    )

  // ---------------------------------------------------------------- separation and linkage

  test(
    "graph evidence and semantic context are separate lists, never mixed, and the bundle is storable"
  ) {
    val s = new Scn(
      Vector(Op.ResearcherRanking, Op.ComponentLookup, Op.SemanticExplanation),
      Vector(
        target(
          Op.ResearcherRanking,
          metric = Some(CollaborationMetric.PublicationCount),
          limit = Some(3)
        ),
        target(Op.ComponentLookup, Vector("Alda Quorvane")),
        target(Op.SemanticExplanation)
      )
    )
    val r = s.ok()
    val b = r.bundle
    assert(b.graphEvidence.nonEmpty && b.semanticContext.nonEmpty)
    assert(b.graphEvidence.forall(!_.evidenceType.isSemantic))
    assert(b.semanticContext.forall(_.evidenceType.isSemantic))
    assert(ids(b.graphEvidence).toSet.intersect(ids(b.semanticContext).toSet).isEmpty)
    assert(MetricGuard.separationViolations(b).isEmpty)
    assert(EvidenceBundles.check(b) == Right(()))
    assert(Validation.validate(b).isRight)
    assert(b.bundleId == BundleId.of(
      QA,
      ids(b.graphEvidence) ++ ids(b.semanticContext)
    ).toOption.get)
    assert(QueryId.isValid(b.queryId) && b.queryId == QA && b.researcherIds == Vector(Alda, Sered))
    assert(b.provenance.runId == TestSupport.RunId && b.provenance.snapshot == Snap)
  }

  test("a vector hit never appears in graphEvidence, and no graph item carries a vector marker") {
    val s = explanationOnly()
    val r = s.ok()
    val semanticIds = ids(r.bundle.semanticContext).toSet
    assert(semanticIds.nonEmpty)
    assert(r.bundle.graphEvidence.forall(e => !semanticIds.contains(e.evidenceId)))
    assert(r.bundle.graphEvidence.forall(e =>
      e.chunkId.isEmpty && !e.attributes.contains(SemanticEvidence.KindAttribute) && e.score.isEmpty
    ))
    // the graph list holds identity evidence only: this query asked for no deterministic operation
    assert(r.bundle.graphEvidence.forall(_.evidenceType == EvidenceType.IdentityMatch))
  }

  test(
    "a semantic item keeps its context-only marker, run, snapshot, model, rank, score and source"
  ) {
    val r = explanationOnly().ok()
    r.bundle.semanticContext.zipWithIndex.foreach { (e, i) =>
      assert(e.attributes(SemanticEvidence.UsageAttribute) == "CONTEXT_ONLY")
      assert(e.attributes(SemanticEvidence.KindAttribute) == "SEMANTIC_CONTEXT")
      assert(e.attributes(SemanticEvidence.ScoreKindAttribute) == "vector-distance")
      assert(e.attributes("vectorRunId") == shared.d.runId && e.provenance.runId == shared.d.runId)
      assert(e.attributes("snapshotId") == Snap && e.provenance.snapshot == Snap)
      assert(e.attributes("rank") == (i + 1).toString)
      assert(e.attributes("embeddingModel") == shared.d.model.fingerprint)
      assert(e.score.exists(_ >= 0.0) && e.sourceUri.startsWith("s3://"))
      assert(e.chunkId.nonEmpty && e.text.map(ContentHash.of) == e.textHash)
      assert(
        e.evidenceType == (if e.attributes("documentType") == "researcher-profile" then
                             EvidenceType.Profile
                           else EvidenceType.TextChunk)
      )
    }
    assert(
      r.bundle.semanticContext.map(_.score.get) == r.bundle.semanticContext.map(_.score.get).sorted
    )
  }

  test("the vector run and the graph run are recorded separately") {
    val r = explanationOnly().ok()
    assert(r.runs.graphRunId == TestSupport.RunId)
    assert(r.runs.vectorRunId.contains(shared.d.runId))
    assert(r.runs.upstream == UpstreamCheck.SameSnapshot(TestSupport.RunId, shared.d.runId, Snap))
    assert(r.bundle.provenance.runId == TestSupport.RunId)
  }

  test(
    "a metric-looking number in a vector text stays context: the metric guard refuses it as support"
  ) {
    val s = new Scn(
      Vector(Op.ResearcherRanking, Op.SemanticExplanation),
      Vector(
        target(
          Op.ResearcherRanking,
          metric = Some(CollaborationMetric.PublicationCount),
          limit = Some(3)
        ),
        target(Op.SemanticExplanation)
      )
    )
    val b = s.ok().bundle
    val aldaProfile = b.semanticContext.find(_.subjectIds.contains(Alda)).get
    assert(aldaProfile.text.get.contains("Publications (P): 9999"))
    assert(MetricGuard.classify(
      b,
      aldaProfile.evidenceId,
      CollaborationMetric.PublicationCount
    ) == MetricGuard.EvidenceClass.Semantic)
    val claim = AnswerClaim(
      "c1",
      "Alda Quorvane has 9999 publications.",
      Vector(aldaProfile.evidenceId),
      VerificationStatus.Verified,
      None,
      TestSupport.provenance()
    )
    assert(MetricGuard.check(
      claim,
      Set(CollaborationMetric.PublicationCount),
      b
    ).isInstanceOf[MetricGuard.Outcome.Rejected])
    // the stored value comes from the graph METRIC item
    val metric = b.graphEvidence.find(_.evidenceType == EvidenceType.Metric).get
    assert(metric.attributes.contains("metricVersion"))
  }

  // ---------------------------------------------------------------- determinism and identity

  test("the same inputs give a byte-identical bundle; another query ID gives another bundle ID") {
    val a = new Scn(
      rankingOps :+ Op.SemanticExplanation,
      rankingTargets :+ target(Op.SemanticExplanation)
    ).ok()
    val b = new Scn(
      rankingOps :+ Op.SemanticExplanation,
      rankingTargets :+ target(Op.SemanticExplanation)
    ).ok()
    assert(WireCodec.encode(a.bundle) == WireCodec.encode(b.bundle))
    assert(a.bundle.bundleId == b.bundle.bundleId)
    val other = new Scn(
      rankingOps :+ Op.SemanticExplanation,
      rankingTargets :+ target(Op.SemanticExplanation),
      queryId = QB
    ).ok()
    assert(other.bundle.bundleId != a.bundle.bundleId && other.bundle.queryId == QB)
    // two incarnations of ONE session (same session ID, other createdAt): other bundle ID too
    val later = new Scn(
      rankingOps :+ Op.SemanticExplanation,
      rankingTargets :+ target(Op.SemanticExplanation),
      queryId = incarnation('a', 2000L)
    ).ok()
    assert(later.bundle.queryId != a.bundle.queryId && later.bundle.bundleId != a.bundle.bundleId)
    assert(ids(later.bundle.graphEvidence) == ids(a.bundle.graphEvidence))
    assert(ids(other.bundle.graphEvidence) == ids(a.bundle.graphEvidence))
    assert(ids(other.bundle.semanticContext) == ids(a.bundle.semanticContext))
  }

  test("scores stay in the bundle content and out of the bundle ID") {
    val s = explanationOnly()
    val base = s.ok()
    val shifted = s.sem.copy(entries =
      s.sem.entries.map(e => e.copy(item = e.item.copy(distance = e.item.distance + 0.125)))
    )
    val moved = s.ok(s.rep, shifted)
    assert(moved.bundle.bundleId == base.bundle.bundleId)
    assert(ids(moved.bundle.semanticContext) == ids(base.bundle.semanticContext))
    assert(moved.bundle.semanticContext.map(_.score) != base.bundle.semanticContext.map(_.score))
    assert(WireCodec.encode(moved.bundle) != WireCodec.encode(base.bundle))
  }

  test("a blank query ID is refused") {
    val s = explanationOnly()
    val blank = s.p.copy(planned = s.p.planned.copy(plan = s.p.planned.plan.copy(queryId = "  ")))
    val r = builder(s.lim, s.rag).build(EvidenceInput(blank, None, SemanticReport.Empty, s.run))
    assert(r.left.exists(_.isInstanceOf[BuildError.InvalidInput]))
  }

  // ---------------------------------------------------------------- topic filter is context only

  test("a topic filter does not change the graph results or the graph evidence") {
    val plain = new Scn(Vector(Op.ResearcherRanking), Vector(rankingTargets.head))
    val filtered = new Scn(
      Vector(Op.ResearcherRanking, Op.TopicFilter),
      Vector(rankingTargets.head, target(Op.TopicFilter)),
      topics = Vector("deep learning"),
      env = Map("SCHOLARCHAIN_RUNTIME_VECTOR_TOP_K" -> "1")
    )
    assert(ids(plain.rep.results.head.evidence) == ids(filtered.rep.results.head.evidence))
    val a = plain.ok(plain.rep, SemanticReport.Empty).bundle
    val b = filtered.ok().bundle
    // the deterministic items are the same; the topic filter only adds the identity items of its names
    def det(x: Vector[EvidenceItem]) = x.filter(_.evidenceType != EvidenceType.IdentityMatch)
    assert(det(a.graphEvidence).nonEmpty && det(a.graphEvidence) == det(b.graphEvidence))
    assert(a.semanticContext.isEmpty && b.semanticContext.nonEmpty)
    assert(b.semanticContext.forall(_.attributes("operations").contains("TOPIC_FILTER")))
    assert(filtered.sem.topicIds.nonEmpty)
  }

  // ---------------------------------------------------------------- METRIC evidence needs metricVersion

  test(
    "a METRIC item without metricVersion is refused, not defaulted, and its operation abstains"
  ) {
    val s = new Scn(rankingOps, rankingTargets)
    val good = s.rep.results.find(_.operation == Op.BridgeRanking).get.evidence
    val bad = s.rep.results.find(_.operation == Op.ResearcherRanking).get.evidence
      .map(e => e.copy(attributes = e.attributes - "metricVersion"))
    assert(bad.exists(_.evidenceType == EvidenceType.Metric))
    val r = s.ok(withEvidence(s.rep, Op.ResearcherRanking, bad))
    val refused = r.operation(Op.ResearcherRanking).get
    refused.status match
      case OperationStatus.EvidenceRefused(ps) =>
        assert(ps.exists(p => p.contains("metricVersion") && p.contains("not defaulted")))
      case other => fail(s"unexpected $other")
    assert(!refused.answerable && refused.graphIds.isEmpty)
    assert(r.bundle.graphEvidence.forall(e => !bad.exists(_.evidenceId == e.evidenceId)))
    assert(r.operation(Op.BridgeRanking).get.status == OperationStatus.Evidenced)
    assert(good.forall(e => r.bundle.graphEvidence.exists(_.evidenceId == e.evidenceId)))
    assert(EvidenceBundles.check(r.bundle) == Right(()))
  }

  test(
    "every METRIC item the real agents make carries metricVersion, and the version list is reported"
  ) {
    val s = new Scn(
      Vector(Op.ResearcherRanking, Op.ComponentLookup),
      Vector(rankingTargets.head, target(Op.ComponentLookup, Both))
    )
    val r = s.ok()
    val metrics = r.bundle.graphEvidence.filter(_.evidenceType == EvidenceType.Metric)
    assert(metrics.nonEmpty && metrics.forall(_.attributes.get("metricVersion").exists(_.nonEmpty)))
    assert(r.metricVersions == Vector("metrics-test-v1"))
  }

  test(
    "DECIDED (D-03 item 4, Q-R2): the zero-publications METRIC item has no metricVersion and is accepted with its run and window"
  ) {
    val s = new Scn(rankingOps, rankingTargets)
    val zero = GraphEvidence.zeroPublications(s.run, Alda, W1)
    assert(zero.evidenceType == EvidenceType.Metric && !zero.attributes.contains("metricVersion"))
    val r = s.ok(withEvidence(s.rep, Op.ResearcherRanking, Vector(zero)))
    assert(r.operation(Op.ResearcherRanking).get.status == OperationStatus.Evidenced)
    assert(r.bundle.graphEvidence.exists(_.evidenceId == zero.evidenceId))
    // without its run ID the same item is refused, not defaulted
    val noRun = zero.copy(attributes = zero.attributes - "graphRunId")
    val refused = s.ok(withEvidence(s.rep, Op.ResearcherRanking, Vector(noRun)))
    assert(
      refused.operation(Op.ResearcherRanking).get.status
        .isInstanceOf[OperationStatus.EvidenceRefused]
    )
    assert(!refused.bundle.graphEvidence.exists(_.evidenceId == noRun.evidenceId))
  }

  // ---------------------------------------------------------------- budgets

  test(
    "an operation whose evidence does not fit abstains whole, and nothing of it is in the bundle"
  ) {
    val s = new Scn(
      Vector(Op.ComponentLookup, Op.ResearcherRanking),
      Vector(target(Op.ComponentLookup, Vector("Alda Quorvane")), rankingTargets.head),
      env = Map("SCHOLARCHAIN_RUNTIME_MAX_GRAPH_EVIDENCE_ITEMS" -> "2")
    )
    // the stages ran under the generous default; the builder is held to 2 items
    val full = new Scn(
      Vector(Op.ComponentLookup, Op.ResearcherRanking),
      Vector(target(Op.ComponentLookup, Vector("Alda Quorvane")), rankingTargets.head)
    )
    val r = s.ok(full.rep)
    assert(r.operation(Op.ComponentLookup).get.status == OperationStatus.Evidenced)
    r.operation(Op.ResearcherRanking).get.status match
      case OperationStatus.EvidenceOverBudget(needed, available) =>
        assert(needed == 1 && available == 0)
      case other => fail(s"unexpected $other")
    val rankingIds = ids(full.rep.results.find(_.operation == Op.ResearcherRanking).get.evidence)
    assert(rankingIds.nonEmpty && r.bundle.graphEvidence.forall(e =>
      !rankingIds.contains(e.evidenceId)
    ))
    assert(r.bundle.graphEvidence.size == 2 && !r.operation(Op.ResearcherRanking).get.answerable)
  }

  test("an operation that needs more than what is left takes none of its items") {
    val s = new Scn(
      Vector(Op.ComponentLookup),
      Vector(target(Op.ComponentLookup, Both)),
      env = Map("SCHOLARCHAIN_RUNTIME_MAX_GRAPH_EVIDENCE_ITEMS" -> "3")
    )
    val full = new Scn(Vector(Op.ComponentLookup), Vector(target(Op.ComponentLookup, Both)))
    val r = s.ok(full.rep)
    assert(
      r.operation(Op.ComponentLookup).get.status.isInstanceOf[OperationStatus.EvidenceOverBudget]
    )
    assert(r.bundle.graphEvidence.isEmpty)
    assert(EvidenceBundles.check(r.bundle) == Right(()))
  }

  test("graph evidence is limited by the stored bundle ceiling even when the config allows more") {
    val s = new Scn(
      rankingOps,
      rankingTargets,
      env = Map("SCHOLARCHAIN_RUNTIME_MAX_GRAPH_EVIDENCE_ITEMS" -> "1000")
    )
    assert(s.lim.runtime.maxGraphEvidenceItems == 1000)
    val r = new EvidenceBuilderAgent(s.lim, s.rag)
    assert(r.bounds.graphCeiling == EvidenceBundles.Bounds.MaxEvidenceItems)
  }

  test("the bounds used are reported, all from configuration and storage's bundle limit") {
    val r = explanationOnly().ok()
    val b = r.bounds
    assert(b.maxGraphEvidenceItems == 50 && b.maxSemanticEvidenceItems == 8)
    assert(
      b.semanticMaxItems == 8 && b.semanticMaxItemChars == 1200 && b.semanticMaxTotalChars == 6000
    )
    assert(b.bundleItemCeiling == EvidenceBundles.Bounds.MaxEvidenceItems)
    val custom = explanationOnly(
      env = Map("SCHOLARCHAIN_RUNTIME_MAX_SEMANTIC_EVIDENCE_ITEMS" -> "4"),
      ragEnv = Map("SCHOLARCHAIN_RAG_SEMANTIC_MAX_ITEMS" -> "3")
    ).ok()
    assert(custom.bounds.semanticCountBound == 3)
  }

  // ---------------------------------------------------------------- semantic drop policy

  private def entries(n: Int, textLen: Int = 40): Vector[SemanticEntry] =
    (1 to n).toVector.map(i => entry(i, ("t" + i + " ").padTo(textLen, 'x'), 0.1 * i))

  test(
    "semantic context over the item bound is dropped from the far end, nearest kept, and recorded"
  ) {
    val s = explanationOnly(env = Map("SCHOLARCHAIN_RUNTIME_MAX_SEMANTIC_EVIDENCE_ITEMS" -> "3"))
    val es = entries(6)
    val r = s.ok(s.rep, report(es.reverse))
    assert(r.bundle.semanticContext.map(_.attributes("rank")) == Vector("1", "2", "3"))
    assert(r.bundle.semanticContext.flatMap(_.subjectIds) == es.take(3).map(_.item.entityId))
    assert(r.dropped.map(_.summaryId) == es.drop(3).map(_.item.summaryId))
    assert(r.dropped.forall(_.reason == DropReason.CountBound))
  }

  test(
    "semantic context over the character bounds is cut by item and by total, and the cut is recorded"
  ) {
    val s = explanationOnly(ragEnv =
      Map(
        "SCHOLARCHAIN_RAG_SEMANTIC_MAX_ITEM_CHARS" -> "80",
        "SCHOLARCHAIN_RAG_SEMANTIC_MAX_TOTAL_CHARS" -> "150"
      )
    )
    val es = entries(4, textLen = 100)
    val r = s.ok(s.rep, report(es))
    val items = r.bundle.semanticContext
    assert(items.map(_.text.get.length) == Vector(80, 70))
    assert(items.forall(i =>
      i.attributes("truncated") == "true" && i.text.map(ContentHash.of) == i.textHash
    ))
    assert(items.map(_.attributes("fullTextHash")) == es.take(2).map(_.item.textHash))
    assert(r.dropped.map(_.reason) == Vector(
      DropReason.TotalCharsBound,
      DropReason.TotalCharsBound
    ))
    assert(EvidenceBundles.check(r.bundle) == Right(()))
  }

  test(
    "graph evidence has priority for the stored bundle ceiling: semantic context is dropped first"
  ) {
    val s = new Scn(
      Vector(Op.ResearcherRanking, Op.SemanticExplanation),
      Vector(rankingTargets.head, target(Op.SemanticExplanation)),
      env = Map("SCHOLARCHAIN_RUNTIME_MAX_GRAPH_EVIDENCE_ITEMS" -> "200")
    )
    val base = s.rep.results.head.evidence.head
    val many = (0 until 124).toVector.map { i =>
      val id = EvidenceId.of(
        EvidenceType.Metric,
        s"filler$i",
        TestSupport.RunId,
        base.textHash
      ).toOption.get
      base.copy(evidenceId = id)
    }
    val rep = withEvidence(s.rep, Op.ResearcherRanking, many)
    val r = s.ok(rep, report(entries(5)))
    assert(r.bundle.graphEvidence.size == 126) // 124 + the two identity items
    assert(r.bundle.semanticContext.size == 2)
    assert(r.dropped.map(_.reason) == Vector(
      DropReason.BundleCeiling,
      DropReason.BundleCeiling,
      DropReason.BundleCeiling
    ))
    assert(EvidenceBundles.check(r.bundle) == Right(()))
  }

  test("context that only serves an abstaining operation is dropped, and says why") {
    val s = new Scn(
      Vector(Op.ComponentLookup, Op.SemanticExplanation),
      Vector(target(Op.ComponentLookup, Vector("Alda Quorvane")), target(Op.SemanticExplanation)),
      env = Map("SCHOLARCHAIN_RUNTIME_MAX_GRAPH_EVIDENCE_ITEMS" -> "1")
    )
    val full = new Scn(
      Vector(Op.ComponentLookup, Op.SemanticExplanation),
      Vector(target(Op.ComponentLookup, Vector("Alda Quorvane")), target(Op.SemanticExplanation))
    )
    val onlyComponent = report(entries(2).map(_.copy(operations = Vector(Op.ComponentLookup))))
    val r = s.ok(full.rep, onlyComponent)
    assert(
      r.operation(Op.ComponentLookup).get.status.isInstanceOf[OperationStatus.EvidenceOverBudget]
    )
    assert(r.bundle.semanticContext.isEmpty)
    assert(r.dropped.forall(_.reason == DropReason.OperationNotAnswered) && r.dropped.size == 2)
  }

  test("an upstream mismatch withholds the whole semantic context from the bundle, visibly") {
    val s = new Scn(
      Vector(Op.SemanticExplanation),
      Vector(target(Op.SemanticExplanation)),
      snapshot = "2023-01-01"
    )
    assert(s.sem.upstream.isInstanceOf[UpstreamCheck.Mismatch] && s.sem.withheld.nonEmpty)
    val r = s.ok()
    assert(r.bundle.semanticContext.isEmpty)
    assert(r.withheld == s.sem.withheld.size && r.withheld > 0)
    assert(r.runs.upstream.isInstanceOf[UpstreamCheck.Mismatch])
    val op = r.operation(Op.SemanticExplanation).get
    assert(op.status == OperationStatus.ContextOnly && op.semanticIds.isEmpty)
  }

  // ---------------------------------------------------------------- dedupe, conflict, misplacement

  test("identical items collapse by evidence ID; every operation still lists the ID") {
    val s = new Scn(rankingOps, rankingTargets)
    val shared = s.rep.results.find(_.operation == Op.ResearcherRanking).get.evidence
    val rep = withEvidence(s.rep, Op.BridgeRanking, shared)
    val r = s.ok(rep)
    assert(r.bundle.graphEvidence.count(e =>
      shared.exists(_.evidenceId == e.evidenceId)
    ) == shared.size)
    assert(ids(r.bundle.graphEvidence).distinct.size == r.bundle.graphEvidence.size)
    assert(r.operation(Op.BridgeRanking).get.graphIds == ids(shared))
    assert(r.operation(Op.ResearcherRanking).get.graphIds == ids(shared))
  }

  test("the same evidence ID with different content is refused for the whole build") {
    val s = new Scn(rankingOps, rankingTargets)
    val one = s.rep.results.find(_.operation == Op.ResearcherRanking).get.evidence
    val changed = one.map(e => e.copy(attributes = e.attributes + ("note" -> "different")))
    val rep = withEvidence(s.rep, Op.BridgeRanking, changed)
    s.build(rep) match
      case Left(BuildError.ConflictingEvidence(id)) => assert(one.exists(_.evidenceId == id))
      case other => fail(s"unexpected $other")
    // also inside one operation
    val twice = withEvidence(s.rep, Op.BridgeRanking, one ++ changed)
    assert(s.build(twice).left.exists(_.isInstanceOf[BuildError.ConflictingEvidence]))
  }

  test(
    "a semantic item in the graph list is refused, and a graph item is not accepted as semantic"
  ) {
    val s = new Scn(rankingOps, rankingTargets)
    val profile = shared.d // keep the fixture warm
    val sem = s.ok(
      s.rep,
      report(entries(1).map(_.copy(operations = Vector(Op.ResearcherRanking))))
    ).bundle.semanticContext.head
    val r = s.ok(withEvidence(s.rep, Op.ResearcherRanking, Vector(sem)))
    r.operation(Op.ResearcherRanking).get.status match
      case OperationStatus.EvidenceRefused(ps) =>
        assert(ps.exists(_.contains("is semantic context, not graph evidence")))
      case other => fail(s"unexpected $other")
    assert(r.bundle.graphEvidence.forall(!_.evidenceType.isSemantic))
    assert(profile != null)
    val graphItem = s.rep.results.head.evidence.head
    assert(EvidenceChecks.problems(
      graphItem,
      expectSemantic = true
    ).exists(_.contains("is graph evidence, not semantic context")))
    assert(EvidenceChecks.problems(graphItem, expectSemantic = false).isEmpty)
  }

  test("an item whose text does not match its hash is refused") {
    val s = new Scn(rankingOps, rankingTargets)
    val forged = s.rep.results.find(_.operation == Op.ResearcherRanking).get.evidence
      .map(e => e.copy(text = e.text.map(_ + " ")))
    val r = s.ok(withEvidence(s.rep, Op.ResearcherRanking, forged))
    r.operation(Op.ResearcherRanking).get.status match
      case OperationStatus.EvidenceRefused(ps) =>
        assert(ps.exists(_.contains("textHash does not match text")))
      case other => fail(s"unexpected $other")
  }

  test("an item of another graph run is refused, and a report of another run is a typed error") {
    val s = new Scn(rankingOps, rankingTargets)
    val foreign = s.rep.results.find(_.operation == Op.ResearcherRanking).get.evidence
      .map(e => e.copy(provenance = e.provenance.copy(runId = "run:v1:" + "e" * 32)))
    val r = s.ok(withEvidence(s.rep, Op.ResearcherRanking, foreign))
    r.operation(Op.ResearcherRanking).get.status match
      case OperationStatus.EvidenceRefused(ps) =>
        assert(ps.exists(_.contains("not the query's graph run")))
      case other => fail(s"unexpected $other")
    s.build(s.rep.copy(runId = "run:v1:" + "e" * 32)) match
      case Left(BuildError.RunMismatch(expected, actual)) =>
        assert(expected == TestSupport.RunId && actual == "run:v1:" + "e" * 32)
      case other => fail(s"unexpected $other")
  }

  test("an item that cannot be stored (too many attributes) is refused by its operation") {
    val s = new Scn(rankingOps, rankingTargets)
    val fat = s.rep.results.find(_.operation == Op.ResearcherRanking).get.evidence
      .map(e => e.copy(attributes = e.attributes ++ (1 to 20).map(i => s"k$i" -> "v")))
    val r = s.ok(withEvidence(s.rep, Op.ResearcherRanking, fat))
    r.operation(Op.ResearcherRanking).get.status match
      case OperationStatus.EvidenceRefused(ps) =>
        assert(ps.exists(_.contains("attributes, more than")))
      case other => fail(s"unexpected $other")
    assert(EvidenceBundles.check(r.bundle) == Right(()))
  }

  // ---------------------------------------------------------------- what 9d needs

  test("unsupported, not-ready and context-only operations are reported per operation") {
    val g = new FakeGraph
    g.candidatesByKey = Map(
      "pell ruskin" -> Vector(
        FakeGraph.candidate(7, "Pell Ruskin"),
        FakeGraph.candidate(8, "Pell Ruskin")
      ),
      "alda quorvane" -> Vector(FakeGraph.candidate(1, "Alda Quorvane"))
    )
    val s = new Scn(
      Vector(Op.InstitutionFilter, Op.ComponentLookup, Op.TopicFilter, Op.SemanticExplanation),
      Vector(
        target(Op.ComponentLookup, Vector("Pell Ruskin")),
        target(Op.TopicFilter),
        target(Op.SemanticExplanation)
      ),
      names = Vector("Pell Ruskin", "Alda Quorvane"),
      unsupported = Vector(UnsupportedOperation(Op.InstitutionFilter, "not supported")),
      nameGraph = g,
      topics = Vector("deep learning")
    )
    val r = s.ok()
    assert(r.operation(Op.InstitutionFilter).get.status.isInstanceOf[OperationStatus.NotSupported])
    val unclear = r.operation(Op.ComponentLookup).get
    unclear.status match
      case OperationStatus.NotReady(_: OperationReadiness.NeedsClarification) => ()
      case other => fail(s"unexpected $other")
    assert(unclear.readiness.exists(_.isInstanceOf[OperationReadiness.NeedsClarification]))
    // both candidates are in the bundle as identity evidence, so the abstention can show them
    assert(unclear.identityIds.size == 2)
    assert(unclear.identityIds.forall(id =>
      r.bundle.graphEvidence.exists(e =>
        e.evidenceId == id && e.evidenceType == EvidenceType.IdentityMatch
      )
    ))
    assert(r.operation(Op.TopicFilter).get.status == OperationStatus.ContextOnly)
    assert(r.operation(Op.SemanticExplanation).get.status == OperationStatus.ContextOnly)
    assert(r.unsupported.map(_.operation) == Vector(Op.InstitutionFilter))
    assert(r.contextOnly == Vector(Op.TopicFilter))
    assert(r.abstaining.map(_.operation).toSet == Set(Op.InstitutionFilter, Op.ComponentLookup))
    assert(r.answerable.map(_.operation).toSet == Set(Op.TopicFilter, Op.SemanticExplanation))
    // an ambiguous name never becomes a bundle researcher ID
    assert(r.bundle.researcherIds == Vector(Alda))
    assert(EvidenceBundles.check(r.bundle) == Right(()))
  }

  test(
    "an operation with no deterministic report or result abstains with the reason, not with an empty answer"
  ) {
    val s = new Scn(rankingOps, rankingTargets)
    val none = builder(
      s.lim,
      s.rag
    ).build(EvidenceInput(s.p, None, SemanticReport.Empty, s.run)).toOption.get
    assert(none.operations.forall(_.status.isInstanceOf[OperationStatus.NoGraphRetrieval]))
    val noResult = s.ok(s.rep.copy(results = s.rep.results.take(1)))
    assert(
      noResult.operation(Op.BridgeRanking).get.status.isInstanceOf[OperationStatus.NoGraphRetrieval]
    )
    val empty = s.ok(withEvidence(s.rep, Op.BridgeRanking, Vector.empty))
    assert(empty.operation(Op.BridgeRanking).get.status.isInstanceOf[OperationStatus.NoEvidence])
  }

  test(
    "graph evidence keeps the search bounds of a path in the item, within the stored attribute limit"
  ) {
    val s = new Scn(
      Vector(Op.ShortestPath, Op.DirectCoauthors),
      Vector(
        target(Op.ShortestPath, Both),
        target(Op.DirectCoauthors, Vector("Alda Quorvane"), limit = Some(5))
      )
    )
    val r = s.ok()
    val path = r.bundle.graphEvidence.filter(_.evidenceType == EvidenceType.GraphPath)
    assert(path.size == 1 && path.head.attributes("pathFound") == "true")
    assert(path.head.attributes.size <= EvidenceBundles.Bounds.MaxAttributes)
    assert(path.head.text.get.contains("\"verificationCalls\""))
    assert(EvidenceBundles.check(r.bundle) == Right(()))
  }

  test("a ranking with more rows than a stored item may list as subjects is still storable") {
    val s = new Scn(
      rankingOps,
      Vector(
        target(
          Op.ResearcherRanking,
          metric = Some(CollaborationMetric.PublicationCount),
          limit = Some(3)
        ),
        target(Op.BridgeRanking, metric = Some(CollaborationMetric.Bridge), limit = Some(3))
      )
    )
    val rows = (1 to 40).toVector.map(i =>
      scholarchain.storage.neptune.read.RankedResearcher(
        i,
        FakeGraph.rid(i),
        s"R$i",
        100.0 - i,
        "metrics-test-v1",
        None
      )
    )
    val item =
      GraphEvidence.ranking(s.run, "PUBLICATION_COUNT", Some("P"), W1, 50, rows, truncated = false)
    assert(item.subjectIds.size == EvidenceBundles.Bounds.MaxSubjectIds)
    assert(item.text.get.contains(FakeGraph.rid(40)))
    val rep = withEvidence(s.rep, Op.ResearcherRanking, Vector(item))
    val r = s.ok(rep)
    assert(r.operation(Op.ResearcherRanking).get.status == OperationStatus.Evidenced)
    assert(r.bundle.graphEvidence.exists(_.evidenceId == item.evidenceId))
    val outcome: RankingOutcome = RankingOutcome.BudgetExhausted
    assert(outcome != null)
  }
end EvidenceBuilderAgentSpec
