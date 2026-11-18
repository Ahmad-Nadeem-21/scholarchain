package scholarchain.tests.contracts

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.col
import org.apache.spark.sql.types.{ArrayType, DataType, MapType, StructType}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.exceptions.TestFailedException
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigValues, Settings, VectorLoadSettings}
import scholarchain.core.ids.ContentHash
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{
  AnswerClaim,
  CollaborationMetric,
  EmbeddingDistanceMetric,
  EvidenceBundle,
  EvidenceItem,
  EvidenceType,
  Institution,
  MatchCandidateType,
  MatchOutcome,
  Provenance,
  RecordKind,
  RunScope,
  SourceType,
  Topic,
  VerificationStatus,
  YearWindow
}
import scholarchain.core.modelcall.{
  DeterministicTextEmbedder,
  EmbeddingModelIdentity,
  ModelCallError
}
import scholarchain.rag.embedding.PinnedQueryEmbedder
import scholarchain.rag.retrieval.{SemanticRequest, SemanticRetrieval, SemanticRetriever}
import scholarchain.rag.semantic.{SemanticContextBounds, SemanticContextItem}
import scholarchain.rag.verify.MetricGuard
import scholarchain.er.model.MatchPath
import scholarchain.spark.{RunOutcome, SparkAnalytics}
import scholarchain.spark.config.{EffectiveConfig, PathQuery}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{InMemoryDynamoStore, LedgerLayout, RetryPolicy, TableDef}
import scholarchain.storage.neptune.{CredentialRef, GraphRowSource, InMemoryGraphRowSource}
import scholarchain.storage.s3.{
  InMemoryObjectStore,
  KeyLayout,
  ListPage,
  ObjectHead,
  ObjectRef,
  ObjectStore,
  ObjectStoreLimits,
  ObjectStoreSummaryTextCheck,
  PutOutcome,
  S3LoadReport,
  S3RunLoader,
  StoredObject,
  SummaryTextWriter
}
import scholarchain.storage.vectors.{
  DynamoVectorLoadLedger,
  DeadLetter,
  DynamoVectorPointerReader,
  EmbeddingModels,
  EmbeddingWorkItem,
  EmbeddingWorkQueue,
  EnqueueResult,
  ExecutorVectorQueryPort,
  InMemoryEmbeddingWorkQueue,
  InMemoryVectorIndexAdmin,
  InMemoryVectorQueryExecutor,
  InMemoryVectorStore,
  ObjectStoreEmbeddingTextSource,
  QueueConfig,
  QueueDepth,
  ReadOnlyVectorConnection,
  ReceiptHandle,
  ReceivedWork,
  S3VectorsRunLoader,
  S3VectorsSummaryTexts,
  VectorIndexSpec,
  VectorIndexType,
  VectorLayout,
  VectorLimits,
  VectorLoadAttempt,
  VectorLoadRecord,
  VectorLoadReport,
  VectorQuery,
  VectorQueryBounds,
  VectorQueryResult,
  VectorReaderCredential,
  VectorRunPointer
}
import scholarchain.tests.support.{MrFixture, SparkLocal, SparkPipelineFixture, TestS3aLocalFs}
import scholarchain.tests.support.SparkPipelineFixture.*

/** Phase 7 D-40 item 3 (review-report-13 n5), test-engineer: ONE real Spark run (and a second one
  * that differs from it) goes through storage's S3 text writer, the vector loader and the vector
  * query port, with no hand-written manifest or row.
  *
  * The fixture is the cross-module one of `SparkStorageLoadContractSpec` (works, ER decisions, one
  * institution, one topic, two windows) plus THREE benchmark path queries, so Spark writes FOUND
  * paths and therefore `collaboration-path` summaries (the shared spec has no path query, so its
  * S4a pin covers four document types; this spec leaves that spec and its pinned counts alone).
  *
  * Chain under test (the entry points in `agent-report-24-storage-d40.md`):
  *   1. Spark writes the run to a genuine `s3a://` root (test-only local file system); its files
  *      are copied byte for byte into a source `InMemoryObjectStore`; the rows of
  *      `semantic/summaries` are read by Spark itself and turned into JSON rows;
  *   2. `S3RunLoader(..., Some(S3VectorsSummaryTexts(...)))` writes every summary text;
  *   3. `S3VectorsRunLoader` (`VectorLoadSettings(0)`, the real text check) loads the five indexes
  *      and advances the shared pointer;
  *   4. `ExecutorVectorQueryPort.open(...)` + `query(...)` read it back; every hit's `textRef`
  *      resolves in the text store to a text whose `ContentHash` is the hit's `textHash`.
  *
  * The five indexes are provisioned through the public admin fake (`adopt` of the `VectorIndexSpec`
  * of each index), because storage's test fixture `VectorFixtures.provision` is in
  * `modules/storage/src/test` and not on this project's classpath. No AWS, no SDK, no model.
  */
