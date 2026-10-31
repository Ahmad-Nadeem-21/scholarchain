package scholarchain.rag.embedding

import scholarchain.core.config.EmbeddingModelSettings
import scholarchain.core.modelcall.{EmbeddingModelIdentity, ModelCallError, TextEmbedder}

/** How the embedding model identity flows through ScholarChain (Phase 8, D-04), and the rag-side
  * rules that follow from it.
  *
  *   1. Source of truth. The identity (model ID, model version, dimension, distance metric) comes
  *      from configuration: core `Settings.embedding` gives [[EmbeddingModelSettings]], and
  *      [[EmbeddingVersioning.pinFromSettings]] makes the core [[EmbeddingModelIdentity]]. Nothing
  *      here names a model.
  *   2. Stored with every vector. The vector loader (storage) records the model fingerprint with
  *      each vector and in the index. The fingerprint (`modelId@modelVersion/dimension/metric`)
  *      contains every field of the identity, so a change of model ID, model version, dimension or
  *      metric changes it.
  *   3. A change forces re-embedding. A summaryId does not contain the model (it is core ChunkId
  *      over entity, template version, document type, text hash), so the same text keeps its ID
  *      across a model change. The stored fingerprint is therefore the only signal that a vector is
  *      stale: [[EmbeddingVersioning.decide]] returns [[ReembedDecision.Reembed]] whenever the
  *      stored fingerprint differs from the current one, and never reuses a vector across models.
  *   4. Query vectors use the pinned run's model. A query is embedded with [[PinnedQueryEmbedder]],
  *      which is built for the model the served run was loaded with and refuses an embedder of any
  *      other identity. The storage query port refuses a query vector whose model differs from the
  *      run's, so both sides enforce the same rule.
  *   5. Independence of template and model versions. The template version
  *      (`SummaryTemplate.FormatVersion`) is part of every summaryId and says how the text was
  *      generated. The model version says which model embedded the text. Bumping the first re-keys
  *      every summary (and forces re-embedding because every ID is new); bumping the second keeps
  *      every summaryId and forces re-embedding through rule 3. Neither version is derived from the
  *      other.
  */
object EmbeddingVersioning:
  /** The identity of the model a deployment is configured for, validated by core. */
  def pinFromSettings(
      settings: EmbeddingModelSettings
  ): Either[Vector[String], EmbeddingModelIdentity] =
    EmbeddingModelIdentity.fromSettings(settings)

  /** What to do with the stored vector of one summary when the current model is `current`.
    *
    * @param storedFingerprint
    *   the fingerprint stored with the existing vector of that summaryId, if there is one
    */
  def decide(
      storedFingerprint: Option[String],
      current: EmbeddingModelIdentity
  ): ReembedDecision =
    storedFingerprint match
      case None => ReembedDecision.EmbedNew
      case Some(s) if s == current.fingerprint => ReembedDecision.Reuse
      case Some(s) =>
        ReembedDecision.Reembed(
          s"stored vector was made by $s, the current model is ${current.fingerprint}"
        )

/** The outcome of [[EmbeddingVersioning.decide]]. */
enum ReembedDecision:
  /** No vector exists for the summaryId: embed it. */
  case EmbedNew

  /** A vector exists and was made by the current model: keep it (deduplication by summaryId). */
  case Reuse

  /** A vector exists but another model made it: embed again and overwrite. */
  case Reembed(reason: String)

/** A query embedding together with the identity of the model that made it. */
final case class QueryVector(model: EmbeddingModelIdentity, vector: Vector[Float])

/** Embeds query text with exactly the model a run was loaded with. */
final class PinnedQueryEmbedder private (
    embedder: TextEmbedder,
    val pinned: EmbeddingModelIdentity
):
  /** The embedding of `text`, checked for size and finiteness (core `embedChecked`). */
  def embedQuery(text: String): Either[ModelCallError, QueryVector] =
    embedder.embedChecked(text).map(QueryVector(pinned, _))

object PinnedQueryEmbedder:
  /** Refuses an embedder whose identity is not exactly `runModel` (the model the served run's
    * vectors were made by). There is no fallback model.
    */
  def of(
      embedder: TextEmbedder,
      runModel: EmbeddingModelIdentity
  ): Either[String, PinnedQueryEmbedder] =
    if embedder == null || runModel == null then Left("embedder and run model are required")
    else if embedder.model != runModel then
      Left(
        s"query embedder is ${embedder.model.fingerprint} but the run was loaded with " +
          s"${runModel.fingerprint}; a query vector from another model is refused"
      )
    else Right(new PinnedQueryEmbedder(embedder, runModel))
