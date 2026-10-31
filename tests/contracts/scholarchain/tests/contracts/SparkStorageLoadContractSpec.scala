package scholarchain.tests.contracts

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.security.MessageDigest

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.types.{ArrayType, DataType, MapType, StringType, StructType}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigValues, DeploymentEnvironment, Settings}
import scholarchain.core.ids.{CanonicalOrder, ContentHash, InputKind, InputSnapshot, RunId}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{
  EdgeType,
  EmbeddingDistanceMetric,
  Institution,
  MatchCandidateType,
  MatchOutcome,
  NodeType,
  Provenance,
  RecordKind,
  RunManifest,
  RunScope,
  SourceType,
  Topic,
  YearWindow
}
import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given
import scholarchain.er.model.MatchPath
import scholarchain.spark.{RunOutcome, SparkAnalytics}
import scholarchain.spark.config.EffectiveConfig
import scholarchain.spark.pipeline.LoadManifests as SparkManifests
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{
  AttrValue,
  DynamoItem,
  DynamoLoadOutcome,
  DynamoLoadReport,
  DynamoRunLoader,
  GraphLoadLedger,
  InMemoryDynamoStore,
  LedgerLayout,
  LedgerOutcome,
  LedgerScope,
  RetryPolicy,
  RunLedger,
  RunRecord,
  TableDef
}
import scholarchain.storage.neptune.{
  ChangeCounts,
  CredentialRef,
  GraphClaim,
  GraphColumnContract,
  GraphCounts,
  GraphDeletionPlan,
  GraphEndpoint,
  GraphScope,
  InMemoryGraphRowSource,
  InMemoryGraphTarget,
  InventoryDigest,
  NeptuneLoadAttempt,
  NeptuneLoadManifest,
  NeptuneLoadReport,
  NeptuneManifestReader,
  NeptuneRunFiles,
  NeptuneRunLoader,
  PointerStep,
  PropValue,
  ReadOnlyGraphConnection,
  ReaderCredential
}
import scholarchain.storage.neptune.read.{
  CoauthorEdgeQuery,
  CoauthorEdgeView,
  CoauthorLink,
  CoauthorsQuery,
  CoauthorView,
  EvidencePointer,
  ExecutorGraphReadPort,
  InMemoryGraphQueryExecutor,
  NeighbourhoodQuery,
  NeighbourView,
  ResearcherLookup,
  ResearcherView,
  WindowMetricsView
}
import scholarchain.storage.manifest.{
  DynamoManifestReader,
  LoadManifestReader,
  LoadManifests as StorageManifests
}
import scholarchain.storage.s3.{
  InMemoryObjectStore,
  KeyLayout,
  ObjectRef,
  ObjectStoreOps,
  S3LoadReport,
  S3RunLoader,
  S3Location,
  S3RunRecord,
  TargetScope
}
import scholarchain.storage.vectors.{
  EmbeddingModels,
  RejectCode,
  S3VectorsManifestReader,
  S3VectorsRun,
  S3VectorsRunReader,
  SummaryColumns,
  VectorIndexType,
  VectorLayout,
  VectorLimits,
  VectorMetadata
}
import scholarchain.spark.pipeline.Summaries
import scholarchain.tests.support.{MrFixture, SparkLocal, SparkPipelineFixture, TestS3aLocalFs}
import scholarchain.tests.support.SparkPipelineFixture.*

/** Phase 7 review S1 m3, decisions D-12 item 3 and D-13 (test-engineer): storage's S3 loader is fed
  * Spark's ACTUAL output, not a hand-written manifest.
  *
  * One real Spark run (the cross-module fixture, all eight input kinds configured) writes to a
  * genuine `s3a://<bucket>/<prefix>` output root. The `s3a` scheme is served by the test-only
  * [[TestS3aLocalFs]] (a local directory, no network, no AWS SDK), so every manifest field,
  * including `outputRoot`, is exactly what Spark wrote. The files of the run directory are then
  * copied byte for byte into storage's `InMemoryObjectStore` under the same bucket and key, and
  * `S3RunLoader.load` runs against an in-memory target configured through the real core loader
  * (`storage.*`, `environment`, `run.scope`). Nothing here writes or edits manifest JSON; the two
  * strictness checks below derive their inputs from the real `s3.json` bytes.
  *
  * Expected (S3RunLoader.scala, LoadManifest.scala, Export.scala, InputDigests.scala, core
  * InputSnapshot):
  *   - storage's reader accepts Spark's real `s3.json` (no missing or unknown field);
  *   - the load is admitted and creates the two run files plus the load record;
  *   - the record's `inputSnapshots` are the run manifest's eight `<label>#<kind>` strings verbatim
  *     (distinct, sorted), each parsing with `InputSnapshot.parse` to the run's own label;
  *   - `runId` is Spark's run ID and `loadManifestHash` is `sha256:<hex>` of the real `s3.json`;
  *   - a second load writes nothing; a full-scope loader refuses the bounded run with no write;
  *   - storage's restated constants (version, marker, run-scope sentence) match Spark's.
  *
  * D-18 item 2 and D-20 item 1 (DynamoDB): the same single run's real
  * `load-manifests/dynamodb.json` is parsed by storage's `DynamoManifestReader` as written, and the
  * run is loaded through `DynamoRunLoader` into an `InMemoryDynamoStore` holding the run's
  * (environment, scope) RunLedger table, named through the real core loader
  * (`stores.dynamodb_table_prefix`). Expected (LoadManifest.scala, RunLedger.scala,
  * DynamoRunLoader.scala, Spark RunReport.scala):
  *   - the reader accepts the real bytes; an added or removed field, an added or removed run-record
  *     attribute, and a changed condition are each refused with one exact problem;
  *   - the load claims the scope item and creates one 20-attribute `dynamodb-run-record-v1` item
  *     whose run ID, scope, hashes and run-file values equal the real files';
  *   - a reload writes nothing (`Unchanged`); a full-scope loader refuses the bounded run before
  *     any ledger call, so no scope item is claimed.
  */
