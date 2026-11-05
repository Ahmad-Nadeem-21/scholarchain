package scholarchain.services.resilience

import java.util.concurrent.{
  Callable,
  ExecutionException,
  RejectedExecutionException,
  SynchronousQueue,
  ThreadFactory,
  ThreadPoolExecutor,
  TimeUnit,
  TimeoutException
}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import java.util.concurrent.atomic.LongAdder

import scholarchain.core.config.ServicesSettings
import scholarchain.core.modelcall.ModelCallError
import scholarchain.services.ServiceClock
import scholarchain.storage.StorageError

/** The five downstream dependencies the services call. Each has its own circuit breaker, so a
  * failing graph never stops reads of the evidence tables.
  */
enum Downstream(val label: String):
  case Graph extends Downstream("graph")
  case Vector extends Downstream("vector")
  case Dynamo extends Downstream("dynamo")
  case Objects extends Downstream("objects")
  case Model extends Downstream("model")

/** The state of a breaker as a caller sees it. `HalfOpen` means the open period is over and the
  * next call is (or is already) the trial that decides whether the breaker closes.
  */
enum BreakerState(val gauge: Int, val label: String):
  case Closed extends BreakerState(0, "closed")
  case Open extends BreakerState(1, "open")
  case HalfOpen extends BreakerState(2, "half_open")

/** A circuit breaker for one downstream (`services.breaker_failure_threshold` consecutive failures
  * open it; it stays open for `services.breaker_open_ms`, then lets ONE trial call through).
  *
  * Only transient failures count (a timeout, a throttle, a thrown fault, a transient error); a "not
  * found" or "invalid argument" answer proves the dependency is up and counts as a success. Time
  * comes from the injected [[ServiceClock]], so a test moves it by hand.
  */
final class CircuitBreaker(
    val name: String,
    failureThreshold: Int,
    openMs: Long,
    clock: ServiceClock
):
  private var state: BreakerState = BreakerState.Closed
  private var consecutiveFailures = 0
  private var openedAtNanos = 0L
  private var trialInFlight = false
  private val openings = new LongAdder()

  private def elapsedMs(): Long = (clock.nanoTime() - openedAtNanos) / 1000000L

  /** `Right` when the call may go ahead; `Left(retryAfterMs)` when the breaker rejects it. */
  def permit(): Either[Long, Unit] = synchronized {
    state match
      case BreakerState.Closed => Right(())
      case BreakerState.Open =>
        val e = elapsedMs()
        if e >= openMs then
          state = BreakerState.HalfOpen
          trialInFlight = true
          Right(())
        else Left(math.max(1L, openMs - e))
      case BreakerState.HalfOpen =>
        if trialInFlight then Left(CircuitBreaker.TrialWaitMs)
        else
          trialInFlight = true
          Right(())
  }

  def success(): Unit = synchronized {
    consecutiveFailures = 0
    trialInFlight = false
    state = BreakerState.Closed
  }

  def failure(): Unit = synchronized {
    state match
      case BreakerState.HalfOpen => trip()
      case BreakerState.Closed =>
        consecutiveFailures += 1
        if consecutiveFailures >= failureThreshold then trip()
      case BreakerState.Open => ()
  }

  private def trip(): Unit =
    state = BreakerState.Open
    openedAtNanos = clock.nanoTime()
    trialInFlight = false
    consecutiveFailures = 0
    openings.increment()

  /** The state now. An open breaker whose open period is over reads as `HalfOpen`, so readiness can
    * report ready again and let a trial request reach it.
    */
  def view: BreakerState = synchronized {
    state match
      case BreakerState.Open if elapsedMs() >= openMs => BreakerState.HalfOpen
      case other => other
  }

  /** How many times this breaker has opened. */
  def timesOpened: Long = openings.sum()

object CircuitBreaker:
  /** How long a caller is told to wait while a trial call is already running. */
  val TrialWaitMs: Long = 1000L

/** The text of the failures the resilience layer makes. The failure travels as the downstream's own
  * transient error type with a fixed text, so the typed callers (the pipeline, the storage helpers)
  * treat it like any transient fault, and the error mapping reads the text back to set
  * `Retry-After`.
  */
object ResilienceFaults:
  private val OpenPrefix = "services-circuit-open:"
  private val OpenPattern = "^services-circuit-open:[a-z]+:([0-9]{1,6})$".r
  val Timeout: String = "services-call-timeout"
  val PoolFull: String = "services-call-pool-full"

  def open(d: Downstream, retryAfterSeconds: Int): String =
    s"$OpenPrefix${d.label}:$retryAfterSeconds"

  /** The `Retry-After` seconds when `text` is a circuit-open fault. */
  def retryAfter(text: String): Option[Int] = text match
    case OpenPattern(s) => s.toIntOption
    case _ => None

