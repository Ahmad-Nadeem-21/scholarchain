package scholarchain.rag.retrieval

import scala.util.control.NonFatal

import scholarchain.core.model.YearWindow
import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.rag.embedding.{ModelMismatch, PinnedQueryEmbedder, QueryVector}
import scholarchain.rag.runtime.VectorPortProvider
import scholarchain.storage.StorageError
import scholarchain.rag.semantic.{
  RefusedHit,
  RetrievedHit,
  SemanticContext,
  SemanticContextBounds,
  SemanticContextBuilder,
  SemanticTextSource
}
import scholarchain.storage.s3.ObjectStoreRules
import scholarchain.storage.vectors.{
  DroppedHits,
  EmbeddingTextSource,
  EmbeddingWorkItem,
  VectorIndexType,
  VectorQuery,
  VectorQueryPort,
  VectorQueryResult
}

/** The semantic read path of the runtime workflow: question text to a bounded semantic context.
  * Everything here is descriptive-context retrieval. Nothing in this file computes or reads an
  * exact collaboration metric, and no LLM is called.
  *
  * It uses storage PORTS only: [[VectorQueryPort]] (the S3 Vectors read side, pinned to the served
  * run) and [[EmbeddingTextSource]] (the bounded, hash-checked read of a summary text from ordinary
  * S3). The rag types below carry no storage type in their fields, so synthesis and the services
  * need none of them.
  */

/** One semantic request. `topK` is bounded by the storage port (configuration, never above the
  * service limit). `topicIds` is an any-of filter on the topics a summary references. All fields
  * are typed; there is no free-form filter.
  */
final case class SemanticRequest(
    question: String,
    documentType: String,
    topK: Int,
    topicIds: Vector[String] = Vector.empty,
    entityId: Option[String] = None,
    window: Option[YearWindow] = None
)

/** Hits the vector port received and did not serve, by reason (storage's `DroppedHits`). A non-zero
  * count means the store ignored or misapplied the filter, or holds a vector this system did not
  * write. They are counted and never become items.
  */
final case class RetrievalDropped(
    otherRun: Int,
    otherModel: Int,
    outsideRequest: Int,
    malformed: Int
):
  def total: Int = otherRun + otherModel + outsideRequest + malformed

object RetrievalDropped:
  def of(d: DroppedHits): RetrievalDropped =
    RetrievalDropped(d.otherRun, d.otherModel, d.outsideRequest, d.malformed)

/** The result of one semantic retrieval.
  *
  * @param runId
  *   the run the vector port is pinned to; every item is of this run
  * @param context
  *   the compact semantic context (every item `CONTEXT_ONLY`). Hits refused before a text was
  *   fetched (another model than the pinned one, another run) are listed in `context.refused`,
  *   ahead of the ones the builder refused
  * @param dropped
  *   counts of hits the port dropped; kept visible, never turned into items
  * @param hitsReturned
  *   hits the port served (before the context bounds and refusals)
  * @param snapshots
  *   the stored `snapshotId` of each served hit, by summary ID
  */
final case class SemanticRetrieval(
    runId: String,
    context: SemanticContext,
    dropped: RetrievalDropped,
    hitsReturned: Int,
    snapshots: Map[String, String] = Map.empty
)

/** Why a retrieval produced no result. `stage` is `embed` (the query could not be embedded) or
  * `query` (the vector port refused or failed). The message is printable ASCII.
  *
  * @param mismatch
  *   set when the cause is that the query model is not the served run's model (storage's
  *   `EmbeddingModelMismatch`). It stays typed, with both identities, instead of being flattened
  *   into the message (Phase 10, P-7).
  */
final case class RetrievalError(
    stage: String,
    message: String,
    mismatch: Option[ModelMismatch] = None
)

object RetrievalError:
  /** The retrieval error of a vector port failure: a model mismatch stays typed. */
  def ofPort(e: StorageError): RetrievalError =
    RetrievalError("query", e.message, ModelMismatch.from(e))

