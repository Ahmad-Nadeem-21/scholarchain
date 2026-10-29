package scholarchain.storage.s3

import java.nio.charset.StandardCharsets.UTF_8

import scala.util.control.NonFatal

import upickle.default.ReadWriter
import upickle.implicits.allowUnknownKeys

import scholarchain.core.ids.{InputSnapshot, RunId, SnapshotLabel}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{Provenance, RunManifest, SchemaVersions, SourceType}
import scholarchain.core.validation.Validators.given
import scholarchain.storage.StorageError
import scholarchain.storage.manifest.{LoadGate, LoadManifestReader, LoadManifests, S3LoadManifest}

/** One run file registered in ordinary S3, with the provenance that ties it to its run.
  *
  * @param key
  *   object key in the artifact bucket, below the run's run-scoped prefix
  * @param contentHash
  *   `sha256:<hex>` of the stored bytes (also `provenance.contentHash`)
  * @param sourceUri
  *   where the run file was read from (the Spark output root)
  * @param provenance
  *   core provenance: `sourceDataset` is `scholarchain`, `sourceRecordId` is the file's path inside
  *   the run directory, `snapshot` is the run's snapshot label, `runId` the run, `schemaVersion`
  *   the file's own schema version, `policyVersion` the run manifest's policy
  */
@allowUnknownKeys(false)
final case class RegisteredArtifact(
    key: String,
    uri: String,
    contentHash: String,
    sizeBytes: Long,
    contentType: String,
    sourceUri: String,
    provenance: Provenance
) derives ReadWriter

/** A table that stays where Spark wrote it; the record points to it. Bulk Parquet is not copied. */
@allowUnknownKeys(false)
final case class RecordedTable(
    name: String,
    sourceUri: String,
    rowCount: Long,
    schemaVersion: String,
    role: String
) derives ReadWriter

/** The load record of one run in ordinary S3 (`s3-run-record-v2`). It holds no timestamp, so the
  * same run always produces byte-identical content and a reload is a no-op.
  *
  * `runScope` and `environment` are metadata and path material of this run-scoped record, never
  * part of a stable key (D-05). `snapshot` is provenance only: the run's own plain snapshot label
  * ([[scholarchain.core.ids.SnapshotLabel.parse]]), and never a path segment.
  *
  * @param loadManifestUri
  *   where `load-manifests/s3.json` was read from
  * @param loadManifestHash
  *   `sha256:<hex>` of the exact bytes of that manifest, so the record shows which manifest it was
  *   loaded from (D-12 n5)
  * @param inputSnapshots
  *   the run manifest's input snapshot strings exactly as written in the manifest (provenance,
  *   verbatim), distinct and sorted. Each is Spark's `<label>#<kind>`
  *   ([[scholarchain.core.ids.InputSnapshot.parse]]), e.g. `2024-06-01#works`; the label part
  *   equals `snapshot`. D-13 item 1: the shape is unchanged (still a string vector), only the
  *   validation changed, so the record stays `s3-run-record-v2` (unreleased).
  *
  * v2 added `loadManifestUri`, `loadManifestHash` and `inputSnapshots` to v1. v1 was never
  * released, so there is no migration: no v1 record exists in any target.
  */
@allowUnknownKeys(false)
final case class S3RunRecord(
    recordVersion: String,
    runId: String,
    runScope: String,
    environment: String,
    outputRoot: String,
    loadManifestUri: String,
    loadManifestHash: String,
    runStatus: String,
    completionMarker: String,
    snapshot: String,
    inputSnapshots: Vector[String],
    artifacts: Vector[RegisteredArtifact],
    tables: Vector[RecordedTable]
) derives ReadWriter

object S3RunRecord:
  val Version: String = "s3-run-record-v2"

