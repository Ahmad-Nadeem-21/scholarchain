package scholarchain.rag.runtime

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

import scala.util.control.NonFatal

import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.rag.embedding.ModelMismatch
import scholarchain.rag.graph.{GraphPortProvider, GraphSession}
import scholarchain.storage.StorageError

/** What one reopen did to one port. */
enum PortChange:
  /** No port was held; one is now (first open). */
  case Opened(runId: String)

  /** The pointer moved: the new port replaced the old one atomically. */
  case Swapped(from: String, to: String)

  /** The pointer is where it was (same run, same generation): the held port stays. */
  case Unchanged(runId: String)

  /** The reopen failed. The old port, if there was one, is still held and still serves. */
  case Failed(error: StorageError)

  /** No reopen was tried (not due, or another refresh was running). */
  case NotAttempted

/** The result of one [[PortRefresher.tick]] or [[PortRefresher.refreshNow]]. */
final case class RefreshOutcome(graph: PortChange, vector: PortChange):
  def attempted: Boolean = graph != PortChange.NotAttempted || vector != PortChange.NotAttempted
  def failed: Boolean = Seq(graph, vector).exists(_.isInstanceOf[PortChange.Failed])

/** Which storage errors hint that the served run moved (Phase 10, P-6).
  *
  * Storage has NO error that says "the pointer moved": a port is pinned to the pointer it opened on
  * and never looks at it again, and a row of another run is refused as `Invalid` with a message,
  * not a typed case. So there is no exact stale-run signal. The two typed errors that can follow a
  * load are treated as HINTS, never as proof:
  *   - [[StorageError.NoCurrentRun]]: a pointer was absent when a port was opened;
  *   - [[StorageError.WindowNotServed]]: a run that serves other windows than the port's.
  *
  * A hint only asks for an early refresh at the next tick, and the refresher honours it at most
  * once per `minStaleGapMs` (WindowNotServed is also the answer to a user asking for a window the
  * run does not serve, so a hint must never turn questions into store reads at will). The interval
  * is the guarantee; the hint is an optimisation.
  */
object StaleRun:
  def isHint(e: StorageError): Boolean = e match
    case _: StorageError.NoCurrentRun => true
    case _: StorageError.WindowNotServed => true
    case _ => false

/** Reopens the graph port and the vector port, and hands out the held sessions (Phase 10, P-6).
  * Services drive it; nothing in rag starts a thread or a timer.
  *
  * Rules:
  *   - '''Atomic swap.''' A reopen builds the new session first; only a successful one replaces the
  *     held one, in one volatile write. There is no moment with a null or half-open port.
  *   - '''In flight stays put.''' A query takes its graph session from [[current]] once (the
  *     pipeline does) and its vector session through `SemanticRetriever.snapshot()` once, and keeps
  *     them for the whole query. A swap changes only what the NEXT query gets, so a query never
  *     mixes two runs.
  *   - '''Failure keeps the old port.''' A failed reopen is recorded in [[RuntimeHealth]]
  *     (`failures`, `lastFailure`) and returned in the [[RefreshOutcome]]; the held port, if any,
  *     keeps serving. The next tick tries again.
  *   - '''Triggers.''' [[tick]] is called with the caller's clock reading (milliseconds, any origin
  *     that does not go backwards). It reopens when nothing was ever attempted, when `intervalMs`
  *     passed since the last attempt, or when a stale-run hint is pending ([[markStale]],
  *     [[noteError]], see [[StaleRun]]) and `minStaleGapMs` passed since the last attempt.
  *     [[refreshNow]] reopens at once, for example after a load the service was told about.
  *   - '''One reopen at a time.''' A tick that finds a reopen running returns `NotAttempted`.
  *   - '''Model check.''' Each vector session carries its run's embedding model. If it differs from
  *     `queryModel` (the model this deployment embeds queries with), the new port is still held
  *     (the port refuses a mismatched query with the typed `EmbeddingModelMismatch`) and
  *     [[RuntimeHealth]] reports the mismatch, which services map to not-ready. A matching model
  *     clears it.
  *
  * Build it with [[PortRefresher.of]]. As a [[GraphPortProvider]] it is given to the pipeline; its
  * [[PortRefresher.vectorPorts]] is given to `SemanticRetriever.over`.
  */
