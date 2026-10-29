package scholarchain.storage.vectors

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.ids.{ChunkId, ContentHash}
import scholarchain.core.model.RunScope
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.GraphRowSource
import scholarchain.storage.s3.{
  KeySegments,
  ObjectStore,
  ObjectStoreRules,
  S3Location,
  SummaryText,
  SummaryTextBatch,
  SummaryTextSource
}
import scholarchain.storage.manifest.{LoadGate, LoadManifests}

/** One decoded row of Spark's `semantic/summaries` table.
  *
  * Key model (D-02, decision recorded in the S4a report): the vector key is `summaryId`, taken
  * verbatim from the record. It is never recomputed into a different value. The decoder does
  * RECOMPUTE `ChunkId.of(entityId, summaryFormatVersion, documentType, None, textHash)` once, only
  * to VERIFY the record's key, and refuses a record whose key differs (law 3: a vector key never
  * refers to text other than the one it names), and a record whose `textHash` is not the hash of
  * its `text`.
  */
final case class SummaryRecord(
    summaryId: String,
    indexType: VectorIndexType,
    entityId: String,
    windowKey: Option[String],
    text: String,
    textHash: String,
    evidenceIds: Vector[String],
    sourceVersion: String,
    metricVersion: String,
    runId: String,
    snapshotId: String
):
  def documentType: String = indexType.documentType

  /** The vector key: the summary ID, exactly as Spark wrote it. */
  def vectorKey: String = summaryId

/** Why one record was not accepted. */
enum RejectCode:
  case MissingColumn, UnknownColumn, NullValue, WrongType, Blank, TooLong, Malformed
  case UnknownDocumentType, WindowMismatch, KeyMismatch, TextHashMismatch, RunMismatch

/** A typed reason. `column` is the offending column when there is one; `detail` is printable ASCII
  * (values are shown through `ObjectStoreRules.show`).
  */
final case class SummaryReject(code: RejectCode, column: Option[String], detail: String):
  def message: String =
    StorageError.ascii(s"${code.toString}${column.fold("")(c => s" [$c]")}: $detail")

/** A rejected row: its position in the table read, its summary ID when it had a string one, and the
  * reason. The loader records these (law 7); it never writes a rejected record.
  */
final case class RejectedSummary(row: Int, summaryId: Option[String], reason: SummaryReject)

/** The result of decoding a table: the accepted records (sorted by `summaryId`, so the order does
  * not depend on how the table was read), the first [[SummaryDecoder.MaxRetainedRejects]] rejects,
  * and the total number rejected.
  */
final case class DecodedSummaries(
    records: Vector[SummaryRecord],
    rejected: Vector[RejectedSummary],
    rejectedTotal: Int
)

/** Strict decoder of `semantic/summaries` rows (`spark-semantic-summary-v2`).
  *
  * Run-level refusals (the whole table is refused, nothing is decoded further):
  *   - the number of rows is not the manifest's `rowCount`, or is over `maxRows`;
  *   - a `summaryId` occurs twice. Spark's own invariant `summary_id_duplicate` is 0 for every
  *     COMPLETE run, so a duplicate means a damaged or edited export. Keeping "the first" would
  *     depend on row order, and recording the second as rejected would too, so the run is refused.
  *
  * Record-level rejection (a typed [[SummaryReject]]; the other records are still decoded): a
  * missing, unknown, null, blank, over-long or wrongly typed column; an unknown document type; a
  * `windowKey` that is present for a paper or topic or absent for a windowed document; a `textHash`
  * that is not the hash of the text; a `summaryId` that is not the verified core `ChunkId`; a
  * `runId` or `snapshotId` (also inside `provenance`) that is not the manifest's.
  */
