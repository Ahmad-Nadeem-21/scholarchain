package scholarchain.storage.modelcall

import java.util.concurrent.atomic.AtomicLong

/** A manual clock and a recording sleeper for [[ThrottleGate]] tests: `sleep` advances the clock
  * and never blocks, so no test calls `Thread.sleep`. `jitterValue` is the fixed jitter in `[0,1)`.
  */
final class FakeThrottleClock(@volatile var jitterValue: Double = 0.0):
  private val now = new AtomicLong(1000000L)
  private val lock = new Object
  private var waits = Vector.empty[Long]

  def millis: Long = now.get
  def advance(ms: Long): Unit = now.addAndGet(ms)
  def sleeps: Vector[Long] = lock.synchronized(waits)

  def gate(policy: ThrottlePolicy = ThrottlePolicy.Default): ThrottleGate =
    new ThrottleGate(
      policy,
      () => now.get,
      ms =>
        lock.synchronized { waits :+= ms }
        now.addAndGet(ms)
        ()
      ,
      () => jitterValue
    )
