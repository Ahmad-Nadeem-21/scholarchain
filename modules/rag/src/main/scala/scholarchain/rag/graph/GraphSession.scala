package scholarchain.rag.graph

import scala.util.control.NonFatal

import scholarchain.core.model.YearWindow
import scholarchain.rag.pipeline.RunContext
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.read.{ExecutorGraphReadPort, GraphReadPort}

/** The read port one query uses, with the facts about the run it is pinned to. A query takes ONE
  * session when it starts and uses it for every read, so all evidence of a query comes from one
  * port and one run. A later [[GraphPortProvider.refresh]] never changes a session already handed
  * out.
  *
  * @param runId
  *   the graph run the port serves (the port pointer's run), the run ID of all evidence
  * @param servedWindows
  *   the window keys the run serves
  * @param generation
  *   the pointer generation the port was opened on
  * @param retries
  *   store retries the port performed so far (a monotone counter; 0 when the port cannot tell)
  */
final case class GraphSession(
    port: GraphReadPort,
    runId: String,
    servedWindows: Vector[String],
    generation: Long,
    retries: () => Int
):
  def serves(window: YearWindow): Boolean = servedWindows.contains(window.key)

  /** The run context for a query answered from this session. */
  def context(snapshot: String): RunContext = RunContext(runId, snapshot)

object GraphSession:
  def of(port: GraphReadPort, runId: String, servedWindows: Vector[String]): GraphSession =
    GraphSession(port, runId, servedWindows, 1L, () => 0)

  /** The session of a real port: the facts come from the pointer the port opened on. */
  def fromPort(port: ExecutorGraphReadPort): GraphSession =
    val p = port.pointer
    GraphSession(port, p.runId, p.windows, p.generation, () => port.retries)

/** Hands out the current read port, one session per query (Phase 7 backlog D-33 item 4). The
  * storage read port is pinned to the run whose pointer it read when it opened, so a long-lived
  * process must reopen it after each load. Storage exposes no cheap pointer check on the port, so
  * the runtime calls [[refresh]] after a load completes; nothing in the provider guesses.
  */
trait GraphPortProvider:
  /** The session of the held port; opens one on first use. */
  def current(): Either[StorageError, GraphSession]

  /** Drops the held port and opens a new one, which reads the pointer again. If the reopen fails,
    * no port is held (the next [[current]] tries again): the old port is never served again, since
    * after a load it would find nothing of the new run. ([[ExecutorGraphPortProvider]] does this.
    * The services-facing [[scholarchain.rag.runtime.PortRefresher]] is the other policy: it keeps
    * the old port when a reopen fails and records the failure.)
    */
  def refresh(): Either[StorageError, GraphSession]

/** A provider over the real storage read port. `open` is the caller's reopen function, usually
  * `() => ExecutorGraphReadPort.open(executor, expectedScope)`; each call reads the scope and the
  * pointer once.
  */
final class ExecutorGraphPortProvider(open: () => Either[StorageError, ExecutorGraphReadPort])
    extends GraphPortProvider:
  private val lock = new Object
  private var held: Option[GraphSession] = None
  private var opens = 0

  /** How many times the port was opened. */
  def openCount: Int = lock.synchronized(opens)

  def current(): Either[StorageError, GraphSession] = lock.synchronized {
    held match
      case Some(s) => Right(s)
      case None => openNow()
  }

  def refresh(): Either[StorageError, GraphSession] = lock.synchronized {
    held = None
    openNow()
  }

  private def openNow(): Either[StorageError, GraphSession] =
    opens += 1
    val opened =
      try open()
      catch
        case NonFatal(e) =>
          Left(
            StorageError.Invalid(
              "graph read port",
              Vector(s"opening the port threw ${e.getClass.getSimpleName}")
            )
          )
    opened.map { port =>
      val session = GraphSession.fromPort(port)
      held = Some(session)
      session
    }
