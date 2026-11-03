package scholarchain.services

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.modelcall.ModelCallError
import scholarchain.services.resilience.{
  BreakerState,
  CircuitBreaker,
  Downstream,
  RequestDeadline,
  Resilience,
  ResilienceFaults
}
import scholarchain.storage.StorageError

/** Retries, breakers and timeouts: the unit rules, then their effect through the HTTP shell. */
class ResilienceSpec extends AnyFunSuite with SpecSupport:
  import TestKit.*
  import Calls.*

  private val tuned = Map(
    "SCHOLARCHAIN_SERVICES_RETRY_MAX_ATTEMPTS" -> "4",
    "SCHOLARCHAIN_SERVICES_RETRY_BACKOFF_MS" -> "10",
    "SCHOLARCHAIN_SERVICES_RETRY_BACKOFF_MAX_MS" -> "35",
    "SCHOLARCHAIN_SERVICES_BREAKER_FAILURE_THRESHOLD" -> "5",
    "SCHOLARCHAIN_SERVICES_BREAKER_OPEN_MS" -> "2000"
  )

  private final class Harness(env: Map[String, String] = tuned, timeoutMs: Long = 1000L):
    val clock = new PureClock()
    val sleeps = scala.collection.mutable.ArrayBuffer.empty[Long]
    val r = new Resilience(
      config(env).services,
      timeoutMs,
      clock,
      ms => sleeps.synchronized { sleeps += ms; () }
    )
    def close(): Unit = r.close()

  private def transient = Left(StorageError.Transient("down"))

  // ---------------------------------------------------------------- the breaker

  test("a breaker opens at the threshold, rejects while open, then lets one trial decide") {
    val clock = new PureClock()
    val b = new CircuitBreaker("graph", 3, 2000L, clock)
    assert(b.view == BreakerState.Closed && b.permit().isRight)
    b.failure(); b.failure()
    assert(b.view == BreakerState.Closed, "two of three")
    b.success()
    b.failure(); b.failure()
    assert(b.view == BreakerState.Closed, "a success resets the count")
    b.failure()
    assert(b.view == BreakerState.Open && b.timesOpened == 1)
    assert(b.permit() == Left(2000L))
    clock.advance(1500)
    assert(b.permit() == Left(500L) && b.view == BreakerState.Open)
    clock.advance(600)
    assert(b.view == BreakerState.HalfOpen, "the open period is over")
    assert(b.permit().isRight, "the trial call")
    assert(b.permit() == Left(CircuitBreaker.TrialWaitMs), "only one trial at a time")
    b.failure()
    assert(b.view == BreakerState.Open && b.timesOpened == 2, "a failed trial opens it again")
    clock.advance(2001)
    assert(b.permit().isRight)
    b.success()
    assert(b.view == BreakerState.Closed && b.permit().isRight)
  }

  test("the breakers are independent: a failing downstream does not stop the others") {
    val u = new Harness()
    try
      (1 to 5).foreach(_ => u.r.breaker(Downstream.Graph).failure())
      assert(u.r.breaker(Downstream.Graph).view == BreakerState.Open)
      Downstream.values.filter(_ != Downstream.Graph).foreach(d =>
        assert(u.r.breaker(d).view == BreakerState.Closed, d.label)
      )
      assert(u.r.storage(Downstream.Dynamo, idempotentRead = true)(Right(1)) == Right(1))
      val refused = u.r.storage(Downstream.Graph, idempotentRead = true)(Right(1))
      assert(refused == Left(StorageError.Transient("services-circuit-open:graph:2")))
      assert(ResilienceFaults.retryAfter("services-circuit-open:graph:2").contains(2))
      assert(ResilienceFaults.retryAfter("down").isEmpty)
    finally u.close()
  }

  // ---------------------------------------------------------------- retries

  test("a read is retried on a transient failure, with capped exponential backoff") {
    val u = new Harness()
    try
      val n = new AtomicInteger(0)
      val out = u.r.storage(Downstream.Dynamo, idempotentRead = true) {
        if n.incrementAndGet() < 4 then transient else Right("ok")
      }
      assert(out == Right("ok") && n.get == 4)
      assert(u.sleeps.toVector == Vector(10L, 20L, 35L), "10, 20, then capped at 35")
    finally u.close()
  }

  test("retries stop at the attempt bound and return the last failure") {
    val u = new Harness()
    try
      val n = new AtomicInteger(0)
      val out = u.r.storage(Downstream.Objects, idempotentRead = true) {
        n.incrementAndGet()
        transient
      }
      assert(out.isLeft && n.get == 4, "retry_max_attempts is 4 in all")
      assert(u.sleeps.size == 3)
    finally u.close()
  }

  test("only a transient failure is retried: refusals and misses are final after one call") {
    val u = new Harness()
    try
      Vector[StorageError](
        StorageError.NotFound("x"),
        StorageError.InvalidArgument("x"),
        StorageError.IntegrityFailure("x"),
        StorageError.ConflictingContent("u", "a", "b"),
        StorageError.WindowNotServed("2000-2004", "r", Vector.empty)
      ).foreach { e =>
        val n = new AtomicInteger(0)
        val out = u.r.storage(Downstream.Dynamo, idempotentRead = true) {
          n.incrementAndGet()
          Left(e)
        }
        assert(out == Left(e) && n.get == 1, e.toString)
      }
      assert(u.sleeps.isEmpty)
      assert(
        u.r.breaker(Downstream.Dynamo).view == BreakerState.Closed,
        "a refusal is a live answer"
      )
    finally u.close()
  }

  test("a write is attempted once even when the failure is transient") {
    val u = new Harness()
    try
      val n = new AtomicInteger(0)
      val out = u.r.storage(Downstream.Dynamo, idempotentRead = false) {
        n.incrementAndGet()
        transient
      }
      assert(out.isLeft && n.get == 1 && u.sleeps.isEmpty)
    finally u.close()
  }

  test("a model call is attempted once; only a transient model error counts against the breaker") {
    val u = new Harness()
    try
      val n = new AtomicInteger(0)
      assert(u.r.model { n.incrementAndGet(); Left(ModelCallError.Transient("throttled")) }.isLeft)
      assert(n.get == 1 && u.sleeps.isEmpty)
      (1 to 10).foreach(_ => u.r.model(Left(ModelCallError.Permanent("refused"))))
      assert(u.r.breaker(Downstream.Model).view == BreakerState.Closed)
      (1 to 5).foreach(_ => u.r.model(Left(ModelCallError.Transient("throttled"))))
      assert(u.r.breaker(Downstream.Model).view == BreakerState.Open)
      val refused = u.r.model(Right("never run"))
      assert(refused.left.exists(_.message.startsWith("services-circuit-open:model:")))
    finally u.close()
  }

  test("an open breaker is never retried and the dependency is not called") {
    val u = new Harness()
    try
      (1 to 5).foreach(_ => u.r.breaker(Downstream.Dynamo).failure())
      val n = new AtomicInteger(0)
      val out =
        u.r.storage(Downstream.Dynamo, idempotentRead = true) { n.incrementAndGet(); Right(1) }
      assert(out.isLeft && n.get == 0 && u.sleeps.isEmpty)
    finally u.close()
  }

  // ---------------------------------------------------------------- timeouts and faults

  test("a call that does not answer is abandoned at the timeout and counts as a failure") {
    val u = new Harness(tuned ++ Map("SCHOLARCHAIN_SERVICES_RETRY_MAX_ATTEMPTS" -> "1"), 150L)
    try
      val latch = new CountDownLatch(1)
      val t0 = System.nanoTime()
      val out = u.r.storage(Downstream.Graph, idempotentRead = true) {
        latch.await()
        Right(1)
      }
      val ms = (System.nanoTime() - t0) / 1_000_000L
      assert(out == Left(StorageError.Transient(ResilienceFaults.Timeout)))
      assert(ms >= 100 && ms < 3000, s"waited $ms ms")
      assert(
        u.r.render().contains("""scholarchain_downstream_timeouts_total{downstream="graph"} 1""")
      )
    finally u.close()
  }

  test("a fault the port throws is rethrown unchanged and counts against the breaker") {
    val u = new Harness()
    try
      val e = intercept[IllegalStateException] {
        u.r.storage(
          Downstream.Objects,
          idempotentRead = true
        )(throw new IllegalStateException("boom"))
      }
      assert(e.getMessage == "boom")
      (1 to 4).foreach(_ =>
        intercept[IllegalStateException](
          u.r.storage(
            Downstream.Objects,
            idempotentRead = false
          )(throw new IllegalStateException("boom"))
        )
      )
      assert(u.r.breaker(Downstream.Objects).view == BreakerState.Open)
    finally u.close()
  }

  test("the call pool is bounded: a call beyond it is refused, not queued") {
    val env = tuned ++ Map(
      "SCHOLARCHAIN_SERVICES_MAX_CONCURRENT_REQUESTS" -> "1",
      "SCHOLARCHAIN_SERVICES_ASYNC_WORKERS" -> "1",
      "SCHOLARCHAIN_SERVICES_RETRY_MAX_ATTEMPTS" -> "1",
      "SCHOLARCHAIN_SERVICES_BREAKER_FAILURE_THRESHOLD" -> "100"
    )
    val u = new Harness(env, 5000L)
    val latch = new CountDownLatch(1)
    val started = new CountDownLatch(2)
    val pool = Executors.newFixedThreadPool(2)
    try
      (1 to 2).foreach(_ =>
        pool.submit(new Runnable:
          def run(): Unit =
            u.r.storage(Downstream.Dynamo, idempotentRead = false) {
              started.countDown()
              latch.await()
              Right(1)
            }
            ())
      )
      assert(started.await(5, TimeUnit.SECONDS))
      val refused = u.r.storage(Downstream.Dynamo, idempotentRead = false)(Right(1))
      assert(refused == Left(StorageError.Transient(ResilienceFaults.PoolFull)))
    finally
      latch.countDown()
      pool.shutdownNow()
      u.close()
  }

  // ---------------------------------------------------------------- the request deadline

  test("no retry starts that the request's remaining time cannot cover (injected clock)") {
    val u = new Harness(tuned ++ Map("SCHOLARCHAIN_SERVICES_RETRY_MAX_ATTEMPTS" -> "4"), 5000L)
    try
      val n = new AtomicInteger(0)
      val deadline = u.clock.nanoTime() + 100L * 1_000_000L
      val out = RequestDeadline.within(deadline) {
        u.r.storage(Downstream.Dynamo, idempotentRead = true) {
          n.incrementAndGet()
          u.clock.advance(40)
          transient
        }
      }
      // t=40 (60 left, pause 10) -> t=50 -> t=90 (10 left, pause 20 does not fit): stop
      assert(out.isLeft && n.get == 2, s"attempts: ${n.get}")
      assert(u.sleeps.toVector == Vector(10L))
    finally u.close()
  }

  test("a call whose request deadline has passed is not started and is a timeout fault") {
    val u = new Harness()
    try
      val n = new AtomicInteger(0)
      val deadline = u.clock.nanoTime() + 5L * 1_000_000L
      u.clock.advance(5)
      val out = RequestDeadline.within(deadline) {
        u.r.storage(Downstream.Graph, idempotentRead = true) { n.incrementAndGet(); Right(1) }
      }
      assert(out == Left(StorageError.Transient(ResilienceFaults.Timeout)))
      assert(n.get == 0 && u.sleeps.isEmpty)
      assert(u.r.breaker(Downstream.Graph).view == BreakerState.Closed)
    finally u.close()
  }

  test("one attempt waits at most the time the request has left, not the whole call timeout") {
    val u = new Harness(tuned ++ Map("SCHOLARCHAIN_SERVICES_RETRY_MAX_ATTEMPTS" -> "1"), 60000L)
    try
      val latch = new CountDownLatch(1)
      val deadline = u.clock.nanoTime() + 80L * 1_000_000L // the clock is frozen
      val t0 = System.nanoTime()
      val out = RequestDeadline.within(deadline) {
        u.r.storage(Downstream.Graph, idempotentRead = true) { latch.await(); Right(1) }
      }
      val ms = (System.nanoTime() - t0) / 1_000_000L
      assert(out == Left(StorageError.Transient(ResilienceFaults.Timeout)))
      assert(ms < 5000, s"waited $ms ms against 80 ms left (call timeout 60000 ms)")
    finally u.close()
  }

  test("outside a request there is no deadline, and the deadline does not leak past `within`") {
    val u = new Harness()
    try
      assert(RequestDeadline.current.isEmpty)
      RequestDeadline.within(7L)(assert(RequestDeadline.current.contains(7L)))
      assert(RequestDeadline.current.isEmpty)
      val n = new AtomicInteger(0)
      u.clock.advance(1_000_000)
      u.r.storage(Downstream.Dynamo, idempotentRead = true) { n.incrementAndGet(); Right(1) }
      assert(n.get == 1)
    finally u.close()
  }

  // ---------------------------------------------------------------- through the HTTP shell

  test("a transient failure of a read is retried inside one request and the client sees 200") {
    withRig(new Rig(tuned)) { rig =>
      val id = answered(rig, "retry-key-0001")("evidenceIds")(0).str
      rig.sleeps.clear()
      rig.faultyDynamo.failNext = 2
      val r = get(rig, s"/v1/evidence/$id")
      assert(r.status == 200, r.body)
      assert(rig.sleeps.asScala.toVector.map(_.longValue) == Vector(10L, 20L))
      assert(
        rig.composition.resilience.render().contains("""retries_total{downstream="dynamo"} 2""")
      )
    }
  }

  test("when every attempt fails the client sees 503 with Retry-After, after exactly the bound") {
    withRig(new Rig(tuned)) { rig =>
      val id = answered(rig, "retry-key-0002")("evidenceIds")(0).str
      val before = rig.faultyDynamo.calls("get") + rig.faultyDynamo.calls("query")
      rig.faultyDynamo.failAll = true
      val r = get(rig, s"/v1/evidence/$id")
      assertTypedError(r, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(r.header("retry-after").nonEmpty)
      val used = rig.faultyDynamo.calls("get") + rig.faultyDynamo.calls("query") - before
      assert(used == 4, s"retry_max_attempts is 4, the first read made $used calls")
    }
  }

  test("a failed write is not retried: one put reaches the store and the client sees 503") {
    withRig(new Rig(tuned)) { rig =>
      rig.faultyDynamo.failOnly = Some(Set("put"))
      rig.faultyDynamo.failNext = 1
      val r = Http.post(rig, CommunityQuestion, "retry-key-0003")
      assertTypedError(r, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(rig.faultyDynamo.calls("put") == 1, "the first write is not repeated")
      assert(rig.sleeps.isEmpty)
      assert(rig.plannerLlm.calls.get == 0)
    }
  }

  test(
    "a failed stage write is counted in /metrics and logged with IDs only; the query still answers"
  ) {
    withRig(new Rig(tuned)) { rig =>
      assert(get(rig, "/metrics", MetricsKey).body.contains(
        "scholarchain_stage_write_failures_total 0"
      ))
      // the first update is the PLAN stage write; the one injected fault hits it
      rig.faultyDynamo.failOnly = Some(Set("update"))
      rig.faultyDynamo.failNext = 1
      val r = Http.post(rig, CommunityQuestion, "stage-fail-0001")
      assert(r.status == 200, r.body)
      assert(r.json("status").str == "ANSWERED")
      assert(get(rig, "/metrics", MetricsKey).body.contains(
        "scholarchain_stage_write_failures_total 1"
      ))
      val id = sessionIdOf("alice", "stage-fail-0001")
      val lines = rig.log.stageFailures.toVector
      assert(lines.size == 1 && lines.head.startsWith(s"$id PLAN "), lines.toString)
      assert(!rig.log.text.contains("Alda") && !rig.log.text.contains("secret-downstream-detail"))
    }
  }

  test(
    "a query reference storage could not write is counted in /metrics and logged once with the session ID, phase and kind only; the query still answers"
  ) {
    withRig(new Rig(tuned)) { rig =>
      val before = get(rig, "/metrics", MetricsKey).body
      assert(before.contains("""scholarchain_query_ref_missing_total{kind="transient"} 0"""))
      assert(before.contains("""scholarchain_query_ref_missing_total{kind="integrity"} 0"""))
      // the first two puts (the key record and the session item) pass; the third is the lookup item
      rig.faultyDynamo.failOnly = Some(Set("put"))
      rig.faultyDynamo.passFirst = 2
      rig.faultyDynamo.failNext = 1
      val r = Http.post(rig, CommunityQuestion, "query-ref-0001")
      assert(r.status == 200, r.body)
      assert(r.json("status").str == "ANSWERED")
      val body = get(rig, "/metrics", MetricsKey).body
      assert(body.contains("""scholarchain_query_ref_missing_total{kind="transient"} 1"""), body)
      assert(body.contains("""scholarchain_query_ref_missing_total{kind="integrity"} 0"""))
      val id = sessionIdOf("alice", "query-ref-0001")
      val events = rig.log.queryRefEvents.toVector
      assert(events == Vector((id, "begin", "transient")), events.toString)
      assert(!rig.log.text.contains("secret-downstream-detail"))
      assert(!rig.log.text.contains("Alda"))
    }
  }

  test("the query-reference hook keeps the warning text and reason out of the log and metrics") {
    val metrics = new scholarchain.services.ops.Metrics()
    val log = new RecordingLog
    val hook = ServiceComposition.queryRefHook(metrics, log)
    val sid = "qs:v1:abc"
    val secret = "secret-store-reason Who is Alda?"
    hook(
      scholarchain.rag.pipeline.QueryRefWarning(
        sid,
        "recordAnswer",
        s"query reference not written (transient): $secret"
      )
    )
    hook(
      scholarchain.rag.pipeline.QueryRefWarning(
        sid,
        "weird phase " + secret,
        s"query reference not written (integrity): $secret"
      )
    )
    assert(
      log.queryRefEvents.toVector == Vector(
        (sid, "recordAnswer", "transient"),
        (sid, "unknown", "integrity")
      )
    )
    val text = metrics.render()
    assert(text.contains("""scholarchain_query_ref_missing_total{kind="transient"} 1"""))
    assert(text.contains("""scholarchain_query_ref_missing_total{kind="integrity"} 1"""))
    assert(!text.contains("secret-store-reason") && !log.text.contains("secret-store-reason"))
    assert(!log.text.contains("Alda"))
  }

  test(
    "a breaker opens on a failing graph, answers fast with Retry-After, shows in /metrics and /readyz, and recovers"
  ) {
    val clock = new ManualClock()
    withRig(new Rig(tuned, clock = clock)) { rig =>
      val path = s"/v1/graph/nodes/${rid(HubId)}"
      assert(get(rig, path).status == 200)
      assert(Http.send(rig.base, "GET", "/readyz").status == 200)

      rig.faultyGraph.failAll = true
      // each request makes up to 4 attempts; five failures open the breaker
      assertTypedError(get(rig, path), 503, "DOWNSTREAM_UNAVAILABLE")
      val second = get(rig, path)
      assertTypedError(second, 503, "DOWNSTREAM_UNAVAILABLE")
      val reached = rig.faultyGraph.calls("researcher")
      assert(rig.composition.resilience.breaker(Downstream.Graph).view == BreakerState.Open)

      // open: fails fast, the graph is not called, and the header says when to come back
      val fast = get(rig, path)
      assertTypedError(fast, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(fast.header("retry-after").contains("2"), fast.headers.toString)
      assert(rig.faultyGraph.calls("researcher") == reached)

      val ready = Http.send(rig.base, "GET", "/readyz")
      assert(ready.status == 503)
      assert(ready.json("notReadyCodes").arr.map(_.str).contains("GRAPH_BREAKER_OPEN"))
      assert(Http.send(rig.base, "GET", "/healthz").status == 200, "liveness is not affected")

      val metrics = get(rig, "/metrics", MetricsKey).body
      assert(metrics.contains("""scholarchain_circuit_breaker_state{downstream="graph"} 1"""))
      assert(metrics.contains("""scholarchain_circuit_breaker_state{downstream="dynamo"} 0"""))
      assert(
        metrics.contains("""scholarchain_circuit_breaker_opened_total{downstream="graph"} 1""")
      )
      Downstream.values.foreach(d =>
        assert(metrics.contains(s"""scholarchain_circuit_breaker_state{downstream="${d.label}"}"""))
      )

      // the dependency comes back and the open period passes: ready again, then one trial closes it
      rig.faultyGraph.failAll = false
      clock.advance(2100)
      assert(Http.send(rig.base, "GET", "/readyz").status == 200, "half-open reads as ready")
      assert(get(rig, path).status == 200)
      assert(rig.composition.resilience.breaker(Downstream.Graph).view == BreakerState.Closed)
      assert(get(rig, "/metrics", MetricsKey).body.contains(
        """scholarchain_circuit_breaker_state{downstream="graph"} 0"""
      ))
    }
  }

  test("a failing model opens the model breaker, and a query then fails fast with 503") {
    withRig(new Rig(tuned ++ Map("SCHOLARCHAIN_SERVICES_BREAKER_OPEN_MS" -> "600000"))) { rig =>
      rig.plannerLlm.failTransient = true
      (1 to 6).foreach(i =>
        assertTypedError(
          Http.post(rig, CommunityQuestion, s"model-down-000$i"),
          503,
          "DOWNSTREAM_UNAVAILABLE"
        )
      )
      val calls = rig.plannerLlm.calls.get
      val r = Http.post(rig, CommunityQuestion, "model-down-0009")
      assertTypedError(r, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(rig.plannerLlm.calls.get == calls, "an open breaker does not call the model")
      assert(rig.composition.resilience.breaker(Downstream.Model).view == BreakerState.Open)
    }
  }
