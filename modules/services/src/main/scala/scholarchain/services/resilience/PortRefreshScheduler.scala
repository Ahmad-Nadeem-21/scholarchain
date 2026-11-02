package scholarchain.services.resilience

import java.util.concurrent.{Executors, ScheduledExecutorService, ThreadFactory, TimeUnit}

import scala.util.control.NonFatal

import scholarchain.rag.runtime.{PortRefresher, RefreshOutcome}
import scholarchain.services.ServiceClock
import scholarchain.services.ops.ServiceLog

/** Drives `PortRefresher.tick` on a timer (P-6). The refresher has no thread of its own: it reopens
  * the graph and vector ports when its interval (`services.port_refresh_interval_ms`) has passed,
  * or earlier when a stale-run hint is pending and `services.stale_refresh_min_gap_ms` has passed.
  * The scheduler only asks "is it time?" often enough for both to hold, so the timer period is the
  * smaller of the two (and the interval when there is no gap).
  *
  * It is stoppable ([[stop]], also called when the server closes), and a test drives it by calling
  * [[tickOnce]] and never starts the timer. A fault in one tick is logged by class name and does
  * not stop the timer.
  */
final class PortRefreshScheduler(
    refresher: PortRefresher,
    clock: ServiceClock,
    intervalMs: Long,
    staleGapMs: Long,
    log: ServiceLog
):
  private var executor: Option[ScheduledExecutorService] = None

  /** The period of the timer, in milliseconds. */
  val periodMs: Long = if staleGapMs > 0 then math.min(intervalMs, staleGapMs) else intervalMs

  /** One tick with the service clock; the refresher decides whether it is due. */
  def tickOnce(): RefreshOutcome = refresher.tick(clock.epochMillis())

  def start(): Unit = synchronized {
    if executor.isEmpty then
      val factory: ThreadFactory = r =>
        val t = new Thread(r, "sc-port-refresh")
        t.setDaemon(true)
        t
      val ex = Executors.newSingleThreadScheduledExecutor(factory)
      ex.scheduleWithFixedDelay(
        () =>
          try tickOnce()
          catch case NonFatal(e) => log.fault("-", "-", "port-refresh", e)
          ()
        ,
        periodMs,
        periodMs,
        TimeUnit.MILLISECONDS
      )
      executor = Some(ex)
  }

  def stop(): Unit = synchronized {
    executor.foreach(_.shutdownNow())
    executor = None
  }

  def running: Boolean = synchronized(executor.isDefined)
