package scholarchain.storage.vectors

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.modelcall.EmbeddingModelIdentity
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
  * Derived filterable keys (Phase 8, D-04 item 3, no Spark change): `topicIds` is the list of topic
  * IDs a summary references, taken from its `evidenceIds` and identified strictly by the topic ID
  * format ([[TopicIds]]); `topicIdsTruncated` is `true` (and is absent otherwise) when the summary
  * references more than [[VectorMetadataSchema.MaxTopicIds]] topics. Both are recomputed from the
  * record on every load; like `evidenceIds` they are overwritten, never key-bound. `topicIds` is
  * absent when the summary references no topic (an empty list is not written).
  *
  * Recorded deviations (D-04 item 3): there is NO `sourceDataset` key (Spark's
  * `provenance.sourceDataset` is the constant `scholarchain`, so a column would carry no
  * information) and there are NO institution IDs (Spark emits no institution summaries, so no
  * summary references an institution).
  *
  * Fields Spark does not provide, and that this layout therefore does not invent: a paper's year
  * (the summaries table has the year only inside the text), a community column on researcher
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
  val TopicIds = "topicIds"
  val TopicIdsTruncated = "topicIdsTruncated"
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
    EmbeddingModelVersion,
    TopicIds,
    TopicIdsTruncated
  )

  /** The non-filterable keys every index is created with. */
  val NonFilterableKeys: Vector[String] = Vector(EvidenceIds, TextHash)

  val AllKeys: Vector[String] = FilterableKeys ++ NonFilterableKeys

  /** Derived from `evidenceIds` on every load (so overwritten with it). They are not Spark columns;
    * [[OverwrittenKeys]] stays exactly Spark's list.
    */
  val DerivedKeys: Vector[String] = Vector(TopicIds, TopicIdsTruncated)

  /** Overwritten on every load, also for a key whose embedding is reused (D-03 item 3). Exactly the
    * `overwrittenMetadataColumns` of Spark's manifest.
    */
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

  /** Most topic IDs kept in the filterable `topicIds`, and the longest one (the format allows
    * `openalex:T` plus 1 to 20 digits, 30 characters). With the caps above, the worst filterable
    * record is about 1.9 KB of the 2 KB budget (pinned by a test); the byte count of the actual
    * record is still checked.
    */
  val MaxTopicIds = 16
  val MaxTopicIdChars = 30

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
    textHash: String,
    topicIds: Vector[String] = Vector.empty,
    topicIdsTruncated: Boolean = false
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
    if topicIds.nonEmpty then o(S.TopicIds) = ujson.Arr.from(topicIds.map(ujson.Str(_)))
    if topicIdsTruncated then o(S.TopicIdsTruncated) = ujson.True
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
    val (topics, truncated) = TopicIds.from(record.evidenceIds)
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
      record.textHash,
      topics,
      truncated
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
      } ++ m.topicIds.zipWithIndex.collect {
        case (t, i) if !TopicIds.isTopicId(t) =>
          s"topicIds[$i] ${ObjectStoreRules.show(String.valueOf(t).take(40))} is not a topic ID"
      } ++ (if m.topicIds.size > S.MaxTopicIds then
              Vector(s"topicIds holds ${m.topicIds.size} IDs, over ${S.MaxTopicIds}")
            else Vector.empty) ++
        (if m.topicIds.distinct.size != m.topicIds.size then Vector("topicIds repeats an ID")
         else Vector.empty) ++
        (if m.topicIdsTruncated && m.topicIds.size != S.MaxTopicIds then
           Vector(s"topicIdsTruncated is set but topicIds does not hold ${S.MaxTopicIds} IDs")
         else Vector.empty)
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
    val topics = o.value.get(S.TopicIds) match
      case Some(ujson.Arr(xs)) if xs.nonEmpty =>
        xs.toVector.flatMap {
          case ujson.Str(s) => Some(s)
          case _ => problems += "topicIds must hold only strings"; None
        }
      case Some(_) => problems += "topicIds must be a non-empty array"; Vector.empty
      case None => Vector.empty
    val truncated = o.value.get(S.TopicIdsTruncated) match
      case Some(ujson.True) => true
      case Some(_) => problems += "topicIdsTruncated must be true or absent"; false
      case None => false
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
      text(S.TextHash).getOrElse(""),
      topics,
      truncated
    )
    if problems.nonEmpty then Left(StorageError.Invalid("vector metadata", problems.toVector))
    else check(m, limits).map(_ => m)

