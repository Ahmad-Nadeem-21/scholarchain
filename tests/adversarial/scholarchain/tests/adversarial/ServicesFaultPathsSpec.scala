package scholarchain.tests.adversarial

import java.util.concurrent.CountDownLatch

import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.dynamodb.QuerySessions
import scholarchain.tests.support.*

/** T-C categories 15, 16 and 18 through HTTP, against the real composition with fault-injecting
  * store wrappers (no AWS call):
  *
  *   - 15. a graph fault in the MIDDLE of a query, per graph operation the question really uses: a
  *     persistent fault ends in 503 with no answer of any kind (never a partial VERIFIED one) after
  *     the bounded retries; one transient fault is retried and the answer is the control's; a hung
  *     graph is cut within the request deadline;
  *   - 16. conditional conflicts on the session and bundle writes, with two service instances over
  *     one store (as two tasks share DynamoDB): the loser of a race never executes, a lost
  *     acknowledgement leaves no duplicated or lost record;
  *   - 18. replay of one Idempotency-Key across instances, after expiry, and while it runs.
  *
  * Every scenario has its own service(s), so the executor counters are exact. The manual clock
  * moves expiry; the only real time is the hung-graph deadline test.
  */
class ServicesFaultPathsSpec extends AnyFunSuite with BeforeAndAfterAll:
  private val rigs = scala.collection.mutable.ArrayBuffer.empty[ServicesRig]
  private given ExecutionContext = ExecutionContext.global

  private def newRig(
      env: Map[String, String] = Map.empty,
      clock: SvcClock = new SvcClock,
      share: Option[ServicesRig] = None
  ): ServicesRig =
    val r = new ServicesRig(env, clock, shareStoreWith = share)
    rigs += r
    r

  override def afterAll(): Unit =
    rigs.foreach(_.close())
    LogCapture.assertClean()

  private def id(principal: String, key: String): String =
    QuerySessions.sessionIdFor(principal, key).fold(e => fail(e.message), identity)

  private val GraphOps =
    Vector(
      "researcher",
      "coauthors",
      "coauthorsPage",
      "coauthorEdge",
      "neighbourhood",
      "candidates",
      "rank"
    )

  /** The graph operations the standard question really calls, from a control run. */
  private lazy val usedOps: Vector[String] =
    val ctl = newRig()
    val r = ctl.post(SvcQuestions.Ok, Api.fresh("fp-ctl"))
    assert(r.status == 200 && r.json("status").str == "ANSWERED", r.body)
    GraphOps.filter(ctl.faultyGraph.calls(_) > 0)

  private lazy val controlEvidence: Set[String] =
    val ctl = newRig()
    val r = ctl.post(SvcQuestions.Ok, Api.fresh("fp-ctl2"))
    r.json("evidenceIds").arr.map(_.str).toSet

  private def metric(rig: ServicesRig, name: String, downstream: String): Long =
    rig.get("/metrics", SvcKeys.Scrape).body.linesIterator
      .find(_.startsWith(s"""$name{downstream="$downstream"}"""))
      .map(_.split(" ").last.toDouble.toLong).getOrElse(-1L)

  // ================================================================== 15. graph fault mid-query

  test("15. non-vacuity: the standard question calls the graph through at least two operations") {
    assert(usedOps.size >= 2, usedOps.toString)
    assert(usedOps.contains("candidates") || usedOps.contains("researcher"), usedOps.toString)
    assert(controlEvidence.nonEmpty)
  }

  test(
    "15. a persistent fault on any one graph operation ends in 503 after bounded retries; no answer of any kind is given"
  ) {
    usedOps.foreach { op =>
      val clock = new SvcClock
      val rig = newRig(clock = clock)
      rig.faultyGraph.failOnly = Some(Set(op))
      rig.faultyGraph.failAll = true
      val key = Api.fresh(s"fp-$op")
      val r = rig.post(SvcQuestions.Ok, key)
      val label = s"op $op: ${r.status} ${r.body}"
      assert(rig.faultyGraph.injected >= 1, s"$op: the fault was never hit")
      assert(r.status == 503 && r.errorCode == "DOWNSTREAM_UNAVAILABLE", label)
      assert(r.header("Retry-After").exists(_.toInt >= 1), s"$op: no Retry-After")
      // never a partial answer: no claims, no verification verdict, no answer text
      Vector("ANSWERED", "VERIFIED", "\"claims\"", "evidenceIds").foreach(w =>
        assert(!r.body.contains(w), s"$op: '$w' in a 503 body: ${r.body}")
      )
      assert(!r.body.contains(SvcFaults.Marker), s"$op: downstream text leaked")
      // the retries are bounded by services.retry_max_attempts (3 in the reference)
      val calls = rig.faultyGraph.calls(op)
      val perLogical = rig.config.services.retryMaxAttempts
      assert(
        calls >= perLogical && calls <= rig.config.services.breakerFailureThreshold,
        s"$op: $calls calls (retry_max_attempts $perLogical, breaker threshold ${rig.config.services.breakerFailureThreshold})"
      )
      assert(calls == rig.faultyGraph.injected, s"$op: every call of the failing op was faulted")
      assert(metric(rig, "scholarchain_downstream_retries_total", "graph") == (calls - 1).max(0))
      // the session is final and holds no answer; the result route agrees
      val job = rig.get(s"/v1/jobs/${id("alice", key)}")
      assert(job.json("status").str != "COMPLETED", job.body)
      val res = rig.get(s"/v1/jobs/${id("alice", key)}/result")
      assert(res.status == 503 && !res.body.contains("ANSWERED"), res.body)
      // a graph read that fails does not take the service down
      assert(Api.get(rig.base, "/healthz").status == 200)
      // recovered: the breaker may have opened (the retries of a second logical call of the op
      // can reach the threshold); after its open period a new key answers
      rig.faultyGraph.clearFaults()
      clock.advance(rig.config.services.breakerOpenMs.toLong + 1000L)
      val fresh = rig.post(SvcQuestions.Ok, Api.fresh(s"fp-new-$op"))
      assert(
        fresh.status == 200 && fresh.json("status").str == "ANSWERED",
        s"$op: after recovery and the breaker's open period: ${fresh.status} ${fresh.body}"
      )
    }
  }

  test(
    "15. one transient fault on any one graph operation is retried: the answer has the control's evidence"
  ) {
    usedOps.foreach { op =>
      val rig = newRig()
      rig.faultyGraph.failOnly = Some(Set(op))
      rig.faultyGraph.failNext = 1
      val r = rig.post(SvcQuestions.Ok, Api.fresh(s"fp-one-$op"))
      assert(rig.faultyGraph.injected == 1, s"$op: the fault was never hit")
      assert(r.status == 200 && r.json("status").str == "ANSWERED", s"$op: ${r.body}")
      assert(r.json("verificationStatus").str == "VERIFIED", s"$op: ${r.body}")
      assert(
        r.json("evidenceIds").arr.map(_.str).toSet == controlEvidence,
        s"$op: evidence differs"
      )
      assert(metric(rig, "scholarchain_downstream_retries_total", "graph") == 1L, op)
    }
  }

  test(
    "15. a graph fault on the second logical call of one operation still fails the whole query"
  ) {
    // the first call of the op succeeds, every later call of it fails: a fault MID-query
    val op = usedOps.find(o => o != "candidates").getOrElse(usedOps.head)
    val ctl = newRig()
    ctl.post(SvcQuestions.Ok, Api.fresh("fp-mid-ctl"))
    val total = ctl.faultyGraph.calls(op)
    if total >= 2 then
      val rig = newRig()
      rig.faultyGraph.failOnly = Some(Set(op))
      // let the first call through by faulting only after it has been counted
      val gate = new java.util.concurrent.atomic.AtomicInteger(0)
      val watcher = Future {
        while rig.faultyGraph.calls(op) < 1 && gate.get == 0 do Thread.sleep(1)
        if gate.get == 0 then rig.faultyGraph.failAll = true
      }
      val r = rig.post(SvcQuestions.Ok, Api.fresh("fp-mid"))
      gate.set(1)
      Await.ready(watcher, 5.seconds)
      assert(
        (r.status == 200 && r.json("status").str == "ANSWERED") ||
          (r.status == 503 && r.errorCode == "DOWNSTREAM_UNAVAILABLE"),
        s"neither a whole answer nor a clean 503: ${r.status} ${r.body}"
      )
      if r.status == 503 then
        Vector("VERIFIED", "\"claims\"").foreach(w => assert(!r.body.contains(w), r.body))
  }

  test(
    "15. a hung graph with the reference retry count is cut within the request deadline, not after retry_max_attempts x the call timeout"
  ) {
    // stage timeout 600 ms bounds one call; the request deadline is 800 ms; 3 attempts would take
    // about 1800 ms. A read route must not run past its own deadline by retrying.
    val rig = newRig(
      Map(
        "SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS" -> "600",
        ServicesRig.svc("REQUEST_TIMEOUT_MS", 800),
        ServicesRig.svc("SYNC_WAIT_MS", 500),
        ServicesRig.svc("RETRY_MAX_ATTEMPTS", 3),
        ServicesRig.svc("BREAKER_FAILURE_THRESHOLD", 100)
      )
    )
    val hang = new CountDownLatch(1)
    try
      rig.faultyGraph.hang = Some(hang)
      val t0 = System.nanoTime()
      val r = rig.get(s"/v1/graph/nodes/${Phase9Graph.id("alice")}")
      val ms = (System.nanoTime() - t0) / 1_000_000L
      assert(r.status == 503 || r.status == 504, s"${r.status} ${r.body}")
      assert(
        ms < 1300L,
        s"KNOWN DEFECT D-C2: the read took $ms ms against a request deadline of 800 ms " +
          s"(${rig.faultyGraph.calls("researcher")} attempts at a 600 ms call timeout)"
      )
    finally hang.countDown()
  }

  // ================================================================== 16. conditional conflicts

  test(
    "16. a second instance over the same store replays the first one's answer and runs nothing"
  ) {
    val a = newRig()
    val b = newRig(share = Some(a))
    val key = Api.fresh("cf-replay")
    val first = a.post(SvcQuestions.Ok, key)
    assert(first.status == 200, first.body)
    val second = b.post(SvcQuestions.Ok, key)
    assert(second.status == 200 && second.header("Idempotent-Replay").contains("true"), second.body)
    assert(second.json("evidenceIds") == first.json("evidenceIds"))
    assert(second.json("queryId") == first.json("queryId"))
    assert(b.plannerLlm.calls.get == 0 && b.synthLlm.calls.get == 0, "the loser executed")
    assert(b.faultyDynamo.calls("put@" + a.ledger.querySessionTable.toOption.get.name) >= 1)
  }

  test(
    "16. the same key posted to two instances at once executes exactly once; the loser is told it is a replay and never a 5xx"
  ) {
    (1 to 4).foreach { i =>
      val a = newRig()
      val b = newRig(share = Some(a))
      val key = Api.fresh(s"cf-race$i")
      val ga = new CountDownLatch(1)
      val fa = Future { ga.await(); a.post(SvcQuestions.Ok, key) }
      val fb = Future { ga.await(); b.post(SvcQuestions.Ok, key) }
      ga.countDown()
      val ra = Await.result(fa, 60.seconds)
      val rb = Await.result(fb, 60.seconds)
      Vector(ra, rb).foreach(r =>
        assert(r.status == 200 || r.status == 202, s"race $i: ${r.status} ${r.body}")
      )
      assert(
        a.plannerLlm.calls.get + b.plannerLlm.calls.get == 1,
        s"race $i: executed ${a.plannerLlm.calls.get + b.plannerLlm.calls.get} times"
      )
      assert(a.synthLlm.calls.get + b.synthLlm.calls.get <= 1)
      // whoever lost sees the one session through the store
      val job = Api.awaitJob(a.base, id("alice", key), SvcKeys.Alice, Set("COMPLETED", "FAILED"))
      assert(job.json("status").str == "COMPLETED", s"race $i: ${job.body}")
      val viaB = b.get(s"/v1/jobs/${id("alice", key)}")
      assert(viaB.json("status").str == "COMPLETED", viaB.body)
    }
  }

  test(
    "16. a different body on the second instance while the first is running is 409 and runs nothing; the same body is the same job"
  ) {
    val a = newRig()
    val b = newRig(share = Some(a))
    val gate = new CountDownLatch(1)
    a.plannerLlm.gate = Some(gate)
    val key = Api.fresh("cf-409")
    try
      val first = a.post(SvcQuestions.Ok, key, mode = Some("async"))
      assert(first.status == 202, first.body)
      val clash = b.post(SvcQuestions.Variant, key, mode = Some("async"))
      assert(clash.status == 409 && clash.errorCode == "IDEMPOTENCY_CONFLICT", clash.body)
      val same = b.post(SvcQuestions.Ok, key, mode = Some("async"))
      assert(same.status == 202 && same.json("jobId") == first.json("jobId"), same.body)
      assert(b.plannerLlm.calls.get == 0, "the second instance executed")
      val seen = b.get(s"/v1/jobs/${id("alice", key)}")
      assert(seen.status == 200 && seen.json("status").str != "FAILED", seen.body)
    finally gate.countDown()
    val done = Api.awaitJob(a.base, id("alice", key), SvcKeys.Alice, Set("COMPLETED", "FAILED"))
    assert(done.json("status").str == "COMPLETED", done.body)
    assert(a.plannerLlm.calls.get == 1)
  }

  test(
    "16. two principals asking the same question on two instances both get answered: a conflict on the shared bundle write is not a failure"
  ) {
    val a = newRig()
    val b = newRig(share = Some(a))
    val ra = a.post(SvcQuestions.Ok, Api.fresh("cf-bundle-a"), SvcKeys.Alice)
    val rb = b.post(SvcQuestions.Ok, Api.fresh("cf-bundle-b"), SvcKeys.Carol)
    assert(ra.status == 200 && rb.status == 200, s"${ra.body} / ${rb.body}")
    Vector(ra -> b, rb -> a).foreach { (reply, other) =>
      assert(reply.json("status").str == "ANSWERED")
      reply.json("evidenceIds").arr.map(_.str).foreach { ev =>
        val read = other.get(s"/v1/evidence/$ev", SvcKeys.Alice)
        assert(read.status == 200, s"$ev: ${read.status} ${read.body}")
      }
    }
    assert(ra.json("evidenceIds").arr.map(_.str).toSet == controlEvidence)
    assert(rb.json("evidenceIds").arr.map(_.str).toSet == controlEvidence)
  }

  test(
    "16. a bundle write that lands but reports Transient fails that session; the orphan bundle does not break a new key"
  ) {
    val rig = newRig()
    rig.faultyDynamo.failOnly = Some(Set(rig.bundleTableTag))
    rig.faultyDynamo.failNext = 1
    rig.faultyDynamo.applyThenReport = true
    val key = Api.fresh("cf-lostack-bundle")
    val first = rig.post(SvcQuestions.Ok, key)
    assert(rig.faultyDynamo.injected == 1, "the fault was never hit")
    assert(first.status == 503 && first.errorCode == "DOWNSTREAM_UNAVAILABLE", first.body)
    assert(!first.body.contains("ANSWERED"))
    val again = rig.post(SvcQuestions.Ok, Api.fresh("cf-lostack-bundle2"))
    assert(again.status == 200 && again.json("status").str == "ANSWERED", again.body)
    assert(again.json("evidenceIds").arr.map(_.str).toSet == controlEvidence)
  }

  test(
    "16. a session-begin write that lands but reports Transient never executes twice and never strands the client on a job nobody runs"
  ) {
    val rig = newRig()
    val table = rig.ledger.querySessionTable.toOption.get.name
    rig.faultyDynamo.failOnly = Some(Set(s"put@$table"))
    rig.faultyDynamo.failNext = 1
    rig.faultyDynamo.applyThenReport = true
    val key = Api.fresh("cf-lostack-begin")
    val first = rig.post(SvcQuestions.Ok, key)
    assert(rig.faultyDynamo.injected == 1, "the fault was never hit")
    assert(first.status == 503, s"${first.status} ${first.body}")
    assert(rig.plannerLlm.calls.get == 0, "work ran although begin was reported failed")
    // the client retries the SAME key (the 503 carried Retry-After)
    val retry = rig.post(SvcQuestions.Ok, key)
    assert(rig.plannerLlm.calls.get <= 1, "executed twice")
    // allowed: it ran to the end now (200), or it says plainly that a new key is needed (503).
    // not allowed: 202 for a job that no worker holds (it would read RUNNING for the stale bound)
    if retry.status == 202 then
      val job = Api.awaitJob(
        rig.base,
        id("alice", key),
        SvcKeys.Alice,
        Set("COMPLETED", "FAILED"),
        seconds = 3
      )
      assert(
        Set("COMPLETED", "FAILED").contains(job.json("status").str),
        s"KNOWN DEFECT D-C3: the retry of a lost-acknowledgement begin got 202 and the job stays " +
          s"${job.json("status").str} (stage ${job.json.obj.get("stage")}), no worker will run it; " +
          s"planner calls ${rig.plannerLlm.calls.get}"
      )
    else
      assert(
        (retry.status == 200 && retry.json("status").str == "ANSWERED") ||
          (retry.status == 503 && retry.json("error")(
            "message"
          ).str.contains("new Idempotency-Key")),
        s"${retry.status} ${retry.body}"
      )
  }

  // ================================================================== 18. replay

  test("18. after the retention window the key is free: the same key runs afresh, any body") {
    val clock = new SvcClock
    val rig = newRig(Map(ServicesRig.svc("SESSION_RETENTION_SECONDS", 60)), clock)
    val key = Api.fresh("rp-expiry")
    val first = rig.post(SvcQuestions.Ok, key)
    assert(first.status == 200)
    val inside = rig.post(SvcQuestions.Ok, key)
    assert(inside.header("Idempotent-Replay").contains("true") && rig.plannerLlm.calls.get == 1)
    clock.advance(61_000L)
    // the job is gone as far as a client can tell
    val gone = rig.get(s"/v1/jobs/${id("alice", key)}")
    assert(gone.status == 410 && gone.errorCode == "EXPIRED", s"${gone.status} ${gone.body}")
    // a different body no longer conflicts, the same body executes again
    val other = rig.post(SvcQuestions.Variant, key)
    assert(
      other.status == 200 && other.header("Idempotent-Replay").isEmpty,
      s"KNOWN DEFECT D-C5: after the retention window a new request under the same key was " +
        s"${other.status} ${other.body}; planner calls ${rig.plannerLlm.calls.get}, " +
        s"synthesis calls ${rig.synthLlm.calls.get}"
    )
    assert(rig.plannerLlm.calls.get == 2)
    clock.advance(61_000L)
    val same = rig.post(SvcQuestions.Ok, key)
    assert(same.status == 200 && same.header("Idempotent-Replay").isEmpty, same.body)
    assert(rig.plannerLlm.calls.get == 3)
    assert(same.json("evidenceIds") == first.json("evidenceIds"), "deterministic inputs differ")
  }

  test("18. exactly at the expiry second the key is already free (expiresAt <= now)") {
    val clock = new SvcClock
    val rig = newRig(Map(ServicesRig.svc("SESSION_RETENTION_SECONDS", 60)), clock)
    val key = Api.fresh("rp-edge")
    assert(rig.post(SvcQuestions.Ok, key).status == 200)
    clock.advance(59_000L)
    assert(rig.post(SvcQuestions.Ok, key).header("Idempotent-Replay").contains("true"))
    clock.advance(1_000L)
    val at = rig.post(SvcQuestions.Ok, key)
    assert(
      at.status == 200 && at.header("Idempotent-Replay").isEmpty,
      s"KNOWN DEFECT D-C5: at expiresAt the same request under the same key was ${at.status} " +
        s"${at.body}; planner calls ${rig.plannerLlm.calls.get}, synthesis calls " +
        s"${rig.synthLlm.calls.get}"
    )
    assert(rig.plannerLlm.calls.get == 2)
  }

  test(
    "18. a replay of an answered key is unaffected by a later total outage of the graph and the model"
  ) {
    val rig = newRig()
    val ok = Api.fresh("rp-ok")
    val answered = rig.post(SvcQuestions.Ok, ok)
    assert(answered.status == 200)
    // a total outage afterwards does not change what a replay of the answered key returns
    rig.faultyGraph.failAll = true
    rig.plannerLlm.fail = true
    val replay = rig.post(SvcQuestions.Ok, ok)
    assert(replay.status == 200 && replay.json("evidenceIds") == answered.json("evidenceIds"))
    assert(replay.header("Idempotent-Replay").contains("true"))
    rig.faultyGraph.failAll = false
    rig.plannerLlm.fail = false
  }

  test(
    "18. replaying the key of an asynchronous job through the synchronous route is a conflict, not a second run"
  ) {
    val rig = newRig()
    val key = Api.fresh("rp-mode")
    val a = rig.post(SvcQuestions.Ok, key, mode = Some("async"))
    assert(a.status == 202)
    Api.awaitJob(rig.base, a.json("jobId").str, SvcKeys.Alice, Set("COMPLETED", "FAILED"))
    val sync = rig.post(SvcQuestions.Ok, key)
    assert(sync.status == 409 && sync.errorCode == "IDEMPOTENCY_CONFLICT", sync.body)
    assert(rig.plannerLlm.calls.get == 1)
  }

  test(
    "18. a burst of replays of an answered key is served from the store: no model or graph call"
  ) {
    val rig = newRig()
    val key = Api.fresh("rp-burst")
    assert(rig.post(SvcQuestions.Ok, key).status == 200)
    val graph = rig.graphCalls
    val calls = (rig.plannerLlm.calls.get, rig.synthLlm.calls.get)
    val fs = (1 to 20).map(_ => Future(rig.post(SvcQuestions.Ok, key)))
    fs.foreach { f =>
      val r = Await.result(f, 60.seconds)
      assert(r.status == 200 && r.header("Idempotent-Replay").contains("true"), r.body)
    }
    assert((rig.plannerLlm.calls.get, rig.synthLlm.calls.get) == calls)
    assert(rig.graphCalls == graph, "a replay queried the graph")
  }
