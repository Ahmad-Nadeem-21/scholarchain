package scholarchain.storage.vectors

import scholarchain.core.ids.SnapshotLabel
import scholarchain.storage.StorageError
import scholarchain.storage.manifest.{
  JsonFields,
  LoadManifestHeader,
  LoadManifestReader,
  ManifestTable
}
import scholarchain.storage.s3.ObjectStoreRules

/** The columns of Spark's `semantic/summaries` table (`Summaries.scala`,
  * `spark-semantic-summary-v2`, after `Exporter` renames `gk` to `windowKey`). The storage module
  * cannot depend on the Spark module, so the contract is restated here and pinned by the tests; the
  * cross-module pin against Spark's real output belongs to test-engineer.
  */
object SummaryColumns:
  val SummaryId = "summaryId"
  val DocumentType = "documentType"
  val EntityId = "entityId"
  val WindowKey = "windowKey"
  val Text = "text"
  val TextHash = "textHash"
  val EvidenceIds = "evidenceIds"
  val SourceVersion = "sourceVersion"
  val MetricVersion = "metricVersion"
  val RunId = "runId"
  val SnapshotId = "snapshotId"
  val Provenance = "provenance"

  /** Every column of every record, no more and no fewer. */
  val All: Set[String] = Set(
    SummaryId,
    DocumentType,
    EntityId,
    WindowKey,
    Text,
    TextHash,
    EvidenceIds,
    SourceVersion,
    MetricVersion,
    RunId,
    SnapshotId,
    Provenance
  )

  /** The record schema version the manifest table must carry. */
  val SchemaVersion: String = "spark-semantic-summary-v2"

/** `load-manifests/s3vectors.json`: the common fields plus the vector-loader contract (D-02 to
  * D-05).
  *
  * @param snapshotId
  *   the run's snapshot label: provenance only, never identity or a key (D-05 item 4)
  * @param summaryFormatVersion
  *   the source-version input of every `summaryId`; the loader uses it to verify keys, it never
  *   recomputes a key to store it
  * @param summaries
  *   the one table, `semantic/summaries`
  * @param keyBoundMetadataColumns
  *   metadata fixed by the key (`documentType`, `entityId`, `windowKey`)
  * @param overwrittenMetadataColumns
  *   metadata a loader overwrites on every load, also for a key whose embedding is reused
  */
final case class S3VectorsLoadManifest(
    header: LoadManifestHeader,
    snapshotId: String,
    summaryFormatVersion: String,
    summaries: ManifestTable,
    keyBoundMetadataColumns: Vector[String],
    overwrittenMetadataColumns: Vector[String]
):
  def metadataColumns: Vector[String] = keyBoundMetadataColumns ++ overwrittenMetadataColumns

/** Reader of `load-manifests/s3vectors.json` (`spark-load-manifest-v3`, target `s3vectors`). It
  * reuses the shared header reader (`LoadManifestReader.readHeader`: version, target, run ID,
  * scope, status, marker and the table-path rule: relative, safe segments, so inside the run
  * directory), then pins every s3vectors-specific field. Every problem is reported; nothing is
  * defaulted.
  *
  * Refused:
  *   - an unknown top-level field (there is no `runFiles`, and an `environment` would be drift,
  *     because the environment comes from the loader's deployment, never from a manifest);
  *   - a table set other than exactly `semantic/summaries` with the pinned role, id column, schema
  *     version and no label, endpoints or partition columns; a table path that is anything but
  *     `semantic/summaries` (so `..`, an absolute path or another run's folder cannot be named);
  *   - `snapshotId` that is not a plain core `SnapshotLabel`;
  *   - `keyColumn`, `keyFormula`, `textColumn` or `textHashColumn` other than the pinned ones, a
  *     `summaryFormatVersion` that is not a version token, a `metadataRule` or `snapshotIdRule`
  *     that lost its key sentence, an `embeddingModel` that is not null;
  *   - `overwrittenMetadataColumns` that lack `runId`, `snapshotId` or `sourceVersion` (D-04 m1),
  *     that name a column the loader does not know, or hold a duplicate;
  *   - `keyBoundMetadataColumns` other than `documentType`, `entityId`, `windowKey`;
  *   - `metadataColumns` other than `keyBoundMetadataColumns ++ overwrittenMetadataColumns`.
  */
