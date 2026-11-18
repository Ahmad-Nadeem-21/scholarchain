package scholarchain.storage.vectors

import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectStoreRules

/** What to do with one vector, given what the index holds under its key. These are the rules of the
  * batch loader (D-03, `S3VectorsRunLoader.classify`), stated once for the embedder service and the
  * enqueue mode, which write the same vectors by another path.
  *
  *   - [[New]]: nothing is stored: embed and put;
  *   - [[Reembed]]: stored under another model ID or version: embed and put;
  *   - [[Rewrite]]: same model, metadata differs (run, snapshot, versions, evidence IDs): put again
  *     with the STORED embedding (S3 Vectors has no metadata-only update). Only when the stored
  *     embedding has the model's dimension, otherwise [[Reembed]];
  *   - [[Unchanged]]: same model and exactly the metadata this record would write: nothing to do;
  *   - [[Conflict]]: the stored vector's key-bound metadata (document type, entity ID, window key)
  *     or text hash differs, or its metadata cannot be read. A key never refers to different text
  *     (law 3), so the stored vector is not overwritten and the record is not attached to it.
  */
enum VectorDecision:
  case New
  case Reembed
  case Rewrite(stored: Vector[Float])
  case Unchanged
  case Conflict(code: String, detail: String)

object VectorDecision:
  /** The decision for a stored vector whose metadata was already read. The embedding is not known
    * here, so a same-model metadata difference is [[MetadataOnly.Rewrite]]; [[of]] turns it into
    * [[VectorDecision.Rewrite]] or [[VectorDecision.Reembed]] by the stored embedding's size.
    */
  enum MetadataOnly:
    case Reembed
    case Unchanged
    case Rewrite
    case KeyConflict(fields: Vector[String])

  /** The single place the metadata rules live: the batch loader and the embedder both call it. */
  def ofMetadata(
      md: VectorMetadata,
      model: EmbeddingModelIdentity,
      old: VectorMetadata
  ): MetadataOnly =
    val unequal = Vector(
      VectorMetadataSchema.DocumentType -> (old.documentType != md.documentType),
      VectorMetadataSchema.EntityId -> (old.entityId != md.entityId),
      VectorMetadataSchema.WindowKey -> (old.windowKey != md.windowKey),
      VectorMetadataSchema.TextHash -> (old.textHash != md.textHash)
    ).collect { case (n, true) => n }
    if unequal.nonEmpty then MetadataOnly.KeyConflict(unequal)
    else if old.embeddingModelId != model.modelId ||
      old.embeddingModelVersion != model.modelVersion
    then MetadataOnly.Reembed
    else if old == md then MetadataOnly.Unchanged
    else MetadataOnly.Rewrite

  def of(
      key: String,
      md: VectorMetadata,
      model: EmbeddingModelIdentity,
      stored: Option[StoredVector]
  ): VectorDecision =
    stored match
      case None => New
      case Some(sv) =>
        val old = sv.metadata match
          case o: ujson.Obj => VectorMetadata.fromJson(o)
          case _ => Left(StorageError.IntegrityFailure("stored metadata is not an object"))
        old match
          case Left(_) =>
            Conflict(
              "StoredMetadataUnreadable",
              s"vector ${ObjectStoreRules.show(key)} exists but its metadata cannot be read; it " +
                "is not overwritten"
            )
          case Right(o) =>
            ofMetadata(md, model, o) match
              case MetadataOnly.KeyConflict(fields) =>
                Conflict(
                  "KeyConflict",
                  s"vector ${ObjectStoreRules.show(key)} holds another ${fields.mkString(", ")} " +
                    "than the record: a key never refers to different text"
                )
              case MetadataOnly.Reembed => Reembed
              case MetadataOnly.Unchanged => Unchanged
              case MetadataOnly.Rewrite =>
                sv.embedding.filter(_.size == model.dimension) match
                  case Some(e) => Rewrite(e)
                  case None => Reembed