class SparkVectorLoadQueryContractSpec extends AnyFunSuite with BeforeAndAfterAll:
  private lazy val spark = SparkLocal.session
  private lazy val root: Path = MrFixture.tempDir("spark-vector-n5")

  private val SparkBucket = "sc-n5-spark-out"
  private val Prefix = "spark/out"
  private val W1 = YearWindow(2020, 2021)
  private val W2 = YearWindow(2022, 2023)
  private val WindowsA = s"${W1.key},${W2.key}"
  private val WindowsB = W1.key // run B drops the second window
  private val Buckets = Map(
    "SCHOLARCHAIN_RAW_BUCKET" -> "sc-n5-raw",
    "SCHOLARCHAIN_CURATED_BUCKET" -> "sc-n5-curated",
    "SCHOLARCHAIN_ARTIFACT_BUCKET" -> "sc-n5-artifacts"
  )
  private val TablePrefix = "sc-n5"
  private val VectorBucket = "sc-n5-vectors"

  private val T1 = "dblp:conf/n5/T1"
  private val T2 = "dblp:conf/n5/T2"
  private val T3 = "dblp:conf/n5/T3"
  private val T4 = "dblp:conf/n5/T4"
  private val TopicId = "openalex:T7"

  private val AllTypes =
    Set("researcher-profile", "community", "collaboration-path", "paper", "topic")

  /** Three benchmark queries, given as mention IDs (Spark resolves them to researchers). T1: Mo and
    * Ned coauthored (a direct path in window 1). T2/T1: Oz - Mo - Ned (two hops, depth bound 2).
    * T4: Mo and Pat coauthored in window 2 (a direct path in window 2; in window 1 they reach each
    * other through Ned).
    */
  private val Queries = Vector(
    PathQuery("q-short", m(T1, 1), m(T1, 2)),
    PathQuery("q-two-hops", m(T2, 2), m(T1, 2)),
    PathQuery("q-window-2", m(T4, 1), m(T4, 2))
  )

  // ------------------------------------------------------------------ the real Spark runs

  private def sparkValues(windows: String): ConfigValues =
    coreConfig(windows, 2, Buckets + ("SCHOLARCHAIN_RUN_SCOPE" -> "bounded"))

  /** Core configuration of the storage side: the same buckets, plus the store settings. */
  private lazy val storeValues: ConfigValues =
    coreConfig(
      WindowsA,
      2,
      Buckets ++ Map(
        "SCHOLARCHAIN_RUN_SCOPE" -> "bounded",
        "SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX" -> TablePrefix,
        "SCHOLARCHAIN_NEPTUNE_ENDPOINT" -> "neptune.n5.invalid:8182",
        "SCHOLARCHAIN_VECTOR_BUCKET" -> VectorBucket
      )
    )

  private lazy val lines: Lines =
    val mo = Slot("Mo Moss", "Mo Moss")
    val moAffiliated = Slot("Mo Moss", "Mo Moss", Vector("openalex:I7"))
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

  private def writeKind(kind: String, line: String): String =
    val dir = root.resolve("in").resolve("enrichment").resolve(kind)
      .resolve("dataset=openalex").resolve(s"snapshot=$Snapshot")
    Files.createDirectories(dir)
    Files.write(dir.resolve("part-r-00000"), (line + "\n").getBytes(UTF_8))
    Files.write(dir.resolve("_SUCCESS"), Array.emptyByteArray)
    root.resolve("in").resolve("enrichment").resolve(kind).toString

  private lazy val s3aRoot: Path = root.resolve("s3a-local")

  private lazy val baseSettings =
    val base =
      SparkPipelineFixture.write(root.resolve("in"), root.resolve("unused-out"), lines, Queries)
    base.copy(
      inputs = base.inputs.copy(
        institutions = Vector(writeKind("institutions", WireCodec.encode(institution))),
        topics = Vector(writeKind("topics", WireCodec.encode(topic)))
      ),
      outputRoot = s"s3a://$SparkBucket/$Prefix"
    )

  private def cfgFor(windows: String): EffectiveConfig =
    EffectiveConfig.of(baseSettings, sparkValues(windows)) match
      case Right(c) => c
      case Left(es) => throw new IllegalArgumentException(es.mkString("; "))

  @volatile private var s3aSaved: Option[(Map[String, String], Vector[String])] = None

  private def confMap(conf: Configuration): Map[String, String] =
    conf.iterator.asScala.map(e => e.getKey -> e.getValue).toMap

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

  private lazy val outcomeA: RunOutcome =
    val conf = spark.sparkContext.hadoopConfiguration
    val before = confMap(conf)
    TestS3aLocalFs.install(conf, s3aRoot)
    val after = confMap(conf)
    val changed = (before.keySet ++ after.keySet).filter(k => before.get(k) != after.get(k))
    s3aSaved = Some((before, changed.toVector.sorted))
    SparkAnalytics.run(spark, cfgFor(WindowsA))

  private lazy val outcomeB: RunOutcome =
    require(outcomeA.exitCode == 0, s"run A did not complete: ${outcomeA.status}")
    SparkAnalytics.run(spark, cfgFor(WindowsB))

  // ------------------------------------------------------------------ JSON rows from Spark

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

  private def windowOf(key: String): YearWindow =
    val parts = key.split("-")
    YearWindow(parts(0).toInt, parts(1).toInt)

  /** One real run: its output directory, the files Spark wrote (copied into a source store), and
    * the rows of `semantic/summaries` as Spark wrote them.
    */
  private final class Real(val out: RunOutcome):
    val dirName: String = SparkAnalytics.runDirName(out.runId)
    val key: String = s"$Prefix/$dirName"

    lazy val store: InMemoryObjectStore =
      val dir = s3aRoot.resolve(SparkBucket).resolve(Prefix).resolve(dirName)
      val s = new InMemoryObjectStore(Set(SparkBucket))
      val walk = Files.walk(dir)
      try
        walk.iterator.asScala.filter(Files.isRegularFile(_)).toVector.sortBy(_.toString).foreach {
          p =>
            val rel = dir.relativize(p).toString.replace('\\', '/')
            val put = ObjectRef.of(SparkBucket, s"$key/$rel")
              .flatMap(r =>
                s.putIfAbsent(r, Files.readAllBytes(p), "application/octet-stream", Map.empty)
              )
            assert(put.isRight, s"$rel: $put")
        }
      finally walk.close()
      s

    private lazy val df: DataFrame =
      spark.read.parquet(
        s3aRoot.resolve(SparkBucket).resolve(Prefix).resolve(dirName).resolve("semantic/summaries")
          .toUri.toString
      )

    lazy val rows: Vector[ujson.Obj] =
      val schema = df.schema
      df.collect().toVector.map(structJson(_, schema))

    lazy val rowSource: InMemoryGraphRowSource =
      new InMemoryGraphRowSource(Map("semantic/summaries" -> rows))

    lazy val byId: Map[String, ujson.Obj] = rows.map(r => r("summaryId").str -> r).toMap
    lazy val keys: Set[String] = byId.keySet
    lazy val types: Set[String] = rows.map(_("documentType").str).toSet
    def ofType(t: String): Vector[ujson.Obj] = rows.filter(_("documentType").str == t)
    def keysOf(t: String): Set[String] = ofType(t).map(_("summaryId").str).toSet
    lazy val windowKeys: Vector[String] = rows.flatMap(_("windowKey").strOpt).distinct.sorted

    def describe: String =
      rows.groupBy(_("documentType").str).map((k, v) => s"$k=${v.size}").toVector.sorted
        .mkString(", ") + s" (total ${rows.size})"

  private lazy val realA: Real = new Real(outcomeA)
  private lazy val realB: Real = new Real(outcomeB)

  // ------------------------------------------------------------------ one storage deployment

  private def right[A](e: Either[StorageError, A], what: String): A = e match
    case Right(a) => a
    case Left(err) => fail(s"$what: ${err.message}")

  private lazy val model: EmbeddingModelIdentity =
    EmbeddingModels.of("test-embed-model", "v1", 8, EmbeddingDistanceMetric.Cosine)
      .fold(e => throw new IllegalStateException(e.message), identity)

  private lazy val keyLayout: KeyLayout =
    val r =
      for
        st <- Settings.storage(storeValues)
        env <- Settings.environment(storeValues)
        sc <- Settings.runScope(storeValues)
      yield new KeyLayout(st, env, sc)
    r.fold(es => throw new IllegalArgumentException(es.mkString("; ")), identity)

  private lazy val ledgerLayout: LedgerLayout =
    val r =
      for
        st <- Settings.stores(storeValues).left.map(_.mkString("; "))
        env <- Settings.environment(storeValues).left.map(_.mkString("; "))
        sc <- Settings.runScope(storeValues).left.map(_.mkString("; "))
        l <- LedgerLayout.from(st, env, sc).left.map(_.toString)
      yield l
    r.fold(e => throw new IllegalArgumentException(e), identity)

  private lazy val ledgerTable: TableDef =
    ledgerLayout.runLedgerTable.fold(e => throw new IllegalStateException(e.toString), identity)

  private lazy val vectorLayout: VectorLayout =
    VectorLayout.checked(VectorBucket, ledgerLayout.environment, RunScope.Bounded)
      .fold(e => throw new IllegalArgumentException(e.message), identity)

  private lazy val readOnly: ReadOnlyVectorConnection =
    new ReadOnlyVectorConnection(
      VectorReaderCredential(
        CredentialRef.parse("arn:aws:iam::000000000000:role/sc-n5-vector-reader").toOption.get
      )
    )

  private lazy val bounds: VectorQueryBounds = VectorQueryBounds.of(50).toOption.get

  /** Fresh in-memory stores for one deployment: the five provisioned indexes (the public admin fake
    * stands in for Terraform), the vector store, the DynamoDB ledger and the ordinary-S3 text
    * target. Nothing is shared between deployments.
    */
  private final class Dep:
    val admin = new InMemoryVectorIndexAdmin(Set(VectorBucket))
    VectorIndexSpec.all(vectorLayout, model).foreach(s => admin.adopt(s.toInfo))
    val vectors =
      new InMemoryVectorStore(vectorLayout.allIndexes.toSet, model.dimension, VectorLimits.Default)
    val dynamo = new InMemoryDynamoStore(Set(ledgerTable))
    val ledger = new DynamoVectorLoadLedger(dynamo, ledgerLayout, RetryPolicy.NoWait)
    val textStore = new InMemoryObjectStore(Buckets.values.toSet)
    val embedder = new DeterministicTextEmbedder(model)
    val textCheck = new ObjectStoreSummaryTextCheck(textStore, keyLayout)

    def s3Load(r: Real, into: ObjectStore = textStore): Either[StorageError, S3LoadReport] =
      new S3RunLoader(
        r.store,
        into,
        keyLayout,
        Some(new S3VectorsSummaryTexts(r.store, r.rowSource, RunScope.Bounded))
      ).load(r.out.outputDir)

    def vectorLoad(
        r: Real,
        settings: VectorLoadSettings = VectorLoadSettings(0),
        rows: GraphRowSource = null,
        queue: () => EmbeddingWorkQueue = () => InMemoryEmbeddingWorkQueue.inProcess()
    ): VectorLoadAttempt =
      new S3VectorsRunLoader(
        r.store,
        if rows == null then r.rowSource else rows,
        vectorLayout,
        admin,
        vectors,
        embedder,
        dynamo,
        ledgerLayout,
        ledger,
        textCheck,
        RetryPolicy.NoWait,
        settings = settings,
        workQueue = queue
      ).load(r.out.outputDir)

    def pointers = new DynamoVectorPointerReader(dynamo, ledgerLayout, vectorLayout)
    def newExecutor() = new InMemoryVectorQueryExecutor(vectors, readOnly, model.metric)

    def open(e: InMemoryVectorQueryExecutor): Either[StorageError, ExecutorVectorQueryPort] =
      ExecutorVectorQueryPort.open(
        e,
        pointers,
        admin,
        vectorLayout,
        keyLayout,
        bounds,
        RetryPolicy.NoWait
      )

    def pointer(): VectorRunPointer =
      right(pointers.current(), "pointer read").getOrElse(fail("no shared pointer"))

  // deployment A: run A only
  private lazy val depA = new Dep
  private lazy val s3A: S3LoadReport = right(depA.s3Load(realA), "S3 load of run A")
  private lazy val vecA: VectorLoadAttempt =
    val _ = s3A
    depA.vectorLoad(realA)
  private lazy val vecAReport: VectorLoadReport = right(vecA.result, "vector load of run A")
  private lazy val execA = depA.newExecutor()
  private lazy val portA: ExecutorVectorQueryPort =
    val _ = vecAReport
    right(depA.open(execA), "open port over run A")

  // ------------------------------------------------------------------ query helpers

  private def vectorOf(text: String): Vector[Float] =
    DeterministicTextEmbedder.vectorFor(model, text, model.dimension)

  /** Every hit is this run's, resolves through the text store, and hashes as the metadata says. */
  private def checkServed(
      dep: Dep,
      r: Real,
      res: VectorQueryResult,
      texts: ObjectStore,
      expected: Set[String],
      ctx: String
  ): Unit =
    assert(res.runId == r.out.runId, ctx)
    assert(res.dropped.total == 0, s"$ctx: ${res.dropped}")
    assert(res.hits.size == expected.size, s"$ctx: ${res.hits.map(_.key)} vs $expected")
    assert(res.hits.map(_.key).toSet == expected, ctx)
    assert(expected.subsetOf(r.keys), s"$ctx: hits outside the run's summaryIds")
    res.hits.foreach { h =>
      val row = r.byId(h.key)
      assert(h.metadata.runId == r.out.runId, s"$ctx ${h.key}: metadata runId")
      assert(h.metadata.documentType == row("documentType").str, s"$ctx ${h.key}")
      assert(h.textRef == dep.textRefOf(h.key), s"$ctx ${h.key}: textRef is the stable key")
      val obj = texts.get(h.textRef, 1 << 20) match
        case Right(Some(o)) => o
        case other => fail(s"$ctx ${h.key}: textRef ${h.textRef.uri} does not resolve: $other")
      assert(
        ContentHash.of(obj.text) == h.metadata.textHash,
        s"$ctx ${h.key}: ContentHash.of(text) != hit textHash"
      )
      assert(h.metadata.textHash == row("textHash").str, s"$ctx ${h.key}: textHash is Spark's")
      assert(obj.text == row("text").str, s"$ctx ${h.key}: text is Spark's text")
    }

  extension (d: Dep)
    private def textRefOf(summaryId: String): ObjectRef =
      right(keyLayout.summaryText(summaryId), "summaryText key")

  /** Queries every document type the run produced with the embedding of one of its texts and checks
    * the answer. Returns the number of types queried.
    */
  private def readBackAllTypes(
      dep: Dep,
      r: Real,
      port: ExecutorVectorQueryPort,
      texts: ObjectStore
  ): Int =
    r.types.toVector.sorted.foreach { t =>
      val rowsT = r.ofType(t)
      assert(rowsT.size <= bounds.maxTopK, s"$t has more rows than the test's topK")
      val probe = rowsT.head
      val res = right(
        port.query(VectorQuery(t, vectorOf(probe("text").str), model, bounds.maxTopK)),
        s"query $t"
      )
      checkServed(dep, r, res, texts, r.keysOf(t), s"type $t")
      assert(res.hits.head.key == probe("summaryId").str, s"$t: the nearest hit is the probe text")
      assert(res.hits.head.distance < 1e-6, s"$t: distance ${res.hits.head.distance}")
    }
    r.types.size

  // ------------------------------------------------------------------ tests

  test(
    "n5 fixture: real run A is COMPLETE and its summaries cover all five document types, collaboration-path included"
  ) {
    assert(outcomeA.status == "COMPLETE", outcomeA.invariants.filter(_._2 > 0))
    assert(outcomeA.exitCode == 0)
    assert(realA.types == AllTypes, s"produced ${realA.types}: ${realA.describe}")
    val paths = realA.ofType("collaboration-path")
    assert(paths.nonEmpty, "the fixture must produce at least one collaboration-path summary")
    paths.foreach { r =>
      val id = r("summaryId").str
      assert(r("text").str.contains("shortest coauthorship path from"), id)
      assert(r("windowKey").strOpt.exists(realA.windowKeys.contains), id)
      assert(r("evidenceIds").arr.nonEmpty, id)
      assert(r("evidenceIds").arr.map(_.str).contains(r("entityId").str), s"$id cites its path ID")
    }
    assert(
      VectorIndexType.forDocumentType("collaboration-path") == Right(
        VectorIndexType.CollaborationPath
      )
    )
    info(s"run A document types and rows: ${realA.describe}")
    info(s"run A windows: ${realA.windowKeys.mkString(",")}")
  }

  test(
    "n5 fixture: run B (window 2 dropped) is a different COMPLETE run that still has collaboration-path"
  ) {
    assert(outcomeB.status == "COMPLETE", outcomeB.invariants.filter(_._2 > 0))
    assert(outcomeB.runId != outcomeA.runId, "the two runs must differ")
    assert(realB.windowKeys == Vector(W1.key), realB.windowKeys)
    assert(realB.types == AllTypes, s"run B produced ${realB.types}: ${realB.describe}")
    assert(realB.ofType("collaboration-path").nonEmpty)
    val onlyInA = realA.keys -- realB.keys
    assert(
      onlyInA.nonEmpty,
      "run A must hold summaryIds that run B does not (else the stale test is vacuous)"
    )
    info(s"run B document types and rows: ${realB.describe}; summaryIds only in A: ${onlyInA.size}")
  }

  test(
    "n5 S3 load writes every accepted summary's text: total == accepted rows; a rerun creates nothing"
  ) {
    val st = s3A.summaryTexts.getOrElse(fail("S3 load report has no summaryTexts"))
    val ids = realA.rows.map(_("summaryId").str).sorted
    assert(ids.size == realA.keys.size, "Spark's summaryIds are unique")
    assert(st.total == ids.size, st)
    assert(st.created == ids.size && st.unchanged == 0, st)
    assert(st.keys == ids.map(depA.textRefOf(_).key), "report keys are the stable summaryText keys")
    ids.foreach { id =>
      val o = depA.textStore.get(depA.textRefOf(id), 1 << 20) match
        case Right(Some(x)) => x
        case other => fail(s"$id: text object missing: $other")
      assert(o.text == realA.byId(id)("text").str, id)
      assert(ContentHash.of(o.text) == realA.byId(id)("textHash").str, id)
    }
    val writes = depA.textStore.writeCount
    val again =
      right(depA.s3Load(realA), "S3 load rerun").summaryTexts.getOrElse(fail("no summaryTexts"))
    assert(again.total == ids.size && again.created == 0 && again.unchanged == ids.size, again)
    assert(depA.textStore.writeCount == writes, "a rerun writes no object at all")
  }

  test(
    "n5 vector load with VectorLoadSettings(0) on the real run advances the shared pointer; real reject count is 0"
  ) {
    val rep = vecAReport
    assert(vecA.rejections.isEmpty, vecA.rejections)
    assert(
      rep.rejectedTotal == 0 && rep.rejected.isEmpty,
      s"real reject count: ${rep.rejectedTotal}: ${rep.rejected}"
    )
    assert(rep.runId == outcomeA.runId)
    assert(rep.counts.created == realA.rows.size, rep.counts)
    val p = depA.pointer()
    assert(p.runId == outcomeA.runId && p.generation == 1L, p.describe)
    assert(rep.pointer == p)
    assert(p.model == model)
    val rec = depA.ledger.get(outcomeA.runId) match
      case Right(Some(x)) => x
      case other => fail(s"no ledger record: $other")
    assert(rec.status == VectorLoadRecord.Loaded && rec.rejectedVectors == 0L, rec)
    info(s"real reject count = ${rep.rejectedTotal}; vectors created = ${rep.counts.created}")
  }

  test("n5 the pointer's windows equal the real run's window keys") {
    val _ = vecAReport
    val p = depA.pointer()
    assert(p.windows == realA.windowKeys, (p.windows, realA.windowKeys))
    assert(p.windows == Vector(W1.key, W2.key).sorted, p.windows)
  }

  test(
    "n5 read back through the query port: every document type, hits are this run's keys and every textRef resolves"
  ) {
    val n = readBackAllTypes(depA, realA, portA, depA.textStore)
    assert(n == 5, s"queried $n document types")
    assert(portA.pointer.runId == outcomeA.runId)
    // the windowed types, per window of the pointer
    val windowed = Vector("researcher-profile", "community", "collaboration-path")
    portA.pointer.windows.foreach { w =>
      windowed.foreach { t =>
        val expected =
          realA.ofType(t).filter(_("windowKey").strOpt.contains(w)).map(_("summaryId").str).toSet
        val res = right(
          portA.query(
            VectorQuery(
              t,
              vectorOf(realA.ofType(t).head("text").str),
              model,
              bounds.maxTopK,
              window = Some(windowOf(w))
            )
          ),
          s"query $t $w"
        )
        checkServed(depA, realA, res, depA.textStore, expected, s"$t in $w")
        assert(res.hits.forall(_.metadata.windowKey.contains(w)), s"$t in $w")
      }
    }
    assert(
      realA.ofType("collaboration-path").exists(_("windowKey").strOpt.contains(W2.key)),
      "run A has a window-2 collaboration-path (so the window-2 query above is not empty)"
    )
  }

  test(
    "n5 a well-formed window outside the pointer's set is WindowNotServed with zero executor queries"
  ) {
    val _ = vecAReport
    val e = depA.newExecutor()
    val port = right(depA.open(e), "open")
    assert(e.queryCalls == 0, "open sends no vector query")
    val outside = YearWindow(1990, 1994)
    assert(!port.pointer.windows.contains(outside.key))
    Vector("researcher-profile", "community", "collaboration-path").foreach { t =>
      val r = port.query(VectorQuery(t, vectorOf("anything"), model, 5, window = Some(outside)))
      assert(
        r == Left(StorageError.WindowNotServed(
          outside.key,
          outcomeA.runId,
          Vector(W1.key, W2.key)
        )),
        s"$t: $r"
      )
    }
    assert(e.queryCalls == 0, s"the refusals sent ${e.queryCalls} executor queries")
    // control: an in-set window is answered by exactly one executor query
    val ok = port.query(VectorQuery("community", vectorOf("anything"), model, 5, window = Some(W2)))
    assert(ok.isRight, ok)
    assert(e.queryCalls == 1, e.queryCalls)
  }

  test(
    "n5 vector load without the S3 text load: pointer not advanced, ledger FAILED at check-summary-text"
  ) {
    val d = new Dep // fresh stores: no text object, no pointer
    val att = d.vectorLoad(realA)
    assert(att.result.isLeft, s"the load must not complete without texts: ${att.result}")
    assert(att.result.left.exists(_.isInstanceOf[StorageError.NotFound]), att.result)
    assert(right(d.pointers.current(), "pointer read").isEmpty, "the pointer must not advance")
    val rec = d.ledger.get(outcomeA.runId) match
      case Right(Some(x)) => x
      case other => fail(s"no ledger record: $other")
    assert(rec.status == VectorLoadRecord.Failed, rec)
    assert(rec.lastFailure.map(_.step).contains("check-summary-text"), rec.lastFailure)
    assert(d.open(d.newExecutor()).left.exists(_.isInstanceOf[StorageError.NoCurrentRun]))
    // recovery: the S3 text load, then the same vector load, completes and advances the pointer
    right(d.s3Load(realA), "S3 load")
    val second = right(d.vectorLoad(realA).result, "vector load after the text load")
    assert(second.pointer.runId == outcomeA.runId && second.rejectedTotal == 0)
    assert(d.pointer().runId == outcomeA.runId)
    val rec2 = d.ledger.get(outcomeA.runId).toOption.flatten.getOrElse(fail("no record"))
    assert(rec2.status == VectorLoadRecord.Loaded, rec2)
  }

  test(
    "n5 run B after run A serves only B's keys: summaryIds only in A are never served; its window 2 is refused"
  ) {
    val d = new Dep
    right(d.s3Load(realA), "S3 load A")
    right(d.vectorLoad(realA).result, "vector load A")
    assert(d.pointer().runId == outcomeA.runId)
    right(d.s3Load(realB), "S3 load B")
    val repB = right(d.vectorLoad(realB).result, "vector load B")
    assert(repB.rejectedTotal == 0, repB.rejected)
    val p = d.pointer()
    assert(p.runId == outcomeB.runId && p.generation == 2L, p.describe)
    assert(p.windows == realB.windowKeys && p.windows == Vector(W1.key), p.windows)
    val onlyInA = realA.keys -- realB.keys
    assert(onlyInA.nonEmpty)
    // the indexes still hold A's other vectors (nothing was deleted): the plan proposes exactly them
    assert(
      repB.deletionPlan.deletions.map(_.key).toSet == onlyInA,
      "stale vectors are present in the indexes"
    )
    assert(repB.deletionPlan.deletions.forall(_.storedRunId.contains(outcomeA.runId)))

    val e = d.newExecutor()
    val port = right(d.open(e), "open after B")
    assert(port.pointer.runId == outcomeB.runId)
    readBackAllTypes(d, realB, port, d.textStore)
    // no type, and no window, ever returns a key that only A has
    realB.types.foreach { t =>
      val res = right(
        port.query(VectorQuery(
          t,
          vectorOf(realA.ofType(t).head("text").str),
          model,
          bounds.maxTopK
        )),
        s"query $t"
      )
      assert(res.hits.forall(h => !onlyInA.contains(h.key)), s"$t served a key of run A only")
      assert(res.hits.forall(_.metadata.runId == outcomeB.runId), t)
      assert(res.dropped.total == 0, res.dropped)
    }
    // window 2 existed in A only
    val before = e.queryCalls
    val refused =
      port.query(VectorQuery("collaboration-path", vectorOf("x"), model, 5, window = Some(W2)))
    assert(
      refused == Left(StorageError.WindowNotServed(W2.key, outcomeB.runId, Vector(W1.key))),
      refused
    )
    assert(e.queryCalls == before, "WindowNotServed sends no query")
  }

  // ------------------------------------------------------------------ negative controls

  /** Serves the real store, but the one `victim` object reads back changed (or missing). */
  private final class DamagedStore(inner: ObjectStore, victim: ObjectRef, drop: Boolean)
      extends ObjectStore:
    def limits: ObjectStoreLimits = inner.limits
    def putIfAbsent(
        ref: ObjectRef,
        bytes: Array[Byte],
        contentType: String,
        userMetadata: Map[String, String]
    ): Either[StorageError, PutOutcome] = inner.putIfAbsent(ref, bytes, contentType, userMetadata)
    def head(ref: ObjectRef): Either[StorageError, Option[ObjectHead]] = inner.head(ref)
    def get(ref: ObjectRef, maxBytes: Long): Either[StorageError, Option[StoredObject]] =
      inner.get(ref, maxBytes).map {
        case Some(o) if ref.uri == victim.uri =>
          if drop then None else Some(StoredObject(o.head, (o.text + " tampered").getBytes(UTF_8)))
        case other => other
      }
    def list(
        bucket: String,
        prefix: String,
        continuation: Option[String],
        pageSize: Int
    ): Either[StorageError, ListPage] = inner.list(bucket, prefix, continuation, pageSize)

  test(
    "n5 negative control: a changed or missing text object makes the textRef/textHash check fail"
  ) {
    val _ = vecAReport
    val t = "paper"
    val probe = realA.ofType(t).head
    val res = right(
      portA.query(VectorQuery(t, vectorOf(probe("text").str), model, bounds.maxTopK)),
      "query paper"
    )
    checkServed(depA, realA, res, depA.textStore, realA.keysOf(t), "control") // passes undamaged
    val victim = depA.textRefOf(probe("summaryId").str)
    val changed = intercept[TestFailedException] {
      checkServed(
        depA,
        realA,
        res,
        new DamagedStore(depA.textStore, victim, drop = false),
        realA.keysOf(t),
        "changed"
      )
    }
    assert(changed.getMessage.contains("ContentHash.of(text) != hit textHash"), changed.getMessage)
    val missing = intercept[TestFailedException] {
      checkServed(
        depA,
        realA,
        res,
        new DamagedStore(depA.textStore, victim, drop = true),
        realA.keysOf(t),
        "missing"
      )
    }
    assert(missing.getMessage.contains("does not resolve"), missing.getMessage)
    // a hit set that misses one key, or serves an extra one, is also caught
    val wrongSet = intercept[TestFailedException] {
      checkServed(depA, realA, res, depA.textStore, realA.keysOf(t) + "extra", "set")
    }
    assert(wrongSet.getMessage.contains("vs"), wrongSet.getMessage)
  }

  // ------------------------------------------------------------------ Phase 8 step 4: the rag pin
  //
  // Tasks 3 and 4 of the Phase 8 step 4 work order. The same real Spark run A goes through the S3
  // text loader, the (queue-driven) vector loader, the query port and rag's `SemanticRetriever`;
  // then a real profile hit is used as the only evidence of a metric claim for rag's MetricGuard.
  // Tests are named "p8 ...". Registered before the last test, which removes the s3a file system.

  private lazy val ctxBounds: SemanticContextBounds =
    SemanticContextBounds.of(50, 20000, 400000, 20000).fold(p => fail(p.mkString("; ")), identity)

  private val TopicIdFormat = "^openalex:T\\d+$".r

  private def topicsOf(row: ujson.Obj): Set[String] =
    row("evidenceIds").arr.map(_.str).filter(TopicIdFormat.matches(_)).toSet

  private def retrieverFor(dep: Dep, port: ExecutorVectorQueryPort): SemanticRetriever =
    val pinned = PinnedQueryEmbedder.of(new DeterministicTextEmbedder(model), model)
      .fold(m => fail(m.message), identity)
    new SemanticRetriever(
      pinned,
      port,
      new ObjectStoreEmbeddingTextSource(dep.textStore),
      ctxBounds
    )

  private def retrieve(
      ret: SemanticRetriever,
      question: String,
      documentType: String,
      topics: Vector[String] = Vector.empty
  ): SemanticRetrieval =
    ret.retrieve(SemanticRequest(question, documentType, bounds.maxTopK, topics))
      .fold(e => fail(s"${e.stage}: ${e.message}"), identity)

  test(
    "p8 rag pin: SemanticRetriever over the real run serves each item's Spark text through its textRef"
  ) {
    val _ = vecAReport
    val ret = retrieverFor(depA, portA)
    var items = 0
    AllTypes.toVector.sorted.foreach { t =>
      val rows = realA.ofType(t)
      val first = rows.minBy(_("summaryId").str)
      // not the stored text itself: an exact match is tested on its own below
      val res = retrieve(ret, "Context for this question: " + first("text").str, t)
      assert(res.runId == outcomeA.runId, t)
      assert(res.hitsReturned == rows.size, s"$t: ${res.hitsReturned} hits for ${rows.size} rows")
      assert(res.dropped.total == 0 && res.context.refused.isEmpty, s"$t: ${res.context.refused}")
      assert(res.context.omittedByBounds == 0, t)
      assert(res.context.items.map(_.summaryId).toSet == realA.keysOf(t), t)
      assert(res.context.embeddingModel == model.fingerprint)
      res.context.items.foreach { i =>
        val row = realA.byId(i.summaryId)
        assert(i.text == row("text").str, s"$t ${i.summaryId}: item text is Spark's text")
        assert(!i.truncated, i.summaryId)
        assert(ContentHash.of(i.text) == i.textHash, s"${i.summaryId}: text hashes to textHash")
        assert(i.textHash == row("textHash").str, s"${i.summaryId}: textHash is Spark's")
        assert(i.textRef == depA.textRefOf(i.summaryId).uri, s"${i.summaryId}: textRef")
        val stored = depA.textStore.get(depA.textRefOf(i.summaryId), 1 << 20) match
          case Right(Some(o)) => o.text
          case other => fail(s"${i.summaryId}: textRef does not resolve: $other")
        assert(stored == i.text, s"${i.summaryId}: the S3 object is the item text")
        assert(i.usage == "CONTEXT_ONLY" && res.context.usage == "CONTEXT_ONLY")
        assert(i.runId == outcomeA.runId && i.embeddingModel == model.fingerprint)
        assert(i.documentType == t && i.entityId == row("entityId").str)
        assert(i.window == row("windowKey").strOpt, s"${i.summaryId}: window")
        items += 1
      }
    }
    assert(items == realA.rows.size, s"$items items for ${realA.rows.size} rows")
    info(s"p8: $items items across ${AllTypes.size} document types, all textRefs resolved")
  }

  AllTypes.toVector.sorted.foreach { t =>
    test(
      s"p8 rag pin: a hit whose text is the question itself (distance 0) is served, not refused: $t"
    ) {
      val _ = vecAReport
      val first = realA.ofType(t).minBy(_("summaryId").str)
      val id = first("summaryId").str
      val raw = right(
        portA.query(VectorQuery(t, vectorOf(first("text").str), model, bounds.maxTopK)),
        s"query $t"
      )
      assert(raw.hits.head.key == id, s"$t: the exact match is the nearest hit")
      val res = retrieve(retrieverFor(depA, portA), first("text").str, t)
      assert(
        res.context.refused.isEmpty,
        s"$t: refused ${res.context.refused}; raw port distance of the exact match: ${raw.hits.head.distance}"
      )
      assert(res.context.items.headOption.map(_.summaryId).contains(id), t)
      assert(res.context.items.head.text == first("text").str)
    }
  }

  test(
    "p8 rag pin: the model fingerprint is stored with the pointer and every vector, and pinned"
  ) {
    val _ = vecAReport
    assert(depA.pointer().model == model)
    AllTypes.foreach { t =>
      val res = right(
        portA.query(VectorQuery(
          t,
          vectorOf(realA.ofType(t).head("text").str),
          model,
          bounds.maxTopK
        )),
        s"query $t"
      )
      assert(res.hits.size == realA.ofType(t).size, t)
      res.hits.foreach { h =>
        assert(h.metadata.embeddingModelId == model.modelId, s"${h.key}: stored model id")
        assert(h.metadata.embeddingModelVersion == model.modelVersion, s"${h.key}: stored version")
      }
    }
    val other = right(
      EmbeddingModels.of(model.modelId, "v2", model.dimension, model.metric),
      "other model"
    )
    // the pinned embedder refuses another model version
    assert(PinnedQueryEmbedder.of(new DeterministicTextEmbedder(other), model).isLeft)
    // the port refuses a query vector of another model, and sends no query for it
    val e = depA.newExecutor()
    val port = right(depA.open(e), "open")
    val refused = port.query(
      VectorQuery(
        "paper",
        DeterministicTextEmbedder.vectorFor(other, "x", other.dimension),
        other,
        5
      )
    )
    assert(refused.isLeft, refused)
    assert(e.queryCalls == 0, "a query vector of another model sends no executor query")
    assert(DeterministicTextEmbedder.vectorFor(other, "x", other.dimension) != vectorOf("x"))
  }

  test(
    "p8 rag pin: topicIds of real profiles, papers and topics equal the topic IDs in evidenceIds; a topicIds query narrows"
  ) {
    val _ = vecAReport
    var carrying = Map.empty[String, Int]
    AllTypes.toVector.sorted.foreach { t =>
      val res = right(
        portA.query(VectorQuery(
          t,
          vectorOf(realA.ofType(t).head("text").str),
          model,
          bounds.maxTopK
        )),
        s"query $t"
      )
      assert(res.hits.size == realA.ofType(t).size, t)
      res.hits.foreach { h =>
        val expected = topicsOf(realA.byId(h.key))
        val got = h.metadata.topicIds
        assert(
          got.toSet == expected && got.distinct.size == got.size,
          s"$t ${h.key}: $got vs $expected"
        )
        assert(got.forall(TopicIdFormat.matches(_)), s"${h.key}: $got")
        assert(!h.metadata.topicIdsTruncated, h.key)
        if expected.nonEmpty then carrying += t -> (carrying.getOrElse(t, 0) + 1)
      }
    }
    // topic IDs enter Spark summaries only through profiles, papers and topics
    assert(carrying.keySet == Set("researcher-profile", "paper", "topic"), carrying)
    val ret = retrieverFor(depA, portA)
    Vector("researcher-profile", "paper", "topic").foreach { t =>
      val all = realA.ofType(t)
      val question =
        "Context for this question: " + all.sortBy(_("summaryId").str).head("text").str
      val expected =
        all.filter(r => topicsOf(r).contains(TopicId)).map(_("summaryId").str).toSet
      assert(expected.nonEmpty, s"$t: some real $t carries $TopicId")
      val unfiltered = retrieve(ret, question, t)
      assert(unfiltered.context.items.size == all.size, t)
      val narrowed = retrieve(ret, question, t, Vector(TopicId))
      assert(narrowed.dropped.total == 0, s"$t: ${narrowed.dropped}")
      assert(
        narrowed.context.items.map(_.summaryId).toSet == expected,
        s"$t: narrowed ${narrowed.context.items.map(_.summaryId)} vs $expected"
      )
      if t != "topic" then
        assert(expected.size < all.size, s"$t: the filter must remove something to prove narrowing")
      val none = retrieve(ret, question, t, Vector("openalex:T999999"))
      assert(none.context.items.isEmpty && none.hitsReturned == 0, s"$t: unknown topic")
    }
  }

  /** A queue whose first consumer "crashes": the first `receive` leases a batch and loses it, the
    * lease runs out (the clock moves past the visibility timeout), and the next receive gets the
    * same messages again with receive count 2. Everything else is the in-process queue.
    */
  private final class CrashedConsumerQueue(
      inner: InMemoryEmbeddingWorkQueue,
      expireLeases: () => Unit
  ) extends EmbeddingWorkQueue:
    @volatile var lost: Int = 0
    private var armed = true
    def config: QueueConfig = inner.config
    def enqueue(items: Vector[EmbeddingWorkItem]): Either[StorageError, EnqueueResult] =
      inner.enqueue(items)
    def receive(max: Int): Either[StorageError, Vector[ReceivedWork]] =
      if armed then
        armed = false
        inner.receive(max).flatMap { crashed =>
          lost = crashed.size
          expireLeases()
          inner.receive(max)
        }
      else inner.receive(max)
    def ack(r: ReceiptHandle): Either[StorageError, Unit] = inner.ack(r)
    def release(r: ReceiptHandle): Either[StorageError, Unit] = inner.release(r)
    def changeLease(r: ReceiptHandle, timeout: java.time.Duration): Either[StorageError, Unit] =
      inner.changeLease(r, timeout)
    def depth: Either[StorageError, QueueDepth] = inner.depth
    def deadLetters(max: Int): Either[StorageError, Vector[DeadLetter]] = inner.deadLetters(max)

  test(
    "p8 rag pin: the RunLedger records the retries and queue redeliveries of a load of the real run"
  ) {
    val d = new Dep
    right(d.s3Load(realA), "S3 load")
    val clock = new AtomicReference(Instant.parse("2026-01-01T00:00:00Z"))
    val inner = InMemoryEmbeddingWorkQueue.inProcess(() => clock.get)
    val q = new CrashedConsumerQueue(
      inner,
      () => clock.set(clock.get.plus(inner.config.visibilityTimeout).plusSeconds(1))
    )
    d.embedder.failNext(2) // two transient embedding faults, retried
    val rep = right(d.vectorLoad(realA, queue = () => q).result, "load with faults")
    assert(q.lost > 0, "a lease must have expired for the redelivery to be real")
    assert(rep.retries == 2, s"retries ${rep.retries}")
    assert(
      rep.queueRedeliveries == q.lost,
      s"redeliveries ${rep.queueRedeliveries}, lost ${q.lost}"
    )
    assert(rep.queueDeadLettered == 0 && rep.rejectedTotal == 0)
    assert(rep.counts.created == realA.rows.size, rep.counts)
    val rec = d.ledger.get(outcomeA.runId).toOption.flatten.getOrElse(fail("no ledger record"))
    assert(rec.status == VectorLoadRecord.Loaded, rec)
    assert(rec.retries == 2L && rec.queueRedeliveries == q.lost.toLong, rec)
    val last = d.ledger.latestAttempt.toOption.flatten.getOrElse(fail("no last attempt"))
    assert(last.outcome == VectorLoadRecord.Loaded && last.retries == 2L, last)
    assert(last.queueRedeliveries == q.lost.toLong, last)
    assert(d.pointer().runId == outcomeA.runId)
    info(s"p8: retries=${rec.retries} queueRedeliveries=${rec.queueRedeliveries} (lost=${q.lost})")

    // a load that FAILS on a transient embedding fault that outlasts the retries records them too
    val f = new Dep
    right(f.s3Load(realA), "S3 load")
    f.embedder.rejectText(
      realA.ofType("topic").head("text").str,
      ModelCallError.Transient("throttled for good")
    )
    val failed = f.vectorLoad(realA)
    assert(failed.result.left.exists(_.isInstanceOf[StorageError.Transient]), failed.result)
    assert(right(f.pointers.current(), "pointer read").isEmpty, "the pointer did not move")
    val frec = f.ledger.get(outcomeA.runId).toOption.flatten.getOrElse(fail("no ledger record"))
    assert(frec.status == VectorLoadRecord.Failed && frec.retries == 3L, frec)
    assert(f.ledger.latestAttempt.toOption.flatten.exists(_.retries == 3L))
  }

  test(
    "p8 D-05 flags: real data has none; an injected non-format topic reference is counted, not rejected"
  ) {
    // real Spark rows: only openalex:T<digits> topics, none truncated
    val real = vecAReport
    info(
      s"p8 D-05 on the real run: unrecognisedTopicReferences=${real.unrecognisedTopicReferences} " +
        s"sample=${real.unrecognisedTopicSample} topicTruncatedRecords=${real.topicTruncatedRecords}"
    )
    assert(real.unrecognisedTopicReferences == 0, real.unrecognisedTopicReferences)
    assert(real.unrecognisedTopicSample.isEmpty, real.unrecognisedTopicSample)
    assert(real.topicTruncatedRecords == 0, real.topicTruncatedRecords)

    // injected: one paper row also references a topic-shaped ID that is not openalex:T<digits>
    val d = new Dep
    right(d.s3Load(realA), "S3 load")
    val victim = realA.ofType("paper").minBy(_("summaryId").str)
    val victimId = victim("summaryId").str
    val bad = "openalex:Tabc"
    val altered = ujson.Obj.from(victim.value.toSeq)
    altered("evidenceIds") = ujson.Arr.from(victim("evidenceIds").arr.map(_.str) :+ bad)
    val rows = new InMemoryGraphRowSource(
      Map("semantic/summaries" -> realA.rows.map(r =>
        if r("summaryId").str == victimId then altered else r
      ))
    )
    val att = d.vectorLoad(realA, rows = rows)
    val rep = right(att.result, "load with a non-format topic reference")
    assert(rep.unrecognisedTopicReferences == 1, rep.unrecognisedTopicReferences)
    assert(rep.unrecognisedTopicSample.exists(_.contains(bad)), rep.unrecognisedTopicSample)
    assert(rep.rejectedTotal == 0, s"flagged, not rejected: ${rep.rejectedTotal}")
    assert(rep.counts.created == realA.rows.size, rep.counts)
    assert(d.pointer().runId == outcomeA.runId, "the pointer advanced")
    val port = right(d.open(d.newExecutor()), "open")
    val hits = right(
      port.query(VectorQuery("paper", vectorOf(victim("text").str), model, bounds.maxTopK)),
      "query"
    ).hits
    val hit = hits.find(h => h.key == victimId).getOrElse(fail("victim not served"))
    assert(!hit.metadata.topicIds.contains(bad), "the unrecognised reference is not a topicId")
  }

  private def withText(row: ujson.Obj, text: String, hash: Option[String]): ujson.Obj =
    val c = ujson.Obj.from(row.value.toSeq)
    c("text") = text
    hash.foreach(h => c("textHash") = h)
    c

  test("p8 rag pin: one vector key never refers to different text (real Spark rows, both stores)") {
    val victim = realA.ofType("paper").minBy(_("summaryId").str)
    val id = victim("summaryId").str
    val ref = depA.textRefOf(id)
    val otherText = "not the paper text"

    // (1) ordinary S3 is write-once: other text already at the key => ConflictingContent, no write
    val d1 = new Dep
    right(
      d1.textStore.putIfAbsent(
        ref,
        otherText.getBytes(UTF_8),
        SummaryTextWriter.ContentType,
        Map.empty
      ),
      "seed"
    )
    val writes = d1.textStore.writeCount
    d1.s3Load(realA) match
      case Left(c: StorageError.ConflictingContent) => assert(c.uri == ref.uri, c.uri)
      case other => fail(s"expected ConflictingContent, got $other")
    assert(d1.textStore.writeCount == writes, "the refused S3 load wrote nothing")
    assert(d1.textStore.get(ref, 1 << 20).toOption.flatten.map(_.text).contains(otherText))

    // (2) a vector load whose text object holds other text than the row => IntegrityFailure
    val d2 = new Dep
    realA.rows.foreach { r =>
      val rid = r("summaryId").str
      val text = if rid == id then otherText else r("text").str
      right(
        d2.textStore.putIfAbsent(
          depA.textRefOf(rid),
          text.getBytes(UTF_8),
          SummaryTextWriter.ContentType,
          Map.empty
        ),
        "seed all"
      )
    }
    val a2 = d2.vectorLoad(realA)
    assert(a2.result.left.exists(_.isInstanceOf[StorageError.IntegrityFailure]), a2.result)
    assert(right(d2.pointers.current(), "pointer read").isEmpty, "the pointer did not move")
    assert(d2.open(d2.newExecutor()).left.exists(_.isInstanceOf[StorageError.NoCurrentRun]))
    val rec2 = d2.ledger.get(outcomeA.runId).toOption.flatten.getOrElse(fail("no ledger record"))
    assert(rec2.status == VectorLoadRecord.Failed, rec2)
    assert(rec2.lastFailure.map(_.step).contains("check-summary-text"), rec2.lastFailure)

    // (3) a row whose text changed under the same key: text only, or text and hash, summaryId kept
    val d3 = new Dep
    right(d3.s3Load(realA), "S3 load")
    right(d3.vectorLoad(realA).result, "good load")
    val goodPointer = d3.pointer()
    val puts = d3.vectors.putCalls
    def tampered(row: ujson.Obj): GraphRowSource =
      new InMemoryGraphRowSource(
        Map("semantic/summaries" -> realA.rows.map(r =>
          if r("summaryId").str == id then row else r
        ))
      )
    val textOnly = withText(victim, otherText, None)
    val textAndHash = withText(victim, otherText, Some(ContentHash.of(otherText)))
    // Under the accepted design a changed row in the run's own data is a DECODE reject (the text
    // no longer hashes to its textHash, or the key is no longer the key of entity, type and text);
    // with the default tolerance of 0 that refuses the load before any write. IntegrityFailure is
    // the index-side check, tested in (4). Every variant is collected so one failure hides no other.
    val RejectDecode = scholarchain.storage.vectors.RejectStage.Decode
    val variants = Vector(
      ("text only", textOnly, "TextHashMismatch"),
      ("text and textHash", textAndHash, "KeyMismatch")
    )
    val problems = variants.flatMap { (what, row, code) =>
      val att = d3.vectorLoad(realA, rows = tampered(row))
      assert(d3.pointer() == goodPointer, s"$what: the pointer did not move")
      assert(d3.vectors.putCalls == puts, s"$what: no vector written")
      val refused = att.result match
        case Left(t: StorageError.TooLarge) =>
          Vector.empty[String].appendedAll(
            Option.unless(t.what.contains("rejected vectors") && t.actual == 1L && t.limit == 0L)(
              s"$what: wrong refusal $t"
            )
          )
        case other => Vector(s"$what: expected a refusal by the reject tolerance, got $other")
      val named = att.rejections.filter(r => r.key.contains(id))
      val rejectOk =
        if att.rejections.size == 1 && named.size == 1 &&
          named.head.stage == RejectDecode && named.head.code == code
        then Vector.empty[String]
        else Vector(s"$what: expected one Decode reject $code for $id, got ${att.rejections}")
      refused ++ rejectOk
    }
    assert(problems.isEmpty, problems.mkString(" | "))
    // and what is served for that key is still the original Spark text
    val ret = retrieverFor(d3, right(d3.open(d3.newExecutor()), "open"))
    val res = retrieve(ret, victim("text").str, "paper")
    assert(res.context.items.find(_.summaryId == id).exists(_.text == victim("text").str))

    // (4) index side: a stored vector under this real Spark key whose textHash differs from the
    // run's record => IntegrityFailure, nothing written, no pointer
    val indexType = right(VectorIndexType.forDocumentType(victim("documentType").str), "type")
    val indexRef = vectorLayout.indexRef(indexType)
    def seededLoad(storedHash: String): (Dep, VectorLoadAttempt) =
      val dep = new Dep
      right(dep.s3Load(realA), "S3 load")
      val storedMeta = d3.vectors.stored(indexRef, id).getOrElse(fail("no stored victim"))
        .metadata
      val meta = ujson.Obj.from(storedMeta.obj.toSeq)
      meta("textHash") = storedHash
      dep.vectors.seedRaw(indexRef, id, meta)
      (dep, dep.vectorLoad(realA))
    val otherHash = ContentHash.of(otherText)
    assert(otherHash != victim("textHash").str)
    val (d4, a4) = seededLoad(otherHash)
    a4.result match
      case Left(e: StorageError.IntegrityFailure) =>
        assert(e.message.contains("textHash"), e.message)
      case other => fail(s"expected IntegrityFailure for a stored vector with another hash: $other")
    assert(d4.vectors.putCalls == 0, "nothing was written")
    assert(right(d4.pointers.current(), "pointer read").isEmpty, "the pointer did not move")
  }

  // ------------------------------------------------------------------ Phase 8 step 4: metrics never from similarity

  private def sparkMetricsRow(researcherId: String, window: YearWindow): Row =
    val dir = s3aRoot.resolve(SparkBucket).resolve(Prefix).resolve(realA.dirName)
      .resolve("metrics").resolve("researcher")
    val rows = spark.read.parquet(dir.toUri.toString)
      .where(col("researcherId") === researcherId && col("window.startYear") === window.startYear)
      .select("researcherId", "coreness", "publicationCount", "metricVersion")
      .collect()
    assert(rows.length == 1, s"$researcherId $window: ${rows.length} metric rows")
    rows.head

  private def evProv(runId: String) =
    Provenance(
      SourceType.Scholarchain,
      "p8-test",
      Snapshot,
      runId,
      "p8-test-v1",
      None,
      None,
      None,
      None
    )

  private def semanticEvidence(i: SemanticContextItem): EvidenceItem =
    EvidenceItem(
      evidenceId = s"ev:semantic:${i.summaryId}",
      evidenceType = EvidenceType.Profile,
      workId = None,
      subjectIds = Vector(i.entityId),
      sourceUri = i.textRef,
      chunkId = Some(i.summaryId),
      graphPath = None,
      score = Some(i.distance),
      text = Some(i.text),
      textHash = Some(i.textHash),
      attributes = Map.empty,
      provenance = evProv(i.runId)
    )

  private def claim(text: String, ids: String*): AnswerClaim =
    AnswerClaim(
      "claim-p8",
      text,
      ids.toVector,
      VerificationStatus.Verified,
      None,
      evProv(outcomeA.runId)
    )

  test(
    "p8 metrics never come from similarity: a real profile hit alone is rejected, Spark metric evidence is accepted"
  ) {
    val _ = vecAReport
    // the real profile with the highest coreness (so the number is not a trivial 0)
    val CorenessRe = "Coreness: (\\d+)\\.".r
    val PubRe = "Publications \\(P\\): (\\d+)\\.".r
    val SizeRe = "Connected component \\S+ of size (\\d+)".r
    val profiles = realA.ofType("researcher-profile").map { r =>
      val t = r("text").str
      (r, CorenessRe.findFirstMatchIn(t).get.group(1).toInt)
    }
    val (row, coreness) = profiles.maxBy((r, c) => (c, r("summaryId").str))
    assert(coreness > 0, "the fixture has a profile with non-zero coreness")
    val entity = row("entityId").str
    val wKey = row("windowKey").str
    val text = row("text").str
    val pubs = PubRe.findFirstMatchIn(text).get.group(1).toInt
    val size = SizeRe.findFirstMatchIn(text).get.group(1).toInt

    // the vector hit, retrieved for real
    val res = retrieve(retrieverFor(depA, portA), text, "researcher-profile")
    val item = res.context.items.find(_.summaryId == row("summaryId").str)
      .getOrElse(fail("the profile was not retrieved"))
    assert(
      item.text.contains(s"Coreness: $coreness.") && item.text.contains(s"Publications (P): $pubs.")
    )
    val sem = semanticEvidence(item)

    // the deterministic evidence: Spark's own metric table for the same run, entity and window
    val m = sparkMetricsRow(entity, windowOf(wKey))
    assert(
      m.getAs[Int]("coreness") == coreness,
      "Spark's metric table agrees with its summary text"
    )
    assert(m.getAs[Long]("publicationCount") == pubs.toLong)
    val metric = EvidenceItem(
      evidenceId = s"ev:metric:$entity:$wKey",
      evidenceType = EvidenceType.Metric,
      workId = None,
      subjectIds = Vector(entity),
      sourceUri = s"s3://$SparkBucket/$Prefix/${realA.dirName}/metrics/researcher",
      chunkId = None,
      graphPath = None,
      score = None,
      text = None,
      textHash = None,
      attributes = Map(
        MetricGuard.MetricVersionAttribute -> m.getAs[String]("metricVersion"),
        "coreness" -> coreness.toString,
        "publicationCount" -> pubs.toString
      ),
      provenance = evProv(outcomeA.runId)
    )
    // IDENTITY_MATCH is a deterministic type, but it supports none of these metrics
    val wrongType = metric.copy(
      evidenceId = "ev:wrong-type",
      evidenceType = EvidenceType.IdentityMatch,
      attributes = Map.empty
    )
    // a METRIC item without the metric version cannot support a metric
    val noVersion = metric.copy(evidenceId = "ev:no-version", attributes = Map.empty)
    val bundle = EvidenceBundle(
      "evb:v1:" + "0" * 32,
      "q-p8",
      Vector(entity),
      Vector(metric, wrongType, noVersion),
      Vector(sem),
      evProv(outcomeA.runId)
    )
    assert(MetricGuard.separationViolations(bundle).isEmpty)

    val claims = Vector(
      (CollaborationMetric.KCore, s"Researcher $entity has coreness $coreness in window $wKey."),
      (
        CollaborationMetric.PublicationCount,
        s"Researcher $entity has $pubs publications in window $wKey."
      ),
      (
        CollaborationMetric.ConnectedComponent,
        s"Researcher $entity is in a connected component of size $size in window $wKey."
      )
    )
    claims.foreach { (metricKind, claimText) =>
      // the number in the claim is the number in the vector text (the case that must still fail)
      // 1. the semantic item is the ONLY evidence: rejected
      MetricGuard.check(claim(claimText, sem.evidenceId), Set.empty, bundle) match
        case MetricGuard.Outcome.Rejected(unsupported, semanticOnly, unknown, _) =>
          assert(unsupported.contains(metricKind), claimText)
          assert(semanticOnly == Vector(sem.evidenceId) && unknown.isEmpty, claimText)
        case other => fail(s"semantic-only claim '$claimText' was not rejected: $other")
      val enforced = MetricGuard.enforce(claim(claimText, sem.evidenceId), Set.empty, bundle)
      assert(enforced.verificationStatus == VerificationStatus.Unsupported, claimText)
      // 2. the same claim with Spark's metric evidence: accepted, supported by the metric item only
      MetricGuard.check(claim(claimText, metric.evidenceId), Set.empty, bundle) match
        case MetricGuard.Outcome.Accepted(sup) =>
          assert(sup.get(metricKind).contains(Vector(metric.evidenceId)), s"$claimText: $sup")
        case other => fail(s"metric-backed claim '$claimText' was not accepted: $other")
      // 3. both cited: accepted, and only the deterministic item supports it
      MetricGuard.check(
        claim(claimText, sem.evidenceId, metric.evidenceId),
        Set.empty,
        bundle
      ) match
        case MetricGuard.Outcome.Accepted(sup) =>
          assert(sup(metricKind) == Vector(metric.evidenceId), s"$claimText: $sup")
        case other => fail(s"claim '$claimText' with both items was not accepted: $other")
      // 4. graph evidence of the wrong type does not support it; a fabricated ID supports nothing
      MetricGuard.check(claim(claimText, wrongType.evidenceId), Set.empty, bundle) match
        case MetricGuard.Outcome.Rejected(unsupported, _, _, _) =>
          assert(unsupported.contains(metricKind), claimText)
        case other => fail(s"wrong-type evidence for '$claimText' was not rejected: $other")
      MetricGuard.check(claim(claimText, noVersion.evidenceId), Set.empty, bundle) match
        case MetricGuard.Outcome.Rejected(unsupported, _, _, _) =>
          assert(unsupported.contains(metricKind), claimText)
        case other => fail(s"METRIC evidence without a version supported '$claimText': $other")
      MetricGuard.check(claim(claimText, "ev:fabricated"), Set.empty, bundle) match
        case MetricGuard.Outcome.Rejected(_, _, unknown, _) =>
          assert(unknown == Vector("ev:fabricated"), claimText)
        case other => fail(s"fabricated ID for '$claimText' was not rejected: $other")
    }
    // A bundle that lists the vector hit among the graph evidence is a separation violation, and a
    // metric claim resting on it is still not deterministic evidence (the item type is semantic).
    val smuggled = bundle.copy(graphEvidence = Vector(sem), semanticContext = Vector.empty)
    assert(MetricGuard.separationViolations(smuggled).nonEmpty)
    MetricGuard.check(claim(claims.head._2, sem.evidenceId), Set.empty, smuggled) match
      case MetricGuard.Outcome.Rejected(unsupported, _, _, _) =>
        assert(unsupported.contains(CollaborationMetric.KCore))
      case other => fail(s"a profile placed in graphEvidence supported a metric: $other")

    // Does the guard compare VALUES? A claim with a coreness the evidence does not hold is cited
    // against the correct metric evidence. Recorded for the report, deliberately not asserted.
    val wrongValue =
      claim(s"Researcher $entity has coreness ${coreness + 7} in window $wKey.", metric.evidenceId)
    info(
      "p8 value check: coreness claim " + (coreness + 7) + " vs metric evidence " + coreness +
        " -> " + MetricGuard.check(wrongValue, Set.empty, bundle).getClass.getSimpleName
    )
  }
  // Registered last: the test s3a file system is removed from the shared session.
  test("n5 the test s3a file system is removed from the shared session: original values restored") {
    assert(outcomeA.status == "COMPLETE")
    val (before, changed) = s3aSaved.getOrElse(fail("the s3a install was not recorded"))
    assert(changed.contains("fs.s3a.impl"), changed)
    val conf = spark.sparkContext.hadoopConfiguration
    assert(restoreS3a() == changed)
    changed.foreach(k => assert(Option(conf.get(k)) == before.get(k), k))
    assert(conf.get("fs.s3a.impl") != classOf[TestS3aLocalFs].getName)
  }
