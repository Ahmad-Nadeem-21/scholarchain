package scholarchain.rag.plan

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{
  CollaborationMetric as M,
  OperationTarget,
  QueryOperation as Op,
  SchemaVersions,
  YearWindow
}
import scholarchain.rag.plan.PlannerTestSupport.*

/** Happy paths for every allowlisted operation, driven by the scripted fixtures keyed by prompt
  * version. If the prompt or its schema changes, `promptSha256` here no longer equals the
  * manifest's and the pin test fails until the fixtures are reviewed and re-pinned.
  */
class QueryPlannerFixtureSpec extends AnyFunSuite:

  private val prompt = library.get("query-planner").get

  test("the fixtures are pinned to the current prompt version and hash") {
    assert(fixtures.promptId == "query-planner")
    assert(
      fixtures.promptVersion == prompt.version && fixtures.promptSha256 == prompt.promptSha256,
      "the planner prompt or schema changed: review prompts/runtime and the scripted replies in " +
        "query-planner-v4.fixtures.json, bump the prompt version if the text changed, then re-pin"
    )
  }

  private def plan(f: Fixture) =
    val llm = newLlm()
    val a = agent(llm)
    scriptFirst(llm, a, f)
    (a.plan(s"q-${f.name}", f.question, Run), llm)

  private def planned(name: String): PlannedQuery =
    plan(fixture(name))._1.outcome.fold(f => fail(f.message), identity)

  private def win(s: Int, e: Int) = YearWindow(s, e)

  test("RESEARCHER_RANKING by DISTINCT_COAUTHOR_COUNT with a result limit and one window") {
    val p = planned("ranking-distinct-coauthors").plan
    assert(p.operations == Vector(Op.ResearcherRanking))
    assert(
      p.targets == Vector(
        OperationTarget(Op.ResearcherRanking, Vector.empty, Some(M.DistinctCoauthorCount), Some(5))
      )
    )
    assert(p.windows == Vector(win(2015, 2019)) && p.researcherNames.isEmpty)
  }

  test("MAXIMUM_TEAM_SIZE for one researcher, no window") {
    val p = planned("maximum-team-size").plan
    assert(p.operations == Vector(Op.MaximumTeamSize))
    assert(p.targets.head.researcherNames == Vector("Alda Quorvane") && p.windows.isEmpty)
  }

  test("DIRECT_COAUTHORS with the window 2020-2021") {
    val p = planned("direct-coauthors").plan
    assert(p.operations == Vector(Op.DirectCoauthors))
    assert(p.windows == Vector(win(2020, 2021)) && p.targets.head.resultLimit.isEmpty)
  }

  test("SHORTEST_PATH with exactly two names, in the order of the question") {
    val p = planned("shortest-path").plan
    assert(p.operations == Vector(Op.ShortestPath))
    assert(p.targets.head.researcherNames == Vector("Alda Quorvane", "Pell Ruskin"))
    assert(p.researcherNames == Vector("Alda Quorvane", "Pell Ruskin"))
  }

  test("COMPONENT_LOOKUP") {
    val p = planned("component-lookup").plan
    assert(p.operations == Vector(Op.ComponentLookup) && p.windows == Vector(win(2020, 2021)))
  }

  test("COMMUNITY_COMPARISON with two names") {
    val p = planned("community-comparison").plan
    assert(p.operations == Vector(Op.CommunityComparison))
    assert(p.targets.head.researcherNames.size == 2)
  }

  test("BRIDGE_RANKING ranks by BRIDGE") {
    val p = planned("bridge-ranking").plan
    assert(p.operations == Vector(Op.BridgeRanking))
    assert(p.targets.head.rankingMetric == Some(M.Bridge))
  }

  test("TEMPORAL_COMPARISON with two windows in the order asked") {
    val p = planned("temporal-comparison").plan
    assert(p.operations == Vector(Op.TemporalComparison))
    assert(p.windows == Vector(win(2005, 2014), win(2015, 2019)))
  }

  test("TOPIC_FILTER is accepted and flagged context-only; the topic is data") {
    val pq = planned("topic-filter")
    assert(pq.plan.operations == Vector(Op.ResearcherRanking, Op.TopicFilter))
    assert(pq.plan.topics == Vector("query optimization"))
    assert(pq.contextOnly == Vector(Op.TopicFilter) && pq.unsupported.isEmpty)
  }

  test("INSTITUTION_FILTER is accepted in the plan and flagged for the not-supported abstention") {
    val pq = planned("institution-filter")
    assert(pq.plan.operations.contains(Op.InstitutionFilter))
    assert(pq.plan.institutions == Vector("Quorvane Institute"))
    assert(pq.unsupported.map(_.operation) == Vector(Op.InstitutionFilter))
    assert(pq.unsupported.head.reason.contains("not supported"))
  }

  test("SEMANTIC_EXPLANATION needs no target") {
    val p = planned("semantic-explanation").plan
    assert(p.operations == Vector(Op.SemanticExplanation) && p.targets.isEmpty)
    assert(p.researcherNames == Vector("Alda Quorvane", "Pell Ruskin"))
  }

  test("all eleven allowlisted operations are covered by the single-reply fixtures") {
    val seen =
      fixtures.cases.filter(_.replies.size == 1).flatMap(f => planned(f.name).plan.operations)
    assert(seen.toSet == Op.values.toSet)
  }

  test("every plan is stamped from configuration and the caller, never from the model") {
    val lim = limits()
    fixtures.cases.filter(_.replies.size == 1).foreach { f =>
      val p = planned(f.name).plan
      assert(p.queryId == s"q-${f.name}" && p.question == f.question)
      assert(p.planVersion == SchemaVersions.QueryPlanVersion && p.planVersion == "plan-v2")
      assert(p.limits == lim.planLimits)
      assert(p.limits.graphLimit == 100 && p.limits.vectorLimit == 10 && p.limits.maxPathDepth == 4)
      val pr = p.provenance
      assert(pr.runId == Run.runId && pr.snapshot == Run.snapshot && pr.sourceRecordId == p.queryId)
      assert(pr.promptVersion == Some("query-planner-v4") && pr.modelVersion == Some("v1"))
      assert(pr.schemaVersion == "query-plan-v2")
    }
  }

  test("the request carries the configured output bound, temperature 0 and a bounded prompt") {
    val (result, llm) = plan(fixture("shortest-path"))
    assert(result.outcome.isRight)
    val req = llm.requests.head
    val lim = limits()
    assert(req.maxOutputTokens == lim.runtime.plannerMaxOutputTokens)
    assert(req.temperature == 0.0)
    assert(req.system.get.length + req.prompt.length <= lim.runtime.promptBudgetChars)
    assert(req.system.get == prompt.system)
  }

  test("malformed reply, then a valid one: one retry with a fixed notice and no model text") {
    val f = fixture("malformed-then-valid")
    val llm = newLlm()
    val a = agent(llm)
    val rejected = Vector(Rejection(RejectionCode.NotJson, ""))
    llm.answer(a.render(f.question, None).toOption.get._2, f.replies(0))
    llm.answer(
      a.render(f.question, Some(QueryPlannerAgent.retryNotice(2, 3, rejected))).toOption.get._2,
      f.replies(1)
    )
    val r = a.plan("q-retry", f.question, Run)
    assert(r.outcome.isRight, r.outcome.left.map(_.message))
    assert(llm.calls == 2)
    assert(r.calls.map(_.outcome) == Vector(
      PlannerCall.Outcome.Rejected(Vector(RejectionCode.NotJson)),
      PlannerCall.Outcome.Accepted
    ))
    val second = llm.requests(1).prompt
    assert(second.startsWith("Retry notice: this is attempt 2 of 3."))
    assert(second.contains("NOT_JSON"))
    assert(!second.contains("Sure! Here is the plan"))
    assert(r.audit.retryCount == 1)
  }
end QueryPlannerFixtureSpec
