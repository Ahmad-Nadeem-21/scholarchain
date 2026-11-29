package scholarchain.rag.offline

import java.util.concurrent.atomic.AtomicInteger

import scholarchain.core.modelcall.{EmbeddingModelIdentity, ModelCallError, TextEmbedder}
import scholarchain.storage.StorageError
import scholarchain.storage.vectors.{VectorQuery, VectorQueryPort, VectorQueryResult}

/** Counts the embedding calls that reach the model (under the budget, so a call the budget refused
  * is not counted).
  */
final class CountingEmbedder(inner: TextEmbedder) extends TextEmbedder:
  private val n = new AtomicInteger(0)
  def calls: Int = n.get
  def model: EmbeddingModelIdentity = inner.model
  def embed(text: String): Either[ModelCallError, Vector[Float]] =
    n.incrementAndGet()
    inner.embed(text)

/** Takes a request-budget slot, then asks the spend hook, before every embedding attempt of
  * `inner`; makes no call when either refuses. A budget refusal keeps its own (transient) error; a
  * spend refusal is `Permanent`, so it is never retried.
  */
final class GuardedEmbedder(
    inner: TextEmbedder,
    budget: scholarchain.storage.modelcall.RequestBudget,
    spend: SpendHook
) extends TextEmbedder:
  def model: EmbeddingModelIdentity = inner.model
  def embed(text: String): Either[ModelCallError, Vector[Float]] =
    budget.acquire().flatMap { _ =>
      val estimate = (text.length.toLong + 3L) / 4L
      spend.charge(SpendHook.EmbeddingActivity, estimate, 1).left.map(r =>
        ModelCallError.Permanent(s"spend guard refused: ${r.reason.take(200)}")
      )
    }.flatMap(_ => inner.embed(text))

/** Counts the calls made to the port, and asks the spend hook before each. */
final class GuardedQueryPort(inner: VectorQueryPort, spend: SpendHook) extends VectorQueryPort:
  private val n = new AtomicInteger(0)
  private val refusedN = new AtomicInteger(0)

  /** Calls that reached the inner port. */
  def calls: Int = n.get
  def refused: Int = refusedN.get
  def query(q: VectorQuery): Either[StorageError, VectorQueryResult] =
    spend.charge(SpendHook.QueryVectorsActivity, 0L, 1) match
      case Left(r) =>
        refusedN.incrementAndGet()
        Left(StorageError.InvalidArgument(s"spend guard refused: ${r.reason.take(200)}"))
      case Right(_) =>
        n.incrementAndGet()
        inner.query(q)

/** Builds the [[VectorSide]] over the given ports, so the services entry point passes the real
  * adapters' ports and a test passes in-memory fakes. rag builds no client.
  *
  * Layering of the rate limit and the spend guard: the embedder port, then the call counter, then
  * [[GuardedEmbedder]] (shared 55-per-minute budget, then the spend hook), then the retrying
  * embedding service. Every attempt, a retry included, takes a budget slot and is charged.
  */
object VectorSideAssembly:
  def assemble(
      vector: VectorPorts,
      settings: OfflineSettings,
      spend: SpendHook,
      sleep: Long => Unit,
      clock: () => Long
  ): VectorSide =
    val guardedPort = new GuardedQueryPort(vector.query, spend)
    val counted = new CountingEmbedder(vector.embedder)
    val service = new QueryEmbeddingService(
      new GuardedEmbedder(counted, vector.budget, spend),
      () => counted.calls,
      settings.retry,
      settings.limits.maxEmbeddingCallsPerSession,
      sleep,
      clock
    )
    val queryCalls = vector.queryWireCalls.getOrElse(() => guardedPort.calls)
    val searcher = new SemanticSearcher(
      guardedPort,
      queryCalls,
      settings.limits.maxQueryVectorsCallsPerSession,
      settings.limits.maxVectorTopK
    )
    new VectorSide(service, searcher, vector.vectorRunId)