/** What one `S3RunLoader.load` did.
  *
  * @param summaryTexts
  *   what the summary-text writer did (D-40 item 2), or `None` when the loader was built without a
  *   [[SummaryTextSource]]. The counts and the first keys are in this report only; the run record
  *   (`s3-run-record-v2`) is unchanged by the text writer
  */
final case class S3LoadReport(
    runId: String,
    targetScope: TargetScope.Result,
    record: ObjectRef,
    created: Vector[ObjectRef],
    unchanged: Vector[ObjectRef],
    summaryTexts: Option[SummaryTextReport] = None
)

/** Loads one Spark run into ordinary S3 from `load-manifests/s3.json`: it registers the run
  * manifest and the run metrics under the run-scoped prefix of the artifact bucket and writes a
  * load record that carries content hashes, source references, and provenance.
  *
  * Order, stopping at the first refusal (nothing is written until every check and read has passed):
  *   1. read and parse `s3.json` (exact `spark-load-manifest-v3` shape, no missing or unknown
  *      field), and check that it sits in the run directory it names;
  *   2. gate: `runStatus` COMPLETE, `loadable`, `runScope` equal to this loader's scope, and
  *      `_RUN_SUCCESS` present in the output root ([[LoadGate.admit]]);
  *   3. read both run files; decode the run manifest with the core codec and check that its derived
  *      run ID equals the manifest's run ID; check that the metrics name the same run, scope and
  *      status; check the metrics' snapshot label with `SnapshotLabel.parse`, each input snapshot
  *      of the run manifest with `InputSnapshot.parse` (D-13 item 1), and that every input label
  *      equals the metrics snapshot label;
  *   4. when a [[SummaryTextSource]] is configured (D-40 item 2): read the run's summary texts and
  *      plan their writes ([[SummaryTextWriter.plan]]): every text must hash to its record's
  *      `textHash`, and a key that already holds other content refuses the load. Nothing is written
  *      yet;
  *   5. verify the target's recorded scope, claiming it when the target is new
  *      ([[TargetScope.verifyOrClaim]]), for the runs bucket and, when texts are written, for the
  *      bucket that holds the semantic context;
  *   6. conditional puts of the two files, then of each summary text to
  *      `KeyLayout.summaryText(summaryId)`, and last the load record.
  *
  * Idempotency: every write is a conditional put ([[ObjectStore.putIfAbsent]]). A rerun of the same
  * run finds identical content and writes nothing. A file whose content differs from what the key
  * already holds is refused with `ConflictingContent`; the loader never replaces or deletes.
  * Objects written before a later conflict stay (no rollback by deletion); a rerun after the cause
  * is understood completes the rest.
  *
  * Summary texts are written before the load record, so a run record that exists means its texts
  * were written (when a source was configured). `summaryTexts` is `None` by default: a loader built
  * without it writes no text, and the vector loader then refuses to advance its pointer
  * ([[SummaryTextCheck]]).
  */
