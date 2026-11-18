package scholarchain.rag.pipeline

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{
  CollaborationMetric,
  OperationTarget,
  QueryOperation as Op,
  VerificationStatus as VS,
  YearWindow
}
import scholarchain.rag.answer.AnswerFx.{jclaim, jreply}
import scholarchain.rag.evidence.EvidenceFx
import scholarchain.rag.graph.{
  DeterministicRetrieval,
  FixedGraphPortProvider,
  GraphFake,
  MeasureGroup,
  OperationResult,
  RankingResult,
  ResearcherMetricsResult,
  ResearcherOutcome
}
import scholarchain.rag.pipeline.PromptReading.*
import scholarchain.rag.plan.PlannerTestSupport
import scholarchain.rag.plan.PlannerTestSupport.{reply as planReply, target as planTarget}
import scholarchain.rag.plan.{PlannerOutput, QueryPlanMapper, RejectionCode}
import scholarchain.rag.resolve.{FakeGraph, OperationReadiness}
import scholarchain.rag.TestSupport

/** Phase 15, rag-r6 (D-03 item 4), FIXTURE data only: the spec's representative query ("Which ten
  * researchers have the broadest coauthorship networks in distributed systems since 2015, which of
  * them have published papers with the largest author teams, and which of them are most important
  * for connecting otherwise separate collaboration communities?") plans and is answered end to end,
  * with
  *   - one result limit that serves the ranking and the bridge ranking jointly,
  *   - "since 2015" as the window 2015 to the latest served window end, taken by code,
  *   - team size and bridge score for the RANKED researchers, read from the store after the
  *     ranking.
  */
