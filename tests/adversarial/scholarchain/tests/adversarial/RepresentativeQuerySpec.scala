package scholarchain.tests.adversarial

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{CollaborationMetric, QueryOperation, YearWindow}
import scholarchain.rag.json.SchemaCheck
import scholarchain.rag.pipeline.PipelineResult
import scholarchain.rag.plan.{
  PlannedQuery,
  PlannerFailure,
  PlannerOutput,
  QueryPlanMapper,
  RejectionCode
}
import scholarchain.tests.support.*

/** Phase 15, D-03 item 4, test-engineer t8. The spec's representative query ("Which ten researchers
  * have the broadest coauthorship networks in distributed systems since 2015, which of them have
  * published papers with the largest author teams, and which of them are most important for
  * connecting otherwise separate collaboration communities?", docs/course-spec.md) under the active
  * planner contract (query-planner-v5 / query-planner-output-v2, one flat name list):
  *
  *   - (a) a question that mixes two researchers' different operations ends in a TYPED abstention
  *     (`PLANNER_OUTPUT_REJECTED`, rejection `PLAN_INVALID`), and that code reaches the API;
  *   - (b) the representative query plans and runs end to end, to the extent the contract can say
  *     it (the shape the contract can express passes; the parts it cannot are separate tests that
  *     state exactly what is missing);
  *   - (c) no benchmark question depends on a mixed-researcher question succeeding.
  *
  * All data is FIXTURE. There is no model and no AWS call.
  */
