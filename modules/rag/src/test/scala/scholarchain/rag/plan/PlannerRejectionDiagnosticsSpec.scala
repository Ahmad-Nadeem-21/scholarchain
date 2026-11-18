package scholarchain.rag.plan

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{QueryOperation as Op, YearWindow}
import scholarchain.rag.plan.PlannerTestSupport.*

/** FIXTURE (rag-r8). Spike 7 refused 10 of 15 questions with a bare PLAN_INVALID and no rule. Every
  * planner refusal now carries a closed rule wire and a code-built JSON path; these tests pin the
  * pairs, and pin both directions for the replies the prompt's own examples ask for (they plan) and
  * the replies a model must not send (refused with the specific rule). Replies are written the way
  * the v5 prompt shows them (query-planner-output-v2, flat). No model is called: `planFromReply`
  * runs the same strict parse, schema check, decode and mapper as a model reply.
  */
class PlannerRejectionDiagnosticsSpec extends AnyFunSuite:

  private val planner = agent(newLlm())

  /** A flat v2 reply as text; every key present, `null` where nothing applies. */
  private def flat(
      ops: Seq[String],
      names: Seq[String] = Seq.empty,
      metric: Option[String] = None,
      limit: Option[Int] = None,
      windows: Seq[String] = Seq.empty,
      topics: Seq[String] = Seq.empty,
      institutions: Seq[String] = Seq.empty
  ): String =
    def arr(xs: Seq[String]) = ujson.Arr.from(xs.map(ujson.Str(_)))
    ujson.write(
      ujson.Obj(
        "schemaVersion" -> "query-planner-output-v2",
        "operations" -> arr(ops),
        "researcherNames" -> arr(names),
        "rankingMetric" -> metric.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
        "resultLimit" -> limit.fold[ujson.Value](ujson.Null)(n => ujson.Num(n.toDouble)),
        "windows" -> arr(windows),
        "topics" -> arr(topics),
        "institutions" -> arr(institutions),
        "venues" -> ujson.Arr()
      )
    )

  private def run(
      question: String,
      reply: String,
      served: Vector[String] = Vector("2020-2021", "2022-2023")
  ) = planner.planFromReply(reply, "q-r8", question, Run, served)

  private def pathCodes(r: Either[Vector[Rejection], PlannedQuery]): Vector[String] =
    r.left.getOrElse(fail(s"expected a refusal, got $r")).map(_.pathCode)

  // ---------------------------------------------------------------- the prompt's own examples plan

  test("the benchmark-shaped replies for D01, TF01, M01, P01 and T01 plan successfully") {
    val cases = Vector(
      "Who are the direct coauthors of Carla Cobb between 2020 and 2021?" ->
        flat(Seq("DIRECT_COAUTHORS"), Seq("Carla Cobb"), windows = Seq("2020-2021")),
      "Who does Alice Arden coauthor with on graph mining between 2020 and 2021?" ->
        flat(
          Seq("DIRECT_COAUTHORS", "TOPIC_FILTER"),
          Seq("Alice Arden"),
          windows = Seq("2020-2021"),
          topics = Seq("graph mining")
        ),
      "What is the largest team Alice Arden has worked in?" ->
        flat(Seq("MAXIMUM_TEAM_SIZE"), Seq("Alice Arden")),
      "What is the shortest collaboration path between Alice Arden and Renée Roux?" ->
        flat(Seq("SHORTEST_PATH"), Seq("Alice Arden", "Renée Roux")),
      "How did the collaborations of Alice Arden change between 2020 and 2021 compared with 2022 and 2023?" ->
        flat(
          Seq("TEMPORAL_COMPARISON"),
          Seq("Alice Arden"),
          windows = Seq("2020-2021", "2022-2023")
        )
    )
    cases.foreach((q, reply) => assert(run(q, reply).isRight, s"$q: ${run(q, reply)}"))
  }

  test("the spec's representative query plans with the served windows, and says why without them") {
    val q =
      "Which ten researchers have the broadest coauthorship networks in distributed systems " +
        "since 2015, which of them have published papers with the largest author teams, and " +
        "which of them are most important for connecting otherwise separate collaboration " +
        "communities?"
    val reply = flat(
      Seq("RESEARCHER_RANKING", "MAXIMUM_TEAM_SIZE", "BRIDGE_RANKING", "TOPIC_FILTER"),
      metric = Some("DISTINCT_COAUTHOR_COUNT"),
      limit = Some(10),
      windows = Seq("2015-9999"),
      topics = Seq("distributed systems")
    )
    val ok = run(q, reply, Vector("2015-2019", "2020-2021"))
    assert(ok.isRight, ok.toString)
    assert(ok.toOption.get.plan.windows == Vector(YearWindow(2015, 2021)))
    // a caller that gives no served windows refuses "since 2015": a specific rule, at the window
    assert(pathCodes(run(q, reply, Vector.empty)).contains(
      "$.windows[0] / OPEN_WINDOW_NOT_SERVED"
    ))
  }

  // ---------------------------------------------------------------- PLAN_INVALID rules carry rule + path

  test("a wrong metric on a BRIDGE_RANKING plan: RANKING_METRIC_NOT_FOR_OPERATIONS") {
    val r = run(
      "Which researchers are the strongest bridges from 2020 to 2023?",
      flat(Seq("BRIDGE_RANKING"), metric = Some("K_CORE"), windows = Seq("2020-2023"))
    )
    assert(pathCodes(r) == Vector("$.rankingMetric / RANKING_METRIC_NOT_FOR_OPERATIONS"))
    assert(r.left.toOption.get.forall(_.code == RejectionCode.PlanInvalid))
  }

  test("a ranking operation with no metric is still refused (RESEARCHER_RANKING needs one)") {
    val r = run(
      "Who are the top 5 researchers by coauthors between 2020 and 2021?",
      flat(Seq("RESEARCHER_RANKING"), limit = Some(5), windows = Seq("2020-2021"))
    )
    assert(r.isLeft, r.toString)
    assert(pathCodes(r).exists(_.contains("CORE_VALIDATION")))
  }

  // rag-r10: the spike shapes. Nova filled the required `rankingMetric` key with
  // MAXIMUM_COAUTHORS_ON_ONE_PAPER on non-ranking plans. Rebuilt from the structure of the raw
  // replies (operations, names, windows, topics only; fixture names; no prompt text, no raw copy).
  private val novaMetric = Some("MAXIMUM_COAUTHORS_ON_ONE_PAPER")

  test("rag-r10: the nine spike shapes with a stray rankingMetric plan; the metric is dropped") {
    val cases = Vector(
      "What is the largest team Alice Arden has worked in?" ->
        flat(Seq("MAXIMUM_TEAM_SIZE"), Seq("Alice Arden"), metric = novaMetric),
      "What is the shortest collaboration path between Alice Arden and Renée Roux?" ->
        flat(Seq("SHORTEST_PATH"), Seq("Alice Arden", "Renée Roux"), metric = novaMetric),
      "What is the shortest collaboration path between Alice Arden and Gus Gale?" ->
        flat(Seq("SHORTEST_PATH"), Seq("Alice Arden", "Gus Gale"), metric = novaMetric),
      "Are Alice Arden and Carla Cobb in the same research community?" ->
        flat(Seq("COMMUNITY_COMPARISON"), Seq("Alice Arden", "Carla Cobb"), metric = novaMetric),
      "How did the collaborations of Alice Arden change between 2020 and 2021 compared with 2022 and 2023?" ->
        flat(
          Seq("TEMPORAL_COMPARISON"),
          Seq("Alice Arden"),
          metric = novaMetric,
          windows = Seq("2020-2021", "2022-2023")
        ),
      "Who does Alice Arden coauthor with on graph mining between 2020 and 2021?" ->
        flat(
          Seq("DIRECT_COAUTHORS", "TOPIC_FILTER"),
          Seq("Alice Arden"),
          metric = novaMetric,
          windows = Seq("2020-2021"),
          topics = Seq("graph mining")
        ),
      "Why do Alice Arden and Bruno Brandt collaborate so closely?" ->
        flat(Seq("SEMANTIC_EXPLANATION"), Seq("Alice Arden", "Bruno Brandt"), metric = novaMetric),
      "What is the largest team Sam Lee has worked in?" ->
        flat(Seq("MAXIMUM_TEAM_SIZE"), Seq("Sam Lee"), metric = novaMetric),
      "Who coauthored with Alice Arden between 2020 and 2021?" ->
        flat(
          Seq("DIRECT_COAUTHORS"),
          Seq("Alice Arden"),
          metric = novaMetric,
          windows = Seq("2020-2021")
        )
    )
    cases.foreach { (q, reply) =>
      val r = run(q, reply)
      assert(r.isRight, s"$q: $r")
      val p = r.toOption.get
      assert(p.plan.targets.forall(_.rankingMetric.isEmpty), q)
      assert(
        p.normalizations ==
          Vector(Normalization(NormalizationCode.RankingMetricIgnored, "$.rankingMetric")),
        q
      )
    }
  }

  test("rag-r10: the normalization code is on the accepted PlannerCall, not a rejection") {
    val llm = newLlm()
    val a = agent(llm)
    val q = "What is the largest team Alice Arden has worked in?"
    llm.answer(
      a.render(q, None).toOption.get._2,
      flat(Seq("MAXIMUM_TEAM_SIZE"), Seq("Alice Arden"), metric = novaMetric)
    )
    val res = a.plan("q-r10", q, Run)
    assert(res.outcome.isRight)
    val call = res.calls.head
    assert(call.outcome == PlannerCall.Outcome.Accepted && call.rejections.isEmpty)
    assert(
      call.normalizations.map(_.pathCode) == Vector("$.rankingMetric / RANKING_METRIC_IGNORED")
    )
    assert(res.outcome.toOption.get.normalizations == call.normalizations)
  }

  test("rag-r10: a null metric records no normalization") {
    val ok = run(
      "What is the largest team Alice Arden has worked in?",
      flat(Seq("MAXIMUM_TEAM_SIZE"), Seq("Alice Arden"))
    )
    assert(ok.toOption.get.normalizations.isEmpty)
  }

  test("rag-r10: resultLimit is nullable in the schema, so its refusals stay strict") {
    val r = run(
      "What is the largest team Alice Arden has worked in?",
      flat(Seq("MAXIMUM_TEAM_SIZE"), Seq("Alice Arden"), limit = Some(1))
    )
    assert(pathCodes(r) == Vector("$.resultLimit / RESULT_LIMIT_NO_LIMIT_OPERATION"))
  }

  test("a result limit on a plan whose operations take none: RESULT_LIMIT_NO_LIMIT_OPERATION") {
    val r = run(
      "What is the shortest collaboration path between Alice Arden and Gus Gale?",
      flat(Seq("SHORTEST_PATH"), Seq("Alice Arden", "Gus Gale"), limit = Some(1))
    )
    assert(pathCodes(r) == Vector("$.resultLimit / RESULT_LIMIT_NO_LIMIT_OPERATION"))
  }

  test("a limit for DIRECT_COAUTHORS together with a ranking: RESULT_LIMIT_DIRECT_AND_RANKING") {
    val r = run(
      "Who are the top 5 coauthors of Alice Arden and the top bridges?",
      flat(Seq("DIRECT_COAUTHORS", "BRIDGE_RANKING"), Seq("Alice Arden"), limit = Some(5))
    )
    assert(pathCodes(r) == Vector("$.resultLimit / RESULT_LIMIT_DIRECT_AND_RANKING"))
  }

  test("one name list for operations that need different sets: NAME_LIST_SHARED_BY_OPERATIONS") {
    val r = run(
      "What is the shortest path between Alice Arden and Gus Gale, and who are the coauthors of Alice Arden?",
      flat(Seq("SHORTEST_PATH", "DIRECT_COAUTHORS"), Seq("Alice Arden", "Gus Gale"))
    )
    assert(pathCodes(r) == Vector("$.researcherNames / NAME_LIST_SHARED_BY_OPERATIONS"))
  }

  test("institutions without INSTITUTION_FILTER: INSTITUTIONS_WITHOUT_FILTER at the field") {
    val r = run(
      "Which researchers at MIT collaborate the most?",
      flat(
        Seq("RESEARCHER_RANKING"),
        metric = Some("WEIGHTED_DEGREE"),
        institutions = Seq("MIT")
      )
    )
    assert(pathCodes(r) == Vector("$.institutions / INSTITUTIONS_WITHOUT_FILTER"))
  }

  test("a core validator error: CORE_VALIDATION with the core path and the core error code") {
    // TEMPORAL_COMPARISON with one window passes the schema and decode; the core plan validator
    // refuses it, and says so at the plan's windows with its own error code
    val r = run(
      "How did Alice Arden collaborate between 2020 and 2021?",
      flat(Seq("TEMPORAL_COMPARISON"), Seq("Alice Arden"), windows = Seq("2020-2021"))
    )
    assert(pathCodes(r) == Vector("$.windows / CORE_VALIDATION / Inconsistent"))
  }

  // ---------------------------------------------------------------- other refusals carry paths too

  test("grounding refusals point at the offending list entry") {
    val r = run(
      "Who are the coauthors of Alice Arden between 2020 and 2021?",
      flat(
        Seq("DIRECT_COAUTHORS", "TOPIC_FILTER"),
        Seq("Alice Arden", "Bob Nobody"),
        windows = Seq("2020-2022"),
        topics = Seq("quantum")
      )
    )
    val keys = pathCodes(r)
    assert(
      keys.contains("$.researcherNames[1] / NAME_NOT_IN_QUESTION") &&
        keys.contains("$.windows[0] / YEAR_NOT_IN_QUESTION") &&
        keys.contains("$.topics[0] / TOPIC_NOT_IN_QUESTION") &&
        // two names for DIRECT_COAUTHORS + TOPIC_FILTER is allowed: no plan rule fires
        !keys.exists(k => k.contains("CORE_VALIDATION") || k.contains("NAME_LIST_SHARED")),
      keys.toString
    )
  }

  test("an unknown key never puts its (model-chosen) name into a path") {
    val reply = ujson.read(flat(Seq("MAXIMUM_TEAM_SIZE"), Seq("Alice Arden")))
    reply("MATCHnDETACHDELETEn") = ujson.Str("x")
    val keys =
      pathCodes(run("What is the largest team Alice Arden has worked in?", ujson.write(reply)))
    assert(keys == Vector("$ / UNKNOWN_PROPERTY"), keys.toString)
  }

  test("an operation outside the allowlist points at its index, never at its text") {
    val keys =
      pathCodes(run("What is the largest team Alice Arden has worked in?", flat(Seq("RUN_CYPHER"))))
    assert(keys == Vector("$.operations[0] / OPERATION_NOT_ALLOWED"), keys.toString)
  }

  test("a path is built only from `$`, names and indexes: anything else becomes `$`") {
    assert(Rejection.safePath("$.targets[0].researcherNames") == "$.targets[0].researcherNames")
    Seq("$.a b", "$.x;DROP", "MATCH (n)", "$.['k']", null, "$.a-b", "$..x").foreach(p =>
      assert(Rejection.safePath(p) == "$", String.valueOf(p))
    )
    assert(Rejection.safePath("$." + "a" * 60) == "$")
  }

  test("the failure and each call expose the same closed keys for a harness") {
    val llm = newLlm()
    val one = limits(Map("SCHOLARCHAIN_RUNTIME_STRUCTURED_OUTPUT_MAX_ATTEMPTS" -> "1"))
    val a = agent(llm, one)
    val q = "What is the largest team Alice Arden has worked in?"
    llm.answer(
      a.render(q, None).toOption.get._2,
      flat(Seq("MAXIMUM_TEAM_SIZE"), Seq("Alice Arden"), limit = Some(1))
    )
    val res = a.plan("q-r8", q, Run)
    val expected = Vector("$.resultLimit / RESULT_LIMIT_NO_LIMIT_OPERATION")
    res.outcome match
      case Left(f: PlannerFailure.OutputRejected) =>
        assert(f.pathCodes == expected && f.code == "PLANNER_OUTPUT_REJECTED")
      case other => fail(s"expected OutputRejected, got $other")
    assert(res.calls.map(_.pathCodes) == Vector(expected))
    assert(
      res.calls.head.outcome == PlannerCall.Outcome.Rejected(Vector(RejectionCode.PlanInvalid))
    )
  }

  test("a plan check on unusable input names INVALID_INPUT") {
    val keys = pathCodes(planner.planFromReply("{}", " ", "q", Run))
    assert(keys == Vector("$ / INVALID_INPUT"))
  }

  test("every PlanRule has a distinct wire made of capital letters and underscores") {
    val wires = PlanRule.values.map(_.wire)
    assert(wires.distinct.length == wires.length && wires.forall(_.matches("[A-Z_]+")))
    // the operations are untouched by the diagnostics
    assert(Op.values.nonEmpty)
  }
end PlannerRejectionDiagnosticsSpec