class RepresentativeQueryRagSpec extends AnyFunSuite:

  private val SpecQuestion =
    "Which ten researchers have the broadest coauthorship networks in distributed systems since 2015, " +
      "which of them have published papers with the largest author teams, and which of them are most " +
      "important for connecting otherwise separate collaboration communities?"

  private val Served = YearWindow(2015, 2026)

  // ------------------------------------------------------------------ the mapper (open end)

  private def mapped(
      question: String,
      windows: Seq[(Int, Int)],
      served: Vector[String],
      ops: Seq[String] = Seq("RESEARCHER_RANKING", "TOPIC_FILTER")
  ) =
    val json = planReply(
      ops,
      Seq(planTarget("RESEARCHER_RANKING", metric = Some("DISTINCT_COAUTHOR_COUNT"))),
      topics = Seq("distributed systems"),
      windows = windows
    )
    PlannerOutput.decode(json).fold(
      r => fail(r.toString),
      out =>
        QueryPlanMapper.mapResolved(
          out,
          question,
          "q-r6",
          PlannerTestSupport.Run,
          PlannerTestSupport.limits(),
          "query-planner-v5",
          "v1",
          served
        )
    )

  private def codes[A](r: Either[Vector[scholarchain.rag.plan.Rejection], A]) =
    r.left.toOption.getOrElse(fail("expected a refusal")).map(_.code)

  test("'since 2015' is the window 2015 to the latest served end, resolved by code") {
    val (plan, opens) = mapped(SpecQuestion, Seq((2015, 9999)), Vector("2015-2026")).toOption.get
    assert(plan.windows == Vector(Served))
    assert(opens.map(_.resolved) == Vector(Served) && opens.head.startYear == 2015)
    assert(opens.head.servedWindows == Vector("2015-2026"))
  }

  test("the end is the maximum served end among windows that reach the start year") {
    val served = Vector("2010-2014", "2015-2019", "2020-2026")
    val (plan, _) = mapped(SpecQuestion, Seq((2015, 9999)), served).toOption.get
    assert(plan.windows == Vector(YearWindow(2015, 2026)))
  }

  test("no served window reaches the start year: refused PLAN_INVALID, nothing is invented") {
    assert(
      codes(mapped(SpecQuestion, Seq((2015, 9999)), Vector("2010-2014"))) ==
        Vector(RejectionCode.PlanInvalid)
    )
    assert(codes(mapped(SpecQuestion, Seq((2015, 9999)), Vector.empty)).contains(
      RejectionCode.PlanInvalid
    ))
  }

  test("strict grounding: an invented year is still refused, with and without an open end") {
    // an end year the question does not give, written by the model: not accepted
    assert(
      codes(mapped(SpecQuestion, Seq((2015, 2026)), Vector("2015-2026"))) ==
        Vector(RejectionCode.YearNotInQuestion)
    )
    // an open end whose start year is not in the question
    assert(
      codes(mapped(SpecQuestion, Seq((2012, 9999)), Vector("2012-2026"))).contains(
        RejectionCode.YearNotInQuestion
      )
    )
    // the question has the year but not as the start of an open period
    val q = "Who published the most papers in distributed systems in 2015?"
    assert(
      codes(mapped(q, Seq((2015, 9999)), Vector("2015-2026"))).contains(
        RejectionCode.YearNotInQuestion
      )
    )
    // a closed period is not open: the end year follows
    val closed = "Which researchers in distributed systems published from 2015 to 2019?"
    assert(
      codes(mapped(closed, Seq((2015, 9999)), Vector("2015-2026"))).contains(
        RejectionCode.YearNotInQuestion
      )
    )
    // the same question with its real end year is a closed window, grounded as before
    val (plan, opens) = mapped(closed, Seq((2015, 2019)), Vector("2015-2019")).toOption.get
    assert(plan.windows == Vector(YearWindow(2015, 2019)) && opens.isEmpty)
  }

  test("rag-r7: a stated end after (or anywhere with) the start year makes the period not open") {
    val q = "Top researchers in distributed systems since 2015"
    Seq(
      s"$q, ending 2019?",
      s"$q until 2019?",
      s"$q through 2019?",
      s"$q to 2019?",
      s"$q - 2019?",
      s"$q-2019?",
      s"$q and before the 2022 survey?",
      s"$q, ending last year?",
      s"$q, up to the reorganisation?",
      s"Until 2019, and since 2015, who leads in distributed systems?"
    ).foreach { question =>
      assert(!QueryPlanMapper.hasOpenStartCue(question, 2015), question)
      assert(
        codes(mapped(question, Seq((2015, 9999)), Vector("2015-2026"))).contains(
          RejectionCode.YearNotInQuestion
        ),
        question
      )
    }
    // the representative query and a plain "since" still pass
    assert(QueryPlanMapper.hasOpenStartCue(SpecQuestion, 2015))
    assert(mapped(s"$q?", Seq((2015, 9999)), Vector("2015-2026")).isRight)
  }

  test("every phrase that starts an open period is recognised; others are not") {
    Seq(
      "since 2015",
      "from 2015",
      "starting in 2015",
      "beginning 2015",
      "2015 onwards",
      "2015 and later",
      "Since the year 2015"
    ).foreach(p =>
      assert(QueryPlanMapper.hasOpenStartCue(s"Top researchers $p?", 2015), p)
    )
    Seq("in 2015", "before 2015", "until 2015", "2015", "since 20150").foreach(p =>
      assert(!QueryPlanMapper.hasOpenStartCue(s"Top researchers $p?", 2015), p)
    )
  }

  test(
    "rag-r7: a question with a closed period and an open one is refused (the open end is not guessed)"
  ) {
    val q = "Compare distributed systems from 2010 to 2014 with the time since 2015."
    val json = planReply(
      Seq("TEMPORAL_COMPARISON", "TOPIC_FILTER"),
      names = Seq("EvidenceFx.Alda Quorvane"),
      windows = Seq((2010, 2014), (2015, 9999)),
      topics = Seq("distributed systems")
    )
    val out = PlannerOutput.decode(json).toOption.get
    // the name is not in this question: only the window outcome is checked
    val r = QueryPlanMapper.mapResolved(
      out,
      q,
      "q-r6",
      PlannerTestSupport.Run,
      PlannerTestSupport.limits(),
      "query-planner-v5",
      "v1",
      Vector("2010-2014", "2015-2026")
    )
    assert(codes(r).contains(RejectionCode.YearNotInQuestion))
  }

  // ------------------------------------------------------------------ joint limit

  test("mixed-researcher plans are still refused (PLAN_INVALID, typed)") {
    val json = planReply(
      Seq("DIRECT_COAUTHORS", "SHORTEST_PATH"),
      names = Seq("EvidenceFx.Alda Quorvane", "Sered Vask"),
      windows = Seq((2015, 2019))
    )
    val r = PlannerOutput.decode(json)
    assert(r.left.exists(rs => rs.nonEmpty && rs.forall(_.code == RejectionCode.PlanInvalid)))
  }

  // ------------------------------------------------------------------ the retrieval follow-up

  private def rankedGraph(): GraphFake =
    val g = new GraphFake(TestSupport.RunId, Vector(Served))
    def mx(c: Long, m: Long, bridge: Double) =
      GraphFake.metrics(Served, p = 20, c = c, m = m, bridge = Some(bridge))
    g.addResearcher(1, "EvidenceFx.Alda Quorvane", Vector(mx(12, 7, 0.5)))
    g.addResearcher(2, "Sered Vask", Vector(mx(9, 4, 0.1)))
    g.addResearcher(3, "Tamar Quill", Vector(mx(5, 12, 0.8)))
    g

  test("the ranked researchers' team size and bridge score are read after the ranking") {
    val g = rankedGraph()
    val plan = FakeGraph.plan(
      Vector.empty,
      Vector(
        OperationTarget(
          Op.ResearcherRanking,
          Vector.empty,
          Some(CollaborationMetric.DistinctCoauthorCount),
          Some(2)
        ),
        OperationTarget(Op.BridgeRanking, Vector.empty, Some(CollaborationMetric.Bridge), Some(2)),
        OperationTarget(Op.MaximumTeamSize, Vector.empty, None, None)
      ),
      Vector(Op.MaximumTeamSize, Op.ResearcherRanking, Op.BridgeRanking),
      Vector(Served)
    )
    val ready = Vector[OperationReadiness.Ready](
      OperationReadiness.Ready(Op.MaximumTeamSize, Vector.empty),
      OperationReadiness.Ready(Op.ResearcherRanking, Vector.empty),
      OperationReadiness.Ready(Op.BridgeRanking, Vector.empty)
    )
    val stage = new DeterministicRetrieval(
      FixedGraphPortProvider(GraphFake.session(g)),
      PlannerTestSupport.limits()
    )
    val rep = stage.execute(GraphFake.session(g), GraphFake.Run, plan, ready, 0).toOption.get
    // results stay in the plan's order although the follow-up ran second
    assert(rep.results.map(_.operation) == Vector(
      Op.MaximumTeamSize,
      Op.ResearcherRanking,
      Op.BridgeRanking
    ))
    // both rankings use the one limit
    assert(g.rankQueries.map(_.limit).toSet == Set(2) && g.rankQueries.size == 2)
    val team = rep.results.head match
      case m: ResearcherMetricsResult => m
      case other => fail(other.toString)
    // the ranked researchers by C with limit 2: EvidenceFx.Alda (12), Sered (9); Tamar is not ranked
    assert(team.researchers.map(_.researcherId) == Vector(GraphFake.rid(1), GraphFake.rid(2)))
    assert(team.groups == Vector(MeasureGroup.MaximumTeam, MeasureGroup.Structure))
    assert(team.windows == Vector(Served))
    assert(team.researchers.forall {
      case f: ResearcherOutcome.Found => f.cells.size == 1
      case _ => false
    })
    // 2 ranking items + 2 researchers x 2 groups
    assert(rep.evidence.size == 6, rep.evidence.map(_.evidenceId))
    assert(rep.results.collect { case k: RankingResult => k }.size == 2)
  }

  test("a name-less MAXIMUM_TEAM_SIZE with no ranking in the plan reads nothing (unchanged)") {
    val g = rankedGraph()
    val plan = FakeGraph.plan(
      Vector.empty,
      Vector(OperationTarget(Op.MaximumTeamSize, Vector.empty, None, None)),
      Vector(Op.MaximumTeamSize),
      Vector(Served)
    )
    val ready =
      Vector[OperationReadiness.Ready](OperationReadiness.Ready(Op.MaximumTeamSize, Vector.empty))
    val stage = new DeterministicRetrieval(
      FixedGraphPortProvider(GraphFake.session(g)),
      PlannerTestSupport.limits()
    )
    val rep = stage.execute(GraphFake.session(g), GraphFake.Run, plan, ready, 0).toOption.get
    assert(rep.evidence.isEmpty)
    assert(g.count("researcher") == 0)
  }

  test("no window and a ranking: each served window gets its own ranked follow-up") {
    val g = new GraphFake(TestSupport.RunId, Vector(GraphFake.W1, GraphFake.W2))
    g.addResearcher(
      1,
      "EvidenceFx.Alda Quorvane",
      Vector(
        GraphFake.metrics(GraphFake.W1, c = 5, m = 3),
        GraphFake.metrics(GraphFake.W2, c = 9, m = 6)
      )
    )
    g.addResearcher(2, "Sered Vask", Vector(GraphFake.metrics(GraphFake.W2, c = 7, m = 8)))
    val plan = FakeGraph.plan(
      Vector.empty,
      Vector(
        OperationTarget(
          Op.ResearcherRanking,
          Vector.empty,
          Some(CollaborationMetric.DistinctCoauthorCount),
          Some(5)
        ),
        OperationTarget(Op.MaximumTeamSize, Vector.empty, None, None)
      ),
      Vector(Op.ResearcherRanking, Op.MaximumTeamSize),
      Vector.empty
    )
    val ready = Vector[OperationReadiness.Ready](
      OperationReadiness.Ready(Op.ResearcherRanking, Vector.empty),
      OperationReadiness.Ready(Op.MaximumTeamSize, Vector.empty)
    )
    val stage = new DeterministicRetrieval(
      FixedGraphPortProvider(GraphFake.session(g)),
      PlannerTestSupport.limits()
    )
    val rep = stage.execute(GraphFake.session(g), GraphFake.Run, plan, ready, 0).toOption.get
    val per = rep.results.last match
      case p: scholarchain.rag.graph.PerWindowResult => p
      case other => fail(other.toString)
    val cells = per.perWindow.map { (w, r) =>
      w -> (r match
        case m: ResearcherMetricsResult => m.researchers.map(_.researcherId)
        case other => fail(other.toString))
    }
    assert(
      cells == Vector(
        GraphFake.W1 -> Vector(GraphFake.rid(1)),
        GraphFake.W2 -> Vector(GraphFake.rid(1), GraphFake.rid(2))
      )
    )
  }

  // ------------------------------------------------------------------ the pipeline

  private val Names = Seq.empty[String]

  private def specPlan(ops: Seq[String]) = planReply(
    ops,
    Seq(planTarget(
      "RESEARCHER_RANKING",
      metric = Some("DISTINCT_COAUTHOR_COUNT"),
      limit = Some(10)
    )),
    Names,
    windows = Seq((2015, 9999)),
    topics = Seq("distributed systems")
  )

  private def honest(req: scholarchain.core.modelcall.LlmRequest): String =
    val l = graphLines(req.prompt)
    def rankingId(metric: String): String =
      l.find(x =>
        x("evidenceKind").str == "RANKING" && x("text").obj.get("metric").exists(_.str == metric)
      ).map(_("evidenceId").str).getOrElse(fail(s"no ranking item for $metric"))
    val ranked = Vector(EvidenceFx.Alda, EvidenceFx.Sered, EvidenceFx.Third)
    val maxima = Map(EvidenceFx.Alda -> "7", EvidenceFx.Sered -> "4", EvidenceFx.Third -> "12")
    val bridge = Map(EvidenceFx.Alda -> "0.5", EvidenceFx.Sered -> "0.1", EvidenceFx.Third -> "0.8")
    val w = Some((2015, 2026))
    jreply(
      Vector(
        jclaim(
          "RANKING",
          Vector(rankingId("DISTINCT_COAUTHOR_COUNT")),
          Some("DISTINCT_COAUTHOR_COUNT"),
          Some("12"),
          w,
          Vector(EvidenceFx.Alda, EvidenceFx.Sered, EvidenceFx.Third),
          positions = Vector(1, 2, 3)
        )
      ) ++ ranked.flatMap(r =>
        Vector(
          jclaim(
            "TEAM_SIZE",
            Vector(metricId(l, "maximum-team", r, 2015)),
            Some("MAXIMUM_COAUTHORS_ON_ONE_PAPER"),
            Some(maxima(r)),
            w,
            Vector(r)
          ),
          jclaim(
            "BRIDGE",
            Vector(metricId(l, "structure", r, 2015)),
            Some("BRIDGE"),
            Some(bridge(r)),
            w,
            Vector(r)
          )
        )
      )*
    )

  private def run(
      ops: Seq[String] =
        Seq("RESEARCHER_RANKING", "MAXIMUM_TEAM_SIZE", "BRIDGE_RANKING", "TOPIC_FILTER"),
      synth: scholarchain.core.modelcall.LlmRequest => String = honest
  ) =
    val rig = new Rig(
      SpecQuestion,
      specPlan(ops),
      synth,
      graph = rankedGraph(),
      names = EvidenceFx.names
    )
    (rig, rig.pipeline.run(rig.request()))

  test(
    "FIXTURE: the representative query plans and is answered, every claim VERIFIED, with team size and bridge for the ranked researchers"
  ) {
    val (rig, result) = run()
    val a = result match
      case x: PipelineResult.Answered => x
      case other => fail(other.toString)
    // the plan: one window from 2015 to the served maximum, one limit for both rankings
    val plan = a.build.bundle.queryId
    assert(plan.nonEmpty)
    val verdicts = a.verification.toVector.flatMap(_.verdicts)
    assert(verdicts.size == 7, verdicts.map(v => v.status.wire -> v.findings.map(_.code)).toString)
    assert(
      verdicts.forall(_.status.wire == "VERIFIED"),
      verdicts.map(v => v.status.wire -> v.findings.map(_.code)).toString
    )
    assert(a.answer.verificationStatus == VS.Verified, a.answer.summary)
    val rankings =
      a.build.bundle.graphEvidence.filter(_.attributes.get("evidenceKind").contains("RANKING"))
    assert(rankings.size == 2 && rankings.forall(_.attributes("limit") == "10"))
    assert(rankings.forall(_.attributes("window") == "2015-2026"))
    // team size and bridge items of the three ranked researchers
    val items = a.build.bundle.graphEvidence
    Seq(EvidenceFx.Alda, EvidenceFx.Sered, EvidenceFx.Third).foreach { r =>
      assert(
        items.exists(i =>
          i.attributes.get("measureGroup").contains("maximum-team") &&
            i.attributes.get("researcherId").contains(r)
        ),
        r
      )
      assert(
        items.exists(i =>
          i.attributes.get("measureGroup").contains("structure") &&
            i.attributes.get("researcherId").contains(r)
        ),
        r
      )
    }
    // the answer says which window was used and why
    assert(a.answer.summary.contains("You gave a start year only (2015)"), a.answer.summary)
    assert(a.answer.summary.contains("2015-2026"))
    assert(a.answer.summary.contains("not a year you gave"))
    assert(rig.synthLlm.calls == 1)
  }

  test("FIXTURE: a wrong team size for a ranked researcher is not VERIFIED") {
    val (_, result) = run(synth =
      req =>
        val good = ujson.read(honest(req))
        val first = good("teamSizeClaims").arr.head
        first("value") = "99"
        ujson.write(good)
    )
    val a = result match
      case x: PipelineResult.Answered => x
      case other => fail(other.toString)
    val statuses = a.verification.toVector.flatMap(_.verdicts).map(_.status.wire)
    assert(
      statuses.count(_ == "VERIFIED") == 6 && statuses.exists(_ != "VERIFIED"),
      statuses.toString
    )
  }

  test("FIXTURE: the synthesis prompt of the run is the one that tells the model to state them") {
    val (rig, _) = run()
    assert(rig.synthLlm.requests.head.system.exists(_.contains("teamSizeClaims")))
    assert(
      rig.synthLlm.requests.head.system.exists(
        _.contains("Never take a team size or a bridge score from the ranking item")
      )
    )
  }

  test("the planner prompt v5 teaches the open end, the joint limit and the ranked team size") {
    val spec = PlannerTestSupport.library.get("query-planner").get
    assert(
      spec.version == "query-planner-v5" && spec.outputSchemaVersion == "query-planner-output-v2"
    )
    assert(spec.system.contains("\"Y-9999\""))
    assert(spec.system.contains("One number serves every ranking operation"))
    assert(spec.system.contains("put MAXIMUM_TEAM_SIZE in operations and no name for it"))
    assert(!spec.system.contains("A question with only one bound"))
  }

  test(
    "FIXTURE: a mixed-researcher plan in the pipeline ends ABSTAINED / PLANNER_OUTPUT_REJECTED, the synthesis model is never called"
  ) {
    val q =
      "Who are the direct coauthors of EvidenceFx.Alda Quorvane since 2015, and is there a path between EvidenceFx.Alda Quorvane and Sered Vask?"
    val rig = new Rig(
      q,
      planReply(
        Seq("DIRECT_COAUTHORS", "SHORTEST_PATH"),
        Seq.empty,
        Seq("EvidenceFx.Alda Quorvane", "Sered Vask"),
        windows = Seq((2015, 9999))
      ),
      honest,
      graph = rankedGraph()
    )
    rig.pipeline.run(rig.request()) match
      case x: PipelineResult.Abstained =>
        assert(x.abstention.reasonCode == "PLANNER_OUTPUT_REJECTED", x.abstention.reasonCode)
      case other => fail(other.toString)
    assert(rig.synthLlm.calls == 0)
  }

  test("FIXTURE: an invented year in the pipeline ends ABSTAINED / PLANNER_OUTPUT_REJECTED") {
    val rig = new Rig(
      SpecQuestion,
      planReply(
        Seq("RESEARCHER_RANKING", "TOPIC_FILTER"),
        Seq(planTarget("RESEARCHER_RANKING", metric = Some("DISTINCT_COAUTHOR_COUNT"))),
        Names,
        windows = Seq((2015, 2026)),
        topics = Seq("distributed systems")
      ),
      honest,
      graph = rankedGraph()
    )
    rig.pipeline.run(rig.request()) match
      case x: PipelineResult.Abstained =>
        assert(x.abstention.reasonCode == "PLANNER_OUTPUT_REJECTED")
      case other => fail(other.toString)
    assert(rig.synthLlm.calls == 0)
  }

  test("rag-r7: an operation over an unserved window names that window in its abstention") {
    val q = "Which researchers have the most distinct coauthors between 2030 and 2031?"
    val rig = new Rig(
      q,
      planReply(
        Seq("RESEARCHER_RANKING"),
        Seq(planTarget("RESEARCHER_RANKING", metric = Some("DISTINCT_COAUTHOR_COUNT"))),
        Names,
        windows = Seq((2030, 2031))
      ),
      honest,
      graph = rankedGraph()
    )
    rig.pipeline.run(rig.request()) match
      case x: PipelineResult.Abstained =>
        assert(
          x.abstention.toString.contains(
            "window 2030-2031 is not served by this run (served: 2015-2026)"
          ),
          x.abstention.toString
        )
      case other => fail(other.toString)
    assert(rig.synthLlm.calls == 0)
  }
end RepresentativeQueryRagSpec
