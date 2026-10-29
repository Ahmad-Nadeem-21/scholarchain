package scholarchain.storage.vectors

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectStoreRules

/** The metadata layout of every vector (all five indexes use the same one).
  *
  * Law 2: long text and generated profiles live in ordinary S3; vector metadata holds compact
  * filterable fields and references only. The summary text is NOT in the metadata. Its object is at
  * `KeyLayout.summaryText(summaryId)` in ordinary S3, derived from the vector key, so no reference
  * has to be stored for it.
  *
  * Filterable (usable in query filters, at most 2 KB per vector):
  *
  *   - `documentType`, `entityId`, `windowKey` (key-bound: they are inputs of `summaryId` or stated
  *     in the text; `windowKey` is absent for paper and topic documents);
  *   - `runId`, `snapshotId`, `sourceVersion`, `metricVersion` (overwritten on every load); `runId`
  *     is filterable on purpose: until a deletion plan is approved old vectors stay in the index,
  *     and the query side must serve only vectors of the current run (S4c);
  *   - `embeddingModelId`, `embeddingModelVersion` (law 3: the model version is always stored; the
  *     skip-re-embed decision compares them).
  *
  * Non-filterable (declared when the index is created, immutable afterwards; retrievable, not
  * searchable):
  *
  *   - `evidenceIds` (overwritten on every load): the IDs the summary was built from. A list is too
  *     large for the 2 KB filterable budget (a paper or profile lists dozens of IDs);
  *   - `textHash`: the content hash of the text in ordinary S3, so a reader can check the object it
  *     fetches.
  *
  * Fields Spark does not provide, and that this layout therefore does not invent: a paper's year
  * and a source dataset as columns (the summaries table has the year only inside the text and
  * `provenance.sourceDataset` is always `scholarchain`), a topic or institution column on documents
  * other than topics (Spark emits no institution summaries), a community column on researcher
  * profiles (the community ID is only an evidence ID).
  */
object VectorMetadataSchema:
  val DocumentType = "documentType"
  val EntityId = "entityId"
  val WindowKey = "windowKey"
  val RunId = "runId"
  val SnapshotId = "snapshotId"
  val SourceVersion = "sourceVersion"
  val MetricVersion = "metricVersion"
  val EmbeddingModelId = "embeddingModelId"
  val EmbeddingModelVersion = "embeddingModelVersion"
  val EvidenceIds = "evidenceIds"
  val TextHash = "textHash"

  val FilterableKeys: Vector[String] = Vector(
    DocumentType,
    EntityId,
    WindowKey,
    RunId,
    SnapshotId,
    SourceVersion,
    MetricVersion,
    EmbeddingModelId,
    EmbeddingModelVersion
  )

  /** The non-filterable keys every index is created with. */
  val NonFilterableKeys: Vector[String] = Vector(EvidenceIds, TextHash)

  val AllKeys: Vector[String] = FilterableKeys ++ NonFilterableKeys

  /** Overwritten on every load, also for a key whose embedding is reused (D-03 item 3). */
  val OverwrittenKeys: Vector[String] =
    Vector(RunId, SnapshotId, SourceVersion, MetricVersion, EvidenceIds)

  /** Fixed by the key. */
  val KeyBoundKeys: Vector[String] = Vector(DocumentType, EntityId, WindowKey)

  // Per-field caps, in characters. With the 2 KB filterable budget they bound a record in the
  // worst ASCII case at about 1.3 KB; the byte count of the actual record is checked as well.
  val MaxDocumentTypeChars = 32
  val MaxEntityIdChars = 256
  val MaxWindowKeyChars = 9
  val MaxRunIdChars = 128
  val MaxSnapshotIdChars = 64
  val MaxSourceVersionChars = 256
  val MaxMetricVersionChars = 128
  val MaxModelIdChars = 128
  val MaxModelVersionChars = 128
  val MaxEvidenceIdChars = 256

/** The metadata of one vector. Build it with [[VectorMetadata.of]], which enforces the caps and the
  * service limits; read one back with [[VectorMetadata.fromJson]], which is strict.
  */
final case class VectorMetadata(
    documentType: String,
    entityId: String,
    windowKey: Option[String],
    runId: String,
    snapshotId: String,
    sourceVersion: String,
    metricVersion: String,
    embeddingModelId: String,
    embeddingModelVersion: String,
    evidenceIds: Vector[String],
    textHash: String
):
  import VectorMetadataSchema as S

  def filterableJson: ujson.Obj =
    val o = ujson.Obj(
      S.DocumentType -> documentType,
      S.EntityId -> entityId
    )
    windowKey.foreach(w => o(S.WindowKey) = w)
    o(S.RunId) = runId
    o(S.SnapshotId) = snapshotId
    o(S.SourceVersion) = sourceVersion
    o(S.MetricVersion) = metricVersion
    o(S.EmbeddingModelId) = embeddingModelId
    o(S.EmbeddingModelVersion) = embeddingModelVersion
    o

  def nonFilterableJson: ujson.Obj =
    ujson.Obj(
      S.EvidenceIds -> ujson.Arr.from(evidenceIds.map(ujson.Str(_))),
      S.TextHash -> textHash
    )

  /** The whole metadata object as PutVectors takes it. */
  def toJson: ujson.Obj =
    val o = filterableJson
    nonFilterableJson.value.foreach((k, v) => o(k) = v)
    o

  /** Only the keys a loader overwrites on every load. */
  def overwrittenJson: ujson.Obj =
    val all = toJson
    ujson.Obj.from(S.OverwrittenKeys.map(k => k -> all(k)))

  def filterableBytes: Int = ujson.write(filterableJson).getBytes(UTF_8).length
  def totalBytes: Int = ujson.write(toJson).getBytes(UTF_8).length
  def keyCount: Int = toJson.value.size

