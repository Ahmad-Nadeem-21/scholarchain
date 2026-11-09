package scholarchain.services

import java.io.{ByteArrayInputStream, InputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{Callable, CountDownLatch, Executors, Future, TimeUnit}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.auth.{HashedApiKeyVerifier, Permission}
import scholarchain.services.http.*
import scholarchain.services.ops.{AccessEntry, HealthzRoute, Metrics, Slf4jServiceLog}

/** The HTTP shell over a real listener on an ephemeral loopback port: IDs, the typed error model,
  * authentication, body bounds, overload, health versus readiness, metrics and logs.
  */
class ShellSpec extends AnyFunSuite:
  import TestKit.*

  private def withRig[A](rig: => Rig)(body: Rig => A): A =
    val r = rig
    try body(r)
    finally r.close()

  private def get(rig: Rig, path: String, headers: Map[String, String] = Map.empty) =
    Http.send(rig.base, "GET", path, headers)

  /** Every error body has the same four fields, and the IDs agree with the response headers. */
  private def assertTypedError(r: Reply, status: Int, code: String): ujson.Value =
    assert(r.status == status, r.body)
    val e = r.json("error")
    assert(e("code").str == code, r.body)
    assert(e("message").str.nonEmpty)
    assert(e("traceId").str == r.header("x-trace-id").get)
    assert(e("requestId").str == r.header("x-request-id").get)
    assert(e("traceId").str.matches("[0-9a-f]{32}"))
    assert(r.header("content-type").exists(_.startsWith("application/json")))
    e

  // ---------------------------------------------------------------- IDs on every response

  test("liveness answers 200 without credentials and every response carries both IDs") {
    withRig(new Rig()) { rig =>
      val r = get(rig, "/healthz")
      assert(r.status == 200 && r.json == ujson.Obj("status" -> "alive"))
      assert(r.header("x-request-id").exists(_.startsWith("req-")))
      val trace = r.header("x-trace-id").get
      assert(trace.matches("[0-9a-f]{32}"))
      assert(r.header("traceparent").exists(_.matches(s"00-$trace-[0-9a-f]{16}-00")))
      assert(r.header("cache-control").contains("no-store"))
      assert(r.header("x-content-type-options").contains("nosniff"))
    }
  }

  test("a well-formed X-Request-Id and traceparent are used, malformed ones are replaced") {
    withRig(new Rig()) { rig =>
      val trace = "4bf92f3577b34da6a3ce929d0e0e4736"
      val ok = get(
        rig,
        "/healthz",
        Map("X-Request-Id" -> "client-req-42", "traceparent" -> s"00-$trace-00f067aa0ba902b7-01")
      )
      assert(ok.header("x-request-id").contains("client-req-42"))
      assert(ok.header("x-trace-id").contains(trace))
      assert(ok.header("traceparent").exists(_.startsWith(s"00-$trace-")))
      assert(ok.header("traceparent").exists(_.endsWith("-01")))
      val bad = get(
        rig,
        "/healthz",
        Map("X-Request-Id" -> "not valid!", "traceparent" -> s"00-${"0" * 32}-00f067aa0ba902b7-01")
      )
      assert(bad.header("x-request-id").exists(_.startsWith("req-")))
      assert(bad.header("x-trace-id").exists(t => t.matches("[0-9a-f]{32}") && t != "0" * 32))
    }
  }

  test("routing errors are typed: unknown path, other API version, wrong method") {
    withRig(new Rig()) { rig =>
      assertTypedError(get(rig, "/nope"), 404, "NOT_FOUND")
      assertTypedError(get(rig, "/v2/query"), 404, "NOT_FOUND")
      assertTypedError(get(rig, "/v1/query/"), 404, "NOT_FOUND")
      val r = get(rig, "/v1/query")
      assertTypedError(r, 405, "METHOD_NOT_ALLOWED")
      assert(r.header("allow").contains("POST"))
      assertTypedError(Http.send(rig.base, "POST", "/healthz"), 405, "METHOD_NOT_ALLOWED")
    }
  }

  // ---------------------------------------------------------------- authentication

  test("a missing, malformed or wrong key is 401 with a Bearer challenge and a trace ID") {
    withRig(new Rig()) { rig =>
      val body = ujson.write(ujson.Obj("question" -> CommunityQuestion)).getBytes(UTF_8)
      def post(auth: Option[String]) =
        Http.send(
          rig.base,
          "POST",
          "/v1/query",
          Map("Content-Type" -> "application/json", "Idempotency-Key" -> "auth-key-0001") ++
            auth.map("Authorization" -> _),
          Some(body)
        )
      val cases = Vector(
        None,
        Some("Basic YWxpY2U6c2VjcmV0"),
        Some("Bearer"),
        Some("Bearer not-a-key"),
        Some(s"Bearer alice~${"x" * 40}"),
        Some(s"Bearer nobody~$QuerySecret")
      )
      val bodies = cases.map { a =>
        val r = post(a)
        assertTypedError(r, 401, "UNAUTHORIZED")
        assert(r.header("www-authenticate").exists(_.startsWith("Bearer")), a.toString)
        r.json("error")("message").str
      }
      // one message for every cause: a caller cannot tell a wrong key from an unknown one
      assert(bodies.distinct.size == 1)
      assert(rig.plannerLlm.calls.get == 0)
    }
  }

  test("a valid key without the permission is 403, and a store outage fails closed with 503") {
    withRig(new Rig()) { rig =>
      val body = ujson.write(ujson.Obj("question" -> CommunityQuestion)).getBytes(UTF_8)
      assertTypedError(Http.postRaw(rig, body, "perm-key-0001", ReadOnlyKey), 403, "FORBIDDEN")
      assertTypedError(
        get(rig, "/metrics", Map("Authorization" -> s"Bearer $QueryKey")),
        403,
        "FORBIDDEN"
      )
      rig.keyStore.fail = true
      val r = Http.postRaw(rig, body, "perm-key-0002", QueryKey)
      assertTypedError(r, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(!r.body.contains("secret store"))
      assert(rig.plannerLlm.calls.get == 0)
    }
  }

  test("health and readiness need no key and /metrics needs the metrics permission") {
    withRig(new Rig()) { rig =>
      assert(get(rig, "/healthz").status == 200 && get(rig, "/readyz").status == 200)
      assertTypedError(get(rig, "/metrics"), 401, "UNAUTHORIZED")
      assert(get(rig, "/metrics", Map("Authorization" -> s"Bearer $MetricsKey")).status == 200)
    }
  }

  // ---------------------------------------------------------------- request bodies

  test("invalid JSON is 400 INVALID_JSON with a trace ID, and nothing runs") {
    withRig(new Rig()) { rig =>
      val bodies = Vector(
        "{".getBytes(UTF_8),
        Array.emptyByteArray,
        """{"question":"a"} trailing""".getBytes(UTF_8),
        """{"question":"a","question":"b"}""".getBytes(UTF_8),
        Array(0xc3.toByte, 0x28.toByte)
      )
      bodies.zipWithIndex.foreach { (b, i) =>
        assertTypedError(Http.postRaw(rig, b, s"invalid-json-$i"), 400, "INVALID_JSON")
      }
      assert(rig.plannerLlm.calls.get == 0)
    }
  }

  test("validation failures are 400 VALIDATION_FAILED and echo nothing from the request") {
    withRig(new Rig()) { rig =>
      val canary = "CANARY-7c1d"
      val bad = Vector(
        """[]""",
        """{}""",
        """{"question":42}""",
        """{"question":"  "}""",
        s"""{"question":"a","$canary":true}""",
        """{"question":"a","mode":"later"}"""
      )
      bad.zipWithIndex.foreach { (b, i) =>
        val r = Http.postRaw(rig, b.getBytes(UTF_8), s"validation-$i")
        assertTypedError(r, 400, "VALIDATION_FAILED")
        assert(!r.body.contains(canary))
      }
      val tooLong =
        ujson.write(ujson.Obj("question" -> ("q" * (config().services.maxQuestionChars + 1))))
      assertTypedError(
        Http.postRaw(rig, tooLong.getBytes(UTF_8), "validation-long"),
        400,
        "VALIDATION_FAILED"
      )
    }
  }

  test("the Idempotency-Key header is required and well formed") {
    withRig(new Rig()) { rig =>
      def call(key: Option[String]) =
        Http.send(
          rig.base,
          "POST",
          "/v1/query",
          Map("Authorization" -> s"Bearer $QueryKey", "Content-Type" -> "application/json") ++
            key.map("Idempotency-Key" -> _),
          Some(ujson.write(ujson.Obj("question" -> CommunityQuestion)).getBytes(UTF_8))
        )
      Vector(None, Some(""), Some("has space"), Some("x" * 300), Some("a,b")).foreach { k =>
        assertTypedError(call(k), 400, "VALIDATION_FAILED")
      }
      assert(rig.plannerLlm.calls.get == 0)
    }
  }

  test("a body that is not application/json is 415") {
    withRig(new Rig()) { rig =>
      val body = ujson.write(ujson.Obj("question" -> CommunityQuestion)).getBytes(UTF_8)
      Vector(
        None,
        Some("text/plain"),
        Some("application/json; charset=utf-16"),
        Some("application/jsonx")
      )
        .foreach { ct =>
          val r = Http.send(
            rig.base,
            "POST",
            "/v1/query",
            Map("Authorization" -> s"Bearer $QueryKey", "Idempotency-Key" -> "media-key-0001") ++
              ct.map("Content-Type" -> _),
            Some(body)
          )
          assertTypedError(r, 415, "UNSUPPORTED_MEDIA_TYPE")
        }
      val ok = Http.postRaw(
        rig,
        body,
        "media-key-0002",
        extra = Map("Content-Type" -> "Application/JSON; charset=UTF-8")
      )
      assert(ok.status == 200, ok.body)
    }
  }

  test("an oversize body is 413, declared or streamed, and is never run") {
    val small = ServiceLimits(maxQuestionChars = 500, maxBodyBytes = 2048, sessionTtlSeconds = 3600)
    withRig(new Rig(limits = Some(small))) { rig =>
      val max = small.maxBodyBytes
      val big = ("""{"question":"""" + "a" * max + """"}""").getBytes(UTF_8)
      assert(big.length > max)
      assertTypedError(Http.postRaw(rig, big, "large-key-0001"), 413, "PAYLOAD_TOO_LARGE")
      // chunked: no Content-Length, so the limit is enforced while reading
      val streamed = Http.send(
        rig.base,
        "POST",
        "/v1/query",
        Map(
          "Authorization" -> s"Bearer $QueryKey",
          "Content-Type" -> "application/json",
          "Idempotency-Key" -> "large-key-0002"
        ),
        bodyStream = Some(() => new ByteArrayInputStream(big): InputStream)
      )
      assertTypedError(streamed, 413, "PAYLOAD_TOO_LARGE")
      assert(rig.plannerLlm.calls.get == 0)
    }
  }

  // ---------------------------------------------------------------- overload

  private final class BlockingRoute(entered: CountDownLatch, gate: CountDownLatch) extends Route:
    val method = "GET"
    val pattern = "/block"
    val auth: AuthRequirement = AuthRequirement.Public
    val started = new java.util.concurrent.atomic.AtomicInteger(0)
    def handle(ctx: RequestContext, req: ApiRequest): Either[ApiFailure, ApiResponse] =
      started.incrementAndGet()
      entered.countDown()
      gate.await()
      Right(ApiResponse.json(200, ujson.Obj("ok" -> true)))

  test("when the pool and its queue are full the next requests get 503 OVERLOADED with IDs") {
    val cfg = config(Map("SCHOLARCHAIN_SERVICES_MAX_CONCURRENT_REQUESTS" -> "1"))
    val entered = new CountDownLatch(1)
    val gate = new CountDownLatch(1)
    val server = new ApiServer(
      Vector(new HealthzRoute, new BlockingRoute(entered, gate)),
      new HashedApiKeyVerifier(new FakeKeyStore),
      cfg.services,
      ServiceLimits.of(cfg),
      ServiceClock.system,
      IdSource.secure,
      new Metrics(),
      new RecordingLog
    )
    val running = server.start("127.0.0.1", 0)
    val base = s"http://127.0.0.1:${running.port}"
    val pool = Executors.newFixedThreadPool(4)
    try
      def async(path: String): Future[Reply] =
        pool.submit(new Callable[Reply] { def call(): Reply = Http.send(base, "GET", path) })
      val blocked = async("/block")
      assert(entered.await(5, TimeUnit.SECONDS))
      // one worker is busy and the queue holds one request: of three more, two are refused at once
      val probes = Vector.fill(3)(async("/block"))
      val deadline = System.nanoTime() + 5_000_000_000L
      while probes.count(_.isDone) < 2 && System.nanoTime() < deadline do Thread.sleep(20)
      val earlyF = probes.filter(_.isDone)
      val early = earlyF.map(_.get())
      assert(early.size == 2, "two probes should have been refused while the worker is busy")
      early.foreach { r =>
        assertTypedError(r, 503, "OVERLOADED")
      }
      gate.countDown()
      assert(blocked.get(5, TimeUnit.SECONDS).status == 200)
      val late =
        probes.filterNot(p => earlyF.contains(p)).map(_.get(5, TimeUnit.SECONDS))
      late.foreach(r => assert(r.status == 200))
    finally
      gate.countDown()
      running.close()
      pool.shutdownNow()
  }

  test("liveness is answered while the pool and its queue are full, other routes are refused") {
    val cfg = config(Map("SCHOLARCHAIN_SERVICES_MAX_CONCURRENT_REQUESTS" -> "1"))
    val entered = new CountDownLatch(1)
    val gate = new CountDownLatch(1)
    val slotTaken = new CountDownLatch(1)
    val block = new BlockingRoute(entered, gate)
    val server = new ApiServer(
      Vector(new HealthzRoute, block),
      new HashedApiKeyVerifier(new FakeKeyStore),
      cfg.services,
      ServiceLimits.of(cfg),
      ServiceClock.system,
      IdSource.secure,
      new Metrics(),
      new RecordingLog,
      depth => if depth >= 1 then slotTaken.countDown()
    )
    val running = server.start("127.0.0.1", 0)
    val base = s"http://127.0.0.1:${running.port}"
    val pool = Executors.newFixedThreadPool(6)
    try
      def async(path: String): Future[Reply] =
        pool.submit(new Callable[Reply] { def call(): Reply = Http.send(base, "GET", path) })
      val blocked = async("/block")
      assert(entered.await(5, TimeUnit.SECONDS))
      val queued = async("/block") // fills the one queue slot
      // the server reports the queue depth when it accepts the request: no timing guess
      assert(slotTaken.await(5, TimeUnit.SECONDS), "the queued request never took the slot")
      // the pool is now full: another /block is refused at once ...
      assertTypedError(Http.send(base, "GET", "/block"), 503, "OVERLOADED")
      // ... and nothing extra started: only the first request runs, the second still waits
      assert(block.started.get == 1)
      // ... while liveness still answers 200, with IDs, on every probe of a burst
      val burst = Vector.fill(8)(async("/healthz")).map(_.get(5, TimeUnit.SECONDS))
      burst.foreach { r =>
        assert(r.status == 200 && r.json == ujson.Obj("status" -> "alive"), r.body)
        assert(r.header("x-request-id").nonEmpty && r.header("x-trace-id").nonEmpty)
      }
      // only GET /healthz is exempt
      assertTypedError(Http.send(base, "POST", "/healthz"), 503, "OVERLOADED")
      gate.countDown()
      assert(blocked.get(5, TimeUnit.SECONDS).status == 200)
      assert(queued.get(5, TimeUnit.SECONDS).status == 200)
    finally
      gate.countDown()
      running.close()
      pool.shutdownNow()
  }

  test("the access log writes status and durationMs as JSON numbers") {
    val line = Slf4jServiceLog.accessLine(
      AccessEntry("r1", "t1", "GET", "/healthz", 200, 7L, None, None)
    )
    assert(line("durationMs").isInstanceOf[ujson.Num] && line("durationMs").num == 7.0)
    assert(line("status").isInstanceOf[ujson.Num] && line("status").num == 200.0)
    assert(ujson.write(line).contains("\"durationMs\":7"))
  }

  // ---------------------------------------------------------------- health versus readiness

  test(
    "a healthy but not ready instance: liveness 200, readiness 503 with the mismatch code only"
  ) {
    withRig(new Rig(vectorModel = OtherEmbedModel)) { rig =>
      assert(get(rig, "/healthz").status == 200)
      val r = get(rig, "/readyz")
      assert(r.status == 503, r.body)
      val j = r.json
      assert(j("status").str == "not_ready")
      assert(j("notReadyCodes").arr.map(_.str).toVector == Vector("EMBEDDING_MODEL_MISMATCH"))
      assert(j.obj.keySet == Set("status", "notReadyCodes", "traceId", "requestId"))
      assert(j("traceId").str == r.header("x-trace-id").get)
      assert(j("requestId").str == r.header("x-request-id").get)
      // neither model fingerprint is in the response
      assert(!r.body.contains("test-embed"))
    }
  }

  test("an instance whose graph port never opened is not ready until it opens") {
    withRig(new Rig(graphOpens = false)) { rig =>
      assert(get(rig, "/healthz").status == 200)
      val r = get(rig, "/readyz")
      assert(r.status == 503)
      assert(r.json("notReadyCodes").arr.map(_.str).toVector == Vector("GRAPH_PORT_NOT_OPEN"))
      rig.graphUp = true
      rig.composition.openPorts()
      assert(get(rig, "/readyz").status == 200)
    }
  }

  test("ready is 200 with a body that says nothing else") {
    withRig(new Rig()) { rig =>
      val r = get(rig, "/readyz")
      assert(r.status == 200 && r.json == ujson.Obj("status" -> "ready"))
    }
  }

  test("health responses and headers hold nothing secret-like") {
    val secretLike = Vector(
      SecretArn,
      ReaderArn,
      NeptuneHost,
      QuerySecret,
      OtherSecret,
      MetricsSecret,
      "sc-test",
      "arn:",
      "secret",
      "password",
      "credential",
      "token",
      "bearer"
    )
    Vector(new Rig(), new Rig(vectorModel = OtherEmbedModel), new Rig(graphOpens = false)).foreach {
      rig =>
        try
          Vector("/healthz", "/readyz").foreach { p =>
            val r = get(rig, p)
            val all = (r.body +: r.headers.values.toVector).mkString("\n").toLowerCase
            secretLike.foreach(s => assert(!all.contains(s.toLowerCase), s"$p holds $s"))
          }
        finally rig.close()
    }
  }

  // ---------------------------------------------------------------- metrics and logs

  test("metrics are Prometheus text with counts by route and status and latency buckets") {
    withRig(new Rig()) { rig =>
      get(rig, "/healthz")
      get(rig, "/healthz")
      get(rig, "/nope")
      Http.postRaw(rig, "{".getBytes(UTF_8), "metrics-key-0001", QueryKey + "x") // unauthorized
      // the server observes after closing the response: re-scrape until the last
      // request (the 401) is counted, bounded by a timeout
      def scrape() = get(rig, "/metrics", Map("Authorization" -> s"Bearer $MetricsKey"))
      val deadline = System.nanoTime() + 5000L * 1000000L
      var r = scrape()
      while !r.body.contains("""status="401"} 1""") && System.nanoTime() < deadline do
        Thread.sleep(10)
        r = scrape()
      assert(r.status == 200)
      assert(r.header("content-type").exists(_.startsWith("text/plain")))
      val t = r.body
      assert(t.contains(
        """scholarchain_http_requests_total{route="/healthz",method="GET",status="200"} 2"""
      ))
      assert(t.contains(
        """scholarchain_http_requests_total{route="UNMATCHED",method="GET",status="404"} 1"""
      ))
      assert(t.contains(
        """scholarchain_http_requests_total{route="/v1/query",method="POST",status="401"} 1"""
      ))
      assert(
        t.contains("""scholarchain_http_request_duration_ms_bucket{route="/healthz",le="+Inf"} 2""")
      )
      assert(t.contains("""scholarchain_http_rejections_total{reason="unauthorized"} 1"""))
      // labels come from the route table, never from the request path
      assert(!t.contains("nope"))
      assert(!t.contains(MetricsSecret) && !t.contains(QuerySecret))
    }
  }

  test("logs hold IDs and numbers, and no secret, header, question or key") {
    withRig(new Rig()) { rig =>
      val ok = Http.post(rig, CommunityQuestion, "log-key-secret-0001")
      assert(ok.status == 200, ok.body)
      Http.post(rig, CommunityQuestion, "log-key-secret-0002", auth = s"alice~${"z" * 40}")
      // the server records after it has closed the response: wait for both entries
      val snap = rig.log.awaitEntries(es =>
        es.exists(e => e.keyId.contains("alice") && e.status == 200) &&
          es.exists(e => e.status == 401 && e.errorCode.contains("UNAUTHORIZED"))
      )
      val text = rig.log.text
      assert(text.nonEmpty)
      Vector(
        QuerySecret,
        "z" * 40,
        "Bearer",
        "Authorization",
        CommunityQuestion,
        "Alda Quorvane",
        "log-key-secret-0001"
      ).foreach(s => assert(!text.contains(s), s))
      assert(snap.exists(e => e.keyId.contains("alice") && e.status == 200))
      assert(snap.exists(e => e.status == 401 && e.errorCode.contains("UNAUTHORIZED")))
      assert(rig.log.entriesSnapshot.forall(e =>
        e.requestId.nonEmpty && e.traceId.matches("[0-9a-f]{32}")
      ))
    }
  }

  test("a permission set is part of the key, not of the request") {
    assert(Permission.parse("query").contains(Permission.Query))
    assert(Permission.parse("admin").isEmpty)
  }
