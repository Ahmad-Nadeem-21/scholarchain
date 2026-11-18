package scholarchain.tests.support

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.spark.sql.Row
import org.apache.spark.sql.types.{ArrayType, DataType, MapType, StructType}

import scholarchain.core.config.{ConfigValues, DeploymentEnvironment, Settings}
import scholarchain.core.ids.ContentHash
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{
  AuthorMention,
  MatchCandidateType,
  MatchOutcome,
  Provenance,
  RecordKind,
  RunScope,
  SourceType,
  Topic,
  WorkRecord,
  YearWindow
}
import scholarchain.er.model.MatchPath
import scholarchain.hadoop.common.TextNorm
import scholarchain.rag.pipeline.RunContext
import scholarchain.spark.{RunOutcome, SparkAnalytics}
import scholarchain.spark.config.{EffectiveConfig, PathQuery}
import scholarchain.storage.dynamodb.{GraphLoadLedger, RetryPolicy}
import scholarchain.storage.neptune.{
  CredentialRef,
  GraphEndpoint,
  GraphScope,
  InMemoryGraphRowSource,
  InMemoryGraphTarget,
  NeptuneManifestReader,
  NeptuneRunLoader,
  ReadOnlyGraphConnection,
  ReaderCredential
}
import scholarchain.storage.neptune.read.{
  ExecutorGraphReadPort,
  GraphQueryExecutor,
  InMemoryGraphQueryExecutor
}
import scholarchain.storage.s3.{InMemoryObjectStore, KeyLayout, ObjectRef}
import scholarchain.tests.support.SparkPipelineFixture.*

/** The Phase 9 fixture graph (test-engineer): ONE real Spark run over a hand-designed set of works,
  * loaded through the REAL storage Neptune loader into storage's in-memory graph, readable through
  * the REAL `ExecutorGraphReadPort`. No hand-written graph row.
  *
  * The stored `normalizedName` of every mention is computed by HADOOP's `TextNorm` exactly as
  * `DblpNormalizer` does (`normalize(stripDblpHomonymSuffix(raw))`), not by the Spark fixture's
  * `toLowerCase`, so a name typed by a user and normalized by core finds what Hadoop stored.
  *
  * People (all fictional; the key is what tests and the benchmark file call them):
  *   - `alice` Alice Arden: LINKED, 3 mentions (A1, A2, A5), the unique-name linked researcher;
  *   - `bruno` Bruno Brandt: LINKED, 3 mentions; `carla` Carla Cobb: LINKED, 3 mentions;
  *   - `renee` Renée Roux (precomposed in the store): LINKED, 2 mentions;
  *   - `gus` Gus Gale and `hana` Hana Holt: LINKED, 2 mentions each, a second component;
  *   - `sam1`, `sam2`, `sam3`: three DIFFERENT researchers, stored as "Sam Lee 0001/0002/0003"
  *     (DBLP homonym suffix), all with the key "sam lee": the common-name case;
  *   - `dana` Dana Dorn: a lone CONFLICT_CANDIDATE (conflict decision with `danaE`, Dana Dorne);
  *   - `una` Una Ulm: a lone UNRESOLVED_CANDIDATE (unresolved decision with `uUlm`, U Ulm);
  *   - `rex` Rex Rook: a lone REJECTED_ONLY (rejected decision with `rexE`, Rex Rooke);
  *   - `solo` Solo Sable: a lone NO_CANDIDATE (a single-mention author, no decision at all).
  *
  * T2 additions (the graph and its identities are unchanged): works A1, A2 and A5 carry the topic
  * `openalex:T7` ("Graph Mining", one enrichment topic file), and one Spark path query asks for
  * alice to renee, so the same Spark run also writes topic and collaboration-path summaries. The
  * run's `semantic/summaries` rows and the byte-for-byte source object store are exposed for the
  * vector deployment of `Phase9Vectors`.
  */
