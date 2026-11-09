package scholarchain.tests.integration

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{
  AwsSettings,
  ConfigContract,
  ConfigError,
  ConfigLoader,
  ConfigValues,
  DeploymentEnvironment
}
import scholarchain.core.model.{EdgeType, EmbeddingDistanceMetric, RunScope}
import scholarchain.core.modelcall.{DeterministicTextEmbedder, EmbeddingModelIdentity, TextEmbedder}
import scholarchain.storage.aws.BulkStaging
import scholarchain.storage.cli.{
  GraphLoaderMain,
  LoaderAdapters,
  LoaderExit,
  LoaderOut,
  RunLoaderMain,
  VectorLoaderMain,
  VectorWriteParts
}
import scholarchain.storage.dynamodb.{InMemoryDynamoStore, LedgerLayout, RetryPolicy}
import scholarchain.storage.manifest.ManifestTable
import scholarchain.storage.neptune.{
  CredentialRef,
  GraphColumnContract,
  GraphRowSource,
  GraphTarget,
  InMemoryGraphTarget,
  WriterGraphConnection
}
import scholarchain.storage.s3.{InMemoryObjectStore, S3Location}
import scholarchain.storage.tables.ParquetGraphRowSource
import scholarchain.storage.vectors.{
  InMemoryVectorIndexAdmin,
  InMemoryVectorStore,
  VectorIndexSpec,
  VectorLayout,
  WriterVectorConnection
}
import scholarchain.tests.support.MrFixture

/** Phase 14 work order 14-P1d, part A: the committed REAL Spark 4.0.0 smoke fixture
  * (`modules/spark/src/test/resources/smoke-fixture`, read only, bytes unchanged) served through an
  * in-memory object store at its placeholder root, read by the production Parquet reader
  * ([[ParquetGraphRowSource]]) and loaded by the three loader entry points with fakes for Neptune,
  * DynamoDB, S3 Vectors and the embedder. No AWS call is made and no in-memory row source is used.
  */
