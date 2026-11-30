package scholarchain.services

import java.util.concurrent.CountDownLatch

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.runtime.PortChange
import scholarchain.storage.StorageError

/** Port refresh driving (P-6): the scheduler ticks the refresher; ticks are driven by hand here. */
class RefreshSpec extends AnyFunSuite with SpecSupport:
  import TestKit.*
  import Calls.*

  private val intervalMs = 60000L // the reference default of services.port_refresh_interval_ms

  test("a tick before the interval does nothing; at the interval it reopens both ports") {
    val clock = new ManualClock()
    withRig(new Rig(clock = clock)) { rig =>
      assert(rig.graphOpenCount.get == 1, "the first open at start")
      assert(!rig.composition.scheduler.running, "tests do not start the timer")
      val early = rig.composition.scheduler.tickOnce()
      assert(early.graph == PortChange.NotAttempted && early.vector == PortChange.NotAttempted)
      clock.advance(intervalMs - 1)
      assert(!rig.composition.scheduler.tickOnce().attempted)
      assert(rig.graphOpenCount.get == 1)
      clock.advance(1)
      val due = rig.composition.scheduler.tickOnce()
      assert(due.attempted && rig.graphOpenCount.get == 2)
      assert(due.graph == PortChange.Unchanged(RunId), "same run, same generation")
      // the next one is a whole interval away again
      assert(!rig.composition.scheduler.tickOnce().attempted)
    }
  }

  test("the stale-run hint uses services.stale_refresh_min_gap_ms, and is rate limited") {
    val clock = new ManualClock()
    withRig(new Rig(clock = clock)) { rig =>
      val gap = rig.config.services.staleRefreshMinGapMs.toLong
      assert(gap == 5000L)
      // a graph read that ends "window not served" is a hint, not a fault
      rig.faultyGraph.failWith =
        Some(StorageError.WindowNotServed("2000-2004", RunId, Vector.empty))
      assert(get(rig, s"/v1/graph/nodes/${rid(1)}").status == 503)
      rig.faultyGraph.failWith = None
      clock.advance(gap - 1)
      assert(!rig.composition.scheduler.tickOnce().attempted, "inside the gap")
      clock.advance(1)
      val hinted = rig.composition.scheduler.tickOnce()
      assert(hinted.attempted && rig.graphOpenCount.get == 2, "reopened long before the interval")
      // the hint is spent: a tick one gap later does nothing
      clock.advance(gap)
      assert(!rig.composition.scheduler.tickOnce().attempted)
      // a transient error is not a stale hint
      rig.faultyGraph.failWith = Some(StorageError.Transient("blip"))
      get(rig, s"/v1/graph/nodes/${rid(1)}")
      rig.faultyGraph.failWith = None
      clock.advance(gap)
      assert(!rig.composition.scheduler.tickOnce().attempted)
    }
  }

  test(
    "a tick that swaps the run while a request is in flight leaves that request on its own run"
  ) {
    val clock = new ManualClock()
    withRig(new Rig(clock = clock)) { rig =>
      val newRun = "run:v1:" + "b" * 32
      val gate = new CountDownLatch(1)
      rig.plannerLlm.gate = Some(gate)
      val id = postAsync(rig, CommunityQuestion, "swap-key-0001").json("jobId").str
      awaitJob(rig, id, Set("RUNNING"))
      // RUNNING is set before the pipeline starts, so it does not mean the graph session is pinned.
      // The session is pinned before the planner call, and ScriptedLlm counts a call before it
      // blocks on the gate: wait for that call, so the request is really in flight on its run.
      val plannerDeadline = System.nanoTime() + 10_000_000_000L
      while rig.plannerLlm.calls.get < 1 && System.nanoTime() < plannerDeadline do
        Thread.sleep(10)
      assert(rig.plannerLlm.calls.get >= 1, "the pipeline did not reach the planner call in 10 s")

      rig.graphRunId = newRun
      clock.advance(intervalMs)
      val tick = rig.composition.scheduler.tickOnce()
      assert(tick.graph == PortChange.Swapped(RunId, newRun), tick.toString)

      gate.countDown()
      awaitJob(rig, id, Set("COMPLETED"))
      val inFlightReply = get(rig, s"/v1/jobs/$id/result")
      assert(
        inFlightReply.status == 200 && inFlightReply.json("status").str == "ANSWERED",
        inFlightReply.body
      )
      val inFlight = inFlightReply.json
      assert(inFlight("provenance")("runId").str == RunId, "the request kept the run it started on")
      val cited = inFlight("evidenceIds").arr.map(_.str).toVector
      cited.foreach(e =>
        assert(get(rig, s"/v1/evidence/$e").json("provenance")("runId").str == RunId)
      )

      // the next request is on the new run
      val next = Http.post(rig, VariantQuestion, "swap-key-0002")
      assert(next.status == 200, next.body)
      assert(next.json("provenance")("runId").str == newRun)
      assert(get(rig, s"/v1/graph/nodes/${rid(1)}").json("runId").str == newRun)
    }
  }

  test("a failed reopen keeps the old port serving, and the next tick tries again") {
    val clock = new ManualClock()
    withRig(new Rig(clock = clock)) { rig =>
      rig.graphUp = false
      clock.advance(intervalMs)
      val failed = rig.composition.scheduler.tickOnce()
      assert(failed.graph.isInstanceOf[PortChange.Failed] && failed.failed)
      assert(get(rig, s"/v1/graph/nodes/${rid(1)}").status == 200, "the old port still serves")
      rig.graphUp = true
      clock.advance(intervalMs)
      assert(rig.composition.scheduler.tickOnce().graph == PortChange.Unchanged(RunId))
    }
  }

  test("the timer ticks on its own and stops when told to") {
    val env = Map(
      "SCHOLARCHAIN_SERVICES_PORT_REFRESH_INTERVAL_MS" -> "1000",
      "SCHOLARCHAIN_SERVICES_STALE_REFRESH_MIN_GAP_MS" -> "0"
    )
    withRig(new Rig(env, refreshTimer = true)) { rig =>
      val s = rig.composition.scheduler
      assert(s.running && s.periodMs == 1000L)
      val deadline = System.nanoTime() + 8_000_000_000L
      while rig.graphOpenCount.get < 2 && System.nanoTime() < deadline do Thread.sleep(50)
      assert(rig.graphOpenCount.get >= 2, "the timer reopened the port")
      s.stop()
      assert(!s.running)
      val seen = rig.graphOpenCount.get
      Thread.sleep(1500)
      assert(rig.graphOpenCount.get == seen, "no tick after stop")
    }
  }

  test("the scheduler period is the stale gap when that is shorter than the interval") {
    withRig(new Rig()) { rig =>
      assert(rig.composition.scheduler.periodMs == 5000L)
    }
  }
