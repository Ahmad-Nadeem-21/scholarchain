package scholarchain.tests.adversarial

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.http.ApiError
import scholarchain.storage.dynamodb.QuerySessions
import scholarchain.tests.support.*

/** T1, item 1 (contract). Every route's request and response shape is re-derived from the example
  * files of the services module and compared with what the live server, started from the real
  * `ServiceComposition` on loopback, sends: the status, the headers the example lists, and the JSON
  * field set and field types at every depth. The examples are read as data from the repository;
  * nothing from the services test tree is linked.
  *
  * Every example must be covered by a case below (a new example file fails the coverage test until
  * a case is written), and the structural comparison is shown to fail on a planted variant.
  */
class ServicesContractSpec extends AnyFunSuite with BeforeAndAfterAll:
  private val rig = new ServicesRig()
  private val mismatched = new ServicesRig(vectorModel = Some(ServicesRig.OtherEmbedModel))

  /** The same service with the retrieval-evaluation route switched on (default: off). */
  private val evalRig =
    new ServicesRig(env = Map("SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED" -> "true"))
  private val examplesDir: Path =
    MrFixture.repoRoot.resolve("modules/services/src/test/resources/examples")

  override def afterAll(): Unit =
    rig.close()
    mismatched.close()
    evalRig.close()
    LogCapture.assertClean()

  private def example(name: String): ujson.Value =
    ujson.read(new String(Files.readAllBytes(examplesDir.resolve(s"$name.json")), UTF_8))

  private val ReqId = "contract-req-0001"
  private val Trace = "4bf92f3577b34da6a3ce929d0e0e4736"
  private val Tp = Map("X-Request-Id" -> ReqId, "traceparent" -> s"00-$Trace-00f067aa0ba902b7-01")

  private def body(
      q: String,
      key: String,
      token: String = SvcKeys.Alice,
      mode: Option[String] = None
  ) =
    Api.post(rig.base, q, key, token, mode, Tp)

  private def jobIdOf(key: String, principal: String = "alice"): String =
    QuerySessions.sessionIdFor(principal, key).fold(e => fail(e.message), identity)

  /** A job whose run ended in a store failure and whose session could not be ended: every session
    * update fails (no stage, plan or terminal write lands; the first put, which begins the session,
    * does), a synchronous query is a 503, and the job then reads FAILED from the board.
    */
  private def failedJob(): Reply =
    val k = Api.fresh("c-failed")
    rig.faultyDynamo.failOnly = Some(Set("update"))
    rig.faultyDynamo.failAll = true
    try
      val q = body(SvcQuestions.Ok, k)
      assert(q.status == 503 && q.errorCode == "DOWNSTREAM_UNAVAILABLE", s"${q.status} ${q.body}")
      assert(rig.faultyDynamo.injected >= 1, "no update fault was injected")
    finally rig.faultyDynamo.clearFaults()
    Api.get(rig.base, s"/v1/jobs/${jobIdOf(k)}", Some(SvcKeys.Alice), Tp)

  private def evalBody(modes: Seq[String], k: ujson.Value, plan: Option[ujson.Value] = None) =
    val o = ujson.Obj(
      "question" -> SvcQuestions.Ok,
      "modes" -> ujson.Arr.from(modes.map(ujson.Str(_))),
      "k" -> k
    )
    plan.foreach(p => o("plan") = p)
    o

  /** A scripted planner-output-v2 plan over this rig's fixture people (no planner model call). */
  private def evalPlan: ujson.Value =
    Phase9Support.reply(
      Seq("COMMUNITY_COMPARISON", "SEMANTIC_EXPLANATION"),
      Seq("Alice Arden", "Bruno Brandt"),
      Seq((2020, 2021))
    )

  private def evalPost(r: ServicesRig, b: ujson.Value): Reply =
    Api.send(
      r.base,
      "POST",
      "/v1/evaluation/retrieval",
      Map(
        "Content-Type" -> "application/json",
        "Authorization" -> s"Bearer ${SvcKeys.Alice}"
      ) ++ Tp,
      Some(ujson.write(b).getBytes(UTF_8))
    )

  /** The live reply for each example, produced from this rig's own state. */
  private def produce(name: String): Reply = name match
    case "healthz" => Api.get(rig.base, "/healthz", None, Tp)
    case "readyz-ready" => Api.get(rig.base, "/readyz", None, Tp)
    case "readyz-not-ready" => Api.get(mismatched.base, "/readyz", None, Tp)
    case "error-unauthorized" =>
      Api.post(rig.base, SvcQuestions.Ok, Api.fresh("c-unauth"), "alice~" + "z" * 40, None, Tp)
    case "error-invalid-json" =>
      Api.postBytes(
        rig.base,
        "{not json".getBytes(UTF_8),
        Some(Api.fresh("c-json")),
        SvcKeys.Alice,
        Tp
      )
    case "error-idempotency-conflict" =>
      val k = Api.fresh("c-conflict")
      assert(body(SvcQuestions.Ok, k).status == 200)
      body(SvcQuestions.Variant, k)
    case "query-answered" => body(SvcQuestions.Ok, Api.fresh("c-answered"))
    case "query-accepted-async" =>
      body(SvcQuestions.Ok, Api.fresh("c-async"), mode = Some("async"))
    case "query-unsupported-constraint" => body(SvcQuestions.Unsupported, Api.fresh("c-unsup"))
    case "job-status-completed" =>
      val k = Api.fresh("c-job")
      assert(body(SvcQuestions.Ok, k).status == 200)
      Api.get(rig.base, s"/v1/jobs/${jobIdOf(k)}", Some(SvcKeys.Alice), Tp)
    case "job-status-failed" => failedJob()
    case "job-result-completed" =>
      val k = Api.fresh("c-result")
      assert(body(SvcQuestions.Ok, k).status == 200)
      Api.get(rig.base, s"/v1/jobs/${jobIdOf(k)}/result", Some(SvcKeys.Alice), Tp)
    case "job-not-found" =>
      Api.get(rig.base, s"/v1/jobs/${jobIdOf(Api.fresh("c-nojob"))}", Some(SvcKeys.Alice), Tp)
    case "evidence-found" =>
      val ans = body(SvcQuestions.Ok, Api.fresh("c-ev"))
      val id = ans.json("evidenceIds")(0).str
      Api.get(rig.base, s"/v1/evidence/$id", Some(SvcKeys.Alice), Tp)
    case "evidence-not-found" =>
      Api.get(rig.base, "/v1/evidence/ev:v1:" + "0" * 32, Some(SvcKeys.Alice), Tp)
    case "evidence-integrity-failure" =>
      val ans = body(SvcQuestions.Ok, Api.fresh("c-integ"))
      val id = ans.json("evidenceIds")(0).str
      rig.faultyObjects.tamperBundles = true
      try Api.get(rig.base, s"/v1/evidence/$id", Some(SvcKeys.Alice), Tp)
      finally rig.faultyObjects.tamperBundles = false
    case "evidence-store-unavailable" =>
      val ans = body(SvcQuestions.Ok, Api.fresh("c-evdown"))
      val id = ans.json("evidenceIds")(0).str
      rig.faultyDynamo.failAll = true
      try Api.get(rig.base, s"/v1/evidence/$id", Some(SvcKeys.Alice), Tp)
      finally rig.faultyDynamo.failAll = false
    case "explain-completed" =>
      val k = Api.fresh("c-explain")
      val ans = body(SvcQuestions.Ok, k)
      assert(ans.status == 200)
      // explain is addressed by the incarnation query ID the reply carries (D-C5 option A)
      Api.get(rig.base, s"/v1/explain/${ans.json("queryId").str}", Some(SvcKeys.Alice), Tp)
    case "explain-not-found" =>
      Api.get(rig.base, "/v1/explain/qi:v1:" + "0" * 32, Some(SvcKeys.Alice), Tp)
    case "graph-node" =>
      Api.get(rig.base, s"/v1/graph/nodes/${Phase9Graph.id("alice")}", Some(SvcKeys.Alice), Tp)
    case "graph-neighbors-page" =>
      Api.get(
        rig.base,
        s"/v1/graph/nodes/${Phase9Graph.id("alice")}/neighbors?window=${Phase9Graph.W1.key}&limit=1",
        Some(SvcKeys.Alice),
        Tp
      )
    case "graph-neighbors-invalid-cursor" =>
      Api.get(
        rig.base,
        s"/v1/graph/nodes/${Phase9Graph.id("alice")}/neighbors?window=${Phase9Graph.W1.key}&cursor=cc1.AAAA.BBBB",
        Some(SvcKeys.Alice),
        Tp
      )
    case "evaluation-disabled" =>
      evalPost(rig, evalBody(Seq("GRAPH_ONLY"), ujson.Num(5)))
    case "evaluation-retrieval-invalid-k" =>
      evalPost(evalRig, evalBody(Seq("GRAPH_ONLY", "FUSED"), ujson.Num(101)))
    case "evaluation-retrieval-fused" =>
      evalPost(evalRig, evalBody(Seq("FUSED"), ujson.Num(5), Some(evalPlan)))
    case other => fail(s"no live case for example $other")

  private val ExampleNames: Vector[String] =
    val s = Files.list(examplesDir)
    try
      s.iterator.asScala.map(_.getFileName.toString).filter(_.endsWith(".json"))
        .map(_.stripSuffix(".json")).toVector.sorted
    finally s.close()

  test("every example file has a live case (a new example without a case fails here)") {
    assert(ExampleNames.size >= 25, ExampleNames.toString)
    val covered = Vector(
      "healthz",
      "readyz-ready",
      "readyz-not-ready",
      "error-unauthorized",
      "error-invalid-json",
      "error-idempotency-conflict",
      "query-answered",
      "query-accepted-async",
      "query-unsupported-constraint",
      "job-status-completed",
      "job-status-failed",
      "job-result-completed",
      "job-not-found",
      "evidence-found",
      "evidence-not-found",
      "evidence-integrity-failure",
      "evidence-store-unavailable",
      "explain-completed",
      "explain-not-found",
      "graph-node",
      "graph-neighbors-page",
      "graph-neighbors-invalid-cursor",
      "evaluation-disabled",
      "evaluation-retrieval-invalid-k",
      "evaluation-retrieval-fused"
    ).sorted
    assert(ExampleNames == covered, s"examples $ExampleNames, covered $covered")
  }

  ExampleNames.foreach { name =>
    test(s"live reply matches example $name: status, headers, field set and field types") {
      val ex = example(name)("response")
      val live = produce(name)
      assert(live.status == ex("status").num.toInt, s"$name: ${live.status} ${live.body}")
      ex("headers").obj.keys.foreach { h =>
        assert(live.header(h).isDefined, s"$name: header $h missing; has ${live.headers.keySet}")
      }
      // the correlation headers echo what this test sent
      assert(live.header("X-Request-Id").contains(ReqId), name)
      assert(live.header("X-Trace-Id").contains(Trace), name)
      assert(live.header("Content-Type").exists(_.startsWith("application/json")), name)
      val problems = Shape.diff(ex("body"), live.json)
      assert(problems.isEmpty, s"$name: ${problems.mkString("; ")}\nlive: ${live.body.take(600)}")
    }
  }

  test("job-status-failed: FAILED, no stage, and the example's error code and reason code") {
    val ex = example("job-status-failed")("response")("body")
    val live = produce("job-status-failed")
    assert(live.status == 200, live.body)
    assert(live.json("status").str == "FAILED" && ex("status").str == "FAILED", live.body)
    assert(live.json("stage") == ujson.Null, live.body)
    assert(live.json("error") == ex("error"), s"live ${live.json("error")}, example ${ex("error")}")
    assert(
      live.json("error")("code").str == "DOWNSTREAM_UNAVAILABLE" &&
        live.json("error")("reasonCode").str == "STORE_UNAVAILABLE"
    )
    // control: a job that completed has no error object
    val ok = produce("job-status-completed")
    assert(ok.json("status").str == "COMPLETED" && ok.json.obj.get("error").isEmpty, ok.body)
  }

  test("the shape comparison is not vacuous: a missing, extra or retyped field is reported") {
    val ex = example("graph-node")("response")("body")
    val live = ujson.read(ujson.write(ex))
    assert(Shape.diff(ex, live).isEmpty)
    live.obj.remove("displayName")
    live("extraField") = 1
    live("runId") = 7
    val problems = Shape.diff(ex, live)
    assert(problems.exists(_.contains("displayName: missing")), problems.toString)
    assert(problems.exists(_.contains("extraField: not in the example")), problems.toString)
    assert(problems.exists(_.contains("runId: example string, live number")), problems.toString)
  }

  // ---------------------------------------------------------------- error bodies

  /** Requests that must fail, each carrying a canary that the error text must not repeat. */
  private def failing(): Vector[(String, Reply, String)] =
    val canary = "canary-zq7-" + Api.fresh("x")
    val tamperedId = "ev:v1:" + "0" * 32
    Vector(
      ("unauthorized", Api.get(rig.base, "/v1/jobs/x", None, Tp), canary),
      (
        "forbidden",
        Api.get(rig.base, s"/v1/evidence/$tamperedId", Some(SvcKeys.Bob), Tp),
        canary
      ),
      ("not found route", Api.get(rig.base, s"/v1/$canary", Some(SvcKeys.Alice), Tp), canary),
      (
        "method not allowed",
        Api.send(
          rig.base,
          "DELETE",
          "/v1/query",
          Map("Authorization" -> s"Bearer ${SvcKeys.Alice}") ++ Tp
        ),
        canary
      ),
      (
        "invalid json",
        Api.postBytes(
          rig.base,
          s"{$canary".getBytes(UTF_8),
          Some(Api.fresh("e")),
          SvcKeys.Alice,
          Tp
        ),
        canary
      ),
      (
        "validation: unknown field",
        Api.postBytes(
          rig.base,
          s"""{"question":"abcdefghijkl","$canary":1}""".getBytes(UTF_8),
          Some(Api.fresh("e")),
          SvcKeys.Alice,
          Tp
        ),
        canary
      ),
      (
        "validation: bad job id",
        Api.get(rig.base, s"/v1/jobs/$canary", Some(SvcKeys.Alice), Tp),
        canary
      ),
      (
        "validation: unknown query parameter",
        Api.get(
          rig.base,
          s"/v1/graph/nodes/${Phase9Graph.id("alice")}?$canary=1",
          Some(SvcKeys.Alice),
          Tp
        ),
        canary
      ),
      (
        "unsupported media",
        Api.postBytes(
          rig.base,
          "{}".getBytes(UTF_8),
          Some(Api.fresh("e")),
          SvcKeys.Alice,
          Tp,
          "text/plain"
        ),
        canary
      ),
      (
        "payload too large",
        Api.postBytes(
          rig.base,
          Array.fill(40000)('a'.toByte),
          Some(Api.fresh("e")),
          SvcKeys.Alice,
          Tp
        ),
        canary
      ),
      (
        "unsupported constraint",
        Api.post(rig.base, SvcQuestions.Unsupported, Api.fresh("e"), SvcKeys.Alice, None, Tp),
        canary
      ),
      (
        "not found job",
        Api.get(rig.base, s"/v1/jobs/${jobIdOf(Api.fresh("e"))}", Some(SvcKeys.Alice), Tp),
        canary
      ),
      (
        "window not served",
        Api.get(
          rig.base,
          s"/v1/graph/nodes/${Phase9Graph.id("alice")}?window=1990-1991",
          Some(SvcKeys.Alice),
          Tp
        ),
        canary
      )
    )

  test(
    "every error body has the fixed shape, the trace ID and request ID of its headers, a fixed message, no stack trace"
  ) {
    val fixedMessages = ApiError.values.map(e => e.code -> e.message).toMap
    val replies = failing()
    assert(replies.map(_._1).distinct.size == replies.size)
    replies.foreach { (label, r, canary) =>
      assert(r.status >= 400, s"$label: ${r.status} ${r.body}")
      val err = r.json("error").obj
      assert(err.keySet.subsetOf(Set("code", "message", "traceId", "requestId", "queryId")), label)
      assert(Set("code", "message", "traceId", "requestId").subsetOf(err.keySet), label)
      assert(err("traceId").str == Trace && r.header("X-Trace-Id").contains(Trace), label)
      assert(err("requestId").str == ReqId && r.header("X-Request-Id").contains(ReqId), label)
      val code = err("code").str
      assert(fixedMessages.contains(code), s"$label: unknown code $code")
      assert(err("message").str.startsWith(fixedMessages(code)), s"$label: ${err("message").str}")
      assert(r.status == ApiError.values.find(_.code == code).get.status, label)
      assert(!r.body.contains(canary), s"$label: the body repeats request content: ${r.body}")
      assert(!r.body.contains("injected-downstream-detail"), label)
      Vector(
        "\tat ",
        "Exception",
        "Traceback",
        ".scala:",
        ".java:",
        "scholarchain.services",
        "stack"
      )
        .foreach(m => assert(!r.body.contains(m), s"$label: '$m' in ${r.body}"))
    }
  }

  test("a request ID or trace parent that is not well formed is replaced, never echoed") {
    val hostile = "<script>alert(1)</script>"
    val r1 = Api.get(rig.base, "/v1/jobs/x", None, Map("X-Request-Id" -> hostile))
    assert(r1.header("X-Request-Id").exists(_ != hostile) && !r1.body.contains("script"))
    val r2 = Api.get(rig.base, "/v1/jobs/x", None, Map("X-Request-Id" -> ("a" * 65)))
    assert(r2.header("X-Request-Id").exists(_.length <= 64))
    val r3 = Api.get(
      rig.base,
      "/v1/jobs/x",
      None,
      Map("traceparent" -> ("00-" + "0" * 32 + "-00f067aa0ba902b7-01"))
    )
    assert(r3.header("X-Trace-Id").exists(t => t != "0" * 32 && t.matches("[0-9a-f]{32}")))
    val r4 = Api.send(
      rig.base,
      "GET",
      "/v1/jobs/x",
      Map("X-Request-Id" -> "first-id-0001"),
      extraHeaders = Seq("X-Request-Id" -> "second-id-0002")
    )
    assert(!r4.header("X-Request-Id").exists(Set("first-id-0001", "second-id-0002")))
    // control: a well-formed value is echoed
    val ok = Api.get(rig.base, "/v1/jobs/x", None, Map("X-Request-Id" -> "fine-id-0003"))
    assert(ok.header("X-Request-Id").contains("fine-id-0003"))
  }

  test("every response carries no-store and nosniff, and a success body has no error object") {
    val ok = produce("graph-node")
    assert(ok.header("Cache-Control").contains("no-store"))
    assert(ok.header("X-Content-Type-Options").contains("nosniff"))
    assert(ok.json.obj.get("error").isEmpty)
    failing().foreach { (label, r, _) =>
      assert(r.header("Cache-Control").contains("no-store"), label)
      assert(r.header("X-Content-Type-Options").contains("nosniff"), label)
    }
  }

  test("status headers: 401 challenges, 405 lists Allow, 503 carries Retry-After") {
    val un = Api.get(rig.base, "/v1/jobs/x", None)
    assert(un.status == 401 && un.header("WWW-Authenticate").exists(_.startsWith("Bearer")))
    val na = Api.send(
      rig.base,
      "PUT",
      "/v1/query",
      Map("Authorization" -> s"Bearer ${SvcKeys.Alice}")
    )
    assert(na.status == 405 && na.header("Allow").contains("POST"), na.toString)
    val down = produce("evidence-store-unavailable")
    assert(down.status == 503 && down.header("Retry-After").exists(_.toInt >= 1), down.toString)
  }