object Phase9Graph:

  private val SparkBucket = "sc-p9-spark-out"
  private val Prefix = "spark/out"
  val W1: YearWindow = YearWindow(2020, 2021)
  val W2: YearWindow = YearWindow(2022, 2023)
  private val Buckets = Map(
    "SCHOLARCHAIN_RAW_BUCKET" -> "sc-p9-raw",
    "SCHOLARCHAIN_CURATED_BUCKET" -> "sc-p9-curated",
    "SCHOLARCHAIN_ARTIFACT_BUCKET" -> "sc-p9-artifacts"
  )

  private def wid(n: String): String = s"dblp:conf/p9/$n"

  /** Work key to (year, authors in order). */
  private val WorkDefs: Vector[(String, Int, Vector[String])] = Vector(
    ("A1", 2020, Vector("Alice Arden", "Bruno Brandt", "Sam Lee 0001")),
    ("A2", 2021, Vector("Alice Arden", "Carla Cobb")),
    ("A3", 2020, Vector("Bruno Brandt", "Carla Cobb", "Ren" + "\u00e9e" + " Roux")),
    ("A4", 2021, Vector("Dana Dorn", "Una Ulm")),
    ("A5", 2022, Vector("Alice Arden", "Bruno Brandt")),
    ("A6", 2023, Vector("Ren" + "\u00e9e" + " Roux", "Carla Cobb")),
    ("A7", 2020, Vector("Gus Gale", "Hana Holt")),
    ("A8", 2022, Vector("Gus Gale", "Hana Holt")),
    ("A9", 2021, Vector("Sam Lee 0002", "Solo Sable")),
    ("A10", 2022, Vector("Sam Lee 0003", "Rex Rook")),
    ("A11", 2023, Vector("Rex Rooke", "Dana Dorne", "U Ulm"))
  )

  /** The person keys and one mention (work key, 1-based position) that identifies each. */
  val Anchors: Map[String, (String, Int)] = Map(
    "alice" -> ("A1", 1),
    "bruno" -> ("A1", 2),
    "carla" -> ("A2", 2),
    "renee" -> ("A3", 3),
    "gus" -> ("A7", 1),
    "hana" -> ("A7", 2),
    "sam1" -> ("A1", 3),
    "sam2" -> ("A9", 1),
    "sam3" -> ("A10", 1),
    "dana" -> ("A4", 1),
    "danaE" -> ("A11", 2),
    "una" -> ("A4", 2),
    "uUlm" -> ("A11", 3),
    "rex" -> ("A10", 2),
    "rexE" -> ("A11", 1),
    "solo" -> ("A9", 2)
  )

  private def mention(workKey: String, pos: Int): String = m(wid(workKey), pos)

  /** The one enrichment topic of the fixture, on the works of `TopicWorks`. */
  val TopicId = "openalex:T7"
  val TopicName = "Graph Mining"
  private val TopicWorks = Set("A1", "A2", "A5")

  /** The Spark path query of the fixture: alice to renee (two hops in window 1). */
  private val PathQueries =
    Vector(PathQuery("q-alice-renee", mention("A1", 1), mention("A3", 3)))

  private val Linked: Vector[Vector[String]] = Vector(
    Vector(mention("A1", 1), mention("A2", 1), mention("A5", 1)),
    Vector(mention("A3", 1), mention("A1", 2), mention("A5", 2)),
    Vector(mention("A2", 2), mention("A3", 2), mention("A6", 2)),
    Vector(mention("A3", 3), mention("A6", 1)),
    Vector(mention("A7", 1), mention("A8", 1)),
    Vector(mention("A7", 2), mention("A8", 2))
  )

  private val OpenDecisions = Vector(
    (mention("A4", 1), mention("A11", 2), MatchOutcome.Conflict),
    (mention("A4", 2), mention("A11", 3), MatchOutcome.Unresolved),
    (mention("A10", 2), mention("A11", 1), MatchOutcome.Rejected)
  )

  /** The works, with `normalizedName` computed by hadoop's TextNorm as the DBLP normalizer does. */
  private val works: Vector[WorkRecord] =
    WorkDefs.map { (k, year, names) =>
      val w = work(
        wid(k),
        Some(year),
        names.map(n => Slot(n, n)),
        topicIds = if TopicWorks.contains(k) then Vector(TopicId) else Vector.empty
      )
      w.copy(authors =
        w.authors.map((a: AuthorMention) =>
          a.copy(normalizedName = TextNorm.normalize(TextNorm.stripDblpHomonymSuffix(a.rawName)))
        )
      )
    }

  /** Expected identities, derived only through the core contract (not from the system under test).
    */
  lazy val researcherIdentities: Identities = identities(works, Linked)

  /** The researcher ID of a person key. */
  def id(person: String): String =
    val (w, p) = Anchors(person)
    researcherIdentities.idOf(mention(w, p))

  private def lines: Lines =
    val j = works.map(job6(_, 10))
    val decisions =
      Linked.flatMap(c => c.tail.map(t => (c.head, t, MatchOutcome.Accepted))) ++ OpenDecisions
    Lines(
      works = works.map(x => WireCodec.encode(x)),
      teams = j.flatMap(_.teams),
      pairs = j.flatMap(_.pairs),
      oversize = Vector.empty,
      venues = Vector(venueLine),
      decisions = decisions.map((x, y, o) =>
        decisionLine(decision(MatchCandidateType.MentionMention, x, y, o, MatchPath.Probabilistic))
      )
    )

  // ------------------------------------------------------------------ the load

  private def confMap(conf: Configuration): Map[String, String] =
    conf.iterator.asScala.map(e => e.getKey -> e.getValue).toMap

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

  val Scope: GraphScope = GraphScope(DeploymentEnvironment.Dev, RunScope.Bounded)

  private val readerConnection: ReadOnlyGraphConnection =
    val c =
      for
        ep <- GraphEndpoint.parse("neptune.p9.invalid:8182")
        ref <- CredentialRef.parse("arn:aws:iam::000000000000:role/sc-p9-graph-reader")
      yield new ReadOnlyGraphConnection(ep, ReaderCredential(ref))
    c.fold(e => throw new IllegalStateException(e.toString), identity)

  private[support] final class Built(
      val runId: String,
      val target: InMemoryGraphTarget,
      val values: ConfigValues,
      val source: InMemoryObjectStore,
      val outputDir: String,
      val summaries: Vector[ujson.Obj]
  )

  private def topicRecord: Topic =
    val prov = Provenance(
      SourceType.OpenAlex,
      "T7",
      Snapshot,
      UpstreamRun,
      RecordKind.Topic.current,
      Some("hadoop-normalize-v2"),
      None,
      None,
      Some(ContentHash.of("T7"))
    )
    Topic(TopicId, TopicName, prov)

  /** Writes the one topic record where the Spark job reads enrichment topics. */
  private def writeTopics(root: Path): String =
    val dir = root.resolve("in").resolve("enrichment").resolve("topics")
      .resolve("dataset=openalex").resolve(s"snapshot=$Snapshot")
    Files.createDirectories(dir)
    Files.write(dir.resolve("part-r-00000"), (WireCodec.encode(topicRecord) + "\n").getBytes(UTF_8))
    Files.write(dir.resolve("_SUCCESS"), Array.emptyByteArray)
    root.resolve("in").resolve("enrichment").resolve("topics").toString

  /** Spark run, storage load. Everything happens inside this one initializer; the test `s3a` file
    * system is installed for the Spark write and the previous Hadoop configuration is restored in
    * `finally`, so later suites in the forked JVM see the original state.
    */
  private lazy val built: Built = buildFor(Vector(W1, W2))

  private val variants = scala.collection.mutable.Map.empty[String, Built]

  /** The same works loaded with other served windows, as its own Spark run and graph (a distinct
    * run ID). The default graph serves W1 and W2 only; a variant exists for the tests that need a
    * window the default does not serve (for example one that spans both).
    */
  def withWindows(windows: Vector[YearWindow]): GraphFixture =
    new GraphFixture(buildFor(windows))

  /** The default graph as a fixture (windows W1 and W2). */
  def default: GraphFixture = new GraphFixture(built)

  private def buildFor(windows: Vector[YearWindow]): Built = synchronized {
    variants.getOrElseUpdate(windows.map(_.key).mkString(","), compute(windows))
  }

  private def compute(windows: Vector[YearWindow]): Built =
    val spark = SparkLocal.session
    val root: Path = MrFixture.tempDir("p9-graph")
    val s3aRoot = root.resolve("s3a-local")
    val values = coreConfig(
      windows.map(_.key).mkString(","),
      2,
      Buckets + ("SCHOLARCHAIN_RUN_SCOPE" -> "bounded")
    )
    val base =
      SparkPipelineFixture.write(root.resolve("in"), root.resolve("unused"), lines, PathQueries)
    val settings = base.copy(
      inputs = base.inputs.copy(topics = Vector(writeTopics(root))),
      outputRoot = s"s3a://$SparkBucket/$Prefix"
    )
    val cfg = EffectiveConfig.of(settings, values) match
      case Right(c) => c
      case Left(es) => throw new IllegalArgumentException(es.mkString("; "))
    val conf = spark.sparkContext.hadoopConfiguration
    val before = confMap(conf)
    TestS3aLocalFs.install(conf, s3aRoot)
    val after = confMap(conf)
    val changed = (before.keySet ++ after.keySet).filter(k => before.get(k) != after.get(k))
    try
      val run: RunOutcome = SparkAnalytics.run(spark, cfg)
      require(
        run.exitCode == 0 && run.status == "COMPLETE",
        s"Spark run: ${run.status} ${run.invariants.filter(_._2 > 0)}"
      )
      val runDirName = SparkAnalytics.runDirName(run.runId)
      val runDir = s3aRoot.resolve(SparkBucket).resolve(Prefix).resolve(runDirName)
      // every file of the run, byte for byte, into the source object store
      val files: Map[String, Array[Byte]] =
        val s = Files.walk(runDir)
        try
          s.iterator.asScala.filter(Files.isRegularFile(_)).map(p =>
            runDir.relativize(p).toString.replace('\\', '/') -> Files.readAllBytes(p)
          ).toMap
        finally s.close()
      val source = new InMemoryObjectStore(Set(SparkBucket))
      files.toVector.sortBy(_._1).foreach { (rel, bytes) =>
        val put = ObjectRef.of(SparkBucket, s"$Prefix/$runDirName/$rel")
          .flatMap(r => source.putIfAbsent(r, bytes, "application/octet-stream", Map.empty))
        require(put.isRight, s"$rel: $put")
      }
      val manifest =
        NeptuneManifestReader.parse(new String(files(NeptuneManifestReader.Path), UTF_8)) match
          case Right(x) => x
          case Left(e) => throw new IllegalStateException(s"storage refused neptune.json: $e")
      val tables = manifest.loadedTables.map { t =>
        val df = spark.read.parquet(runDir.resolve(t.spec.name).toUri.toString)
        val schema = df.schema
        t.spec.name -> df.collect().toVector.map(structJson(_, schema))
      }.toMap
      val layout =
        (for
          st <- Settings.storage(values)
          env <- Settings.environment(values)
          sc <- Settings.runScope(values)
        yield new KeyLayout(st, env, sc)).fold(
          es => throw new IllegalArgumentException(es.mkString("; ")),
          identity
        )
      val target = new InMemoryGraphTarget()
      val attempt = new NeptuneRunLoader(
        source,
        new InMemoryGraphRowSource(tables),
        target,
        layout,
        GraphLoadLedger.NoLedgerForTests,
        RetryPolicy.NoWait
      ).load(run.outputDir)
      val summaryDf = spark.read.parquet(runDir.resolve("semantic/summaries").toUri.toString)
      val summarySchema = summaryDf.schema
      val summaries = summaryDf.collect().toVector.map(structJson(_, summarySchema))
      attempt.result match
        case Right(_) => new Built(run.runId, target, values, source, run.outputDir, summaries)
        case Left(e) => throw new IllegalStateException(s"graph load refused: $e")
    finally
      changed.foreach(k => before.get(k).fold(conf.unset(k))(v => conf.set(k, v)))

  def runId: String = built.runId

  /** The run context the front end takes: the real run ID and the fixture snapshot. */
  def runContext: RunContext = RunContext(built.runId, Snapshot)

  /** The core configuration values the graph run was built with. */
  def configValues: ConfigValues = built.values

  /** The Spark run's files, byte for byte, in a source object store (for the vector loaders). */
  def sourceStore: InMemoryObjectStore = built.source

  /** The run's output directory as the loaders take it. */
  def outputDir: String = built.outputDir

  /** The rows of the run's `semantic/summaries` table, as Spark wrote them. */
  def summaryRows: Vector[ujson.Obj] = built.summaries

  /** A fresh in-process executor over the loaded graph. */
  def executor(): InMemoryGraphQueryExecutor =
    new InMemoryGraphQueryExecutor(built.target, readerConnection)

  /** A real read port over `exec` (default: a fresh executor). */
  def port(exec: GraphQueryExecutor = executor()): ExecutorGraphReadPort =
    ExecutorGraphReadPort.open(exec, Scope, RetryPolicy.NoWait) match
      case Right(p) => p
      case Left(e) => throw new IllegalStateException(s"read port refused to open: ${e.message}")

  /** The graph's own copy of a researcher's display name, to assert against. */
  def displayName(person: String): String =
    built.target.node(id(person)).map(_.properties("displayName").cell).getOrElse(
      throw new IllegalStateException(s"no node for $person")
    )

  /** One loaded graph (a Spark run and its Neptune load), by its served windows. */
  final class GraphFixture private[support] (b: Built):
    def runId: String = b.runId
    def runContext: RunContext = RunContext(b.runId, Snapshot)
    def executor(): InMemoryGraphQueryExecutor =
      new InMemoryGraphQueryExecutor(b.target, readerConnection)
    def port(exec: GraphQueryExecutor = executor()): ExecutorGraphReadPort =
      Phase9Graph.port(exec)
end Phase9Graph
