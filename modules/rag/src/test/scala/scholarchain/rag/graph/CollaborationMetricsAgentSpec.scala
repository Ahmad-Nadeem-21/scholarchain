package scholarchain.rag.graph

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{CollaborationMetric as Metric, EvidenceType, QueryOperation as Op}
import scholarchain.rag.graph.GraphFake.*
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.read.GraphQueryLimits

class CollaborationMetricsAgentSpec extends AnyFunSuite:

  private val agent = new CollaborationMetricsAgent

  private def rank(
      g: GraphFake,
      op: Op = Op.ResearcherRanking,
      metric: Option[Metric] = Some(Metric.PublicationCount),
      windows: Vector[scholarchain.core.model.YearWindow] = Vector(W1),
      limit: Option[Int] = None,
      budget: Int = 1000
  ): (RankingResult, RetrievalContext) =
    val ctx = context(g, evidenceBudget = budget)
    val r = agent.retrieve(
      plan(op, windows = windows, metric = metric, resultLimit = limit),
      ready(op),
      ctx
    )
    (r.asInstanceOf[RankingResult], ctx)

  private def ranked(r: RankingResult): RankingOutcome.Ranked = r.outcome match
    case x: RankingOutcome.Ranked => x
    case other => fail(s"not ranked: $other")

  private def rankingGraph(): GraphFake =
    val g = new GraphFake
    g.addResearcher(1, "Alda Quorvane", Vector(metrics(W1, p = 10, c = 7, bridge = Some(0.9))))
    g.addResearcher(2, "Sered Vask", Vector(metrics(W1, p = 7, c = 9, bridge = Some(0.1))))
    g.addResearcher(3, "Tamar Quill", Vector(metrics(W1, p = 7, c = 2, bridge = Some(0.5))))
    g.addResearcher(
      4,
      "Pell Ruskin",
      Vector(metrics(W1, p = 3, c = 1, bridge = None, coreness = None))
    )
    g

  // ---------------------------------------------------------------- rankings

  test("a ranking asks the port with the target's metric, window and limit and keeps truncation") {
    val g = rankingGraph()
    val (r, ctx) = rank(g, limit = Some(3))
    val x = ranked(r)
    assert(x.metric == Metric.PublicationCount && x.window == W1 && x.limit == 3)
    assert(x.rows.map(_.researcherId) == Vector(rid(1), rid(2), rid(3)))
    assert(x.rows.map(_.position) == Vector(1, 2, 3))
    assert(x.truncated, "a fourth researcher has the metric, so the list is cut")
    assert(g.rankQueries.map(q => (q.metric, q.window, q.limit)) == Vector((
      Metric.PublicationCount,
      W1,
      3
    )))
    assert(ctx.calls == 1)
  }

  test("equal values keep distinct positions and are ordered by researcher ID") {
    val (r, _) = rank(rankingGraph())
    val rows = ranked(r).rows
    assert(rows.map(_.researcherId) == Vector(rid(1), rid(2), rid(3), rid(4)))
    assert(rows.map(_.value) == Vector(10.0, 7.0, 7.0, 3.0))
    assert(rows.map(_.position) == Vector(1, 2, 3, 4))
    assert(!ranked(r).truncated)
  }

  test("a target without a result limit uses the plan's graph limit") {
    val g = rankingGraph()
    rank(g, limit = None)
    assert(g.rankQueries.head.limit == plan(Op.ResearcherRanking).limits.graphLimit)
  }

  test("every rankable metric is asked for as itself and its stored value is returned") {
    val expected: Map[Metric, Double] = Map(
      Metric.PublicationCount -> 10.0,
      Metric.DistinctCoauthorCount -> 9.0,
      Metric.TotalCoauthorOccurrences -> 9.0,
      Metric.AverageCoauthorsPerPaper -> 2.5,
      Metric.MaximumCoauthorsOnOnePaper -> 4.0,
      Metric.WeightedDegree -> 6.0,
      Metric.Bridge -> 0.9,
      Metric.KCore -> 3.0
    )
    expected.foreach { (metric, top) =>
      val g = rankingGraph()
      val (r, _) = rank(g, metric = Some(metric))
      assert(g.rankQueries.head.metric == metric, metric)
      assert(ranked(r).rows.head.value == top, metric)
    }
  }

  test("a metric the port cannot rank is the port's typed refusal, never a guess") {
    val g = rankingGraph()
    g.failing = Map("rankByMetric" -> StorageError.InvalidArgument("not rankable"))
    val (r, _) = rank(g, metric = Some(Metric.Community))
    assert(r.outcome.isInstanceOf[RankingOutcome.Failed])
    assert(r.evidence.isEmpty)
  }

  test(
    "a bridge ranking without a metric uses BRIDGE, carries the method, and skips researchers without a score"
  ) {
    val g = rankingGraph()
    val (r, _) = rank(g, op = Op.BridgeRanking, metric = None)
    val x = ranked(r)
    assert(x.metric == Metric.Bridge)
    assert(x.rows.map(_.researcherId) == Vector(rid(1), rid(3), rid(2)))
    assert(x.rows.forall(_.bridgeMethod.contains("betweenness-test-v1")))
    assert(!x.rows.exists(_.researcherId == rid(4)), "a missing score is not a row with 0")
  }

  test("a ranking item is one METRIC evidence item with the stored metric version") {
    val g = rankingGraph()
    val (r, _) = rank(g, limit = Some(3))
    val x = ranked(r)
    val e = r.evidence.head
    assert(r.evidence.size == 1 && e.evidenceId == x.evidenceId)
    assert(e.evidenceType == EvidenceType.Metric && e.score.isEmpty && e.graphPath.isEmpty)
    assert(e.attributes("metricVersion") == "metrics-test-v1")
    assert(e.attributes("truncated") == "true" && e.attributes("limit") == "3")
    assert(e.attributes("graphRunId") == g.runId && e.provenance.runId == g.runId)
    assert(e.provenance.policyVersion.contains("metrics-test-v1"))
    val rows = ujson.read(e.text.get)("rows").arr
    assert(rows.map(_("researcherId").str).toVector == Vector(rid(1), rid(2), rid(3)))
    assert(rows.map(_("value").num).toVector == Vector(10.0, 7.0, 7.0))
    assert(e.subjectIds == Vector(rid(1), rid(2), rid(3)))
  }

  test("an empty ranking is stated as empty, with no invented metric version") {
    val g = new GraphFake
    val (r, _) = rank(g)
    val x = ranked(r)
    assert(x.rows.isEmpty && !x.truncated)
    assert(!r.evidence.head.attributes.contains("metricVersion"))
    assert(r.evidence.head.attributes("rowCount") == "0")
  }

  test("a ranking without a window makes no call; a window the run does not serve is typed") {
    val g = rankingGraph()
    val (none, c1) = rank(g, windows = Vector.empty)
    assert(none.outcome == RankingOutcome.WindowNotGiven && c1.calls == 0 && none.evidence.isEmpty)
    val (off, _) = rank(g, windows = Vector(W3))
    off.outcome match
      case RankingOutcome.NotServed(w, served) =>
        assert(w == W3 && served == Vector(W1.key, W2.key))
      case other => fail(s"unexpected $other")
    assert(off.evidence.isEmpty)
  }

  test("store failures are typed: transient after retries, invalid, and a throwing port") {
    val g = rankingGraph()
    g.failing = Map("rankByMetric" -> StorageError.Transient("throttled"))
    assert(rank(
      g
    )._1.outcome.asInstanceOf[RankingOutcome.Failed].error.isInstanceOf[RetrievalError.Unavailable])
    g.failing = Map("rankByMetric" -> StorageError.Invalid("rows", Vector("bad")))
    assert(rank(
      g
    )._1.outcome.asInstanceOf[RankingOutcome.Failed].error.isInstanceOf[RetrievalError.Invalid])
    g.failing = Map.empty
    g.throwOn = Some("rankByMetric")
    assert(rank(g)._1.outcome.asInstanceOf[RankingOutcome.Failed].error.message.contains("threw"))
  }

  test("a ranking that does not answer the request is refused") {
    val g = rankingGraph()
    val bad = new scholarchain.storage.neptune.read.GraphReadPort:
      export g.{researcher, coauthors, coauthorEdge, neighbourhood, candidatesByNormalizedName}
      def rankByMetric(q: scholarchain.storage.neptune.read.RankByMetricQuery) =
        Right(
          scholarchain.storage.neptune.read.RankedResearchers(
            Metric.WeightedDegree,
            q.window,
            q.limit,
            Vector.empty,
            false
          )
        )
    val ctx = RetrievalContext
      .open(
        GraphSession.of(bad, g.runId, Vector(W1.key)),
        Run.copy(runId = g.runId),
        limits(),
        new EvidenceBudget(10)
      )
      .toOption.get
    val r = agent.retrieve(
      plan(Op.ResearcherRanking, metric = Some(Metric.PublicationCount)),
      ready(Op.ResearcherRanking),
      ctx
    ).asInstanceOf[RankingResult]
    assert(r.outcome.isInstanceOf[RankingOutcome.Failed] && r.evidence.isEmpty)
  }

  test("an exhausted evidence budget makes no call") {
    val g = rankingGraph()
    val (r, ctx) = rank(g, budget = 0)
    assert(r.outcome == RankingOutcome.BudgetExhausted && ctx.calls == 0)
  }

  test("a ranking operation without any metric in the plan is a typed non-answer") {
    val g = rankingGraph()
    val (r, ctx) = rank(g, metric = None)
    assert(r.outcome.isInstanceOf[RankingOutcome.NoMetric] && ctx.calls == 0)
  }

  // ---------------------------------------------------------------- researcher metrics

  private def one(
      g: GraphFake,
      op: Op,
      ids: Vector[String],
      windows: Vector[scholarchain.core.model.YearWindow],
      budget: Int = 1000
  ) =
    val ctx = context(g, evidenceBudget = budget)
    val r = agent.retrieve(plan(op, ids, windows), ready(op, ids*), ctx)
    (r.asInstanceOf[ResearcherMetricsResult], ctx)

  private def found(r: ResearcherMetricsResult, i: Int = 0): ResearcherOutcome.Found =
    r.researchers(i) match
      case f: ResearcherOutcome.Found => f
      case other => fail(s"not found: $other")

  test("maximum team size returns M, its work IDs and the oversize count as METRIC evidence") {
    val g = new GraphFake
    val works = Vector("scw:v1:" + "b" * 32, "scw:v1:" + "c" * 32)
    g.addResearcher(
      1,
      "Alda Quorvane",
      Vector(metrics(W1, m = 7, maxTeamWorkIds = works, oversize = 1))
    )
    val (r, ctx) = one(g, Op.MaximumTeamSize, Vector(rid(1)), Vector(W1))
    val cell = found(r).cells.head.asInstanceOf[WindowCell.Measured]
    assert(cell.metrics.maximumCoauthorsOnOnePaper == 7 && cell.metrics.maximumTeamWorkIds == works)
    assert(r.groups == Vector(MeasureGroup.MaximumTeam) && ctx.calls == 1)
    val e = r.evidence.head
    assert(e.evidenceId == cell.evidenceIds(MeasureGroup.MaximumTeam))
    assert(e.evidenceType == EvidenceType.Metric)
    assert(e.attributes("maximumCoauthorsOnOnePaper") == "7")
    assert(e.attributes("maximumTeamWorkIds") == works.mkString(","))
    assert(
      e.attributes("oversizeWorkCount") == "1" && e.attributes("metricVersion") == "metrics-test-v1"
    )
  }

  test("a researcher with no row in a served window has P = 0, stated as evidence") {
    val g = new GraphFake
    g.addResearcher(1, "Alda Quorvane", Vector(metrics(W2)))
    val (r, _) = one(g, Op.TemporalComparison, Vector(rid(1)), Vector(W1, W2))
    val cells = found(r).cells
    cells.head match
      case WindowCell.NoPublications(w, evId) =>
        assert(w == W1)
        val e = r.evidence.find(_.evidenceId == evId).get
        assert(e.attributes("publicationCount") == "0")
        assert(e.attributes("evidenceKind") == "ZERO_PUBLICATIONS")
        assert(e.evidenceType == EvidenceType.Metric)
        assert(e.text.get.contains("no metrics row"))
      case other => fail(s"unexpected $other")
    assert(cells(1).isInstanceOf[WindowCell.Measured])
  }

  test("a window the run does not serve is typed, not zero and not defaulted") {
    val g = new GraphFake
    g.addResearcher(1, "Alda Quorvane", Vector(metrics(W1)))
    val (r, _) = one(g, Op.TemporalComparison, Vector(rid(1)), Vector(W1, W3))
    found(r).cells(1) match
      case WindowCell.NotServed(w, served) =>
        assert(w == W3 && served == Vector(W1.key, W2.key))
      case other => fail(s"unexpected $other")
    assert(r.evidence.forall(!_.text.exists(_.contains("2010"))))
  }

  test("a plan without a window reads nothing and assumes no window") {
    val g = new GraphFake
    g.addResearcher(1, "Alda Quorvane", Vector(metrics(W1)))
    val (r, ctx) = one(g, Op.MaximumTeamSize, Vector(rid(1)), Vector.empty)
    assert(r.researchers == Vector(ResearcherOutcome.WindowNotGiven(rid(1))))
    assert(ctx.calls == 0 && r.evidence.isEmpty)
  }

  test("a researcher the graph does not hold is NotInGraph") {
    val g = new GraphFake
    val (r, _) = one(g, Op.MaximumTeamSize, Vector(rid(9)), Vector(W1))
    assert(r.researchers == Vector(ResearcherOutcome.NotInGraph(rid(9))) && r.evidence.isEmpty)
  }

  test("an operation without a researcher says so") {
    val g = new GraphFake
    val (r, ctx) = one(g, Op.MaximumTeamSize, Vector.empty, Vector(W1))
    assert(r.researchers.isEmpty && r.notes.nonEmpty && ctx.calls == 0)
  }

  test("optional measures the run did not produce are 'not computed', never 0") {
    val g = new GraphFake
    g.addResearcher(
      1,
      "Alda Quorvane",
      Vector(metrics(
        W1,
        bridge = None,
        bridgeMethod = None,
        coreness = None,
        community = None,
        communitySize = None
      ))
    )
    val (r, _) = one(g, Op.TemporalComparison, Vector(rid(1)), Vector(W1, W2))
    val structure = r.evidence.find(_.attributes.get("measureGroup").contains("structure")).get
    assert(structure.evidenceType == EvidenceType.Metric)
    assert(
      !structure.attributes.contains("bridgeScore") && !structure.attributes.contains("coreness")
    )
    assert(structure.attributes("notComputed") == "bridgeScore,bridgeMethod,coreness")
    val json = ujson.read(structure.text.get)
    assert(json("bridgeScore") == ujson.Null && json("coreness") == ujson.Null)
    val community = r.evidence.find(_.attributes.get("measureGroup").contains("community")).get
    assert(community.evidenceType == EvidenceType.Community)
    assert(community.attributes("communityAssignmentComputed") == "false")
    assert(!community.attributes.contains("communityId"))
    assert(ujson.read(community.text.get)("communityId") == ujson.Null)
  }

  test("a temporal comparison reads each window for each researcher, side by side") {
    val g = new GraphFake
    g.addResearcher(
      1,
      "Alda Quorvane",
      Vector(metrics(W1, p = 5, c = 3, w = 6.0), metrics(W2, p = 8, c = 2, w = 4.5))
    )
    g.addResearcher(2, "Sered Vask", Vector(metrics(W1, p = 1), metrics(W2, p = 2)))
    val (r, ctx) = one(g, Op.TemporalComparison, Vector(rid(1), rid(2)), Vector(W1, W2))
    assert(ctx.calls == 4)
    assert(r.windows == Vector(W1, W2) && r.groups == CollaborationMetricsAgent.TemporalGroups)
    val cells = found(r).cells.map(_.asInstanceOf[WindowCell.Measured])
    assert(cells.map(_.window) == Vector(W1, W2))
    assert(cells.map(_.metrics.publicationCount) == Vector(5L, 8L))
    assert(r.evidence.size == 2 * 2 * 4)
    assert(r.evidence.forall(_.score.isEmpty))
    assert(r.evidence.map(_.evidenceId).distinct.size == r.evidence.size)
  }

  test(
    "a difference is derived arithmetic on two cited stored values, labelled, and not evidence"
  ) {
    val g = new GraphFake
    g.addResearcher(
      1,
      "Alda Quorvane",
      Vector(metrics(W1, p = 5, c = 3, w = 6.0), metrics(W2, p = 8, c = 2, w = 4.5))
    )
    val (r, _) = one(g, Op.TemporalComparison, Vector(rid(1)), Vector(W1, W2))
    val cells = found(r).cells.map(_.asInstanceOf[WindowCell.Measured])
    val p = r.differences.find(_.measure == "publicationCount").get
    assert(p.fromValue == 5.0 && p.toValue == 8.0 && p.difference == 3.0)
    assert(p.fromWindow == W1 && p.toWindow == W2)
    assert(p.fromEvidenceId == cells(0).evidenceIds(MeasureGroup.Collaboration))
    assert(p.toEvidenceId == cells(1).evidenceIds(MeasureGroup.Collaboration))
    assert(p.label.contains("derived arithmetic") && p.label.contains("not a stored metric"))
    assert(r.differences.find(_.measure == "weightedDegree").get.difference == -1.5)
    // the six collaboration measures plus the stored bridge score and coreness (decision D-02)
    assert(r.differences.map(_.measure).distinct.size == 8)
    assert(r.evidence.forall(e => !e.attributes.contains("difference")))
    assert(!r.evidence.exists(_.text.exists(_.contains("difference"))))
  }

  test("bridge score and coreness are differenced by code from the two cited Structure items") {
    val g = new GraphFake
    g.addResearcher(
      1,
      "Alda Quorvane",
      Vector(
        metrics(W1, bridge = Some(0.25), coreness = Some(3)),
        metrics(W2, bridge = Some(0.7125), coreness = Some(5))
      )
    )
    val (r, _) = one(g, Op.TemporalComparison, Vector(rid(1)), Vector(W1, W2))
    val cells = found(r).cells.map(_.asInstanceOf[WindowCell.Measured])
    val b = r.differences.find(_.measure == "bridgeScore").get
    assert(b.fromValue == 0.25 && b.toValue == 0.7125 && b.difference == 0.7125 - 0.25)
    assert(b.fromEvidenceId == cells(0).evidenceIds(MeasureGroup.Structure))
    assert(b.toEvidenceId == cells(1).evidenceIds(MeasureGroup.Structure))
    assert(r.differences.find(_.measure == "coreness").get.difference == 2.0)
  }

  test("a bridge score or coreness not computed in one window is not differenced") {
    val g = new GraphFake
    g.addResearcher(
      1,
      "Alda Quorvane",
      Vector(
        metrics(W1, bridge = Some(0.25), coreness = None),
        metrics(W2, bridge = None, coreness = Some(5))
      )
    )
    val (r, _) = one(g, Op.TemporalComparison, Vector(rid(1)), Vector(W1, W2))
    assert(!r.differences.exists(d => d.measure == "bridgeScore" || d.measure == "coreness"))
    assert(r.differences.exists(_.measure == "publicationCount"))
  }

  test("with P = 0 in one window only publicationCount is differenced") {
    val g = new GraphFake
    g.addResearcher(1, "Alda Quorvane", Vector(metrics(W2, p = 4)))
    val (r, _) = one(g, Op.TemporalComparison, Vector(rid(1)), Vector(W1, W2))
    assert(r.differences.map(_.measure) == Vector("publicationCount"))
    val d = r.differences.head
    assert(d.fromValue == 0.0 && d.toValue == 4.0 && d.difference == 4.0)
    assert(d.fromEvidenceId != d.toEvidenceId)
  }

  test("no difference is shown when a window was not measured") {
    val g = new GraphFake
    g.addResearcher(1, "Alda Quorvane", Vector(metrics(W1)))
    val (r, _) = one(g, Op.TemporalComparison, Vector(rid(1)), Vector(W1, W3))
    assert(r.differences.isEmpty)
  }

  test(
    "evidence budget ends a comparison at a cell boundary, without a call for the skipped cell"
  ) {
    val g = new GraphFake
    g.addResearcher(1, "Alda Quorvane", Vector(metrics(W1), metrics(W2)))
    val (r, ctx) = one(g, Op.TemporalComparison, Vector(rid(1)), Vector(W1, W2), budget = 5)
    val cells = found(r).cells
    assert(cells(0).isInstanceOf[WindowCell.Measured])
    assert(cells(1) == WindowCell.BudgetExhausted(W2))
    assert(ctx.calls == 1 && r.evidence.size == 4 && ctx.budget.remaining == 1)
  }

  test("a failed read of one window is a typed cell and the other window is still read") {
    val g = new GraphFake
    g.addResearcher(1, "Alda Quorvane", Vector(metrics(W1), metrics(W2)))
    var n = 0
    g.onCall = _ =>
      n += 1
      g.failing =
        if n == 1 then Map("researcher" -> StorageError.Transient("throttled")) else Map.empty
    val (r, _) = one(g, Op.TemporalComparison, Vector(rid(1)), Vector(W1, W2))
    val cells = found(r).cells
    assert(cells(0).isInstanceOf[WindowCell.Failed] && cells(1).isInstanceOf[WindowCell.Measured])
  }

  test("every call carries a store timeout inside the range the store accepts") {
    val g = rankingGraph()
    rank(g)
    one(g, Op.MaximumTeamSize, Vector(rid(1)), Vector(W1))
    assert(g.callTimeouts.nonEmpty)
    assert(g.callTimeouts.forall(t =>
      t >= GraphQueryLimits.MinTimeoutMillis && t <= GraphQueryLimits.MaxTimeoutMillis
    ))
  }

  test("operations of other agents are not handled here") {
    val g = new GraphFake
    val r = agent.retrieve(
      plan(Op.DirectCoauthors, Vector(rid(1))),
      ready(Op.DirectCoauthors, rid(1)),
      context(g)
    )
    assert(r == OperationResult.NotHandled(
      Op.DirectCoauthors,
      "not a collaboration-metrics operation"
    ))
  }

  test("the stored values are exact, with the metric version and the graph run ID") {
    val g = new GraphFake
    g.addResearcher(
      1,
      "Alda Quorvane",
      Vector(metrics(
        W1,
        p = 12,
        c = 7,
        t = 31,
        a = 2.75,
        m = 9,
        w = 18.5,
        metricVersion = "metrics-test-v7"
      ))
    )
    val (r, _) = one(g, Op.TemporalComparison, Vector(rid(1)), Vector(W1))
    val e = r.evidence.find(_.attributes.get("measureGroup").contains("collaboration")).get
    assert(
      Map(
        "publicationCount" -> "12",
        "distinctCoauthorCount" -> "7",
        "totalCoauthorOccurrences" -> "31",
        "averageCoauthorsPerPaper" -> "2.75",
        "maximumCoauthorsOnOnePaper" -> "9",
        "weightedDegree" -> "18.5",
        "metricVersion" -> "metrics-test-v7",
        "graphRunId" -> g.runId
      ).forall((k, v) => e.attributes(k) == v)
    )
    assert(e.provenance.runId == g.runId && e.provenance.policyVersion.contains("metrics-test-v7"))
  }
end CollaborationMetricsAgentSpec
