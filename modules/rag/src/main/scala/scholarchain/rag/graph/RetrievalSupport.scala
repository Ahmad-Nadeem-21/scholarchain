package scholarchain.rag.graph

import scala.util.control.NonFatal

import scholarchain.core.model.{QueryStage, StageAudit}
import scholarchain.rag.pipeline.{RunContext, RuntimeLimits}
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.read.{GraphQueryLimits, GraphReadPort}

/** Why a graph read gave no data. Typed, so an answer can say what happened and never reads a
  * failure as "no collaboration".
  */
sealed trait RetrievalError:
  /** Internal detail. NEVER user-facing text. */
  def message: String

  /** True unless the error is a data answer (a window the run does not serve): a store or graph
    * failure, a timeout, a refusal or a run mismatch makes the query a failure, not an abstention.
    */
  def infrastructure: Boolean = true

object RetrievalError:
  /** The run does not serve the window. The store holds no data for it: not "zero". */
  final case class WindowNotServed(window: String, servedWindows: Vector[String])
      extends RetrievalError:
    def message: String = s"window $window is not served (served: ${servedWindows.mkString(", ")})"
    override def infrastructure: Boolean = false

  /** A transient store failure that outlived the port's own bounded retries. */
  final case class Unavailable(message: String) extends RetrievalError

  /** The store refused the request or returned something invalid. */
  final case class Invalid(message: String) extends RetrievalError

  /** The stage timeout `runtime.stage_timeout_ms` was reached before the call. */
  final case class TimedOut(elapsedMs: Long, timeoutMs: Long) extends RetrievalError:
    def message: String = s"the stage timeout of $timeoutMs ms was reached after $elapsedMs ms"

  /** The resolver's run and the session's run differ: a query never mixes two runs. */
  final case class RunMismatch(expected: String, actual: String) extends RetrievalError:
    def message: String = s"the query was resolved on run $expected but the session serves $actual"

  def from(e: StorageError): RetrievalError = e match
    case StorageError.WindowNotServed(w, _, served) => WindowNotServed(w, served)
    case other if other.transient => Unavailable(other.message)
    case other => Invalid(other.message)

/** How many graph evidence items the stage may still emit (`runtime.max_graph_evidence_items`,
  * shared by every agent of one query).
  */
final class EvidenceBudget(initial: Int):
  private var left: Int = math.max(0, initial)
  def remaining: Int = left

  /** Takes `n` items, or none (returns false) when fewer remain. */
  def take(n: Int): Boolean =
    if n <= left then
      left -= n
      true
    else false

/** What the retrieval stage cost: read-port calls (first attempts), wall-clock time, and store
  * retries the port performed meanwhile.
  */
final case class RetrievalStats(calls: Int, latencyMs: Long, retries: Int):
  def +(o: RetrievalStats): RetrievalStats =
    RetrievalStats(calls + o.calls, latencyMs + o.latencyMs, retries + o.retries)

  /** The `StageAudit(Retrieve)` record: no model fields (the stage never calls a model). */
  def audit: StageAudit =
    StageAudit(QueryStage.Retrieve, latencyMs, retries, None, None, None, None, None, None)

object RetrievalStats:
  val Zero: RetrievalStats = RetrievalStats(0, 0L, 0)

/** The state one query shares across the deterministic agents: one session (one port, one run), the
  * evidence budget, the call counter and the stage clock. Every graph read of a query goes through
  * [[call]], so calls are counted, the stage timeout is enforced, and a throwing port becomes a
  * typed error.
  */
final class RetrievalContext private (
    val session: GraphSession,
    val run: RunContext,
    val limits: RuntimeLimits,
    val budget: EvidenceBudget,
    nanoTime: () => Long
):
  private val startNanos = nanoTime()
  private val retriesAtStart = session.retries()
  private var used = 0

  def calls: Int = used
  def retries: Int = math.max(0, session.retries() - retriesAtStart)
  def elapsedMs: Long = math.max(0L, (nanoTime() - startNanos) / 1000000L)
  def timeoutMs: Long = limits.runtime.stageTimeoutMs.toLong
  def timedOut: Boolean = elapsedMs >= timeoutMs

  /** The time left for the stage, as the timeout of the next store call, kept inside the range the
    * store accepts. The stage clock, not this value, decides when the stage is out of time.
    */
  def callTimeoutMs: Long =
    math.min(
      GraphQueryLimits.MaxTimeoutMillis,
      math.max(GraphQueryLimits.MinTimeoutMillis, timeoutMs - elapsedMs)
    )

  def stats: RetrievalStats = RetrievalStats(used, elapsedMs, retries)

  /** One counted port call. Refused with `TimedOut` (and not counted) once the stage timeout has
    * passed.
    */
  def call[A](f: GraphReadPort => Either[StorageError, A]): Either[RetrievalError, A] =
    if timedOut then Left(RetrievalError.TimedOut(elapsedMs, timeoutMs))
    else
      used += 1
      try f(session.port).left.map(RetrievalError.from)
      catch
        case NonFatal(e) =>
          Left(RetrievalError.Invalid(s"the read port threw ${e.getClass.getSimpleName}"))

object RetrievalContext:
  /** A context for one query. Refused when the resolver worked on another run than the session
    * serves.
    */
  def open(
      session: GraphSession,
      run: RunContext,
      limits: RuntimeLimits,
      budget: EvidenceBudget,
      nanoTime: () => Long = () => System.nanoTime()
  ): Either[RetrievalError, RetrievalContext] =
    if session.runId != run.runId then Left(RetrievalError.RunMismatch(run.runId, session.runId))
    else Right(new RetrievalContext(session, run, limits, budget, nanoTime))