class SmokeFixtureParquetLoadSpec extends AnyFunSuite:

  private val Raw = "sc-smk-raw"
  private val Curated = "sc-smk-curated"
  private val Artifact = "sc-smk-artifacts"
  private val Prefix = "sc-smk"
  private val VectorBucket = "sc-smk-vectors"
  private val FixtureRoot =
    "s3://scholarchain-smoke-fixture/smoke/run=run_v1_cc61ff46fbb1725c1387a76863150b2d"
  private val Windows = Set("2020-2021", "2022-2023")

  // ------------------------------------------------------------------ fixture access

  private lazy val fixtureDir: Path =
    val base = MrFixture.repoRoot.resolve("modules/spark/src/test/resources/smoke-fixture")
    assert(Files.isDirectory(base), s"smoke fixture missing: $base")
    val s = Files.list(base)
    try
      s.iterator.asScala.find(p =>
        Files.isDirectory(p) && p.getFileName.toString.startsWith("run=")
      ).getOrElse(fail("the smoke fixture has no run= directory"))
    finally s.close()

  /** Every file of the fixture run directory, uploaded unchanged below the placeholder root. */
  private def uploadFixture(store: InMemoryObjectStore): Int =
    val root = S3Location.parse(FixtureRoot).toOption.get
    val w = Files.walk(fixtureDir)
    val files =
      try w.iterator.asScala.filter(Files.isRegularFile(_)).toVector
      finally w.close()
    files.foreach { f =>
      val rel = fixtureDir.relativize(f).toString.replace('\\', '/')
      store.putIfAbsent(
        root.child(rel).toOption.get,
        Files.readAllBytes(f),
        if rel.endsWith(".json") then "application/json" else "application/octet-stream",
        Map.empty
      ).fold(e => fail(s"$rel: ${e.message}"), identity)
    }
    files.size

  private def newStore(): InMemoryObjectStore =
    val s = new InMemoryObjectStore(Set(Raw, Curated, Artifact, "scholarchain-smoke-fixture"))
    assert(uploadFixture(s) > 40)
    s

  private def manifestJson(target: String): ujson.Value =
    ujson.read(Files.readAllBytes(fixtureDir.resolve(s"load-manifests/$target.json")))

  private def optStr(t: ujson.Value, k: String): Option[String] =
    t.obj.get(k).filterNot(_ == ujson.Null).map(_.str)

  private def tablesOf(target: String): Vector[ManifestTable] =
    manifestJson(target).obj.get("tables").map(_.arr.toVector).getOrElse(Vector.empty).map { t =>
      ManifestTable(
        t("name").str,
        t("path").str,
        t("rowCount").num.toLong,
        t("partitionColumns").arr.map(_.str).toVector,
        t("schemaVersion").str,
        t("role").str,
        optStr(t, "label"),
        optStr(t, "idColumn"),
        optStr(t, "fromColumn"),
        optStr(t, "toColumn")
      )
    }

  private val Targets = Vector("neptune", "s3vectors", "dynamodb", "s3")

  private def root: S3Location = S3Location.parse(FixtureRoot).toOption.get

  // ------------------------------------------------------------------ 1. the reader

  test("all four manifests name the placeholder root and list tables; the neptune one lists 16") {
    Targets.foreach { t =>
      assert(manifestJson(t)("outputRoot").str == FixtureRoot, t)
    }
    assert(tablesOf("neptune").size == 16, tablesOf("neptune").map(_.name).toString)
    assert(tablesOf("s3vectors").map(_.name) == Vector("semantic/summaries"))
    assert(tablesOf("s3").size >= tablesOf("neptune").size)
  }

  for target <- Targets do
    test(s"the Parquet reader reads every table of the $target manifest to its rowCount") {
      val tables = tablesOf(target)
      val store = newStore()
      val reader = new ParquetGraphRowSource(store)
      tables.foreach { t =>
        val rows = reader.rows(root, t).fold(e => fail(s"${t.name}: ${e.message}"), identity)
        assert(rows.size.toLong == t.rowCount, s"${t.name}: ${rows.size} rows vs ${t.rowCount}")
        t.partitionColumns.foreach { c =>
          assert(rows.forall(_.value.contains(c)), s"${t.name}: $c missing on a row")
          assert(
            rows.map(_.value(c).str).toSet.subsetOf(Windows),
            s"${t.name}: $c values ${rows.map(_.value(c).str).toSet}"
          )
          if t.rowCount > 0 then
            assert(
              rows.map(_.value(c).str).toSet == Windows,
              s"${t.name}: both window partitions must appear"
            )
        }
        GraphColumnContract.get(t.name).foreach { contract =>
          rows.zipWithIndex.foreach { (row, i) =>
            assert(
              contract.columnSet.subsetOf(row.value.keys.toSet),
              s"${t.name}[$i]: missing ${contract.columnSet -- row.value.keys.toSet}"
            )
            assert(
              GraphColumnContract.gate(contract, row, s"${t.name}[$i]").isEmpty,
              GraphColumnContract.gate(contract, row, s"${t.name}[$i]").toString
            )
          }
        }
      }
    }

  test("the neptune tables with a column contract are 13 and the nested provenance is an object") {
    val reader = new ParquetGraphRowSource(newStore())
    val withContract = tablesOf("neptune").filter(t => GraphColumnContract.get(t.name).isDefined)
    assert(withContract.size == 13, withContract.map(_.name).toString)
    withContract.foreach { t =>
      val rows = reader.rows(root, t).fold(e => fail(e.message), identity)
      rows.foreach { r =>
        assert(r.value("provenance").objOpt.isDefined, s"${t.name}: provenance is not an object")
      }
    }
  }

  // ------------------------------------------------------------------ 2. the loader mains rig

  private val reference: String =
    ConfigLoader.readReference().fold(es => throw new AssertionError(es.mkString), identity)

  private def envVar(key: String): String = ConfigContract.byName(key).envVar

  private val baseEnv: Map[String, String] = Map(
    "environment" -> "dev",
    "run.scope" -> "bounded",
    "aws.region" -> "xx-test-1",
    "aws.account_id" -> "000000000000",
    "storage.raw_bucket" -> Raw,
    "storage.curated_bucket" -> Curated,
    "storage.artifact_bucket" -> Artifact,
    "stores.vector_bucket" -> VectorBucket,
    "stores.dynamodb_table_prefix" -> Prefix,
    "stores.neptune_endpoint" -> "neptune.example:8182",
    "stores.neptune_writer_role_arn" -> "arn:aws:iam::000000000000:role/sc-smk-graph-loader",
    "stores.neptune_bulk_load_role_arn" -> "arn:aws:iam::000000000000:role/sc-smk-bulk",
    "models.embedding_model_id" -> "smk-embed-model",
    "models.embedding_model_version" -> "v1",
    "models.embedding_dimension" -> "8",
    "models.embedding_distance_metric" -> "cosine"
  ).map((k, v) => envVar(k) -> v)

  private def config(): Either[Vector[ConfigError], ConfigValues] =
    ConfigLoader.load(baseEnv, reference, None)

  private final class Capture:
    private val o = new ByteArrayOutputStream
    private val e = new ByteArrayOutputStream
    val out: LoaderOut =
      new LoaderOut(new PrintStream(o, true, UTF_8), new PrintStream(e, true, UTF_8))
    def stdout: String = new String(o.toByteArray, UTF_8).replace("\r\n", "\n")
    def stderr: String = new String(e.toByteArray, UTF_8).replace("\r\n", "\n")
    def all: String = stdout + stderr

  private val Model: EmbeddingModelIdentity =
    EmbeddingModelIdentity.of("smk-embed-model", "v1", 8, EmbeddingDistanceMetric.Cosine)
      .fold(e => throw new AssertionError(e.mkString("; ")), identity)

  private final class Rig:
    val store: InMemoryObjectStore = newStore()
    val ledger: InMemoryDynamoStore = new InMemoryDynamoStore(
      (for
        s <- RunScope.values.toVector
        e <- DeploymentEnvironment.values.toVector
        t <- new LedgerLayout(Prefix, e, s).allTables.toOption.get
      yield t).toSet
    )
    val target = new InMemoryGraphTarget()
    val layout: VectorLayout =
      VectorLayout.checked(VectorBucket, DeploymentEnvironment.Dev, RunScope.Bounded)
        .fold(e => throw new AssertionError(e.message), identity)
    val admin = new InMemoryVectorIndexAdmin(Set(VectorBucket))
    VectorIndexSpec.all(layout, Model).foreach(s => admin.adopt(s.toInfo))
    val vectors = new InMemoryVectorStore(layout.allIndexes.toSet, Model.dimension)
    val embedder = new DeterministicTextEmbedder(Model)
    val reader = new ParquetGraphRowSource(store)

    val adapters: LoaderAdapters = new LoaderAdapters:
      def objects(aws: AwsSettings, t: Int) = Right(store)
      def dynamo(aws: AwsSettings, t: Int) = Right(ledger)
      def graph(
          aws: AwsSettings,
          c: WriterGraphConnection,
          s: BulkStaging,
          bulk: CredentialRef,
          t: Int
      ) = Right(target: GraphTarget)
      def vectors(aws: AwsSettings, c: WriterVectorConnection, t: Int) =
        Right(VectorWriteParts(Rig.this.vectors, admin))
      def embedder(aws: AwsSettings, m: EmbeddingModelIdentity, t: Int) =
        Right(Rig.this.embedder: TextEmbedder)
      def tableReader() = Right(reader: GraphRowSource)
      def close(): Unit = ()

    def writes: (Int, Int, Int, Int) =
      (store.writeCount, ledger.writeCount, target.writeCalls, vectors.putCalls)

    private def go(f: (Capture) => Int): (Int, Capture) =
      val cap = new Capture
      (f(cap), cap)

    def runLoader(): (Int, Capture) = go(cap =>
      RunLoaderMain.run(
        Seq("--output-root", FixtureRoot, "--with-summary-texts"),
        config(),
        () => adapters,
        cap.out,
        RetryPolicy.NoWait
      )
    )
    def graphLoader(): (Int, Capture) = go(cap =>
      GraphLoaderMain.run(
        Seq("--output-root", FixtureRoot),
        config(),
        () => adapters,
        cap.out,
        RetryPolicy.NoWait
      )
    )
    def vectorLoader(): (Int, Capture) = go(cap =>
      VectorLoaderMain.run(
        Seq("--output-root", FixtureRoot),
        config(),
        () => adapters,
        cap.out,
        RetryPolicy.NoWait
      )
    )

  private def reading(name: String, store: InMemoryObjectStore): Vector[ujson.Obj] =
    val t = tablesOf("neptune").find(_.name == name).orElse(
      tablesOf("s3vectors").find(_.name == name)
    ).get
    new ParquetGraphRowSource(store).rows(root, t).fold(e => fail(e.message), identity)

  test("run loader, graph loader and vector loader exit 0 on the fixture; reruns write nothing") {
    val rig = new Rig
    val (c1, o1) = rig.runLoader()
    assert(c1 == LoaderExit.Ok, o1.all)
    val summaries = tablesOf("s3vectors").head.rowCount
    assert(
      o1.stdout.contains(s"summaryTexts=total:$summaries/created:$summaries"),
      o1.stdout
    )
    val (c2, o2) = rig.graphLoader()
    assert(c2 == LoaderExit.Ok, o2.all)
    val (c3, o3) = rig.vectorLoader()
    assert(c3 == LoaderExit.Ok, o3.all)

    // expected counts come from the neptune manifest: one node per node-table row, one edge per
    // edge-table row (authored, resolves_to, published_in, has_topic, affiliated_with, coauthor)
    val neptune = tablesOf("neptune")
    val expectedNodes = neptune.filter(_.role == "node").map(_.rowCount).sum
    val expectedEdges = neptune.filter(_.role == "edge").map(_.rowCount).sum
    assert(expectedNodes == 31L && expectedEdges == 50L, s"$expectedNodes/$expectedEdges")
    assert(rig.target.nodeCount.toLong == expectedNodes, s"nodes ${rig.target.nodeCount}")
    assert(rig.target.edgeCount.toLong == expectedEdges, s"edges ${rig.target.edgeCount}")
    assert(rig.vectors.vectorsPut > 0, "no vector was written")
    assert(
      rig.embedder.calls == summaries,
      s"embedder calls ${rig.embedder.calls} vs $summaries summaries"
    )

    val before = rig.writes
    val calls = rig.embedder.calls
    val (r1, p1) = rig.runLoader()
    val (r2, p2) = rig.graphLoader()
    val (r3, p3) = rig.vectorLoader()
    assert(r1 == LoaderExit.Ok, p1.all)
    assert(r2 == LoaderExit.Ok, p2.all)
    assert(r3 == LoaderExit.Ok, p3.all)
    assert(rig.writes == before, s"a rerun wrote: $before -> ${rig.writes}")
    assert(rig.embedder.calls == calls, "a rerun embedded text again")
    assert(rig.target.nodeCount.toLong == expectedNodes)
    assert(rig.target.edgeCount.toLong == expectedEdges)
  }

  // ------------------------------------------------------------------ 3. hand-derived coauthors

  test("Alma Testfixture's COAUTHORED_WITH edges per window are in the graph loader's writes") {
    val rig = new Rig
    assert(rig.runLoader()._1 == LoaderExit.Ok)
    assert(rig.graphLoader()._1 == LoaderExit.Ok)

    val researchers = reading("nodes/researchers", rig.store)
    val nameOf =
      researchers.map(r => r.value("researcherId").str -> r.value("displayName").str).toMap
    val alma = researchers.filter(_.value("displayName").str == "Alma Testfixture")
    assert(alma.size == 1, s"expected exactly one Alma Testfixture, found ${alma.size}")
    val almaId = alma.head.value("researcherId").str

    val coauthor = reading("edges/coauthor", rig.store)
    val mine = coauthor.filter(r =>
      r.value("researcherA").str == almaId || r.value("researcherB").str == almaId
    )
    def others(window: String): Set[String] =
      mine.filter(_.value("windowKey").str == window).map { r =>
        val a = r.value("researcherA").str
        val b = r.value("researcherB").str
        nameOf(if a == almaId then b else a)
      }.toSet
    // README of the fixture: hand-derived expectation
    assert(
      others("2020-2021") == Set("Boris Testfixture", "Cleo Testfixture", "Dario Testfixture"),
      others("2020-2021").toString
    )
    assert(
      others("2022-2023") ==
        Set("Elin Testfixture", "Farid Testfixture", "D. Testfixture"),
      others("2022-2023").toString
    )
    assert(mine.size == 6, s"${mine.size} coauthor rows touch Alma")

    // each of those rows is a COAUTHORED_WITH edge in the graph, stored once with the endpoints in
    // canonical (sorted) order and carrying its window
    val inventory = rig.target.inventory.fold(e => fail(e.message), identity)
    mine.foreach { r =>
      val id = r.value("edgeId").str
      val e = inventory.edges.getOrElse(id, fail(s"edge $id was not written"))
      assert(e.edgeType == EdgeType.CoauthoredWith, id)
      val ends = Set(r.value("researcherA").str, r.value("researcherB").str)
      assert(Set(e.fromId, e.toId) == ends, id)
      assert(e.fromId < e.toId, s"$id is not stored in canonical order")
      assert(rig.target.node(e.fromId).isDefined && rig.target.node(e.toId).isDefined, id)
    }
    val almaEdgesInGraph = inventory.edges.values.filter(e =>
      e.edgeType == EdgeType.CoauthoredWith && (e.fromId == almaId || e.toId == almaId)
    )
    assert(almaEdgesInGraph.size == 6, s"graph holds ${almaEdgesInGraph.size} Alma coauthor edges")
  }