object VectorMetadata:
  import VectorMetadataSchema as S

  /** The metadata of a record embedded by `model`. Refuses (nothing is truncated) a field over its
    * cap, a filterable part over the service's 2 KB, a total over 40 KB, or more than 50 keys.
    */
  def of(
      record: SummaryRecord,
      model: EmbeddingModelIdentity,
      limits: VectorLimits = VectorLimits.Default
  ): Either[StorageError, VectorMetadata] =
    val m = VectorMetadata(
      record.documentType,
      record.entityId,
      record.windowKey,
      record.runId,
      record.snapshotId,
      record.sourceVersion,
      record.metricVersion,
      model.modelId,
      model.modelVersion,
      record.evidenceIds,
      record.textHash
    )
    check(m, limits).map(_ => m)

  private def check(m: VectorMetadata, limits: VectorLimits): Either[StorageError, Unit] =
    val caps = Vector(
      (S.DocumentType, m.documentType, S.MaxDocumentTypeChars),
      (S.EntityId, m.entityId, S.MaxEntityIdChars),
      (S.WindowKey, m.windowKey.getOrElse(""), S.MaxWindowKeyChars),
      (S.RunId, m.runId, S.MaxRunIdChars),
      (S.SnapshotId, m.snapshotId, S.MaxSnapshotIdChars),
      (S.SourceVersion, m.sourceVersion, S.MaxSourceVersionChars),
      (S.MetricVersion, m.metricVersion, S.MaxMetricVersionChars),
      (S.EmbeddingModelId, m.embeddingModelId, S.MaxModelIdChars),
      (S.EmbeddingModelVersion, m.embeddingModelVersion, S.MaxModelVersionChars)
    )
    val problems =
      caps.collect {
        case (k, v, max) if v.length > max => s"$k is ${v.length} characters, over $max"
      } ++ m.evidenceIds.zipWithIndex.collect {
        case (e, i) if e.length > S.MaxEvidenceIdChars =>
          s"evidenceIds[$i] is ${e.length} characters, over ${S.MaxEvidenceIdChars}"
      }
    if problems.nonEmpty then Left(StorageError.Invalid("vector metadata", problems))
    else if m.keyCount > limits.maxMetadataKeys then
      Left(StorageError.TooLarge(
        "vector metadata keys",
        m.keyCount.toLong,
        limits.maxMetadataKeys.toLong
      ))
    else if m.filterableBytes > limits.maxFilterableMetadataBytes then
      Left(
        StorageError.TooLarge(
          "filterable vector metadata (bytes)",
          m.filterableBytes.toLong,
          limits.maxFilterableMetadataBytes.toLong
        )
      )
    else if m.totalBytes > limits.maxTotalMetadataBytes then
      Left(
        StorageError.TooLarge(
          "vector metadata (bytes)",
          m.totalBytes.toLong,
          limits.maxTotalMetadataBytes.toLong
        )
      )
    else Right(())

  /** Strict reader of stored metadata: every key but `windowKey` present, no other key, the right
    * JSON types. The service limits are checked again on what was read.
    */
  def fromJson(
      o: ujson.Obj,
      limits: VectorLimits = VectorLimits.Default
  ): Either[StorageError, VectorMetadata] =
    val problems = scala.collection.mutable.ArrayBuffer.empty[String]
    def text(k: String, required: Boolean = true): Option[String] = o.value.get(k) match
      case Some(ujson.Str(s)) if s.nonEmpty => Some(s)
      case Some(ujson.Str(_)) => problems += s"$k is blank"; None
      case Some(_) => problems += s"$k must be a string"; None
      case None =>
        if required then problems += s"$k is missing"
        None
    o.value.keys.toVector.sorted.filterNot(S.AllKeys.contains).foreach(k =>
      problems += s"unknown key ${ObjectStoreRules.show(k)}"
    )
    val evidence = o.value.get(S.EvidenceIds) match
      case Some(ujson.Arr(xs)) =>
        xs.toVector.flatMap {
          case ujson.Str(s) if s.nonEmpty => Some(s)
          case _ => problems += "evidenceIds must hold only non-blank strings"; None
        }
      case Some(_) => problems += "evidenceIds must be an array"; Vector.empty
      case None => problems += "evidenceIds is missing"; Vector.empty
    val m = VectorMetadata(
      text(S.DocumentType).getOrElse(""),
      text(S.EntityId).getOrElse(""),
      text(S.WindowKey, required = false),
      text(S.RunId).getOrElse(""),
      text(S.SnapshotId).getOrElse(""),
      text(S.SourceVersion).getOrElse(""),
      text(S.MetricVersion).getOrElse(""),
      text(S.EmbeddingModelId).getOrElse(""),
      text(S.EmbeddingModelVersion).getOrElse(""),
      evidence,
      text(S.TextHash).getOrElse("")
    )
    if problems.nonEmpty then Left(StorageError.Invalid("vector metadata", problems.toVector))
    else check(m, limits).map(_ => m)
