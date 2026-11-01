package scholarchain.rag.pipeline

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{QueryOperation as Op, QueryStage}
import scholarchain.rag.plan.PlannerTestSupport.*
import scholarchain.rag.plan.{PlannerFailure, QueryPlannerAgent}
import scholarchain.rag.resolve.{
  FakeGraph,
  NameOutcome,
  OperationReadiness,
  ResearcherResolverAgent
}
import scholarchain.rag.resolve.FakeGraph.*

/** PLAN then RESOLVE, end to end over the scripted model and the fake graph port. */
class QueryFrontEndSpec extends AnyFunSuite:

  private def frontEnd(g: FakeGraph, llm: scholarchain.core.modelcall.DeterministicLlm) =
    val lim = limits()
    val planner = QueryPlannerAgent.create(llm, library, lim, stepClock()).toOption.get
    (planner, new QueryFrontEnd(planner, new ResearcherResolverAgent(g, lim, stepClock())))

  private val directQuestion = "List the direct coauthors of Alda Quorvane in 2020-2021."

  private def scripted(question: String, reply: ujson.Obj) =
    val llm = newLlm()
    val (planner, fe) = frontEnd(new FakeGraph, llm)
    llm.answer(planner.render(question, None).toOption.get._2, ujson.write(reply))
    (llm, fe)

  test("a question with a unique, accepted researcher is planned and ready") {
    val g = new FakeGraph
    g.candidatesByKey = Map("alda quorvane" -> Vector(candidate(1, "Alda Quorvane")))
    val llm = newLlm()
    val (planner, fe) = frontEnd(g, llm)
    llm.answer(
      planner.render(directQuestion, None).toOption.get._2,
      fixture("direct-coauthors").replies.head
    )
    fe.run("q-1", directQuestion, Run) match
      case p: FrontEndResult.Planned =>
        assert(p.resolution.ready == Vector(OperationReadiness.Ready(
          Op.DirectCoauthors,
          Vector(rid(1))
        )))
        assert(p.abstentionReason.isEmpty)
        assert(p.audits.map(_.stage) == Vector(QueryStage.Plan, QueryStage.Resolve))
        assert(p.planned.plan.queryId == "q-1")
      case other => fail(s"unexpected $other")
  }

  test("an ambiguous researcher makes the whole query abstain with IDENTITY_NOT_RESOLVED") {
    val g = new FakeGraph
    g.candidatesByKey =
      Map("alda quorvane" -> Vector(candidate(1, "Alda Quorvane"), candidate(2, "Alda Quorvane")))
    val llm = newLlm()
    val (planner, fe) = frontEnd(g, llm)
    llm.answer(
      planner.render(directQuestion, None).toOption.get._2,
      fixture("direct-coauthors").replies.head
    )
    fe.run("q-2", directQuestion, Run) match
      case p: FrontEndResult.Planned =>
        assert(p.resolution.ready.isEmpty)
        assert(p.abstentionReason == Some("IDENTITY_NOT_RESOLVED"))
        assert(p.resolution.outcomes.head.isInstanceOf[NameOutcome.Ambiguous])
      case other => fail(s"unexpected $other")
  }

  test("a plan with no usable output abstains with the planner's code and runs no resolver") {
    val g = new FakeGraph
    val (_, fe) = frontEnd(g, newLlm()) // unscripted model: not JSON on every attempt
    fe.run("q-3", directQuestion, Run) match
      case f: FrontEndResult.PlanFailed =>
        assert(f.failure.isInstanceOf[PlannerFailure.OutputRejected])
        assert(f.abstentionReason == Some("PLANNER_OUTPUT_REJECTED"))
        assert(f.audits.map(_.stage) == Vector(QueryStage.Plan))
      case other => fail(s"unexpected $other")
    assert(g.totalCalls == 0)
  }

  test("an institution-only question abstains as not supported, without a graph read") {
    val q = "What do researchers at Quorvane Institute publish?"
    val (_, fe) = scripted(q, reply(Seq("INSTITUTION_FILTER")))
    fe.run("q-4", q, Run) match
      case p: FrontEndResult.Planned =>
        assert(p.abstentionReason == Some("OPERATION_NOT_SUPPORTED"))
        assert(p.planned.unsupported.map(_.operation) == Vector(Op.InstitutionFilter))
      case other => fail(s"unexpected $other")
  }

  test("a question whose operations need no names proceeds without any graph read") {
    val q = "Who has the most papers between 2015 and 2019?"
    val (_, fe) = scripted(
      q,
      reply(
        Seq("RESEARCHER_RANKING"),
        Seq(target("RESEARCHER_RANKING", metric = Some("PUBLICATION_COUNT"))),
        windows = Seq((2015, 2019))
      )
    )
    fe.run("q-5", q, Run) match
      case p: FrontEndResult.Planned =>
        assert(p.abstentionReason.isEmpty && p.resolution.graphCalls == 0)
        assert(p.resolution.ready.map(_.operation) == Vector(Op.ResearcherRanking))
      case other => fail(s"unexpected $other")
  }
