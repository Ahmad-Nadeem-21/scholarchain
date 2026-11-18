package scholarchain.storage.modelcall

import java.util.concurrent.atomic.AtomicLong

import scholarchain.core.modelcall.{EmbeddingModelIdentity, ModelCallError, TextEmbedder}

/** Counters of one [[RequestBudget]], so a run can report how long it was held back by its own
  * budget, as distinct from the service's throttles ([[ThrottleStats]]).
  *
  * @param waits
  *   acquisitions that had to wait
  * @param waitedMs
  *   total milliseconds slept for them
  * @param refused
  *   acquisitions refused with no wire call because the wait did not fit the bound
  */
final case class BudgetStats(waits: Long, waitedMs: Long, refused: Long):
  /** One report line of fixed shape; counts only. */
  def line: String = s"budgetWaits=$waits budgetWaitedMs=$waitedMs budgetRefused=$refused"

/** A requests-per-minute budget shared by every caller of one process (D-07 items 4, 14).
  *
  * It exists because the Titan Text Embeddings V2 quota is fixed at 60 requests per minute for the
  * whole account and cannot be raised, while [[ThrottleGate]] is purely reactive: it waits only
  * after a 429 was seen. This budget acts BEFORE the call: it hands out call slots at least
  * `60000 / permitsPerMinute` milliseconds apart (a token bucket of capacity one, so no burst), and
  * a caller waits for its slot.
  *
  * Slots are reserved under a lock and slept outside it, so any number of threads share one
  * schedule and the slots never collide. Every call consumes a slot, retries included. A slot whose
  * sleeper was interrupted stays consumed (conservative).
  *
  * Bounded: a slot more than `maxWaitMs` away is refused with a `Transient` error and NO wire call
  * (the caller's own bounded retry or queue back-off decides what to do), so a deep queue of
  * waiters can never hold a thread forever.
  *
  * The budget is per process. With `n` processes the account sees `n` times the rate, so each
  * process must be given its share of the quota (for example 13 per minute per task for 4 tasks,
  * which is 52 of 60).
  *
  * @param clock
  *   monotonic milliseconds
  * @param sleeper
  *   waits the given milliseconds
  */
final class RequestBudget private (
    val permitsPerMinute: Int,
    val maxWaitMs: Long,
    clock: () => Long,
    sleeper: Long => Unit
):
  private val intervalMs: Double = 60000.0 / permitsPerMinute
  private val lock = new Object
  private var nextFree: Double = Double.MinValue
  private val waits = new AtomicLong(0L)
  private val waitedMs = new AtomicLong(0L)
  private val refused = new AtomicLong(0L)

  def stats: BudgetStats = BudgetStats(waits.get, waitedMs.get, refused.get)

  /** Reserves the next slot and waits for it. `Right(ms)` is the time waited (0 when the slot was
    * free); `Left` is `Transient` with fixed text and means no call may be made.
    */
  def acquire(): Either[ModelCallError, Long] =
    val plan: Option[Long] = lock.synchronized {
      val now = clock().toDouble
      val start = math.max(now, nextFree)
      val wait = math.ceil(start - now).toLong
      if wait > maxWaitMs then None
      else
        nextFree = start + intervalMs
        Some(wait)
    }
    plan match
      case None =>
        refused.incrementAndGet()
        Left(ModelCallError.Transient(RequestBudget.NoSlot))
      case Some(0L) => Right(0L)
      case Some(wait) =>
        try
          sleeper(wait)
          waits.incrementAndGet()
          waitedMs.addAndGet(wait)
          Right(wait)
        catch
          case _: InterruptedException =>
            Thread.currentThread().interrupt()
            Left(ModelCallError.Transient(RequestBudget.Interrupted))

object RequestBudget:
  val NoSlot: String = "request budget has no slot within the wait bound; no call was made"
  val Interrupted: String = "interrupted while waiting for a request budget slot; no call was made"

  /** The most requests per minute a budget may be given (a sanity bound, far above any quota). */
  val MaxPermitsPerMinute: Int = 6000

  /** The longest a caller waits for a slot: 60 s. With 8 workers at 13 per minute the deepest wait
    * is about 8 x 4.6 s = 37 s, inside it; and inside the 300 s queue lease.
    */
  val DefaultMaxWaitMs: Long = 60000L

  def of(
      permitsPerMinute: Int,
      maxWaitMs: Long,
      clock: () => Long,
      sleeper: Long => Unit
  ): Either[String, RequestBudget] =
    if permitsPerMinute < 1 || permitsPerMinute > MaxPermitsPerMinute then
      Left(s"requests per minute must be a whole number in 1..$MaxPermitsPerMinute")
    else if maxWaitMs < 0 then Left("the request budget wait bound must not be negative")
    else if clock == null || sleeper == null then Left("clock and sleeper are required")
    else Right(new RequestBudget(permitsPerMinute, maxWaitMs, clock, sleeper))

  /** A budget on the system monotonic clock and `Thread.sleep`. */
  def system(
      permitsPerMinute: Int,
      maxWaitMs: Long = DefaultMaxWaitMs
  ): Either[String, RequestBudget] =
    of(permitsPerMinute, maxWaitMs, () => System.nanoTime() / 1000000L, ms => Thread.sleep(ms))

/** A [[TextEmbedder]] that takes a [[RequestBudget]] slot before every `embed` call of `inner`, and
  * makes no call when no slot is available. It sits in front of the Titan adapter, so the adapter's
  * own [[ThrottleGate]] still reacts to any 429 that gets through. Callers that retry (the embedder
  * service, the batch worker) call `embedChecked` again for each attempt, and each attempt takes a
  * slot.
  */
final class RateLimitedEmbedder(inner: TextEmbedder, val budget: RequestBudget)
    extends TextEmbedder:
  def model: EmbeddingModelIdentity = inner.model

  def embed(text: String): Either[ModelCallError, Vector[Float]] =
    budget.acquire() match
      case Left(e) => Left(e)
      case Right(_) => inner.embed(text)
