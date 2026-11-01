package scholarchain.rag.graph

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{
  CollaborationMetric,
  EvidenceType,
  OperationTarget,
  QueryOperation as Op,
  QueryPlan,
  QueryStage,
  StageAudit
}
import scholarchain.rag.TestSupport
import scholarchain.rag.pipeline.FrontEndResult
import scholarchain.rag.plan.PlannedQuery
import scholarchain.rag.resolve.{OperationReadiness, ResolutionReport, FakeGraph}
import scholarchain.rag.graph.GraphFake.*
import scholarchain.storage.StorageError

class DeterministicRetrievalSpec extends AnyFunSuite:

  private def audit(stage: QueryStage) =
    StageAudit(stage, 0L, 0, None, None, None, None, None, None)

  private def planned(
      q: QueryPlan,
      readiness: Vector[OperationReadiness],
      identity: Vector[scholarchain.core.model.EvidenceItem] = Vector.empty
  ): FrontEndResult.Planned =
    FrontEndResult.Planned(
      PlannedQuery(q, Vector.empty, Vector.empty),
      ResolutionReport(Vector.empty, identity, readiness, 0, audit(QueryStage.Resolve)),
      audit(QueryStage.Plan)
    )

  private def multiPlan(targets: Vector[OperationTarget], names: Vector[String]): QueryPlan =
    FakeGraph.plan(names, targets, targets.map(_.operation), Vector(W1, W2))

  private def graph(): GraphFake =
    val g = new GraphFake
    g.addResearcher(1, "Alda Quorvane", Vector(metrics(W1), metrics(W2, p = 8)))
    g.addResearcher(2, "Sered Vask", Vector(metrics(W1, c = 9, bridge = Some(0.1))))
    g.addEdge(1, 2)
    g

  test("the stage dispatches each ready operation to its agent, in plan order") {
    val g = graph()
    val targets = Vector(
      OperationTarget(
        Op.ResearcherRanking,
        Vector.empty,
        Some(CollaborationMetric.PublicationCount),
        None
      ),
      OperationTarget(Op.ShortestPath, Vector(rid(1), rid(2)), None, None),
      OperationTarget(Op.ComponentLookup, Vector(rid(1)), None, None),
      OperationTarget(Op.SemanticExplanation, Vector.empty, None, None)
    )
    val q = multiPlan(targets, Vector(rid(1), rid(2)))
    val ready = Vector[OperationReadiness.Ready](
      OperationReadiness.Ready(Op.ResearcherRanking, Vector.empty),
      OperationReadiness.Ready(Op.ShortestPath, Vector(rid(1), rid(2))),
      OperationReadiness.Ready(Op.ComponentLookup, Vector(rid(1))),
      OperationReadiness.Ready(Op.SemanticExplanation, Vector.empty)
    )
    val stage = new DeterministicRetrieval(GraphPortProvider.fixed(session(g)), limits())
    val rep = stage.run(planned(q, ready), "snap").toOption.get
    assert(rep.runId == g.runId)
    assert(rep.results.map(_.getClass.getSimpleName) == Vector(
      "RankingResult",
      "ShortestPathResult",
      "CommunityResult",
      "NotHandled"
    ))
    assert(rep.results.last.isInstanceOf[OperationResult.NotHandled])
    assert(rep.evidence.map(_.evidenceId).distinct.size == rep.evidence.size)
    assert(rep.evidence.forall(e => e.provenance.runId == g.runId && e.score.isEmpty))
    assert(rep.evidence.forall(e =>
      Set(
        EvidenceType.Metric,
        EvidenceType.CoauthorEdge,
        EvidenceType.GraphPath,
        EvidenceType.Community
      )
        .contains(e.evidenceType)
    ))
  }

  test(
    "calls, latency and retries are reported for the Retrieve stage audit, with no model fields"
  ) {
    val g = graph()
    var now = 0L
    g.onCall = _ => now += 5_000_000L
    val targets = Vector(OperationTarget(Op.ComponentLookup, Vector(rid(1), rid(2)), None, None))
    val q = multiPlan(targets, Vector(rid(1), rid(2)))
    val stage = new DeterministicRetrieval(GraphPortProvider.fixed(session(g)), limits(), () => now)
    val rep = stage.run(
      planned(q, Vector(OperationReadiness.Ready(Op.ComponentLookup, Vector(rid(1), rid(2))))),
      "s"
    )
      .toOption.get
    assert(rep.stats.calls == 2 && rep.stats.latencyMs == 10 && rep.stats.retries == 0)
    val a = rep.audit
    assert(a.stage == QueryStage.Retrieve && a.latencyMs == 10 && a.retryCount == 0)
    assert(a.inputTokens.isEmpty && a.outputTokens.isEmpty && a.modelId.isEmpty)
    assert(a.modelVersion.isEmpty && a.promptVersion.isEmpty && a.outputSchemaVersion.isEmpty)
  }

  test("store retries the port performed during the stage are counted") {
    val g = graph()
    var retried = 0
    g.onCall = _ => retried += 1
    val s = GraphSession(g, g.runId, g.served.map(_.key), 1L, () => retried)
    val targets = Vector(OperationTarget(Op.ComponentLookup, Vector(rid(1)), None, None))
    val stage = new DeterministicRetrieval(GraphPortProvider.fixed(s), limits())
    val rep = stage
      .execute(
        s,
        s.context("s"),
        multiPlan(targets, Vector(rid(1))),
        Vector(OperationReadiness.Ready(Op.ComponentLookup, Vector(rid(1)))),
        0
      )
      .toOption.get
    assert(rep.stats.retries == 1 && rep.audit.retryCount == 1)
  }

  test("the resolver's run and the session's run must be the same run") {
    val g = graph() // serves TestSupport.RunId
    val other = TestSupport.evidence(
      "evi:v1:" + "1" * 32,
      EvidenceType.IdentityMatch,
      runId = "run:v1:" + "c" * 32
    )
    val targets = Vector(OperationTarget(Op.ComponentLookup, Vector(rid(1)), None, None))
    val q = multiPlan(targets, Vector(rid(1)))
    val stage = new DeterministicRetrieval(GraphPortProvider.fixed(session(g)), limits())
    val r = stage.run(
      planned(
        q,
        Vector(OperationReadiness.Ready(Op.ComponentLookup, Vector(rid(1)))),
        Vector(other)
      ),
      "s"
    )
    r match
      case Left(RetrievalError.RunMismatch(expected, actual)) =>
        assert(expected == "run:v1:" + "c" * 32 && actual == g.runId)
      case x => fail(s"unexpected $x")
    assert(g.calls == 0)
  }

  test("a provider that cannot open a port gives a typed error, not an answer") {
    val provider = new GraphPortProvider:
      def current() = Left(StorageError.Transient("pointer read throttled"))
      def refresh() = current()
    val q = multiPlan(Vector.empty, Vector.empty)
    val r = new DeterministicRetrieval(provider, limits()).run(planned(q, Vector.empty), "s")
    assert(r.left.exists(_.isInstanceOf[RetrievalError.Unavailable]))
  }

  test("the evidence budget of the query is shared by the agents and the identity items count") {
    val g = graph()
    val targets = Vector(OperationTarget(Op.ComponentLookup, Vector(rid(1), rid(2)), None, None))
    val q = multiPlan(targets, Vector(rid(1), rid(2)))
    val ready = Vector(OperationReadiness.Ready(Op.ComponentLookup, Vector(rid(1), rid(2))))
    val max = limits().runtime.maxGraphEvidenceItems
    val s = session(g)
    val stage = new DeterministicRetrieval(GraphPortProvider.fixed(s), limits())
    // all but one item are used by the identity stage: the first researcher fits, the second does not
    val rep = stage.execute(s, s.context("s"), q, ready, max - 1).toOption.get
    val result = rep.results.head.asInstanceOf[CommunityResult]
    assert(rep.evidence.size == 1)
    assert(result.researchers(1).asInstanceOf[ResearcherOutcome.Found].cells.head ==
      WindowCell.BudgetExhausted(W1))
    assert(g.count("researcher") == 1, "no read is made for a cell with no evidence budget left")
  }
end DeterministicRetrievalSpec
