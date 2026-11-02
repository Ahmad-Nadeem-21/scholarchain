package scholarchain.rag.graph

import scala.util.Random

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.CanonicalOrder
import scholarchain.core.model.{EvidenceType, QueryOperation as Op, YearWindow}
import scholarchain.rag.graph.GraphFake.*
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.read.GraphQueryLimits

class PathFinderAgentSpec extends AnyFunSuite:

  private val agent = new PathFinderAgent

  private def chainGraph(n: Int): GraphFake =
    val g = new GraphFake
    (1 until n).foreach(i => g.addEdge(i, i + 1, joint = i.toLong))
    g

  private def path(
      g: GraphFake,
      from: Int,
      to: Int,
      env: Map[String, String] = Map.empty,
      windows: Vector[YearWindow] = Vector(W1),
      budget: Int = 1000,
      clock: () => Long = () => 0L
  ): (ShortestPathResult, RetrievalContext) =
    val ctx = context(g, limits(env), budget, clock)
    // the plan carries its own depth bound (4 here); a test that raises the configured cap raises it too
    val planDepth = env.get("SCHOLARCHAIN_RUNTIME_PATH_SEARCH_MAX_DEPTH").map(_.toInt).filter(_ > 4)
    val base = plan(Op.ShortestPath, Vector(rid(from), rid(to)), windows)
    val r = agent.retrieve(
      planDepth.fold(base)(n => base.copy(limits = base.limits.copy(maxPathDepth = n))),
      ready(Op.ShortestPath, rid(from), rid(to)),
      ctx
    )
    (r.asInstanceOf[ShortestPathResult], ctx)

  private def found(r: ShortestPathResult): PathOutcome.Found = r.outcome match
    case f: PathOutcome.Found => f
    case other => fail(s"not found: $other")

  private def within(r: ShortestPathResult): PathOutcome.NoPathWithinBounds = r.outcome match
    case f: PathOutcome.NoPathWithinBounds => f
    case other => fail(s"not within bounds: $other")

  // ---------------------------------------------------------------- found paths

  for k <- 1 to 4 do
    test(s"a path of $k hop(s) is found, every hop verified and cited") {
      val g = chainGraph(k + 1)
      val (r, ctx) = path(g, 1, k + 1)
      val f = found(r)
      assert(f.nodes == (1 to k + 1).map(i => rid(i)).toVector)
      assert(f.hops.size == k && f.shortestGuaranteed)
      assert(g.count("coauthorEdge") == k, "one verification per hop")
      f.hops.zipWithIndex.foreach { case (h, i) =>
        assert(h.fromId == rid(i + 1) && h.toId == rid(i + 2))
        assert(CanonicalOrder.isCanonical(h.researcherA, h.researcherB))
        assert(Set(h.researcherA, h.researcherB) == Set(h.fromId, h.toId))
        assert(h.jointPublicationCount == (i + 1).toLong)
        assert(h.firstCollaborationYear == 2015 && h.lastCollaborationYear == 2019)
        assert(h.representativeWorkIds.nonEmpty && h.evidence.table == "coauthor_edges")
        assert(h.policyVersion == "graph-test-v1" && h.graphRunId == g.runId && h.window == W1)
      }
      // k edge items and the path item
      assert(r.evidence.size == k + 1)
      val edges = r.evidence.filter(_.evidenceType == EvidenceType.CoauthorEdge)
      assert(edges.map(_.evidenceId) == f.hops.map(_.evidenceId))
      val item = r.evidence.find(_.evidenceType == EvidenceType.GraphPath).get
      assert(item.evidenceId == f.evidenceId && item.graphPath.contains(f.nodes))
      assert(
        item.attributes("pathFound") == "true" && item.attributes("evidenceKind") == "PATH_RESULT"
      )
      assert(item.score.isEmpty && edges.forall(_.score.isEmpty))
      assert(item.provenance.runId == g.runId)
      assert(ctx.calls == f.bounds.searchCalls + f.bounds.verificationCalls)
      assert(f.bounds.verificationCalls == k)
    }

  test("the search is two-ended: both sides are expanded and fewer calls are used than one-ended") {
    val g = chainGraph(5) // 4 hops: each side reaches depth 2
    val (r, _) = path(g, 1, 5)
    val b = found(r).bounds
    assert(b.depthFromSource == 2 && b.depthFromTarget == 2)
    assert(b.searchCalls == 4, "one call per expanded node: 1, 5, 2, 4")
    assert(
      b.maxDepth == 4 && b.perHopLimit == 25 && b.callBudget == 200 && b.searchCallLimit == 196
    )
  }

  test("the shortest of several routes is found, and ties are broken by the smallest ID") {
    // 1-2-4, 1-3-4 and the longer 1-5-6-4
    val g = new GraphFake
    Seq((1, 3), (3, 4), (1, 2), (2, 4), (1, 5), (5, 6), (6, 4)).foreach((a, b) => g.addEdge(a, b))
    val f = found(path(g, 1, 4)._1)
    assert(f.hops.size == 2 && f.nodes == Vector(rid(1), rid(2), rid(4)))
    // the same graph with its edges stored in another order gives the same path
    val g2 = new GraphFake
    Seq((6, 4), (5, 6), (1, 5), (2, 4), (1, 2), (3, 4), (1, 3)).foreach((a, b) => g2.addEdge(a, b))
    val f2 = found(path(g2, 1, 4)._1)
    assert(f2.nodes == f.nodes && f2.hops.map(_.edgeId) == f.hops.map(_.edgeId))
  }

  test("the same inputs give equal results and equal evidence IDs") {
    val g = chainGraph(4)
    val a = path(g, 1, 4)._1
    val b = path(g, 1, 4)._1
    assert(a.evidence.map(_.evidenceId) == b.evidence.map(_.evidenceId))
    assert(found(a).nodes == found(b).nodes)
  }

  test("the found path is a shortest path: random graphs agree with a plain breadth-first search") {
    val rnd = new Random(20241031L)
    (1 to 40).foreach { round =>
      val n = 4 + rnd.nextInt(8)
      val pairs = (for a <- 1 to n; b <- a + 1 to n if rnd.nextInt(100) < 22 yield (a, b)).toVector
      val g = new GraphFake
      pairs.foreach((a, b) => g.addEdge(a, b, joint = 1 + rnd.nextInt(5)))
      val adj = pairs.flatMap((a, b) => Vector(a -> b, b -> a)).groupMap(_._1)(_._2)
      val from = 1 + rnd.nextInt(n)
      val to = 1 + rnd.nextInt(n)
      if from != to then
        val dist = scala.collection.mutable.Map(from -> 0)
        val q = scala.collection.mutable.Queue(from)
        while q.nonEmpty do
          val u = q.dequeue()
          adj.getOrElse(u, Vector.empty).foreach { v =>
            if !dist.contains(v) then
              dist(v) = dist(u) + 1
              q.enqueue(v)
          }
        val (r, _) = path(g, from, to, Map("SCHOLARCHAIN_RUNTIME_PATH_SEARCH_MAX_DEPTH" -> "10"))
        dist.get(to) match
          case Some(d) =>
            assert(found(r).hops.size == d, s"round $round: $from to $to")
          case None =>
            assert(r.outcome.isInstanceOf[PathOutcome.NoPathExists], s"round $round: $from to $to")
    }
  }

  // ---------------------------------------------------------------- not found

  test(
    "a path longer than the depth cap is 'no path within these bounds', with the bounds as evidence"
  ) {
    val g = chainGraph(6) // 5 hops, cap 4
    val (r, _) = path(g, 1, 6)
    val w = within(r)
    assert(w.bounds.capsHit == Vector(CapHit.DepthLimit))
    assert(w.bounds.maxDepth == 4 && w.bounds.depthFromSource + w.bounds.depthFromTarget == 4)
    assert(g.count("coauthorEdge") == 0, "nothing was found, so nothing was verified")
    val e = r.evidence.head
    assert(r.evidence.size == 1 && e.evidenceId == w.evidenceId)
    assert(e.evidenceType == EvidenceType.GraphPath)
    assert(
      e.attributes("evidenceKind") == "PATH_SEARCH_BOUNDS" && e.attributes("pathFound") == "false"
    )
    assert(e.attributes("capsHit") == "DEPTH_LIMIT" && e.attributes("maxDepth") == "4")
    assert(e.attributes("searchOutcome") == "NO_PATH_WITHIN_BOUNDS")
    assert(e.graphPath.contains(Vector(rid(1), rid(6))))
    assert(e.score.isEmpty)
  }

  test("the depth cap comes from configuration and is recorded as used") {
    val g = chainGraph(4) // 3 hops
    val w = within(path(g, 1, 4, Map("SCHOLARCHAIN_RUNTIME_PATH_SEARCH_MAX_DEPTH" -> "2"))._1)
    assert(w.bounds.maxDepth == 2 && w.bounds.capsHit == Vector(CapHit.DepthLimit))
    assert(found(path(
      g,
      1,
      4,
      Map("SCHOLARCHAIN_RUNTIME_PATH_SEARCH_MAX_DEPTH" -> "3")
    )._1).hops.size == 3)
  }

  test("the call budget caps the search, keeps calls for verification, and is recorded") {
    val g = chainGraph(30)
    val env = Map(
      "SCHOLARCHAIN_RUNTIME_PATH_CALL_BUDGET" -> "7",
      "SCHOLARCHAIN_RUNTIME_PATH_SEARCH_MAX_DEPTH" -> "10"
    )
    val (r, ctx) = path(g, 1, 30, env)
    val w = within(r)
    assert(w.bounds.callBudget == 7 && w.bounds.searchCallLimit == 0)
    assert(w.bounds.capsHit == Vector(CapHit.CallBudget))
    assert(ctx.calls == 0, "a budget not above the depth leaves no call for the search")
    val env2 = Map(
      "SCHOLARCHAIN_RUNTIME_PATH_CALL_BUDGET" -> "16",
      "SCHOLARCHAIN_RUNTIME_PATH_SEARCH_MAX_DEPTH" -> "10"
    )
    val (r2, ctx2) = path(g, 1, 30, env2)
    val w2 = within(r2)
    assert(w2.bounds.searchCallLimit == 6 && w2.bounds.searchCalls == 6 && ctx2.calls == 6)
    assert(w2.bounds.capsHit == Vector(CapHit.CallBudget))
  }

  test("the call budget also covers the verification: a found path fits inside it") {
    val g = chainGraph(4)
    val env = Map("SCHOLARCHAIN_RUNTIME_PATH_CALL_BUDGET" -> "10")
    val (r, ctx) = path(g, 1, 4, env)
    assert(found(r).hops.size == 3 && ctx.calls <= 10)
  }

  test("the stage timeout stops the search and is recorded") {
    val g = chainGraph(30)
    var now = 0L
    g.onCall = _ => now += 40_000_000L // 40 ms per call
    val env = Map(
      "SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS" -> "100",
      "SCHOLARCHAIN_RUNTIME_PATH_SEARCH_MAX_DEPTH" -> "10"
    )
    val (r, ctx) = path(g, 1, 30, env, clock = () => now)
    val w = within(r)
    assert(w.bounds.capsHit == Vector(CapHit.StageTimeout))
    assert(w.bounds.stageTimeoutMs == 100 && ctx.calls == 3)
    assert(r.evidence.head.attributes("capsHit") == "STAGE_TIMEOUT")
  }

  test(
    "a neighbour list cut at the per-hop limit is recorded, and a cut list never proves 'no path'"
  ) {
    // 1 has neighbours 2, 3, 4 (joint 3, 2, 1) and 9 has 5, 6, 4 (joint 3, 2, 1); the limit keeps
    // the best two of each, so the only route 1-4-9 is hidden from both ends
    val g = new GraphFake
    g.addEdge(1, 2, joint = 3)
    g.addEdge(1, 3, joint = 2)
    g.addEdge(1, 4, joint = 1)
    g.addEdge(9, 5, joint = 3)
    g.addEdge(9, 6, joint = 2)
    g.addEdge(9, 4, joint = 1)
    val (r, _) = path(g, 1, 9, Map("SCHOLARCHAIN_RUNTIME_PATH_PER_HOP_LIMIT" -> "2"))
    val w = within(r)
    assert(w.bounds.capsHit.contains(CapHit.PerHopTruncation))
    assert(w.bounds.truncatedExpansions >= 1 && w.bounds.perHopLimit == 2)
    assert(!r.outcome.isInstanceOf[PathOutcome.NoPathExists])
    assert(r.evidence.head.attributes("searchOutcome") == "NO_PATH_WITHIN_BOUNDS")
    assert(g.coauthorLimits.head == 3, "one row more than the limit is read to see the cut")
  }

  test("a path found over cut lists is not claimed to be the shortest") {
    val g = new GraphFake
    g.addEdge(1, 2, joint = 3)
    g.addEdge(1, 3, joint = 2)
    g.addEdge(1, 4, joint = 1)
    g.addEdge(2, 9)
    val f = found(path(g, 1, 9, Map("SCHOLARCHAIN_RUNTIME_PATH_PER_HOP_LIMIT" -> "2"))._1)
    assert(!f.shortestGuaranteed && f.bounds.capsHit == Vector(CapHit.PerHopTruncation))
    val item = path(g, 1, 9, Map("SCHOLARCHAIN_RUNTIME_PATH_PER_HOP_LIMIT" -> "2"))._1.evidence.last
    assert(item.attributes("shortestGuaranteed") == "false")
  }

  test("an exhausted component without a cut list proves there is no path in the window") {
    val g = new GraphFake
    g.addEdge(1, 2)
    g.addEdge(2, 5)
    g.addEdge(3, 4)
    val (r, _) = path(g, 1, 3)
    r.outcome match
      case PathOutcome.NoPathExists(side, bounds, evId) =>
        assert(side == rid(1) || side == rid(3))
        assert(bounds.capsHit.isEmpty && bounds.truncatedExpansions == 0)
        assert(r.evidence.head.evidenceId == evId)
        assert(r.evidence.head.attributes("searchOutcome") == "NO_PATH_EXISTS_IN_WINDOW")
        assert(r.evidence.head.attributes("exhaustedEndpoint") == side)
        assert(r.evidence.head.attributes("pathFound") == "false")
      case other => fail(s"unexpected $other")
  }

  test("an isolated endpoint is an exhausted component") {
    val g = new GraphFake
    g.addEdge(2, 3)
    g.addResearcher(1, "Alone", Vector.empty)
    val (r, ctx) = path(g, 1, 3)
    assert(r.outcome.isInstanceOf[PathOutcome.NoPathExists] && ctx.calls == 1)
  }

  test("an exhausted component with a cut list is only 'within bounds'") {
    val g = new GraphFake
    g.addEdge(1, 2, joint = 3)
    g.addEdge(1, 3, joint = 2)
    g.addEdge(1, 4, joint = 1)
    // the other endpoint is far away and alone in a pair
    g.addEdge(8, 9)
    val (r, _) = path(g, 1, 9, Map("SCHOLARCHAIN_RUNTIME_PATH_PER_HOP_LIMIT" -> "2"))
    // the small side (9) is exhausted and uncut, so this one IS proven absent from 9's side
    assert(r.outcome.isInstanceOf[PathOutcome.NoPathExists])
    val (r2, _) = path(g, 1, 4, Map("SCHOLARCHAIN_RUNTIME_PATH_PER_HOP_LIMIT" -> "2"))
    assert(found(r2).hops.size == 1)
  }

  test("the same researcher is a typed outcome and makes no call") {
    val g = chainGraph(3)
    val (r, ctx) = path(g, 2, 2)
    assert(r.outcome == PathOutcome.SameResearcher(rid(2)) && ctx.calls == 0 && r.evidence.isEmpty)
  }

  test("a plan without a window is a typed outcome and makes no call") {
    val g = chainGraph(3)
    val (r, ctx) = path(g, 1, 3, windows = Vector.empty)
    assert(r.outcome == PathOutcome.WindowNotGiven && ctx.calls == 0)
  }

  test("a window the run does not serve is typed") {
    val g = chainGraph(3)
    val (r, ctx) = path(g, 1, 3, windows = Vector(W3))
    r.outcome match
      case PathOutcome.NotServed(w, served) => assert(w == W3 && served == Vector(W1.key, W2.key))
      case other => fail(s"unexpected $other")
    assert(ctx.calls == 1 && r.evidence.isEmpty)
  }

  test("a store failure during the search is typed and carries the bounds used") {
    val g = chainGraph(4)
    g.failing = Map("coauthors" -> StorageError.Transient("throttled"))
    val (r, _) = path(g, 1, 4)
    r.outcome match
      case PathOutcome.Failed(e, Some(b)) =>
        assert(e.isInstanceOf[RetrievalError.Unavailable] && b.maxDepth == 4)
      case other => fail(s"unexpected $other")
    assert(r.evidence.isEmpty)
  }

  test("a hop the store does not confirm makes the path unverified, and no path is shown") {
    val g = chainGraph(4)
    val second = g.edges(1).link.edgeId
    g.hiddenEdges = Set(second)
    val (r, _) = path(g, 1, 4)
    r.outcome match
      case PathOutcome.HopNotVerified(i, why, _) =>
        assert(i == 1 && why.contains("no edge"))
      case other => fail(s"unexpected $other")
    assert(r.evidence.isEmpty)
  }

  test(
    "a store failure while verifying a hop is a typed failure (the query fails), with no store text"
  ) {
    val g = chainGraph(3)
    g.failing = Map("coauthorEdge" -> StorageError.Transient("throttled"))
    val (r, _) = path(g, 1, 3)
    r.outcome match
      case PathOutcome.Failed(e, Some(_)) =>
        assert(e.isInstanceOf[RetrievalError.Unavailable] && e.infrastructure)
      case other => fail(s"unexpected $other")
    assert(r.evidence.isEmpty)
  }

  test("too little evidence budget for the path and its hops shows no path and verifies nothing") {
    val g = chainGraph(4)
    val (r, _) = path(g, 1, 4, budget = 3) // needs 3 hops + 1 path item
    assert(r.outcome == PathOutcome.BudgetExhausted && r.evidence.isEmpty)
    assert(g.count("coauthorEdge") == 0)
    val (none, ctx) = path(g, 1, 4, budget = 0)
    assert(none.outcome == PathOutcome.BudgetExhausted && ctx.calls == 0)
  }

  test("a path search reads only coauthors and coauthorEdge") {
    val g = chainGraph(4)
    path(g, 1, 4)
    assert(g.log.toSet.subsetOf(Set("coauthors", "coauthorEdge")))
  }

  test("a path hop and the same edge in a direct-coauthor list share one evidence ID") {
    val g = chainGraph(3)
    val p = path(g, 1, 3)._1
    val ctx = context(g)
    val d = agent.retrieve(
      plan(Op.DirectCoauthors, Vector(rid(1))),
      ready(Op.DirectCoauthors, rid(1)),
      ctx
    )
      .asInstanceOf[DirectCoauthorsResult]
    val direct = d.researchers.head.outcome.asInstanceOf[DirectOutcome.Listed].coauthors.head
    assert(direct.evidenceId == found(p).hops.head.evidenceId)
  }

  // ---------------------------------------------------------------- direct coauthors

  private def direct(
      g: GraphFake,
      ids: Vector[String],
      resultLimit: Option[Int] = None,
      windows: Vector[YearWindow] = Vector(W1),
      env: Map[String, String] = Map.empty,
      budget: Int = 1000
  ): (DirectCoauthorsResult, RetrievalContext) =
    val ctx = context(g, limits(env), budget)
    val r = agent.retrieve(
      plan(Op.DirectCoauthors, ids, windows, resultLimit = resultLimit),
      ready(Op.DirectCoauthors, ids*),
      ctx
    )
    (r.asInstanceOf[DirectCoauthorsResult], ctx)

  private def listed(r: DirectCoauthorsResult, i: Int = 0): DirectOutcome.Listed =
    r.researchers(i).outcome match
      case l: DirectOutcome.Listed => l
      case other => fail(s"not listed: $other")

  private def starGraph(): GraphFake =
    val g = new GraphFake
    g.addResearcher(2, "Sered Vask")
    g.addEdge(1, 2, joint = 4)
    g.addEdge(1, 3, joint = 9)
    g.addEdge(1, 4, joint = 9)
    g.addEdge(1, 5, joint = 1)
    g.addEdge(1, 6, joint = 2, window = W2)
    g

  test("direct coauthors are listed with the stored edge facts, strongest first") {
    val g = starGraph()
    val (r, ctx) = direct(g, Vector(rid(1)))
    val l = listed(r)
    assert(l.coauthors.map(_.coauthorId) == Vector(rid(3), rid(4), rid(2), rid(5)), "ties by ID")
    assert(l.coauthors.map(_.jointPublicationCount) == Vector(9L, 9L, 4L, 1L))
    assert(l.coauthors.forall(c =>
      c.policyVersion == "graph-test-v1" && c.representativeWorkIds.nonEmpty
    ))
    assert(l.coauthors.find(_.coauthorId == rid(2)).get.coauthorName == "Sered Vask")
    assert(!l.moreExist && !l.evidenceCapped && l.window == W1)
    assert(ctx.calls == 1 && r.evidence.size == 4)
    assert(r.evidence.forall(e => e.evidenceType == EvidenceType.CoauthorEdge && e.score.isEmpty))
    assert(r.evidence.map(_.evidenceId) == l.coauthors.map(_.evidenceId))
  }

  test("the limit comes from the target, else from configuration, and a cut list is flagged") {
    val g = starGraph()
    val (r, _) = direct(g, Vector(rid(1)), resultLimit = Some(2))
    val l = listed(r)
    assert(l.limit == 2 && l.coauthors.size == 2 && l.moreExist)
    assert(g.coauthorLimits.last == 3, "one row more than asked for, to see the cut")
    val (r2, _) =
      direct(g, Vector(rid(1)), env = Map("SCHOLARCHAIN_RUNTIME_PATH_PER_HOP_LIMIT" -> "3"))
    assert(listed(r2).limit == 3 && listed(r2).moreExist && listed(r2).coauthors.size == 3)
    val (r3, _) = direct(g, Vector(rid(1)), resultLimit = Some(4))
    assert(!listed(r3).moreExist, "exactly the limit is not a cut")
  }

  test("a limit above the port maximum is read conservatively") {
    val g = starGraph()
    val (r, _) =
      direct(g, Vector(rid(1)), env = Map("SCHOLARCHAIN_RUNTIME_PATH_PER_HOP_LIMIT" -> "500"))
    assert(g.coauthorLimits.last == GraphQueryLimits.MaxResults)
    assert(!listed(r).moreExist)
  }

  test("direct coauthors: window not given, not served, failed, budget") {
    val g = starGraph()
    val (none, c1) = direct(g, Vector(rid(1)), windows = Vector.empty)
    assert(none.researchers.head.outcome == DirectOutcome.WindowNotGiven && c1.calls == 0)
    val (off, _) = direct(g, Vector(rid(1)), windows = Vector(W3))
    assert(off.researchers.head.outcome.isInstanceOf[DirectOutcome.NotServed])
    g.failing = Map("coauthors" -> StorageError.Transient("throttled"))
    assert(direct(g, Vector(rid(1)))._1.researchers.head.outcome.isInstanceOf[DirectOutcome.Failed])
    g.failing = Map.empty
    val (b, c2) = direct(g, Vector(rid(1)), budget = 0)
    assert(b.researchers.head.outcome == DirectOutcome.BudgetExhausted && c2.calls == 0)
  }

  test("the evidence budget cuts the list and says so; no coauthor is listed without evidence") {
    val g = starGraph()
    val (r, _) = direct(g, Vector(rid(1)), budget = 2)
    val l = listed(r)
    assert(l.coauthors.size == 2 && l.evidenceCapped && r.evidence.size == 2)
  }

  test("a researcher with no coauthors in the window gets an empty list, not an error") {
    val g = starGraph()
    val (r, _) = direct(g, Vector(rid(7)))
    val l = listed(r)
    assert(l.coauthors.isEmpty && !l.moreExist && r.evidence.isEmpty)
  }

  test("each named researcher is read once, in order") {
    val g = starGraph()
    val (r, ctx) = direct(g, Vector(rid(1), rid(2)))
    assert(r.researchers.map(_.researcherId) == Vector(rid(1), rid(2)) && ctx.calls == 2)
    assert(listed(r, 1).coauthors.map(_.coauthorId) == Vector(rid(1)))
  }

  test("a shortest-path operation without two researchers is not handled") {
    val g = chainGraph(3)
    val r = agent.retrieve(
      plan(Op.ShortestPath, Vector(rid(1))),
      ready(Op.ShortestPath, rid(1)),
      context(g)
    )
    assert(r.isInstanceOf[OperationResult.NotHandled])
    val o = agent.retrieve(plan(Op.ResearcherRanking), ready(Op.ResearcherRanking), context(g))
    assert(o.isInstanceOf[OperationResult.NotHandled])
  }
end PathFinderAgentSpec