object SummaryDecoder:
  import SummaryColumns as C
  import VectorMetadataSchema as S

  /** Largest table this decoder reads in one piece (it holds the rows in memory). */
  val MaxRows: Int = 1000000

  /** Longest summary text, in UTF-8 bytes. A summary is a few KB; this is a sanity cap. */
  val MaxTextBytes: Int = 256 * 1024

  /** How many rejects are kept with their detail. */
  val MaxRetainedRejects: Int = 100

  def decode(
      manifest: S3VectorsLoadManifest,
      rows: Vector[ujson.Obj],
      maxRows: Int = MaxRows
  ): Either[StorageError, DecodedSummaries] =
    val declared = manifest.summaries.rowCount
    if declared > maxRows.toLong then
      Left(StorageError.TooLarge("semantic/summaries rows", declared, maxRows.toLong))
    else if rows.size.toLong != declared then
      Left(
        StorageError.IntegrityFailure(
          s"semantic/summaries holds ${rows.size} rows but the manifest says $declared"
        )
      )
    else
      val decoded = rows.zipWithIndex.map((r, i) => (i, summaryIdOf(r), decodeRow(manifest, r)))
      duplicates(decoded.flatMap(_._2)) match
        case dup if dup.nonEmpty =>
          Left(
            StorageError.Invalid(
              "semantic/summaries",
              Vector(
                s"${dup.size} summaryId value(s) occur more than once, for example " +
                  dup.take(3).map(ObjectStoreRules.show).mkString(", ")
              )
            )
          )
        case _ =>
          val ok = decoded.collect { case (_, _, Right(r)) => r }.sortBy(_.summaryId)
          val bad = decoded.collect { case (i, id, Left(why)) => RejectedSummary(i, id, why) }
          Right(DecodedSummaries(ok, bad.take(MaxRetainedRejects), bad.size))

  private def summaryIdOf(row: ujson.Obj): Option[String] = row.value.get(C.SummaryId) match
    case Some(ujson.Str(s)) => Some(s)
    case _ => None

  private def duplicates(ids: Vector[String]): Vector[String] =
    ids.groupBy(identity).collect { case (id, xs) if xs.size > 1 => id }.toVector.sorted

  private def reject[A](
      code: RejectCode,
      column: String,
      detail: String
  ): Either[SummaryReject, A] =
    Left(SummaryReject(code, Some(column), detail))

  private def decodeRow(
      manifest: S3VectorsLoadManifest,
      row: ujson.Obj
  ): Either[SummaryReject, SummaryRecord] =
    def raw(c: String): Either[SummaryReject, ujson.Value] =
      row.value.get(c).toRight(SummaryReject(
        RejectCode.MissingColumn,
        Some(c),
        "column is missing"
      ))

    def str(c: String, maxChars: Int): Either[SummaryReject, String] =
      raw(c).flatMap {
        case ujson.Str(s) if s.trim.isEmpty => reject(RejectCode.Blank, c, "is blank")
        case ujson.Str(s) if s.length > maxChars =>
          reject(RejectCode.TooLong, c, s"is ${s.length} characters, over $maxChars")
        case ujson.Str(s) => Right(s)
        case ujson.Null => reject(RejectCode.NullValue, c, "is null")
        case _ => reject(RejectCode.WrongType, c, "must be a string")
      }

    def optStr(c: String, maxChars: Int): Either[SummaryReject, Option[String]] =
      raw(c).flatMap {
        case ujson.Null => Right(None)
        case _ => str(c, maxChars).map(Some(_))
      }

    def sameAs(c: String, got: String, want: String): Either[SummaryReject, Unit] =
      if got == want then Right(())
      else
        reject(
          RejectCode.RunMismatch,
          c,
          s"${ObjectStoreRules.show(got)} is not the manifest's ${ObjectStoreRules.show(want)}"
        )

    val unknown = row.value.keys.toVector.sorted.filterNot(C.All.contains)
    for
      _ <- unknown.headOption match
        case Some(k) =>
          Left(SummaryReject(
            RejectCode.UnknownColumn,
            None,
            s"unknown column ${ObjectStoreRules.show(k)}"
          ))
        case None => Right(())
      summaryId <- str(C.SummaryId, 256)
      documentType <- str(C.DocumentType, S.MaxDocumentTypeChars)
      indexType <- VectorIndexType.forDocumentType(documentType).left.map(e =>
        SummaryReject(RejectCode.UnknownDocumentType, Some(C.DocumentType), e.message)
      )
      entityId <- str(C.EntityId, S.MaxEntityIdChars)
      window <- optStr(C.WindowKey, S.MaxWindowKeyChars)
      _ <- checkWindow(indexType, window)
      text <- str(C.Text, MaxTextBytes).flatMap(t =>
        if t.getBytes(UTF_8).length > MaxTextBytes then
          reject(RejectCode.TooLong, C.Text, s"is over $MaxTextBytes bytes")
        else Right(t)
      )
      textHash <- str(C.TextHash, 80)
      _ <-
        if !ContentHash.isValid(textHash) then
          reject(RejectCode.Malformed, C.TextHash, "is not a sha256 content hash")
        else if ContentHash.of(text) != textHash then
          reject(RejectCode.TextHashMismatch, C.TextHash, "is not the hash of the text")
        else Right(())
      expected <- ChunkId.of(
        entityId,
        manifest.summaryFormatVersion,
        documentType,
        None,
        textHash
      ).left.map(m => SummaryReject(RejectCode.Malformed, Some(C.EntityId), StorageError.ascii(m)))
      _ <-
        if summaryId == expected then Right(())
        else
          reject(
            RejectCode.KeyMismatch,
            C.SummaryId,
            s"${ObjectStoreRules.show(summaryId)} is not the key of this entity, type and text " +
              s"(expected ${ObjectStoreRules.show(expected)})"
          )
      evidence <- evidenceIds(row)
      sourceVersion <- str(C.SourceVersion, S.MaxSourceVersionChars)
      metricVersion <- str(C.MetricVersion, S.MaxMetricVersionChars)
      runId <- str(C.RunId, S.MaxRunIdChars)
      snapshotId <- str(C.SnapshotId, S.MaxSnapshotIdChars)
      _ <- sameAs(C.RunId, runId, manifest.header.runId)
      _ <- sameAs(C.SnapshotId, snapshotId, manifest.snapshotId)
      _ <- checkProvenance(raw(C.Provenance), textHash, runId, snapshotId)
    yield SummaryRecord(
      summaryId,
      indexType,
      entityId,
      window,
      text,
      textHash,
      evidence,
      sourceVersion,
      metricVersion,
      runId,
      snapshotId
    )

  private def checkWindow(t: VectorIndexType, window: Option[String]): Either[SummaryReject, Unit] =
    val windowed = VectorIndexType.isWindowed(t)
    window match
      case Some(_) if !windowed =>
        reject(RejectCode.WindowMismatch, C.WindowKey, s"${t.documentType} has no window")
      case None if windowed =>
        reject(RejectCode.WindowMismatch, C.WindowKey, s"${t.documentType} needs a window")
      case Some(w) =>
        scholarchain.storage.PointerBounds.windowProblems(Vector(w)).headOption match
          case Some(p) => reject(RejectCode.Malformed, C.WindowKey, p)
          case None => Right(())
      case None => Right(())

  private def evidenceIds(row: ujson.Obj): Either[SummaryReject, Vector[String]] =
    row.value.get(C.EvidenceIds) match
      case None => reject(RejectCode.MissingColumn, C.EvidenceIds, "column is missing")
      case Some(ujson.Null) => reject(RejectCode.NullValue, C.EvidenceIds, "is null")
      case Some(ujson.Arr(xs)) =>
        val items = xs.toVector
        items.zipWithIndex.collectFirst {
          case (ujson.Str(s), i) if s.trim.isEmpty =>
            SummaryReject(RejectCode.Blank, Some(C.EvidenceIds), s"item $i is blank")
          case (ujson.Str(s), i) if s.length > S.MaxEvidenceIdChars =>
            SummaryReject(
              RejectCode.TooLong,
              Some(C.EvidenceIds),
              s"item $i is over ${S.MaxEvidenceIdChars} characters"
            )
          case (v, i) if !v.isInstanceOf[ujson.Str] =>
            SummaryReject(RejectCode.WrongType, Some(C.EvidenceIds), s"item $i must be a string")
        } match
          case Some(r) => Left(r)
          case None => Right(items.collect { case ujson.Str(s) => s })
      case Some(_) => reject(RejectCode.WrongType, C.EvidenceIds, "must be an array")

  /** `provenance` must be an object that names the same text hash, run and snapshot as the record.
    */
  private def checkProvenance(
      p: Either[SummaryReject, ujson.Value],
      textHash: String,
      runId: String,
      snapshotId: String
  ): Either[SummaryReject, Unit] =
    p.flatMap {
      case o: ujson.Obj =>
        def field(k: String): Option[String] = o.value.get(k).collect { case ujson.Str(s) => s }
        val bad = Vector(
          "contentHash" -> textHash,
          "runId" -> runId,
          "snapshot" -> snapshotId
        ).collectFirst { case (k, want) if !field(k).contains(want) => k }
        bad match
          case Some(k) =>
            reject(RejectCode.RunMismatch, C.Provenance, s"provenance.$k does not match the record")
          case None => Right(())
      case _ => reject(RejectCode.WrongType, C.Provenance, "must be an object")
    }

