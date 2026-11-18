package scholarchain.storage.modelcall

import scala.util.control.NonFatal

import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.services.bedrockruntime.model.ThrottlingException

import scholarchain.core.modelcall.ModelCallError

/** Bounds of the throttle backoff (Phase 14, D-06 item 3). All values are milliseconds.
  *
  * Core configuration has no Bedrock-throttle key. `services.retry_backoff_ms` (default 200) and
  * `services.retry_backoff_max_ms` (default 2000) belong to the services retry policy and are far
  * below the seconds a Bedrock account-level 429 needs, and a new key needs human approval. So
  * these are documented structural constants ([[ThrottlePolicy.Default]]); the deadline equals the
  * reference `runtime.stage_timeout_ms` (30000). A wiring layer may pass its own values.
  *
  * @param baseMs
  *   delay after the first throttle, before jitter
  * @param capMs
  *   largest delay one throttle can record (per-wait cap)
  * @param totalCapMs
  *   largest wait a single call may spend before its wire call
  * @param deadlineMs
  *   the call deadline; a wait that does not fit in it is not taken
  */
final case class ThrottlePolicy(baseMs: Long, capMs: Long, totalCapMs: Long, deadlineMs: Long)

object ThrottlePolicy:
  /** Structural defaults: base 1 s, per-wait cap 8 s, per-call wait cap 10 s, deadline 30 s. */
  val Default: ThrottlePolicy = ThrottlePolicy(1000L, 8000L, 10000L, 30000L)

  /** A validated policy: every value at least 1 and `baseMs <= capMs`. */
  def of(
      baseMs: Long,
      capMs: Long,
      totalCapMs: Long,
      deadlineMs: Long
  ): Either[Vector[String], ThrottlePolicy] =
    val problems =
      Vector(
        "baseMs" -> baseMs,
        "capMs" -> capMs,
        "totalCapMs" -> totalCapMs,
        "deadlineMs" -> deadlineMs
      ).collect { case (n, v) if v < 1 => s"$n must be at least 1" } ++
        (if baseMs > capMs then Vector("baseMs must not exceed capMs") else Vector.empty)
    if problems.isEmpty then Right(ThrottlePolicy(baseMs, capMs, totalCapMs, deadlineMs))
    else Left(problems)

/** Throttle counters of one [[ThrottleGate]].
  *
  * @param throttles
  *   wire calls answered with a throttle (`ThrottlingException` or HTTP 429)
  * @param waits
  *   backoff waits actually slept
  * @param waitedMs
  *   total milliseconds slept in those waits
  * @param refused
  *   calls refused with no wire call because the wait did not fit the cap or deadline
  */
final case class ThrottleStats(
    throttles: Long,
    waits: Long,
    waitedMs: Long,
    refused: Long,
    budgetWaits: Long = 0L,
    budgetWaitedMs: Long = 0L,
    budgetRefused: Long = 0L
):
  /** One log or report line of fixed shape; counts only, no request or answer text. */
  def line: String =
    s"throttles=$throttles backoffWaits=$waits backoffWaitedMs=$waitedMs backoffRefused=$refused"

  /** These counters together with the request budget's (D-07 item 14). */
  def withBudget(b: BudgetStats): ThrottleStats =
    copy(budgetWaits = b.waits, budgetWaitedMs = b.waitedMs, budgetRefused = b.refused)

  /** [[line]] followed by the budget counters, one line of fixed shape. */
  def lineWithBudget: String =
    s"$line budgetWaits=$budgetWaits budgetWaitedMs=$budgetWaitedMs budgetRefused=$budgetRefused"

