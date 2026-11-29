package scholarchain.rag.offline

import scholarchain.core.modelcall.TextEmbedder
import scholarchain.storage.modelcall.RequestBudget
import scholarchain.storage.vectors.VectorQueryPort

/** A spend guard refused an activity. Nothing was called. */
final case class Refusal(reason: String)

/** The optional spend hook (P16-V2-R2, decision 4). The services entry point plugs storage's spend
  * ledger in here; rag knows nothing about a ledger or a price.
  *
  * The retriever calls `charge` BEFORE every Titan embedding wire call (a retry included) and
  * BEFORE every QueryVectors call it makes, and makes no call when the hook returns a [[Refusal]].
  * A refused embedding is a `Permanent` model error (never retried); a refused QueryVectors is an
  * error line for that query.
  *
  * `tokens` is an ESTIMATE made before the call (the text length over four, rounded up); the ledger
  * behind the hook owns the real accounting. `calls` is the number of wire calls about to be made
  * (1). A QueryVectors call that the vector port retries internally is charged once: the port's own
  * retries are not visible to rag.
  */
trait SpendHook:
  def charge(activity: String, tokens: Long, calls: Int): Either[Refusal, Unit]

object SpendHook:
  /** The activity names the retriever passes. */
  val EmbeddingActivity: String = "titan-embedding"
  val QueryVectorsActivity: String = "query-vectors"

  /** No spend guard: every charge is allowed. */
  val Unlimited: SpendHook = (_, _, _) => Right(())

/** The runtime's evidence-bundle path (`RetrievalMode.FUSED`), seen from the offline retriever as a
  * port. No implementation lives in rag yet (see [[OfflineMode.Fused]]); when one exists, it
  * returns the bundle's own order as ranked vector keys, with no score fusion.
  */
trait FusedBundlePort:
  def version: String
  def retrieve(q: OfflineQuery, k: Int): Either[String, Retrieval]

/** The vector side, as ports: no client is built in rag.
  *
  * @param query
  *   an OPENED storage read port pinned to `vectorRunId` (every query is run-filtered by it)
  * @param embedder
  *   the query embedder (a port); its identity is the embedding model of the run
  * @param budget
  *   the shared requests-per-minute budget, passed in as a value; every embedding attempt, a retry
  *   included, takes one slot
  * @param queryWireCalls
  *   the count of QueryVectors wire calls behind `query` (retries of the port included), when the
  *   caller can tell; otherwise rag counts the calls it makes to `query`
  */
final case class VectorPorts(
    query: VectorQueryPort,
    embedder: TextEmbedder,
    budget: RequestBudget,
    vectorRunId: String,
    queryWireCalls: Option[() => Int] = None
)

/** Everything a session needs from outside rag.
  *
  * @param vector
  *   `None` for a graph-only session; the vector modes then refuse with a clear message
  * @param indexNames
  *   the wire names of the indexes, for `meta`
  * @param spend
  *   the optional spend hook (default: none)
  * @param fused
  *   the optional runtime evidence-bundle path
  * @param clock
  *   monotonic milliseconds (latencies)
  * @param sleep
  *   waits the given milliseconds (embedding retry delays)
  * @param close
  *   releases whatever the caller opened, when the session ends
  */
final case class OfflinePorts(
    vector: Option[VectorPorts],
    indexNames: Vector[String],
    spend: SpendHook = SpendHook.Unlimited,
    fused: Option[FusedBundlePort] = None,
    clock: () => Long = () => System.nanoTime() / 1000000L,
    sleep: Long => Unit = ms => Thread.sleep(ms),
    close: () => Unit = () => ()
)

/** What the caller needs to open its ports, known only after the local inputs are read.
  *
  * @param windows
  *   the distinct window keys of the key index (the vector run pointer is pinned to them)
  */
final case class PortsRequest(
    settings: OfflineSettings,
    vectorRunId: String,
    windows: Vector[String],
    log: String => Unit
):
  /** The vector top-k bound of the run (the public API does not expose the settings record). */
  def maxVectorTopK: Int = settings.limits.maxVectorTopK

  /** The requests-per-minute bound of the run. */
  def requestsPerMinute: Int = settings.requestsPerMinute

/** Opens the ports for a `--serve` session that asked for vectors. A `Left` is `(exit code,
  * message)`. The services entry point supplies one; the rag-only main supplies none.
  */
type PortsFactory = PortsRequest => Either[(Int, String), OfflinePorts]
