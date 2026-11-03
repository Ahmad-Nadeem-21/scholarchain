package scholarchain.services

import java.util.concurrent.CountDownLatch

import org.scalatest.funsuite.AnyFunSuite

/** The asynchronous query path and the Jobs API, end to end over fakes. */
class JobsSpec extends AnyFunSuite with SpecSupport:
  import TestKit.*
  import Calls.*

  test("async: accept (202), poll RUNNING, then COMPLETED, then read the result") {
    withRig(new Rig()) { rig =>
      val gate = new CountDownLatch(1)
      rig.plannerLlm.gate = Some(gate)
      val id = sessionIdOf("alice", "async-key-0001")

      val accepted = postAsync(rig, CommunityQuestion, "async-key-0001")
      assert(accepted.status == 202, accepted.body)
      val a = accepted.json
      // the job ID is the session ID; a run that only queued has no session record, so no query ID
      assert(a("jobId").str == id && a("queryId") == ujson.Null)
      assert(Set("QUEUED", "RUNNING").contains(a("status").str))
      assert(a("links")("job").str == s"/v1/jobs/$id")
      assert(a("links")("result").str == s"/v1/jobs/$id/result")
      assert(accepted.header("location").contains(s"/v1/jobs/$id"))
      assert(accepted.header("idempotent-replay").isEmpty)
      assert(accepted.header("x-request-id").nonEmpty && accepted.header("x-trace-id").nonEmpty)

      val running = awaitJob(rig, id, Set("RUNNING"))
      assert(running.status == 200, running.body)
      val j = running.json
      val qid = queryIdOf(rig, "alice", "async-key-0001")
      assert(j("status").str == "RUNNING" && j("jobId").str == id)
      assert(j("queryId").str == qid && qid.startsWith("qi:v1:") && qid != id)
      assert(j("createdAt").str.endsWith("Z") && j("updatedAt").str.endsWith("Z"))
      assert(!j.obj.contains("error"))
      // the stage comes from the stored session: the planner is gated, so the last stage is PLAN
      val staged = (1 to 50).iterator
        .map { _ =>
          val s = get(rig, s"/v1/jobs/$id").json("stage")
          if s == ujson.Null then Thread.sleep(100)
          s
        }
        .find(_ != ujson.Null)
      assert(staged.contains(ujson.Str("PLAN")), staged.toString)
      assert(j("links")("result").str == s"/v1/jobs/$id/result")

      // the result of a job that is not finished: 202 with the job state and a poll hint
      val early = get(rig, s"/v1/jobs/$id/result")
      assert(early.status == 202, early.body)
      assert(early.json("status").str == "RUNNING")
      assert(early.header("retry-after").contains("1"))

      gate.countDown()
      val done = awaitJob(rig, id, Set("COMPLETED"))
      assert(done.json("status").str == "COMPLETED", done.body)
      assert(!done.json.obj.contains("error"))

      val result = get(rig, s"/v1/jobs/$id/result")
      assert(result.status == 200, result.body)
      val r = result.json
      assert(r("status").str == "ANSWERED" && r("queryId").str == qid)
      assert(done.json("queryId").str == qid && done.json("jobId").str == id)
      assert(r("claims").arr.forall(_("evidenceIds").arr.nonEmpty))
      assert(r("verificationStatus").str == "VERIFIED")
      assert(rig.plannerLlm.calls.get == 1 && rig.synthLlm.calls.get == 1)
    }
  }

  test("the answer of an async job equals the answer of the same question asked synchronously") {
    // one frozen clock, so both sessions have one creation time and so one query ID
    withRig(new Rig(clock = new FixedEpochClock)) { sync =>
      withRig(new Rig(clock = new FixedEpochClock)) { async =>
        val expected = answered(sync, "same-key-0001")
        val id = postAsync(async, CommunityQuestion, "same-key-0001").json("jobId").str
        awaitJob(async, id, Set("COMPLETED"))
        assert(get(async, s"/v1/jobs/$id/result").json == expected)
      }
    }
  }

  test("a job that waits behind a busy worker is QUEUED, and both finish") {
    val env = Map(
      "SCHOLARCHAIN_SERVICES_ASYNC_WORKERS" -> "1",
      "SCHOLARCHAIN_SERVICES_ASYNC_QUEUE_CAPACITY" -> "4"
    )
    withRig(new Rig(env)) { rig =>
      val gate = new CountDownLatch(1)
      rig.plannerLlm.gate = Some(gate)
      val first = postAsync(rig, CommunityQuestion, "queued-key-0001").json("jobId").str
      awaitJob(rig, first, Set("RUNNING"))
      val second = postAsync(rig, VariantQuestion, "queued-key-0002")
      assert(second.status == 202 && second.json("status").str == "QUEUED", second.body)
      val id2 = second.json("jobId").str

      // the second job has no session yet: the board answers, scoped to its owner
      val queued = get(rig, s"/v1/jobs/$id2")
      assert(queued.status == 200 && queued.json("status").str == "QUEUED", queued.body)
      assert(queued.json("stage") == ujson.Null)
      assert(queued.json("jobId").str == id2 && queued.json("queryId") == ujson.Null)
      assertTypedError(get(rig, s"/v1/jobs/$id2", auth = CarolKey), 404, "NOT_FOUND")
      assert(get(rig, s"/v1/jobs/$id2/result").status == 202)

      gate.countDown()
      val done1 = awaitJob(rig, first, Set("COMPLETED", "FAILED"))
      assert(done1.json("status").str == "COMPLETED", done1.body)
      val done2 = awaitJob(rig, id2, Set("COMPLETED", "FAILED"))
      assert(done2.json("status").str == "COMPLETED", done2.body)
      assert(get(rig, s"/v1/jobs/$id2/result").status == 200)
    }
  }

  test("a repeat of an async request names the same job and runs nothing again") {
    withRig(new Rig()) { rig =>
      val first = postAsync(rig, CommunityQuestion, "repeat-async-0001")
      val id = first.json("jobId").str
      awaitJob(rig, id, Set("COMPLETED"))
      val again = postAsync(rig, CommunityQuestion, "repeat-async-0001")
      assert(again.status == 202, again.body)
      assert(again.json("jobId").str == id && again.json("status").str == "COMPLETED")
      val qid = queryIdOf(rig, "alice", "repeat-async-0001")
      assert(again.json("queryId").str == qid && qid != id, "a repeat carries the stored query ID")
      assert(again.header("idempotent-replay").contains("true"))
      assert(rig.plannerLlm.calls.get == 1 && rig.synthLlm.calls.get == 1)
    }
  }

  test("an async request with another body under the same key is 409 and nothing runs") {
    withRig(new Rig()) { rig =>
      val id = postAsync(rig, CommunityQuestion, "conflict-async-0001").json("jobId").str
      awaitJob(rig, id, Set("COMPLETED"))
      val clash = postAsync(rig, SecondQuestion, "conflict-async-0001")
      val e = assertTypedError(clash, 409, "IDEMPOTENCY_CONFLICT")
      assert(e("queryId").str == queryIdOf(
        rig,
        "alice",
        "conflict-async-0001"
      ) && e("queryId").str != id)
      assert(rig.plannerLlm.calls.get == 1)
    }
  }

  test(
    "a full queue refuses an async request with 503 OVERLOADED, and the refused job is unknown"
  ) {
    val env = Map(
      "SCHOLARCHAIN_SERVICES_ASYNC_WORKERS" -> "1",
      "SCHOLARCHAIN_SERVICES_ASYNC_QUEUE_CAPACITY" -> "1"
    )
    withRig(new Rig(env)) { rig =>
      val gate = new CountDownLatch(1)
      rig.plannerLlm.gate = Some(gate)
      try
        val a = postAsync(rig, CommunityQuestion, "full-key-0001")
        awaitJob(rig, a.json("jobId").str, Set("RUNNING"))
        val b = postAsync(rig, CommunityQuestion, "full-key-0002")
        assert(a.status == 202 && b.status == 202)
        val c = postAsync(rig, CommunityQuestion, "full-key-0003")
        assertTypedError(c, 503, "OVERLOADED")
        assert(c.header("retry-after").nonEmpty)
        assertTypedError(
          get(rig, s"/v1/jobs/${sessionIdOf("alice", "full-key-0003")}"),
          404,
          "NOT_FOUND"
        )
        assert(rig.composition.board.size == 2, "the board holds the accepted jobs only")
      finally gate.countDown()
      awaitJob(rig, sessionIdOf("alice", "full-key-0002"), Set("COMPLETED"))
      assert(rig.composition.board.size == 0, "finished jobs leave the board")
    }
  }

  test("a sync request whose wait is 0 always returns a job reference") {
    withRig(new Rig(Map("SCHOLARCHAIN_SERVICES_SYNC_WAIT_MS" -> "0"))) { rig =>
      val gate = new CountDownLatch(1)
      rig.plannerLlm.gate = Some(gate)
      val r = Http.post(rig, CommunityQuestion, "zero-wait-0001")
      assert(r.status == 202, r.body)
      gate.countDown()
      val id = r.json("jobId").str
      assert(awaitJob(rig, id, Set("COMPLETED")).json("status").str == "COMPLETED")
      assert(get(rig, s"/v1/jobs/$id/result").status == 200)
    }
  }

  test("failures are typed: an unsupported constraint, and an abstention that is a result") {
    withRig(new Rig()) { rig =>
      val unsupported = postAsync(rig, InstitutionQuestion, "failed-key-0001").json("jobId").str
      val job = awaitJob(rig, unsupported, Set("FAILED"))
      assert(job.json("status").str == "FAILED", job.body)
      assert(job.json("error")("code").str == "UNSUPPORTED_CONSTRAINT")
      assert(job.json("error")("reasonCode").str.nonEmpty)
      val result = get(rig, s"/v1/jobs/$unsupported/result")
      val e = assertTypedError(result, 422, "UNSUPPORTED_CONSTRAINT")
      val unsupportedQid = queryIdOf(rig, "alice", "failed-key-0001")
      assert(e("queryId").str == unsupportedQid && unsupportedQid != unsupported)
      assert(job.json("jobId").str == unsupported && job.json("queryId").str == unsupportedQid)

      val abstained = postAsync(rig, UnknownNamesQuestion, "failed-key-0002").json("jobId").str
      val j2 = awaitJob(rig, abstained, Set("FAILED"))
      assert(j2.json("error")("code").str == "NO_ANSWER")
      val r2 = get(rig, s"/v1/jobs/$abstained/result")
      assert(r2.status == 200 && r2.json("status").str == "ABSTAINED", r2.body)
      assert(r2.json("abstention")("reasonCode") == j2.json("error")("reasonCode"))
      val abstainedQid = queryIdOf(rig, "alice", "failed-key-0002")
      assert(r2.json("queryId").str == abstainedQid && abstainedQid != abstained)
      assert(j2.json("queryId").str == abstainedQid && j2.json("jobId").str == abstained)
    }
  }

  test("every job read is scoped to the caller: another principal's job is 404") {
    withRig(new Rig()) { rig =>
      val id = postAsync(rig, CommunityQuestion, "scope-key-0001").json("jobId").str
      awaitJob(rig, id, Set("COMPLETED"))
      // carol holds the same permissions as alice and still sees nothing of alice's
      assertTypedError(get(rig, s"/v1/jobs/$id", auth = CarolKey), 404, "NOT_FOUND")
      assertTypedError(get(rig, s"/v1/jobs/$id/result", auth = CarolKey), 404, "NOT_FOUND")
      // the answer for a job that does not exist and the answer for one that is not yours is one
      val unknown =
        get(rig, s"/v1/jobs/${sessionIdOf("alice", "never-used-0001")}", auth = CarolKey)
      assert(unknown.json("error").obj.keySet == Set("code", "message", "traceId", "requestId"))
      assert(unknown.json("error")("message") ==
        get(rig, s"/v1/jobs/$id", auth = CarolKey).json("error")("message"))
      // a key that may not query cannot read jobs (403), and no key is 401
      assertTypedError(get(rig, s"/v1/jobs/$id", auth = ReadOnlyKey), 403, "FORBIDDEN")
      assertTypedError(Http.send(rig.base, "GET", s"/v1/jobs/$id"), 401, "UNAUTHORIZED")
      // alice still reads her own
      assert(get(rig, s"/v1/jobs/$id").status == 200)
    }
  }

  test("a malformed job ID is 400 and an unknown one is 404, with no store read for the first") {
    withRig(new Rig()) { rig =>
      val before = rig.faultyDynamo.totalCalls
      assertTypedError(get(rig, "/v1/jobs/not-a-job"), 400, "VALIDATION_FAILED")
      assertTypedError(get(rig, "/v1/jobs/not-a-job/result"), 400, "VALIDATION_FAILED")
      assert(rig.faultyDynamo.totalCalls == before)
      assertTypedError(
        get(rig, s"/v1/jobs/${sessionIdOf("alice", "ghost-0001")}"),
        404,
        "NOT_FOUND"
      )
    }
  }

  test("a job past its retention is 410 EXPIRED for its owner and 404 for anyone else") {
    val clock = new ManualClock()
    withRig(new Rig(clock = clock)) { rig =>
      val id = postAsync(rig, CommunityQuestion, "expire-key-0001").json("jobId").str
      awaitJob(rig, id, Set("COMPLETED"))
      clock.advance(25 * HoursInMs)
      assertTypedError(get(rig, s"/v1/jobs/$id"), 410, "EXPIRED")
      assertTypedError(get(rig, s"/v1/jobs/$id/result"), 410, "EXPIRED")
      assertTypedError(get(rig, s"/v1/jobs/$id", auth = CarolKey), 404, "NOT_FOUND")
    }
  }

  test("a job read fails closed with 503 and Retry-After when the table is down or hangs") {
    withRig(new Rig()) { rig =>
      val id = postAsync(rig, CommunityQuestion, "down-key-0001").json("jobId").str
      awaitJob(rig, id, Set("COMPLETED"))
      rig.faultyDynamo.failAll = true
      Vector(s"/v1/jobs/$id", s"/v1/jobs/$id/result").foreach { path =>
        val r = get(rig, path)
        val e = assertTypedError(r, 503, "DOWNSTREAM_UNAVAILABLE")
        assert(r.header("retry-after").nonEmpty)
        assert(!r.body.contains("secret-downstream-detail"), "the store's message is not copied")
        assert(e("message").str.nonEmpty)
      }
    }
    val env = ShortTimeouts
    withRig(new Rig(env)) { rig =>
      val hang = new CountDownLatch(1)
      rig.faultyDynamo.hang = Some(hang)
      try
        val t0 = System.nanoTime()
        val r = get(rig, s"/v1/jobs/${sessionIdOf("alice", "hang-key-0001")}")
        assertTypedError(r, 503, "DOWNSTREAM_UNAVAILABLE")
        assert((System.nanoTime() - t0) / 1_000_000L < 5000, "the call timed out, it did not wait")
        assert(
          rig.composition.resilience.render().contains("timeouts_total{downstream=\"dynamo\"} ")
        )
      finally hang.countDown()
    }
  }
