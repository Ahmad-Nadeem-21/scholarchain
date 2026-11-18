package scholarchain.tests.adversarial

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.http.ApiError
import scholarchain.tests.support.*

/** Phase 15, change set 2, test-t9: the contract of `POST /v1/evaluation/retrieval` (services-v3).
  * Path, switch (off by default: the ordinary 404), authentication and permission, the response
  * schema and its exact field sets, the new error code UPSTREAM_FAILED (502), the three examples
  * read as data, and the unchanged `/v1/query` wire format. The service is the real
  * `ServiceComposition` over loopback in the Phase 9 rig. All data is FIXTURE; no AWS.
  */
class EvaluationRouteContractSpec extends AnyFunSuite with BeforeAndAfterAll:
  private val Path = "/v1/evaluation/retrieval"
  private val EnvKey = "SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED"
  private val off = new ServicesRig()
  private val on = new ServicesRig(env = Map(EnvKey -> "true"))
  private val examplesDir =
    MrFixture.repoRoot.resolve("modules/services/src/test/resources/examples")

  override def afterAll(): Unit =
    off.close()
    on.close()
    LogCapture.assertClean()

  private def example(name: String): ujson.Value =
    ujson.read(new String(Files.readAllBytes(examplesDir.resolve(s"$name.json")), UTF_8))

  private def plan(ops: Seq[String], names: Seq[String]): ujson.Value =
    Phase9Support.reply(ops, names, Seq((2020, 2021)))

  private def scripted: ujson.Value =
    plan(Seq("COMMUNITY_COMPARISON", "SEMANTIC_EXPLANATION"), Seq("Alice Arden", "Bruno Brandt"))

  private def body(
      modes: ujson.Value = ujson.Arr("GRAPH_ONLY"),
      k: ujson.Value = ujson.Num(5),
      plan: Option[ujson.Value] = None,
      question: String = SvcQuestions.Ok
  ): ujson.Obj =
    val o = ujson.Obj("question" -> question, "modes" -> modes, "k" -> k)
    plan.foreach(p => o("plan") = p)
    o

  private def post(
      rig: ServicesRig,
      b: ujson.Value,
      token: Option[String] = Some(SvcKeys.Alice),
      path: String = Path
  ): Reply =
    Api.send(
      rig.base,
      "POST",
      path,
      Map("Content-Type" -> "application/json") ++ token.map(t => "Authorization" -> s"Bearer $t"),
      Some(ujson.write(b).getBytes(UTF_8))
    )

  private def assertError(r: Reply, status: Int, code: String): ujson.Value =
    assert(r.status == status, s"${r.status} ${r.body}")
    val e = r.json("error")
    assert(e("code").str == code, r.body)
    assert(e.obj.keySet.subsetOf(Set("code", "message", "traceId", "requestId", "queryId")), r.body)
    assert(Set("code", "message", "traceId", "requestId").subsetOf(e.obj.keySet), r.body)
    assert(r.header("X-Trace-Id").contains(e("traceId").str), r.body)
    e

  // ---------------------------------------------------------------- the switch

  test(
    "off by default: a valid authenticated request is 404 NOT_FOUND, the message of any unknown path"
  ) {
    val e = assertError(post(off, body(plan = Some(scripted))), 404, "NOT_FOUND")
    val unknown = post(off, body(), path = "/v1/evaluation/nothing")
    assert(unknown.status == 404 && unknown.json("error")("message") == e("message"))
  }

  test(
    "off: no response reveals the route (unauthenticated POST, a read-only key and GET are all 404)"
  ) {
    assert(post(off, body(), token = None).status == 404)
    assert(post(off, body(), token = Some(SvcKeys.Reader)).status == 404)
    assert(Api.get(off.base, Path, Some(SvcKeys.Alice)).status == 404)
    assert(Api.get(off.base, Path, None).status == 404)
  }

  test("off: nothing runs behind the closed route (no planner, no synthesis, no graph query)") {
    val before = off.graphCalls
    val planner = off.plannerLlm.calls.get
    assert(post(off, body()).status == 404)
    assert(off.plannerLlm.calls.get == planner && off.synthLlm.calls.get == 0)
    assert(off.graphCalls == before)
  }

  test(
    "the switch is exactly lowercase true or false: any other value refuses the configuration without echoing it"
  ) {
    Seq("TRUE", "1", "yes", "True", "maybe-zq7canary").foreach { v =>
      val ex = intercept[RuntimeException](ServicesRig.config(Map(EnvKey -> v)))
      val m = ex.getMessage
      assert(m.contains("services.evaluation_enabled") || m.contains(EnvKey), s"$v: $m")
      assert(!m.contains("zq7canary"), s"the configuration error echoes the value: $m")
    }
    assert(!ServicesRig.config(Map(EnvKey -> "false")).services.evaluationEnabled)
    assert(ServicesRig.config(Map(EnvKey -> "true")).services.evaluationEnabled)
    assert(!ServicesRig.config(Map.empty).services.evaluationEnabled, "the default is off")
  }

  // ---------------------------------------------------------------- authentication

  test("on: no key and a wrong key are 401 UNAUTHORIZED with a Bearer challenge") {
    val none = post(on, body(), token = None)
    assertError(none, 401, "UNAUTHORIZED")
    assert(none.header("WWW-Authenticate").exists(_.startsWith("Bearer")), none.toString)
    val wrong = post(on, body(), token = Some("alice~" + "z" * 40))
    assertError(wrong, 401, "UNAUTHORIZED")
  }

  test(
    "on: the route needs the query permission (read-only and metrics-only keys are 403 FORBIDDEN)"
  ) {
    assertError(post(on, body(), token = Some(SvcKeys.Reader)), 403, "FORBIDDEN")
    assertError(post(on, body(), token = Some(SvcKeys.Scrape)), 403, "FORBIDDEN")
    assert(post(on, body(), token = Some(SvcKeys.Bob)).status == 200, "a query-only key is enough")
  }

  test("on: only POST is allowed (GET is 405 with Allow: POST)") {
    val g = Api.get(on.base, Path, Some(SvcKeys.Alice))
    assertError(g, 405, "METHOD_NOT_ALLOWED")
    assert(g.header("Allow").contains("POST"), g.toString)
  }

  // ---------------------------------------------------------------- response schema

  private val ResultKeys = Set(
    "mode",
    "k",
    "queryId",
    "planOrigin",
    "planHash",
    "operations",
    "graphRunId",
    "vectorRunId",
    "snapshot",
    "resolvedResearcherIds",
    "abstentionReason",
    "evidenceTotal",
    "evidence",
    "researchers",
    "works",
    "summaries",
    "metricVersions",
    "semantic"
  )
  private val EvidenceKeys = Set(
    "rank",
    "evidenceId",
    "evidenceType",
    "evidenceKind",
    "side",
    "role",
    "score",
    "scoreKind"
  )
  private val ListKeys = Set("kind", "total", "truncated", "items")
  private val ItemKeys = Set("rank", "id", "kind", "side", "score", "scoreKind", "evidenceIds")
  private val SemanticKeys = Set(
    "upstream",
    "servedCalls",
    "failedCalls",
    "skippedCalls",
    "withheldItems",
    "droppedItems",
    "modelMismatch"
  )

  private lazy val allModes: Reply =
    post(
      on,
      body(
        modes = ujson.Arr("GRAPH_ONLY", "VECTOR_ONLY", "FUSED"),
        k = ujson.Num(4),
        plan = Some(scripted)
      )
    )

  test("200: schemaVersion retrieval-evaluation-response-v1 and exactly {schemaVersion, results}") {
    val r = allModes
    assert(r.status == 200, r.body)
    assert(r.json.obj.keySet == Set("schemaVersion", "results"), r.json.obj.keySet.toString)
    assert(r.json("schemaVersion").str == "retrieval-evaluation-response-v1")
    assert(r.header("Content-Type").exists(_.startsWith("application/json")))
    assert(r.header("X-Request-Id").isDefined && r.header("X-Trace-Id").isDefined)
  }

  test(
    "200: one result per requested mode, in request order, each with exactly the contract's field set"
  ) {
    val rs = allModes.json("results").arr
    assert(rs.map(_("mode").str).toVector == Vector("GRAPH_ONLY", "VECTOR_ONLY", "FUSED"))
    rs.foreach { x =>
      assert(
        x.obj.keySet == ResultKeys,
        s"${x("mode").str}: ${x.obj.keySet.diff(ResultKeys)} / ${ResultKeys.diff(x.obj.keySet)}"
      )
      assert(x("k").num.toInt == 4)
      assert(x("semantic").obj.keySet == SemanticKeys, x("semantic").toString)
      Seq("researchers", "works", "summaries").foreach { l =>
        assert(x(l).obj.keySet == ListKeys, s"$l: ${x(l)}")
        x(l)("items").arr.foreach(i => assert(i.obj.keySet == ItemKeys, s"$l item: $i"))
      }
      x("operations").arr.foreach(o =>
        assert(o.obj.keySet == Set("operation", "status"), o.toString)
      )
    }
  }

  test(
    "200: evidence entries have exactly the contract's field set, ranks 1..n, at most k of them"
  ) {
    val rs = allModes.json("results").arr
    val graph = rs.find(_("mode").str == "GRAPH_ONLY").get
    val ev = graph("evidence").arr
    assert(ev.nonEmpty, "non-vacuity: graph-only evidence for the scripted community comparison")
    assert(ev.size <= 4 && graph("evidenceTotal").num.toInt >= ev.size, graph.toString.take(400))
    assert(ev.map(_("rank").num.toInt).toVector == (1 to ev.size).toVector)
    rs.foreach(x =>
      x("evidence").arr.foreach(e => assert(e.obj.keySet == EvidenceKeys, e.toString))
    )
    assert(
      graph("evidence").arr.forall(_("side").str == "GRAPH"),
      graph("evidence").toString.take(400)
    )
  }

  test(
    "200: the three modes keep their tiers apart (graph-only has no semantic evidence; vector-only has no graph evidence)"
  ) {
    val rs = allModes.json("results").arr
    val by = rs.map(x => x("mode").str -> x).toMap
    assert(by("GRAPH_ONLY")("evidence").arr.forall(_("side").str == "GRAPH"))
    assert(by("VECTOR_ONLY")("evidence").arr.forall(_("side").str != "GRAPH"))
    val fused = by("FUSED")("evidence").arr.map(_("side").str).toSet
    assert(fused.contains("GRAPH"), fused.toString)
  }

  test(
    "200: the question and the plan text are never echoed; the response carries no secret or store address"
  ) {
    val q =
      "Compare the communities of Alice Arden and Bruno Brandt between 2020 and 2021 zq7canary."
    val r = post(on, body(question = q, plan = Some(scripted)))
    assert(r.status == 200, r.body)
    assert(
      !r.body.contains("zq7canary") && !r.body.contains("Compare the communities"),
      r.body.take(300)
    )
    assert(
      !r.body.contains(SvcKeys.AliceSecret) && !r.body.contains("neptune.p9.invalid"),
      r.body.take(300)
    )
  }

  test(
    "200: the route is read-only and needs no Idempotency-Key (no synthesis call; a repeat gives the same lists)"
  ) {
    val calls = on.synthLlm.calls.get
    val a = post(on, body(plan = Some(scripted)))
    val b = post(on, body(plan = Some(scripted)))
    assert(a.status == 200 && b.status == 200)
    assert(on.synthLlm.calls.get == calls, "the evaluation route called the synthesis model")
    def ids(r: Reply) = r.json("results")(0)("evidence").arr.map(_("evidenceId").str).toVector
    assert(ids(a) == ids(b) && ids(a).nonEmpty)
  }

  // ---------------------------------------------------------------- invalid requests

  test(
    "400 VALIDATION_FAILED for every invalid k, mode list and body; the message never repeats the question"
  ) {
    val canary =
      "Compare the communities of Alice Arden and Bruno Brandt between 2020 and 2021 zq7canary."
    val bad: Vector[(String, ujson.Obj)] = Vector(
      "k above max_graph_limit (100)" -> body(k = ujson.Num(101), question = canary),
      "k zero" -> body(k = ujson.Num(0), question = canary),
      "k negative" -> body(k = ujson.Num(-1), question = canary),
      "k fractional" -> body(k = ujson.Num(2.5), question = canary),
      "k a string" -> body(k = ujson.Str("5"), question = canary),
      "k null" -> body(k = ujson.Null, question = canary),
      "modes empty" -> body(modes = ujson.Arr(), question = canary),
      "modes repeated" -> body(modes = ujson.Arr("FUSED", "FUSED"), question = canary),
      "modes unknown" -> body(modes = ujson.Arr("BOTH"), question = canary),
      "modes not an array" -> body(modes = ujson.Str("FUSED"), question = canary),
      "question blank" -> body(question = "   "),
      "plan not an object" -> body(plan = Some(ujson.Str("x")), question = canary)
    )
    bad.foreach { (label, b) =>
      val r = post(on, b)
      assert(r.status == 400, s"$label: ${r.status} ${r.body}")
      assert(r.json("error")("code").str == "VALIDATION_FAILED", s"$label: ${r.body}")
      assert(!r.body.contains("zq7canary"), s"$label: the error repeats the question: ${r.body}")
    }
    val missingK = body(question = canary)
    missingK.value.remove("k")
    val r = post(on, missingK)
    assert(r.status == 400 && r.json("error")("code").str == "VALIDATION_FAILED", r.body)
  }

  test("400: k is refused, never clamped, and k = max_graph_limit is accepted") {
    assert(post(on, body(k = ujson.Num(100), plan = Some(scripted))).status == 200)
    val r = post(on, body(k = ujson.Num(101), plan = Some(scripted)))
    assertError(r, 400, "VALIDATION_FAILED")
    assert(r.json("error")("message").str.contains("1 to 100"), r.body)
  }

  test(
    "400: a scripted plan the planner schema refuses is VALIDATION_FAILED (never repaired, never sent to the model)"
  ) {
    val calls = on.plannerLlm.calls.get
    val badPlan = ujson.Obj(
      "schemaVersion" -> "query-planner-output-v2",
      "operations" -> ujson.Arr("DROP_TABLE")
    )
    val r = post(on, body(plan = Some(badPlan)))
    assertError(r, 400, "VALIDATION_FAILED")
    assert(on.plannerLlm.calls.get == calls, "a scripted plan reached the planner model")
  }

  test(
    "400: a scripted mixed-researcher plan is refused as the planner would refuse it (VALIDATION_FAILED)"
  ) {
    val mixed = plan(Seq("DIRECT_COAUTHORS", "SHORTEST_PATH"), Seq("Alice Arden", "Gus Gale"))
    assertError(
      post(on, body(question = SvcQuestions.Mixed, plan = Some(mixed))),
      400,
      "VALIDATION_FAILED"
    )
  }

  test("400/415: invalid JSON is INVALID_JSON; a wrong content type is refused at the shell") {
    val r = Api.send(
      on.base,
      "POST",
      Path,
      Map("Content-Type" -> "application/json", "Authorization" -> s"Bearer ${SvcKeys.Alice}"),
      Some("{not json".getBytes(UTF_8))
    )
    assertError(r, 400, "INVALID_JSON")
    val t = Api.send(
      on.base,
      "POST",
      Path,
      Map("Content-Type" -> "text/plain", "Authorization" -> s"Bearer ${SvcKeys.Alice}"),
      Some(ujson.write(body()).getBytes(UTF_8))
    )
    assert(t.status == 415, t.toString)
  }

  // ---------------------------------------------------------------- UPSTREAM_FAILED

  test("UPSTREAM_FAILED is a 502 in the error model with a fixed message") {
    assert(ApiError.UpstreamFailed.code == "UPSTREAM_FAILED")
    assert(ApiError.UpstreamFailed.status == 502)
    assert(ApiError.values.count(_.code == "UPSTREAM_FAILED") == 1)
    assert(ApiError.values.map(_.code).toSet.size == ApiError.values.size, "error codes are unique")
  }

  test(
    "the planner refusing the question (mixed researchers, no scripted plan) is 502 UPSTREAM_FAILED, no model text"
  ) {
    val r = post(on, body(question = SvcQuestions.Mixed))
    val e = assertError(r, 502, "UPSTREAM_FAILED")
    assert(e("message").str.startsWith(ApiError.UpstreamFailed.message), r.body)
    assert(!r.body.contains("Alice Arden"), r.body)
  }

  test("the planner model being down is 502 UPSTREAM_FAILED, not a 500 and not a 503") {
    on.plannerLlm.fail = true
    try
      val r = post(on, body())
      val e = assertError(r, 502, "UPSTREAM_FAILED")
      assert(e("message").str.startsWith(ApiError.UpstreamFailed.message), r.body)
      assert(!r.body.contains("the model is not available"), s"model text in the body: ${r.body}")
    finally on.plannerLlm.fail = false
    assert(post(on, body(plan = Some(scripted))).status == 200, "the route recovers")
  }

  test("a graph outage is 503 DOWNSTREAM_UNAVAILABLE with Retry-After (unchanged mapping)") {
    // its own service: the resilience layer opens its breaker after the outage, and the shared
    // service must stay usable for the other cases
    val down = new ServicesRig(env = Map(EnvKey -> "true"))
    try
      down.faultyGraph.failAll = true
      val r = post(down, body(plan = Some(scripted)))
      assertError(r, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(r.header("Retry-After").isDefined, r.toString)
    finally down.close()
  }

  // ---------------------------------------------------------------- the examples, read as data

  test("the three new examples are read as data and agree with the contract") {
    val disabled = example("evaluation-disabled")
    val invalidK = example("evaluation-retrieval-invalid-k")
    val fused = example("evaluation-retrieval-fused")
    Seq(disabled, invalidK, fused).foreach { ex =>
      assert(ex("request")("method").str == "POST" && ex("request")("path").str == Path)
      assert(ex("request")("headers")("Authorization").str.startsWith("Bearer "))
    }
    assert(disabled("response")("status").num.toInt == 404)
    assert(disabled("response")("body")("error")("code").str == "NOT_FOUND")
    assert(invalidK("response")("status").num.toInt == 400)
    assert(invalidK("response")("body")("error")("code").str == "VALIDATION_FAILED")
    assert(invalidK("request")("body")("k").num.toInt == 101)
    val ok = fused("response")
    assert(ok("status").num.toInt == 200)
    val b = ok("body")
    assert(b.obj.keySet == Set("schemaVersion", "results"))
    assert(b("schemaVersion").str == "retrieval-evaluation-response-v1")
    val r0 = b("results")(0)
    assert(r0.obj.keySet == ResultKeys, r0.obj.keySet.toString)
    assert(r0("semantic").obj.keySet == SemanticKeys)
    r0("evidence").arr.foreach(e => assert(e.obj.keySet == EvidenceKeys))
    Seq("researchers", "works", "summaries").foreach(l => assert(r0(l).obj.keySet == ListKeys))
    // a response example never repeats the question
    assert(!ujson.write(b).contains("Compare the communities"))
  }

  test("every error code the examples use exists in the error model with the example's status") {
    val codes = ApiError.values.map(e => e.code -> e.status).toMap
    Seq("evaluation-disabled", "evaluation-retrieval-invalid-k").foreach { n =>
      val r = example(n)("response")
      val c = r("body")("error")("code").str
      assert(codes.get(c).contains(r("status").num.toInt), s"$n: $c")
    }
  }

  // ---------------------------------------------------------------- /v1/query unchanged

  test(
    "/v1/query keeps its wire format with the evaluation route on or off: exactly the example's top-level keys"
  ) {
    val ex = example("query-answered")("response")("body").obj.keySet
    Seq(off, on).foreach { rig =>
      val r = rig.post(SvcQuestions.Ok, Api.fresh("t9-q"))
      assert(r.status == 200 && r.json("status").str == "ANSWERED", r.body)
      assert(
        r.json.obj.keySet == ex,
        s"${r.json.obj.keySet.diff(ex)} / ${ex.diff(r.json.obj.keySet)}"
      )
      assert(r.json.obj.get("results").isEmpty && r.json.obj.get("schemaVersion").isEmpty)
      assert(Shape.diff(example("query-answered")("response")("body"), r.json).isEmpty)
    }
  }

  test("/v1/query still requires an Idempotency-Key while the evaluation route does not") {
    val r = Api.postBytes(
      on.base,
      ujson.write(ujson.Obj("question" -> SvcQuestions.Ok)).getBytes(UTF_8),
      None,
      SvcKeys.Alice
    )
    assert(r.status == 400, r.toString)
    assert(post(on, body(plan = Some(scripted))).status == 200)
  }
end EvaluationRouteContractSpec