class RepresentativeQuerySpec extends AnyFunSuite:

  /** The spec's exact wording, checked against docs/course-spec.md below. */
  private val SpecQuestion =
    "Which ten researchers have the broadest coauthorship networks in distributed systems since 2015, " +
      "which of them have published papers with the largest author teams, and which of them are most " +
      "important for connecting otherwise separate collaboration communities?"

  /** The window "since 2015" resolves to when the run serves 2015-2023 (the fixture's works span
    * 2020 to 2023, so the full-span window holds all of them).
    */
  private val FullSpan = YearWindow(2015, 2023)

  /** The same fixture works, loaded with ONE served window 2015-2023 (its own Spark run). */
  private lazy val fullSpanGraph = Phase9Graph.withWindows(Vector(FullSpan))

  private lazy val plannerSchema = Phase9Support.library.get("query-planner").get.compiledSchema

  private def plan(
      question: String,
      ops: Seq[String],
      names: Seq[String] = Seq.empty,
      windows: Seq[(Int, Int)] = Seq.empty,
      topics: Seq[String] = Seq.empty,
      metric: Option[String] = None,
      limit: Option[Int] = None,
      served: Vector[String] = Vector.empty
  ): Either[PlannerFailure, PlannedQuery] =
    // a model that gives the same reply on every attempt, so a refusal shows its own reason and
    // not the NOT_JSON of an unscripted retry prompt
    val reply = Phase9Support.reply(
      ops,
      names,
      windows,
      topics,
      rankingMetric = metric,
      resultLimit = limit
    )
    assert(SchemaCheck.check(plannerSchema, reply).isEmpty, ujson.write(reply))
    val llm = new ScriptedModel(Phase9Support.model, _ => ujson.write(reply))
    val agent = Phase9Support.planner(llm)
    agent.plan("q-t8", question, Phase9Graph.runContext, served).outcome

  // ------------------------------------------------------------------ the contract in force

  test("the active planner is query-planner-v5 with query-planner-output-v2") {
    val agent = Phase9Support.planner(Phase9Support.newLlm())
    assert(agent.promptVersion == "query-planner-v5", agent.promptVersion)
    assert(agent.outputSchemaVersion == "query-planner-output-v2", agent.outputSchemaVersion)
  }

  test("the representative query used here is the spec's own wording (docs/course-spec.md)") {
    val spec = Files.readString(
      MrFixture.repoRoot.resolve("docs").resolve("course-spec.md"),
      UTF_8
    )
    assert(spec.contains(SpecQuestion), "the representative query in docs/course-spec.md changed")
  }

  // ------------------------------------------------------------------ (a) typed abstention

  test(
    "(a) a mixed-researcher plan (coauthors of one, a path between two) is refused as typed PLANNER_OUTPUT_REJECTED / PLAN_INVALID"
  ) {
    val q = "Who are the direct coauthors of Alice Arden between 2020 and 2021, and is there a " +
      "path between Alice Arden and Gus Gale?"
    plan(
      q,
      Seq("DIRECT_COAUTHORS", "SHORTEST_PATH"),
      Seq("Alice Arden", "Gus Gale"),
      Seq((2020, 2021))
    ) match
      case Left(f: PlannerFailure.OutputRejected) =>
        assert(f.code == "PLANNER_OUTPUT_REJECTED", f.code)
        assert(f.rejections.nonEmpty && f.rejections.forall(_.code == RejectionCode.PlanInvalid))
        assert(f.rejections.forall(_.code.wire == "PLAN_INVALID"), f.rejections.toString)
      case other => fail(s"expected a typed OutputRejected, got $other")
  }

  test(
    "(a) in the pipeline the mixed question ends ABSTAINED with reasonCode PLANNER_OUTPUT_REJECTED and the synthesis model is never called"
  ) {
    val q = "Who are the direct coauthors of Alice Arden between 2020 and 2021, and is there a " +
      "path between Alice Arden and Gus Gale?"
    val reply = ujson.write(
      Phase9Support.reply(
        Seq("DIRECT_COAUTHORS", "SHORTEST_PATH"),
        Seq("Alice Arden", "Gus Gale"),
        Seq((2020, 2021))
      )
    )
    val o = Phase9Pipeline.run(RunSpec("q-t8-mixed", q, reply))
    o.result match
      case a: PipelineResult.Abstained =>
        assert(a.abstention.reasonCode == "PLANNER_OUTPUT_REJECTED", a.abstention.reasonCode)
      case other => fail(s"expected Abstained, got ${other.getClass.getSimpleName}")
    assert(o.synthesisPrompt.isEmpty, "the synthesis stage ran for a refused plan")
  }

  test(
    "(a) through the HTTP API the mixed question is a 200 ABSTAINED with abstention.reasonCode PLANNER_OUTPUT_REJECTED, and the stored job result says the same"
  ) {
    val rig = new ServicesRig()
    try
      val k = Api.fresh("t8-mixed")
      val r = rig.post(SvcQuestions.Mixed, k)
      assert(r.status == 200 && r.json("status").str == "ABSTAINED", r.body)
      assert(r.json("abstention")("reasonCode").str == "PLANNER_OUTPUT_REJECTED", r.body)
      assert(r.json.obj.get("claims").isEmpty, "an abstention carries no claims")
      assert(rig.synthLlm.calls.get == 0, "the synthesis model was called")
      val jobId = scholarchain.storage.dynamodb.QuerySessions.sessionIdFor("alice", k).toOption.get
      val res = rig.get(s"/v1/jobs/$jobId/result")
      assert(res.status == 200 && res.json("status").str == "ABSTAINED", res.body)
      assert(res.json("abstention")("reasonCode").str == "PLANNER_OUTPUT_REJECTED", res.body)
    finally rig.close()
  }

  // ------------------------------------------------------------------ (b) the representative query

  test(
    "(b) the spec's question plans: ranking + bridge ranking + topic filter, joint limit 10, 'since 2015' resolved by code to the maximum served end"
  ) {
    val p = plan(
      SpecQuestion,
      Seq("RESEARCHER_RANKING", "BRIDGE_RANKING", "TOPIC_FILTER"),
      topics = Seq("distributed systems"),
      windows = Seq((2015, 9999)),
      metric = Some("DISTINCT_COAUTHOR_COUNT"),
      limit = Some(10),
      served = Vector("2015-2023")
    ).fold(f => fail(s"${f.code}: ${f.message}"), identity)
    assert(p.plan.operations.toSet == Set(
      QueryOperation.ResearcherRanking,
      QueryOperation.BridgeRanking,
      QueryOperation.TopicFilter
    ))
    assert(p.plan.topics == Vector("distributed systems"))
    assert(p.plan.windows == Vector(FullSpan), p.plan.windows.toString)
    assert(p.plan.researcherNames.isEmpty)
    assert(
      p.plan.targets.map(_.operation).toSet ==
        Set(QueryOperation.ResearcherRanking, QueryOperation.BridgeRanking),
      p.plan.targets.toString
    )
    assert(p.plan.targets.forall(_.resultLimit.contains(10)), p.plan.targets.toString)
    val ranking = p.plan.targets.find(_.operation == QueryOperation.ResearcherRanking).get
    assert(ranking.rankingMetric.contains(CollaborationMetric.DistinctCoauthorCount))
    assert(p.contextOnly == Vector(QueryOperation.TopicFilter))
    assert(p.unsupported.isEmpty)
    assert(p.openWindows.map(_.resolved) == Vector(FullSpan))
    assert(p.openWindows.map(_.startYear) == Vector(2015))
  }

  test("(b) the open end is the maximum served end among windows that reach the start year") {
    val p = plan(
      SpecQuestion,
      Seq("RESEARCHER_RANKING", "TOPIC_FILTER"),
      topics = Seq("distributed systems"),
      windows = Seq((2015, 9999)),
      metric = Some("DISTINCT_COAUTHOR_COUNT"),
      limit = Some(10),
      served = Vector("2010-2014", "2020-2021", "2022-2023")
    ).fold(f => fail(s"${f.code}: ${f.message}"), identity)
    assert(p.plan.windows == Vector(FullSpan), p.plan.windows.toString)
  }

  test(
    "(b) no served window reaches 2015: the plan is refused PLAN_INVALID, no end year is invented"
  ) {
    plan(
      SpecQuestion,
      Seq("RESEARCHER_RANKING", "TOPIC_FILTER"),
      topics = Seq("distributed systems"),
      windows = Seq((2015, 9999)),
      metric = Some("DISTINCT_COAUTHOR_COUNT"),
      limit = Some(10),
      served = Vector("2010-2014")
    ) match
      case Left(f: PlannerFailure.OutputRejected) =>
        assert(f.rejections.map(_.code.wire).contains("PLAN_INVALID"), f.rejections.toString)
      case other => fail(s"expected a typed OutputRejected, got $other")
  }

  test("(b) a model-written end year the question does not give is still YEAR_NOT_IN_QUESTION") {
    plan(
      SpecQuestion,
      Seq("RESEARCHER_RANKING", "TOPIC_FILTER"),
      topics = Seq("distributed systems"),
      windows = Seq((2015, 2023)),
      metric = Some("DISTINCT_COAUTHOR_COUNT"),
      limit = Some(10),
      served = Vector("2015-2023")
    ) match
      case Left(f: PlannerFailure.OutputRejected) =>
        assert(
          f.rejections.map(_.code.wire).contains("YEAR_NOT_IN_QUESTION"),
          f.rejections.toString
        )
      case other => fail(s"expected a typed OutputRejected, got $other")
  }

  // rag-r7: a question that mixes a closed and an open period is refused (the open reading needs
  // no other year and no end word)
  Seq(
    "Which researchers in distributed systems have the most coauthors since 2015, ending 2019?",
    "Which researchers in distributed systems have the most coauthors since 2015 to 2019?"
  ).foreach { q =>
    test(
      s"(b) closed plus open period is refused YEAR_NOT_IN_QUESTION -> PLANNER_OUTPUT_REJECTED: '$q'"
    ) {
      assert(!QueryPlanMapper.hasOpenStartCue(q, 2015))
      plan(
        q,
        Seq("RESEARCHER_RANKING", "TOPIC_FILTER"),
        topics = Seq("distributed systems"),
        windows = Seq((2015, 9999)),
        metric = Some("DISTINCT_COAUTHOR_COUNT"),
        limit = Some(10),
        served = Vector("2015-2023")
      ) match
        case Left(f: PlannerFailure.OutputRejected) =>
          assert(f.code == "PLANNER_OUTPUT_REJECTED", f.code)
          assert(
            f.rejections.nonEmpty && f.rejections.forall(_.code == RejectionCode.YearNotInQuestion),
            f.rejections.toString
          )
        case other => fail(s"expected a typed OutputRejected, got $other")
    }
  }

  test(
    "(b) a caller that passes no served windows gets PLAN_INVALID for 'since 2015' (nothing to resolve against)"
  ) {
    plan(
      SpecQuestion,
      Seq("RESEARCHER_RANKING", "TOPIC_FILTER"),
      topics = Seq("distributed systems"),
      windows = Seq((2015, 9999)),
      metric = Some("DISTINCT_COAUTHOR_COUNT"),
      limit = Some(10)
    ) match
      case Left(f: PlannerFailure.OutputRejected) =>
        assert(f.rejections.map(_.code.wire).contains("PLAN_INVALID"), f.rejections.toString)
      case other => fail(s"expected a typed OutputRejected, got $other")
  }

  test(
    "(b) team size for the ranked researchers: a name-less MAXIMUM_TEAM_SIZE next to a ranking plans"
  ) {
    val p = plan(
      SpecQuestion,
      Seq("RESEARCHER_RANKING", "MAXIMUM_TEAM_SIZE", "BRIDGE_RANKING", "TOPIC_FILTER"),
      topics = Seq("distributed systems"),
      windows = Seq((2015, 9999)),
      metric = Some("DISTINCT_COAUTHOR_COUNT"),
      limit = Some(10),
      served = Vector("2015-2023")
    ).fold(f => fail(s"${f.code}: ${f.message}"), identity)
    val team = p.plan.targets.find(_.operation == QueryOperation.MaximumTeamSize).get
    assert(team.researcherNames.isEmpty)
    assert(p.plan.windows == Vector(FullSpan))
  }

  test(
    "(b) one limit does not combine with DIRECT_COAUTHORS plus a ranking (PLAN_INVALID, typed)"
  ) {
    plan(
      "Who are the direct coauthors of Alice Arden between 2020 and 2021, and which ten " +
        "researchers have the broadest coauthorship networks?",
      Seq("DIRECT_COAUTHORS", "RESEARCHER_RANKING"),
      Seq("Alice Arden"),
      windows = Seq((2020, 2021)),
      metric = Some("DISTINCT_COAUTHOR_COUNT"),
      limit = Some(10)
    ) match
      case Left(f: PlannerFailure.OutputRejected) =>
        assert(f.rejections.map(_.code.wire).contains("PLAN_INVALID"), f.rejections.toString)
      case other => fail(s"expected a typed OutputRejected, got $other")
  }

  private val RepresentativeOps =
    Seq("RESEARCHER_RANKING", "MAXIMUM_TEAM_SIZE", "BRIDGE_RANKING", "TOPIC_FILTER")

  private def representativeReply: String =
    ujson.write(
      Phase9Support.reply(
        RepresentativeOps,
        windows = Seq((2015, 9999)),
        topics = Seq("distributed systems"),
        rankingMetric = Some("DISTINCT_COAUTHOR_COUNT"),
        resultLimit = Some(10)
      )
    )

  /** The claims an honest model writes for the representative query: one ranking claim per ranking
    * item, and for every ranked researcher a team-size claim and a bridge claim, each read from the
    * researcher's OWN stored item (never from a ranking row).
    */
  private def honestClaims(view: Option[PromptView]): Vector[ujson.Obj] = view match
    case None => Vector.empty
    case Some(v) =>
      def winOf(l: GLine): String =
        val w = l.text("window")
        s"${w("startYear").num.toInt}-${w("endYear").num.toInt}"
      def rankingClaim(l: GLine, metric: String): ujson.Obj =
        ClaimScript.claim(
          ujson.Obj(
            "type" -> "RANKING",
            "cite" -> ujson.Arr(l.id),
            "metric" -> metric,
            "value" -> "@rows.0.value",
            "window" -> winOf(l),
            "who" -> ujson.Arr("@rows:2"),
            "rankPositions" -> ujson.Arr("@rows:2")
          ),
          v
        )
      val rankings = v.graph.filter(_.kind == "RANKING")
      val byMetric = rankings.find(_.text("metric").str == "DISTINCT_COAUTHOR_COUNT").get
      val bridgeRank = rankings.find(_.text("metric").str == "BRIDGE").get
      val ranked = byMetric.text("rows").arr.map(_("researcherId").str).toVector
      def item(group: String, id: String): GLine =
        v.graph.find(l =>
          l.kind == "GRAPH_METRIC" && l.text.obj.get("measureGroup").exists(_.str == group) &&
            l.text("researcherId").str == id
        ).getOrElse(throw new AssertionError(s"no $group item for $id"))
      def num(x: ujson.Value): String = x match
        case ujson.Str(s) => s
        case other => ujson.write(other)
      Vector(
        rankingClaim(byMetric, "DISTINCT_COAUTHOR_COUNT"),
        rankingClaim(bridgeRank, "BRIDGE")
      ) ++ ranked.flatMap { id =>
        val t = item("maximum-team", id)
        val s = item("structure", id)
        Vector(
          ClaimScript.record(
            "TEAM_SIZE",
            Vector(t.id),
            metric = Some("MAXIMUM_COAUTHORS_ON_ONE_PAPER"),
            value = Some(num(t.text("maximumCoauthorsOnOnePaper"))),
            window = Some(winOf(t)),
            researcherIds = Vector(id)
          ),
          ClaimScript.record(
            "BRIDGE",
            Vector(s.id),
            metric = Some("BRIDGE"),
            value = Some(num(s.text("bridgeScore"))),
            window = Some(winOf(s)),
            researcherIds = Vector(id)
          )
        )
      }

  test(
    "(b) END TO END: the representative question reaches ANSWERED in the Phase 9 rig with every claim VERIFIED, including team size and bridge for each ranked researcher, and the OPEN_WINDOW_RESOLVED statement"
  ) {
    val o = Phase9Pipeline.run(
      RunSpec(
        "q-t9-repr",
        SpecQuestion,
        representativeReply,
        claims = honestClaims,
        graph = () => fullSpanGraph
      )
    )
    o.result match
      case a: PipelineResult.Answered =>
        val verdicts = a.verification.toVector.flatMap(_.verdicts)
        val ids = o.view.get.graph
          .find(l => l.kind == "RANKING" && l.text("metric").str == "DISTINCT_COAUTHOR_COUNT")
          .get.text("rows").arr.map(_("researcherId").str).toVector
        assert(ids.nonEmpty, "the ranking returned no researcher")
        assert(ids.size <= 10, s"the joint limit is 10, got ${ids.size}")
        // 2 ranking claims + (team size + bridge) per ranked researcher
        assert(
          verdicts.size == 2 + 2 * ids.size,
          s"${verdicts.size} verdicts for ${ids.size} ranked"
        )
        assert(
          verdicts.forall(_.status.wire == "VERIFIED"),
          verdicts.map(v => v.status.wire -> v.findings.map(_.code)).toString
        )
        assert(a.answer.verificationStatus.wire == "VERIFIED", a.answer.verificationStatus.wire)
        // the plan the pipeline ran
        assert(
          a.build.operations.map(_.operation).toSet == Set(
            QueryOperation.ResearcherRanking,
            QueryOperation.MaximumTeamSize,
            QueryOperation.BridgeRanking,
            QueryOperation.TopicFilter
          ),
          a.build.operations.map(_.operation).toString
        )
        val graph = a.build.bundle.graphEvidence
        val rankings = graph.filter(_.attributes.get("evidenceKind").contains("RANKING"))
        assert(rankings.size == 2, rankings.map(_.attributes).toString)
        assert(rankings.forall(_.attributes("limit") == "10"), rankings.map(_.attributes).toString)
        assert(
          rankings.forall(_.attributes("window") == "2015-2023"),
          rankings.map(_.attributes).toString
        )
        assert(
          rankings.map(_.attributes("metric")).toSet == Set("DISTINCT_COAUTHOR_COUNT", "BRIDGE")
        )
        // team size and bridge items exist for EVERY ranked researcher, in the resolved window
        ids.foreach { id =>
          Seq("maximum-team", "structure").foreach { group =>
            assert(
              graph.exists(i =>
                i.attributes.get("measureGroup").contains(group) &&
                  i.attributes.get("researcherId").contains(id) &&
                  i.attributes.get("window").contains("2015-2023")
              ),
              s"no $group item for ranked researcher $id"
            )
          }
        }
        // the answer says which window was used and that the end year was not the user's
        val s = a.answer.summary
        assert(s.contains("You gave a start year only (2015)"), s)
        assert(s.contains("the window 2015-2023 was used"), s)
        assert(s.contains("end year 2023"), s)
        assert(s.contains("not a year you gave"), s)
        assert(s.contains("2015-2023"), s)
      case other => fail(s"expected Answered, got ${other.getClass.getSimpleName}: $other")
  }

  test(
    "(b) END TO END: a wrong team size (99) for a ranked researcher is not VERIFIED, the other claims stay VERIFIED"
  ) {
    val o = Phase9Pipeline.run(
      RunSpec(
        "q-t9-repr-wrong",
        SpecQuestion,
        representativeReply,
        claims = v =>
          val good = honestClaims(v)
          if good.isEmpty then good
          else
            val i = good.indexWhere(_.value("claimType").str == "TEAM_SIZE")
            good.updated(
              i,
              ClaimScript.record(
                "TEAM_SIZE",
                good(i).value("evidenceIds").arr.map(_.str).toVector,
                metric = Some("MAXIMUM_COAUTHORS_ON_ONE_PAPER"),
                value = Some("99"),
                window = Some(good(i).value("window").str),
                researcherIds = good(i).value("researcherIds").arr.map(_.str).toVector
              )
            )
        ,
        graph = () => fullSpanGraph
      )
    )
    o.result match
      case a: PipelineResult.Answered =>
        val statuses = a.verification.toVector.flatMap(_.verdicts).map(_.status.wire)
        assert(statuses.count(_ != "VERIFIED") == 1, statuses.toString)
        assert(a.answer.verificationStatus.wire != "VERIFIED", a.answer.verificationStatus.wire)
      case other => fail(s"expected Answered, got ${other.getClass.getSimpleName}")
  }

  test(
    "(b) with only the split windows served, 'since 2015' resolves to 2015-2023 which is NOT served: the ranking is a typed NotServed outcome, no ranking claim can be VERIFIED"
  ) {
    val o = Phase9Pipeline.run(
      RunSpec(
        "q-t9-notserved",
        SpecQuestion,
        representativeReply,
        claims = {
          case None => Vector.empty
          case Some(_) =>
            Vector(ClaimScript.record("LIMITATION", limitationCode = Some("WINDOW_NOT_SERVED")))
        }
      )
    )
    // the plan was accepted (2015-2023 is the max served end); retrieval is where it is not served
    val build = o.build.getOrElse(fail(s"no evidence build: ${o.result.getClass.getSimpleName}"))
    val graph = build.bundle.graphEvidence
    assert(
      !graph.exists(_.attributes.get("evidenceKind").contains("RANKING")),
      "a ranking item exists for a window the run does not serve: " + graph.map(
        _.attributes
      ).toString
    )
    assert(!graph.exists(_.attributes.get("window").contains("2015-2023")))
    o.result match
      case a: PipelineResult.Answered =>
        // an answer may state only the typed limitation, never a ranking, team size or bridge
        val verdicts = a.verification.toVector.flatMap(_.verdicts)
        assert(verdicts.size == 1 && verdicts.head.status.wire == "VERIFIED", verdicts.toString)
        val s = a.answer.summary
        assert(
          s.contains(
            "Limitation: the time window asked about is not covered by the stored evidence."
          ),
          s
        )
        Seq("RESEARCHER_RANKING", "MAXIMUM_TEAM_SIZE", "BRIDGE_RANKING").foreach { op =>
          assert(s.contains(s"Not answered: $op is not answered"), s"$op: $s")
        }
        assert(!s.contains("Ranking by"), s)
        // rag-r7: the not-answered reason names the unserved window (no generic wording)
        Seq("RESEARCHER_RANKING", "BRIDGE_RANKING").foreach { op =>
          assert(
            s.contains(
              s"Not answered: $op is not answered: window 2015-2023 is not served by this run (served: 2020-2021, 2022-2023)."
            ),
            s"$op: $s"
          )
        }
        // MAXIMUM_TEAM_SIZE (name-less, no per-window result) keeps the generic reason today
      case other => fail(s"unexpected ${other.getClass.getSimpleName}: $other")
  }
  // ------------------------------------------------------------------ (c) the benchmarks

  private val NameTakingNames: Vector[(String, Vector[String], Vector[String])] =
    Phase9Benchmark.entries.map { e =>
      (
        e.id,
        e.plannerOutput("operations").arr.map(_.str).toVector,
        e.plannerOutput("researcherNames").arr.map(_.str).toVector
      )
    }

  private def isMixed(ops: Vector[String], names: Vector[String]): Boolean =
    val nameOps = ops.flatMap(o => QueryOperation.values.find(_.wire == o)).filter(
      PlannerOutput.NameTaking.contains
    )
    nameOps.size >= 2 && names.size >= 2 && !nameOps.forall(
      PlannerOutput.WholeListOperations.contains
    )

  test(
    "(c) every benchmark question (part 1, part 2 and the E questions) that mixes name sets is one the benchmark expects to be REFUSED"
  ) {
    val mixed = NameTakingNames.filter((_, ops, names) => isMixed(ops, names)).map(_._1)
    assert(mixed.nonEmpty, "non-vacuity: the benchmark has mixed questions (E16, E17)")
    Phase9Benchmark.entries.filter(e => mixed.contains(e.id)).foreach { e =>
      assert(
        e.refusalCode.contains("PLANNER_OUTPUT_REJECTED"),
        s"${e.id} mixes name sets but expects ${e.refusalCode.getOrElse("an answer")}"
      )
    }
  }

  test(
    "(c) every benchmark question that is expected to plan is accepted by the decoder, none is mixed"
  ) {
    val planned = Phase9Benchmark.entries.filter(_.refusalCode.isEmpty)
    assert(planned.nonEmpty)
    planned.foreach { e =>
      val out = PlannerOutput.decode(e.plannerOutput)
      assert(out.isRight, s"${e.id}: ${out.left.map(_.map(_.code.wire))}")
      val ops = e.plannerOutput("operations").arr.map(_.str).toVector
      val names = e.plannerOutput("researcherNames").arr.map(_.str).toVector
      assert(
        !isMixed(ops, names),
        s"${e.id} is a mixed-researcher question that is expected to answer"
      )
    }
  }

  test(
    "(c) the mixed benchmark questions that exist are exactly E16 and E17, both expected REFUSED"
  ) {
    val mixed = NameTakingNames.filter((_, ops, names) => isMixed(ops, names)).map(_._1).toSet
    assert(mixed == Set("E16", "E17"), mixed.toString)
    assert(Phase9Benchmark.entries.filter(e => mixed(e.id)).forall(_.kind == "ABSTAINED"))
  }
end RepresentativeQuerySpec