/** A run read for loading: the validated manifest and its decoded records. */
final case class S3VectorsRun(manifest: S3VectorsLoadManifest, summaries: DecodedSummaries)

/** Reads one Spark run for the vector loader and applies the common gate. Nothing here writes.
  *
  * Order, stopping at the first refusal: read and parse `s3vectors.json`; check that it sits in the
  * run directory it names (`LoadGate.checkLocation`); the common gate (`runStatus` COMPLETE,
  * `loadable`, `runScope` equal to this deployment's scope, and the completion marker
  * `_RUN_SUCCESS` by its fixed name in the output root); read the one table; decode it.
  *
  * The scope compared is the deployment's (`layout.runScope`); the environment is the layout's too
  * and the manifest has no environment field (an extra field is refused by the reader).
  */
object S3VectorsRunReader:
  def read(
      source: ObjectStore,
      rows: GraphRowSource,
      root: S3Location,
      layout: VectorLayout
  ): Either[StorageError, S3VectorsRun] =
    read(source, rows, root, layout.runScope)

  /** The same read for a caller that has a run scope and no vector layout (the S3 summary-text
    * writer, [[S3VectorsSummaryTexts]]).
    */
  def read(
      source: ObjectStore,
      rows: GraphRowSource,
      root: S3Location,
      runScope: RunScope
  ): Either[StorageError, S3VectorsRun] =
    for
      ref <- root.child(S3VectorsManifestReader.Path)
      got <- source.get(ref, LoadManifests.MaxManifestBytes)
      obj <- got.toRight[StorageError](StorageError.NotFound(ref.uri))
      manifest <- S3VectorsManifestReader.parse(obj.text)
      _ <- LoadGate.checkLocation(root, manifest.header)
      _ <- LoadGate.admit(manifest.header, runScope, source)
      // the table path is the pinned `semantic/summaries`; it is re-checked as a safe relative path
      _ <- KeySegments.relative(manifest.summaries.path)
      table <- rows.rows(root, manifest.summaries)
      decoded <- SummaryDecoder.decode(manifest, table)
    yield S3VectorsRun(manifest, decoded)

/** The S3 load's source of summary texts (D-40 item 2): the accepted records of the run's
  * `semantic/summaries` table, read through the same row source, admission and strict decoder the
  * vector loader uses ([[S3VectorsRunReader]]). Records the decoder rejects have no text object;
  * the vector loader reports them as rejected and never serves them.
  *
  * The manifest must name the run the S3 load admitted. Reads only.
  */
final class S3VectorsSummaryTexts(source: ObjectStore, rows: GraphRowSource, runScope: RunScope)
    extends SummaryTextSource:
  def read(root: S3Location, runId: String): Either[StorageError, SummaryTextBatch] =
    for
      run <- S3VectorsRunReader.read(source, rows, root, runScope)
      _ <- Either.cond(
        run.manifest.header.runId == runId,
        (),
        StorageError.IntegrityFailure(
          s"s3vectors.json names run ${ObjectStoreRules.show(run.manifest.header.runId)}, not " +
            ObjectStoreRules.show(runId)
        )
      )
      table <- root.child(run.manifest.summaries.path)
    yield SummaryTextBatch(
      table.uri,
      run.manifest.summaries.schemaVersion,
      run.summaries.records.map(r => SummaryText(r.summaryId, r.text, r.textHash))
    )
