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
class QuerySpec extends AnyFunSuite:
  import TestKit.*

  private def withRig[A](rig: => Rig)(body: Rig => A): A =
    val r = rig
    try body(r)
    finally r.close()

  private def queryIdOf(principal: String, key: String): String =
    QuerySessions.sessionIdFor(principal, key).toOption.get

  private def assertTypedError(r: Reply, status: Int, code: String): ujson.Value =
    assert(r.status == status, r.body)
    val e = r.json("error")
    assert(e("code").str == code, r.body)
    assert(e("traceId").str == r.header("x-trace-id").get)
    assert(e("requestId").str == r.header("x-request-id").get)
    e

  private def nowSeconds: Long = System.currentTimeMillis() / 1000L

  // ---------------------------------------------------------------- the successful path

  test("a synchronous query reaches a verified, evidence-backed answer") {
    withRig(new Rig()) { rig =>
      val r = Http.post(rig, CommunityQuestion, "sync-key-0001")
      assert(r.status == 200, r.body)
      assert(r.header("idempotent-replay").isEmpty)
      assert(r.header("x-request-id").nonEmpty && r.header("x-trace-id").nonEmpty)
      val j = r.json
      val id = queryIdOf("alice", "sync-key-0001")
      assert(j("queryId").str == id)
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

      QuerySessions.get(rig.dynamo, rig.ledger, id, nowSeconds) match
        case Right(SessionLookup.Live(s)) =>
          assert(s.status == SessionStatus.Answered && s.principal == "alice")
          assert(s.plan.exists(_.operations == Vector(QueryOperation.CommunityComparison.wire)))
          assert(s.answer.exists(_.bundleId == bundle.bundleId))
        case other => fail(other.toString)

      val audit = QueryAudits.getAudit(rig.dynamo, rig.ledger, id, nowSeconds)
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
      assert(b.json("queryId").str == queryIdOf("bob", "shared-key-0001"))
      assert(b.header("idempotent-replay").isEmpty)
      assert(rig.plannerLlm.calls.get == 2)
    }
  }

  // ---------------------------------------------------------------- abstentions and constraints

  test("an unsupported constraint is 422 UNSUPPORTED_CONSTRAINT with the query ID") {
    withRig(new Rig()) { rig =>
      val r = Http.post(rig, InstitutionQuestion, "unsupported-key-0001")
      val e = assertTypedError(r, 422, "UNSUPPORTED_CONSTRAINT")
      assert(e("queryId").str == queryIdOf("alice", "unsupported-key-0001"))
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
      val id = queryIdOf("alice", "slow-key-0001")
      // the client sends its own X-Request-Id; it must not be what storage sees as the request
      val first = Http.post(
        rig,
        CommunityQuestion,
        "slow-key-0001",
        extra = Map("X-Request-Id" -> "client-retry-1")
      )
      assert(first.status == 202, first.body)
      assert(first.json("queryId").str == id && first.json("jobId").str == id)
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
      assert(inFlight.json("queryId").str == id && inFlight.json("status").str == "RUNNING")
      assert(inFlight.header("idempotent-replay").contains("true"))
      assert(rig.plannerLlm.calls.get == 1, "the retry did not start the query again")

      gate.countDown()
      val deadline = System.nanoTime() + 10_000_000_000L
      var done: Option[Reply] = None
      while done.isEmpty && System.nanoTime() < deadline do
        val r = Http.post(rig, CommunityQuestion, "slow-key-0001")
        if r.status == 200 then done = Some(r) else Thread.sleep(50)
      val finished = done.getOrElse(fail("the query did not finish"))
      assert(finished.json("status").str == "ANSWERED" && finished.json("queryId").str == id)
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
    withRig(new Rig(env)) { rig =>
      val bytes = ujson.write(ujson.Obj("question" -> CommunityQuestion)).getBytes("UTF-8")
      // the body arrives after the 100 ms limit, so the route starts with no time left
      val stalled = () =>
        new java.io.InputStream:
          private var pos = 0
          private var first = true
          def read(): Int =
            if first then
              Thread.sleep(400)
              first = false
            if pos < bytes.length then
              pos += 1
              bytes(pos - 1) & 0xff
            else -1
      val r = Http.send(
        rig.base,
        "POST",
        "/v1/query",
        Map(
          "Authorization" -> s"Bearer $QueryKey",
          "Content-Type" -> "application/json",
          "Idempotency-Key" -> "deadline-key-0001"
        ),
        bodyStream = Some(stalled)
      )
      val e = assertTypedError(r, 504, "TIMEOUT")
      assert(e("queryId").str == queryIdOf("alice", "deadline-key-0001"))
      assert(rig.plannerLlm.calls.get == 0, "nothing was started")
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
      assert(e("queryId").str == queryIdOf("alice", "graph-down-0001"))
      assert(!r.body.contains("graph is down"), "the downstream message is not copied")
      assert(rig.synthLlm.calls.get == 0)
    }
  }

  test("a failing store is 503 and a failing model is 503, each with a trace ID") {
    withRig(new Rig()) { rig =>
      rig.faultyDynamo.failAll = true
      val store = Http.post(rig, CommunityQuestion, "store-down-0001")
      assertTypedError(store, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(store.header("retry-after").nonEmpty)
      assert(rig.plannerLlm.calls.get == 0)
      rig.faultyDynamo.failAll = false

      rig.plannerLlm.fail = true
      val model = Http.post(rig, CommunityQuestion, "model-down-0001")
      val e = assertTypedError(model, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(!model.body.contains("not available"), "the model's message is not copied")
      assert(e("queryId").str == queryIdOf("alice", "model-down-0001"))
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