final class S3RunLoader(
    source: ObjectStore,
    target: ObjectStore,
    layout: KeyLayout,
    summaryTexts: Option[SummaryTextSource] = None
):
  private val textWriter = new SummaryTextWriter(target, layout)

  def load(outputRoot: String): Either[StorageError, S3LoadReport] =
    for
      root <- S3Location.parse(outputRoot)
      read <- readManifest(root)
      manifest = read.manifest
      _ <- checkLocation(root, manifest)
      _ <- LoadGate.admit(manifest.header, layout, source)
      files <- readRunFiles(root, manifest)
      texts <- planTexts(root, manifest.header.runId, files.snapshot)
      claim <- TargetScope.verifyOrClaim(target, layout, StorageZone.Runs)
      _ <-
        if texts.isDefined then
          TargetScope.verifyOrClaim(target, layout, StorageZone.SemanticContext)
        else Right(TargetScope.Result.Verified)
      report <- write(root, read, files, claim, texts)
    yield report

  private def planTexts(
      root: S3Location,
      runId: String,
      snapshot: String
  ): Either[StorageError, Option[SummaryTextPlan]] =
    summaryTexts match
      case None => Right(None)
      case Some(src) =>
        for
          batch <- src.read(root, runId)
          plan <- textWriter.plan(batch, runId, snapshot)
        yield Some(plan)

  /** The parsed `s3.json` with where it was read from and the hash of its exact bytes. */
  private final case class ManifestRead(manifest: S3LoadManifest, uri: String, hash: String)

  private def readManifest(root: S3Location): Either[StorageError, ManifestRead] =
    for
      ref <- root.child(LoadManifests.S3ManifestPath)
      got <- source.get(ref, LoadManifests.MaxManifestBytes)
      obj <- got.toRight[StorageError](StorageError.NotFound(ref.uri))
      m <- LoadManifestReader.parseS3(obj.text)
    yield ManifestRead(m, ref.uri, ObjectHash.of(obj.bytes))

  /** The manifest must sit in the output root it names, and that root must be Spark's run directory
    * for the run ID (`run=<run ID with ':' as '_'>`). A copied or edited manifest is refused.
    */
  private def checkLocation(root: S3Location, m: S3LoadManifest): Either[StorageError, Unit] =
    val h = m.header
    for
      named <- S3Location.parse(h.outputRoot)
      _ <- Either.cond(
        named == root,
        (),
        StorageError.IntegrityFailure(
          s"manifest names outputRoot ${named.uri} but was read from ${root.uri}"
        )
      )
      expectedDir = "run=" + KeySegments.idSegment(h.runId)
      _ <- Either.cond(
        root.prefix.split("/").lastOption.contains(expectedDir),
        (),
        StorageError.IntegrityFailure(
          s"outputRoot ${root.uri} does not end in the run directory '$expectedDir'"
        )
      )
    yield ()

  private final case class RunFile(
      relative: String,
      bytes: Array[Byte],
      schemaVersion: String,
      sourceUri: String
  )

  private def fetch(
      root: S3Location,
      relative: String
  ): Either[StorageError, (ObjectRef, Array[Byte])] =
    for
      ref <- root.child(relative)
      got <- source.get(ref, source.limits.maxObjectBytes)
      obj <- got.toRight[StorageError](StorageError.NotFound(ref.uri))
    yield (ref, obj.bytes)

  /** What the two run files tell the loader, all checked before the first write. */
  private final case class RunRead(
      files: Vector[RunFile],
      snapshot: String,
      policy: Option[String],
      inputSnapshots: Vector[String]
  )

  private def readRunFiles(
      root: S3Location,
      m: S3LoadManifest
  ): Either[StorageError, RunRead] =
    val h = m.header
    for
      rmFile <- fetch(root, m.runManifestPath)
      runManifest <- decodeRunManifest(rmFile._2, rmFile._1.uri)
      _ <- Either.cond(
        RunId.of(runManifest) == h.runId,
        (),
        StorageError.IntegrityFailure(
          s"${rmFile._1.uri} derives run ID ${RunId.of(runManifest)}, not ${h.runId}"
        )
      )
      inputSnapshots <- checkInputSnapshots(runManifest, rmFile._1.uri)
      mtFile <- fetch(root, m.runMetricsPath)
      snapshot <- checkMetrics(mtFile._2, mtFile._1.uri, h.runId, h.runScope.wire)
      _ <- checkInputsAgreeWithMetrics(inputSnapshots, snapshot._1, rmFile._1.uri)
    yield RunRead(
      Vector(
        RunFile(m.runManifestPath, rmFile._2, SchemaVersions.RunManifest, rmFile._1.uri),
        RunFile(m.runMetricsPath, mtFile._2, snapshot._2, mtFile._1.uri)
      ),
      snapshot._1,
      runManifest.policyVersion,
      inputSnapshots
    )

  private def decodeRunManifest(
      bytes: Array[Byte],
      where: String
  ): Either[StorageError, RunManifest] =
    WireCodec
      .decode[RunManifest](new String(bytes, UTF_8))
      .left
      .map(es => StorageError.Invalid(where, es.map(e => ObjectStoreRules.show(e.toString))))

  /** Each input snapshot of the run manifest must be the real Spark shape `<label>#<kind>`
    * ([[InputSnapshot.parse]]: exactly one `#`, a plain label, and one of the eight input kinds). A
    * snapshot-set label (`a+b#works`), a missing `#`, or an unknown kind is refused. Returns the
    * manifest strings verbatim, distinct and sorted. They are record data only, never a path
    * segment and never the run's own `snapshot`.
    */
  private def checkInputSnapshots(
      m: RunManifest,
      where: String
  ): Either[StorageError, Vector[String]] =
    val rendered = m.inputs.map(_.snapshot).distinct.sorted
    val parsed = rendered.map(s => s -> InputSnapshot.parse(s))
    val problems = parsed.flatMap((_, r) => r.left.toOption)
    if problems.nonEmpty then
      Left(
        StorageError.Invalid(where, problems.map(p => s"inputs: $p"))
      )
    else Right(rendered)

  /** Spark derives the input snapshots and the metrics snapshot from the same value:
    * `InputDigests.compute(spark, listed, job.snapshot, ...)` (SparkAnalytics.scala:151) renders
    * every input as `<job.snapshot>#<kind>`, and `RunReport` writes `ctx.snapshot`
    * (RunReport.scala:87) with `RunContext.snapshot = cfg.job.snapshot` (RunContext.scala:26). So
    * every input label must equal the metrics snapshot; a run that disagrees was edited or not
    * produced by this Spark contract and is refused.
    */
  private def checkInputsAgreeWithMetrics(
      inputs: Vector[String],
      metricsSnapshot: String,
      where: String
  ): Either[StorageError, Unit] =
    val off = inputs.filter(i => InputSnapshot.parse(i).exists(_.label != metricsSnapshot))
    Either.cond(
      off.isEmpty,
      (),
      StorageError.Invalid(
        where,
        off.map(i =>
          s"inputs: ${ObjectStoreRules.show(i)} does not carry the run snapshot label " +
            ObjectStoreRules.show(metricsSnapshot)
        )
      )
    )

  /** Returns (snapshot label, metrics schema version). The snapshot label must be a plain label
    * ([[SnapshotLabel.parse]]); a snapshot-set label is refused here, because this label is the
    * run's own snapshot, written to object metadata and the provenance of every artifact.
    */
  private def checkMetrics(
      bytes: Array[Byte],
      where: String,
      runId: String,
      scope: String
  ): Either[StorageError, (String, String)] =
    try
      val json = ujson.read(new String(bytes, UTF_8)).obj
      def text(k: String): Either[StorageError, String] =
        json.get(k) match
          case Some(ujson.Str(s)) if s.trim.nonEmpty => Right(s)
          case _ => Left(StorageError.Invalid(where, Vector(s"$$.$k is missing or not a string")))
      for
        id <- text("runId")
        sc <- text("runScope")
        st <- text("runStatus")
        snap <- text("snapshot")
        ver <- text("metricsVersion")
        _ <- Either.cond(
          id == runId,
          (),
          StorageError.IntegrityFailure(
            s"$where names run ${ObjectStoreRules.show(id)}, not $runId"
          )
        )
        _ <- Either.cond(sc == scope, (), StorageError.ScopeMismatch(where, scope, sc))
        _ <- Either.cond(
          st == LoadManifests.Complete,
          (),
          StorageError.IntegrityFailure(s"$where has runStatus ${ObjectStoreRules.show(st)}")
        )
        _ <- SnapshotLabel.parse(snap).left.map(m => StorageError.Invalid(where, Vector(m)))
      yield (snap, ver)
    catch
      case NonFatal(e) =>
        Left(
          StorageError.Invalid(
            where,
            Vector(ObjectStoreRules.show(Option(e.getMessage).getOrElse("not a JSON object")))
          )
        )

  private def write(
      root: S3Location,
      loaded: ManifestRead,
      read: RunRead,
      claim: TargetScope.Result,
      texts: Option[SummaryTextPlan]
  ): Either[StorageError, S3LoadReport] =
    val m = loaded.manifest
    val RunRead(files, snapshot, policy, inputSnapshots) = read
    val h = m.header
    val common = Map(
      "sc-run-id" -> h.runId,
      "sc-run-scope" -> h.runScope.wire,
      "sc-environment" -> layout.environment.wire
    )
    val registered = files.map { f =>
      val hash = ObjectHash.of(f.bytes)
      layout.runScoped(StorageZone.Runs, h.runId, f.relative).map { ref =>
        val prov = Provenance(
          sourceDataset = SourceType.Scholarchain,
          sourceRecordId = f.relative,
          snapshot = snapshot,
          runId = h.runId,
          schemaVersion = f.schemaVersion,
          policyVersion = policy,
          promptVersion = None,
          modelVersion = None,
          contentHash = Some(hash)
        )
        val meta = common ++ Map(
          "sc-source-dataset" -> prov.sourceDataset.wire,
          "sc-source-record-id" -> f.relative,
          "sc-snapshot" -> snapshot,
          "sc-schema-version" -> f.schemaVersion,
          "sc-source-uri" -> f.sourceUri
        )
        (f, ref, hash, meta, prov)
      }
    }
    for
      parts <- sequence(registered)
      artifacts = parts
        .map((f, ref, hash, _, prov) =>
          RegisteredArtifact(
            ref.key,
            ref.uri,
            hash,
            f.bytes.length.toLong,
            "application/json",
            f.sourceUri,
            prov
          )
        )
        .sortBy(_.key)
      record = S3RunRecord(
        S3RunRecord.Version,
        h.runId,
        h.runScope.wire,
        layout.environment.wire,
        root.uri,
        loaded.uri,
        loaded.hash,
        h.runStatus,
        h.completionMarker,
        snapshot,
        inputSnapshots,
        artifacts,
        h.tables
          .sortBy(_.name)
          .map(t =>
            RecordedTable(
              t.name,
              root.child(t.path).map(_.uri).getOrElse(s"${root.uri}/${t.path}"),
              t.rowCount,
              t.schemaVersion,
              t.role
            )
          )
      )
      recordRef <- layout.runScoped(StorageZone.Runs, h.runId, "index/s3-run-record.json")
      outcomes <- sequence(
        parts.sortBy(_._2.key).map { (f, ref, _, meta, _) =>
          target.putIfAbsent(ref, f.bytes, "application/json", meta).map(ref -> _)
        }
      )
      // the texts go before the record: a run record that exists means its texts were written
      textReport <- texts match
        case None => Right(None)
        case Some(p) => textWriter.write(p).map(Some(_))
      recordOutcome <- target.putIfAbsent(
        recordRef,
        (upickle.default.write(record, indent = 2) + "\n").getBytes(UTF_8),
        "application/json",
        common ++ Map("sc-schema-version" -> S3RunRecord.Version)
      )
    yield
      val all = outcomes :+ (recordRef -> recordOutcome)
      S3LoadReport(
        h.runId,
        claim,
        recordRef,
        all.collect { case (r, _: PutOutcome.Created) => r },
        all.collect { case (r, _: PutOutcome.Unchanged) => r },
        textReport
      )

  private def sequence[A](xs: Vector[Either[StorageError, A]]): Either[StorageError, Vector[A]] =
    xs.foldLeft[Either[StorageError, Vector[A]]](Right(Vector.empty))((acc, x) =>
      acc.flatMap(v => x.map(v :+ _))
    )