/** The result of adapting storage hits.
  *
  * @param textItems
  *   the read request of each served hit, keyed by the rendered `textRef`: the only references a
  *   [[StorageSemanticTextSource]] built from it will fetch
  * @param snapshots
  *   the stored `snapshotId` of each served hit, by summary ID (the snapshot label of the run's
  *   inputs; used to check the vector run against the graph run)
  */
final case class AdaptedHits(
    hits: Vector[RetrievedHit],
    refused: Vector[RefusedHit],
    dropped: RetrievalDropped,
    textItems: Map[String, EmbeddingWorkItem],
    snapshots: Map[String, String] = Map.empty
)

/** Adapts storage's `VectorQueryResult` to rag's [[RetrievedHit]]s.
  *
  * Mapping: `summaryId` from the vector key; `documentType`, `entityId`, `windowKey`, `runId` and
  * `textHash` from the stored metadata; `distance` as returned; `textRef` rendered as the
  * `s3://bucket/key` URI; the embedding model fingerprint from the PINNED identity (the stored
  * metadata names only model ID and version, so dimension and metric come from the run's model).
  *
  * Refusals (listed, never turned into items): a hit whose stored `embeddingModelId` or
  * `embeddingModelVersion` differs from the pinned model; a hit whose `runId` is not the result's
  * run; a hit whose read request cannot be formed. The storage port already drops such hits and
  * counts them; this is the second line, for a port that is not the one this retriever was built
  * for. `result.dropped` is carried over unchanged.
  */
object VectorHitAdapter:
  def adapt(result: VectorQueryResult, pinned: EmbeddingModelIdentity): AdaptedHits =
    val hits = Vector.newBuilder[RetrievedHit]
    val refused = Vector.newBuilder[RefusedHit]
    val items = Map.newBuilder[String, EmbeddingWorkItem]
    val snaps = Map.newBuilder[String, String]
    result.hits.foreach { h =>
      val m = h.metadata
      val ref = h.textRef.uri
      def refuse(reason: String): Unit = refused += RefusedHit(h.key, reason)
      if m.embeddingModelId != pinned.modelId || m.embeddingModelVersion != pinned.modelVersion then
        refuse(
          s"stored vector was made by ${ObjectStoreRules.show(m.embeddingModelId)}@" +
            s"${ObjectStoreRules.show(m.embeddingModelVersion)}, the pinned model is " +
            pinned.fingerprint
        )
      else if m.runId != result.runId then
        refuse(
          s"hit is of run ${ObjectStoreRules.show(m.runId)}, the result is of run " +
            ObjectStoreRules.show(result.runId)
        )
      else
        val item =
          for
            t <- VectorIndexType.forDocumentType(m.documentType)
            i <- EmbeddingWorkItem.of(t, h.key, h.textRef, m.textHash, pinned, m.runId)
          yield i
        item match
          case Left(e) => refuse(s"read request could not be formed: ${e.message}")
          case Right(i) =>
            items += (ref -> i)
            snaps += (h.key -> m.snapshotId)
            hits += RetrievedHit(
              h.key,
              m.documentType,
              m.entityId,
              m.windowKey,
              m.runId,
              pinned.fingerprint,
              ref,
              m.textHash,
              h.distance
            )
    }
    AdaptedHits(
      hits.result(),
      refused.result(),
      RetrievalDropped.of(result.dropped),
      items.result(),
      snaps.result()
    )

/** A [[SemanticTextSource]] over storage's read of a summary text. It fetches only the references
  * the adapter produced for this retrieval (`items`); any other reference, including one an
  * attacker wrote into a text, is refused before any read. The read itself is storage's
  * ([[EmbeddingTextSource]]: bounded, and checked against the hit's `textHash`); the context
  * builder checks the hash again.
  */
final class StorageSemanticTextSource(
    reader: EmbeddingTextSource,
    items: Map[String, EmbeddingWorkItem]
) extends SemanticTextSource:
  def fetch(textRef: String): Either[String, String] =
    items.get(textRef) match
      case None => Left("text reference was not returned by this retrieval")
      case Some(item) =>
        try reader.text(item).left.map(e => e.message)
        catch case NonFatal(_) => Left("text source failed")

