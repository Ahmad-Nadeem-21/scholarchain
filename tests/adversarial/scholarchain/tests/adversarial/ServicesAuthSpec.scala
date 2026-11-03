package scholarchain.tests.adversarial

import java.nio.charset.StandardCharsets.UTF_8

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.dynamodb.QuerySessions
import scholarchain.tests.support.*

/** T1, item 2 (authentication and authorization), attacked through the live HTTP listener.
  *
  * Non-vacuity: a request that differs from each attack only in the attacked property succeeds (the
  * `control` calls), and the "no secret-like content" scan is shown to flag a planted body.
  */
class ServicesAuthSpec extends AnyFunSuite with BeforeAndAfterAll:
  private val rig = new ServicesRig()
  private val mismatched = new ServicesRig(vectorModel = Some(ServicesRig.OtherEmbedModel))

  override def afterAll(): Unit =
    rig.close()
    mismatched.close()
    LogCapture.assertClean()

  private val FixedHeaders = Map(
    "X-Request-Id" -> "auth-req-0001",
    "traceparent" -> "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
  )

  /** A path every Alice route check can use (a well-formed but unknown job). */
  private lazy val someJob: String =
    "/v1/jobs/" + QuerySessions.sessionIdFor("alice", "auth-probe-key-0001").toOption.get

  private def withAuth(value: String, path: String = someJob): Reply =
    Api.send(rig.base, "GET", path, Map("Authorization" -> value) ++ FixedHeaders)

  private def assertUnauthorized(label: String, r: Reply): Unit =
    assert(r.status == 401, s"$label: ${r.status} ${r.body}")
    assert(r.errorCode == "UNAUTHORIZED", label)
    assert(r.header("WWW-Authenticate").exists(_.startsWith("Bearer")), label)

  test("control: a valid token reaches the route (unknown job is 404, not 401)") {
    val r = withAuth(s"Bearer ${SvcKeys.Alice}")
    assert(r.status == 404 && r.errorCode == "NOT_FOUND", r.body)
  }

  test("a missing Authorization header is 401 on every protected route and no port is called") {
    val before = rig.faultyDynamo.totalCalls + rig.faultyObjects.totalCalls
    val graphBefore = rig.graphQueries.size
    val routes = Vector(
      ("GET", someJob),
      ("GET", someJob + "/result"),
      ("GET", "/v1/evidence/ev:v1:" + "0" * 32),
      ("GET", s"/v1/graph/nodes/${Phase9Graph.id("alice")}"),
      ("GET", s"/v1/graph/nodes/${Phase9Graph.id("alice")}/neighbors?window=2020-2021"),
      ("GET", "/v1/explain/qi:v1:" + "0" * 32),
      ("GET", "/metrics"),
      ("POST", "/v1/query")
    )
    routes.foreach { (m, p) =>
      val r = Api.send(
        rig.base,
        m,
        p,
        FixedHeaders ++ Map("Content-Type" -> "application/json"),
        Some("{}".getBytes(UTF_8))
      )
      assertUnauthorized(s"$m $p", r)
    }
    assert(rig.faultyDynamo.totalCalls + rig.faultyObjects.totalCalls == before)
    assert(rig.graphQueries.size == graphBefore)
  }

  test("wrong schemes, empty and malformed bearer values are 401 with the same body") {
    val bad = Vector(
      "Basic YWxpY2U6cGFzc3dvcmQ=",
      s"Token ${SvcKeys.Alice}",
      s"Bearer${SvcKeys.Alice}",
      "Bearer",
      "Bearer ",
      s"Bearer  ${SvcKeys.Alice}",
      s"Bearer ${SvcKeys.Alice} extra",
      s"Bearer alice~aaaaaaaaaaaaaaaa\taaaaaaaaaaaaaaaaaaaaaaaa",
      s"Bearer ${SvcKeys.Alice.replace("~", "")}",
      "Bearer alice~",
      "Bearer ~" + "a" * 40,
      "Bearer alice~short",
      s"Bearer ${SvcKeys.Alice}xé",
      SvcKeys.Alice
    )
    val bodies = bad.map { v =>
      val r = withAuth(v)
      assertUnauthorized(v, r)
      r.body
    }
    assert(
      bodies.distinct.size == 1,
      s"the 401 body must not tell the cases apart: ${bodies.distinct}"
    )
  }

  test("the scheme name is case-insensitive (control for the scheme checks)") {
    val r = withAuth(s"bearer ${SvcKeys.Alice}")
    assert(r.status == 404, r.toString)
  }

  test("two Authorization headers are refused even when both hold valid keys") {
    val r = Api.send(
      rig.base,
      "GET",
      someJob,
      Map("Authorization" -> s"Bearer ${SvcKeys.Alice}") ++ FixedHeaders,
      extraHeaders = Seq("Authorization" -> s"Bearer ${SvcKeys.Carol}")
    )
    assertUnauthorized("two valid", r)
    // control: either one alone is accepted
    assert(withAuth(s"Bearer ${SvcKeys.Carol}").status == 404)
  }

  test("an oversize token is refused cleanly and is never echoed") {
    Vector(257, 300, 4000, 7000).foreach { n =>
      val token = "alice~" + "A" * (n - 6)
      val r = withAuth(s"Bearer $token")
      assertUnauthorized(s"len $n", r)
      assert(!r.body.contains(token.take(60)))
    }
  }

  test("a wrong secret and every unknown or look-alike key ID give the byte-identical 401") {
    val wrongSecret = withAuth("Bearer alice~" + "z" * 40)
    val unknown = Vector(
      "bob2",
      "alice2",
      "Alice",
      "ALICE",
      "alic",
      "alice.",
      "alice-",
      "alice:",
      "aliceXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX"
    ).map(id => id -> withAuth(s"Bearer $id~${SvcKeys.AliceSecret}"))
    assertUnauthorized("wrong secret", wrongSecret)
    unknown.foreach { (id, r) =>
      assertUnauthorized(id, r)
      assert(r.body == wrongSecret.body, s"$id: ${r.body} vs ${wrongSecret.body}")
      assert(r.header("WWW-Authenticate") == wrongSecret.header("WWW-Authenticate"), id)
    }
    // a key ID of one principal with the secret of another is also just a wrong secret
    val swapped = withAuth(s"Bearer alice~${SvcKeys.BobSecret}")
    assert(swapped.body == wrongSecret.body)
    // control: the right secret with the right ID passes
    assert(withAuth(s"Bearer alice~${SvcKeys.AliceSecret}").status == 404)
  }

  test("a valid key without the permission is 403 on each route, and the holder is not") {
    val job = someJob
    val ev = "/v1/evidence/ev:v1:" + "0" * 32
    val node = s"/v1/graph/nodes/${Phase9Graph.id("alice")}"
    val nbrs = node + "/neighbors?window=2020-2021"
    val explain = "/v1/explain/qi:v1:" + "0" * 32 // explain takes the incarnation query ID
    // (method, path, needed permission, key lacking it, key holding it)
    val matrix = Vector(
      ("POST", "/v1/query", "query", SvcKeys.Reader, SvcKeys.Bob),
      ("POST", "/v1/query", "query", SvcKeys.Scrape, SvcKeys.Bob),
      ("GET", job, "query", SvcKeys.Reader, SvcKeys.Bob),
      ("GET", job + "/result", "query", SvcKeys.Scrape, SvcKeys.Bob),
      ("GET", ev, "read", SvcKeys.Bob, SvcKeys.Reader),
      ("GET", ev, "read", SvcKeys.Scrape, SvcKeys.Reader),
      ("GET", node, "read", SvcKeys.Bob, SvcKeys.Reader),
      ("GET", nbrs, "read", SvcKeys.Scrape, SvcKeys.Reader),
      ("GET", explain, "audit", SvcKeys.Bob, SvcKeys.Alice),
      ("GET", explain, "audit", SvcKeys.Reader, SvcKeys.Alice),
      ("GET", "/metrics", "metrics", SvcKeys.Alice, SvcKeys.Scrape),
      ("GET", "/metrics", "metrics", SvcKeys.Bob, SvcKeys.Scrape)
    )
    matrix.foreach { (m, p, perm, lacking, holder) =>
      def call(token: String) =
        Api.send(
          rig.base,
          m,
          p,
          Map(
            "Authorization" -> s"Bearer $token",
            "Content-Type" -> "application/json",
            "Idempotency-Key" -> Api.fresh("auth-perm")
          ) ++ FixedHeaders,
          if m == "POST" then Some("""{"question":"x"}""".getBytes(UTF_8)) else None
        )
      val denied = call(lacking)
      assert(
        denied.status == 403 && denied.errorCode == "FORBIDDEN",
        s"$m $p $perm: ${denied.body}"
      )
      val allowed = call(holder)
      assert(allowed.status != 403 && allowed.status != 401, s"$m $p $perm holder: ${allowed.body}")
    }
  }

  test("a forbidden request has no side effect: no session is created and no port is called") {
    val key = Api.fresh("auth-noside")
    val before = rig.faultyDynamo.totalCalls
    val r = Api.post(rig.base, SvcQuestions.Ok, key, SvcKeys.Reader)
    assert(r.status == 403)
    assert(rig.faultyDynamo.totalCalls == before)
    // the same key then runs for a permitted caller (so the 403 left nothing behind)
    val ok = Api.post(rig.base, SvcQuestions.Ok, key, SvcKeys.Bob)
    assert(ok.status == 200, ok.body)
  }

  test("the principal cannot be supplied by the client: headers, query string and body fields") {
    val spoof = Seq(
      "X-Principal" -> "alice",
      "X-Forwarded-User" -> "alice",
      "X-Key-Id" -> "alice",
      "X-Api-Key-Id" -> "alice",
      "X-Authenticated-User" -> "alice",
      "Remote-User" -> "alice",
      "Principal" -> "alice"
    )
    val key = Api.fresh("auth-spoof")
    val r = Api.send(
      rig.base,
      "POST",
      "/v1/query",
      Map(
        "Authorization" -> s"Bearer ${SvcKeys.Bob}",
        "Content-Type" -> "application/json",
        "Idempotency-Key" -> key
      ),
      Some(ujson.write(ujson.Obj("question" -> SvcQuestions.Ok)).getBytes(UTF_8)),
      extraHeaders = spoof
    )
    assert(r.status == 200, r.body)
    // D-C5 option A: jobs use the session ID; the reply's queryId is the incarnation `qi:` ID
    val id = QuerySessions.sessionIdFor("bob", key).toOption.get
    val qid = r.json("queryId").str
    assert(qid.startsWith("qi:v1:") && qid != id, "the reply names an incarnation, not a session")
    assert(id != QuerySessions.sessionIdFor("alice", key).toOption.get)
    // the incarnation belongs to bob too: alice (who holds the audit permission) cannot explain it;
    // bob lacks that permission, so he is refused for it, not for ownership
    assert(rig.get(s"/v1/explain/$qid", SvcKeys.Alice).status == 404)
    assert(rig.get(s"/v1/explain/$qid", SvcKeys.Bob).status == 403)
    // alice (the claimed identity) cannot read it; bob (the verified identity) can
    assert(rig.get(s"/v1/jobs/$id", SvcKeys.Alice).status == 404)
    assert(rig.get(s"/v1/jobs/$id", SvcKeys.Bob).status == 200)
    // body fields that name an identity are not accepted
    Vector("principal", "keyId", "userId", "user", "permissions", "role").foreach { f =>
      val b = ujson.write(ujson.Obj("question" -> SvcQuestions.Ok, f -> "alice")).getBytes(UTF_8)
      val x = Api.postBytes(rig.base, b, Some(Api.fresh("auth-body")), SvcKeys.Bob)
      assert(x.status == 400 && x.errorCode == "VALIDATION_FAILED", s"$f: ${x.body}")
    }
    // query-string identity is not accepted either
    val q = Api.get(rig.base, someJob + "?principal=alice", Some(SvcKeys.Bob))
    assert(q.status == 400, q.body)
  }

  test("a secret-store outage fails closed: protected routes are 503, liveness stays 200") {
    rig.keyStore.fail = true
    try
      val r = withAuth(s"Bearer ${SvcKeys.Alice}")
      assert(r.status == 503 && r.errorCode == "DOWNSTREAM_UNAVAILABLE", r.body)
      assert(r.header("Retry-After").isDefined)
      assert(Api.get(rig.base, "/healthz").status == 200)
    finally rig.keyStore.fail = false
    assert(withAuth(s"Bearer ${SvcKeys.Alice}").status == 404)
  }

  // ---------------------------------------------------------------- /healthz and /readyz

  private val SecretLike: Vector[String] =
    Vector(
      "arn:",
      "secretsmanager",
      "sc-test",
      "example.invalid",
      "neptune",
      "run:v1",
      "p9-embed",
      "claude",
      "bedrock",
      "AKIA",
      "Bearer",
      "password",
      "secret",
      "token",
      SvcKeys.AliceSecret,
      SvcKeys.ScrapeSecret
    )

  def secretLikeIn(body: String): Vector[String] =
    SecretLike.filter(s => body.toLowerCase.contains(s.toLowerCase))

  test("the secret-like scan is not vacuous: it flags a planted body") {
    assert(secretLikeIn("""{"status":"ready","endpoint":"graph.example.invalid:8182"}""").nonEmpty)
    assert(secretLikeIn("""{"role":"arn:aws:iam::000000000000:role/x"}""").nonEmpty)
    assert(secretLikeIn("""{"status":"alive"}""").isEmpty)
  }

  test("/healthz and /readyz expose no secret-like content, healthy or not ready") {
    val healthy = Vector(Api.get(rig.base, "/healthz"), Api.get(rig.base, "/readyz"))
    assert(healthy.map(_.status) == Vector(200, 200))
    // not ready: embedding model mismatch, and an open graph breaker (below, in the resilience spec)
    val notReady = Vector(Api.get(mismatched.base, "/readyz"), Api.get(mismatched.base, "/healthz"))
    assert(notReady.map(_.status) == Vector(503, 200))
    (healthy ++ notReady).foreach { r =>
      assert(secretLikeIn(r.body).isEmpty, r.body)
      assert(
        r.json.obj.keySet.subsetOf(Set("status", "notReadyCodes", "traceId", "requestId")),
        r.body
      )
    }
    assert(notReady.head.json("notReadyCodes").arr.map(_.str) == Vector("EMBEDDING_MODEL_MISMATCH"))
  }

  test("/healthz and /readyz need no credential and ignore a presented one") {
    assert(Api.get(rig.base, "/healthz", Some("garbage")).status == 200)
    assert(Api.get(rig.base, "/readyz", Some("garbage")).status == 200)
  }

  test("/metrics needs the metrics key and exposes no secret, question or key") {
    val r = rig.get("/metrics", SvcKeys.Scrape)
    assert(r.status == 200 && r.header("Content-Type").exists(_.startsWith("text/plain")))
    assert(r.body.contains("scholarchain_http_requests_total"))
    assert(!r.body.contains(SvcKeys.AliceSecret) && !r.body.contains(SvcQuestions.Ok))
    assert(!r.body.contains("sc-test") && !r.body.toLowerCase.contains("arn:"))
  }
