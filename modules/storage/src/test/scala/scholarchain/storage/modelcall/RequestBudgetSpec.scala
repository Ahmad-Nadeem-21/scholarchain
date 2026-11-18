package scholarchain.storage.modelcall

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.modelcall.{DeterministicTextEmbedder, ModelCallError}
import scholarchain.storage.vectors.VectorFixtures

/** FIXTURE: the per-process requests-per-minute budget (D-07 items 4, 14). Fake clock and sleeper:
  * no test sleeps for real.
  */
class RequestBudgetSpec extends AnyFunSuite:

  /** A budget on a clock that only moves when the test says so; sleeping records, never blocks. */
  private final class Fake(permits: Int, maxWaitMs: Long = RequestBudget.DefaultMaxWaitMs):
    private val now = new AtomicLong(1000000L)
    private val lock = new Object
    private var slept = Vector.empty[Long]
    def sleeps: Vector[Long] = lock.synchronized(slept)
    def advance(ms: Long): Unit = now.addAndGet(ms)
    val budget: RequestBudget = RequestBudget
      .of(
        permits,
        maxWaitMs,
        () => now.get,
        ms => lock.synchronized { slept :+= ms }
      )
      .toOption
      .get

  private def transient(r: Either[ModelCallError, ?]) =
    r.left.toOption.exists(_.isInstanceOf[ModelCallError.Transient])

  test("60 per minute: ten calls from one thread are 1000 ms apart, the first is free") {
    val f = new Fake(60)
    val waits = (1 to 10).map(_ => f.budget.acquire().toOption.get)
    // the clock is frozen, so call n is planned n-1 intervals away
    assert(waits == (0 until 10).map(_ * 1000L))
    // the sleeper never advances the clock here, so each sleep is the whole planned wait
    assert(f.sleeps == (1 until 10).map(_ * 1000L))
    assert(f.budget.stats == BudgetStats(9L, (1 until 10).map(_ * 1000L).sum, 0L))
  }

  test("a slot that has passed is free again: no waiting after an idle gap, no burst either") {
    val f = new Fake(60)
    assert(f.budget.acquire() == Right(0L))
    f.advance(5000)
    assert(f.budget.acquire() == Right(0L)) // idle 5 s: free
    assert(f.budget.acquire() == Right(1000L)) // but two back to back are still 1 s apart
  }

  test("55 per minute spaces slots by 60000/55 ms, never closer") {
    val f = new Fake(55)
    val waits = (1 to 56).map(_ => f.budget.acquire().toOption.get)
    waits.sliding(2).foreach(p => assert(p(1) - p(0) >= 1090L && p(1) - p(0) <= 1091L, p.toString))
    // 56 calls take 55 intervals: no more than 55 calls start inside any 60 s of planned time
    assert(waits.count(_ < 60000L) == 55)
  }

  test("eight threads share one schedule: no two slots closer than the interval, none lost") {
    val f = new Fake(60, maxWaitMs = 1000000L)
    val pool = Executors.newFixedThreadPool(8)
    val done = new CountDownLatch(80)
    val planned = new java.util.concurrent.ConcurrentLinkedQueue[Long]()
    try
      (1 to 80).foreach { _ =>
        pool.execute { () =>
          try f.budget.acquire().foreach(w => planned.add(w))
          finally done.countDown()
        }
      }
      assert(done.await(30, TimeUnit.SECONDS))
    finally pool.shutdownNow()
    val sorted =
      scala.jdk.CollectionConverters.CollectionHasAsScala(planned).asScala.toVector.sorted
    // 80 distinct slots, exactly 1 s apart: at most 60 start in any 60 s window
    assert(sorted == (0 until 80).map(_ * 1000L))
    assert(sorted.count(_ < 60000L) == 60)
  }

  test("a slot beyond the wait bound is refused with fixed Transient text and no wire call") {
    val f = new Fake(60, maxWaitMs = 2500L)
    val inner = new DeterministicTextEmbedder(VectorFixtures.Model)
    val e = new RateLimitedEmbedder(inner, f.budget)
    assert(e.embedChecked("a").isRight) // slot 0
    assert(e.embedChecked("b").isRight) // wait 1000
    assert(e.embedChecked("c").isRight) // wait 2000
    assert(inner.calls == 3)
    val r = e.embedChecked("d") // wait 3000 > 2500
    assert(transient(r))
    assert(r.left.toOption.get.message == RequestBudget.NoSlot)
    assert(inner.calls == 3, "no wire call when no slot fits")
    assert(f.budget.stats.refused == 1L)
    // the refused call did not take a slot: after the clock moves it goes through
    f.advance(3000)
    assert(e.embedChecked("d").isRight)
    assert(inner.calls == 4)
  }

  test("a 429 and its retry both take a budget slot, and the gate still backs off") {
    val gateClock = new FakeThrottleClock(0.0)
    val f = new Fake(60)
    val wire = new FakeInvokeWire
    wire.failNext(FakeInvokeWire.throttled)
    val titan = TitanTextEmbedder
      .fromWire(TitanFixtures.modelOf(), wire, gate = gateClock.gate())
      .toOption
      .get
    val e = new RateLimitedEmbedder(titan, f.budget)
    assert(transient(e.embed("x"))) // slot 0, throttled
    assert(e.embed("x").isRight) // slot 1 (waits 1000), then the gate waits 500
    assert(wire.requests.size == 2)
    assert(f.sleeps == Vector(1000L))
    assert(gateClock.sleeps == Vector(500L))
    assert(titan.throttleStats.withBudget(f.budget.stats).budgetWaits == 1L)
    assert(
      titan.throttleStats.withBudget(f.budget.stats).lineWithBudget ==
        "throttles=1 backoffWaits=1 backoffWaitedMs=500 backoffRefused=0 " +
        "budgetWaits=1 budgetWaitedMs=1000 budgetRefused=0"
    )
  }

  test("an interrupted wait is a Transient with no call and keeps the interrupt flag") {
    val budget = RequestBudget
      .of(60, RequestBudget.DefaultMaxWaitMs, () => 0L, _ => throw new InterruptedException())
      .toOption
      .get
    val inner = new DeterministicTextEmbedder(VectorFixtures.Model)
    val e = new RateLimitedEmbedder(inner, budget)
    assert(e.embedChecked("a").isRight)
    try
      val r = e.embedChecked("b")
      assert(r.left.toOption.get.message == RequestBudget.Interrupted)
      assert(inner.calls == 1)
      assert(Thread.currentThread().isInterrupted)
    finally Thread.interrupted()
  }

  test("the budget changes nothing about the answer: same model, same vector") {
    val f = new Fake(60)
    val inner = new DeterministicTextEmbedder(VectorFixtures.Model)
    val e = new RateLimitedEmbedder(inner, f.budget)
    assert(e.model == inner.model)
    assert(e.embedChecked("same text") == new DeterministicTextEmbedder(
      VectorFixtures.Model
    ).embedChecked("same text"))
  }

  test("validation: permits 1..6000, a non-negative bound, a clock and a sleeper") {
    def of(p: Int, w: Long = 1000L) = RequestBudget.of(p, w, () => 0L, _ => ())
    assert(of(0).isLeft && of(-1).isLeft && of(RequestBudget.MaxPermitsPerMinute + 1).isLeft)
    assert(of(1).isRight && of(RequestBudget.MaxPermitsPerMinute).isRight)
    assert(of(60, -1L).isLeft)
    assert(RequestBudget.of(60, 1L, null, _ => ()).isLeft)
    assert(RequestBudget.of(60, 1L, () => 0L, null).isLeft)
    assert(RequestBudget.system(0).isLeft && RequestBudget.system(13).isRight)
  }

  test("BudgetStats line has a fixed shape with counts only") {
    assert(BudgetStats(2L, 3000L, 1L).line == "budgetWaits=2 budgetWaitedMs=3000 budgetRefused=1")
  }
