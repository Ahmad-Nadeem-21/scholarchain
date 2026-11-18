package scholarchain.services

import java.nio.charset.StandardCharsets.UTF_8

import org.scalatest.funsuite.AnyFunSuite

/** The retrieval-evaluation route (experiment E): off by default, authenticated like `/v1/query`,
  * read-only, bounded, typed errors. FIXTURE data only.
  */
class EvaluationSpec extends AnyFunSuite with SpecSupport:
  import TestKit.*

  private val Path = "/v1/evaluation/retrieval"

  private def scripted: ujson.Value = ujson.read(
    ujson.write(
      ujson.read(
        TestKit.plan(
          Seq("COMMUNITY_COMPARISON", "SEMANTIC_EXPLANATION"),
          Seq("Alda Quorvane", "Sered Vask"),
          Seq((2015, 2019))
        )
      )
    )
  )

  private def body(
      modes: Seq[String] = Seq("GRAPH_ONLY"),
      k: ujson.Value = ujson.Num(5),
      plan: Option[ujson.Value] = None,
      question: String = CommunityQuestion
  ): ujson.Obj =
    val o = ujson.Obj(
      "question" -> question,
      "modes" -> ujson.Arr.from(modes.map(ujson.Str(_))),
      "k" -> k
    )
    plan.foreach(p => o("plan") = p)
    o

  private def post(
      rig: Rig,
      b: ujson.Value,
      auth: Option[String] = Some(QueryKey),
      path: String = Path
  ): Reply =
    Http.send(
      rig.base,
      "POST",
      path,
      Map("Content-Type" -> "application/json") ++ auth.map(a => "Authorization" -> s"Bearer $a"),
      Some(ujson.write(b).getBytes(UTF_8))
    )

  private def enabled(
      env: Map[String, String] = Map.empty,
      clock: ServiceClock = ServiceClock.system,
      plannerReplyFn: scholarchain.core.modelcall.LlmRequest => String = TestKit.plannerReply,
      limits: Option[ServiceLimits] = None
  ) = new Rig(
    env = env,
    evaluation = true,
    vectorHits = true,
    clock = clock,
    plannerReplyFn = plannerReplyFn,
    limits = limits
  )

  // ---------------------------------------------------------------- switch

  test("disabled by default: the route is not registered, so it is 404 like any unknown path") {
    withRig(new Rig()) { rig =>
      val r = post(rig, body())
      val e = assertTypedError(r, 404, "NOT_FOUND")
      val unknown = post(rig, body(), path = "/v1/evaluation/nothing")
      assert(unknown.status == 404)
      assert(unknown.json("error")("message") == e("message"))
      // not even a method hint: the path is unknown
      assert(post(rig, body(), auth = None).status == 404)
      assert(Http.send(rig.base, "GET", Path).status == 404)
      assert(rig.plannerLlm.calls.get == 0)
      assert(!rig.composition.routes.exists(_.pattern == Path))
    }
  }

  test("the route follows the configuration flag, and only the flag") {
    assert(!TestKit.config().services.evaluationEnabled)
    withRig(new Rig()) { rig =>
      assert(!rig.config.services.evaluationEnabled)
      assert(!rig.composition.routes.exists(_.pattern == Path))
    }
    withRig(
      new Rig(env = Map("SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED" -> "false"), evaluation = false)
    ) { rig =>
      assert(post(rig, body()).status == 404)
    }
    withRig(enabled()) { rig =>
      assert(rig.config.services.evaluationEnabled)
      assert(rig.composition.routes.exists(_.pattern == Path))
    }
  }

  // ---------------------------------------------------------------- authentication

  test("enabled: no key, a wrong key and a key without the query permission are refused") {
    withRig(enabled()) { rig =>
      val none = post(rig, body(), auth = None)
      assertTypedError(none, 401, "UNAUTHORIZED")
      assert(none.header("www-authenticate").exists(_.startsWith("Bearer")))
      assertTypedError(post(rig, body(), auth = Some(s"alice~${"x" * 40}")), 401, "UNAUTHORIZED")
      assertTypedError(post(rig, body(), auth = Some(ReadOnlyKey)), 403, "FORBIDDEN")
      assert(rig.plannerLlm.calls.get == 0, "nothing ran for an unauthenticated request")
    }
  }

  // ---------------------------------------------------------------- happy paths

  test("GRAPH_ONLY on the planner's plan: graph evidence, ranks, provenance, no question echo") {
    withRig(enabled()) { rig =>
      val r = post(rig, body(k = ujson.Num(3)))
      assert(r.status == 200, r.body)
      assert(r.header("x-request-id").isDefined && r.header("x-trace-id").isDefined)
      val res = r.json("results").arr
      assert(r.json("schemaVersion").str == "retrieval-evaluation-response-v1" && res.size == 1)
      val g = res.head
      assert(g("mode").str == "GRAPH_ONLY" && g("k").num == 3 && g("planOrigin").str == "PLANNER")
      assert(g("planHash").str.nonEmpty && g("graphRunId").str == RunId)
      assert(g("snapshot").str == Snapshot && g("vectorRunId") == ujson.Null)
      assert(g("resolvedResearcherIds").arr.map(_.str) == Vector(rid(1), rid(2)))
      assert(g("evidence").arr.nonEmpty && g("evidence").arr.size <= 3)
      assert(g("evidence").arr.map(_("rank").num.toInt) == (1 to g("evidence").arr.size))
      assert(g("evidence").arr.forall(_("side").str == "GRAPH"))
      assert(g("summaries")("items").arr.isEmpty && g("semantic")("servedCalls").num == 0)
      assert(g("operations").arr.map(_("operation").str) == Vector("COMMUNITY_COMPARISON"))
      assert(g("operations").arr.head("status").str == "EVIDENCED")
      // the response does not repeat the question, and holds no key, ARN or role text
      assert(!r.body.contains("Alda Quorvane") && !r.body.contains("communities"))
      Vector(QuerySecret, SecretArn, ReaderArn, NeptuneHost, "Bearer").foreach(s =>
        assert(!r.body.contains(s), s)
      )
      assert(rig.plannerLlm.calls.get == 1)
    }
  }

  test("a scripted plan: all three modes in one call, no planner call, tiers kept apart") {
    withRig(enabled()) { rig =>
      val r = post(
        rig,
        body(Seq("GRAPH_ONLY", "VECTOR_ONLY", "FUSED"), k = ujson.Num(40), plan = Some(scripted))
      )
      assert(r.status == 200, r.body)
      assert(rig.plannerLlm.calls.get == 0, "a scripted plan makes no planner call")
      val res = r.json("results").arr
      assert(res.map(_("mode").str) == Vector("GRAPH_ONLY", "VECTOR_ONLY", "FUSED"))
      assert(res.forall(_("planOrigin").str == "SCRIPTED"))
      assert(res.map(_("planHash").str).distinct.size == 1, "one plan for the whole call")
      val Vector(g, v, f) = res.toVector
      assert(g("evidence").arr.forall(_("side").str == "GRAPH"))
      assert(g("summaries")("items").arr.isEmpty)
      assert(v("evidence").arr.nonEmpty, v.toString)
      assert(v("evidence").arr.forall(e => e("side").str == "SEMANTIC" && e("score") != ujson.Null))
      assert(v("summaries")("items").arr.nonEmpty)
      val first = v("summaries")("items").arr.head
      assert(first("rank").num == 1 && first("id").str.startsWith("chk:v1:"))
      assert(first("kind").str == "SUMMARY_ID" && first("scoreKind").str == "vector-distance")
      assert(v("vectorRunId").str == RunId && v("metricVersions").arr.isEmpty)
      // fused: graph evidence first, then the semantic context
      val sides = f("evidence").arr.map(_("side").str)
      assert(sides.contains("GRAPH") && sides.contains("SEMANTIC"))
      assert(sides == sides.sortBy(s => if s == "GRAPH" then 0 else 1))
    }
  }

  test("a repeat gives the same identifier lists and needs no Idempotency-Key") {
    withRig(enabled()) { rig =>
      val b = body(Seq("FUSED"), plan = Some(scripted))
      val one = post(rig, b).json("results")(0)
      val two = post(rig, b).json("results")(0)
      assert(one("summaries") == two("summaries") && one("researchers") == two("researchers"))
      assert(one("planHash") == two("planHash"))
    }
  }

  test("nothing is written: no session, bundle, audit or idempotency record") {
    withRig(enabled()) { rig =>
      val r = post(rig, body(Seq("GRAPH_ONLY", "FUSED"), plan = Some(scripted)))
      assert(r.status == 200, r.body)
      assert(rig.faultyDynamo.calls("put") == 0 && rig.faultyDynamo.calls("update") == 0)
      assert(rig.faultyObjects.calls("putIfAbsent") == 0)
      assert(rig.synthLlm.calls.get == 0, "no synthesis model is called")
    }
  }

  // ---------------------------------------------------------------- invalid requests

  test("invalid requests are 400 with a typed error and no content echo") {
    withRig(enabled()) { rig =>
      def bad(b: ujson.Value): Unit =
        val e = assertTypedError(post(rig, b), 400, "VALIDATION_FAILED")
        assert(!e("message").str.contains("Alda"), e.toString)
      Vector(
        body(k = ujson.Num(0)),
        body(k = ujson.Num(101)),
        body(k = ujson.Num(2.5)),
        body(k = ujson.Str("5")),
        body(k = ujson.Num(-1)),
        body(modes = Seq.empty),
        body(modes = Seq("GRAPH_ONLY", "GRAPH_ONLY")),
        body(modes = Seq("graph_only")),
        body(modes = Seq("BEST")),
        body(modes = Seq("GRAPH_ONLY", "VECTOR_ONLY", "FUSED", "FUSED")),
        body(plan = Some(ujson.Arr())),
        body(plan = Some(ujson.Str("{}"))),
        body(question = "   "),
        body(question = "x" * (rig.config.services.maxQuestionChars + 1)),
        ujson.Obj("modes" -> ujson.Arr("FUSED"), "k" -> 5),
        ujson.Obj("question" -> "q", "modes" -> ujson.Arr("FUSED")),
        ujson.Obj("question" -> "q", "k" -> 5),
        body() match
          case o =>
            o("cypher") = "MATCH (n) RETURN n"
            o
        ,
        ujson.Arr()
      ).foreach(bad)
    }
  }

  test("a scripted plan the planner schema refuses is 400, never repaired") {
    withRig(enabled()) { rig =>
      val withExtra = ujson.read(ujson.write(scripted))
      withExtra("cypher") = "MATCH (n) RETURN n"
      val e = assertTypedError(
        post(rig, body(plan = Some(withExtra))),
        400,
        "VALIDATION_FAILED"
      )
      assert(
        e("message").str.contains("EVAL_PLAN_REJECTED") || e("message").str.contains("refused")
      )
      assert(!e("message").str.contains("MATCH"))
      val outside = ujson.read(
        TestKit.plan(Seq("DROP_EVERYTHING"), Seq("Alda Quorvane"), Seq((2015, 2019)))
      )
      assertTypedError(post(rig, body(plan = Some(outside))), 400, "VALIDATION_FAILED")
      // a name that is not in the question is not grounded
      val ungrounded = ujson.read(
        TestKit.plan(Seq("COMMUNITY_COMPARISON"), Seq("Nobody Mentioned"), Seq((2015, 2019)))
      )
      assertTypedError(post(rig, body(plan = Some(ungrounded))), 400, "VALIDATION_FAILED")
      assert(rig.plannerLlm.calls.get == 0)
    }
  }

  test("invalid JSON, a wrong content type and an oversized body are refused at the shell") {
    withRig(enabled(limits = Some(ServiceLimits(500, 2048, 3600)))) { rig =>
      val headers =
        Map("Authorization" -> s"Bearer $QueryKey", "Content-Type" -> "application/json")
      val bad = Http.send(rig.base, "POST", Path, headers, Some("{not json".getBytes(UTF_8)))
      assertTypedError(bad, 400, "INVALID_JSON")
      val dup = Http.send(
        rig.base,
        "POST",
        Path,
        headers,
        Some("""{"question":"a","question":"b","modes":["FUSED"],"k":1}""".getBytes(UTF_8))
      )
      assertTypedError(dup, 400, "INVALID_JSON")
      val text = Http.send(
        rig.base,
        "POST",
        Path,
        Map("Authorization" -> s"Bearer $QueryKey", "Content-Type" -> "text/plain"),
        Some("{}".getBytes(UTF_8))
      )
      assertTypedError(text, 415, "UNSUPPORTED_MEDIA_TYPE")
      val big = Http.send(rig.base, "POST", Path, headers, Some(Array.fill(5000)('a'.toByte)))
      assertTypedError(big, 413, "PAYLOAD_TOO_LARGE")
    }
  }

  // ---------------------------------------------------------------- failures

  test("graph outage is 503 DOWNSTREAM_UNAVAILABLE with Retry-After and a trace ID") {
    withRig(enabled()) { rig =>
      rig.faultyGraph.failAll = true
      val r = post(rig, body(plan = Some(scripted)))
      val e = assertTypedError(r, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(r.header("retry-after").isDefined)
      assert(!r.body.contains("secret-downstream-detail"))
      assert(e("traceId").str.length == 32)
    }
  }

  test("the planner model failing is 502 UPSTREAM_FAILED, with no model text") {
    withRig(enabled()) { rig =>
      rig.plannerLlm.fail = true
      val r = post(rig, body())
      val e = assertTypedError(r, 502, "UPSTREAM_FAILED")
      assert(!r.body.contains("not available") && !e("message").str.contains("Alda"))
      // a scripted plan needs no planner, so the same outage does not touch it
      assert(post(rig, body(plan = Some(scripted))).status == 200)
    }
  }

  test("an evaluation that outlasts its deadline is 504 TIMEOUT") {
    val clock = new ManualClock()
    val env = Map(
      "SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS" -> "300",
      "SCHOLARCHAIN_SERVICES_SYNC_WAIT_MS" -> "100",
      "SCHOLARCHAIN_SERVICES_REQUEST_TIMEOUT_MS" -> "60000"
    )
    // the evaluation deadline is 3 modes x 4 stages x 300 ms = 3.6 s; the planner "takes" 10 s on
    // the services clock, which is still inside the 60 s request deadline
    val slow = (req: scholarchain.core.modelcall.LlmRequest) =>
      clock.advance(10000L)
      TestKit.plannerReply(req)
    withRig(enabled(env = env, clock = clock, plannerReplyFn = slow)) { rig =>
      val r = post(rig, body())
      assertTypedError(r, 504, "TIMEOUT")
    }
  }

  // ---------------------------------------------------------------- the rest of the API

  test("the query route is unchanged by the evaluation route") {
    withRig(enabled()) { rig =>
      val r = Http.post(rig, CommunityQuestion, "eval-coexist-1")
      assert(r.status == 200, r.body)
      assert(r.json("status").str == "ANSWERED")
      assert(!allKeys(r.json).contains("results"))
    }
  }
