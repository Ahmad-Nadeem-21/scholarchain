package scholarchain.tests.adversarial

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.ServicesConfig
import scholarchain.storage.dynamodb.{QuerySessions, SessionLookup, SessionRecord, SessionStatus}
import scholarchain.tests.support.*

/** T2, review findings F1 and F2 through HTTP. A store write fails at each pipeline write point
  * (the plan, the evidence bundle, the answer). The session must end FAILED with the reason
  * `STORE_UNAVAILABLE`, a repeat of the same Idempotency-Key must be told to use a new one (never
  * handed a 202 to a job that cannot finish), and a new key must work once the store is back. When
  * the best-effort terminal write fails too, the instance that ran the job still reads FAILED (its
  * board), and another instance over the same store reads RUNNING until the stale bound and FAILED
  * `STALE_SESSION` after it. A stage write that lands but reports Transient must not turn an answer
  * into a failure. Every test has a control that shows the fault was really hit and that the same
  * flow without it succeeds. The clock is moved by the test, never waited for.
  */
class ServicesStoreFailureSpec extends AnyFunSuite with BeforeAndAfterAll:
  private val rigs = scala.collection.mutable.ArrayBuffer.empty[ServicesRig]

  private def newRig(
      clock: SvcClock = new SvcClock,
      share: Option[ServicesRig] = None
  ): ServicesRig =
    val r = new ServicesRig(clock = clock, shareStoreWith = share)
    rigs += r
    r

  override def afterAll(): Unit =
    rigs.foreach(_.close())
    LogCapture.assertClean()

  private val NewKeyText = "use a new Idempotency-Key"

  /** A write point of the pipeline: the `failOnly` tags that fail it and the stage the session
    * reports when the run stops there (the stage is written before the work of that stage).
    */
  private final case class Point(name: String, stuckStage: String, tags: ServicesRig => Set[String])

  private val Points = Vector(
    Point("plan", "PLAN", _ => Set("update:plan")),
    Point("bundle", "RETRIEVE", r => Set(r.bundleTableTag)),
    Point("answer", "VERIFY", _ => Set("update:answer"))
  )

  private def jobId(key: String): String =
    QuerySessions.sessionIdFor("alice", key).fold(e => fail(e.message), identity)

  private def session(rig: ServicesRig, clock: SvcClock, key: String): SessionRecord =
    QuerySessions
      .get(rig.dynamo, rig.ledger, jobId(key), clock.epochMillis() / 1000L)
      .fold(e => fail(e.message), identity) match
      case SessionLookup.Live(r) => r
      case other => fail(s"no live session for $key: $other")

  private def job(rig: ServicesRig, key: String): Reply = rig.get(s"/v1/jobs/${jobId(key)}")

  private def result(rig: ServicesRig, key: String): Reply =
    rig.get(s"/v1/jobs/${jobId(key)}/result")

  /** 503 DOWNSTREAM_UNAVAILABLE that tells the client to use a new key; nothing downstream shown.
    */
  private def assertNewKey(label: String, r: Reply): Unit =
    assert(
      r.status == 503 && r.errorCode == "DOWNSTREAM_UNAVAILABLE",
      s"$label: ${r.status} ${r.body}"
    )
    assert(
      r.json("error")("message").str.contains(NewKeyText),
      s"$label: no new-key text: ${r.body}"
    )
    assert(!r.body.contains(SvcFaults.Marker), s"$label: downstream text leaked: ${r.body}")

  private def assertFailedJob(label: String, r: Reply, reason: String): Unit =
    assert(r.status == 200 && r.json("status").str == "FAILED", s"$label: ${r.status} ${r.body}")
    assert(
      r.json("error")("code").str == "DOWNSTREAM_UNAVAILABLE" &&
        r.json("error")("reasonCode").str == reason,
      s"$label: ${r.body}"
    )
    assert(!r.body.contains(SvcFaults.Marker), s"$label: downstream text leaked: ${r.body}")

  private def staleBoundSeconds(c: ServicesConfig): Long =
    val pipelineMs = 4L * c.runtime.structuredOutputMaxAttempts * c.runtime.stageTimeoutMs
    val s = (2L * (pipelineMs + c.services.requestTimeoutMs) + 999L) / 1000L
    math.min(c.services.sessionRetentionSeconds.toLong, s)

  /** One query, synchronous or asynchronous; the reply of the sync POST, or the final job. */
  private def run(rig: ServicesRig, key: String, mode: String): Reply =
    if mode == "sync" then rig.post(SvcQuestions.Ok, key)
    else
      val a = rig.post(SvcQuestions.Ok, key, mode = Some("async"))
      assert(a.status == 202, a.body)
      Api.awaitJob(rig.base, a.json("jobId").str, SvcKeys.Alice, Set("COMPLETED", "FAILED"))

  /** A repeat of the same request (the mode is part of the request, so the same mode). */
  private def repeat(rig: ServicesRig, key: String, mode: String): Reply =
    rig.post(SvcQuestions.Ok, key, mode = if mode == "async" then Some("async") else None)

  // ---------------------------------------------------------------- a write fails

  for
    p <- Points
    mode <- Vector("sync", "async")
  do
    test(s"F1/F2: the $mode query ends FAILED STORE_UNAVAILABLE when the ${p.name} write fails; " +
      "the key is not poisoned and a new key works") {
      // control: the same flow without the fault is answered
      val ok = newRig()
      val c = run(ok, Api.fresh("sf-ctl"), mode)
      if mode == "sync" then assert(c.status == 200 && c.json("status").str == "ANSWERED", c.body)
      else assert(c.json("status").str == "COMPLETED", c.body)
      assert(ok.faultyDynamo.injected == 0)

      val clock = new SvcClock
      val rig = newRig(clock)
      rig.faultyDynamo.failOnly = Some(p.tags(rig))
      rig.faultyDynamo.failAll = true
      val key = Api.fresh(s"sf-${p.name}-$mode")
      val r = run(rig, key, mode)
      assert(rig.faultyDynamo.injected >= 1, "the write fault was never hit")
      if mode == "sync" then assertNewKey("first reply", r)
      else assertFailedJob("async job", r, "STORE_UNAVAILABLE")
      rig.faultyDynamo.clearFaults() // the store is back

      // the session itself is final: FAILED with the reason, written by the pipeline
      val s = session(rig, clock, key)
      assert(s.status == SessionStatus.Failed, s"session is ${s.status}")
      assert(s.failureCode.contains("STORE_UNAVAILABLE"), s"failure code ${s.failureCode}")
      assertFailedJob("job", job(rig, key), "STORE_UNAVAILABLE")
      assertNewKey("result", result(rig, key))

      // the same key again: a sync repeat is told to use a new key and never gets a 202; an
      // async repeat gets the same 503, or a 202 for a job that reads FAILED
      val again = repeat(rig, key, mode)
      if mode == "sync" then
        assert(again.status != 202, s"a 202 for a failed job: ${again.body}")
        assertNewKey("same key, sync", again)
      else if again.status == 202 then
        assertFailedJob("same key, async job", job(rig, key), "STORE_UNAVAILABLE")
      else assertNewKey("same key, async", again)

      // a new key runs to the end now that the store is back
      val k2 = Api.fresh(s"sf-new-${p.name}-$mode")
      val fresh = run(rig, k2, mode)
      if mode == "sync" then
        assert(fresh.status == 200 && fresh.json("status").str == "ANSWERED", fresh.body)
      else assert(fresh.json("status").str == "COMPLETED", fresh.body)
      assert(session(rig, clock, k2).status == SessionStatus.Answered)
    }

  // ---------------------------------------------------------------- the terminal write fails too

  for
    p <- Points
    mode <- Vector("sync", "async")
  do
    test(s"F2: $mode, ${p.name} write and the terminal write both fail: FAILED on the " +
      "instance that ran it; RUNNING elsewhere until the stale bound, then FAILED STALE_SESSION") {
      val clock = new SvcClock
      val rig1 = newRig(clock)
      val bound = staleBoundSeconds(rig1.config)
      assert(bound == 780L, s"the stale bound from configuration is $bound s")

      rig1.faultyDynamo.failOnly = Some(p.tags(rig1) + "update:failure")
      rig1.faultyDynamo.failAll = true
      val key = Api.fresh(s"sf2-${p.name}-$mode")
      val first = run(rig1, key, mode)
      if mode == "sync" then assertNewKey("first reply", first)
      else assertFailedJob("async job", first, "STORE_UNAVAILABLE")
      assert(rig1.faultyDynamo.calls("update:failure") >= 1, "no terminal write was attempted")
      assert(rig1.faultyDynamo.injected >= 2, "the write point and the terminal write must fail")
      rig1.faultyDynamo.clearFaults() // the store is back, but nothing ends the session now

      // non-vacuity: the stored session is stuck, not final
      val stuck = session(rig1, clock, key)
      assert(!stuck.status.isTerminal && stuck.failureCode.isEmpty, s"session is ${stuck.status}")
      assert(stuck.stage.map(_.wire).contains(p.stuckStage), s"stuck stage ${stuck.stage}")

      // the instance that ran it knows: FAILED from its board, with the stage the session reached
      val j1 = job(rig1, key)
      assertFailedJob("same instance", j1, "STORE_UNAVAILABLE")
      assert(j1.json("stage").str == p.stuckStage, j1.body)
      assertNewKey("same instance, result", result(rig1, key))
      assertNewKey("same instance, same key", repeat(rig1, key, mode))

      // another instance over the same store has no board: RUNNING before the bound
      val rig2 = newRig(clock, Some(rig1))
      val j2 = job(rig2, key)
      assert(j2.status == 200 && j2.json("status").str == "RUNNING", s"other instance: ${j2.body}")
      assert(j2.json("stage").str == p.stuckStage && j2.json.obj.get("error").isEmpty, j2.body)
      clock.advance(bound * 1000L) // exactly the bound: not yet stale (the rule is "longer than")
      val atBound = job(rig2, key)
      assert(atBound.json("status").str == "RUNNING", s"at the bound: ${atBound.body}")
      // a repeat of the key before the bound is a reference to a job that may still be running
      val early = repeat(rig2, key, mode)
      assert(early.status == 202, s"before the bound: ${early.status} ${early.body}")

      // past the bound the same job reads FAILED STALE_SESSION and the key is released
      clock.advance(1000L)
      assertFailedJob("other instance, past the bound", job(rig2, key), "STALE_SESSION")
      assertNewKey("other instance, result", result(rig2, key))
      assertNewKey("other instance, same key", repeat(rig2, key, mode))
      // the instance with the board keeps its own, more specific reason
      assertFailedJob("same instance, later", job(rig1, key), "STORE_UNAVAILABLE")

      // a new key works on either instance
      val ok = rig2.post(SvcQuestions.Ok, Api.fresh("sf2-new"))
      assert(ok.status == 200 && ok.json("status").str == "ANSWERED", ok.body)
    }

  // ---------------------------------------------------------------- a stage write lands, reports Transient

  for stage <- Vector("PLAN", "RETRIEVE", "SYNTHESIZE", "VERIFY") do
    test(s"F1: a $stage stage write that lands but reports Transient still ends ANSWERED (200)") {
      val clock = new SvcClock
      val rig = newRig(clock)
      rig.faultyDynamo.failOnly = Some(Set(s"update:stage:$stage"))
      rig.faultyDynamo.failAll = true
      rig.faultyDynamo.applyThenReport = true
      val key = Api.fresh(s"sf3-$stage")
      val r = rig.post(SvcQuestions.Ok, key)
      assert(r.status == 200 && r.json("status").str == "ANSWERED", s"${r.status} ${r.body}")
      // the fault was hit once; no stage is reported after a failed stage write
      assert(rig.faultyDynamo.injected == 1, s"injected ${rig.faultyDynamo.injected}")
      assert(rig.faultyDynamo.calls(s"update:stage:$stage") == 1)
      // the write really landed: the finished session reports that stage and nothing later
      val j = job(rig, key)
      assert(j.json("status").str == "COMPLETED" && j.json("stage").str == stage, j.body)
      assert(session(rig, clock, key).status == SessionStatus.Answered)

      // control: the same fault where the write does NOT land. The answer is the same, but the
      // session shows the stage before it, so the landed write above was not an accident
      val lost = newRig()
      lost.faultyDynamo.failOnly = Some(Set(s"update:stage:$stage"))
      lost.faultyDynamo.failAll = true
      val key2 = Api.fresh(s"sf3-lost-$stage")
      val r2 = lost.post(SvcQuestions.Ok, key2)
      assert(r2.status == 200 && r2.json("status").str == "ANSWERED", r2.body)
      assert(lost.faultyDynamo.injected == 1)
      val before = Vector("PLAN", "RETRIEVE", "SYNTHESIZE", "VERIFY").indexOf(stage) - 1
      val expected =
        if before < 0 then ujson.Null
        else ujson.Str(Vector("PLAN", "RETRIEVE", "SYNTHESIZE")(before))
      assert(job(lost, key2).json("stage") == expected, job(lost, key2).body)
    }

  test("F1: a landed-but-Transient stage write in an asynchronous query still ends COMPLETED") {
    val rig = newRig()
    rig.faultyDynamo.failOnly = Some(Set("update:stage:RETRIEVE"))
    rig.faultyDynamo.failAll = true
    rig.faultyDynamo.applyThenReport = true
    val key = Api.fresh("sf3-async")
    val a = rig.post(SvcQuestions.Ok, key, mode = Some("async"))
    assert(a.status == 202, a.body)
    val done =
      Api.awaitJob(rig.base, a.json("jobId").str, SvcKeys.Alice, Set("COMPLETED", "FAILED"))
    assert(done.json("status").str == "COMPLETED", done.body)
    assert(rig.faultyDynamo.injected == 1)
    val res = result(rig, key)
    assert(res.status == 200 && res.json("status").str == "ANSWERED", res.body)
  }
