package scholarchain.storage.dynamodb

import java.nio.charset.StandardCharsets.UTF_8

import scala.util.control.NonFatal

import scholarchain.core.ids.{InputSnapshot, RunId, SnapshotLabel}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.RunManifest
import scholarchain.core.validation.Validators.given
import scholarchain.storage.StorageError
import scholarchain.storage.manifest.{
  DynamoLoadManifest,
  DynamoManifestReader,
  LoadGate,
  LoadManifests
}
import scholarchain.storage.s3.{
  KeySegments,
  ObjectHash,
  ObjectRef,
  ObjectStore,
  ObjectStoreRules,
  S3Location
}

enum DynamoLoadOutcome:
  /** The run record did not exist; it was written. */
  case Created

  /** The run record already existed with exactly this content; nothing was written. */
  case Unchanged

/** What one `DynamoRunLoader.load` did. `retries` counts transient faults that were retried. */
final case class DynamoLoadReport(
    runId: String,
    table: String,
    targetScope: LedgerScope.Result,
    outcome: DynamoLoadOutcome,
    retries: Int
)

/** Loads one Spark run into the RunLedger table from `load-manifests/dynamodb.json`.
  *
  * Order, stopping at the first refusal. Nothing is written until every check and read has passed:
  *   1. read and parse `dynamodb.json` (exact `spark-load-manifest-v3` shape, no missing or unknown
  *      field), and check that it sits in the run directory it names;
  *   2. gate: `runStatus` COMPLETE, `loadable`, `runScope` equal to this loader's scope, and
  *      `_RUN_SUCCESS` present in the output root ([[LoadGate.admit]]);
  *   3. read both run files and check them against the manifest: the run manifest derives the
  *      manifest's run ID and agrees on stage, code version, config digest and attempt; the metrics
  *      name the same run, scope, status, graph policy version and invariant-failure count; the
  *      metrics' snapshot label is a plain [[SnapshotLabel]], each input snapshot of the run
  *      manifest is a valid [[InputSnapshot]], and every input label equals the metrics label;
  *   4. verify the table's recorded scope, claiming it when the table is new ([[LedgerScope]]);
  *   5. one conditional put of the run record with Spark's declared condition
  *      `attribute_not_exists(runId)`.
  *
  * Idempotency: the run record holds no timestamp, so the same run always builds the same item. A
  * rerun finds the item present, sees it is identical, and writes nothing. An existing item with
  * different content is refused with `ConflictingContent` and is never replaced. The put is the
  * only write after the scope claim, so no partial state exists to roll back (law 10: no deletes).
  *
  * Transient faults of the ledger store are retried under `retry` (bounded; the count is in the
  * report). A fault that outlasts the bound is returned as `Transient`. The source store is read as
  * given.
  */
