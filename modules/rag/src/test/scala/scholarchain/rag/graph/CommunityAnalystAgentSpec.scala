package scholarchain.rag.graph

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{EvidenceType, QueryOperation as Op, YearWindow}
import scholarchain.rag.TestSupport
import scholarchain.rag.graph.GraphFake.*
import scholarchain.storage.StorageError

class CommunityAnalystAgentSpec extends AnyFunSuite:

  private val agent = new CommunityAnalystAgent
  private val CommA = "cmty:v1:" + "a" * 32
  private val CommB = "cmty:v1:" + "b" * 32

  private def run(
      g: GraphFake,
      op: Op,
      ids: Vector[Int],
      windows: Vector[YearWindow] = Vector(W1)
  ): (CommunityResult, RetrievalContext) =
    val ctx = context(g)
    val names = ids.map(rid)
    val r = agent.retrieve(plan(op, names, windows), ready(op, names*), ctx)
    (r.asInstanceOf[CommunityResult], ctx)

  /** Researcher 1 has a high direct degree and a low bridge score, researcher 2 the reverse. */
  private def graph(): GraphFake =
    val g = new GraphFake
    g.addResearcher(
      1,
      "Alda Quorvane",
      Vector(
        metrics(
          W1,
          c = 40,
          w = 55.0,
          community = Some(CommA),
          communitySize = Some(30),
          bridge = Some(0.05),
          coreness = Some(6),
          crossDegree = 1,
          crossWeight = 1
        )
      )
    )
    g.addResearcher(
      2,
      "Sered Vask",
      Vector(
        metrics(
          W1,
          c = 4,
          w = 5.0,
          community = Some(CommB),
          communitySize = Some(9),
          bridge = Some(0.85),
          coreness = Some(2),
          crossDegree = 4,
          crossWeight = 7,
          otherCommunities = 3
        )
      )
    )
    g.addResearcher(
      3,
      "Tamar Quill",
      Vector(
        metrics(W1, c = 6, community = Some(CommA), communitySize = Some(30), bridge = Some(0.4))
      )
    )
    g

  private def pair(r: CommunityResult, a: Int, b: Int): PairComparison =
    r.comparison.find(p => p.aId == rid(a) && p.bId == rid(b)).get

  private def cell0(o: ResearcherOutcome): WindowCell =
    o.asInstanceOf[ResearcherOutcome.Found].cells.head

  // ---------------------------------------------------------------- community comparison

  test("a comparison reads each researcher once and compares every pair") {
    val (r, ctx) = run(graph(), Op.CommunityComparison, Vector(1, 2, 3))
    assert(ctx.calls == 3)
    assert(
      r.comparison.map(p => (p.aId, p.bId)) ==
        Vector((rid(1), rid(2)), (rid(1), rid(3)), (rid(2), rid(3)))
    )
    assert(r.groups == CommunityAnalystAgent.ComparisonGroups && r.window.contains(W1))
  }

  test("same and different community are stated with the community IDs and their evidence") {
    val (r, _) = run(graph(), Op.CommunityComparison, Vector(1, 2, 3))
    pair(r, 1, 2).community match
      case CommunityRelation.Different(x, y, ev) =>
        assert(x == CommA && y == CommB && ev.size == 2)
        assert(
          ev.forall(id =>
            r.evidence.find(_.evidenceId == id).exists(_.evidenceType == EvidenceType.Community)
          )
        )
      case other => fail(s"unexpected $other")
    pair(r, 1, 3).community match
      case CommunityRelation.Same(c, ev) => assert(c == CommA && ev.size == 2)
      case other => fail(s"unexpected $other")
  }

  test("each side shows its community size, bridge score with method, and coreness") {
    val (r, _) = run(graph(), Op.CommunityComparison, Vector(1, 2))
    val cells = r.researchers.map(cell0(_).asInstanceOf[WindowCell.Measured])
    assert(cells.map(_.metrics.communitySize) == Vector(Some(30L), Some(9L)))
    assert(cells.map(_.metrics.bridgeScore) == Vector(Some(0.05), Some(0.85)))
    assert(cells.map(_.metrics.coreness) == Vector(Some(6L), Some(2L)))
    assert(cells.forall(_.metrics.bridgeMethod.contains("betweenness-test-v1")))
    assert(cells(1).metrics.crossCommunityDegree == 4)
    assert(cells(1).metrics.otherCommunitiesConnected == 3)
  }

  // ---------------------------------------------------------------- degree versus bridge

  test("a high-degree low-bridge researcher differs from a low-degree high-bridge one") {
    val (r, _) = run(graph(), Op.CommunityComparison, Vector(1, 2))
    pair(r, 1, 2).degreeVsBridge match
      case DegreeBridgeContrast.Divergent(a, b, higherDegree, higherBridge) =>
        assert(higherDegree == rid(1) && higherBridge == rid(2))
        assert(a.directDegreeC == 40 && b.directDegreeC == 4)
        assert(a.bridgeScore == 0.05 && b.bridgeScore == 0.85)
        assert(a.bridgeMethod == "betweenness-test-v1" && a.weightedDegreeW == 55.0)
        // both values of each side are cited, as METRIC evidence
        val ev =
          Vector(a.degreeEvidenceId, a.bridgeEvidenceId, b.degreeEvidenceId, b.bridgeEvidenceId)
        assert(ev.distinct.size == 4)
        ev.foreach(id =>
          assert(r.evidence.find(_.evidenceId == id).get.evidenceType == EvidenceType.Metric)
        )
      case other => fail(s"unexpected $other")
  }

  test("the verdict does not depend on the order the researchers are named") {
    val (r, _) = run(graph(), Op.CommunityComparison, Vector(2, 1))
    pair(r, 2, 1).degreeVsBridge match
      case DegreeBridgeContrast.Divergent(_, _, higherDegree, higherBridge) =>
        assert(higherDegree == rid(1) && higherBridge == rid(2))
      case other => fail(s"unexpected $other")
  }

  test("when one researcher leads on both, the contrast is aligned; equal values are a tie") {
    val g = graph()
    g.addResearcher(4, "Pell Ruskin", Vector(metrics(W1, c = 50, bridge = Some(0.9))))
    g.addResearcher(5, "Ruth Ames", Vector(metrics(W1, c = 4, bridge = Some(0.1))))
    g.addResearcher(6, "Uma Vale", Vector(metrics(W1, c = 4, bridge = Some(0.3))))
    val (r, _) = run(g, Op.CommunityComparison, Vector(4, 5, 6))
    pair(r, 4, 5).degreeVsBridge match
      case DegreeBridgeContrast.Aligned(_, _, both) => assert(both == rid(4))
      case other => fail(s"unexpected $other")
    pair(r, 5, 6).degreeVsBridge match
      case DegreeBridgeContrast.Tied(_, _, on) => assert(on == Vector("directDegreeC"))
      case other => fail(s"unexpected $other")
  }

  test("a bridge score that is not computed, or computed by another method, is not compared") {
    val g = graph()
    g.addResearcher(4, "Pell Ruskin", Vector(metrics(W1, bridge = None, bridgeMethod = None)))
    g.addResearcher(5, "Ruth Ames", Vector(metrics(W1, bridgeMethod = Some("other-method-v1"))))
    val (r, _) = run(g, Op.CommunityComparison, Vector(1, 4, 5))
    pair(r, 1, 4).degreeVsBridge match
      case DegreeBridgeContrast.NotComparable(_, _, why) =>
        assert(why.contains("not computed") && why.contains(rid(4)))
      case other => fail(s"unexpected $other")
    pair(r, 1, 5).degreeVsBridge match
      case DegreeBridgeContrast.NotComparable(_, _, why) => assert(why.contains("methods differ"))
      case other => fail(s"unexpected $other")
  }

  test("no community assignment is 'not computed', never the same or different") {
    val g = graph()
    g.addResearcher(4, "Pell Ruskin", Vector(metrics(W1, community = None, communitySize = None)))
    val (r, _) = run(g, Op.CommunityComparison, Vector(1, 4))
    pair(r, 1, 4).community match
      case CommunityRelation.NotComputed(why) => assert(why.contains(rid(4)))
      case other => fail(s"unexpected $other")
  }

  test("a single researcher gets both values and no verdict") {
    val (r, ctx) = run(graph(), Op.CommunityComparison, Vector(1))
    assert(r.comparison.isEmpty && ctx.calls == 1)
    val kinds = r.evidence.map(_.attributes("measureGroup"))
    assert(kinds.contains("collaboration") && kinds.contains("structure"))
  }

  // ---------------------------------------------------------------- evidence typing

  test("COMMUNITY evidence holds community facts only; bridge and coreness are METRIC evidence") {
    val (r, _) = run(graph(), Op.CommunityComparison, Vector(2))
    val community = r.evidence.find(_.evidenceType == EvidenceType.Community).get
    assert(community.attributes("evidenceKind") == "COMMUNITY_FACTS")
    assert(community.attributes("communityId") == CommB)
    assert(community.attributes("communitySize") == "9")
    assert(community.attributes("crossCommunityDegree") == "4")
    val forbidden = Vector("bridgeScore", "bridgeMethod", "coreness")
    assert(forbidden.forall(k => !community.attributes.contains(k)))
    val json = ujson.read(community.text.get).obj
    assert(forbidden.forall(k => !json.contains(k)))
    val structure = r.evidence.filter(_.attributes.get("measureGroup").contains("structure"))
    assert(structure.size == 1 && structure.head.evidenceType == EvidenceType.Metric)
    assert(structure.head.attributes("bridgeScore") == "0.85")
    assert(structure.head.attributes("coreness") == "2")
    assert(structure.head.attributes("bridgeMethod") == "betweenness-test-v1")
    assert(r.evidence.count(_.evidenceType == EvidenceType.Community) == 1)
  }

  test("every item has score None, the metric version, the run ID and a stable ID") {
    val (r, _) = run(graph(), Op.CommunityComparison, Vector(1, 2))
    assert(r.evidence.forall(e => e.score.isEmpty && e.graphPath.isEmpty && e.workId.isEmpty))
    assert(
      r.evidence.forall(e =>
        e.attributes("metricVersion") == "metrics-test-v1" &&
          e.attributes("graphRunId") == TestSupport.RunId &&
          e.provenance.runId == TestSupport.RunId
      )
    )
    val (r2, _) = run(graph(), Op.CommunityComparison, Vector(1, 2))
    assert(r.evidence.map(_.evidenceId) == r2.evidence.map(_.evidenceId))
    assert(r.evidence.map(_.evidenceId).distinct.size == r.evidence.size)
  }

  test("membership lists are stated as out of scope in every comparison") {
    val (r, _) = run(graph(), Op.CommunityComparison, Vector(1, 2))
    assert(r.limitations == Vector(CommunityResult.MembershipListsOutOfScope))
    assert(r.limitations.head.contains("membership lists are not retrieved"))
  }

  // ---------------------------------------------------------------- component lookup

  test("a component lookup returns the component ID, size and in-largest flag as METRIC evidence") {
    val g = new GraphFake
    g.addResearcher(
      1,
      "Alda Quorvane",
      Vector(metrics(W1, component = "cmp:v1:" + "7" * 32, componentSize = 12, inLargest = false))
    )
    val (r, ctx) = run(g, Op.ComponentLookup, Vector(1))
    assert(ctx.calls == 1 && r.comparison.isEmpty && r.groups == Vector(MeasureGroup.Component))
    val e = r.evidence.head
    assert(r.evidence.size == 1 && e.evidenceType == EvidenceType.Metric)
    assert(e.attributes("componentId") == "cmp:v1:" + "7" * 32)
    assert(e.attributes("componentSize") == "12" && e.attributes("inLargestComponent") == "false")
    assert(e.attributes("metricVersion") == "metrics-test-v1")
  }

  test("a component lookup for a researcher with P = 0 says so, and does not invent a component") {
    val g = new GraphFake
    g.addResearcher(1, "Alda Quorvane", Vector(metrics(W2)))
    val (r, _) = run(g, Op.ComponentLookup, Vector(1))
    cell0(r.researchers.head) match
      case WindowCell.NoPublications(_, id) =>
        assert(r.evidence.find(_.evidenceId == id).get.attributes("publicationCount") == "0")
      case other => fail(s"unexpected $other")
    assert(!r.evidence.exists(_.attributes.contains("componentId")))
  }

  // ---------------------------------------------------------------- failure and edges

  test("no window, not served, not in graph, and failed reads are typed outcomes") {
    val g = graph()
    val (none, c1) = run(g, Op.CommunityComparison, Vector(1, 2), Vector.empty)
    assert(c1.calls == 0)
    assert(none.researchers.forall(_.isInstanceOf[ResearcherOutcome.WindowNotGiven]))
    assert(
      none.comparison.forall(_.degreeVsBridge.isInstanceOf[DegreeBridgeContrast.NotComparable])
    )
    val (off, _) = run(g, Op.ComponentLookup, Vector(1), Vector(W3))
    cell0(off.researchers.head) match
      case WindowCell.NotServed(w, _) => assert(w == W3)
      case other => fail(s"unexpected $other")
    val (missing, _) = run(g, Op.ComponentLookup, Vector(9))
    assert(missing.researchers == Vector(ResearcherOutcome.NotInGraph(rid(9))))
    g.failing = Map("researcher" -> StorageError.Transient("throttled"))
    val (failed, _) = run(g, Op.ComponentLookup, Vector(1))
    cell0(failed.researchers.head) match
      case WindowCell.Failed(_, e) => assert(e.isInstanceOf[RetrievalError.Unavailable])
      case other => fail(s"unexpected $other")
  }

  test("a comparison with a researcher missing from the graph is not comparable") {
    val (r, _) = run(graph(), Op.CommunityComparison, Vector(1, 9))
    val p = pair(r, 1, 9)
    assert(p.community.isInstanceOf[CommunityRelation.NotComputed])
    assert(p.degreeVsBridge.isInstanceOf[DegreeBridgeContrast.NotComparable])
  }

  test("only the researcher read is called; other operations are not handled here") {
    val g = graph()
    run(g, Op.CommunityComparison, Vector(1, 2))
    assert(g.log.toSet == Set("researcher"))
    val o = agent.retrieve(
      plan(Op.DirectCoauthors, Vector(rid(1))),
      ready(Op.DirectCoauthors, rid(1)),
      context(g)
    )
    assert(o.isInstanceOf[OperationResult.NotHandled])
  }
end CommunityAnalystAgentSpec