final class PortRefresher private (
    openGraph: () => Either[StorageError, GraphSession],
    openVector: () => Either[StorageError, VectorSession],
    queryModel: EmbeddingModelIdentity,
    health: RuntimeHealth,
    intervalMs: Long,
    minStaleGapMs: Long
) extends GraphPortProvider:

  private final case class Held(graph: Option[GraphSession], vector: Option[VectorSession])

  // written only while `reopenLock` is held; read without a lock
  @volatile private var held: Held = Held(None, None)
  private val reopenLock = new ReentrantLock()
  private val stale = new AtomicBoolean(false)
  private var lastAttemptMs: Option[Long] = None
  private var lastTick: Long = 0L
  private var graphStatus: PortStatus = PortStatus.Empty
  private var vectorStatus: PortStatus = PortStatus.Empty

  // ------------------------------------------------------------ what queries read

  /** The held graph session; opens the graph port on first use. A query calls this once. */
  def current(): Either[StorageError, GraphSession] = held.graph match
    case Some(s) => Right(s)
    case None =>
      locked {
        held.graph match
          case Some(s) => Right(s)
          case None =>
            reopenGraph(lastTick) match
              case PortChange.Failed(e) => Left(e)
              case _ => held.graph.toRight(noPort("graph"))
      }

  /** The held vector session; opens the vector port on first use. */
  def currentVector(): Either[StorageError, VectorSession] = held.vector match
    case Some(s) => Right(s)
    case None =>
      locked {
        held.vector match
          case Some(s) => Right(s)
          case None =>
            reopenVector(lastTick) match
              case PortChange.Failed(e) => Left(e)
              case _ => held.vector.toRight(noPort("vector"))
      }

  /** This refresher as the provider a `SemanticRetriever` is built over (`SemanticRetriever.over`).
    */
  def vectorPorts: VectorPortProvider = new VectorPortProvider:
    def current(): Either[StorageError, VectorSession] = currentVector()

  // ------------------------------------------------------------ what the service drives

  /** Asks for an early reopen at the next tick that is allowed (see [[StaleRun]]). */
  def markStale(): Unit = stale.set(true)

  /** Feed a store error a query ended with: a stale-run hint asks for an early reopen. */
  def noteError(e: StorageError): Unit = if StaleRun.isHint(e) then markStale()

  /** Reopens both ports when due. `nowMs` is the caller's clock; this class never reads one. */
  def tick(nowMs: Long): RefreshOutcome =
    if !reopenLock.tryLock() then Idle
    else
      try
        val due = lastAttemptMs.forall(last => nowMs - last >= intervalMs)
        val hinted = stale.get() && lastAttemptMs.forall(last => nowMs - last >= minStaleGapMs)
        if due || hinted then reopen(nowMs) else Idle
      finally reopenLock.unlock()

  /** Reopens both ports now, waiting for a running reopen to finish first. */
  def refreshNow(nowMs: Long): RefreshOutcome = locked(reopen(nowMs))

  /** The [[GraphPortProvider]] contract: reopens both ports now and answers with the graph session.
    * On a failed reopen the answer is the error, and the OLD port keeps serving ([[current]] still
    * returns it); this differs on purpose from `ExecutorGraphPortProvider`, which drops the port.
    */
  def refresh(): Either[StorageError, GraphSession] = locked {
    reopen(lastTick).graph match
      case PortChange.Failed(e) => Left(e)
      case _ => held.graph.toRight(noPort("graph"))
  }

  /** The readiness signal this refresher writes to. */
  def healthSignal: RuntimeHealth = health

  // ------------------------------------------------------------ the reopen (lock held)

  private val Idle = RefreshOutcome(PortChange.NotAttempted, PortChange.NotAttempted)

  private def noPort(side: String): StorageError =
    StorageError.Invalid("port refresher", Vector(s"no $side port could be opened"))

  private def locked[A](body: => A): A =
    reopenLock.lock()
    try body
    finally reopenLock.unlock()

  private def safely[A](open: () => Either[StorageError, A], what: String)
      : Either[StorageError, A] =
    try open()
    catch
      case NonFatal(e) =>
        Left(
          StorageError.Invalid(what, Vector(s"opening the port threw ${e.getClass.getSimpleName}"))
        )

  private def reopen(nowMs: Long): RefreshOutcome =
    stale.set(false)
    attempted(nowMs)
    RefreshOutcome(reopenGraph(nowMs), reopenVector(nowMs))

  private def attempted(nowMs: Long): Unit =
    lastTick = nowMs
    lastAttemptMs = Some(nowMs)

  private def failure(s: PortStatus, e: StorageError, nowMs: Long): PortStatus =
    s.copy(failures = s.failures + 1, lastFailure = Some(e.message), lastAttemptMs = Some(nowMs))

  private def reopenGraph(nowMs: Long): PortChange =
    val before = held.graph
    safely(openGraph, "graph read port") match
      case Left(e) =>
        graphStatus = failure(graphStatus, e, nowMs)
        health.graphStatus(graphStatus)
        PortChange.Failed(e)
      case Right(next) =>
        val change = before match
          case Some(old) if old.runId == next.runId && old.generation == next.generation =>
            PortChange.Unchanged(old.runId)
          case Some(old) =>
            held = held.copy(graph = Some(next))
            PortChange.Swapped(old.runId, next.runId)
          case None =>
            held = held.copy(graph = Some(next))
            PortChange.Opened(next.runId)
        val shown = held.graph.get
        graphStatus = PortStatus(
          Some(shown.runId),
          Some(shown.generation),
          graphStatus.refreshes + 1,
          graphStatus.failures,
          None,
          Some(nowMs)
        )
        health.graphStatus(graphStatus)
        change

  private def reopenVector(nowMs: Long): PortChange =
    val before = held.vector
    safely(openVector, "vector read port") match
      case Left(e) =>
        vectorStatus = failure(vectorStatus, e, nowMs)
        health.vectorStatus(vectorStatus)
        PortChange.Failed(e)
      case Right(next) =>
        val change = before match
          case Some(old) if old.runId == next.runId && old.generation == next.generation =>
            PortChange.Unchanged(old.runId)
          case Some(old) =>
            held = held.copy(vector = Some(next))
            PortChange.Swapped(old.runId, next.runId)
          case None =>
            held = held.copy(vector = Some(next))
            PortChange.Opened(next.runId)
        val shown = held.vector.get
        vectorStatus = PortStatus(
          Some(shown.runId),
          Some(shown.generation),
          vectorStatus.refreshes + 1,
          vectorStatus.failures,
          None,
          Some(nowMs)
        )
        health.vectorStatus(vectorStatus)
        // the model check is made on the SERVED run, whether or not the port was replaced
        if shown.model != queryModel then
          health.semanticMismatch(ModelMismatch(shown.model.fingerprint, queryModel.fingerprint))
        else health.semanticOk()
        change