final class DynamoRunLoader(
    source: ObjectStore,
    ledger: DynamoStore,
    layout: LedgerLayout,
    retry: RetryPolicy = RetryPolicy.Default
):

  def load(outputRoot: String): Either[StorageError, DynamoLoadReport] =
    val store = new RetryingDynamoStore(ledger, retry)
    for
      root <- S3Location.parse(outputRoot)
      read <- readManifest(root)
      _ <- checkLocation(root, read.manifest)
      _ <- LoadGate.admit(read.manifest.header, layout.runScope, source)
      files <- readRunFiles(root, read.manifest)
      table <- layout.runLedgerTable
      claim <- LedgerScope.verifyOrClaim(store, layout)
      outcome <- write(store, table, buildRecord(root, read, files))
    yield DynamoLoadReport(read.manifest.header.runId, table.name, claim, outcome, store.retries)

  /** The parsed `dynamodb.json` with where it was read from and the hash of its exact bytes. */
  private final case class ManifestRead(manifest: DynamoLoadManifest, uri: String, hash: String)

  private def readManifest(root: S3Location): Either[StorageError, ManifestRead] =
    for
      ref <- root.child(LoadManifests.DynamoManifestPath)
      got <- source.get(ref, LoadManifests.MaxManifestBytes)
      obj <- got.toRight[StorageError](StorageError.NotFound(ref.uri))
      m <- DynamoManifestReader.parse(obj.text)
    yield ManifestRead(m, ref.uri, ObjectHash.of(obj.bytes))

  /** The manifest must sit in the output root it names, and that root must be Spark's run directory
    * for the run ID (`run=<run ID with ':' as '_'>`). A copied or edited manifest is refused.
    */
  private def checkLocation(root: S3Location, m: DynamoLoadManifest): Either[StorageError, Unit] =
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

  /** What the two run files tell the loader, all checked before the first write. */
  private final case class RunRead(
      runManifestBytes: Array[Byte],
      runMetricsBytes: Array[Byte],
      snapshot: String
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

  private def mismatch(where: String, what: String, expected: String, got: String) =
    StorageError.IntegrityFailure(
      s"$where: $what is ${ObjectStoreRules.show(got)}, the load manifest says " +
        ObjectStoreRules.show(expected)
    )

  private def readRunFiles(
      root: S3Location,
      m: DynamoLoadManifest
  ): Either[StorageError, RunRead] =
    val h = m.header
    val d = m.runRecord
    for
      rmFile <- fetch(root, d.runManifest)
      runManifest <- decodeRunManifest(rmFile._2, rmFile._1.uri)
      _ <- Either.cond(
        RunId.of(runManifest) == h.runId,
        (),
        StorageError.IntegrityFailure(
          s"${rmFile._1.uri} derives run ID ${RunId.of(runManifest)}, not ${h.runId}"
        )
      )
      _ <- agrees(rmFile._1.uri, "stage", d.stage, runManifest.stage)
      _ <- agrees(rmFile._1.uri, "codeVersion", d.codeVersion, runManifest.codeVersion)
      _ <- agrees(rmFile._1.uri, "configDigest", d.configDigest, runManifest.configDigest)
      _ <- agrees(rmFile._1.uri, "attempt", d.attempt.toString, runManifest.attempt.toString)
      inputs <- checkInputSnapshots(runManifest, rmFile._1.uri)
      mtFile <- fetch(root, d.runMetrics)
      snapshot <- checkMetrics(mtFile._2, mtFile._1.uri, m)
      _ <- checkInputsAgreeWithMetrics(inputs, snapshot, rmFile._1.uri)
    yield RunRead(rmFile._2, mtFile._2, snapshot)

  private def agrees(
      where: String,
      what: String,
      declared: String,
      actual: String
  ): Either[StorageError, Unit] =
    Either.cond(declared == actual, (), mismatch(where, what, declared, actual))

  private def decodeRunManifest(
      bytes: Array[Byte],
      where: String
  ): Either[StorageError, RunManifest] =
    WireCodec
      .decode[RunManifest](new String(bytes, UTF_8))
      .left
      .map(es => StorageError.Invalid(where, es.map(e => ObjectStoreRules.show(e.toString))))

  /** Each input snapshot must be Spark's `<label>#<kind>` ([[InputSnapshot.parse]]). */
  private def checkInputSnapshots(
      m: RunManifest,
      where: String
  ): Either[StorageError, Vector[String]] =
    val rendered = m.inputs.map(_.snapshot).distinct.sorted
    val problems = rendered.flatMap(s => InputSnapshot.parse(s).left.toOption)
    if problems.nonEmpty then Left(StorageError.Invalid(where, problems.map(p => s"inputs: $p")))
    else Right(rendered)

  /** Spark renders every input as `<job.snapshot>#<kind>` and writes `ctx.snapshot` into the
    * metrics, both from `cfg.job.snapshot` (decisions D-14 item 1), so every input label equals the
    * metrics label. A run that disagrees was edited or not produced by this contract.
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

  /** Returns the snapshot label. The metrics must name this run, scope and status, and must agree
    * with the manifest on the graph policy version and the invariant-failure count.
    */
  private def checkMetrics(
      bytes: Array[Byte],
      where: String,
      m: DynamoLoadManifest
  ): Either[StorageError, String] =
    val h = m.header
    val d = m.runRecord
    try
      val json = ujson.read(new String(bytes, UTF_8)).obj
      def text(k: String): Either[StorageError, String] =
        json.get(k) match
          case Some(ujson.Str(s)) if s.trim.nonEmpty => Right(s)
          case _ => Left(StorageError.Invalid(where, Vector(s"$$.$k is missing or not a string")))
      def whole(k: String): Either[StorageError, Long] =
        json.get(k) match
          case Some(ujson.Num(n)) if n >= 0 && n == math.rint(n) && n < 9.0e15 => Right(n.toLong)
          case _ =>
            Left(StorageError.Invalid(where, Vector(s"$$.$k is missing or not a whole number")))
      for
        id <- text("runId")
        sc <- text("runScope")
        st <- text("runStatus")
        snap <- text("snapshot")
        policy <- text("graphPolicyVersion")
        failures <- whole("invariantFailures")
        _ <- Either.cond(
          id == h.runId,
          (),
          StorageError.IntegrityFailure(
            s"$where names run ${ObjectStoreRules.show(id)}, not ${h.runId}"
          )
        )
        _ <- Either.cond(
          sc == h.runScope.wire,
          (),
          StorageError.ScopeMismatch(where, h.runScope.wire, sc)
        )
        _ <- Either.cond(
          st == LoadManifests.Complete,
          (),
          StorageError.IntegrityFailure(s"$where has runStatus ${ObjectStoreRules.show(st)}")
        )
        _ <- agrees(where, "graphPolicyVersion", d.graphPolicyVersion, policy)
        _ <- agrees(where, "invariantFailures", d.invariantFailures.toString, failures.toString)
        _ <- SnapshotLabel.parse(snap).left.map(msg => StorageError.Invalid(where, Vector(msg)))
      yield snap
    catch
      case NonFatal(e) =>
        Left(
          StorageError.Invalid(
            where,
            Vector(ObjectStoreRules.show(Option(e.getMessage).getOrElse("not a JSON object")))
          )
        )

  private def buildRecord(root: S3Location, read: ManifestRead, files: RunRead): RunRecord =
    val h = read.manifest.header
    val d = read.manifest.runRecord
    RunRecord(
      runId = h.runId,
      stage = d.stage,
      status = h.runStatus,
      runScope = h.runScope,
      environment = layout.environment,
      codeVersion = d.codeVersion,
      configDigest = d.configDigest,
      graphPolicyVersion = d.graphPolicyVersion,
      attempt = d.attempt,
      invariantFailures = d.invariantFailures,
      snapshot = files.snapshot,
      outputRoot = root.uri,
      runManifest = d.runManifest,
      runMetrics = d.runMetrics,
      runManifestHash = ObjectHash.of(files.runManifestBytes),
      runMetricsHash = ObjectHash.of(files.runMetricsBytes),
      loadManifestUri = read.uri,
      loadManifestHash = read.hash
    )

  /** The one write. `attribute_not_exists(runId)` is Spark's declared condition. A failed condition
    * with an identical item is the idempotent no-op; with a different item it is a conflict and the
    * stored item stays as it was.
    */
  private def write(
      store: DynamoStore,
      table: TableDef,
      record: RunRecord
  ): Either[StorageError, DynamoLoadOutcome] =
    val item = record.toItem
    store.putIfAbsent(table, item).flatMap {
      case WriteResult.Applied(_) => Right(DynamoLoadOutcome.Created)
      case WriteResult.ConditionFailed(Some(existing)) if existing == item =>
        Right(DynamoLoadOutcome.Unchanged)
      case WriteResult.ConditionFailed(Some(existing)) =>
        Left(
          StorageError.ConflictingContent(
            s"dynamodb://${table.name}/${record.runId}",
            existing.contentHash,
            item.contentHash
          )
        )
      case WriteResult.ConditionFailed(None) =>
        Left(
          StorageError.IntegrityFailure(
            s"dynamodb://${table.name}/${record.runId}: a conditional put failed with no item"
          )
        )
    }