/** Thread-safe per-instance throttle state shared by the Bedrock adapters.
  *
  * It never retries. [[run]] makes exactly ONE wire call. When that call fails with a throttle
  * (`ThrottlingException` or HTTP 429) the failure is still returned as `Transient`, and a backoff
  * is recorded: `exp = min(capMs, baseMs * 2^(n-1))` for `n` consecutive throttles, with equal
  * jitter (a delay in `[exp/2, exp]`). The NEXT `run` waits until that time before its one wire
  * call. A success resets `n`; any other failure leaves it alone.
  *
  * The wait is bounded: never over `totalCapMs`, and never over the time left before `deadlineMs`.
  * If the needed wait does not fit, `run` returns `Transient` at once with fixed text and makes no
  * wire call.
  *
  * @param clock
  *   monotonic milliseconds
  * @param sleeper
  *   waits the given milliseconds
  * @param jitter
  *   a value in `[0, 1)`
  */
final class ThrottleGate(
    policy: ThrottlePolicy,
    clock: () => Long,
    sleeper: Long => Unit,
    jitter: () => Double
):
  private val lock = new Object
  private var consecutive = 0
  private var notBefore = 0L
  private val throttles = new java.util.concurrent.atomic.AtomicLong(0L)
  private val waits = new java.util.concurrent.atomic.AtomicLong(0L)
  private val waitedMs = new java.util.concurrent.atomic.AtomicLong(0L)
  private val refused = new java.util.concurrent.atomic.AtomicLong(0L)

  /** Consecutive throttles seen since the last success (for tests and reports). */
  def consecutiveThrottles: Int = lock.synchronized(consecutive)

  /** Monotonic counters since the gate was built, so an experiment can record throttles as a
    * measured result (never reset; read twice and subtract for an interval).
    */
  def stats: ThrottleStats =
    ThrottleStats(throttles.get, waits.get, waitedMs.get, refused.get)

  /** One wire call after any recorded backoff; a failure is mapped by
    * [[BedrockLlmPort.mapFailure]].
    */
  def run[A](wire: => A): Either[ModelCallError, A] =
    val start = clock()
    val needed = lock.synchronized(math.max(0L, notBefore - start))
    val remaining = policy.deadlineMs - (clock() - start)
    if needed > math.min(policy.totalCapMs, remaining) then
      refused.incrementAndGet()
      Left(ModelCallError.Transient(ThrottleGate.NoBudget))
    else
      val waited =
        if needed <= 0 then true
        else
          try
            sleeper(needed)
            waits.incrementAndGet()
            waitedMs.addAndGet(needed)
            true
          catch
            case _: InterruptedException =>
              Thread.currentThread().interrupt()
              false
      if !waited then Left(ModelCallError.Transient(ThrottleGate.Interrupted))
      else
        try
          val result = wire
          lock.synchronized {
            consecutive = 0
            notBefore = 0L
          }
          Right(result)
        catch
          case NonFatal(e) =>
            if ThrottleGate.isThrottle(e) then
              throttles.incrementAndGet()
              record()
            Left(BedrockLlmPort.mapFailure(e))

  private def record(): Unit = lock.synchronized {
    consecutive = math.min(consecutive + 1, 62)
    val grown = policy.baseMs << math.min(consecutive - 1, 30)
    val exp = math.min(policy.capMs, if grown < 0 then Long.MaxValue else grown)
    val half = exp / 2
    val j = math.min(math.max(jitter(), 0.0), 0.999999)
    val delay = half + (j * (exp - half + 1)).toLong
    notBefore = math.max(notBefore, clock() + math.min(delay, exp))
  }

object ThrottleGate:
  val NoBudget: String = "throttle backoff does not fit the call deadline; no call was made"
  val Interrupted: String = "interrupted while waiting out a throttle backoff; no call was made"

  /** A gate on the system monotonic clock, `Thread.sleep`, and a thread-local random source. */
  def system(policy: ThrottlePolicy = ThrottlePolicy.Default): ThrottleGate =
    new ThrottleGate(
      policy,
      () => System.nanoTime() / 1000000L,
      ms => Thread.sleep(ms),
      () => java.util.concurrent.ThreadLocalRandom.current().nextDouble()
    )

  /** True for a Bedrock throttle: `ThrottlingException` or any service error with status 429. */
  def isThrottle(e: Throwable): Boolean = e match
    case _: ThrottlingException => true
    case a: AwsServiceException => a.statusCode() == 429
    case _ => false
