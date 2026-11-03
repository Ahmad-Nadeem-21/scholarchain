package scholarchain.services

import java.util.concurrent.CountDownLatch

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.query.{JobBoard, QueryErrors, StaleBound}

/** Repair S-2 (review F2): a query whose store writes failed must not become a key that is poisoned
  * for the whole retention. The job shows FAILED, and a same-key POST says "use a new key" instead
  * of pointing at a job that will never finish.
  */
class JobFailureSpec extends AnyFunSuite with SpecSupport:
  import TestKit.*
  import Calls.*

  private val NewKey = "use a new Idempotency-Key"

  /** Reads work; every update fails. The first write (the put that begins the session) lands, and
    * no stage, plan or terminal write does, so the session stays RECEIVED.
    */
  private def sessionWritesDown(rig: Rig): Unit =
    rig.faultyDynamo.failOnly = Some(Set("update"))
    rig.faultyDynamo.failAll = true

  test("an async run that ends in StoreFailed shows FAILED, even though the session never ended") {
    withRig(new Rig()) { rig =>
      sessionWritesDown(rig)
      val accepted = postAsync(rig, CommunityQuestion, "async-down-0001")
      assert(accepted.status == 202, accepted.body)
      val id = accepted.json("jobId").str

      val job = awaitJob(rig, id, Set("FAILED"))
      assert(job.json("status").str == "FAILED", job.body)
      assert(job.json("error")("code").str == "DOWNSTREAM_UNAVAILABLE")
      assert(job.json("error")("reasonCode").str == "STORE_UNAVAILABLE")
      assert(!job.body.contains("secret-downstream-detail"))

      val result = get(rig, s"/v1/jobs/$id/result")
      val e = assertTypedError(result, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(e("message").str.contains(NewKey), result.body)
      // the job ID is the session ID; the query ID is the session's incarnation ID
      val qid = job.json("queryId").str
      assert(job.json("jobId").str == id && qid.startsWith("qi:v1:") && qid != id)
      assert(e("queryId").str == qid)

      val explain = get(rig, s"/v1/explain/$qid")
      assert(explain.status == 200 && explain.json("status").str == "FAILED", explain.body)
      assert(explain.json("queryId").str == qid)
      assertTypedError(get(rig, s"/v1/explain/$id"), 404, "NOT_FOUND")
    }
  }

  test("a run whose very first write fails leaves no session and still shows FAILED") {
    withRig(new Rig()) { rig =>
      rig.faultyDynamo.failOnly = Some(Set("put"))
      rig.faultyDynamo.failAll = true
      val id = postAsync(rig, CommunityQuestion, "async-down-0002").json("jobId").str
      val job = awaitJob(rig, id, Set("FAILED"))
      assert(job.json("status").str == "FAILED", job.body)
      assert(job.json("error")("reasonCode").str == "STORE_UNAVAILABLE")
      assert(!job.json.obj.contains("expiresAt"), "there is no session, so no retention")
      assert(job.json("jobId").str == id && job.json("queryId") == ujson.Null)
      assert(!get(rig, s"/v1/jobs/$id/result").json("error").obj.contains("queryId"))
      assertTypedError(get(rig, s"/v1/jobs/$id/result"), 503, "DOWNSTREAM_UNAVAILABLE")
      // another principal sees nothing of it
      assertTypedError(get(rig, s"/v1/jobs/$id", auth = CarolKey), 404, "NOT_FOUND")
    }
  }

  test("a same-key POST after a failed run is the fixed use-a-new-key error, not a 202") {
    withRig(new Rig()) { rig =>
      sessionWritesDown(rig)
      val id = postAsync(rig, CommunityQuestion, "again-down-0001").json("jobId").str
      awaitJob(rig, id, Set("FAILED"))
      val again = postAsync(rig, CommunityQuestion, "again-down-0001")
      val e = assertTypedError(again, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(e("message").str.contains(NewKey), again.body)
      assert(e("queryId").str == queryIdOf(
        rig,
        "alice",
        "again-down-0001"
      ) && e("queryId").str != id)
      assert(again.header("location").isEmpty)

      // a new key is a new job, and it runs (the store is back)
      rig.faultyDynamo.failAll = false
      val fresh = postAsync(rig, CommunityQuestion, "again-down-0002")
      assert(fresh.status == 202, fresh.body)
      assert(awaitJob(
        rig,
        fresh.json("jobId").str,
        Set("COMPLETED")
      ).json("status").str == "COMPLETED")
    }
  }

  test("a sync run that ends in StoreFailed says to use a new key, and so does its repeat") {
    withRig(new Rig()) { rig =>
      sessionWritesDown(rig)
      val first = Http.post(rig, CommunityQuestion, "sync-down-0001")
      val e = assertTypedError(first, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(e("message").str.contains(NewKey), first.body)
      assert(e("message").str == QueryErrors.newKey(None).message)
      // the session began (only its updates fail), so the failure names its query ID
      assert(e("queryId").str == queryIdOf(rig, "alice", "sync-down-0001"))
      assert(e("queryId").str.startsWith("qi:v1:"))
      assert(!first.body.contains("secret-downstream-detail"))

      val again = Http.post(rig, CommunityQuestion, "sync-down-0001")
      val e2 = assertTypedError(again, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(e2("message").str.contains(NewKey), again.body)
    }
  }

  test("a sync begin failure also tells the client to use a new key") {
    withRig(new Rig()) { rig =>
      rig.faultyDynamo.failOnly = Some(Set("put"))
      rig.faultyDynamo.failNext = 1
      val r = Http.post(rig, CommunityQuestion, "sync-down-0002")
      val e = assertTypedError(r, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(e("message").str.contains(NewKey), r.body)
      assert(r.header("retry-after").nonEmpty)
    }
  }

  test("the stale bound comes from configuration and is capped by the retention") {
    val cfg = config()
    // 4 reported stages * 3 attempts * 30000 ms, plus the 30000 ms request timeout, doubled
    assert(StaleBound.of(cfg).seconds == 780L)
    val longer = config(Map("SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS" -> "60000"))
    assert(StaleBound.of(longer).seconds == (2L * (4 * 3 * 60000L + 30000L) + 999L) / 1000L)
    val short = config(Map("SCHOLARCHAIN_SERVICES_SESSION_RETENTION_SECONDS" -> "300"))
    assert(StaleBound.of(short).seconds == 300L, "never longer than the session is kept")
  }

  test("a session no worker holds is RUNNING before the stale bound and FAILED after it") {
    val clock = new ManualClock()
    withRig(new Rig(clock = clock)) { rig =>
      val gate = new CountDownLatch(1)
      rig.plannerLlm.gate = Some(gate)
      try
        val id = postAsync(rig, CommunityQuestion, "stale-key-0001").json("jobId").str
        // the stage comes from the stored session: wait until the PLAN stage is on it
        val staged = (1 to 100).iterator
          .map { _ =>
            val s = get(rig, s"/v1/jobs/$id").json("stage")
            if s == ujson.Null then Thread.sleep(50)
            s
          }
          .find(_ != ujson.Null)
        assert(staged.contains(ujson.Str("PLAN")))
        // the view of another instance: it holds no live entry for this job
        rig.composition.board.finish(id)
        assert(!rig.composition.board.live(id))
        val bound = StaleBound.of(rig.config).seconds

        clock.advance((bound - 5L) * 1000L)
        val before = get(rig, s"/v1/jobs/$id")
        assert(before.json("status").str == "RUNNING", before.body)
        assert(!before.json.obj.contains("error"))
        assert(get(rig, s"/v1/jobs/$id/result").status == 202)

        clock.advance(10L * 1000L)
        val after = get(rig, s"/v1/jobs/$id")
        assert(after.json("status").str == "FAILED", after.body)
        assert(after.json("error")("code").str == "DOWNSTREAM_UNAVAILABLE")
        assert(after.json("error")("reasonCode").str == "STALE_SESSION")
        val result = get(rig, s"/v1/jobs/$id/result")
        val e = assertTypedError(result, 503, "DOWNSTREAM_UNAVAILABLE")
        assert(e("message").str.contains(NewKey), result.body)
        val qid = queryIdOf(rig, "alice", "stale-key-0001")
        assert(after.json("queryId").str == qid && qid != id)
        val explain = get(rig, s"/v1/explain/$qid")
        assert(explain.json("status").str == "FAILED", explain.body)

        // the same key again: the fixed error, not a 202 for a job that will never finish
        val again = postAsync(rig, CommunityQuestion, "stale-key-0001")
        val e2 = assertTypedError(again, 503, "DOWNSTREAM_UNAVAILABLE")
        assert(e2("message").str.contains(NewKey), again.body)
        assert(e2("queryId").str == qid)
      finally gate.countDown()
    }
  }

  test("a sync repeat of a stale key is the use-a-new-key error too") {
    val clock = new ManualClock()
    withRig(new Rig(clock = clock)) { rig =>
      val gate = new CountDownLatch(1)
      rig.plannerLlm.gate = Some(gate)
      try
        // sync wait 5 s: the gated run outlasts it, so the reply is a 202 job reference
        val first = Http.post(rig, CommunityQuestion, "stale-key-0002")
        assert(first.status == 202, first.body)
        val id = first.json("jobId").str
        rig.composition.board.finish(id)
        clock.advance((StaleBound.of(rig.config).seconds + 10L) * 1000L)
        val again = Http.post(rig, CommunityQuestion, "stale-key-0002")
        val e = assertTypedError(again, 503, "DOWNSTREAM_UNAVAILABLE")
        assert(e("message").str.contains(NewKey), again.body)
      finally gate.countDown()
    }
  }

  test("the failure memory of the board is bounded and per principal") {
    val board = new JobBoard(2)
    board.fail("a", "alice", "STORE_UNAVAILABLE", 1L)
    board.fail("b", "alice", "WORKER_FAILED", 2L)
    board.fail("c", "alice", "STORE_UNAVAILABLE", 3L)
    assert(board.failureCount == 2)
    assert(board.failure("a", "alice").isEmpty, "the oldest is dropped")
    assert(board.failure("b", "alice").contains("WORKER_FAILED"))
    assert(board.failure("b", "bob").isEmpty, "another principal sees nothing")
  }

  test("an async worker that throws shows FAILED with WORKER_FAILED and no exception text") {
    withRig(new Rig()) { rig =>
      val ports = rig.ports.copy(objects = new ThrowingObjectStore(rig.objects))
      val composition = ServiceComposition.build(rig.config, ports, log = rig.log).fold(
        ps => fail(ps.mkString),
        identity
      )
      val server = composition.start("127.0.0.1", 0)
      val base = s"http://127.0.0.1:${server.port}"
      def send(method: String, path: String, body: Option[Array[Byte]] = None) =
        Http.send(
          base,
          method,
          path,
          Map(
            "Authorization" -> s"Bearer $QueryKey",
            "Content-Type" -> "application/json",
            "Idempotency-Key" -> "worker-throw-0001"
          ),
          body
        )
      try
        val accepted = send(
          "POST",
          "/v1/query",
          Some(
            ujson.write(ujson.Obj("question" -> CommunityQuestion, "mode" -> "async"))
              .getBytes("UTF-8")
          )
        )
        assert(accepted.status == 202, accepted.body)
        val id = accepted.json("jobId").str
        val deadline = System.nanoTime() + 10_000_000_000L
        var job = send("GET", s"/v1/jobs/$id")
        while job.json("status").str != "FAILED" && System.nanoTime() < deadline do
          Thread.sleep(25)
          job = send("GET", s"/v1/jobs/$id")
        assert(job.json("status").str == "FAILED", job.body)
        assert(job.json("error")("reasonCode").str == "WORKER_FAILED")
        assert(!job.body.contains("boom-secret") && !job.body.contains("IllegalStateException"))
        val result = send("GET", s"/v1/jobs/$id/result")
        assertTypedError(result, 503, "DOWNSTREAM_UNAVAILABLE")
      finally server.close()
    }
  }
