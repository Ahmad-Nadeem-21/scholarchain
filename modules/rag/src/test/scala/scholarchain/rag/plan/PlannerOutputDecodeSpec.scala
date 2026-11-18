package scholarchain.rag.plan

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{CollaborationMetric as M, QueryOperation as Op, YearWindow}
import scholarchain.rag.json.SchemaCheck
import scholarchain.rag.plan.PlannerTestSupport.*

/** FIXTURE. PlannerOutput.decode builds the core targets from the flat query-planner-output-v2
  * reply (phase 15, D-07): one rule per operation class, and a refusal, never a guess, where one
  * flat reply cannot say what the question needs.
  */
class PlannerOutputDecodeSpec extends AnyFunSuite:

  private val schema = library.get("query-planner").get

  /** Schema check, then decode: the way the planner agent takes a reply. */
  private def decoded(
      ops: Seq[String],
      names: Seq[String] = Seq.empty,
      metric: Option[String] = None,
      limit: Option[Int] = None,
      windows: Seq[(Int, Int)] = Seq.empty
  ): Either[Vector[Rejection], PlannerOutput] =
    val json = reply(ops, Seq(target(ops.head, metric = metric, limit = limit)), names, windows)
    assert(SchemaCheck.check(schema.compiledSchema, json).isEmpty, ujson.write(json))
    PlannerOutput.decode(json)

  private def targetsOf(o: Either[Vector[Rejection], PlannerOutput]) =
    o.fold(r => fail(r.toString), _.targets)

  private def planInvalid(o: Either[Vector[Rejection], PlannerOutput]): Unit =
    o match
      case Left(rs) => assert(rs.forall(_.code == RejectionCode.PlanInvalid), rs.toString)
      case Right(v) => fail(s"expected PLAN_INVALID, got $v")

  test("RESEARCHER_RANKING: the metric and the limit, no names") {
    val t = targetsOf(decoded(
      Seq("RESEARCHER_RANKING"),
      metric = Some("WEIGHTED_DEGREE"),
      limit = Some(7)
    ))
    assert(t == Vector(PlannerTarget(
      Op.ResearcherRanking,
      Vector.empty,
      Some(M.WeightedDegree),
      Some(7)
    )))
  }

  test("BRIDGE_RANKING: BRIDGE whether or not the reply names it, plus the limit") {
    val withMetric =
      targetsOf(decoded(Seq("BRIDGE_RANKING"), metric = Some("BRIDGE"), limit = Some(3)))
    val without = targetsOf(decoded(Seq("BRIDGE_RANKING")))
    assert(withMetric == Vector(PlannerTarget(
      Op.BridgeRanking,
      Vector.empty,
      Some(M.Bridge),
      Some(3)
    )))
    assert(without == Vector(PlannerTarget(Op.BridgeRanking, Vector.empty, Some(M.Bridge), None)))
  }

  test("a name-taking operation gets the whole name list; DIRECT_COAUTHORS also the limit") {
    val names = Seq("Alda Quorvane")
    Seq("MAXIMUM_TEAM_SIZE", "COMPONENT_LOOKUP", "TEMPORAL_COMPARISON").foreach { op =>
      val t = targetsOf(decoded(Seq(op), names, windows = Seq((2015, 2019), (2020, 2024))))
      assert(
        t.map(x => (x.operation.wire, x.researcherNames, x.rankingMetric, x.resultLimit)) ==
          Vector((op, names.toVector, None, None)),
        op
      )
    }
    val d = targetsOf(decoded(Seq("DIRECT_COAUTHORS"), names, limit = Some(5)))
    assert(d == Vector(PlannerTarget(Op.DirectCoauthors, names.toVector, None, Some(5))))
    val pair = Seq("Alda Quorvane", "Pell Ruskin")
    assert(targetsOf(decoded(Seq("SHORTEST_PATH"), pair)).head.researcherNames == pair.toVector)
    assert(targetsOf(decoded(
      Seq("COMMUNITY_COMPARISON"),
      pair
    )).head.researcherNames == pair.toVector)
  }

  test("context operations get no target; the reply's names stay in researcherNames") {
    val o = decoded(Seq("SEMANTIC_EXPLANATION"), Seq("Alda Quorvane")).toOption.get
    assert(o.targets.isEmpty && o.researcherNames == Vector("Alda Quorvane"))
    val topic = decoded(Seq("TOPIC_FILTER")).toOption.get
    assert(topic.targets.isEmpty)
    assert(decoded(Seq("INSTITUTION_FILTER")).toOption.get.targets.isEmpty)
  }

  test("windows are year ranges written as YYYY-YYYY") {
    val o = decoded(
      Seq("RESEARCHER_RANKING"),
      metric = Some("PUBLICATION_COUNT"),
      windows = Seq((2015, 2019))
    ).toOption.get
    assert(o.windows == Vector(YearWindow(2015, 2019)))
  }

  test("several operations: one target per operation that needs one, in the reply's order") {
    val json = reply(
      Seq("RESEARCHER_RANKING", "TOPIC_FILTER", "BRIDGE_RANKING"),
      Seq(target("RESEARCHER_RANKING", metric = Some("PUBLICATION_COUNT"))),
      topics = Seq("graph mining")
    )
    val o = PlannerOutput.decode(json).toOption.get
    assert(o.targets.map(_.operation) == Vector(Op.ResearcherRanking, Op.BridgeRanking))
    assert(o.targets.map(_.rankingMetric) == Vector(Some(M.PublicationCount), Some(M.Bridge)))
  }

  // ---------------------------------------------------------------- multi-operation rule

  test("two name-taking operations over one name: both get it") {
    val o = decoded(Seq("DIRECT_COAUTHORS", "MAXIMUM_TEAM_SIZE"), Seq("Alda Quorvane")).toOption.get
    assert(o.targets.map(_.operation) == Vector(Op.DirectCoauthors, Op.MaximumTeamSize))
    assert(o.targets.forall(_.researcherNames == Vector("Alda Quorvane")))
  }

  test("two operations about the pair as a whole (path and communities) share the pair") {
    val pair = Seq("Alda Quorvane", "Pell Ruskin")
    val o = decoded(Seq("SHORTEST_PATH", "COMMUNITY_COMPARISON"), pair).toOption.get
    assert(o.targets.forall(_.researcherNames == pair.toVector))
  }

  test("two name-taking operations over several names need different name sets: PLAN_INVALID") {
    val two = Seq("Alda Quorvane", "Pell Ruskin")
    Seq(
      Seq("SHORTEST_PATH", "DIRECT_COAUTHORS"),
      Seq("COMMUNITY_COMPARISON", "COMPONENT_LOOKUP"),
      Seq("DIRECT_COAUTHORS", "MAXIMUM_TEAM_SIZE"),
      Seq("TEMPORAL_COMPARISON", "SHORTEST_PATH")
    ).foreach(ops => planInvalid(decoded(ops, two)))
  }

  test("a result limit needs at least one operation that takes it") {
    planInvalid(decoded(Seq("MAXIMUM_TEAM_SIZE"), Seq("Alda Quorvane"), limit = Some(3)))
    planInvalid(decoded(Seq("TOPIC_FILTER"), limit = Some(3)))
  }

  test("rag-r6: one limit applies jointly to every ranking operation (each gets the same limit)") {
    val t = targetsOf(
      decoded(
        Seq("RESEARCHER_RANKING", "BRIDGE_RANKING", "TOPIC_FILTER"),
        metric = Some("DISTINCT_COAUTHOR_COUNT"),
        limit = Some(10)
      )
    )
    assert(
      t == Vector(
        PlannerTarget(Op.ResearcherRanking, Vector.empty, Some(M.DistinctCoauthorCount), Some(10)),
        PlannerTarget(Op.BridgeRanking, Vector.empty, Some(M.Bridge), Some(10))
      )
    )
    // without a limit neither ranking gets one
    val none = targetsOf(
      decoded(
        Seq("RESEARCHER_RANKING", "BRIDGE_RANKING"),
        metric = Some("PUBLICATION_COUNT")
      )
    )
    assert(none.forall(_.resultLimit.isEmpty))
  }

  test("rag-r6: a limit is still refused where it would count two kinds of rows") {
    // DIRECT_COAUTHORS counts one researcher's coauthors; a ranking counts ranked researchers
    val r = decoded(
      Seq("DIRECT_COAUTHORS", "BRIDGE_RANKING"),
      Seq("Alda Quorvane"),
      limit = Some(3)
    )
    planInvalid(r)
    assert(r.left.exists(_.exists(_.detail.contains("DIRECT_COAUTHORS"))), r.toString)
    planInvalid(
      decoded(
        Seq("DIRECT_COAUTHORS", "RESEARCHER_RANKING"),
        Seq("Alda Quorvane"),
        metric = Some("PUBLICATION_COUNT"),
        limit = Some(3)
      )
    )
    // without the limit the same plan decodes (the limit is the only conflict)
    assert(
      decoded(Seq("DIRECT_COAUTHORS", "BRIDGE_RANKING"), Seq("Alda Quorvane")).isRight
    )
  }

  test("a ranking metric needs RESEARCHER_RANKING, or BRIDGE with BRIDGE_RANKING") {
    // rag-r10: on a plan with NO ranking operation the metric is ignored (dropped, with a code)
    val ignored =
      decoded(Seq("DIRECT_COAUTHORS"), Seq("Alda Quorvane"), metric = Some("WEIGHTED_DEGREE"))
        .toOption.get
    assert(ignored.rankingMetric.isEmpty && ignored.targets.forall(_.rankingMetric.isEmpty))
    assert(
      ignored.normalizations ==
        Vector(Normalization(NormalizationCode.RankingMetricIgnored, "$.rankingMetric"))
    )
    // a plan WITH a ranking operation keeps the strict rule
    planInvalid(decoded(Seq("BRIDGE_RANKING"), metric = Some("K_CORE")))
    assert(decoded(Seq("BRIDGE_RANKING"), metric = Some("BRIDGE")).isRight)
  }

  test("a reply with a wire value this build does not know is a refusal, not a default") {
    val json = reply(Seq("DIRECT_COAUTHORS"), Seq.empty, Seq("Alda Quorvane"))
    json("operations") = ujson.Arr("RUN_CYPHER")
    assert(
      PlannerOutput.decode(json).left.exists(_.forall(_.code == RejectionCode.SchemaViolation))
    )
    val badWindow = reply(Seq("DIRECT_COAUTHORS"), Seq.empty, Seq("Alda Quorvane"))
    badWindow("windows") = ujson.Arr("soon")
    assert(PlannerOutput.decode(badWindow).isLeft)
  }
end PlannerOutputDecodeSpec