class SparkStorageLoadContractSpec extends AnyFunSuite with BeforeAndAfterAll:
  private lazy val spark = SparkLocal.session
  private lazy val root: Path = MrFixture.tempDir("spark-storage-m3")

  private val SparkBucket = "sc-m3-spark-out"
  private val Prefix = "spark/out"
  // D-30 item 3: two windows. Run A covers both; run B (the dropped-window case) drops the second.
  private val W1 = YearWindow(2020, 2021)
  private val W2 = YearWindow(2022, 2023)
  private val Windows = s"${W1.key},${W2.key}"
  private val WindowsDropped = W1.key
  private val Buckets = Map(
    "SCHOLARCHAIN_RAW_BUCKET" -> "sc-m3-raw",
    "SCHOLARCHAIN_CURATED_BUCKET" -> "sc-m3-curated",
    "SCHOLARCHAIN_ARTIFACT_BUCKET" -> "sc-m3-artifacts"
  )

  private val T1 = "dblp:conf/m3/T1"
  private val T2 = "dblp:conf/m3/T2"
  private val T3 = "dblp:conf/m3/T3"
  private val T4 = "dblp:conf/m3/T4"
  private val TopicId = "openalex:T7"

  // ------------------------------------------------------------------ the one real Spark run

  private def valuesW(scope: String, windows: String): ConfigValues =
    coreConfig(windows, 2, Buckets + ("SCHOLARCHAIN_RUN_SCOPE" -> scope))

  private def values(scope: String): ConfigValues = valuesW(scope, Windows)

  private def lines: Lines =
    val mo = Slot("Mo Moss", "Mo Moss")
    // Phase 7 pin: Mo's mention on T1 cites the fixture's institution, so the real run has one
    // AFFILIATED_WITH relationship for the Neptune load to carry.
    val moAffiliated = Slot("Mo Moss", "Mo Moss", Vector("openalex:I7"))
    // D-30 item 3: T1, T2 and T4 cite the fixture's topic, so HAS_TOPIC has three rows. T4 (2022)
    // is the only work of the second window: Mo (linked to T1's and T2's Mo) and Pat (linked to
    // T3's Pat) write together there.
    val topics = Vector(TopicId)
    val ws = Vector(
      work(T1, Some(2020), Vector(moAffiliated, Slot("Ned Nash", "Ned Nash")), topicIds = topics),
      work(T2, Some(2021), Vector(mo, Slot("Oz Orr", "Oz Orr")), topicIds = topics),
      work(T3, Some(2020), Vector(Slot("Pat Poe", "Pat Poe"), Slot("Ned Nash", "Ned Nash"))),
      work(T4, Some(2022), Vector(mo, Slot("Pat Poe", "Pat Poe")), topicIds = topics)
    )
    val j = ws.map(job6(_, 10))
    Lines(
      works = ws.map(x => WireCodec.encode(x)),
      teams = j.flatMap(_.teams),
      pairs = j.flatMap(_.pairs),
      oversize = Vector.empty,
      venues = Vector(venueLine),
      decisions = Vector(
        decision(
          MatchCandidateType.MentionMention,
          m(T1, 1),
          m(T2, 1),
          MatchOutcome.Accepted,
          MatchPath.Probabilistic
        ),
        decision(
          MatchCandidateType.MentionMention,
          m(T1, 1),
          m(T4, 1),
          MatchOutcome.Accepted,
          MatchPath.Probabilistic
        ),
        decision(
          MatchCandidateType.MentionMention,
          m(T3, 1),
          m(T4, 2),
          MatchOutcome.Accepted,
          MatchPath.Probabilistic
        )
      ).map(decisionLine)
    )

  private def enrichmentProv(rec: String, kind: RecordKind): Provenance =
    Provenance(
      SourceType.OpenAlex,
      rec,
      Snapshot,
      UpstreamRun,
      kind.current,
      Some("hadoop-normalize-v2"),
      None,
      None,
      Some(ContentHash.of(rec))
    )

  private lazy val institution =
    Institution(
      "openalex:I7",
      "Example Institute",
      None,
      Some("US"),
      enrichmentProv("I7", RecordKind.Institution)
    )
  private lazy val topic =
    Topic("openalex:T7", "Graph Mining", enrichmentProv("T7", RecordKind.Topic))

  /** One `part-r-00000` plus `_SUCCESS`, Hadoop's layout, as the fixture writes the other kinds. */
  private def writeKind(kind: String, line: String): String =
    val dir = root.resolve("in").resolve("enrichment").resolve(kind)
      .resolve("dataset=openalex").resolve(s"snapshot=$Snapshot")
    Files.createDirectories(dir)
    Files.write(dir.resolve("part-r-00000"), (line + "\n").getBytes(UTF_8))
    Files.write(dir.resolve("_SUCCESS"), Array.emptyByteArray)
    root.resolve("in").resolve("enrichment").resolve(kind).toString

  private lazy val s3aRoot: Path = root.resolve("s3a-local")

  /** The one set of input files; run A and run B read the same files and differ only in windows. */
  private lazy val baseSettings =
    val base =
      SparkPipelineFixture.write(
        root.resolve("in"),
        root.resolve("unused-out"),
        lines,
        Vector.empty
      )
    base.copy(
      inputs = base.inputs.copy(
        institutions = Vector(writeKind("institutions", WireCodec.encode(institution))),
        topics = Vector(writeKind("topics", WireCodec.encode(topic)))
      ),
      outputRoot = s"s3a://$SparkBucket/$Prefix"
    )

  private def cfgFor(windows: String): EffectiveConfig =
    EffectiveConfig.of(baseSettings, valuesW("bounded", windows)) match
      case Right(c) => c
      case Left(es) => throw new IllegalArgumentException(es.mkString("; "))

  private lazy val cfg: EffectiveConfig = cfgFor(Windows)

  /** Review-report-05 Q-d (decision D-15): the shared session's Hadoop configuration before the
    * test `s3a` file system was installed, and the keys the install changed. `afterAll` and the
    * last test restore exactly those keys, so later suites in the same forked JVM see the original
    * state. `TestS3aLocalFs.install` sets `fs.s3a.impl.disable.cache=true`, so no `s3a` entry is
    * ever added to Hadoop's FileSystem cache and none needs clearing.
    */
  @volatile private var s3aSaved: Option[(Map[String, String], Vector[String])] = None

  private def confMap(conf: Configuration): Map[String, String] =
    conf.iterator.asScala.map(e => e.getKey -> e.getValue).toMap

  /** Puts every key the install changed back to its pre-install value (unset if it had none).
    * Idempotent; returns the restored keys.
    */
  private def restoreS3a(): Vector[String] =
    s3aSaved match
      case None => Vector.empty
      case Some((before, changed)) =>
        val conf = spark.sparkContext.hadoopConfiguration
        changed.foreach(k => before.get(k).fold(conf.unset(k))(v => conf.set(k, v)))
        changed

  override def afterAll(): Unit =
    try restoreS3a()
    finally super.afterAll()

  private lazy val run: RunOutcome =
    val conf = spark.sparkContext.hadoopConfiguration
    val before = confMap(conf)
    TestS3aLocalFs.install(conf, s3aRoot)
    val after = confMap(conf)
    val changed = (before.keySet ++ after.keySet).filter(k => before.get(k) != after.get(k))
    s3aSaved = Some((before, changed.toVector.sorted))
    SparkAnalytics.run(spark, cfg)

  private lazy val runDirName: String = SparkAnalytics.runDirName(run.runId)
  private lazy val runKey: String = s"$Prefix/$runDirName"

  /** D-30 item 3, the dropped-window case: a second real Spark run over the same inputs whose
    * configuration drops the second window. It runs after run A has installed the s3a file system.
    */
  private lazy val runB: RunOutcome =
    // run A first: it installs (and later restores) the test s3a file system
    require(run.exitCode == 0, s"run A did not complete: ${run.status}")
    SparkAnalytics.run(spark, cfgFor(WindowsDropped))

  private lazy val runDirNameB: String = SparkAnalytics.runDirName(runB.runId)
  private lazy val runKeyB: String = s"$Prefix/$runDirNameB"

  private def filesOf(runDir: String, prefix: String = Prefix): Map[String, Array[Byte]] =
    val dir = s3aRoot.resolve(SparkBucket).resolve(prefix).resolve(runDir)
    val s = Files.walk(dir)
    try
      s.iterator.asScala.filter(Files.isRegularFile(_)).map(p =>
        dir.relativize(p).toString.replace('\\', '/') -> Files.readAllBytes(p)
      ).toMap
    finally s.close()

  /** Every file Spark wrote in the run directory: path relative to it -> exact bytes. */
  private lazy val realFiles: Map[String, Array[Byte]] = filesOf(runDirName)
  private lazy val realFilesB: Map[String, Array[Byte]] = filesOf(runDirNameB)

  private def text(rel: String): String = new String(realFiles(rel), UTF_8)

  private lazy val s3Json: String = text(StorageManifests.S3ManifestPath)
  private lazy val runManifest: RunManifest =
    WireCodec.decode[RunManifest](text("run/run-manifest.json")) match
      case Right(m) => m
      case Left(es) => throw new IllegalStateException(es.mkString("; "))

  private def sha256(bytes: Array[Byte]): String =
    "sha256:" + MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x")
      .mkString

  /** The run directory's files, byte for byte, in a source store under Spark's bucket and key. */
  private def sourceOf(files: Map[String, Array[Byte]]): InMemoryObjectStore =
    val s = new InMemoryObjectStore(Set(SparkBucket))
    files.toVector.sortBy(_._1).foreach { (rel, bytes) =>
      val put = ObjectRef.of(SparkBucket, s"$runKey/$rel")
        .flatMap(r => s.putIfAbsent(r, bytes, "application/octet-stream", Map.empty))
      assert(put.isRight, s"$rel: $put")
    }
    s

  private def layout(v: ConfigValues): KeyLayout =
    val r =
      for
        st <- Settings.storage(v)
        env <- Settings.environment(v)
        sc <- Settings.runScope(v)
      yield new KeyLayout(st, env, sc)
    r.fold(es => throw new IllegalArgumentException(es.mkString("; ")), identity)

  private def target(): InMemoryObjectStore =
    new InMemoryObjectStore(Buckets.values.toSet)

  private lazy val source: InMemoryObjectStore = sourceOf(realFiles)
  private lazy val boundedLayout: KeyLayout = layout(values("bounded"))
  private lazy val boundedTarget: InMemoryObjectStore = target()
  private lazy val firstLoad: Either[StorageError, S3LoadReport] =
    new S3RunLoader(source, boundedTarget, boundedLayout).load(run.outputDir)

  private def record(t: InMemoryObjectStore, ref: ObjectRef): S3RunRecord =
    upickle.default.read[S3RunRecord](t.get(ref, 1 << 20).toOption.flatten.get.text)

  private lazy val expectedInputs: Vector[String] =
    InputKind.values.toVector.map(k => InputSnapshot.render(Snapshot, k)).sorted

  // ------------------------------------------------------------------ the DynamoDB side

  private val TablePrefix = "sc-m3"

  /** The ten run-record attributes Spark declares in `dynamodb.json` (RunReport.scala). */
  private val DeclaredAttributes: Set[String] = Set(
    "stage",
    "status",
    "runScope",
    "codeVersion",
    "configDigest",
    "graphPolicyVersion",
    "attempt",
    "invariantFailures",
    "runManifest",
    "runMetrics"
  )

  /** The 20 attributes of a stored `dynamodb-run-record-v1` item (RunLedger.scala `toItem`). */
  private val StoredAttributes: Set[String] = DeclaredAttributes ++ Set(
    "runId",
    "sk",
    "recordVersion",
    "environment",
    "snapshot",
    "outputRoot",
    "runManifestHash",
    "runMetricsHash",
    "loadManifestUri",
    "loadManifestHash"
  )

  /** Core configuration for the DynamoDB loader only. The Spark run keeps `values(scope)`, so its
    * config digest and run ID are those of the S3 tests above.
    */
  private def dynamoValues(scope: String): ConfigValues =
    coreConfig(
      Windows,
      2,
      Buckets ++ Map(
        "SCHOLARCHAIN_RUN_SCOPE" -> scope,
        "SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX" -> TablePrefix,
        "SCHOLARCHAIN_NEPTUNE_ENDPOINT" -> "neptune.m3.invalid:8182",
        "SCHOLARCHAIN_VECTOR_BUCKET" -> "sc-m3-vectors"
      )
    )

  private def ledgerLayout(v: ConfigValues): LedgerLayout =
    val r =
      for
        st <- Settings.stores(v).left.map(_.mkString("; "))
        env <- Settings.environment(v).left.map(_.mkString("; "))
        sc <- Settings.runScope(v).left.map(_.mkString("; "))
        l <- LedgerLayout.from(st, env, sc).left.map(_.toString)
      yield l
    r.fold(e => throw new IllegalArgumentException(e), identity)

  private def ledgerTable(l: LedgerLayout): TableDef =
    l.runLedgerTable.fold(e => throw new IllegalStateException(e.toString), identity)

  /** The files the DynamoDB tests read: exactly the real run directory. */
  private lazy val dynamoFiles: Map[String, Array[Byte]] = realFiles

  private lazy val dynamoJson: String =
    new String(dynamoFiles(StorageManifests.DynamoManifestPath), UTF_8)
  private lazy val dynamoSource: InMemoryObjectStore = sourceOf(dynamoFiles)
  private lazy val runMetrics: ujson.Obj = ujson.read(text("run/run-metrics.json")).obj

  private lazy val boundedLedgerLayout: LedgerLayout = ledgerLayout(dynamoValues("bounded"))
  private lazy val boundedLedgerTable: TableDef = ledgerTable(boundedLedgerLayout)
  private lazy val boundedLedger: InMemoryDynamoStore =
    new InMemoryDynamoStore(Set(boundedLedgerTable))
  private lazy val firstDynamoLoad: Either[StorageError, DynamoLoadReport] =
    new DynamoRunLoader(dynamoSource, boundedLedger, boundedLedgerLayout, RetryPolicy.NoWait)
      .load(run.outputDir)

  /** Parses a fresh copy of the real `dynamodb.json`, changes it, and reads the result. */
  private def readChanged(change: upickle.core.LinkedHashMap[String, ujson.Value] => Unit) =
    val copy = ujson.read(dynamoJson)
    change(copy.obj) // the map inside `copy` itself, so every change reaches the serialised text
    DynamoManifestReader.parse(ujson.write(copy))

  private def onlyProblem(p: String) =
    Left(StorageError.Invalid(StorageManifests.DynamoManifestPath, Vector(p)))

  // ------------------------------------------------------------------ the Neptune side (D-27 item 3, D-29)

  private val NeptuneWindow = W1
  private val DevBounded = GraphScope(DeploymentEnvironment.Dev, RunScope.Bounded)

  private lazy val neptuneJson: String = text(NeptuneManifestReader.Path)
  private lazy val neptuneManifest: NeptuneLoadManifest =
    NeptuneManifestReader.parse(neptuneJson) match
      case Right(x) => x
      case Left(e) => throw new IllegalStateException(s"storage refused Spark's neptune.json: $e")

  /** How a Spark value becomes the JSON `GraphRowSource` documents: a Parquet null is JSON null, a
    * struct is an object, an array is an array, a map is an object, numbers and booleans are JSON
    * numbers and booleans. Nothing is dropped, renamed, defaulted or converted to another type.
    */
  private def valueJson(v: Any, dt: DataType): ujson.Value = (v, dt) match
    case (null, _) => ujson.Null
    case (s: String, _) => ujson.Str(s)
    case (b: java.lang.Boolean, _) => ujson.Bool(b.booleanValue)
    case (n: java.lang.Number, _) => ujson.Num(n.doubleValue)
    case (r: Row, st: StructType) => structJson(r, st)
    case (xs: scala.collection.Seq[?], ArrayType(et, _)) =>
      ujson.Arr.from(xs.map(x => valueJson(x, et)))
    case (m: scala.collection.Map[?, ?], MapType(_, vt, _)) =>
      ujson.Obj.from(m.toVector.map((k, x) => k.toString -> valueJson(x, vt)).sortBy(_._1))
    case (other, t) =>
      throw new IllegalArgumentException(s"no JSON form for ${t.simpleString}: $other")

  private def structJson(r: Row, st: StructType): ujson.Obj =
    ujson.Obj.from(st.fields.toVector.zipWithIndex.map { (f, i) =>
      f.name -> valueJson(r.get(i), f.dataType)
    })

  private final case class SparkTable(schema: StructType, rows: Vector[Row])

  private def readTableIn(runDir: String, rel: String, prefix: String = Prefix): DataFrame =
    spark.read.parquet(
      s3aRoot.resolve(SparkBucket).resolve(prefix).resolve(runDir).resolve(rel).toUri.toString
    )

  private def readTable(rel: String): DataFrame = readTableIn(runDirName, rel)

  private def tablesOf(
      runDir: String,
      m: NeptuneLoadManifest,
      prefix: String = Prefix
  ): Map[String, SparkTable] =
    m.loadedTables.map { t =>
      val df = readTableIn(runDir, t.spec.name, prefix)
      t.spec.name -> SparkTable(df.schema, df.collect().toVector)
    }.toMap

  /** Spark's real Parquet output of every table the Neptune loader loads, read by Spark itself. */
  private lazy val tbl: Map[String, SparkTable] = tablesOf(runDirName, neptuneManifest)

  private def rowsOf(t: Map[String, SparkTable]): InMemoryGraphRowSource =
    new InMemoryGraphRowSource(t.map((n, x) => n -> x.rows.map(structJson(_, x.schema))))

  private def freshRows(): InMemoryGraphRowSource = rowsOf(tbl)

  // run B (the dropped-window run): the same reads over its own directory
  private lazy val neptuneManifestB: NeptuneLoadManifest =
    NeptuneManifestReader.parse(new String(realFilesB(NeptuneManifestReader.Path), UTF_8)) match
      case Right(x) => x
      case Left(e) => throw new IllegalStateException(s"storage refused run B's neptune.json: $e")
  private lazy val tblB: Map[String, SparkTable] = tablesOf(runDirNameB, neptuneManifestB)
  private lazy val sourceB: InMemoryObjectStore =
    val s = new InMemoryObjectStore(Set(SparkBucket))
    realFilesB.toVector.sortBy(_._1).foreach { (rel, bytes) =>
      val put = ObjectRef.of(SparkBucket, s"$runKeyB/$rel")
        .flatMap(r => s.putIfAbsent(r, bytes, "application/octet-stream", Map.empty))
      assert(put.isRight, s"$rel: $put")
    }
    s

  private lazy val neptuneTarget = new InMemoryGraphTarget()
  private lazy val neptuneRows: InMemoryGraphRowSource = freshRows()
  private lazy val neptuneFirst: Either[StorageError, NeptuneLoadReport] =
    neptuneFirstAttempt.result

  private lazy val neptuneFirstAttempt: NeptuneLoadAttempt =
    new NeptuneRunLoader(
      source,
      neptuneRows,
      neptuneTarget,
      boundedLayout,
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.NoWait
    ).load(run.outputDir)

  private def neptuneLoaded(): NeptuneLoadReport = neptuneFirst match
    case Right(r) => r
    case Left(e) => fail(s"storage refused Spark's real run (neptune): $e")

  private def lng(r: Row, c: String): Long = r.getAs[Any](c).asInstanceOf[Number].longValue
  private def dbl(r: Row, c: String): Double = r.getAs[Any](c).asInstanceOf[Number].doubleValue
  private def str(r: Row, c: String): String = r.getAs[String](c)
  private def optStr(r: Row, c: String): Option[String] = Option(r.getAs[String](c))
  private def optDbl(r: Row, c: String): Option[Double] =
    Option(r.getAs[Any](c)).map(_.asInstanceOf[Number].doubleValue)
  private def optLng(r: Row, c: String): Option[Long] =
    Option(r.getAs[Any](c)).map(_.asInstanceOf[Number].longValue)

  private def windowOf(key: String): YearWindow =
    val parts = key.split("-")
    YearWindow(parts(0).toInt, parts(1).toInt)

  private lazy val supportUri: String =
    s"s3://$SparkBucket/$runKey/${neptuneManifest.coauthorSupport.table.path}"

  private lazy val names: Map[String, String] =
    tbl("nodes/researchers").rows.map(r => str(r, "researcherId") -> str(r, "displayName")).toMap

  private def idOfName(name: String): String =
    names.collect { case (id, n) if n == name => id }.toVector match
      case Vector(id) => id
      case other => throw new IllegalStateException(s"$name is not one researcher: $other")

  /** Every COAUTHORED_WITH row of the run, all windows. */
  private lazy val allCoauthorRows: Vector[Row] = tbl("edges/coauthor").rows

  /** The rows of the first window (the read-back tests query `NeptuneWindow`). */
  private lazy val coauthorRows: Vector[Row] =
    allCoauthorRows.filter(str(_, "windowKey") == W1.key)

  private def linkOf(r: Row, support: String = supportUri): CoauthorLink =
    CoauthorLink(
      str(r, "edgeId"),
      windowOf(str(r, "windowKey")),
      lng(r, "jointPublicationCount"),
      lng(r, "firstCollaborationYear").toInt,
      lng(r, "lastCollaborationYear").toInt,
      str(r, "policyVersion"),
      r.getAs[scala.collection.Seq[String]]("representativeWorkIds").toVector,
      EvidencePointer(support, str(r, "edgeId"))
    )

  private def metricsOf(r: Row): WindowMetricsView =
    WindowMetricsView(
      windowOf(str(r, "windowKey")),
      lng(r, "publicationCount"),
      lng(r, "distinctCoauthorCount"),
      lng(r, "totalCoauthorOccurrences"),
      dbl(r, "averageCoauthorsPerPaper"),
      lng(r, "maximumCoauthorsOnOnePaper"),
      dbl(r, "weightedDegree"),
      str(r, "componentId"),
      str(r, "metricVersion"),
      optStr(r, "communityId"),
      optDbl(r, "bridgeScore"),
      optStr(r, "bridgeMethod"),
      optLng(r, "coreness"),
      lng(r, "componentSize"),
      r.getAs[java.lang.Boolean]("inLargestComponent").booleanValue,
      optLng(r, "communitySize"),
      lng(r, "crossCommunityDegree"),
      lng(r, "crossCommunityWeight"),
      lng(r, "otherCommunitiesConnected"),
      lng(r, "maximumTeamWorkCount"),
      lng(r, "oversizeWorkCount"),
      r.getAs[scala.collection.Seq[String]]("maximumTeamWorkIds").toVector
    )

  /** The `nodes/researchers` row of one researcher, from the real Spark table. */
  private def researcherRow(id: String, tables: Map[String, SparkTable] = tbl): Row =
    tables("nodes/researchers").rows.filter(str(_, "researcherId") == id) match
      case Vector(r) => r
      case other => throw new IllegalStateException(s"$id is not one researcher row: $other")

  /** The read view of a researcher, every field taken from the Spark rows (`allMetrics`: the
    * researcher's `metrics/researcher` rows to expect, sorted by window as the read port does).
    */
  private def viewOf(
      id: String,
      allMetrics: Vector[Row],
      tables: Map[String, SparkTable] = tbl
  ): ResearcherView =
    val r = researcherRow(id, tables)
    ResearcherView(
      id,
      str(r, "displayName"),
      str(r, "identityPolicyVersion"),
      str(r, "identityStatus"),
      lng(r, "mentionCount"),
      r.getAs[scala.collection.Seq[String]]("sourceDatasets").toVector,
      allMetrics.sortBy(x => windowOf(str(x, "windowKey")).startYear).map(metricsOf)
    )

  private lazy val readerConnection: ReadOnlyGraphConnection =
    val c =
      for
        ep <- GraphEndpoint.parse("neptune.m3.invalid:8182")
        ref <- CredentialRef.parse("arn:aws:iam::000000000000:role/sc-m3-graph-reader")
      yield new ReadOnlyGraphConnection(ep, ReaderCredential(ref))
    c.fold(e => throw new IllegalStateException(e.toString), identity)

  /** A fresh in-process executor over the loaded graph (a fresh call counter per executor). */
  private def executorOverLoaded(): InMemoryGraphQueryExecutor =
    new InMemoryGraphQueryExecutor(neptuneTarget, readerConnection)

  private def openPort(scope: GraphScope) =
    val e = executorOverLoaded()
    (e, ExecutorGraphReadPort.open(e, scope, RetryPolicy.NoWait))

  // ------------------------------------------------------------------ tests

  test("the real Spark run is COMPLETE under an s3a output root with all eight #kind inputs") {
    assert(Validation.validate(institution).isRight && Validation.validate(topic).isRight)
    assert(run.status == "COMPLETE", run.invariants.filter(_._2 > 0))
    assert(run.exitCode == 0)
    assert(run.outputDir == s"s3a://$SparkBucket/$Prefix/$runDirName")
    val names = realFiles.keySet
    Vector(
      SparkAnalytics.CompletionMarker,
      StorageManifests.S3ManifestPath,
      "run/run-manifest.json",
      "run/run-metrics.json"
    ).foreach(f => assert(names.contains(f), s"$f missing from ${names.toVector.sorted}"))
    assert(RunId.of(runManifest) == run.runId)
    val snaps = runManifest.inputs.map(_.snapshot)
    assert(snaps.size == 8, snaps)
    assert(snaps.sorted == expectedInputs)
    assert(snaps.forall(_.contains("#")) && !snaps.exists(_.contains("+")))
  }

  test(
    "storage's LoadManifestReader accepts Spark's real s3.json with no missing or unknown field"
  ) {
    val parsed = LoadManifestReader.parseS3(s3Json)
    assert(parsed.isRight, parsed)
    val m = parsed.toOption.get
    val h = m.header
    assert(h.manifestVersion == SparkManifests.Version)
    assert(h.target == StorageManifests.S3Target)
    assert(h.runId == run.runId)
    assert(h.outputRoot == run.outputDir)
    assert(h.runScope == RunScope.Bounded)
    assert(h.runScopeRule == SparkManifests.RunScopeRule)
    assert(h.runStatus == SparkManifests.Complete && h.loadable)
    assert(h.completionMarker == SparkAnalytics.CompletionMarker && h.requiresCompletionMarker)
    assert(h.loadRule == SparkManifests.LoadRule)
    assert(m.runManifestPath == "run/run-manifest.json")
    assert(m.runMetricsPath == "run/run-metrics.json")
    // Every table the s3 manifest lists is a directory Spark really wrote in this run.
    assert(h.tables.nonEmpty)
    h.tables.foreach(t =>
      assert(realFiles.keySet.exists(_.startsWith(t.path + "/")), s"no file under ${t.path}")
    )
  }

  test("the reader is strict on the real s3.json: an added field and a removed field are refused") {
    val added = ujson.read(s3Json).obj
    added("zzNotInContract") = ujson.Str("x")
    assert(added.contains("zzNotInContract"))
    val withExtra = LoadManifestReader.parseS3(ujson.write(added))
    assert(
      withExtra == Left(StorageError.Invalid(
        "load-manifests/s3.json",
        Vector("$.\"zzNotInContract\": unknown field")
      )),
      withExtra
    )
    val removed = ujson.read(s3Json).obj
    assert(removed.remove("loadRule").isDefined, "the real s3.json carries loadRule")
    assert(!removed.contains("loadRule"))
    val withoutRule = LoadManifestReader.parseS3(ujson.write(removed))
    assert(
      withoutRule == Left(
        StorageError.Invalid("load-manifests/s3.json", Vector("$.loadRule: is missing"))
      ),
      withoutRule
    )
  }

  test("storage's restated contract equals Spark's: version, marker, status, run-scope sentence") {
    assert(StorageManifests.Version == SparkManifests.Version)
    assert(StorageManifests.CompletionMarker == SparkAnalytics.CompletionMarker)
    assert(StorageManifests.Complete == SparkManifests.Complete)
    assert(SparkManifests.RunScopeRule.contains(StorageManifests.RunScopeSentence))
  }

  test("S3RunLoader loads the real run: created, verbatim #kind inputs, Spark's run ID and hash") {
    val report = firstLoad match
      case Right(r) => r
      case Left(e) => fail(s"storage refused Spark's real run: $e")
    assert(report.runId == run.runId)
    assert(report.targetScope == TargetScope.Result.Claimed)
    assert(report.unchanged.isEmpty)
    assert(report.created.size == 3, report.created)
    assert(report.created.contains(report.record))
    assert(boundedTarget.writeCount == 4, "scope marker, run manifest, run metrics, load record")

    val rec = record(boundedTarget, report.record)
    assert(rec.recordVersion == S3RunRecord.Version)
    assert(rec.runId == run.runId)
    assert(rec.inputSnapshots == runManifest.inputs.map(_.snapshot).distinct.sorted)
    assert(rec.inputSnapshots == expectedInputs)
    assert(rec.inputSnapshots.size == 8)
    rec.inputSnapshots.foreach { s =>
      val p = InputSnapshot.parse(s)
      assert(p.map(_.label) == Right(Snapshot), s"$s -> $p")
      assert(p.map(_.rendered) == Right(s))
    }
    assert(rec.inputSnapshots.map(s => InputSnapshot.parse(s).toOption.get.kind).toSet ==
      InputKind.values.toSet)
    assert(rec.loadManifestHash == sha256(realFiles(StorageManifests.S3ManifestPath)))
    assert(rec.loadManifestUri == s"s3://$SparkBucket/$runKey/${StorageManifests.S3ManifestPath}")
    assert(rec.outputRoot == s"s3://$SparkBucket/$runKey")
    assert(rec.snapshot == Snapshot)
    assert(rec.runScope == "bounded" && rec.environment == "dev")
    assert(rec.runStatus == SparkManifests.Complete)
    assert(rec.completionMarker == SparkAnalytics.CompletionMarker)
    assert(rec.artifacts.map(_.provenance.sourceRecordId).toSet ==
      Set("run/run-manifest.json", "run/run-metrics.json"))
    rec.artifacts.foreach { a =>
      val rel = a.provenance.sourceRecordId
      assert(a.contentHash == sha256(realFiles(rel)), rel)
      assert(a.sizeBytes == realFiles(rel).length.toLong, rel)
      assert(a.provenance.runId == run.runId && a.provenance.snapshot == Snapshot, rel)
      assert(a.sourceUri == s"s3://$SparkBucket/$runKey/$rel")
    }
    val parsedTables = LoadManifestReader.parseS3(s3Json).toOption.get.header.tables
    assert(rec.tables.map(_.name) == parsedTables.map(_.name).sorted)
    rec.tables.foreach { t =>
      val prefix = t.sourceUri.stripPrefix(s"s3://$SparkBucket/") + "/"
      val listed = ObjectStoreOps.listAll(source, SparkBucket, prefix, 10000)
      assert(listed.exists(_.nonEmpty), s"${t.sourceUri} has no object in the source")
    }
  }

  test("a second load of the same real run is idempotent: nothing is written") {
    val first = firstLoad.toOption.getOrElse(fail(s"first load failed: $firstLoad"))
    val writes = boundedTarget.writeCount
    val again = new S3RunLoader(source, boundedTarget, boundedLayout).load(run.outputDir)
    val r = again.toOption.getOrElse(fail(s"reload failed: $again"))
    assert(boundedTarget.writeCount == writes)
    assert(r.created.isEmpty)
    assert(r.unchanged.toSet == first.created.toSet)
    assert(r.targetScope == TargetScope.Result.Verified)
    assert(record(boundedTarget, r.record) == record(boundedTarget, first.record))
  }

  test("a full-scope loader refuses the real bounded run and writes nothing") {
    val fullLayout = layout(values("full"))
    assert(fullLayout.runScope == RunScope.Full)
    val t = target()
    val refused = new S3RunLoader(source, t, fullLayout).load(run.outputDir)
    assert(refused == Left(StorageError.ScopeMismatch(s"run ${run.runId}", "full", "bounded")))
    assert(t.writeCount == 0, "not even the scope marker may be written")
  }

  // ------------------------------------------------------------------ DynamoDB (D-18 item 2)

  test("storage's DynamoManifestReader accepts Spark's real dynamodb.json as written") {
    assert(realFiles.contains(StorageManifests.DynamoManifestPath), realFiles.keySet)
    val m = DynamoManifestReader.parse(dynamoJson) match
      case Right(x) => x
      case Left(e) => fail(s"storage refused Spark's real dynamodb.json: $e")
    val h = m.header
    assert(h.manifestVersion == SparkManifests.Version)
    assert(h.target == StorageManifests.DynamoTarget && h.target == "dynamodb")
    assert(h.runId == run.runId)
    assert(h.outputRoot == run.outputDir)
    assert(h.runScope == RunScope.Bounded)
    assert(h.runScopeRule == SparkManifests.RunScopeRule)
    assert(h.runStatus == SparkManifests.Complete && h.loadable)
    assert(h.completionMarker == SparkAnalytics.CompletionMarker && h.requiresCompletionMarker)
    assert(h.loadRule == SparkManifests.LoadRule)
    assert(h.tables.isEmpty)
    val d = m.runRecord
    assert(d.role == DynamoManifestReader.RunRecordRole && d.role == "run-record")
    assert(d.keyRunId == run.runId)
    assert(d.condition == "attribute_not_exists(runId)")
    assert(d.stage == runManifest.stage)
    assert(d.status == SparkManifests.Complete)
    assert(d.runScope == RunScope.Bounded)
    assert(d.codeVersion == runManifest.codeVersion)
    assert(d.configDigest == runManifest.configDigest)
    assert(d.attempt == runManifest.attempt.toLong)
    assert(d.graphPolicyVersion == GraphPolicy)
    assert(d.invariantFailures == 0L)
    assert(d.runManifest == "run/run-manifest.json" && d.runMetrics == "run/run-metrics.json")
    // The raw shape Spark wrote: `items` instead of `tables`, one item, exactly ten attributes.
    val raw = ujson.read(dynamoJson).obj
    assert(!raw.contains("tables"))
    assert(raw("items").arr.size == 1)
    val item = raw("items").arr.head.obj
    assert(item.keySet.toSet == Set("role", "key", "attributes", "condition"))
    assert(item("key").obj.keySet.toSet == Set(RunLedger.PartitionKey))
    assert(item("attributes").obj.keySet.toSet == DeclaredAttributes)
    assert(DeclaredAttributes.size == 10)
  }

  test("the reader is strict on the real dynamodb.json: one exact problem per changed field") {
    assert(readChanged(_ => ()).isRight, "an unchanged re-serialised copy is accepted")
    val added = readChanged { o =>
      o("zzNotInContract") = ujson.Str("x")
      assert(o.contains("zzNotInContract"))
    }
    assert(added == onlyProblem("$.\"zzNotInContract\": unknown field"), added)
    val removed = readChanged { o =>
      assert(o.remove("loadRule").isDefined, "the real dynamodb.json carries loadRule")
      assert(!o.contains("loadRule"))
    }
    assert(removed == onlyProblem("$.loadRule: is missing"), removed)
    val attrAdded = readChanged { o =>
      val a = o("items").arr.head.obj("attributes").obj
      a("zzAttr") = ujson.Str("x")
      assert(a.contains("zzAttr"))
    }
    assert(attrAdded == onlyProblem("$.items[0].attributes.\"zzAttr\": unknown field"), attrAdded)
    val attrRemoved = readChanged { o =>
      val a = o("items").arr.head.obj("attributes").obj
      assert(a.remove("graphPolicyVersion").isDefined, "the real item declares graphPolicyVersion")
      assert(!a.contains("graphPolicyVersion"))
    }
    assert(
      attrRemoved == onlyProblem("$.items[0].attributes.graphPolicyVersion: is missing"),
      attrRemoved
    )
    val otherCondition = readChanged { o =>
      val i = o("items").arr.head.obj
      assert(i("condition").str == "attribute_not_exists(runId)")
      i("condition") = ujson.Str("attribute_not_exists(sk)")
    }
    assert(
      otherCondition == onlyProblem(
        "$.items[0].condition: \"attribute_not_exists(sk)\" is not attribute_not_exists(runId)"
      ),
      otherCondition
    )
  }

  test("storage's DynamoDB constants equal Spark's: version, marker, condition, sentence, keys") {
    assert(StorageManifests.DynamoManifestPath == "load-manifests/dynamodb.json")
    assert(StorageManifests.DynamoTarget == "dynamodb")
    assert(StorageManifests.Version == SparkManifests.Version)
    assert(StorageManifests.CompletionMarker == SparkAnalytics.CompletionMarker)
    assert(DynamoManifestReader.RunRecordCondition == "attribute_not_exists(runId)")
    assert(RunLedger.SparkRunRecordCondition == DynamoManifestReader.RunRecordCondition)
    assert(RunLedger.PartitionKey == "runId" && RunLedger.SortKey == "sk")
    assert(RunLedger.RunRecordSort == "run-record" && RunLedger.ScopeSort == "scope")
    assert(RunLedger.TargetPartition == "scholarchain-target")
    assert(!RunId.isValid(RunLedger.TargetPartition), "the scope partition cannot be a run ID")
    assert(RunRecord.Version == "dynamodb-run-record-v1")
    assert(LedgerScope.Version == "dynamodb-target-scope-v1")
    // The D-05 sentence, both ways: Spark's rule and Spark's real output contain storage's sentence.
    assert(SparkManifests.RunScopeRule.contains(StorageManifests.RunScopeSentence))
    val written = ujson.read(dynamoJson).obj
    assert(written("runScopeRule").str == SparkManifests.RunScopeRule)
    assert(written("runScopeRule").str.contains(StorageManifests.RunScopeSentence))
    assert(StorageManifests.RunScopeSentence.contains("DynamoDB {runId}"))
    val item = written("items").arr.head.obj
    assert(item("condition").str == RunLedger.SparkRunRecordCondition)
    assert(item("key").obj.keySet.toSet == Set(RunLedger.PartitionKey))
  }

  test("DynamoRunLoader loads the real run: scope claimed, one 20-attribute run record") {
    val report = firstDynamoLoad match
      case Right(r) => r
      case Left(e) => fail(s"storage refused Spark's real run (dynamodb): $e")
    val table = boundedLedgerTable
    assert(table.name == s"$TablePrefix-dev-bounded-run-ledger")
    assert(
      report == DynamoLoadReport(
        run.runId,
        table.name,
        LedgerScope.Result.Claimed,
        DynamoLoadOutcome.Created,
        0
      ),
      report
    )
    assert(boundedLedger.writeCount == 2, "the scope item and the run record")
    val items = boundedLedger.items(table)
    assert(items.size == 2, items)
    val scopeItem = items.find(_.str(RunLedger.PartitionKey).contains(RunLedger.TargetPartition))
      .getOrElse(fail(s"no scope item in $items"))
    assert(scopeItem == LedgerScope.itemFor(DeploymentEnvironment.Dev, RunScope.Bounded))
    assert(scopeItem.str(RunLedger.SortKey).contains(RunLedger.ScopeSort))
    assert(scopeItem.str("runScope").contains("bounded"))
    assert(scopeItem.str("environment").contains("dev"))

    val stored: DynamoItem = boundedLedger.get(table, RunLedger.key(run.runId)) match
      case Right(Some(i)) => i
      case other => fail(s"run record not stored: $other")
    assert(stored.attributes.keySet == StoredAttributes)
    assert(stored.attributes.size == 20)
    assert(stored.str(RunLedger.SortKey).contains(RunLedger.RunRecordSort))
    assert(stored.str("recordVersion").contains(RunRecord.Version))
    assert(stored.attributes("attempt") == AttrValue.n(runManifest.attempt.toLong))
    assert(stored.attributes("invariantFailures") == AttrValue.n(0L))

    val rec = RunLedger.get(boundedLedger, boundedLedgerLayout, run.runId) match
      case Right(Some(r)) => r
      case other => fail(s"run record does not read back: $other")
    assert(rec.toItem == stored)
    assert(rec.runId == run.runId)
    assert(runMetrics("runId").str == run.runId)
    assert(rec.runScope == RunScope.Bounded && runMetrics("runScope").str == rec.runScope.wire)
    assert(rec.environment == DeploymentEnvironment.Dev)
    assert(rec.status == SparkManifests.Complete && runMetrics("runStatus").str == rec.status)
    assert(rec.runManifestHash == sha256(realFiles("run/run-manifest.json")))
    assert(rec.runMetricsHash == sha256(realFiles("run/run-metrics.json")))
    assert(rec.loadManifestHash == sha256(realFiles(StorageManifests.DynamoManifestPath)))
    assert(Set(rec.runManifestHash, rec.runMetricsHash, rec.loadManifestHash).size == 3)
    assert(
      rec.loadManifestUri == s"s3://$SparkBucket/$runKey/${StorageManifests.DynamoManifestPath}"
    )
    assert(rec.outputRoot == s"s3://$SparkBucket/$runKey")
    assert(rec.runManifest == "run/run-manifest.json" && rec.runMetrics == "run/run-metrics.json")
    assert(rec.stage == runManifest.stage)
    assert(rec.codeVersion == runManifest.codeVersion)
    assert(rec.configDigest == runManifest.configDigest)
    assert(rec.attempt == runManifest.attempt.toLong)
    assert(rec.graphPolicyVersion == runMetrics("graphPolicyVersion").str)
    assert(rec.graphPolicyVersion == GraphPolicy)
    assert(rec.invariantFailures == runMetrics("invariantFailures").num.toLong)
    assert(rec.invariantFailures == 0L)
    assert(rec.snapshot == runMetrics("snapshot").str)
    assert(rec.snapshot == Snapshot)
  }

  test("a second DynamoDB load of the same real run writes nothing: Unchanged, scope Verified") {
    assert(firstDynamoLoad.isRight, firstDynamoLoad)
    val writes = boundedLedger.writeCount
    val before = boundedLedger.items(boundedLedgerTable)
    val again =
      new DynamoRunLoader(dynamoSource, boundedLedger, boundedLedgerLayout, RetryPolicy.NoWait)
        .load(run.outputDir)
    assert(
      again == Right(
        DynamoLoadReport(
          run.runId,
          boundedLedgerTable.name,
          LedgerScope.Result.Verified,
          DynamoLoadOutcome.Unchanged,
          0
        )
      ),
      again
    )
    assert(boundedLedger.writeCount == writes)
    assert(boundedLedger.items(boundedLedgerTable) == before)
  }

  test("a full-scope DynamoDB loader refuses the real bounded run: no write, no scope claim") {
    val fullLayout = ledgerLayout(dynamoValues("full"))
    assert(fullLayout.runScope == RunScope.Full)
    val fullTable = ledgerTable(fullLayout)
    assert(fullTable.name == s"$TablePrefix-dev-full-run-ledger")
    val store = new InMemoryDynamoStore(Set(fullTable, boundedLedgerTable))
    val refused =
      new DynamoRunLoader(dynamoSource, store, fullLayout, RetryPolicy.NoWait).load(run.outputDir)
    assert(refused == Left(StorageError.ScopeMismatch(s"run ${run.runId}", "full", "bounded")))
    assert(store.writeCount == 0, "not even the scope item may be written")
    assert(store.callCount == 0, "the scope gate refuses before any ledger call")
    assert(store.items(fullTable).isEmpty && store.items(boundedLedgerTable).isEmpty)
    assert(
      LedgerScope.verify(store, fullLayout) ==
        Left(StorageError.TargetNotClaimed(s"dynamodb table ${fullTable.name}"))
    )
  }

  // ------------------------------------------------------------------ Neptune (D-27 item 3, D-29)

  test("v3 pin: Spark writes spark-load-manifest-v3 in all four manifests and storage reads it") {
    assert(SparkManifests.Version == "spark-load-manifest-v3")
    assert(StorageManifests.Version == "spark-load-manifest-v3")
    Vector("neptune", "s3", "s3vectors", "dynamodb").foreach { t =>
      val j = ujson.read(text(s"load-manifests/$t.json")).obj
      assert(j("manifestVersion").str == "spark-load-manifest-v3", t)
      assert(j("target").str == t && j("runId").str == run.runId, t)
    }
  }

  test(
    "storage's NeptuneManifestReader accepts the real neptune.json: runFiles and coauthor_support"
  ) {
    val m = neptuneManifest
    val h = m.header
    assert(h.manifestVersion == "spark-load-manifest-v3")
    assert(h.target == "neptune" && h.runId == run.runId && h.outputRoot == run.outputDir)
    assert(h.runScope == RunScope.Bounded && h.runStatus == SparkManifests.Complete && h.loadable)
    assert(h.completionMarker == SparkAnalytics.CompletionMarker && h.requiresCompletionMarker)
    assert(m.runFiles == NeptuneRunFiles("run/run-manifest.json", "run/run-metrics.json"))
    assert(m.tables.size == 16, m.tables.map(_.spec.name))
    assert(m.loadedTables.size == 13, m.loadedTables.map(_.spec.name))
    assert(
      m.notLoadedTables.map(_.spec.name).toSet == Set("components/members", "communities/members")
    )
    // the raw v3 shape Spark wrote
    val raw = ujson.read(neptuneJson).obj
    assert(raw("runFiles").obj.keySet.toSet == Set("runManifest", "runMetrics"))
    assert(raw("runFiles")("runManifest").str == "run/run-manifest.json")
    assert(raw("runFiles")("runMetrics").str == "run/run-metrics.json")
    val entry = raw("tables").arr.map(_.obj).filter(_("name").str == "edges/coauthor_support")
    assert(entry.size == 1, "edges/coauthor_support is listed exactly once")
    val e = entry.head
    assert(e("path").str == "edges/coauthor_support" && e("role").str == "evidence")
    assert(e("idColumn").str == "edgeId")
    assert(e("label") == ujson.Null && e("fromColumn") == ujson.Null && e("toColumn") == ujson.Null)
    // the same entry s3.json lists, and the same runFiles object
    val s3 = ujson.read(s3Json).obj
    val s3entry = s3("tables").arr.map(_.obj).filter(_("name").str == "edges/coauthor_support")
    assert(s3entry.size == 1 && ujson.write(s3entry.head) == ujson.write(e))
    assert(ujson.write(s3("runFiles")) == ujson.write(raw("runFiles")))
    // the manifest entry is where the evidence pointer points
    assert(m.coauthorSupport.table.path == "edges/coauthor_support")
    assert(supportUri == s"s3://$SparkBucket/$runKey/edges/coauthor_support")
  }

  test("the Neptune reader is strict on the real neptune.json: v2, no runFiles, no support table") {
    def changed(change: upickle.core.LinkedHashMap[String, ujson.Value] => Unit) =
      val copy = ujson.read(neptuneJson)
      change(copy.obj)
      NeptuneManifestReader.parse(ujson.write(copy))
    assert(changed(_ => ()).isRight, "an unchanged re-serialised copy is accepted")
    val v2 = changed(o => o("manifestVersion") = ujson.Str("spark-load-manifest-v2"))
    v2 match
      case Left(StorageError.Invalid(_, ps)) =>
        assert(ps.size == 1 && ps.head.startsWith("$.manifestVersion:"), ps)
        assert(
          ps.head.contains("spark-load-manifest-v2") && ps.head.contains("spark-load-manifest-v3")
        )
      case other => fail(s"a v2 neptune.json must be refused with one problem: $other")
    val noRunFiles = changed(o => assert(o.remove("runFiles").isDefined))
    assert(
      noRunFiles == Left(
        StorageError.Invalid(NeptuneManifestReader.Path, Vector("$.runFiles: is missing"))
      ),
      noRunFiles
    )
    val noSupport = changed { o =>
      val kept = o("tables").arr.filterNot(_("name").str == "edges/coauthor_support")
      assert(kept.size == 15)
      o("tables") = ujson.Arr.from(kept)
    }
    noSupport match
      case Left(StorageError.Invalid(_, ps)) =>
        assert(ps.size == 1 && ps.head.contains("edges/coauthor_support"), ps)
        assert(ps.head.contains("is missing"), ps)
      case other => fail(s"a neptune.json without the evidence table must be refused: $other")
  }

  test(
    "Spark's real Parquet reads back as the loader's rows: every column, no row added or dropped"
  ) {
    val loaded = neptuneManifest.loadedTables
    assert(loaded.size == 13)
    loaded.foreach { t =>
      val s = tbl(t.spec.name)
      val df = readTable(t.spec.name)
      assert(s.rows.size.toLong == t.table.rowCount, t.spec.name)
      assert(df.count() == t.table.rowCount, t.spec.name)
      val json = freshRows().rowsOf(t.spec.name)
      assert(json.size == s.rows.size, t.spec.name)
      json.foreach(o => assert(o.value.keySet == df.columns.toSet, t.spec.name))
      json.foreach(o =>
        assert(o.value.keySet == GraphColumnContract.columns(t.spec.name).toSet, t.spec.name)
      )
    }
    // Spark's partition column comes back from the directory name as the same string it wrote
    Vector("edges/coauthor", "metrics/researcher").foreach { n =>
      assert(tbl(n).schema("windowKey").dataType == StringType, n)
      assert(
        tbl(n).rows.map(r => str(r, "windowKey")).toSet == Set(W1.key, W2.key),
        s"$n has rows in both windows"
      )
    }
  }

  test("real schema: every loaded table's Spark column set equals the storage column contract") {
    val loaded = neptuneManifest.loadedTables
    assert(loaded.size == 13, loaded.map(_.spec.name))
    assert(GraphColumnContract.All.map(_.name).toSet == loaded.map(_.spec.name).toSet)
    val widths = loaded.map { t =>
      val name = t.spec.name
      val sparkColumns = readTable(name).columns.toVector
      val contract = GraphColumnContract.columns(name)
      assert(sparkColumns.toSet == contract.toSet, name)
      assert(sparkColumns.distinct.size == sparkColumns.size, s"$name repeats a column")
      assert(contract.distinct.size == contract.size, s"$name contract repeats a column")
      assert(tbl(name).schema.fieldNames.toSet == contract.toSet, name)
      name -> contract.size
    }.toMap
    // 128 columns over the 13 tables (agent-report-12): none dropped, none left unlisted
    assert(widths.values.sum == 128, widths)
    assert(widths("metrics/researcher") == 25 && widths("nodes/researchers") == 12, widths)
  }

  test("NeptuneRunLoader loads Spark's real run: counts equal the manifest's table row counts") {
    val report = neptuneLoaded()
    val loaded = neptuneManifest.loadedTables
    val nodeTotal = loaded.filter(_.spec.isNode).map(_.table.rowCount).sum
    val edgeTotal = loaded.filter(_.spec.isEdge).map(_.table.rowCount).sum
    // the fixture's design: 5 researchers (the two "Ned Nash" mentions stay two researchers: no
    // accepted decision joins them; Mo's T1, T2, T4 mentions and Pat's T3, T4 mentions are
    // linked) + 4 works + 8 mentions + 1 venue + 1 institution + 1 topic = 20 nodes; 8 AUTHORED
    // + 8 RESOLVES_TO + 4 PUBLISHED_IN + 3 HAS_TOPIC + 1 AFFILIATED_WITH + 4 COAUTHORED_WITH
    // (three in the first window, one in the second) = 28 relationships
    assert(nodeTotal == 20L && edgeTotal == 28L, (nodeTotal, edgeTotal))
    assert(report.runId == run.runId)
    assert(report.targetScope == GraphClaim.Claimed)
    assert(report.nodes == ChangeCounts(20, 0, 0), report.nodes)
    assert(report.edges == ChangeCounts(28, 0, 0), report.edges)
    assert(
      neptuneTarget.nodeCount.toLong == nodeTotal && neptuneTarget.edgeCount.toLong == edgeTotal
    )
    assert(report.rowCounts == loaded.map(t => t.spec.name -> t.table.rowCount), report.rowCounts)
    assert(report.windows.sorted == Vector(W1.key, W2.key), report.windows)
    assert(
      report.notLoaded.map(_._1).toSet == Set("components/members", "communities/members"),
      report.notLoaded
    )
    // per label and per relationship type, the graph holds exactly the rows of the table
    val inv = neptuneTarget.inventory.toOption.get
    val nodeRows = loaded.filter(_.spec.isNode).map(t => t.spec.label.get -> t.table.rowCount)
    val edgeRows = loaded.filter(_.spec.isEdge).map(t => t.spec.label.get -> t.table.rowCount)
    assert(inv.nodeCounts == nodeRows.filter(_._2 > 0).toMap, inv.nodeCounts)
    assert(inv.edgeCounts == edgeRows.filter(_._2 > 0).toMap, inv.edgeCounts)
    assert(
      nodeRows.toMap == Map(
        "Researcher" -> 5L,
        "Work" -> 4L,
        "AuthorMention" -> 8L,
        "Venue" -> 1L,
        "Institution" -> 1L,
        "Topic" -> 1L
      )
    )
    assert(
      edgeRows.toMap == Map(
        "AUTHORED" -> 8L,
        "RESOLVES_TO" -> 8L,
        "PUBLISHED_IN" -> 4L,
        "HAS_TOPIC" -> 3L,
        "AFFILIATED_WITH" -> 1L,
        "COAUTHORED_WITH" -> 4L
      )
    )
    // the loader asked for exactly the loaded tables, never the evidence or not-loaded ones
    assert(neptuneRows.reads.toSet == loaded.map(_.spec.name).toSet, neptuneRows.reads)
    // a fresh target: the scope claimed once, then one write call per bounded batch
    assert(neptuneTarget.claimCalls == 1)
    assert(neptuneTarget.recordsChanged == nodeTotal + edgeTotal)
    assert(report.deletionPlan.isEmpty && report.deletionPlan.before.totalNodes == 0L)
    assert(report.deletionPlan.afterLoad.totalNodes == nodeTotal)
    assert(report.deletionPlan.afterLoad.totalEdges == edgeTotal)
    assert(!report.bulkPlan.isEmpty)
    assert(report.bulkPlan.nodeRows == 20 && report.bulkPlan.relationshipRows == 28)
    assert(neptuneTarget.recordedScope == Right(Some(DevBounded)))
  }

  test(
    "every COAUTHORED_WITH edge has canonical, loaded Researcher endpoints and the manifest's evidence pointer"
  ) {
    neptuneLoaded()
    val rows = allCoauthorRows
    assert(rows.size == 4, rows.map(r => str(r, "edgeId")))
    assert(rows.map(r => str(r, "windowKey")).sorted == Vector(W1.key, W1.key, W1.key, W2.key))
    val inv = neptuneTarget.inventory.toOption.get
    assert(
      inv.edges.collect { case (id, e) if e.edgeType == EdgeType.CoauthoredWith => id }.toSet ==
        rows.map(str(_, "edgeId")).toSet
    )
    rows.foreach { r =>
      val id = str(r, "edgeId")
      val a = str(r, "researcherA")
      val b = str(r, "researcherB")
      val e = neptuneTarget.edge(id).getOrElse(fail(s"edge $id was not loaded"))
      assert(e.edgeType == EdgeType.CoauthoredWith && e.fromId == a && e.toId == b, id)
      assert(CanonicalOrder.compare(a, b) < 0, s"$a is not canonically before $b")
      assert(neptuneTarget.node(a).map(_.nodeType).contains(NodeType.Researcher), a)
      assert(neptuneTarget.node(b).map(_.nodeType).contains(NodeType.Researcher), b)
      assert(names.contains(a) && names.contains(b), "both endpoints are Spark researcher rows")
      assert(e.properties("evidenceTable") == PropValue.Text(supportUri), id)
      assert(e.properties("evidenceKey") == PropValue.Text(id), id)
      assert(e.properties("jointPublicationCount") == PropValue.Whole(lng(
        r,
        "jointPublicationCount"
      )))
      assert(e.properties("window") == PropValue.Text(str(r, "windowKey")))
      assert(e.properties("policyVersion") == PropValue.Text(str(r, "policyVersion")))
    }
    // the pointer resolves: Spark's support table holds rows for every edge, keyed by edgeId
    val keys = readTable("edges/coauthor_support").select("edgeId").distinct().collect()
      .map(_.getString(0)).toSet
    assert(keys == rows.map(str(_, "edgeId")).toSet, keys)
  }

  test(
    "an immediate rerun of the real Neptune load is idempotent: zero upserts, empty deletion plan"
  ) {
    neptuneLoaded()
    val before = neptuneTarget.inventory.toOption.get
    val claims = neptuneTarget.claimCalls
    val upserts = neptuneTarget.upsertCalls
    val changed = neptuneTarget.recordsChanged
    val rows = freshRows()
    val again = new NeptuneRunLoader(
      source,
      rows,
      neptuneTarget,
      boundedLayout,
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.NoWait
    ).load(run.outputDir).result
    val r = again.toOption.getOrElse(fail(s"reload failed: $again"))
    assert(r.targetScope == GraphClaim.Verified)
    assert(
      r.nodes == ChangeCounts(0, 0, 20) && r.edges == ChangeCounts(0, 0, 28),
      (r.nodes, r.edges)
    )
    assert(r.batches == 0 && r.bulkPlan.isEmpty)
    val p = r.deletionPlan
    assert(p.nodeDeletions.isEmpty && p.edgeDeletions.isEmpty && p.propertyRemovals.isEmpty)
    assert(p.isEmpty)
    assert(p.before == p.afterLoad && p.afterLoad == p.expectedAfter)
    assert(p.beforeDigest == p.afterLoadDigest && p.afterLoadDigest == p.expectedAfterDigest)
    assert(neptuneTarget.claimCalls == claims, "no second claim")
    assert(neptuneTarget.upsertCalls == upserts, "zero upserts")
    assert(neptuneTarget.recordsChanged == changed)
    assert(neptuneTarget.inventory.toOption.get == before)
    assert(rows.reads.toSet == neptuneManifest.loadedTables.map(_.spec.name).toSet)
  }

  test("a Neptune scope mismatch is refused with zero writes: other runScope, other environment") {
    neptuneLoaded()
    // (a) the run is bounded; a full-scope loader refuses it at the gate, before any target call
    val full = layout(values("full"))
    assert(full.runScope == RunScope.Full)
    val fresh = new InMemoryGraphTarget()
    val gate = new NeptuneRunLoader(
      source,
      freshRows(),
      fresh,
      full,
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.NoWait
    ).load(run.outputDir).result
    assert(gate == Left(StorageError.ScopeMismatch(s"run ${run.runId}", "full", "bounded")), gate)
    assert(fresh.writeCalls == 0 && fresh.readCalls == 0 && fresh.nodeCount == 0)
    assert(fresh.recordedScope == Right(None), "not even the scope claim is written")

    // (b) the loaded graph records dev/bounded; a staging/bounded loader is refused after reading
    val staging = new KeyLayout(
      boundedLayout.buckets,
      DeploymentEnvironment.Staging,
      RunScope.Bounded
    )
    val writes = neptuneTarget.writeCalls
    val changed = neptuneTarget.recordsChanged
    val env = new NeptuneRunLoader(
      source,
      freshRows(),
      neptuneTarget,
      staging,
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.NoWait
    ).load(run.outputDir).result
    assert(
      env == Left(StorageError.ScopeMismatch(
        "neptune graph target (environment)",
        "staging",
        "dev"
      )),
      env
    )
    assert(neptuneTarget.writeCalls == writes && neptuneTarget.recordsChanged == changed)

    // (c) a graph already claimed for dev/full refuses the bounded run; nothing but the claim exists
    val other = new InMemoryGraphTarget()
    assert(
      other.claimScope(GraphScope(DeploymentEnvironment.Dev, RunScope.Full)) ==
        Right(GraphClaim.Claimed)
    )
    val scoped = new NeptuneRunLoader(
      source,
      freshRows(),
      other,
      boundedLayout,
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.NoWait
    ).load(run.outputDir).result
    assert(
      scoped == Left(StorageError.ScopeMismatch(
        "neptune graph target (runScope)",
        "bounded",
        "full"
      )),
      scoped
    )
    assert(other.writeCalls == 1, "only the test's own claim")
    assert(other.upsertCalls == 0 && other.recordsChanged == 0L && other.nodeCount == 0)
  }

  test(
    "the Neptune load needs _RUN_SUCCESS: a run without the marker is refused, nothing is read or written"
  ) {
    assert(realFiles.contains(SparkAnalytics.CompletionMarker))
    val noMarker = sourceOf(realFiles - SparkAnalytics.CompletionMarker)
    val t = new InMemoryGraphTarget()
    val rows = freshRows()
    val refusedAttempt = new NeptuneRunLoader(
      noMarker,
      rows,
      t,
      boundedLayout,
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.NoWait
    ).load(run.outputDir)
    val refused = refusedAttempt.result
    // a loader built with NoLedgerForTests says so: the failed attempt is recorded nowhere
    assert(refusedAttempt.ledger == LedgerOutcome.NotConfigured, refusedAttempt.ledger)
    assert(
      refused == Left(
        StorageError.NotLoadable(
          s"completion marker s3://$SparkBucket/$runKey/${SparkAnalytics.CompletionMarker} does not exist"
        )
      ),
      refused
    )
    assert(t.writeCalls == 0 && t.readCalls == 0 && t.nodeCount == 0)
    assert(rows.reads.isEmpty, "no table was read")
  }

  // ------------------------------------------------------------------ read-back (D-29)

  test(
    "the read port opens only for the graph's recorded scope; another scope costs exactly one call"
  ) {
    neptuneLoaded()
    val (ok, opened) = openPort(DevBounded)
    assert(opened.isRight, opened)
    // D-32 item 1: a successful open reads the scope claim, then the current-run pointer
    assert(ok.callCount == 2, "the scope read, then the current-run pointer read")
    assert(opened.toOption.get.scope == DevBounded)
    val pinned = opened.toOption.get.pointer
    assert(pinned.runId == run.runId, pinned)
    assert(pinned.windows == Vector(W1.key, W2.key), pinned)

    val (fullExec, fullOpen) =
      openPort(GraphScope(DeploymentEnvironment.Dev, RunScope.Full))
    assert(
      fullOpen == Left(StorageError.ScopeMismatch(
        "neptune graph target (runScope)",
        "full",
        "bounded"
      )),
      fullOpen
    )
    assert(fullExec.callCount == 1)

    val (envExec, envOpen) =
      openPort(GraphScope(DeploymentEnvironment.Staging, RunScope.Bounded))
    assert(
      envOpen == Left(
        StorageError.ScopeMismatch("neptune graph target (environment)", "staging", "dev")
      ),
      envOpen
    )
    assert(envExec.callCount == 1)

    // an unloaded graph has no claim: refused after the one scope read
    val empty = new InMemoryGraphQueryExecutor(new InMemoryGraphTarget(), readerConnection)
    val none = ExecutorGraphReadPort.open(empty, DevBounded, RetryPolicy.NoWait)
    assert(none == Left(StorageError.TargetNotClaimed("neptune graph (read side)")), none)
    assert(empty.callCount == 1)
  }

  test("read-back: a researcher's per-window metrics equal Spark's metrics/researcher row") {
    neptuneLoaded()
    val mo = idOfName("Mo Moss")
    val (exec, opened) = openPort(DevBounded)
    val port = opened.toOption.getOrElse(fail(s"port did not open: $opened"))
    val sparkRows = tbl("metrics/researcher").rows
    // W1: five researchers; W2: Mo and Pat (the only authors of T4)
    assert(sparkRows.size == 7, sparkRows.map(r => str(r, "researcherId") -> str(r, "windowKey")))
    assert(sparkRows.count(str(_, "windowKey") == W1.key) == 5)
    assert(
      sparkRows.filter(str(_, "windowKey") == W2.key).map(str(_, "researcherId")).toSet ==
        Set(mo, idOfName("Pat Poe"))
    )
    val moRows = sparkRows.filter(str(_, "researcherId") == mo)
    assert(moRows.map(str(_, "windowKey")).sorted == Vector(W1.key, W2.key))
    val moW1 = moRows.filter(str(_, "windowKey") == W1.key)
    assert(lng(moW1.head, "distinctCoauthorCount") == 2L, "Mo coauthored with Ned and with Oz")
    val expected = viewOf(mo, moRows)
    assert(expected.metrics.map(_.window) == Vector(W1, W2))
    // the new D-30/D-31 fields come from the Spark rows, so none can be a constant
    assert(expected.identityStatus == str(researcherRow(mo), "identityStatus"))
    assert(expected.mentionCount == 3L, "Mo's mentions on T1, T2 and T4")
    assert(expected.sourceDatasets == Vector(SourceType.Dblp.wire), expected.sourceDatasets)
    assert(expected.identityPolicyVersion == IdentityPolicy)
    val before = exec.callCount
    assert(port.researcher(ResearcherLookup(mo)) == Right(Some(expected)))
    assert(
      port.researcher(ResearcherLookup(mo, Some(W1))) ==
        Right(Some(expected.copy(metrics = expected.metrics.filter(_.window == W1))))
    )
    assert(
      port.researcher(ResearcherLookup(mo, Some(W2))) ==
        Right(Some(expected.copy(metrics = expected.metrics.filter(_.window == W2))))
    )
    assert(exec.callCount == before + 3, "one executor call per request")
    // a window outside the pointer's set is refused with the distinct typed result (D-33 item 3),
    // not answered with an empty metrics list, and no executor call is made for it
    val outside = YearWindow(1990, 1991)
    val callsBefore = exec.callCount
    val other = port.researcher(ResearcherLookup(mo, Some(outside)))
    assert(
      other == Left(StorageError.WindowNotServed("1990-1991", run.runId, Vector(W1.key, W2.key))),
      other
    )
    other.left.toOption.get match
      case StorageError.WindowNotServed(window, runId, served) =>
        assert(window == "1990-1991" && runId == run.runId && served == Vector(W1.key, W2.key))
      case unexpected => fail(s"expected WindowNotServed, got $unexpected")
    assert(!other.left.toOption.get.transient)
    assert(exec.callCount == callsBefore, "a refused window sends no query")
    // every researcher Spark has reads back with its own rows, one per window it has
    tbl("nodes/researchers").rows.map(str(_, "researcherId")).foreach { id =>
      val mine = sparkRows.filter(str(_, "researcherId") == id)
      assert(port.researcher(ResearcherLookup(id)) == Right(Some(viewOf(id, mine))), id)
    }
  }

  test("read-back: a researcher's coauthors in a window equal Spark's coauthor edges for it") {
    neptuneLoaded()
    val mo = idOfName("Mo Moss")
    val (_, opened) = openPort(DevBounded)
    val port = opened.toOption.getOrElse(fail(s"port did not open: $opened"))
    val mine = coauthorRows.filter(r => str(r, "researcherA") == mo || str(r, "researcherB") == mo)
    assert(mine.size == 2, "Mo–Ned and Mo–Oz")
    val expected = mine.map { r =>
      val other =
        if str(r, "researcherA") == mo then str(r, "researcherB") else str(r, "researcherA")
      CoauthorView(other, names(other), linkOf(r))
    }.sortBy(v => (-v.link.jointPublicationCount, v.coauthorId))
    assert(expected.map(_.coauthorName).toSet == Set("Ned Nash", "Oz Orr"))
    assert(port.coauthors(CoauthorsQuery(mo, NeptuneWindow)) == Right(expected))
    // the limit bounds the answer and keeps the same order
    assert(port.coauthors(CoauthorsQuery(mo, NeptuneWindow, limit = 1)) == Right(expected.take(1)))
    // the second window has exactly one: Pat, from T4
    val inW2 = allCoauthorRows.filter(r =>
      str(r, "windowKey") == W2.key && (str(r, "researcherA") == mo || str(r, "researcherB") == mo)
    )
    assert(inW2.size == 1)
    val pat = idOfName("Pat Poe")
    assert(
      port.coauthors(CoauthorsQuery(
        mo,
        W2
      )) == Right(Vector(CoauthorView(pat, "Pat Poe", linkOf(inW2.head))))
    )
    assert(linkOf(inW2.head).window == W2 && linkOf(inW2.head).jointPublicationCount == 1L)
    // a window with none of them
    assert(
      port.coauthors(CoauthorsQuery(mo, YearWindow(1990, 1991))) ==
        Left(StorageError.WindowNotServed("1990-1991", run.runId, Vector(W1.key, W2.key)))
    )
    // the evidence pointer of every returned link is the manifest's coauthor_support entry
    expected.foreach(v =>
      assert(v.link.evidence == EvidencePointer(supportUri, v.link.edgeId), v.link.edgeId)
    )
  }

  test(
    "read-back: one coauthor edge, in either order, equals the Spark row; neighbourhood matches Spark's edges"
  ) {
    neptuneLoaded()
    val (exec, opened) = openPort(DevBounded)
    val port = opened.toOption.getOrElse(fail(s"port did not open: $opened"))
    coauthorRows.foreach { r =>
      val a = str(r, "researcherA")
      val b = str(r, "researcherB")
      val expected = CoauthorEdgeView(a, b, linkOf(r))
      assert(port.coauthorEdge(CoauthorEdgeQuery(a, b, NeptuneWindow)) == Right(Some(expected)))
      assert(port.coauthorEdge(CoauthorEdgeQuery(b, a, NeptuneWindow)) == Right(Some(expected)))
      assert(expected.link.evidence.key == str(r, "edgeId"))
    }
    // the second window's edge, in either order, and absent from the first window
    allCoauthorRows.filter(str(_, "windowKey") == W2.key).foreach { r =>
      val a = str(r, "researcherA")
      val b = str(r, "researcherB")
      val expected = CoauthorEdgeView(a, b, linkOf(r))
      assert(Set(a, b) == Set(idOfName("Mo Moss"), idOfName("Pat Poe")))
      assert(port.coauthorEdge(CoauthorEdgeQuery(a, b, W2)) == Right(Some(expected)))
      assert(port.coauthorEdge(CoauthorEdgeQuery(b, a, W2)) == Right(Some(expected)))
      assert(port.coauthorEdge(CoauthorEdgeQuery(a, b, W1)) == Right(None))
    }
    // Oz and Pat never wrote together
    assert(
      port.coauthorEdge(CoauthorEdgeQuery(
        idOfName("Oz Orr"),
        idOfName("Pat Poe"),
        NeptuneWindow
      )) ==
        Right(None)
    )
    // a window outside the pointer's set is refused, for the edge and the neighbourhood too
    val notServed =
      Left(StorageError.WindowNotServed("1990-1991", run.runId, Vector(W1.key, W2.key)))
    val atEdge = exec.callCount
    assert(
      port.coauthorEdge(CoauthorEdgeQuery(
        idOfName("Mo Moss"),
        idOfName("Pat Poe"),
        YearWindow(1990, 1991)
      )) == notServed
    )
    assert(
      port.neighbourhood(NeighbourhoodQuery(idOfName("Mo Moss"), YearWindow(1990, 1991))) ==
        notServed
    )
    assert(exec.callCount == atEdge, "refused windows send no query")
    // neighbourhood: breadth-first over Spark's own coauthor rows. Mo reaches Ned and Oz in one
    // hop; the Pat–Ned edge is a separate component, so nobody is two hops from Mo.
    val adjacent = coauthorRows.flatMap { r =>
      Vector(
        str(r, "researcherA") -> str(r, "researcherB"),
        str(r, "researcherB") -> str(r, "researcherA")
      )
    }.groupMap(_._1)(_._2)
    def around(id: String): Vector[NeighbourView] =
      val one = adjacent.getOrElse(id, Vector.empty).toSet
      val two = one.flatMap(x => adjacent.getOrElse(x, Vector.empty)).filterNot(x =>
        x == id || one.contains(x)
      )
      (one.map(x => (1, x)) ++ two.map(x => (2, x))).toVector.sorted.map { (h, x) =>
        NeighbourView(x, names(x), h)
      }
    val mo = idOfName("Mo Moss")
    val pat = idOfName("Pat Poe")
    assert(around(mo).map(_.hops) == Vector(1, 1))
    assert(around(mo).map(_.displayName).toSet == Set("Ned Nash", "Oz Orr"))
    assert(around(pat).map(v => (v.displayName, v.hops)) == Vector(("Ned Nash", 1)))
    assert(
      around(mo).map(_.researcherId).toSet.intersect(around(pat).map(_.researcherId).toSet).isEmpty
    )
    val before = exec.callCount
    assert(port.neighbourhood(NeighbourhoodQuery(mo, NeptuneWindow)) == Right(around(mo)))
    assert(port.neighbourhood(NeighbourhoodQuery(pat, NeptuneWindow)) == Right(around(pat)))
    assert(exec.callCount == before + 2)
  }

  // ------------------------------------------------------------------ D-30 item 3 coverage

  test(
    "HAS_TOPIC: the topic edges of real Spark output load and their count equals the manifest rowCount"
  ) {
    val report = neptuneLoaded()
    val entry = neptuneManifest.loadedTables.find(_.spec.name == "edges/has_topic")
      .getOrElse(fail("edges/has_topic is not a loaded table"))
    assert(entry.spec.label.contains("HAS_TOPIC") && entry.spec.isEdge)
    // T1, T2 and T4 cite openalex:T7, T3 cites nothing
    assert(entry.table.rowCount == 3L, entry.table.rowCount)
    val rows = tbl("edges/has_topic").rows
    assert(rows.size.toLong == entry.table.rowCount)
    assert(readTable("edges/has_topic").count() == entry.table.rowCount)
    info(s"HAS_TOPIC manifest rowCount=${entry.table.rowCount}, Spark rows=${rows.size}")
    assert(rows.map(str(_, "toId")).toSet == Set(TopicId))
    val workIds = tbl("nodes/works").rows.map(str(_, "canonicalWorkId")).toSet
    val fromIds = rows.map(str(_, "fromId"))
    assert(fromIds.toSet.size == 3 && fromIds.forall(workIds.contains), fromIds)
    assert(tbl("nodes/topics").rows.map(str(_, "topicId")) == Vector(TopicId))
    assert(report.rowCounts.toMap.apply("edges/has_topic") == entry.table.rowCount)
    val inv = neptuneTarget.inventory.toOption.get
    assert(inv.edgeCounts("HAS_TOPIC") == entry.table.rowCount, inv.edgeCounts)
    val loaded = inv.edges.collect { case (id, e) if e.edgeType == EdgeType.HasTopic => id }.toSet
    assert(loaded == rows.map(str(_, "edgeId")).toSet)
    rows.foreach { r =>
      val e =
        neptuneTarget.edge(str(r, "edgeId")).getOrElse(fail(s"${str(r, "edgeId")} not loaded"))
      assert(e.edgeType == EdgeType.HasTopic && e.fromId == str(r, "fromId") && e.toId == TopicId)
      assert(neptuneTarget.node(e.fromId).map(_.nodeType).contains(NodeType.Work), e.fromId)
      assert(neptuneTarget.node(e.toId).map(_.nodeType).contains(NodeType.Topic), e.toId)
    }
  }

  test(
    "dropped window against real output: run B drops W2, so the plan lists W2's m_ properties for removal and removes nothing directly"
  ) {
    // run A (W1, W2) into a fresh graph
    val target = new InMemoryGraphTarget()
    val attemptA = new NeptuneRunLoader(
      source,
      rowsOf(tbl),
      target,
      boundedLayout,
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.NoWait
    ).load(run.outputDir)
    val a = attemptA.result
    assert(attemptA.ledger == LedgerOutcome.NotConfigured, attemptA.ledger)
    val repA = a.getOrElse(fail(s"run A refused: $a"))
    assert(repA.windows.sorted == Vector(W1.key, W2.key))
    // D-34 item 2: the first pointer of a graph is generation 1, with a well-formed load token
    val pointerA = target.currentPointer.toOption.get.getOrElse(fail("no pointer after run A"))
    assert(pointerA.runId == run.runId && pointerA.generation == 1L, pointerA)
    assert(repA.pointer == pointerA && repA.previousPointer.isEmpty, repA.pointer)
    assert(pointerA.loadToken.matches("^[A-Za-z0-9_-]{8,64}$"), pointerA.loadToken)
    assert(repA.deletionPlan.isEmpty)
    val afterA = target.inventory.toOption.get
    // the run ID every researcher node carries after the A load (n1: compared after B)
    val provA: Map[String, Option[PropValue]] = tbl("nodes/researchers").rows
      .map(str(_, "researcherId"))
      .map(id => id -> target.node(id).get.properties.get("prov_runId")).toMap
    assert(
      afterA.nodes.size == 20 && afterA.edges.size == 28,
      (afterA.nodes.size, afterA.edges.size)
    )

    // run B: the same inputs, a configuration that drops W2
    assert(runB.status == "COMPLETE" && runB.exitCode == 0, runB.invariants.filter(_._2 > 0))
    assert(runB.runId != run.runId, "a different window set is a different run")
    assert(
      tblB("metrics/researcher").rows.map(str(_, "windowKey")).toSet == Set(W1.key),
      "run B has metrics for W1 only"
    )
    assert(tblB("edges/coauthor").rows.map(str(_, "windowKey")).toSet == Set(W1.key))
    val b = new NeptuneRunLoader(
      sourceB,
      rowsOf(tblB),
      target,
      boundedLayout,
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.NoWait
    ).load(runB.outputDir).result
    val repB = b.getOrElse(fail(s"run B refused: $b"))
    assert(repB.runId == runB.runId && repB.windows == Vector(W1.key), repB.windows)
    // D-34 item 2: run B moves the pointer from generation 1 to generation 2, with a new token
    assert(repB.previousPointer.contains(pointerA), repB.previousPointer)
    assert(repB.pointer.runId == runB.runId && repB.pointer.generation == 2L, repB.pointer)
    assert(repB.pointer.loadToken.matches("^[A-Za-z0-9_-]{8,64}$"), repB.pointer.loadToken)
    assert(repB.pointer.loadToken != pointerA.loadToken, "each load has its own token")
    val plan = repB.deletionPlan
    assert(GraphDeletionPlan.Version == "neptune-deletion-plan-v3")
    assert(
      ujson.read(ujson.write(plan.toJson))("planVersion").str == "neptune-deletion-plan-v3",
      "the plan document states the v3 plan version"
    )

    // oracle: derived from run A's real W2 metrics rows, one property per non-null column
    val dropped = "m_" + W2.startYear + "_" + W2.endYear + "_"
    val notProperties = Set("researcherId", "window", "provenance", "windowKey")
    def propertyOf(column: String): String =
      if column == "maximumTeamWorkIds" then "maximumTeamWorkIdsJson" else column
    val w2Rows = tbl("metrics/researcher").rows.filter(str(_, "windowKey") == W2.key)
    assert(w2Rows.size == 2)
    val expected: Map[String, Set[String]] = w2Rows.map { r =>
      val columns = r.schema.fieldNames.toVector.filterNot(notProperties).filter(c =>
        !r.isNullAt(r.fieldIndex(c))
      )
      // D-32 item 1: the window's list of present optional metrics is itself a property of the
      // window, so dropping the window plans its removal too (written out, not derived)
      str(r, "researcherId") ->
        // D-34 item 1: the window's own run ID (the loader's property) goes with it
        (columns.map(c => dropped + propertyOf(c)).toSet + (dropped + "presentOptionalJson") +
          (dropped + "runId"))
    }.toMap
    val planned = plan.propertyRemovals.map(p => p.id -> p.properties.map(_.name).toSet).toMap
    planned.toVector.sortBy(_._1).foreach((id, names) =>
      info(s"planned removal on $id (${names.size}): ${names.toVector.sorted.mkString(", ")}")
    )
    info(s"planned edge deletions: ${plan.edgeDeletions.map(d => d.label + " " + d.id)}")
    assert(planned == expected, (planned, expected))
    assert(plan.propertyRemovals.size == 2 && plan.propertyRemovals.forall(_.label == "Researcher"))
    assert(planned.keySet == Set(idOfName("Mo Moss"), idOfName("Pat Poe")))
    // the 8 metrics added by the column contract are among the planned removals, for both
    val newMetrics = Set(
      "componentSize",
      "inLargestComponent",
      "crossCommunityDegree",
      "crossCommunityWeight",
      "otherCommunitiesConnected",
      "maximumTeamWorkCount",
      "oversizeWorkCount",
      "maximumTeamWorkIdsJson"
    ).map(dropped + _)
    planned.foreach((id, names) => assert(newMetrics.subsetOf(names), (id, names)))
    // only W2 properties go; nothing of W1 (still produced by run B) is planned for removal
    assert(planned.values.flatten.forall(_.startsWith(dropped)))
    assert(!planned.values.flatten.exists(_.startsWith("m_2020_2021_")))
    // each removed property carries the hash of the value the graph holds
    plan.propertyRemovals.foreach { p =>
      val held = target.node(p.id).getOrElse(fail(s"${p.id} not in the graph")).propertyHashes
      p.properties.foreach(rp => assert(held.get(rp.name).contains(rp.valueHash), rp.name))
    }

    // the relationships and nodes the plan proposes to delete are exactly A minus B by ID
    def ids(t: Map[String, SparkTable], m: NeptuneLoadManifest, edges: Boolean): Set[String] =
      m.loadedTables.filter(x => if edges then x.spec.isEdge else x.spec.isNode)
        .flatMap(x => t(x.spec.name).rows.map(str(_, x.spec.idColumn))).toSet
    val edgeGone = ids(tbl, neptuneManifest, true) -- ids(tblB, neptuneManifestB, true)
    val nodeGone = ids(tbl, neptuneManifest, false) -- ids(tblB, neptuneManifestB, false)
    val w2Edges = allCoauthorRows.filter(str(_, "windowKey") == W2.key).map(str(_, "edgeId")).toSet
    assert(w2Edges.size == 1 && edgeGone == w2Edges, (edgeGone, w2Edges))
    assert(nodeGone.isEmpty, nodeGone)
    assert(plan.edgeDeletions.map(_.id).toSet == edgeGone)
    assert(plan.edgeDeletions.forall(_.label == "COAUTHORED_WITH"))
    assert(plan.nodeDeletions.map(_.id).toSet == nodeGone)
    assert(!plan.isEmpty)

    // nothing is removed directly: the graph still holds every A node and edge and the W2 properties
    val afterB = target.inventory.toOption.get
    assert(afterB.nodes.keySet == afterA.nodes.keySet)
    assert(afterB.edges.keySet == afterA.edges.keySet)
    planned.foreach { (id, names) =>
      val held = target.node(id).get.properties.keySet.toSet
      assert(names.subsetOf(held), (id, names -- held))
    }
    assert(target.edge(w2Edges.head).isDefined)
    // the plan's own bookkeeping matches the real graph
    assert(plan.before == GraphCounts.of(afterA))
    assert(plan.beforeDigest == InventoryDigest.of(afterA))
    assert(plan.afterLoadDigest == InventoryDigest.of(afterB))
    assert(plan.afterLoad == GraphCounts.of(afterB))
    assert(plan.expectedAfter.totalEdges == plan.afterLoad.totalEdges - edgeGone.size)
    assert(plan.expectedAfter.totalNodes == plan.afterLoad.totalNodes)
    assert(plan.expectedAfterDigest != plan.afterLoadDigest)

    // ---- n1: expectedAfter equals the inventory of a fresh load of run B alone into a new target
    val freshTarget = new InMemoryGraphTarget()
    val freshLoad =
      new NeptuneRunLoader(
        sourceB,
        rowsOf(tblB),
        freshTarget,
        boundedLayout,
        GraphLoadLedger.NoLedgerForTests,
        RetryPolicy.NoWait
      ).load(runB.outputDir).result
    assert(freshLoad.isRight, freshLoad)
    val freshInv = freshTarget.inventory.toOption.get
    info(
      s"expectedAfterDigest=${plan.expectedAfterDigest}; fresh-B digest=${InventoryDigest.of(freshInv)}; " +
        s"expectedAfter nodes=${plan.expectedAfter.totalNodes} edges=${plan.expectedAfter.totalEdges}; " +
        s"fresh-B nodes=${freshInv.nodes.size} edges=${freshInv.edges.size}"
    )
    assert(
      plan.expectedAfter == GraphCounts.of(freshInv),
      (plan.expectedAfter, GraphCounts.of(freshInv))
    )
    assert(plan.expectedAfterDigest == InventoryDigest.of(freshInv))

    // ---- n1: read back after B, through a new port on the same target
    val pointerB = target.currentPointer.toOption.get.getOrElse(fail("no pointer after run B"))
    assert(pointerB.runId == runB.runId && pointerB.windows == Vector(W1.key), pointerB)
    assert(pointerB.runId != run.runId)
    val exec = new InMemoryGraphQueryExecutor(target, readerConnection)
    val port = ExecutorGraphReadPort.open(exec, DevBounded, RetryPolicy.NoWait)
      .getOrElse(fail("the read port did not open after run B"))
    assert(port.pointer == pointerB, port.pointer)
    val notServed = Left(StorageError.WindowNotServed(W2.key, runB.runId, Vector(W1.key)))
    val mo = idOfName("Mo Moss")
    val pat = idOfName("Pat Poe")
    // 2022-2023 is refused on every window-bound read
    assert(port.researcher(ResearcherLookup(mo, Some(W2))) == notServed)
    assert(port.coauthors(CoauthorsQuery(mo, W2)) == notServed)
    assert(port.coauthorEdge(CoauthorEdgeQuery(mo, pat, W2)) == notServed)
    assert(port.neighbourhood(NeighbourhoodQuery(mo, W2)) == notServed)
    // the Mo-Pat W2 edge (A only) is still in the graph, still tagged with run A, and not served
    val w2EdgeId = w2Edges.head
    val w2Edge = target.edge(w2EdgeId).getOrElse(fail("the A-only edge is gone from the graph"))
    assert(
      w2Edge.properties.get("prov_runId").contains(PropValue.Text(run.runId)),
      w2Edge.properties
    )
    assert(port.coauthorEdge(CoauthorEdgeQuery(mo, pat, W1)) == Right(None))
    val moServed = port.coauthors(CoauthorsQuery(mo, W1)).toOption.get
    assert(!moServed.exists(_.link.edgeId == w2EdgeId), "the A-only edge is not served")
    // B's researchers are served with B's metrics only (W1), though Mo and Pat still hold W2 properties
    val supportB = s"s3://$SparkBucket/$runKeyB/${neptuneManifestB.coauthorSupport.table.path}"
    val metricsB = tblB("metrics/researcher").rows
    val idsB = tblB("nodes/researchers").rows.map(str(_, "researcherId"))
    assert(idsB.size >= 4 && idsB.contains(mo) && idsB.contains(pat), idsB)
    idsB.foreach { id =>
      val mine = metricsB.filter(str(_, "researcherId") == id)
      assert(mine.nonEmpty && mine.forall(str(_, "windowKey") == W1.key), id)
      assert(port.researcher(ResearcherLookup(id)) == Right(Some(viewOf(id, mine, tblB))), id)
    }
    val moRowsB = tblB("edges/coauthor").rows.filter(r =>
      str(r, "researcherA") == mo || str(r, "researcherB") == mo
    )
    val expectedMoB = moRowsB.map { r =>
      val other =
        if str(r, "researcherA") == mo then str(r, "researcherB") else str(r, "researcherA")
      CoauthorView(other, names(other), linkOf(r, supportB))
    }.sortBy(v => (-v.link.jointPublicationCount, v.coauthorId))
    assert(expectedMoB.size == 2, "Mo-Ned and Mo-Oz in W1")
    assert(moServed == expectedMoB, moServed)
    // unchanged items carry B's run ID: every researcher node and every edge of B, including the
    // researchers with no W2 data (Ned, Oz), which carried A's ID after the A load
    idsB.foreach { id =>
      assert(provA(id).contains(PropValue.Text(run.runId)), s"$id carried run A's ID after A")
      assert(
        target.node(id).get.properties.get("prov_runId").contains(PropValue.Text(runB.runId)),
        id
      )
    }
    assert(idsB.filterNot(Set(mo, pat)).nonEmpty, "the fixture has researchers with no W2 data")
    tblB("edges/coauthor").rows.map(str(_, "edgeId")).foreach { id =>
      assert(
        target.edge(id).get.properties.get("prov_runId").contains(PropValue.Text(runB.runId)),
        id
      )
    }
  }

  // ------------------------------------------------------------------ D-34 item 1 against real Spark

  // A second pair of real Spark runs, in their own input and output directories (the shared fixture
  // above has no window that run B keeps for one researcher and drops for another). Both runs use
  // the SAME two windows. Works: F1A (2020: Mo, Ned), F1B (Mo, Pat) and F1C (2022: Pat, Oz). F1B is
  // dated 2022 in run A and 2020 in run B, so Mo's only second-window publication disappears from
  // the second window in B while Pat (F1C) and Oz (F1C) keep it. Spark writes a metrics row only
  // when P > 0, so Mo has no second-window row in B.
  private val F1Prefix = "spark/f1"
  private val F1A = "dblp:conf/f1/A1"
  private val F1B = "dblp:conf/f1/A2"
  private val F1C = "dblp:conf/f1/A3"

  private def f1Lines(moPatYear: Int): Lines =
    val mo = Slot("Mo Moss", "Mo Moss")
    val pat = Slot("Pat Poe", "Pat Poe")
    val ws = Vector(
      work(F1A, Some(2020), Vector(mo, Slot("Ned Nash", "Ned Nash"))),
      work(F1B, Some(moPatYear), Vector(mo, pat)),
      work(F1C, Some(2022), Vector(pat, Slot("Oz Orr", "Oz Orr")))
    )
    val j = ws.map(job6(_, 10))
    Lines(
      works = ws.map(x => WireCodec.encode(x)),
      teams = j.flatMap(_.teams),
      pairs = j.flatMap(_.pairs),
      oversize = Vector.empty,
      venues = Vector(venueLine),
      decisions = Vector(
        decision(
          MatchCandidateType.MentionMention,
          m(F1A, 1),
          m(F1B, 1),
          MatchOutcome.Accepted,
          MatchPath.Probabilistic
        ),
        decision(
          MatchCandidateType.MentionMention,
          m(F1B, 2),
          m(F1C, 1),
          MatchOutcome.Accepted,
          MatchPath.Probabilistic
        )
      ).map(decisionLine)
    )

  private def f1Cfg(tag: String, moPatYear: Int): EffectiveConfig =
    val base = SparkPipelineFixture.write(
      root.resolve("f1-" + tag),
      root.resolve("unused-out"),
      f1Lines(moPatYear),
      Vector.empty
    )
    val settings = base.copy(
      inputs = base.inputs.copy(
        institutions = baseSettings.inputs.institutions,
        topics = baseSettings.inputs.topics
      ),
      outputRoot = s"s3a://$SparkBucket/$F1Prefix"
    )
    EffectiveConfig.of(settings, valuesW("bounded", Windows)) match
      case Right(c) => c
      case Left(es) => throw new IllegalArgumentException(es.mkString("; "))

  private lazy val f1A: RunOutcome =
    require(run.exitCode == 0, s"the shared run did not complete: ${run.status}")
    SparkAnalytics.run(spark, f1Cfg("a", 2022))

  private lazy val f1B: RunOutcome =
    require(f1A.exitCode == 0, s"F1 run A did not complete: ${f1A.status}")
    SparkAnalytics.run(spark, f1Cfg("b", 2020))

  test(
    "F1 against real Spark: a researcher who loses a window the run keeps for others is not served it, though its m_ properties stay in the graph and in the deletion plan"
  ) {
    assert(f1A.status == "COMPLETE" && f1A.exitCode == 0, f1A.invariants.filter(_._2 > 0))
    assert(f1B.status == "COMPLETE" && f1B.exitCode == 0, f1B.invariants.filter(_._2 > 0))
    assert(f1A.runId != f1B.runId, "different inputs are different runs")

    def runTables(o: RunOutcome) =
      val dir = SparkAnalytics.runDirName(o.runId)
      val files = filesOf(dir, F1Prefix)
      val manifest = NeptuneManifestReader.parse(
        new String(files(NeptuneManifestReader.Path), UTF_8)
      ) match
        case Right(x) => x
        case Left(e) => throw new IllegalStateException(s"storage refused neptune.json: $e")
      val store = new InMemoryObjectStore(Set(SparkBucket))
      files.toVector.sortBy(_._1).foreach { (rel, bytes) =>
        val put = ObjectRef.of(SparkBucket, s"$F1Prefix/$dir/$rel")
          .flatMap(r => store.putIfAbsent(r, bytes, "application/octet-stream", Map.empty))
        assert(put.isRight, s"$rel: $put")
      }
      (store, manifest, tablesOf(dir, manifest, F1Prefix), dir)
    val (srcA, manA, tA, dirA) = runTables(f1A)
    val (srcB, manB, tB, dirB) = runTables(f1B)

    // ---- the researchers and the windows each one holds in each run (from Spark's own tables)
    def idsByName(t: Map[String, SparkTable]): Map[String, String] =
      t("nodes/researchers").rows.map(r => str(r, "displayName") -> str(r, "researcherId")).toMap
    assert(idsByName(tA) == idsByName(tB), "the same four researchers in both runs")
    val ids = idsByName(tA)
    assert(ids.keySet == Set("Mo Moss", "Ned Nash", "Pat Poe", "Oz Orr"), ids)
    assert(tA("nodes/researchers").rows.size == 4 && tB("nodes/researchers").rows.size == 4)
    val mo = ids("Mo Moss")
    val ned = ids("Ned Nash")
    val pat = ids("Pat Poe")
    val oz = ids("Oz Orr")
    def windowsOf(t: Map[String, SparkTable], id: String): Set[String] =
      t("metrics/researcher").rows.filter(str(_, "researcherId") == id).map(str(
        _,
        "windowKey"
      )).toSet
    val both = Set(W1.key, W2.key)
    assert(windowsOf(tA, mo) == both && windowsOf(tA, pat) == Set(W2.key), windowsOf(tA, pat))
    assert(windowsOf(tA, oz) == Set(W2.key) && windowsOf(tA, ned) == Set(W1.key))
    // run B: Mo has NO second-window row; Pat and Oz keep it
    assert(windowsOf(tB, mo) == Set(W1.key), windowsOf(tB, mo))
    assert(windowsOf(tB, pat) == both && windowsOf(tB, oz) == Set(W2.key))
    assert(windowsOf(tB, ned) == Set(W1.key))
    info(
      s"F1 windows with a metrics row, run A: mo=${windowsOf(tA, mo)} pat=${windowsOf(tA, pat)} " +
        s"oz=${windowsOf(tA, oz)}; run B: mo=${windowsOf(tB, mo)} pat=${windowsOf(tB, pat)} " +
        s"oz=${windowsOf(tB, oz)}"
    )

    // ---- load A then B into one graph
    val target = new InMemoryGraphTarget()
    def loadInto(src: InMemoryObjectStore, t: Map[String, SparkTable], o: RunOutcome) =
      new NeptuneRunLoader(
        src,
        rowsOf(t),
        target,
        boundedLayout,
        GraphLoadLedger.NoLedgerForTests,
        RetryPolicy.NoWait
      ).load(o.outputDir)
    val attemptA = loadInto(srcA, tA, f1A)
    val repA = attemptA.result.getOrElse(fail(s"F1 run A refused: ${attemptA.result}"))
    assert(attemptA.ledger == LedgerOutcome.NotConfigured, attemptA.ledger)
    assert(repA.windows.sorted == both.toVector.sorted && repA.pointer.generation == 1L)
    val afterA = target.inventory.toOption.get
    val attemptB = loadInto(srcB, tB, f1B)
    val repB = attemptB.result.getOrElse(fail(s"F1 run B refused: ${attemptB.result}"))
    assert(repB.runId == f1B.runId)
    // both windows are still in B's window set: only Mo lost one
    assert(repB.windows.sorted == both.toVector.sorted, repB.windows)
    assert(repB.pointer.generation == 2L && repB.previousPointer.contains(repA.pointer))
    val pointer = target.currentPointer.toOption.get.getOrElse(fail("no pointer after F1 run B"))
    assert(pointer == repB.pointer && pointer.runId == f1B.runId, pointer)

    // ---- the graph still holds Mo's lost window, tagged with run A
    val dropped = "m_" + W2.startYear + "_" + W2.endYear + "_"
    val kept = "m_" + W1.startYear + "_" + W1.endYear + "_"
    val moProps = target.node(mo).getOrElse(fail("Mo is not in the graph")).properties
    assert(
      moProps.get(dropped + "runId").contains(PropValue.Text(f1A.runId)),
      moProps.get(dropped + "runId")
    )
    assert(
      moProps.get(kept + "runId").contains(PropValue.Text(f1B.runId)),
      moProps.get(kept + "runId")
    )
    assert(
      moProps.get("prov_runId").contains(PropValue.Text(f1B.runId)),
      "node-level run ID is B's"
    )
    assert(moProps.keySet.exists(_.startsWith(dropped + "publicationCount")), moProps.keySet)
    val patProps = target.node(pat).get.properties
    assert(patProps.get(dropped + "runId").contains(PropValue.Text(f1B.runId)))
    assert(patProps.get(kept + "runId").contains(PropValue.Text(f1B.runId)))
    assert(
      target.node(oz).get.properties.get(dropped + "runId").contains(PropValue.Text(f1B.runId))
    )
    assert(target.node(ned).get.properties.get(dropped + "runId").isEmpty, "Ned never had W2")

    // ---- the deletion plan lists exactly the m_ properties run B no longer produces
    val notProperties = Set("researcherId", "window", "provenance", "windowKey")
    def propertyOf(column: String): String =
      if column == "maximumTeamWorkIds" then "maximumTeamWorkIdsJson" else column
    def metricProps(t: Map[String, SparkTable], id: String): Set[String] =
      t("metrics/researcher").rows.filter(str(_, "researcherId") == id).flatMap { r =>
        val w = "m_" + windowOf(str(r, "windowKey")).startYear + "_" +
          windowOf(str(r, "windowKey")).endYear + "_"
        val columns = r.schema.fieldNames.toVector.filterNot(notProperties).filter(c =>
          !r.isNullAt(r.fieldIndex(c))
        )
        columns.map(c => w + propertyOf(c)) ++ Vector(w + "presentOptionalJson", w + "runId")
      }.toSet
    val moLost = metricProps(tA, mo).filter(_.startsWith(dropped))
    assert(moLost.contains(dropped + "runId") && moLost.contains(dropped + "publicationCount"))
    assert(moLost.size >= 18, moLost.size)
    val expected: Map[String, Set[String]] = ids.values.toVector.map { id =>
      id -> (metricProps(tA, id) -- metricProps(tB, id))
    }.filter(_._2.nonEmpty).toMap
    val planned =
      repB.deletionPlan.propertyRemovals.map(p => p.id -> p.properties.map(_.name).toSet).toMap
    planned.toVector.sortBy(_._1).foreach((id, ns) =>
      info(s"F1 planned removal on $id (${ns.size}): ${ns.toVector.sorted.mkString(", ")}")
    )
    assert(planned == expected, (planned, expected))
    assert(planned.get(mo).contains(moLost), (planned.get(mo), moLost))
    assert(planned(mo).contains(dropped + "runId"), "the lost window's run ID is a planned removal")
    // nothing of a window that B still produces for the researcher is planned as a whole, and the
    // lost window is Mo's alone
    assert(!planned.getOrElse(pat, Set.empty).contains(dropped + "runId"))
    assert(!planned.getOrElse(oz, Set.empty).contains(dropped + "runId"))
    assert(!planned.contains(ned), "Ned loses nothing")
    // each planned removal carries the hash of the value the graph holds, and removes nothing yet
    repB.deletionPlan.propertyRemovals.foreach { p =>
      val node = target.node(p.id).getOrElse(fail(s"${p.id} not in the graph"))
      p.properties.foreach { rp =>
        assert(node.propertyHashes.get(rp.name).contains(rp.valueHash), rp.name)
        assert(node.properties.contains(rp.name), s"${rp.name} was removed directly")
      }
    }
    // the A-only relationship (Mo-Pat in the second window) is planned for deletion, still held,
    // and nodes are never planned for deletion
    def edgeIds(t: Map[String, SparkTable]) = t("edges/coauthor").rows.map(str(_, "edgeId")).toSet
    val aOnly = edgeIds(tA) -- edgeIds(tB)
    val moPatW2 = tA("edges/coauthor").rows.filter { r =>
      str(r, "windowKey") == W2.key && Set(str(r, "researcherA"), str(r, "researcherB")) == Set(
        mo,
        pat
      )
    }.map(str(_, "edgeId"))
    assert(moPatW2.size == 1 && aOnly == moPatW2.toSet, (aOnly, moPatW2))
    assert(repB.deletionPlan.edgeDeletions.map(_.id).toSet == aOnly)
    assert(repB.deletionPlan.nodeDeletions.isEmpty)
    val staleEdge = target.edge(moPatW2.head).getOrElse(fail("the A-only edge is gone"))
    assert(staleEdge.properties.get("prov_runId").contains(PropValue.Text(f1A.runId)))
    assert(target.inventory.toOption.get.nodes.keySet == afterA.nodes.keySet)

    // ---- the read port after B
    val exec = new InMemoryGraphQueryExecutor(target, readerConnection)
    val port = ExecutorGraphReadPort.open(exec, DevBounded, RetryPolicy.NoWait)
      .getOrElse(fail("the read port did not open after F1 run B"))
    assert(port.pointer == pointer && port.pointer.generation == 2L, port.pointer)
    def rowsFor(id: String, wins: Set[String]) =
      tB("metrics/researcher").rows.filter(r =>
        str(r, "researcherId") == id && wins.contains(str(r, "windowKey"))
      )
    // Mo, without a window argument: only the first window (his own run-B window)
    val moAll = port.researcher(ResearcherLookup(mo))
    assert(moAll == Right(Some(viewOf(mo, rowsFor(mo, both), tB))), moAll)
    assert(moAll.toOption.get.get.metrics.map(_.window) == Vector(W1), moAll)
    // Mo, with the window argument: the lost window is not served (no metrics), run A's values do
    // not leak though the properties are in the graph
    val moW2 = port.researcher(ResearcherLookup(mo, Some(W2)))
    assert(moW2 == Right(Some(viewOf(mo, Vector.empty, tB))), moW2)
    assert(moW2.toOption.get.get.metrics.isEmpty, moW2)
    assert(port.researcher(ResearcherLookup(mo, Some(W1))) == moAll)
    // the others keep the window, with run B's values
    val patAll = port.researcher(ResearcherLookup(pat))
    assert(patAll == Right(Some(viewOf(pat, rowsFor(pat, both), tB))), patAll)
    assert(patAll.toOption.get.get.metrics.map(_.window) == Vector(W1, W2))
    val patW2 = port.researcher(ResearcherLookup(pat, Some(W2)))
    assert(patW2 == Right(Some(viewOf(pat, rowsFor(pat, Set(W2.key)), tB))), patW2)
    assert(patW2.toOption.get.get.metrics.map(_.window) == Vector(W2))
    val ozW2 = port.researcher(ResearcherLookup(oz, Some(W2)))
    assert(ozW2 == Right(Some(viewOf(oz, rowsFor(oz, Set(W2.key)), tB))), ozW2)
    assert(ozW2.toOption.get.get.metrics.map(_.window) == Vector(W2))
    assert(port.researcher(ResearcherLookup(ned)) == Right(Some(viewOf(
      ned,
      rowsFor(ned, both),
      tB
    ))))
    // the window itself is served (it is in the pointer's set): the typed refusal is not raised
    assert(moW2.isRight)

    // coauthors and the relationship: the A-only edge is not served, B's edges are
    val supportB = s"s3://$SparkBucket/$F1Prefix/$dirB/${manB.coauthorSupport.table.path}"
    val rowsB = tB("edges/coauthor").rows
    def viewsOf(id: String, w: YearWindow): Vector[CoauthorView] =
      val nameOf =
        tB("nodes/researchers").rows.map(r => str(r, "researcherId") -> str(r, "displayName")).toMap
      rowsB.filter(r =>
        str(r, "windowKey") == w.key && (str(r, "researcherA") == id || str(r, "researcherB") == id)
      ).map { r =>
        val other =
          if str(r, "researcherA") == id then str(r, "researcherB") else str(r, "researcherA")
        CoauthorView(other, nameOf(other), linkOf(r, supportB))
      }.sortBy(v => (-v.link.jointPublicationCount, v.coauthorId))
    assert(viewsOf(mo, W2).isEmpty && viewsOf(pat, W2).map(_.coauthorId) == Vector(oz))
    assert(port.coauthors(CoauthorsQuery(mo, W2)) == Right(Vector.empty[CoauthorView]))
    assert(port.coauthors(CoauthorsQuery(pat, W2)) == Right(viewsOf(pat, W2)))
    assert(port.coauthors(CoauthorsQuery(mo, W1)) == Right(viewsOf(mo, W1)))
    assert(viewsOf(mo, W1).map(_.coauthorId).toSet == Set(ned, pat))
    assert(port.coauthorEdge(CoauthorEdgeQuery(mo, pat, W2)) == Right(None))
    assert(port.neighbourhood(NeighbourhoodQuery(mo, W2)) == Right(Vector.empty[NeighbourView]))
    val moPatW1 = rowsB.filter(r =>
      str(r, "windowKey") == W1.key && Set(str(r, "researcherA"), str(r, "researcherB")) == Set(
        mo,
        pat
      )
    )
    assert(moPatW1.size == 1, "B dates F1B in the first window")
    assert(
      port.coauthorEdge(CoauthorEdgeQuery(mo, pat, W1)) ==
        Right(Some(CoauthorEdgeView(
          str(moPatW1.head, "researcherA"),
          str(moPatW1.head, "researcherB"),
          linkOf(moPatW1.head, supportB)
        )))
    )
    assert(manA.coauthorSupport.table.path == manB.coauthorSupport.table.path)

    // ---- D-35 m1: a load that has to write always stores a new generation and a fresh token.
    // Loading run A again over B rewrites A's records, so the pointer moves (B, g2) to (A, g3)
    // with a token that neither earlier pointer held. An unchanged rerun of A then writes nothing
    // and leaves that pointer as it is (the zero-call path).
    val attemptA2 = loadInto(srcA, tA, f1A)
    val repA2 = attemptA2.result.getOrElse(fail(s"F1 run A reload refused: ${attemptA2.result}"))
    assert(repA2.runId == f1A.runId && repA2.pointer.runId == f1A.runId, repA2.pointer)
    assert(repA2.pointer.generation == 3L, repA2.pointer)
    assert(repA2.previousPointer.contains(repB.pointer), repA2.previousPointer)
    assert(
      repA2.pointer.loadToken != repB.pointer.loadToken &&
        repA2.pointer.loadToken != repA.pointer.loadToken,
      "a load that writes gets a fresh token"
    )
    val writes = target.upsertCalls
    val pointerCallsBefore = target.pointerCalls
    val writeCallsBefore = target.writeCalls
    val attemptA3 = loadInto(srcA, tA, f1A)
    val repA3 = attemptA3.result.getOrElse(fail(s"F1 run A rerun refused: ${attemptA3.result}"))
    assert(repA3.pointer == repA2.pointer, (repA3.pointer, repA2.pointer))
    assert(target.upsertCalls == writes, "an unchanged rerun makes zero upserts")
    assert(target.pointerCalls == pointerCallsBefore, "an unchanged rerun makes zero pointer calls")
    assert(target.writeCalls == writeCallsBefore, "an unchanged rerun makes zero write calls")
    assert(repA3.pointerStep == PointerStep.AlreadyCurrent, repA3.pointerStep)
  }

  // ------------------------------------------------------------------ S3 Vectors (D-38 item 2)
  //
  // Phase 7 S4a pin: storage's vector run reader, manifest reader and summary decoder are fed
  // Spark's ACTUAL `load-manifests/s3vectors.json` and `semantic/summaries` Parquet (read by Spark
  // itself and turned into JSON rows exactly as the Neptune pin does: null stays null, a struct is
  // an object, an array is an array). No AWS client, no model call, no embedding.

  private val VectorBucket = "sc-m3-vectors"

  /** The document types this fixture's real run produces, and the index each one belongs to. The
    * fixture produces four of the five Spark document types (no `collaboration-path`: it has no
    * FOUND benchmark path); the production is asserted below from the data, not assumed.
    */
  private val ExpectedIndexes: Map[String, VectorIndexType] = Map(
    "researcher-profile" -> VectorIndexType.ResearcherProfile,
    "community" -> VectorIndexType.CollaborationCommunity,
    "paper" -> VectorIndexType.PaperAbstract,
    "collaboration-path" -> VectorIndexType.CollaborationPath,
    "topic" -> VectorIndexType.TopicInstitutionSummary
  )

  private def vectorLayoutFor(scope: RunScope): VectorLayout =
    VectorLayout.checked(VectorBucket, DeploymentEnvironment.Dev, scope)
      .fold(e => throw new IllegalArgumentException(e.message), identity)

  private lazy val vectorModel: EmbeddingModelIdentity =
    EmbeddingModels.of("test-embed-model", "v1", 8, EmbeddingDistanceMetric.Cosine)
      .fold(e => throw new IllegalStateException(e.message), identity)

  private lazy val vectorsJson: String = text(S3VectorsManifestReader.Path)

  private lazy val vectorsManifest =
    S3VectorsManifestReader.parse(vectorsJson) match
      case Right(x) => x
      case Left(e) => throw new IllegalStateException(s"storage refused Spark's s3vectors.json: $e")

  private lazy val summaryDf: DataFrame = readTable(S3VectorsManifestReader.SummariesTable)

  private lazy val summaryTable: SparkTable =
    SparkTable(summaryDf.schema, summaryDf.collect().toVector)

  private lazy val summaryJson: Vector[ujson.Obj] =
    summaryTable.rows.map(structJson(_, summaryTable.schema))

  private def summarySource(
      rows: Vector[ujson.Obj] = summaryJson
  ): InMemoryGraphRowSource =
    new InMemoryGraphRowSource(Map(S3VectorsManifestReader.SummariesTable -> rows))

  private lazy val vectorRoot: S3Location =
    S3Location.parse(run.outputDir).fold(e => throw new IllegalStateException(e.message), identity)

  private def readVectors(
      rows: InMemoryGraphRowSource,
      layout: VectorLayout = vectorLayoutFor(RunScope.Bounded),
      from: InMemoryObjectStore = source
  ): Either[StorageError, S3VectorsRun] =
    S3VectorsRunReader.read(from, rows, vectorRoot, layout)

  private lazy val vectorRun: S3VectorsRun =
    readVectors(summarySource()) match
      case Right(r) => r
      case Left(e) => throw new IllegalStateException(s"storage refused Spark's real run: $e")

  private def copyObj(o: ujson.Obj): ujson.Obj = ujson.read(ujson.write(o)).obj

  private def sparkType(r: ujson.Obj): String = r("documentType").str

  test("S4a pin: the real s3vectors.json is accepted: v3, COMPLETE, marker, bounded scope") {
    val m = vectorsManifest
    val h = m.header
    assert(h.manifestVersion == "spark-load-manifest-v3")
    assert(h.manifestVersion == SparkManifests.Version)
    assert(h.target == S3VectorsManifestReader.Target && h.target == "s3vectors")
    assert(h.runId == run.runId)
    assert(h.outputRoot == run.outputDir)
    assert(h.runScope == RunScope.Bounded)
    assert(h.runScope == vectorLayoutFor(RunScope.Bounded).runScope)
    assert(h.runStatus == SparkManifests.Complete && h.loadable)
    assert(
      h.completionMarker == "_RUN_SUCCESS" && h.completionMarker == SparkAnalytics.CompletionMarker
    )
    assert(h.requiresCompletionMarker)
    assert(realFiles.contains("_RUN_SUCCESS"), "Spark wrote the marker the manifest names")
    assert(m.snapshotId == Snapshot)
    assert(m.summaryFormatVersion == Summaries.FormatVersion)
    assert(m.keyBoundMetadataColumns == Summaries.KeyBoundMetadataColumns)
    assert(m.overwrittenMetadataColumns == Summaries.OverwrittenMetadataColumns)
    assert(m.summaries.name == "semantic/summaries" && m.summaries.path == "semantic/summaries")
    assert(m.summaries.schemaVersion == Summaries.SchemaVersion)
    assert(h.tables == Vector(m.summaries))
    assert(m.summaries.rowCount == summaryTable.rows.size.toLong)
    assert(m.summaries.rowCount == summaryDf.count())
    assert(m.summaries.rowCount > 0L, "the fixture produces summaries")
  }

  test("S4a pin: every real summary row decodes: zero rejects, count == manifest == Spark") {
    val rows = summarySource()
    val r = readVectors(rows) match
      case Right(x) => x
      case Left(e) => fail(s"storage refused Spark's real run (s3vectors): $e")
    assert(rows.reads.toVector == Vector("semantic/summaries"))
    assert(r.summaries.rejectedTotal == 0, r.summaries.rejected)
    assert(r.summaries.rejected.isEmpty)
    val sparkCount = summaryTable.rows.size
    assert(r.summaries.records.size == sparkCount)
    assert(r.summaries.records.size.toLong == r.manifest.summaries.rowCount)
    assert(r.manifest.header.runId == run.runId)
    info(
      "document types and rows: " + summaryTable.rows.groupBy(str(_, "documentType"))
        .map((k, v) => s"$k=${v.size}").toVector.sorted.mkString(", ") + s" (total $sparkCount)"
    )
  }

  test("S4a pin: each accepted summaryId is Spark's verbatim, under the expected index type") {
    val sparkIds = summaryTable.rows.map(str(_, "summaryId"))
    assert(sparkIds.distinct.size == sparkIds.size, "Spark's keys are unique")
    val recs = vectorRun.summaries.records
    assert(recs.map(_.summaryId).toSet == sparkIds.toSet)
    assert(recs.map(_.vectorKey).toSet == sparkIds.toSet, "the vector key is the summaryId")
    val sparkTypeOf =
      summaryTable.rows.map(r => str(r, "summaryId") -> str(r, "documentType")).toMap
    recs.foreach { x =>
      assert(x.documentType == sparkTypeOf(x.summaryId), x.summaryId)
      assert(x.indexType == ExpectedIndexes(sparkTypeOf(x.summaryId)), x.summaryId)
    }
    // Which of the five Spark document types the fixture really produces: four. The fixture has no
    // FOUND benchmark path, so Spark writes no `collaboration-path` document; that type is NOT
    // covered by real data here (only by the mapping check below), and none is faked.
    val produced = sparkTypeOf.values.toSet
    assert(produced == ExpectedIndexes.keySet - "collaboration-path", s"fixture produced $produced")
    assert(recs.map(
      _.indexType
    ).toSet == VectorIndexType.values.toSet - VectorIndexType.CollaborationPath)
    assert(
      VectorIndexType.forDocumentType("collaboration-path") == Right(
        VectorIndexType.CollaborationPath
      )
    )
    // The five index names of the bounded dev deployment are distinct.
    val layout = vectorLayoutFor(RunScope.Bounded)
    assert(layout.allIndexes.map(_.name).distinct.size == 5)
    recs.foreach(x => assert(layout.indexName(x.indexType).endsWith("-dev-bounded")))
  }

  test("S4a pin: Parquet edge cases arrive as the decoder expects") {
    val m = vectorsManifest
    val schema = summaryTable.schema
    assert(schema.fieldNames.toSet == SummaryColumns.All, schema.fieldNames.toVector)
    assert(schema("evidenceIds").dataType.isInstanceOf[ArrayType])
    assert(schema("provenance").dataType.isInstanceOf[StructType])
    assert(schema("windowKey").nullable, "Parquet windowKey is nullable")
    summaryJson.foreach { r =>
      val t = sparkType(r)
      val id = r("summaryId").str
      ExpectedIndexes(t) match
        case VectorIndexType.PaperAbstract | VectorIndexType.TopicInstitutionSummary =>
          assert(r("windowKey") == ujson.Null, s"$t $id: windowKey must be a Parquet null")
        case _ =>
          assert(r("windowKey").strOpt.exists(_.nonEmpty), s"$t $id: windowKey must be present")
      assert(r("evidenceIds").arrOpt.isDefined, s"$id evidenceIds is an array")
      assert(r("evidenceIds").arr.forall(_.strOpt.exists(_.nonEmpty)), s"$id evidence items")
      val p = r("provenance").objOpt.getOrElse(fail(s"$id provenance is not an object"))
      assert(p("contentHash").str == r("textHash").str, id)
      assert(p("runId").str == m.header.runId && p("snapshot").str == m.snapshotId, id)
      assert(r("runId").str == m.header.runId && r("runId").str == run.runId, id)
      assert(r("snapshotId").str == m.snapshotId && r("snapshotId").str == Snapshot, id)
    }
    // Decoded records carry the same window and evidence as the raw rows, per summaryId.
    val byId = summaryJson.map(r => r("summaryId").str -> r).toMap
    vectorRun.summaries.records.foreach { x =>
      val raw = byId(x.summaryId)
      assert(x.windowKey == raw("windowKey").strOpt, x.summaryId)
      assert(x.evidenceIds == raw("evidenceIds").arr.map(_.str).toVector, x.summaryId)
      assert(x.runId == m.header.runId && x.snapshotId == m.snapshotId, x.summaryId)
    }
    val windows = vectorRun.summaries.records.flatMap(_.windowKey).toSet
    assert(windows.subsetOf(Set(W1.key, W2.key)), windows)
  }

  test("S4a pin: VectorMetadata of every real record is within 2 KB / 40 KB and holds no text") {
    val limits = VectorLimits.Default
    vectorRun.summaries.records.foreach { x =>
      val m = VectorMetadata.of(x, vectorModel) match
        case Right(v) => v
        case Left(e) => fail(s"${x.summaryId}: metadata refused: $e")
      assert(m.filterableBytes <= limits.maxFilterableMetadataBytes, x.summaryId)
      assert(m.totalBytes <= limits.maxTotalMetadataBytes, x.summaryId)
      assert(m.keyCount <= limits.maxMetadataKeys, x.summaryId)
      val json = ujson.write(m.toJson)
      assert(x.text.nonEmpty && !json.contains(x.text), s"${x.summaryId}: text is in the metadata")
      assert(!m.toJson.value.contains("text"), x.summaryId)
      assert(m.textHash == x.textHash && m.runId == run.runId, x.summaryId)
      assert(m.windowKey == x.windowKey && m.documentType == x.documentType, x.summaryId)
      assert(VectorMetadata.fromJson(m.toJson) == Right(m), x.summaryId)
    }
  }

  test("S4a pin D-05: a deployment of another runScope refuses the real run and reads no row") {
    val rows = summarySource()
    val e = readVectors(rows, vectorLayoutFor(RunScope.Full))
    e match
      case Left(m: StorageError.ScopeMismatch) =>
        assert(m.expected == "full" && m.recorded == "bounded", m)
      case other => fail(s"expected ScopeMismatch, got $other")
    assert(rows.reads.isEmpty, "a scope refusal reads no table")
    assert(vectorLayoutFor(RunScope.Full).indexName(VectorIndexType.PaperAbstract) !=
      vectorLayoutFor(RunScope.Bounded).indexName(VectorIndexType.PaperAbstract))
  }

  test("S4a pin: the real run without its _RUN_SUCCESS marker is refused and no row is read") {
    val rows = summarySource()
    val noMarker = sourceOf(realFiles - SparkAnalytics.CompletionMarker)
    val e = readVectors(rows, from = noMarker)
    assert(e.left.exists(_.isInstanceOf[StorageError.NotLoadable]), e.toString)
    assert(rows.reads.isEmpty)
  }

  test("S4a pin: negative controls on the real rows: a changed key, text, count or duplicate") {
    val m = vectorsManifest
    val rows = summaryJson
    assert(rows.size >= 3)
    // a changed summaryId: exactly that row is rejected as KeyMismatch on summaryId
    val keyed = rows.map(copyObj)
    val badId = keyed.head("summaryId").str
    keyed.head("summaryId") = ujson.Str(badId + "x")
    val k = scholarchain.storage.vectors.SummaryDecoder.decode(m, keyed).getOrElse(fail("decode"))
    assert(k.rejectedTotal == 1 && k.records.size == rows.size - 1, k.rejected)
    assert(k.rejected.head.reason.code == RejectCode.KeyMismatch, k.rejected)
    assert(k.rejected.head.reason.column.contains("summaryId"), k.rejected)
    assert(!k.records.exists(_.summaryId == badId + "x"))
    // changed text: TextHashMismatch on textHash
    val texted = rows.map(copyObj)
    texted(1)("text") = ujson.Str(texted(1)("text").str + " tampered")
    val t = scholarchain.storage.vectors.SummaryDecoder.decode(m, texted).getOrElse(fail("decode"))
    assert(t.rejectedTotal == 1, t.rejected)
    assert(t.rejected.head.reason.code == RejectCode.TextHashMismatch, t.rejected)
    // a missing row: the count no longer matches the manifest
    val short = scholarchain.storage.vectors.SummaryDecoder.decode(m, rows.tail)
    assert(short.left.exists(_.isInstanceOf[StorageError.IntegrityFailure]), short)
    // a duplicated row: the whole table is refused
    val dup = scholarchain.storage.vectors.SummaryDecoder.decode(
      m.copy(summaries = m.summaries.copy(rowCount = rows.size.toLong + 1)),
      rows :+ copyObj(rows.head)
    )
    assert(dup.left.exists(_.isInstanceOf[StorageError.Invalid]), dup)
    // a run ID that is not the manifest's: RunMismatch on runId
    val other = rows.map(copyObj)
    other(2)("runId") = ujson.Str("run-other")
    val o = scholarchain.storage.vectors.SummaryDecoder.decode(m, other).getOrElse(fail("decode"))
    assert(
      o.rejectedTotal == 1 && o.rejected.head.reason.code == RejectCode.RunMismatch,
      o.rejected
    )
    assert(o.rejected.head.reason.column.contains("runId"), o.rejected)
  }

  // Registered last (AnyFunSuite runs tests in registration order); afterAll repeats the restore
  // idempotently when an earlier test aborts the suite.
  test("the test s3a file system is removed from the shared session: original values restored") {
    assert(run.status == "COMPLETE")
    val (before, changed) = s3aSaved.getOrElse(fail("the s3a install was not recorded"))
    assert(changed.contains("fs.s3a.impl"), changed)
    assert(changed.contains(TestS3aLocalFs.RootKey), changed)
    val conf = spark.sparkContext.hadoopConfiguration
    assert(conf.get("fs.s3a.impl") == classOf[TestS3aLocalFs].getName, "installed before cleanup")
    assert(restoreS3a() == changed)
    changed.foreach(k => assert(Option(conf.get(k)) == before.get(k), k))
    assert(conf.get(TestS3aLocalFs.RootKey) == null)
    assert(conf.get("fs.s3a.impl") != classOf[TestS3aLocalFs].getName)
    info(s"restored keys: ${changed.mkString(", ")}")
  }