/** The deadline of the request the calling thread is serving. The HTTP shell sets it around a route
  * ([[within]]); [[Resilience]] reads it on the calling thread, so every guarded call of a request
  * gets at most the time the request has left, and no retry or pause starts that cannot fit. Every
  * pipeline run, sync or async, executes on a `BoundedJobRunner` worker thread, which never sets
  * it, so a run carries no request deadline and a job that outlives its request is not cut by it.
  * The HTTP reply of a sync query is bounded by the wait on the run (`syncWaitMs`), not by this.
  */
object RequestDeadline:
  private val local = new ThreadLocal[java.lang.Long]()

  /** `nanoTime` (of the services clock) at which the current request's time is used up. */
  def current: Option[Long] = Option(local.get()).map(_.longValue)

  def within[A](deadlineNanos: Long)(body: => A): A =
    val previous = local.get()
    local.set(deadlineNanos)
    try body
    finally if previous == null then local.remove() else local.set(previous)

/** Which layer owns the retry of an idempotent read: exactly one does (phase-12 review Q6).
  *   - `Services`: [[Resilience]] retries the read (the in-process ports of the tests have no retry
  *     layer of their own).
  *   - `Ports`: the port already retries (the production wiring wraps every store adapter once with
  *     its own bounded retry), so [[Resilience]] makes ONE attempt per call and only adds the
  *     timeout and the breaker. Stacking a second layer would multiply wire attempts (3 x 3).
  */
enum RetryOwner:
  case Services, Ports

/** Bounded retries, circuit breakers and per-call timeouts around the ports (law 5).
  *
  * '''Timeouts.''' Every call runs on a bounded call pool and the caller waits at most
  * `callTimeoutMs` (the smaller of `runtime.stage_timeout_ms` and `services.request_timeout_ms`;
  * core has no key of its own for one downstream call). A call that does not answer in time is
  * abandoned (its thread is interrupted) and counts as a transient failure. The pool is bounded
  * (concurrent requests plus async workers); a full pool refuses the call as a transient fault
  * instead of queueing it.
  *
  * '''Retries.''' With [[RetryOwner.Ports]] this layer never retries (the port does). With
  * [[RetryOwner.Services]] only a read is retried (`idempotentRead`), only a transient failure, at
  * most `services.retry_max_attempts` attempts in all, with exponential backoff from
  * `services.retry_backoff_ms`, capped at `services.retry_backoff_max_ms`. A write (a conditional
  * put or update, a model call) is attempted once: storage already makes a repeated conditional
  * write recognisable, and the model agents have their own bounded retry. A rejected call (open
  * breaker) is never retried.
  *
  * '''Breakers.''' One per [[Downstream]]. An open breaker fails the call at once without touching
  * the dependency.
  *
  * '''Errors.''' A fault the port throws (not a typed `Left`) counts against the breaker and is
  * rethrown to the caller unchanged, so the HTTP shell still answers 500 for it.
  */
