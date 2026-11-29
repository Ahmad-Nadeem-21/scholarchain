package scholarchain.rag.offline

import scala.collection.mutable

import scholarchain.core.modelcall.{EmbeddingModelIdentity, ModelCallError, TextEmbedder}

/** A query embedding with the model that made it and what getting it cost.
  *
  * @param cacheHit
  *   true when the vector came from this session's cache (no call was made)
  * @param wireCalls
  *   model calls this request made, retries included; 0 on a cache hit
  * @param latencyMs
  *   wall time of the calls of THIS request (0 on a hit; `originalLatencyMs` is the first call's)
  */
final case class EmbeddedQuery(
    vector: Vector[Float],
    model: EmbeddingModelIdentity,
    cacheHit: Boolean,
    wireCalls: Int,
    latencyMs: Double,
    originalLatencyMs: Double
)

/** Session counters of the embedding service, for the end-of-run report. */
final case class EmbeddingStats(
    requests: Int,
    cacheHits: Int,
    wireCalls: Int,
    retries: Int,
    failures: Int
)

/** Embeds query texts with the run's model, once per distinct text: the vector made for the
  * vector-only mode is reused by the fused mode, so 293 queries cost 293 embeddings in three modes,
  * not 586.
  *
  * The `embedder` passed in is the shared one: in production it is the Titan adapter behind the
  * 55-per-minute request budget, so every attempt, a retry included, takes a rate slot. A transient
  * error is retried, at most `retry.maxAttempts` attempts in all, with a doubling delay capped at
  * `retry.maxDelayMs`; a permanent or invalid-input error is returned at once. After `maxWireCalls`
  * model calls in the session no further call is made (a hard stop on cost).
  *
  * `wireCalls` reads the count of calls that reached the model (a counting layer under the rate
  * limiter); the service only reports its difference. One thread at a time (the protocol is
  * sequential).
  */
final class QueryEmbeddingService(
    embedder: TextEmbedder,
    wireCalls: () => Int,
    retry: RetrySettings,
    maxWireCalls: Int,
    sleep: Long => Unit,
    clock: () => Long
):
  private val cache = mutable.Map.empty[String, (Vector[Float], Double)]
  private var requests, hits, retries, failures = 0

  def model: EmbeddingModelIdentity = embedder.model

  def stats: EmbeddingStats = EmbeddingStats(requests, hits, wireCalls(), retries, failures)

  def embed(text: String): Either[ModelCallError, EmbeddedQuery] =
    requests += 1
    cache.get(text) match
      case Some((v, first)) =>
        hits += 1
        Right(EmbeddedQuery(v, embedder.model, true, 0, 0.0, first))
      case None =>
        val before = wireCalls()
        val start = clock()
        attempt(text, 1) match
          case Right(v) =>
            val ms = (clock() - start).toDouble
            cache(text) = (v, ms)
            Right(EmbeddedQuery(v, embedder.model, false, wireCalls() - before, ms, ms))
          case Left(e) =>
            failures += 1
            Left(e)

  private def attempt(text: String, n: Int): Either[ModelCallError, Vector[Float]] =
    if wireCalls() >= maxWireCalls then
      Left(
        ModelCallError.Permanent(
          s"the session cap of $maxWireCalls embedding calls is reached; no call was made"
        )
      )
    else
      embedder.embedChecked(text) match
        case Left(_: ModelCallError.Transient) if n < retry.maxAttempts =>
          retries += 1
          sleep(math.min(retry.maxDelayMs, retry.baseDelayMs << (n - 1)))
          attempt(text, n + 1)
        case other => other
