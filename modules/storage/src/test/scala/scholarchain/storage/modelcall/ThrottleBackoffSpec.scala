package scholarchain.storage.modelcall

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}

import org.scalatest.funsuite.AnyFunSuite

import software.amazon.awssdk.awscore.exception.{AwsErrorDetails, AwsServiceException}
import software.amazon.awssdk.services.bedrockruntime.model as sdk

import scholarchain.core.config.ModelSettings
import scholarchain.core.modelcall.*

/** Throttle backoff of the Bedrock adapters (D-06 item 3): one wire call per `complete`, a bounded
  * jittered wait before the call that follows a 429. Fake clock and sleeper, no real sleeping.
  */
class ThrottleBackoffSpec extends AnyFunSuite:

  private val ModelId = "amazon.nova-lite-v1:0"
  private val Settings = ModelSettings("embed-model", ModelId)
  private val Limits = ModelCallLimits.of(1000, 500, 2000, 512).toOption.get
  private val Request = LlmRequest.of(None, "hello", 64, 0.0, Limits).toOption.get

  private def svc[B <: AwsServiceException.Builder](b: B, status: Int, code: String): B =
    b.statusCode(status)
      .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).errorMessage("m").build())
    b

  private def throttle: Throwable =
    svc(sdk.ThrottlingException.builder(), 429, "ThrottlingException").build()
  private def generic429: Throwable = svc(AwsServiceException.builder(), 429, "Other").build()
  private def unavailable: Throwable =
    svc(sdk.ServiceUnavailableException.builder(), 503, "Unavailable").build()

  private def ok: sdk.ConverseResponse =
    sdk.ConverseResponse
      .builder()
      .output(
        sdk.ConverseOutput.fromMessage(
          sdk.Message
            .builder()
            .role(sdk.ConversationRole.ASSISTANT)
            .content(sdk.ContentBlock.fromText("fine"))
            .build()
        )
      )
      .stopReason("end_turn")
      .build()

  /** A client that plays `script` in order, counting every wire call; then answers `ok`. */
  private final class Scripted(script: Seq[Option[Throwable]]) extends ConverseClient:
    val calls = new AtomicInteger(0)
    def converse(r: sdk.ConverseRequest): sdk.ConverseResponse =
      val i = calls.getAndIncrement()
      script.lift(i).flatten match
        case Some(t) => throw t
        case None => ok

  private def portOf(c: ConverseClient, clock: FakeThrottleClock, p: ThrottlePolicy) =
    BedrockLlmPort
      .fromConfig(Settings, c, Limits, None, true, clock.gate(p))
      .toOption
      .get

  private def isTransient(r: Either[ModelCallError, ?]) =
    r.left.toOption.exists(_.isInstanceOf[ModelCallError.Transient])

  test("after a 429 the next call waits base with jitter before its single wire call") {
    val lo = new FakeThrottleClock(0.0)
    val hi = new FakeThrottleClock(0.999999)
    for (clock, expected) <- Seq(lo -> 500L, hi -> 1000L) do
      val c = new Scripted(Seq(Some(throttle)))
      val p = portOf(c, clock, ThrottlePolicy.Default)
      assert(isTransient(p.complete(Request)))
      assert(clock.sleeps.isEmpty, "the throttled call itself does not wait")
      assert(c.calls.get == 1)
      assert(p.complete(Request).isRight)
      assert(clock.sleeps == Vector(expected))
      assert(c.calls.get == 2)
  }

  test("a throttle is still Transient with the same fixed text, and ThrottlingException or 429") {
    for t <- Seq(throttle, generic429) do
      val clock = new FakeThrottleClock()
      val p = portOf(new Scripted(Seq(Some(t), None)), clock, ThrottlePolicy.Default)
      assert(isTransient(p.complete(Request)))
      p.complete(Request)
      assert(clock.sleeps.size == 1, t.getClass.getSimpleName)
  }

  test("consecutive 429s grow the delay up to the cap") {
    val clock = new FakeThrottleClock(0.999999)
    val c = new Scripted(Seq.fill(6)(Some(throttle)))
    val p = portOf(c, clock, ThrottlePolicy.Default)
    (1 to 6).foreach(_ => assert(isTransient(p.complete(Request))))
    assert(clock.sleeps == Vector(1000L, 2000L, 4000L, 8000L, 8000L))
    assert(c.calls.get == 6)
  }

  test("jitter keeps every wait within [exp/2, exp]") {
    val clock = new FakeThrottleClock(0.0)
    val p = portOf(new Scripted(Seq.fill(5)(Some(throttle))), clock, ThrottlePolicy.Default)
    (1 to 5).foreach(_ => p.complete(Request))
    assert(clock.sleeps == Vector(500L, 1000L, 2000L, 4000L))
  }

  test("a success resets the count") {
    val clock = new FakeThrottleClock(0.999999)
    val c = new Scripted(Seq(Some(throttle), Some(throttle), None, Some(throttle), None))
    val p = portOf(c, clock, ThrottlePolicy.Default)
    p.complete(Request)
    p.complete(Request)
    assert(p.complete(Request).isRight) // waited 2000, then succeeded
    assert(isTransient(p.complete(Request))) // no wait: state was reset
    assert(p.complete(Request).isRight)
    assert(clock.sleeps == Vector(1000L, 2000L, 1000L))
    assert(c.calls.get == 5)
  }

  test("a non-429 Transient neither backs off nor grows the count") {
    val clock = new FakeThrottleClock(0.999999)
    val c = new Scripted(Seq(Some(unavailable), Some(unavailable), None))
    val p = portOf(c, clock, ThrottlePolicy.Default)
    assert(isTransient(p.complete(Request)))
    assert(isTransient(p.complete(Request)))
    assert(p.complete(Request).isRight)
    assert(clock.sleeps.isEmpty)
    // after a throttle, a 503 does not raise n: the next throttle still waits base
    val clock2 = new FakeThrottleClock(0.999999)
    val c2 = new Scripted(Seq(Some(throttle), Some(unavailable), None))
    val p2 = portOf(c2, clock2, ThrottlePolicy.Default)
    p2.complete(Request)
    assert(isTransient(p2.complete(Request))) // waits 1000, 503
    assert(p2.complete(Request).isRight) // already waited: no further wait
    assert(clock2.sleeps == Vector(1000L))
  }

  test("a Permanent failure does not back off") {
    val clock = new FakeThrottleClock()
    val bad = svc(sdk.ValidationException.builder(), 400, "ValidationException").build()
    val c = new Scripted(Seq(Some(bad), None))
    val p = portOf(c, clock, ThrottlePolicy.Default)
    assert(p.complete(Request).left.toOption.exists(_.isInstanceOf[ModelCallError.Permanent]))
    assert(p.complete(Request).isRight)
    assert(clock.sleeps.isEmpty)
  }

  test("a wait over the deadline returns Transient at once with fixed text and no wire call") {
    val clock = new FakeThrottleClock(0.0)
    val policy = ThrottlePolicy.of(1000L, 8000L, 10000L, 400L).toOption.get
    val c = new Scripted(Seq(Some(throttle), None))
    val p = portOf(c, clock, policy)
    p.complete(Request)
    assert(c.calls.get == 1)
    val r = p.complete(Request)
    assert(r.left.toOption.exists(e => e.isInstanceOf[ModelCallError.Transient]))
    assert(r.left.toOption.get.message == ThrottleGate.NoBudget)
    assert(c.calls.get == 1, "no wire call when the wait cannot fit")
    assert(clock.sleeps.isEmpty)
    // the backoff is a point in time: once it has passed, the call goes through
    clock.advance(600)
    assert(p.complete(Request).isRight)
    assert(c.calls.get == 2)
  }

  test("a wait over the per-call total cap is refused the same way") {
    val clock = new FakeThrottleClock(0.999999)
    val policy = ThrottlePolicy.of(1000L, 8000L, 1500L, 30000L).toOption.get
    val c = new Scripted(Seq(Some(throttle), Some(throttle), None))
    val p = portOf(c, clock, policy)
    p.complete(Request) // records 1000
    p.complete(Request) // waits 1000, throttles again, records 2000 (> total cap 1500)
    assert(c.calls.get == 2)
    val r = p.complete(Request)
    assert(r.left.toOption.get.message == ThrottleGate.NoBudget)
    assert(c.calls.get == 2)
  }

  test("the no-throttle path adds no delay and exactly one wire call each") {
    val clock = new FakeThrottleClock()
    val c = new Scripted(Seq.empty)
    val p = portOf(c, clock, ThrottlePolicy.Default)
    (1 to 5).foreach(_ => assert(p.complete(Request).isRight))
    assert(clock.sleeps.isEmpty && c.calls.get == 5)
  }

  test("an interrupted wait is a Transient with no wire call and keeps the interrupt flag") {
    val gate = new ThrottleGate(
      ThrottlePolicy.Default,
      () => 0L,
      _ => throw new InterruptedException(),
      () => 0.0
    )
    val c = new Scripted(Seq(Some(throttle), None))
    val p = BedrockLlmPort.fromConfig(Settings, c, Limits, None, true, gate).toOption.get
    p.complete(Request)
    try
      val r = p.complete(Request)
      assert(r.left.toOption.get.message == ThrottleGate.Interrupted)
      assert(c.calls.get == 1)
      assert(Thread.currentThread().isInterrupted)
    finally Thread.interrupted()
  }

  test("state is thread safe: concurrent throttles all reach the wire once and count correctly") {
    val c = new Scripted(Seq.fill(200)(Some(throttle)))
    // frozen clock, no-op sleeper: every recorded wait fits, so each call reaches the wire
    val gate = new ThrottleGate(ThrottlePolicy.Default, () => 0L, _ => (), () => 0.5)
    val shared = BedrockLlmPort.fromConfig(Settings, c, Limits, None, true, gate).toOption.get
    val pool = Executors.newFixedThreadPool(8)
    val done = new CountDownLatch(200)
    val transients = new AtomicInteger(0)
    val odd = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    try
      (1 to 200).foreach { _ =>
        pool.execute { () =>
          try
            val r = shared.complete(Request)
            if isTransient(r) then transients.incrementAndGet()
            else odd.add(r.toString)
          catch case t: Throwable => odd.add(t.toString)
          finally done.countDown()
        }
      }
      assert(done.await(30, TimeUnit.SECONDS))
    finally pool.shutdownNow()
    assert(odd.isEmpty, odd.toString)
    assert(transients.get == 200)
    assert(c.calls.get == 200)
    assert(gate.consecutiveThrottles == 62) // saturates, never overflows
  }

  test("ThrottlePolicy.of refuses non-positive values and base over cap") {
    assert(ThrottlePolicy.of(0L, 10L, 10L, 10L).isLeft)
    assert(ThrottlePolicy.of(1L, 0L, 10L, 10L).isLeft)
    assert(ThrottlePolicy.of(1L, 10L, 0L, 10L).isLeft)
    assert(ThrottlePolicy.of(1L, 10L, 10L, 0L).isLeft)
    assert(ThrottlePolicy.of(20L, 10L, 10L, 10L).isLeft)
    assert(ThrottlePolicy.of(10L, 10L, 10L, 10L).isRight)
    assert(ThrottlePolicy.Default.baseMs <= ThrottlePolicy.Default.capMs)
  }

  test("a 429 sequence then success: the caller loop reaches success and the counters show it") {
    val clock = new FakeThrottleClock(0.999999)
    val c = new Scripted(Seq(Some(throttle), Some(generic429), None))
    val p = portOf(c, clock, ThrottlePolicy.Default)
    val results = (1 to 3).map(_ => p.complete(Request))
    assert(results.take(2).forall(isTransient) && results(2).isRight)
    assert(clock.sleeps == Vector(1000L, 2000L))
    assert(p.throttleStats == ThrottleStats(2L, 2L, 3000L, 0L))
    assert(p.throttleStats.line ==
      "throttles=2 backoffWaits=2 backoffWaitedMs=3000 backoffRefused=0")
  }

  test("exhaustion: every attempt throttled ends as the typed Transient, counted, and bounded") {
    val clock = new FakeThrottleClock(0.999999)
    val policy = ThrottlePolicy.of(1000L, 8000L, 3000L, 30000L).toOption.get
    val c = new Scripted(Seq.fill(10)(Some(throttle)))
    val p = portOf(c, clock, policy)
    val results = (1 to 5).map(_ => p.complete(Request))
    assert(results.forall(isTransient))
    // waits of 1000 and 2000 fit the total cap 3000; the 4000 wait does not: no wire call
    assert(c.calls.get == 3)
    assert(results.drop(3).forall(_.left.toOption.get.message == ThrottleGate.NoBudget))
    val s = p.throttleStats
    assert(s.throttles == 3L && s.waits == 2L && s.waitedMs == 3000L && s.refused == 2L)
    assert(clock.sleeps.sum <= 2 * policy.totalCapMs)
  }

  test("the Titan embedder counts throttles") {
    val clock = new FakeThrottleClock(0.0)
    val wire = new FakeInvokeWire
    wire.failNext(FakeInvokeWire.throttled)
    val e = TitanTextEmbedder
      .fromWire(TitanFixtures.modelOf(), wire, gate = clock.gate())
      .toOption
      .get
    e.embed("x")
    e.embed("x")
    assert(e.throttleStats == ThrottleStats(1L, 1L, 500L, 0L))
  }

  test("fromConfig refuses a missing gate") {
    assert(BedrockLlmPort.fromConfig(Settings, new Scripted(Seq.empty), Limits, None, true, null)
      .isLeft)
  }

  test("the Titan embedder waits after a 429 too, still one wire call per embed") {
    val clock = new FakeThrottleClock(0.0)
    val wire = new FakeInvokeWire
    wire.failNext(FakeInvokeWire.throttled)
    val e = TitanTextEmbedder
      .fromWire(TitanFixtures.modelOf(), wire, gate = clock.gate())
      .toOption
      .get
    assert(e.embed("x").left.toOption.exists(_.isInstanceOf[ModelCallError.Transient]))
    assert(wire.requests.size == 1 && clock.sleeps.isEmpty)
    assert(e.embed("x").isRight)
    assert(wire.requests.size == 2)
    assert(clock.sleeps == Vector(500L))
  }