end PortRefresher

object PortRefresher:
  /** @param openGraph
    *   reopens the graph port, usually
    *   `() => ExecutorGraphReadPort.open(...).map(GraphSession.fromPort)`
    * @param openVector
    *   reopens the vector port, usually
    *   `() => ExecutorVectorQueryPort.open(...).map(VectorSession.of)`
    * @param queryModel
    *   the embedding model this deployment embeds queries with (the pinned embedder's)
    * @param health
    *   the readiness signal this refresher writes
    * @param intervalMs
    *   the refresh interval (configuration: `services.port_refresh_interval_ms`), above 0
    * @param minStaleGapMs
    *   the least time between two attempts when the trigger is a stale-run hint, 0 or more
    */
  def of(
      openGraph: () => Either[StorageError, GraphSession],
      openVector: () => Either[StorageError, VectorSession],
      queryModel: EmbeddingModelIdentity,
      health: RuntimeHealth,
      intervalMs: Long,
      minStaleGapMs: Long
  ): Either[String, PortRefresher] =
    val problems = Vector(
      Option.when(openGraph == null || openVector == null)("both open functions are required"),
      Option.when(queryModel == null)("the query embedding model is required"),
      Option.when(health == null)("a RuntimeHealth is required"),
      Option.when(intervalMs <= 0)("the refresh interval must be above 0"),
      Option.when(minStaleGapMs < 0)("the stale-hint gap must be 0 or more")
    ).flatten
    if problems.nonEmpty then Left(problems.mkString("; "))
    else
      Right(new PortRefresher(openGraph, openVector, queryModel, health, intervalMs, minStaleGapMs))
