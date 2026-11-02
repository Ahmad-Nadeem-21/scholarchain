package scholarchain.rag.runtime

import scholarchain.rag.embedding.ModelMismatch

/** What is known about the semantic (vector) side of the runtime (Phase 10, P-7).
  *
  *   - [[Unknown]]: nothing observed yet; not a fault;
  *   - [[Ok]]: the last observation was healthy (a vector call was served, or the served run's
  *     model equals the query model);
  *   - [[ModelMismatchDetected]]: the served vector run was loaded with another embedding model
  *     than this deployment embeds queries with. Semantic context cannot be served until the
  *     deployment's model configuration and the loaded run agree again. The deterministic graph
  *     path is unaffected.
  */
sealed trait SemanticHealth:
  /** False when this deployment should report not-ready (`/readyz`). */
  def ready: Boolean

  /** The stable code of the fault, if there is one. */
  def code: Option[String]

object SemanticHealth:
  case object Unknown extends SemanticHealth:
    def ready: Boolean = true
    def code: Option[String] = None

  case object Ok extends SemanticHealth:
    def ready: Boolean = true
    def code: Option[String] = None

  final case class ModelMismatchDetected(mismatch: ModelMismatch) extends SemanticHealth:
    def ready: Boolean = false
    def code: Option[String] = Some(ModelMismatch.Code)

/** The refresh history of one port. A failed refresh keeps the old port serving (see
  * [[PortRefresher]]), so a failure alone does not make the runtime not ready.
  *
  * @param runId
  *   the run of the held port, if one is held
  * @param generation
  *   the pointer generation of the held port
  * @param refreshes
  *   successful reopens (including the first open)
  * @param failures
  *   failed reopens
  * @param lastFailure
  *   the printable-ASCII message of the last failed reopen, cleared by the next success
  * @param lastAttemptMs
  *   the tick of the last attempt
  */
final case class PortStatus(
    runId: Option[String],
    generation: Option[Long],
    refreshes: Int,
    failures: Int,
    lastFailure: Option[String],
    lastAttemptMs: Option[Long]
)

object PortStatus:
  val Empty: PortStatus = PortStatus(None, None, 0, 0, None, None)

/** A point-in-time reading of the runtime's health.
  *
  * @param semantic
  *   the vector side
  * @param graph
  *   the graph port
  * @param vector
  *   the vector port
  */
final case class HealthSnapshot(semantic: SemanticHealth, graph: PortStatus, vector: PortStatus):
  /** False when the runtime must report not-ready: today exactly when an embedding model mismatch
    * is detected. Services map this to `/readyz` and decide separately whether a port that was
    * never opened is not-ready.
    */
  def ready: Boolean = semantic.ready

  /** The stable codes of every reason the runtime is not ready; empty when [[ready]]. */
  def notReadyCodes: Vector[String] = semantic.code.toVector

/** The small readiness signal services read (Phase 10, P-7). It holds values only; nothing in it
  * calls a store or a model. It is written by the [[PortRefresher]] (after each reopen) and by the
  * [[scholarchain.rag.pipeline.QueryPipeline]] (after each query that used the vector side), and
  * read by the service. The last observation wins, so a corrected configuration or a reload with
  * the right model clears the fault.
  */
final class RuntimeHealth:
  private val lock = new Object
  private var semanticState: SemanticHealth = SemanticHealth.Unknown
  private var graphState: PortStatus = PortStatus.Empty
  private var vectorState: PortStatus = PortStatus.Empty

  def snapshot(): HealthSnapshot = lock.synchronized {
    HealthSnapshot(semanticState, graphState, vectorState)
  }

  def ready: Boolean = snapshot().ready

  /** A query found (or a refresh found) that the query model is not the served run's. */
  def semanticMismatch(m: ModelMismatch): Unit = lock.synchronized {
    semanticState = SemanticHealth.ModelMismatchDetected(m)
  }

  /** A healthy observation. It never replaces a mismatch that was observed by a newer reading of
    * the SAME facts; callers only call it after a reading that contradicts the mismatch.
    */
  def semanticOk(): Unit = lock.synchronized { semanticState = SemanticHealth.Ok }

  private[runtime] def graphStatus(s: PortStatus): Unit = lock.synchronized { graphState = s }
  private[runtime] def vectorStatus(s: PortStatus): Unit = lock.synchronized { vectorState = s }