/** Query embedding, vector query, adapter and context builder, in that order. No LLM call.
  *
  * The question is embedded by the [[PinnedQueryEmbedder]] (the run's model; another model is
  * refused when it is built). The port refuses a query vector of another model than the run's, and
  * adds the run filter itself. A texts-reader or a bound that is wrong is a construction error of
  * the caller, not something a question can change.
  */
final class SemanticRetriever private (
    embedder: PinnedQueryEmbedder,
    portOf: () => Either[StorageError, VectorQueryPort],
    texts: EmbeddingTextSource,
    bounds: SemanticContextBounds
):
  /** A retriever over one fixed port. */
  def this(
      embedder: PinnedQueryEmbedder,
      port: VectorQueryPort,
      texts: EmbeddingTextSource,
      bounds: SemanticContextBounds
  ) = this(embedder, () => Right(port), texts, bounds)

  /** The retriever fixed to the port this one holds NOW. A retriever built over a
    * [[VectorPortProvider]] asks the provider on every call; one query calls this once and uses the
    * result for all its vector calls, so the whole query is answered from one run even if a refresh
    * swaps the port meanwhile. A fixed retriever returns itself. A provider failure is kept and
    * returned by every call of the snapshot (a typed `query` error).
    */
  def snapshot(): SemanticRetriever =
    val held = portOf()
    new SemanticRetriever(embedder, () => held, texts, bounds)

  /** The model the run was loaded with (the only model a query is embedded with). */
  def pinned: EmbeddingModelIdentity = embedder.pinned

  /** Embeds the question text once, so several vector queries of one question share the vector. */
  def embed(question: String): Either[RetrievalError, QueryVector] =
    if question == null then Left(RetrievalError("embed", "the question is missing"))
    else embedder.embedQuery(question).left.map(e => RetrievalError("embed", e.message))

  def retrieve(request: SemanticRequest): Either[RetrievalError, SemanticRetrieval] =
    if incomplete(request) then Left(RetrievalError("query", "a semantic request is incomplete"))
    else embed(request.question).flatMap(retrieveEmbedded(_, request))

  private def incomplete(request: SemanticRequest): Boolean =
    request == null || request.question == null || request.documentType == null ||
      request.topicIds == null || request.entityId == null || request.window == null

  /** The query with an embedding already made by [[embed]]; `request.question` is not read. */
  def retrieveEmbedded(
      q: QueryVector,
      request: SemanticRequest
  ): Either[RetrievalError, SemanticRetrieval] =
    if q == null || request == null || request.documentType == null || request.topicIds == null ||
      request.entityId == null || request.window == null
    then Left(RetrievalError("query", "a semantic request is incomplete"))
    else
      for result <- portOf().flatMap(
          _.query(
            VectorQuery(
              request.documentType,
              q.vector,
              q.model,
              request.topK,
              request.entityId,
              request.window,
              request.topicIds
            )
          )
        ).left.map(RetrievalError.ofPort)
      yield
        val adapted = VectorHitAdapter.adapt(result, embedder.pinned)
        val built = new SemanticContextBuilder(
          bounds,
          new StorageSemanticTextSource(texts, adapted.textItems),
          embedder.pinned
        ).build(adapted.hits)
        SemanticRetrieval(
          result.runId,
          built.copy(refused = adapted.refused ++ built.refused),
          adapted.dropped,
          result.hits.size,
          adapted.snapshots
        )

object SemanticRetriever:
  /** A retriever that asks `ports` for the current vector port on every call (use
    * [[SemanticRetriever.snapshot]] once per query to pin it). The pinned embedder is the
    * deployment's model: a refresh to a run of another model is reported as a typed
    * `EmbeddingModelMismatch` by the port, never served.
    */
  def over(
      embedder: PinnedQueryEmbedder,
      ports: VectorPortProvider,
      texts: EmbeddingTextSource,
      bounds: SemanticContextBounds
  ): SemanticRetriever =
    new SemanticRetriever(embedder, () => ports.current().map(_.port), texts, bounds)
