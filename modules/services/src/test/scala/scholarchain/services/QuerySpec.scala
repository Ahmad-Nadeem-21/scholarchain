package scholarchain.services

import java.util.concurrent.{Callable, CountDownLatch, Executors, TimeUnit}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{QueryOperation, VerificationStatus}
import scholarchain.storage.dynamodb.{
  EvidenceBundles,
  QueryAudits,
  QuerySessions,
  SessionLookup,
  SessionStatus
}

/** `POST /v1/query` end to end: the real HTTP shell, the real `QueryPipeline` and the real stage
  * agents, over in-process fakes of the ports.
  */
class QuerySpec extends AnyFunSuite with SpecSupport:
  import TestKit.*

  private def nowSeconds: Long = System.currentTimeMillis() / 1000L

  // ---------------------------------------------------------------- the successful path

  test("a synchronous query reaches a verified, evidence-backed answer") {
    withRig(new Rig()) { rig =>
      val r = Http.post(rig, CommunityQuestion, "sync-key-0001")
      assert(r.status == 200, r.body)
      assert(r.header("idempotent-replay").isEmpty)
      assert(r.header("x-request-id").nonEmpty && r.header("x-trace-id").nonEmpty)
      val j = r.json
      val id = queryIdOf(rig, "alice", "sync-key-0001")
      assert(j("queryId").str == id && id.startsWith("qi:v1:"))
      assert(id != sessionIdOf("alice", "sync-key-0001"), "the query ID is not the session ID")
      assert(j("status").str == "ANSWERED")
      assert(j("verificationStatus").str == VerificationStatus.Verified.wire)
      val claims = j("claims").arr.toVector
      assert(claims.nonEmpty)
      assert(claims.forall(_("evidenceIds").arr.nonEmpty), "every claim cites evidence")
      assert(claims.forall(_("verificationStatus").str == "VERIFIED"))
      val evidenceIds = j("evidenceIds").arr.map(_.str).toVector
      assert(evidenceIds.nonEmpty && evidenceIds == evidenceIds.distinct)
      assert(j("summary").str.nonEmpty)
      assert(j("provenance")("runId").str == RunId)
      assert(rig.plannerLlm.calls.get == 1 && rig.synthLlm.calls.get == 1)
    }
  }

  test("full lifecycle: the cited evidence is in the stored bundle, and session and audit agree") {
    withRig(new Rig()) { rig =>
      val r = Http.post(rig, CommunityQuestion, "lifecycle-key-0001")
      assert(r.status == 200, r.body)
      val j = r.json
      val id = j("queryId").str
      val cited = j("evidenceIds").arr.map(_.str).toVector

      val bundle = EvidenceBundles
        .load(rig.dynamo, rig.objects, rig.ledger, rig.keys, j("evidenceBundleId").str)
        .fold(e => fail(e.message), identity)
        .getOrElse(fail("the answer's evidence bundle is not stored"))
      val stored = (bundle.graphEvidence ++ bundle.semanticContext).map(_.evidenceId).toSet
      assert(cited.forall(stored.contains), "every cited evidence ID is an item of the bundle")
      assert(bundle.graphEvidence.forall(_.provenance.runId == RunId))

      val sessionId = sessionIdOf("alice", "lifecycle-key-0001")
      QuerySessions.get(rig.dynamo, rig.ledger, sessionId, nowSeconds) match
        case Right(SessionLookup.Live(s)) =>
          assert(s.queryId == id, "the answer carries the session's incarnation query ID")
          assert(s.status == SessionStatus.Answered && s.principal == "alice")
          assert(s.plan.exists(_.operations == Vector(QueryOperation.CommunityComparison.wire)))
          assert(s.answer.exists(_.bundleId == bundle.bundleId))
        case other => fail(other.toString)

      val audit = QueryAudits.getAudit(rig.dynamo, rig.ledger, sessionId, nowSeconds)
        .fold(e => fail(e.message), identity)
        .getOrElse(fail("no audit"))
      assert(audit.queryId == id && cited.forall(audit.evidenceIds.contains))
      assert(audit.verificationStatus.contains(VerificationStatus.Verified))
    }
  }

  // ---------------------------------------------------------------- idempotency

  test("the same key and body returns the stored result and runs nothing again") {
    withRig(new Rig()) { rig =>
      val first = Http.post(rig, CommunityQuestion, "repeat-key-0001")
      val again = Http.post(rig, CommunityQuestion, "repeat-key-0001")
      assert(first.status == 200 && again.status == 200)
      assert(again.header("idempotent-replay").contains("true"))
      assert(first.json == again.json, "same query ID and same body")
      assert(first.header("x-request-id") != again.header("x-request-id"))
      assert(rig.plannerLlm.calls.get == 1 && rig.synthLlm.calls.get == 1)

      // the body is the same JSON whichever way the optional field is spelled
      val spelled = Http.postRaw(
        rig,
        ujson.write(ujson.Obj("mode" -> "sync", "question" -> CommunityQuestion)).getBytes("UTF-8"),
        "repeat-key-0001"
      )
      assert(spelled.status == 200 && spelled.json == first.json)
      assert(rig.plannerLlm.calls.get == 1)
    }
  }

  test("the same key with another body is 409 and nothing runs") {
    withRig(new Rig()) { rig =>
      assert(Http.post(rig, CommunityQuestion, "conflict-key-0001").status == 200)
      val r = Http.post(rig, SecondQuestion, "conflict-key-0001")
      assertTypedError(r, 409, "IDEMPOTENCY_CONFLICT")
      assert(rig.plannerLlm.calls.get == 1)
    }
  }

  test("two callers that choose the same key never share a session") {
    withRig(new Rig()) { rig =>
      val a = Http.post(rig, CommunityQuestion, "shared-key-0001", auth = QueryKey)
      val b = Http.post(rig, CommunityQuestion, "shared-key-0001", auth = OtherKey)
      assert(a.status == 200 && b.status == 200)
      assert(a.json("queryId") != b.json("queryId"))
      assert(b.json("queryId").str == queryIdOf(rig, "bob", "shared-key-0001"))
      assert(a.json("queryId").str == queryIdOf(rig, "alice", "shared-key-0001"))
      assert(b.header("idempotent-replay").isEmpty)
      assert(rig.plannerLlm.calls.get == 2)
    }
  }

  // ---------------------------------------------------------------- abstentions and constraints

  test("an unsupported constraint is 422 UNSUPPORTED_CONSTRAINT with the query ID") {
    withRig(new Rig()) { rig =>
      val r = Http.post(rig, InstitutionQuestion, "unsupported-key-0001")
      val e = assertTypedError(r, 422, "UNSUPPORTED_CONSTRAINT")
      val qid = queryIdOf(rig, "alice", "unsupported-key-0001")
      assert(e("queryId").str == qid && qid != sessionIdOf("alice", "unsupported-key-0001"))
      assert(rig.synthLlm.calls.get == 0)
      // the same key again returns the same typed error from the stored failure
      val again = Http.post(rig, InstitutionQuestion, "unsupported-key-0001")
      assertTypedError(again, 422, "UNSUPPORTED_CONSTRAINT")
      assert(rig.plannerLlm.calls.get == 1)
    }
  }

  test("a question the evidence cannot answer is a 200 abstention with no claim") {
    withRig(new Rig()) { rig =>
      val r = Http.post(rig, UnknownNamesQuestion, "abstain-key-0001")
      assert(r.status == 200, r.body)
      val j = r.json
      assert(j("status").str == "ABSTAINED")
      assert(j("abstention")("reasonCode").str.nonEmpty)
      assert(j("abstention")("summary").str.nonEmpty)
      assert(!j.obj.contains("claims") && !j.obj.contains("evidenceIds"))
      assert(rig.synthLlm.calls.get == 0)
      // a replay keeps the reason code; storage keeps no text, so the summary is null
      val again = Http.post(rig, UnknownNamesQuestion, "abstain-key-0001")
      assert(again.status == 200 && again.header("idempotent-replay").contains("true"))
      assert(again.json("abstention")("reasonCode") == j("abstention")("reasonCode"))
      assert(again.json("abstention")("summary") == ujson.Null)
    }
  }

  // ---------------------------------------------------------------- timeouts

  test("a query that outlasts the sync wait is a 202 job reference, and the same key finishes it") {
    withRig(new Rig(Map("SCHOLARCHAIN_SERVICES_SYNC_WAIT_MS" -> "300"))) { rig =>
      val gate = new CountDownLatch(1)
      rig.plannerLlm.gate = Some(gate)
      val id = sessionIdOf("alice", "slow-key-0001")
      // the client sends its own X-Request-Id; it must not be what storage sees as the request
      val first = Http.post(
        rig,
        CommunityQuestion,
        "slow-key-0001",
        extra = Map("X-Request-Id" -> "client-retry-1")
      )
      assert(first.status == 202, first.body)
      // the job ID is the session ID; the reply holds no session record, so no query ID yet
      assert(first.json("jobId").str == id && first.json("queryId") == ujson.Null)
      assert(first.json("links")("job").str == s"/v1/jobs/$id")
      assert(first.json("links")("result").str == s"/v1/jobs/$id/result")
      assert(first.header("location").contains(s"/v1/jobs/$id"))

      // a retry with the same key AND the same X-Request-Id while the first still runs
      val inFlight = Http.post(
        rig,
        CommunityQuestion,
        "slow-key-0001",
        extra = Map("X-Request-Id" -> "client-retry-1")
      )
      assert(inFlight.status == 202, inFlight.body)
      // a repeat reads the stored session, so it carries the incarnation query ID
      val qid = queryIdOf(rig, "alice", "slow-key-0001")
      assert(inFlight.json("jobId").str == id && inFlight.json("queryId").str == qid)
      assert(qid.startsWith("qi:v1:") && qid != id)
      assert(inFlight.json("status").str == "RUNNING")
      assert(inFlight.header("idempotent-replay").contains("true"))
      assert(rig.plannerLlm.calls.get == 1, "the retry did not start the query again")

      gate.countDown()
      val deadline = System.nanoTime() + 10_000_000_000L
      var done: Option[Reply] = None
      while done.isEmpty && System.nanoTime() < deadline do
        val r = Http.post(rig, CommunityQuestion, "slow-key-0001")
        if r.status == 200 then done = Some(r) else Thread.sleep(50)
      val finished = done.getOrElse(fail("the query did not finish"))
      assert(finished.json("status").str == "ANSWERED" && finished.json("queryId").str == qid)
      assert(finished.header("idempotent-replay").contains("true"))
      assert(rig.plannerLlm.calls.get == 1 && rig.synthLlm.calls.get == 1)
    }
  }

  test("504 TIMEOUT only when the request deadline is used up before the run is accepted") {
    val env = Map(
      "SCHOLARCHAIN_SERVICES_REQUEST_TIMEOUT_MS" -> "100",
      "SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS" -> "100",
      "SCHOLARCHAIN_SERVICES_SYNC_WAIT_MS" -> "50"
    )
    // No wall clock: the services clock moves only when the stalled body stream moves it. The
    // server takes its deadline from this clock as the first thing it does on a request thread
    // (`sc-http-*`); that call releases `taken`, and only then does the stream advance the clock
    // past the 100 ms limit and release the body. So the deadline is always taken before the body
    // read, and the body always "arrives" after it, whatever the load.
    val taken = new CountDownLatch(1)
    val pure = new PureClock()
    val clock = new ServiceClock:
      def epochMillis(): Long = pure.epochMillis()
      def nanoTime(): Long =
        val now = pure.nanoTime()
        if Thread.currentThread().getName.startsWith("sc-http-") then taken.countDown()
        now
    withRig(new Rig(env, clock = clock)) { rig =>
      val bytes = ujson.write(ujson.Obj("question" -> CommunityQuestion)).getBytes("UTF-8")
      // The headers are flushed first, the server takes its deadline once it has parsed them,
      // and only then does the clock pass the 100 ms limit and the body arrive.
      val r = rawPost(rig, bytes, taken)(() => pure.advance(400))
      val e = assertTypedError(r, 504, "TIMEOUT")
      assert(!e.obj.contains("queryId"), "no session began, so there is no query ID")
      assert(rig.plannerLlm.calls.get == 0, "nothing was started")
    }
  }

  /** POST over a raw socket so the order is constructed, not raced. The JDK HTTP client may hold
    * the request headers back until the first body chunk is readable, which would leave the server
    * with no request. Here the headers are flushed, `taken` (released by the services clock on the
    * server's request thread) is awaited, `beforeBody` runs, and only then is the body sent.
    */
  private def rawPost(rig: Rig, bytes: Array[Byte], taken: CountDownLatch)(
      beforeBody: () => Unit
  ): Reply =
    val port = java.net.URI.create(rig.base).getPort
    val crlf = "\r\n"
    scala.util.Using.resource(new java.net.Socket("127.0.0.1", port)) { sock =>
      sock.setSoTimeout(20000)
      val out = sock.getOutputStream
      val head = List(
        "POST /v1/query HTTP/1.1",
        s"Host: 127.0.0.1:$port",
        s"Authorization: Bearer $QueryKey",
        "Content-Type: application/json",
        "Idempotency-Key: deadline-key-0001",
        s"Content-Length: ${bytes.length}",
        "Connection: close"
      ).mkString("", crlf, crlf + crlf)
      out.write(head.getBytes("UTF-8"))
      out.flush()
      assert(taken.await(10, TimeUnit.SECONDS), "the server never took a deadline")
      beforeBody()
      out.write(bytes)
      out.flush()
      val text = new String(sock.getInputStream.readAllBytes(), "UTF-8")
      val split = text.indexOf(crlf + crlf)
      val lines = text.substring(0, split).split(crlf).toList
      val hs = lines.tail.map { l =>
        val i = l.indexOf(':')
        l.substring(0, i).toLowerCase -> l.substring(i + 1).trim
      }.toMap
      Reply(lines.head.split(" ")(1).toInt, hs, text.substring(split + 4))
    }

  test("no 504 when the request deadline is not used up: the same request is accepted") {
    val env = Map(
      "SCHOLARCHAIN_SERVICES_REQUEST_TIMEOUT_MS" -> "100",
      "SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS" -> "100",
      "SCHOLARCHAIN_SERVICES_SYNC_WAIT_MS" -> "50"
    )
    val taken = new CountDownLatch(1)
    val pure = new PureClock()
    val clock = new ServiceClock:
      def epochMillis(): Long = pure.epochMillis()
      def nanoTime(): Long =
        val now = pure.nanoTime()
        if Thread.currentThread().getName.startsWith("sc-http-") then taken.countDown()
        now
    withRig(new Rig(env, clock = clock)) { rig =>
      val bytes = ujson.write(ujson.Obj("question" -> CommunityQuestion)).getBytes("UTF-8")
      // the clock does not move: the body arrives with the whole limit left
      val r = rawPost(rig, bytes, taken)(() => ())
      assert(r.status != 504, r.body)
      assert(r.status == 200 || r.status == 202, r.body)
    }
  }

  test("a full job queue is 503 OVERLOADED, and nothing is started for the refused request") {
    val env = Map(
      "SCHOLARCHAIN_SERVICES_ASYNC_WORKERS" -> "1",
      "SCHOLARCHAIN_SERVICES_ASYNC_QUEUE_CAPACITY" -> "1",
      "SCHOLARCHAIN_SERVICES_SYNC_WAIT_MS" -> "1500"
    )
    withRig(new Rig(env)) { rig =>
      val gate = new CountDownLatch(1)
      rig.plannerLlm.gate = Some(gate)
      val pool = Executors.newFixedThreadPool(3)
      try
        val calls = (1 to 3).map { i =>
          pool.submit(new Callable[Reply] {
            def call(): Reply = Http.post(rig, CommunityQuestion, s"queue-key-000$i")
          })
        }
        val replies = calls.map(_.get(20, TimeUnit.SECONDS))
        // one runs (and waits on the gate), one waits in the queue, one is refused at once
        assert(replies.count(_.status == 503) == 1, replies.map(_.status).toString)
        assert(replies.count(_.status == 202) == 2, replies.map(_.status).toString)
        val refused = replies.find(_.status == 503).get
        assertTypedError(refused, 503, "OVERLOADED")
        assert(refused.header("retry-after").contains("1"))
      finally
        gate.countDown()
        pool.shutdownNow()
    }
  }

  // ---------------------------------------------------------------- downstream failures

  test("a graph that cannot be opened is 503 DOWNSTREAM_UNAVAILABLE with IDs and no detail") {
    withRig(new Rig(graphOpens = false)) { rig =>
      val r = Http.post(rig, CommunityQuestion, "graph-down-0001")
      val e = assertTypedError(r, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(e("queryId").str == queryIdOf(rig, "alice", "graph-down-0001"))
      assert(!r.body.contains("graph is down"), "the downstream message is not copied")
      assert(rig.synthLlm.calls.get == 0)
    }
  }

  test("a failing store is 503 and a failing model is 503, each with a trace ID") {
    withRig(new Rig()) { rig =>
      rig.faultyDynamo.failAll = true
      val store = Http.post(rig, CommunityQuestion, "store-down-0001")
      val storeError = assertTypedError(store, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(!storeError.obj.contains("queryId"), "the session never began: no query ID")
      assert(store.header("retry-after").nonEmpty)
      assert(rig.plannerLlm.calls.get == 0)
      rig.faultyDynamo.failAll = false

      rig.plannerLlm.fail = true
      val model = Http.post(rig, CommunityQuestion, "model-down-0001")
      val e = assertTypedError(model, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(!model.body.contains("not available"), "the model's message is not copied")
      assert(e("queryId").str == queryIdOf(rig, "alice", "model-down-0001"))
    }
  }

  // ---------------------------------------------------------------- query ID versus job ID (D-05)

  test("the query ID is never the job ID, in every kind of response that carries one") {
    withRig(new Rig()) { rig =>
      def isQuery(id: String, session: String): Unit =
        assert(id.startsWith("qi:v1:") && id != session, s"$id vs $session")

      // 200 answered, its replay, the job and its result, and explain
      val s1 = sessionIdOf("alice", "kinds-key-0001")
      val a = Http.post(rig, CommunityQuestion, "kinds-key-0001")
      isQuery(a.json("queryId").str, s1)
      val q1 = a.json("queryId").str
      assert(Http.post(rig, CommunityQuestion, "kinds-key-0001").json("queryId").str == q1)
      val job = Calls.get(rig, s"/v1/jobs/$s1").json
      assert(job("jobId").str == s1 && job("queryId").str == q1)
      assert(Calls.get(rig, s"/v1/jobs/$s1/result").json("queryId").str == q1)
      assert(Calls.get(rig, s"/v1/explain/$q1").json("queryId").str == q1)
      assert(job("links")("job").str == s"/v1/jobs/$s1", "links name the job, not the query")

      // 200 abstained (first run and replay) and its job result
      val s2 = sessionIdOf("alice", "kinds-key-0002")
      val ab = Http.post(rig, UnknownNamesQuestion, "kinds-key-0002")
      isQuery(ab.json("queryId").str, s2)
      val q2 = ab.json("queryId").str
      assert(Http.post(rig, UnknownNamesQuestion, "kinds-key-0002").json("queryId").str == q2)
      assert(Calls.get(rig, s"/v1/jobs/$s2/result").json("queryId").str == q2)

      // 422 typed error, its replay, and the job result of the same failure
      val s3 = sessionIdOf("alice", "kinds-key-0003")
      val un = Http.post(rig, InstitutionQuestion, "kinds-key-0003")
      val q3 = assertTypedError(un, 422, "UNSUPPORTED_CONSTRAINT")("queryId").str
      isQuery(q3, s3)
      val unAgain = Http.post(rig, InstitutionQuestion, "kinds-key-0003")
      assert(assertTypedError(unAgain, 422, "UNSUPPORTED_CONSTRAINT")("queryId").str == q3)
      val unJob = Calls.get(rig, s"/v1/jobs/$s3/result")
      assert(assertTypedError(unJob, 422, "UNSUPPORTED_CONSTRAINT")("queryId").str == q3)

      // 202 of an async repeat, and the 409 of an async request with another body
      val s4 = sessionIdOf("alice", "kinds-key-0004")
      Calls.postAsync(rig, CommunityQuestion, "kinds-key-0004")
      Calls.awaitJob(rig, s4, Set("COMPLETED"))
      val rep = Calls.postAsync(rig, CommunityQuestion, "kinds-key-0004").json
      isQuery(rep("queryId").str, s4)
      assert(rep("jobId").str == s4)
      val clash = Calls.postAsync(rig, SecondQuestion, "kinds-key-0004")
      assert(assertTypedError(
        clash,
        409,
        "IDEMPOTENCY_CONFLICT"
      )("queryId").str == rep("queryId").str)

      // a conflict found by the pipeline's begin has no session record in hand: no query ID
      val syncClash = Http.post(rig, SecondQuestion, "kinds-key-0001")
      assert(!assertTypedError(syncClash, 409, "IDEMPOTENCY_CONFLICT").obj.contains("queryId"))

      // four different keys, four different query IDs
      assert(Set(q1, q2, q3, rep("queryId").str).size == 4)
    }
  }

  test("a fault inside the pipeline is 500 INTERNAL without a stack trace or message") {
    withRig(new Rig()) { rig =>
      // an object store that throws: the failure is ours, not a typed port error
      val ports = rig.ports.copy(objects = new ThrowingObjectStore(rig.objects))
      val composition = ServiceComposition.build(rig.config, ports, log = rig.log).fold(
        ps => fail(ps.mkString),
        identity
      )
      val server = composition.start("127.0.0.1", 0)
      try
        val r = Http.send(
          s"http://127.0.0.1:${server.port}",
          "POST",
          "/v1/query",
          Map(
            "Authorization" -> s"Bearer $QueryKey",
            "Content-Type" -> "application/json",
            "Idempotency-Key" -> "fault-key-0001"
          ),
          Some(ujson.write(ujson.Obj("question" -> CommunityQuestion)).getBytes("UTF-8"))
        )
        assertTypedError(r, 500, "INTERNAL")
        assert(!r.body.contains("boom-secret") && !r.body.contains("IllegalStateException"))
        assert(!rig.log.text.contains("boom-secret"), "exception messages are not logged")
      finally server.close()
    }
  }
