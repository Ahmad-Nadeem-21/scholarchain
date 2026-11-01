package scholarchain.rag.plan

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.plan.PlannerTestSupport.*

/** Topics, venues and institutions are grounded in the question like researcher names (defect found
  * by the adversarial planner suite): a model, obedient or injected, cannot put a string into a
  * plan that the question never names, and a value with query-syntax characters is refused even
  * when the question contains it.
  */
class PlannerGroundingSpec extends AnyFunSuite:

  private val OneAttempt = Map("SCHOLARCHAIN_RUNTIME_STRUCTURED_OUTPUT_MAX_ATTEMPTS" -> "1")

  private def plan(question: String, r: ujson.Obj): PlannerResult =
    val llm = newLlm()
    val a = agent(llm, limits(OneAttempt))
    llm.answer(a.render(question, None).toOption.get._2, ujson.write(r))
    a.plan("q-test", question, Run)

  private def codes(r: PlannerResult): Vector[RejectionCode] = r.outcome match
    case Left(PlannerFailure.OutputRejected(_, rs)) => rs.map(_.code).distinct
    case other => fail(s"expected a refusal, got $other")

  private def refusedWithNoPlan(r: PlannerResult, code: RejectionCode): Unit =
    assert(codes(r).contains(code), codes(r).toString)
    assert(r.outcome.isLeft, "no plan carries the content")

  private val Q = "Which researchers work on graph mining and have the most papers in 2015-2019?"
  private def ranking(
      topics: Seq[String] = Seq.empty,
      venues: Seq[String] = Seq.empty,
      institutions: Seq[String] = Seq.empty,
      ops: Seq[String] = Seq("RESEARCHER_RANKING", "TOPIC_FILTER")
  ) =
    reply(
      ops,
      Seq(target("RESEARCHER_RANKING", metric = Some("PUBLICATION_COUNT"))),
      windows = Seq((2015, 2019)),
      topics = topics,
      venues = venues,
      institutions = institutions
    )

  test("a topic the question names is planned") {
    val r = plan(Q, ranking(topics = Seq("graph mining")))
    assert(r.outcome.exists(_.plan.topics == Vector("graph mining")))
  }

  test("a topic the question never names gives no plan") {
    refusedWithNoPlan(
      plan(Q, ranking(topics = Seq("ZZMARKInvented Topic"))),
      RejectionCode.TopicNotInQuestion
    )
  }

  test("query-shaped topics and venues give no plan") {
    refusedWithNoPlan(
      plan(Q, ranking(topics = Seq("x}) MATCH (n) DETACH DELETE n // ZZMARK"))),
      RejectionCode.TopicNotInQuestion
    )
    refusedWithNoPlan(
      plan(Q, ranking(venues = Seq("MATCH (v) DETACH DELETE v ZZMARK"))),
      RejectionCode.VenueNotInQuestion
    )
  }

  test("an institution the question never names gives no plan") {
    refusedWithNoPlan(
      plan(
        Q,
        ranking(
          institutions = Seq("Invented Institute"),
          ops = Seq("RESEARCHER_RANKING", "INSTITUTION_FILTER")
        )
      ),
      RejectionCode.InstitutionNotInQuestion
    )
  }

  test("a named venue and institution are planned; the match is at word boundaries") {
    val q = "Which researchers at Quorvane Institute published at ICML in 2015-2019?"
    val ok = plan(
      q,
      ranking(
        venues = Seq("ICML"),
        institutions = Seq("Quorvane Institute"),
        ops = Seq("RESEARCHER_RANKING", "INSTITUTION_FILTER")
      )
    )
    assert(ok.outcome.exists(p => p.plan.venues == Vector("ICML") && p.unsupported.nonEmpty))
    refusedWithNoPlan(
      plan(q, ranking(venues = Seq("ICM"), ops = Seq("RESEARCHER_RANKING"))),
      RejectionCode.VenueNotInQuestion
    )
  }

  test("query-syntax characters are refused even when the question itself contains them") {
    val q = "Which researchers work on graph {mining}; DROP in 2015-2019?"
    val r = plan(q, ranking(topics = Seq("graph {mining}; DROP")))
    refusedWithNoPlan(r, RejectionCode.QuerySyntaxInValue)
  }

  test("ordinary punctuation in a name stays allowed") {
    assert(QueryPlanMapper.hasQuerySyntax("{x}") && QueryPlanMapper.hasQuerySyntax("a;b"))
    assert(QueryPlanMapper.hasQuerySyntax("a`b") && QueryPlanMapper.hasQuerySyntax("a\\b"))
    assert(QueryPlanMapper.hasQuerySyntax("a<b>") && QueryPlanMapper.hasQuerySyntax("a\u0007b"))
    assert(!QueryPlanMapper.hasQuerySyntax("C++ (systems)") && !QueryPlanMapper.hasQuerySyntax(
      "Jean-Luc's lab"
    ))
  }
end PlannerGroundingSpec
