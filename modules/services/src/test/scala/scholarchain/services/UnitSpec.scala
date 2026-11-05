package scholarchain.services

import java.nio.charset.StandardCharsets.UTF_8

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.ConfigError
import scholarchain.services.auth.*
import scholarchain.services.http.{ApiError, Route, RequestIds}
import scholarchain.services.ops.Metrics
import scholarchain.services.query.{QueryInput, QueryJson, QueryMode}

/** Units that need no server: the pieces the HTTP shell and the routes are made of. */
class UnitSpec extends AnyFunSuite:
  import TestKit.*

  private val limits =
    ServiceLimits(maxQuestionChars = 50, maxBodyBytes = 400, sessionTtlSeconds = 60)

  // ---------------------------------------------------------------- route matching

  test("route patterns match whole segments and bind {name} segments") {
    assert(Route.matchPath("/v1/query", "/v1/query").contains(Map.empty))
    assert(Route.matchPath("/v1/jobs/{jobId}", "/v1/jobs/abc").contains(Map("jobId" -> "abc")))
    assert(Route.matchPath("/v1/jobs/{jobId}", "/v1/jobs/").isEmpty)
    assert(Route.matchPath("/v1/jobs/{jobId}", "/v1/jobs/a/b").isEmpty)
    assert(Route.matchPath("/v1/query", "/v2/query").isEmpty)
    assert(Route.matchPath("/v1/query", "/v1/query/").isEmpty)
  }

  // ---------------------------------------------------------------- request and trace IDs

  test("a request ID is taken only when it is one well-formed value") {
    val ids = IdSource.secure
    assert(RequestIds.requestId(List("client-req.42"), ids) == "client-req.42")
    Vector("bad id", "-leading", "a" * 65, "", "x\ny").foreach { bad =>
      assert(RequestIds.requestId(List(bad), ids).startsWith("req-"), bad)
    }
    assert(RequestIds.requestId(List("one-a", "two-b"), ids).startsWith("req-"))
    assert(RequestIds.requestId(Nil, ids).startsWith("req-"))
  }

  test("a trace ID is taken only from a well-formed, non-zero W3C traceparent") {
    val ids = IdSource.secure
    val trace = "4bf92f3577b34da6a3ce929d0e0e4736"
    val good = s"00-$trace-00f067aa0ba902b7-01"
    assert(RequestIds.trace(List(good), ids) == (trace, "01"))
    Vector(
      "garbage",
      s"01-$trace-00f067aa0ba902b7-01",
      s"00-${"0" * 32}-00f067aa0ba902b7-01",
      s"00-$trace-${"0" * 16}-01",
      s"00-${trace.toUpperCase}-00f067aa0ba902b7-01",
      s"00-$trace-00f067aa0ba902b7"
    ).foreach { bad =>
      val (t, flags) = RequestIds.trace(List(bad), ids)
      assert(t.matches("[0-9a-f]{32}") && t != trace && flags == "00", bad)
    }
    assert(RequestIds.trace(List(good, good), ids)._1 != trace)
  }

  // ---------------------------------------------------------------- authentication

  test("a bearer header is exactly `Bearer <token>` with a bounded printable token") {
    assert(ApiKeys.bearerOf("Bearer abc") == Right("abc"))
    assert(ApiKeys.bearerOf("bearer abc") == Right("abc"))
    assert(ApiKeys.bearerOf(null) == Left(AuthFailure.Missing))
    Vector("Basic abc", "Bearer", "Bearer ", "Bearer a b", "Bearer a\tb", "Bearer " + "a" * 300)
      .foreach(h => assert(ApiKeys.bearerOf(h) == Left(AuthFailure.Malformed), h))
  }

  test("the verifier accepts the right key and refuses everything else, failing closed") {
    val store = new FakeKeyStore
    val v = new HashedApiKeyVerifier(store)
    val ok = v.verify(QueryKey)
    assert(ok.exists(a => a.principal.keyId == "alice" && a.permissions.contains(Permission.Query)))
    assert(v.verify(s"alice~${"x" * 40}") == Left(AuthFailure.WrongSecret))
    assert(v.verify(s"nobody~$QuerySecret") == Left(AuthFailure.Unknown))
    Vector(
      "",
      "alice",
      "alice~",
      "~secret",
      "alice~short",
      s"alice~$QuerySecret~x",
      s"al ice~$QuerySecret"
    )
      .foreach(t => assert(v.verify(t) == Left(AuthFailure.Malformed), t))
    store.fail = true
    assert(v.verify(QueryKey) == Left(AuthFailure.Unavailable))
    // an empty store authenticates nobody
    val empty = new HashedApiKeyVerifier(() => Right(Vector.empty))
    assert(empty.verify(QueryKey) == Left(AuthFailure.Unknown))
  }

  test("the principal is the verified key ID, in the format storage accepts") {
    assert(Principal.of("alice").exists(_.keyId == "alice"))
    assert(
      Principal.of("bad key").isEmpty && Principal.of("").isEmpty && Principal.of(null).isEmpty
    )
    assert(StoredApiKey.of("alice", "zz", Set(Permission.Query)).isLeft)
    assert(StoredApiKey.of("alice", ApiKeys.sha256Hex("s"), Set.empty).isLeft)
  }

  // ---------------------------------------------------------------- request validation

  private def parse(json: String) = QueryInput.parse(json.getBytes(UTF_8), limits)

  test("a request is strict JSON with a question and the allowed fields only") {
    assert(parse("""{"question":"Who?"}""") == Right(QueryInput("Who?", QueryMode.Sync)))
    assert(parse("""{"question":"Who?","mode":"sync"}""").isRight)
    assert(parse("""{"question":"Who?","mode":"async"}""") == Right(QueryInput(
      "Who?",
      QueryMode.Async
    )))
    Vector("", "{", """{"question":"a"} x""", """{"question":"a","question":"b"}""", "﻿{}")
      .foreach(b => assert(parse(b).left.exists(_.error == ApiError.InvalidJson), b))
    assert(QueryInput.parse(Array(0xc3.toByte, 0x28.toByte), limits).left.exists(
      _.error == ApiError.InvalidJson
    ))
    Vector(
      "[]",
      "{}",
      """{"question":1}""",
      """{"question":"   "}""",
      """{"question":"a","extra":1}""",
      """{"question":"a","mode":"later"}""",
      """{"question":"a","mode":1}""",
      s"""{"question":"${"x" * 51}"}""",
      "{\"question\":\"a\\u0000b\"}"
    ).foreach(b => assert(parse(b).left.exists(_.error == ApiError.ValidationFailed), b))
  }

  test("validation messages never echo request content") {
    val canary = "CANARY-9f3a"
    val m = parse(s"""{"question":"a","$canary":1}""").left.toOption.get.message
    assert(!m.contains(canary))
  }

  test("the request digest is over the canonical body: key order and defaults do not matter") {
    val a = parse("""{"question":"Who?"}""").toOption.get
    val b = parse("""{"mode":"sync","question":"Who?"}""").toOption.get
    val c = parse("""{"question":"Whom?"}""").toOption.get
    assert(a.digest == b.digest && a.digest != c.digest)
    assert(a.digest.matches("sha256:[0-9a-f]{64}"))
  }

  test("limitations are the summary lines that state a limit") {
    val s = "Result line.\nLimitation: a.\nNot answered: b.\nUncertainty: c.\nOther."
    assert(QueryJson.limitations(s) == Vector(
      "Limitation: a.",
      "Not answered: b.",
      "Uncertainty: c."
    ))
  }

  // ---------------------------------------------------------------- metrics

  test("metrics render counts by route and status, latency buckets and rejections") {
    val m = new Metrics()
    m.observe("/v1/query", "POST", 200, 7)
    m.observe("/v1/query", "POST", 200, 7000)
    m.observe("/v1/query", "POST", 401, 1)
    m.reject("unauthorized")
    val text = m.render()
    assert(text.contains(
      """scholarchain_http_requests_total{route="/v1/query",method="POST",status="200"} 2"""
    ))
    assert(text.contains(
      """scholarchain_http_requests_total{route="/v1/query",method="POST",status="401"} 1"""
    ))
    assert(
      text.contains("""scholarchain_http_request_duration_ms_bucket{route="/v1/query",le="5"} 1""")
    )
    assert(
      text.contains("""scholarchain_http_request_duration_ms_bucket{route="/v1/query",le="10"} 2""")
    )
    assert(text.contains(
      """scholarchain_http_request_duration_ms_bucket{route="/v1/query",le="+Inf"} 3"""
    ))
    assert(text.contains("""scholarchain_http_request_duration_ms_count{route="/v1/query"} 3"""))
    assert(text.contains("""scholarchain_http_request_duration_ms_sum{route="/v1/query"} 7008"""))
    assert(text.contains("""scholarchain_http_rejections_total{reason="unauthorized"} 1"""))
  }

  // ---------------------------------------------------------------- the entry point

  test("Main.run maps a result with no ServicesConfig to its exit code (start-up is Main.launch)") {
    assert(Main.run(Left(Vector(ConfigError("services.http_port", "bad")))) == Main.ExitConfig)
    assert(Main.run(Right(())) == Main.ExitNoAdapters)
  }

  test("the services limits are read from the services keys, not derived or literal") {
    val l = ServiceLimits.of(config())
    val s = config().services
    assert(l.maxQuestionChars == s.maxQuestionChars && l.maxQuestionChars == 4000)
    assert(l.maxBodyBytes == s.maxRequestBodyBytes && l.maxBodyBytes >= l.maxQuestionChars * 6)
    assert(l.sessionTtlSeconds == s.sessionRetentionSeconds.toLong && l.sessionTtlSeconds == 86400L)
    val tuned = ServiceLimits.of(
      config(
        Map(
          "SCHOLARCHAIN_SERVICES_MAX_QUESTION_CHARS" -> "100",
          "SCHOLARCHAIN_SERVICES_SESSION_RETENTION_SECONDS" -> "120"
        )
      )
    )
    assert(tuned.maxQuestionChars == 100 && tuned.sessionTtlSeconds == 120L)
  }
