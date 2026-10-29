package scholarchain.storage

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.config.{DeploymentEnvironment, StorageSettings}
import scholarchain.core.ids.{ContentHash, InputKind, InputSnapshot, RunId}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{RunInput, RunManifest, RunScope, SchemaVersions, SourceType}
import scholarchain.storage.dynamodb.{InMemoryDynamoStore, LedgerLayout, TableDef}
import scholarchain.storage.manifest.LoadManifests
import scholarchain.storage.s3.{
  InMemoryObjectStore,
  KeyLayout,
  ListPage,
  ObjectHead,
  ObjectRef,
  ObjectStore,
  ObjectStoreLimits,
  PutOutcome,
  StoredObject
}

/** Shared test data. All names are fictional placeholders. */
object Fixtures:
  val RawBucket = "sc-test-raw"
  val CuratedBucket = "sc-test-curated"
  val ArtifactBucket = "sc-test-artifacts"
  val SparkBucket = "sc-test-spark-out"

  val settings: StorageSettings = StorageSettings(RawBucket, CuratedBucket, ArtifactBucket)

  def layout(
      scope: RunScope = RunScope.Bounded,
      env: DeploymentEnvironment = DeploymentEnvironment.Dev
  ): KeyLayout = new KeyLayout(settings, env, scope)

  def targetStore(): InMemoryObjectStore =
    new InMemoryObjectStore(Set(RawBucket, CuratedBucket, ArtifactBucket))

  def sourceStore(): InMemoryObjectStore = new InMemoryObjectStore(Set(SparkBucket))

  val Snapshot = "2024-06-01"

  /** The real Spark shape: `<label>#<kind>` for all eight input kinds (core `InputKind`). */
  val RealInputSnapshots: Vector[String] =
    InputKind.values.toVector.map(k => InputSnapshot.render(Snapshot, k))

  /** `inputSnapshots` are the manifest strings verbatim, so a test can pass any malformed one. */
  def runManifest(
      attempt: Int = 1,
      inputSnapshots: Vector[String] = RealInputSnapshots
  ): RunManifest = RunManifest(
    manifestVersion = SchemaVersions.RunManifest,
    stage = "spark-analytics",
    codeVersion = "0000000000000000000000000000000000000000",
    configDigest = ContentHash.of("synthetic configuration"),
    policyVersion = Some("graph-test-v1"),
    inputs = inputSnapshots.map(snap =>
      RunInput(
        SourceType.Dblp,
        snap,
        "s3://sc-test-curated/curated/sample.parquet",
        ContentHash.of("synthetic input")
      )
    ),
    attempt = attempt
  )

  /** The exact `runScopeRule` text Spark writes (Export.scala `LoadManifests.RunScopeRule`). */
  val SparkRunScopeRule: String =
    "Refuse this run unless its runScope equals the runScope recorded on the target (Neptune " +
      "graph, DynamoDB tables, S3 Vectors index, S3 load target); bounded and full runs never " +
      "share a target. runScope is never part of any stable entity, edge, chunk or summary ID " +
      "or key; it IS part of the run ID (via configDigest), and therefore of run-scoped keys " +
      "such as DynamoDB {runId} and output/checkpoint paths."

  /** A complete Spark run written into a source store, shaped like Spark's output. */
  final case class SparkRun(
      store: InMemoryObjectStore,
      runId: String,
      outputRoot: String,
      runManifestJson: String,
      runMetricsJson: String
  ):
    def key(relative: String): ObjectRef = ObjectRef(SparkBucket, s"${prefix}/$relative")
    def prefix: String = outputRoot.stripPrefix(s"s3://$SparkBucket/")

  def tableJson(name: String, rows: Long): ujson.Obj = ujson.Obj(
    "name" -> name,
    "path" -> name,
    "format" -> "parquet",
    "rowCount" -> ujson.Num(rows.toDouble),
    "partitionColumns" -> ujson.Arr(),
    "schemaVersion" -> "spark-table-v1",
    "role" -> "node",
    "label" -> "Researcher",
    "idColumn" -> "nodeId",
    "fromColumn" -> ujson.Null,
    "toColumn" -> ujson.Null
  )

  def s3ManifestJson(
      runId: String,
      outputRoot: String,
      scope: String = "bounded",
      status: String = "COMPLETE",
      loadable: Boolean = true,
      marker: String = "_RUN_SUCCESS"
  ): ujson.Obj = ujson.Obj(
    "manifestVersion" -> LoadManifests.Version,
    "target" -> "s3",
    "runId" -> runId,
    "outputRoot" -> outputRoot,
    "tables" -> ujson.Arr(tableJson("nodes/researchers", 3), tableJson("edges/coauthor", 2)),
    "runScope" -> scope,
    "runScopeRule" -> SparkRunScopeRule,
    "runStatus" -> status,
    "loadable" -> loadable,
    "completionMarker" -> marker,
    "requiresCompletionMarker" -> true,
    "loadRule" -> "load only when runStatus is COMPLETE and the completion marker exists in outputRoot",
    "runFiles" -> ujson.Obj(
      "runManifest" -> "run/run-manifest.json",
      "runMetrics" -> "run/run-metrics.json"
    )
  )

  def metricsJson(
      runId: String,
      scope: String,
      status: String = "COMPLETE",
      snapshot: String = Snapshot
  ): ujson.Obj =
    ujson.Obj(
      "metricsVersion" -> "spark-run-metrics-v1",
      "runId" -> runId,
      "stage" -> "spark-analytics",
      "snapshot" -> snapshot,
      "graphPolicyVersion" -> GraphPolicy,
      "runScope" -> scope,
      "runStatus" -> status,
      "invariantFailures" -> ujson.Num(0),
      "counters" -> ujson.Obj("works" -> 3)
    )

  /** The graph policy version of the fixture run (also the run manifest's policy version). */
  val GraphPolicy = "graph-test-v1"

  /** Spark's `dynamodb.json` shape (RunReport.scala:196-224), for the fixture run. */
  def dynamoManifestJson(
      runId: String,
      outputRoot: String,
      scope: String = "bounded",
      status: String = "COMPLETE",
      loadable: Boolean = true,
      attempt: Int = 1
  ): ujson.Obj =
    val m = runManifest(attempt)
    ujson.Obj(
      "manifestVersion" -> LoadManifests.Version,
      "target" -> "dynamodb",
      "runId" -> runId,
      "outputRoot" -> outputRoot,
      "items" -> ujson.Arr(
        ujson.Obj(
          "role" -> "run-record",
          "key" -> ujson.Obj("runId" -> runId),
          "attributes" -> ujson.Obj(
            "stage" -> "spark-analytics",
            "status" -> status,
            "runScope" -> scope,
            "codeVersion" -> m.codeVersion,
            "configDigest" -> m.configDigest,
            "graphPolicyVersion" -> GraphPolicy,
            "attempt" -> attempt,
            "invariantFailures" -> ujson.Num(0),
            "runManifest" -> "run/run-manifest.json",
            "runMetrics" -> "run/run-metrics.json"
          ),
          "condition" -> "attribute_not_exists(runId)"
        )
      ),
      "runScope" -> scope,
      "runScopeRule" -> SparkRunScopeRule,
      "runStatus" -> status,
      "loadable" -> loadable,
      "completionMarker" -> "_RUN_SUCCESS",
      "requiresCompletionMarker" -> true,
      "loadRule" -> "load only when runStatus is COMPLETE and the completion marker exists in outputRoot"
    )

  /** The RunLedger table of a layout, which a test registers in its fake store. */
  def ledgerTable(l: LedgerLayout): TableDef =
    l.runLedgerTable.fold(e => throw new AssertionError(e.message), identity)

  val TablePrefix = "sc-test"

  def ledgerLayout(
      scope: RunScope = RunScope.Bounded,
      env: DeploymentEnvironment = DeploymentEnvironment.Dev
  ): LedgerLayout = new LedgerLayout(TablePrefix, env, scope)

  /** Every DynamoDB table of a layout (RunLedger, EntityLinkCache, ArtifactRegistry). */
  def allTables(l: LedgerLayout): Vector[TableDef] =
    l.allTables.fold(e => throw new AssertionError(e.message), identity)

  /** A fake store holding every table of every scope and environment. */
  def ledgerStore(): InMemoryDynamoStore = new InMemoryDynamoStore(ledgerTables)

  /** The same fake with the test-only TTL simulation (D-22 n-2). */
  def ttlLedgerStore(): TtlFakeStore = new TtlFakeStore(ledgerTables)

  private def ledgerTables: Set[TableDef] =
    (for
      s <- RunScope.values.toVector
      e <- DeploymentEnvironment.values.toVector
      t <- allTables(ledgerLayout(s, e))
    yield t).toSet

  def write(store: InMemoryObjectStore, ref: ObjectRef, text: String): Unit =
    store.putIfAbsent(ref, text.getBytes(UTF_8), "application/json", Map.empty) match
      case Right(_) => ()
      case Left(e) => throw new AssertionError(s"fixture write failed: ${e.message}")

  /** Builds a run in a fresh source store. `edit` may change the manifest before it is written. */
  def sparkRun(
      scope: String = "bounded",
      status: String = "COMPLETE",
      loadable: Boolean = true,
      withMarker: Boolean = true,
      attempt: Int = 1,
      edit: ujson.Obj => Unit = _ => (),
      dynamoEdit: ujson.Obj => Unit = _ => (),
      metricsSnapshot: String = Snapshot,
      inputSnapshots: Vector[String] = RealInputSnapshots,
      dirName: Option[String] = None,
      runFilePaths: (String, String) = ("run/run-manifest.json", "run/run-metrics.json")
  ): SparkRun =
    val manifest = runManifest(attempt, inputSnapshots)
    val runId = RunId.of(manifest)
    val dir = dirName.getOrElse("run=" + runId.replace(':', '_'))
    val root = s"s3://$SparkBucket/outputs/$dir"
    val store = sourceStore()
    val rmJson = WireCodec.encodePretty(manifest) + "\n"
    val mtJson = ujson.write(metricsJson(runId, scope, status, metricsSnapshot), indent = 2) + "\n"
    val run = SparkRun(store, runId, root, rmJson, mtJson)
    val m = s3ManifestJson(runId, root, scope, status, loadable)
    edit(m)
    write(store, run.key("load-manifests/s3.json"), ujson.write(m, indent = 2) + "\n")
    val dm = dynamoManifestJson(runId, root, scope, status, loadable, attempt)
    dynamoEdit(dm)
    write(store, run.key("load-manifests/dynamodb.json"), ujson.write(dm, indent = 2) + "\n")
    // where the two run files are written; the S3 and DynamoDB manifests above name the default
    // paths, so a test that moves them builds its own neptune.json (NeptuneFixtures.neptuneRun)
    write(store, run.key(runFilePaths._1), rmJson)
    write(store, run.key(runFilePaths._2), mtJson)
    if withMarker then write(store, run.key("_RUN_SUCCESS"), "")
    run

  /** A store wrapper that records every call, so a test can say exactly what a loader touched. */
  final class RecordingStore(inner: InMemoryObjectStore) extends ObjectStore:
    val heads: scala.collection.mutable.ArrayBuffer[ObjectRef] =
      scala.collection.mutable.ArrayBuffer.empty
    val puts: scala.collection.mutable.ArrayBuffer[(ObjectRef, Either[StorageError, PutOutcome])] =
      scala.collection.mutable.ArrayBuffer.empty
    def limits: ObjectStoreLimits = inner.limits
    def putIfAbsent(
        ref: ObjectRef,
        bytes: Array[Byte],
        contentType: String,
        userMetadata: Map[String, String]
    ): Either[StorageError, PutOutcome] =
      val r = inner.putIfAbsent(ref, bytes, contentType, userMetadata)
      puts += (ref -> r)
      r
    def head(ref: ObjectRef): Either[StorageError, Option[ObjectHead]] =
      heads += ref
      inner.head(ref)
    def get(ref: ObjectRef, maxBytes: Long): Either[StorageError, Option[StoredObject]] =
      inner.get(ref, maxBytes)
    def list(
        bucket: String,
        prefix: String,
        continuation: Option[String],
        pageSize: Int
    ): Either[StorageError, ListPage] = inner.list(bucket, prefix, continuation, pageSize)