/** Topic IDs as the filterable `topicIds` metadata carries them (Phase 8, D-04 item 3).
  *
  * The format. Core states only that a topic ID is a namespaced ID (`IdSyntax.isNamespaced`, the
  * `Topic` record and `WorkRecord.topicIds` validation); a venue, a work or a component ID is
  * namespaced too, so that check alone cannot tell a topic from them. The one scheme the pipeline
  * produces, and documents ("`openalex:T...`", `WorkRecord.topicIds`), is Hadoop's
  * `SourceNormalizers.entity(_, "T", _, _)`: `openalex:T` and digits. An evidence ID is a topic ID
  * here only when it is namespaced in core's sense AND matches that scheme exactly. A topic with
  * another namespace would not be recognised (it stays in `evidenceIds`); when a second scheme is
  * introduced, this one pattern is the single place to extend.
  *
  * Selection. The topic IDs of `evidenceIds` in evidence order, distinct, at most
  * [[VectorMetadataSchema.MaxTopicIds]]. Overflow does NOT fail the record: with the default reject
  * tolerance of 0 one paper with many topics would block a whole load. The list is cut at the cap
  * and `topicIdsTruncated` is set, so a reader knows the filter saw a subset; nothing is lost,
  * because the complete `evidenceIds` stay in the non-filterable metadata.
  */
object TopicIds:
  private val Pattern = "^openalex:T[0-9]{1,20}$".r

  def isTopicId(id: String): Boolean =
    id != null && scholarchain.core.ids.IdSyntax.isNamespaced(id) && Pattern.matches(id)

  /** The topic IDs of `evidenceIds` (kept, in order) and whether more than the cap were found. */
  def from(evidenceIds: Vector[String]): (Vector[String], Boolean) =
    val all = evidenceIds.filter(isTopicId).distinct
    (all.take(VectorMetadataSchema.MaxTopicIds), all.size > VectorMetadataSchema.MaxTopicIds)

  // Topic-SHAPED (D-05 item 1): one namespace, then `T` and digits of any length and case, e.g.
  // `openalex:t12`, `wikidata:T5`, `openalex:T` plus 21 digits. Spark's other evidence IDs cannot
  // match it: researcher, component, community and work IDs have other local parts (`scr:v1:...`
  // has two colons; DOIs, DBLP keys and ORCIDs do not start with `T` and digits only).
  private val Shaped = "^[A-Za-z][A-Za-z0-9._-]*:[Tt][0-9]+$".r

  // Under the `openalex` namespace every local part starting with `T` is a topic (OpenAlex ID
  // scheme: W works, A authors, I institutions, T topics), so `openalex:Tabc` is a malformed topic.
  private val OpenAlexT = "^openalex:[Tt].*$".r

  /** Whether `id` is a topic REFERENCE that fails the format: it is not [[isTopicId]] but is
    * topic-shaped (see [[unrecognisedReferences]]).
    */
  def isUnrecognisedTopicReference(id: String): Boolean =
    id != null && !isTopicId(id) && (Shaped.matches(id) || OpenAlexT.matches(id))

  /** The topic references of one summary record that fail the format, distinct, in order. This is
    * what the load report counts (D-05 item 1). A reference is
    *
    *   - the `entityId` of a `topic` document (Spark sets it to the topic ID, so a value that fails
    *     the format is a topic reference whatever it looks like), or
    *   - an evidence ID that is topic-shaped ([[isUnrecognisedTopicReference]]).
    *
    * Evidence IDs of other shapes (researchers, works, communities, venues) are NOT references: the
    * count would otherwise be the number of non-topic IDs and mean nothing. A flag, not a reject.
    */
  def unrecognisedReferences(
      documentType: String,
      entityId: String,
      evidenceIds: Vector[String]
  ): Vector[String] =
    val own =
      if documentType == "topic" && !isTopicId(entityId) then Vector(entityId) else Vector.empty
    (own ++ evidenceIds.filter(isUnrecognisedTopicReference)).distinct