object S3VectorsManifestReader:
  val Target: String = "s3vectors"
  val Path: String = "load-manifests/s3vectors.json"
  val SummariesTable: String = "semantic/summaries"
  val SummariesRole: String = "document"
  val KeyColumn: String = "summaryId"
  val KeyFormula: String =
    "core ChunkId.of(entityId, summaryFormatVersion, documentType, None, textHash)"

  val KeyBoundColumns: Vector[String] =
    Vector(SummaryColumns.DocumentType, SummaryColumns.EntityId, SummaryColumns.WindowKey)

  /** Overwritten columns the loader can carry: the five Spark declares. */
  val KnownOverwrittenColumns: Vector[String] = Vector(
    SummaryColumns.RunId,
    SummaryColumns.SnapshotId,
    SummaryColumns.SourceVersion,
    SummaryColumns.MetricVersion,
    SummaryColumns.EvidenceIds
  )

  /** D-04 m1: a manifest must declare at least these as overwritten. */
  val RequiredOverwrittenColumns: Vector[String] =
    Vector(SummaryColumns.RunId, SummaryColumns.SnapshotId, SummaryColumns.SourceVersion)

  /** Sentences the two rule fields must still contain (Spark `S3VectorsManifest`). */
  val MetadataRuleSentence: String = "never skip a record because its key exists"
  val SnapshotIdRuleSentence: String = "provenance only, never identity or a key"

  private val Keys: Set[String] = Set(
    "manifestVersion",
    "target",
    "runId",
    "outputRoot",
    "tables",
    "runScope",
    "runScopeRule",
    "runStatus",
    "loadable",
    "completionMarker",
    "requiresCompletionMarker",
    "loadRule",
    "snapshotId",
    "snapshotIdRule",
    "keyColumn",
    "keyFormula",
    "summaryFormatVersion",
    "textColumn",
    "textHashColumn",
    "metadataColumns",
    "keyBoundMetadataColumns",
    "overwrittenMetadataColumns",
    "metadataRule",
    "embeddingModel",
    "note"
  )

  private val VersionToken = "^[a-z0-9][a-z0-9._-]{0,63}$".r

  private def show(s: String): String = ObjectStoreRules.show(s)

  def parse(text: String): Either[StorageError, S3VectorsLoadManifest] =
    LoadManifestReader.parseObject(text, Path).flatMap { o =>
      val f = new JsonFields(o, "$")
      val header = LoadManifestReader.readHeader(f, Target)
      val snapshot = f.str("snapshotId")
      val snapshotRule = f.str("snapshotIdRule")
      val keyColumn = f.str("keyColumn")
      val keyFormula = f.str("keyFormula")
      val formatVersion = f.str("summaryFormatVersion")
      val textColumn = f.str("textColumn")
      val textHashColumn = f.str("textHashColumn")
      val metadata = f.strings("metadataColumns")
      val keyBound = f.strings("keyBoundMetadataColumns")
      val overwritten = f.strings("overwrittenMetadataColumns")
      val metadataRule = f.str("metadataRule")
      val model = f.optStr("embeddingModel")
      f.str("note") // free text, but it must be present and a non-blank string
      f.noOtherKeys(Keys)

      def mustBe(field: String, got: String, want: String): Unit =
        if got.nonEmpty && got != want then
          f.problems += s"$$.$field: ${show(got)} is not ${show(want)}"

      if snapshot.nonEmpty then
        SnapshotLabel.parse(snapshot).left.foreach(m => f.problems += s"$$.snapshotId: $m")
      if snapshotRule.nonEmpty && !snapshotRule.contains(SnapshotIdRuleSentence) then
        f.problems += "$.snapshotIdRule: does not contain the snapshot sentence"
      mustBe("keyColumn", keyColumn, KeyColumn)
      mustBe("keyFormula", keyFormula, KeyFormula)
      mustBe("textColumn", textColumn, SummaryColumns.Text)
      mustBe("textHashColumn", textHashColumn, SummaryColumns.TextHash)
      if formatVersion.nonEmpty && !VersionToken.matches(formatVersion) then
        f.problems += s"$$.summaryFormatVersion: ${show(formatVersion)} is not a version token"
      if metadataRule.nonEmpty && !metadataRule.contains(MetadataRuleSentence) then
        f.problems += "$.metadataRule: does not contain the overwrite sentence"
      if model.isDefined then
        f.problems +=
          "$.embeddingModel: must be null; the embedding model comes from the loader's deployment"
      if keyBound != KeyBoundColumns then
        f.problems +=
          s"$$.keyBoundMetadataColumns: ${keyBound.map(show).mkString("[", ", ", "]")} is not " +
            KeyBoundColumns.mkString("[", ", ", "]")
      checkOverwritten(overwritten, f)
      if metadata != keyBound ++ overwritten then
        f.problems += "$.metadataColumns: is not keyBoundMetadataColumns ++ overwrittenMetadataColumns"

      val table = header.tables match
        case Vector(t) =>
          checkTable(t, f)
          Some(t)
        case other =>
          f.problems +=
            s"$$.tables: must hold exactly one table ($SummariesTable), found ${other.size}"
          None

      (table, f.problems.isEmpty) match
        case (Some(t), true) =>
          Right(S3VectorsLoadManifest(header, snapshot, formatVersion, t, keyBound, overwritten))
        case _ => Left(StorageError.Invalid(Path, f.problems.toVector))
    }

  private def checkOverwritten(overwritten: Vector[String], f: JsonFields): Unit =
    RequiredOverwrittenColumns.filterNot(overwritten.contains).foreach { c =>
      f.problems += s"$$.overwrittenMetadataColumns: must include $c (D-04 m1)"
    }
    overwritten.filterNot(KnownOverwrittenColumns.contains).foreach { c =>
      f.problems += s"$$.overwrittenMetadataColumns: unknown column ${show(c)}"
    }
    if overwritten.distinct.size != overwritten.size then
      f.problems += "$.overwrittenMetadataColumns: holds a duplicate"

  private def checkTable(t: ManifestTable, f: JsonFields): Unit =
    val where = "$.tables[0]"
    def same(field: String, got: Option[String], want: Option[String]): Unit =
      if got != want then
        f.problems +=
          s"$where.$field: ${got.fold("null")(show)} is not ${want.fold("null")(show)}"
    same("name", Some(t.name), Some(SummariesTable))
    same("path", Some(t.path), Some(SummariesTable))
    same("role", Some(t.role), Some(SummariesRole))
    same("label", t.label, None)
    same("idColumn", t.idColumn, Some(KeyColumn))
    same("fromColumn", t.fromColumn, None)
    same("toColumn", t.toColumn, None)
    same("schemaVersion", Some(t.schemaVersion), Some(SummaryColumns.SchemaVersion))
    if t.partitionColumns.nonEmpty then
      f.problems += s"$where.partitionColumns: must be empty, the table is not partitioned"
