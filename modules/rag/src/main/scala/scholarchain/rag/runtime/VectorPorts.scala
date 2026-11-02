package scholarchain.rag.runtime

import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.storage.StorageError
import scholarchain.storage.vectors.{ExecutorVectorQueryPort, VectorQueryPort}

/** The vector read port one query uses, with the facts about the run it is pinned to (the vector
  * counterpart of [[scholarchain.rag.graph.GraphSession]]). A query takes ONE session when it
  * starts and uses it for every vector call, so all its semantic context is of one run. A later
  * refresh never changes a session already handed out.
  *
  * @param runId
  *   the vector run the port serves (the shared pointer's run)
  * @param model
  *   the embedding model that run was loaded with; a query is embedded with this model only
  * @param generation
  *   the pointer generation the port was opened on
  */
final case class VectorSession(
    port: VectorQueryPort,
    runId: String,
    model: EmbeddingModelIdentity,
    generation: Long
)

object VectorSession:
  /** The session of a real port: the facts come from the pointer the port opened on. */
  def of(port: ExecutorVectorQueryPort): VectorSession =
    val p = port.pointer
    VectorSession(port, p.runId, p.model, p.generation)

/** Hands out the current vector read port. The storage port is pinned to the pointer it opened on
  * and never refreshes itself, so a long-lived process reopens it (see [[PortRefresher]]).
  */
trait VectorPortProvider:
  /** The session of the held port; opens one on first use. */
  def current(): Either[StorageError, VectorSession]