final class Resilience(
    settings: ServicesSettings,
    val callTimeoutMs: Long,
    clock: ServiceClock,
    sleep: Long => Unit = ms => Thread.sleep(ms),
    retryOwner: RetryOwner = RetryOwner.Services
):
  val breakers: Map[Downstream, CircuitBreaker] = Downstream.values.map { d =>
    d -> new CircuitBreaker(
      d.label,
      settings.breakerFailureThreshold,
      settings.breakerOpenMs.toLong,
      clock
    )
  }.toMap

  private val retryCounts: Map[Downstream, LongAdder] =
    Downstream.values.map(_ -> new LongAdder()).toMap
  private val timeoutCounts: Map[Downstream, LongAdder] =
    Downstream.values.map(_ -> new LongAdder()).toMap
  private val rejectCounts: Map[Downstream, LongAdder] =
    Downstream.values.map(_ -> new LongAdder()).toMap

  /** Where graph and vector errors are reported (the port refresher's `noteError`). */
  private val sink = new AtomicReference[StorageError => Unit](_ => ())
  def onStorageError(f: StorageError => Unit): Unit = sink.set(f)

  private val counter = new AtomicInteger(0)
  private val factory: ThreadFactory = r =>
    val t = new Thread(r, s"sc-call-${counter.incrementAndGet()}")
    t.setDaemon(true)
    t
  private val pool = new ThreadPoolExecutor(
    0,
    settings.maxConcurrentRequests + settings.asyncWorkers,
    10L,
    TimeUnit.SECONDS,
    new SynchronousQueue[Runnable](),
    factory,
    new ThreadPoolExecutor.AbortPolicy()
  )

  def close(): Unit = pool.shutdownNow()

  def breaker(d: Downstream): CircuitBreaker = breakers(d)

  /** Seconds to tell a client to wait after a rejection, rounded up, at least 1. */
  private def seconds(ms: Long): Int = math.max(1L, (ms + 999L) / 1000L).toInt

  private def backoffMs(attempt: Int): Long =
    val doubled = settings.retryBackoffMs.toLong << math.min(attempt - 1, 20)
    math.min(settings.retryBackoffMaxMs.toLong, doubled)

  /** A storage call. */
  def storage[A](d: Downstream, idempotentRead: Boolean)(
      call: => Either[StorageError, A]
  ): Either[StorageError, A] =
    val out = guarded[StorageError, A](
      d,
      idempotentRead && retryOwner == RetryOwner.Services,
      _.transient,
      msg => StorageError.Transient(msg)
    )(call)
    out.left.foreach(e => if d == Downstream.Graph || d == Downstream.Vector then sink.get()(e))
    out

  /** A model call (planner, synthesis, embedding). Never retried here. */
  def model[A](call: => Either[ModelCallError, A]): Either[ModelCallError, A] =
    guarded[ModelCallError, A](
      Downstream.Model,
      false,
      _.retryable,
      msg => ModelCallError.Transient(msg)
    )(call)

  private def guarded[E, A](
      d: Downstream,
      retry: Boolean,
      transient: E => Boolean,
      fault: String => E
  )(call: => Either[E, A]): Either[E, A] =
    val b = breakers(d)
    // The request deadline (set by the HTTP shell for the calling thread), as an absolute time on
    // this clock. Absent for work that is not bound to a request (async runs, startup).
    val deadline: Option[Long] = RequestDeadline.current
    def remaining(): Option[Long] =
      deadline.map(dl => math.max(0L, (dl - clock.nanoTime()) / 1000000L))
    def attempt(n: Int): Either[E, A] =
      val left = remaining()
      if left.contains(0L) then
        // No time left: do not start the call, and do not count it against the dependency.
        timeoutCounts(d).increment()
        Left(fault(ResilienceFaults.Timeout))
      else
        b.permit() match
          case Left(ms) =>
            rejectCounts(d).increment()
            Left(fault(ResilienceFaults.open(d, seconds(ms))))
          case Right(_) =>
            val limit = left.fold(callTimeoutMs)(l => math.min(callTimeoutMs, l))
            val result = timed(d, fault, limit)(call)
            result match
              case Left(e) if transient(e) =>
                b.failure()
                if retry && n < settings.retryMaxAttempts then
                  val pause = backoffMs(n)
                  // Retry only when the time that is left covers the pause and at least 1 ms more.
                  if remaining().forall(_ > pause) then
                    retryCounts(d).increment()
                    sleep(pause)
                    attempt(n + 1)
                  else result
                else result
              case _ =>
                b.success()
                result
    attempt(1)

  /** Runs `call` on the call pool and waits at most `limitMs`. */
  private def timed[E, A](d: Downstream, fault: String => E, limitMs: Long)(
      body: => Either[E, A]
  ): Either[E, A] =
    val task = new Callable[Either[E, A]] { def call(): Either[E, A] = body }
    try
      val future = pool.submit(task)
      try future.get(limitMs, TimeUnit.MILLISECONDS)
      catch
        case _: TimeoutException =>
          future.cancel(true)
          timeoutCounts(d).increment()
          Left(fault(ResilienceFaults.Timeout))
        case e: ExecutionException =>
          breakers(d).failure()
          throw e.getCause
        case _: InterruptedException =>
          future.cancel(true)
          Thread.currentThread().interrupt()
          Left(fault(ResilienceFaults.Timeout))
    catch
      case _: RejectedExecutionException =>
        rejectCounts(d).increment()
        Left(fault(ResilienceFaults.PoolFull))

  /** Prometheus text for the breakers and the call counters; no request data. */
  def render(): String =
    val out = new StringBuilder
    out ++= "# HELP scholarchain_circuit_breaker_state 0 closed, 1 open, 2 half-open.\n"
    out ++= "# TYPE scholarchain_circuit_breaker_state gauge\n"
    Downstream.values.foreach { d =>
      out ++= s"""scholarchain_circuit_breaker_state{downstream="${d.label}"} ${breakers(
          d
        ).view.gauge}\n"""
    }
    out ++= "# HELP scholarchain_circuit_breaker_opened_total Times a breaker has opened.\n"
    out ++= "# TYPE scholarchain_circuit_breaker_opened_total counter\n"
    Downstream.values.foreach { d =>
      out ++= s"""scholarchain_circuit_breaker_opened_total{downstream="${d.label}"} ${breakers(
          d
        ).timesOpened}\n"""
    }
    def counter(name: String, help: String, m: Map[Downstream, LongAdder]): Unit =
      out ++= s"# HELP $name $help\n# TYPE $name counter\n"
      Downstream.values.foreach { d =>
        out ++= s"""$name{downstream="${d.label}"} ${m(d).sum()}\n"""
      }
    counter(
      "scholarchain_downstream_retries_total",
      "Retries of idempotent reads.",
      retryCounts
    )
    counter(
      "scholarchain_downstream_timeouts_total",
      "Calls abandoned at the timeout.",
      timeoutCounts
    )
    counter(
      "scholarchain_downstream_rejected_total",
      "Calls refused by an open breaker or a full call pool.",
      rejectCounts
    )
    out.result()
