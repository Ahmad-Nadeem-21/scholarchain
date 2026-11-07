package scholarchain.spark.smoke

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.col

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{ChunkId, ContentHash, RunId}
import scholarchain.spark.SparkAnalytics
import scholarchain.spark.pipeline.LoadManifests
import scholarchain.spark.smoke.SmokeFixture.*
import scholarchain.spark.testkit.LocalSpark

/** Phase 14 smoke fixture (work order 13-F1): the committed directory
  * `src/test/resources/smoke-fixture/` is the output of the real Spark job over the synthetic
  * inputs of SmokeFixture.
  *
  * Equality rule of the drift test: every non-Parquet file is compared BYTE FOR BYTE, except the
  * plan text files under `run/plans` (compared with Spark expression IDs masked) and
  * `run/run-metrics.json`, which holds wall-clock stage timings and shuffle sizes (`stageMetrics`)
  * that differ between runs; it is compared as JSON with the `stageMetrics` member removed. Parquet
  * tables are compared LOGICALLY (same schema, same multiset of rows): row order inside a part file
  * follows shuffle fetch order and is not byte-stable.
  *
  * Regeneration (writes the committed directory; never run by `sbt check`):
  * {{{
  *   SMOKE_FIXTURE_WRITE=1 sbt "sparkAnalytics/testOnly scholarchain.spark.smoke.SmokeFixtureSpec"
  * }}}
  * Retargeting a copy to the real S3 location (writes only to the given directory):
  * {{{
  *   SMOKE_FIXTURE_S3_ROOT=s3://BUCKET/PREFIX SMOKE_FIXTURE_OUT_DIR=<new dir> \
  *     sbt "sparkAnalytics/testOnly scholarchain.spark.smoke.SmokeFixtureSpec"
  * }}}
  */
class SmokeFixtureSpec extends AnyFunSuite:
  private lazy val spark = LocalSpark.session
  private val Question =
    "Who are the coauthors of Alma Testfixture and which joint publications support that?"

  private val Writing = sys.env.get("SMOKE_FIXTURE_WRITE").contains("1")
  private val resourceDir = Path.of("src", "test", "resources", "smoke-fixture")

  /** The committed fixture as seen by the tests (the copy sbt put on the test classpath). */
  private lazy val committed: Path =
    val url = getClass.getResource("/smoke-fixture/SHA256SUMS")
    assert(url != null, "smoke-fixture is not on the test classpath")
    Path.of(url.toURI).getParent

  private lazy val runDir: Path =
    val s = Files.list(committed)
    try s.iterator.asScala.filter(p => p.getFileName.toString.startsWith("run=")).toVector match
        case Vector(one) => one
        case other => fail(s"expected exactly one run= directory, found $other")
    finally s.close()

  private def read(p: Path): String = new String(Files.readAllBytes(p), UTF_8)
  private def json(rel: String): ujson.Value = ujson.read(read(runDir.resolve(rel)))
  private def table(name: String): DataFrame = spark.read.parquet(s"${runDir}/$name")

  private def readmeText(
      run: SmokeFixtureGenerator.Generated,
      sums: Vector[String],
      bytes: Long
  ): String =
    val runId = run.outcome.runId
    s"""# Smoke fixture (Phase 14)
       |
       |SYNTHETIC data only. Every researcher is named "... Testfixture", every source record ID
       |contains "smoke", and no real person or publication is described. The `dblp` and `openalex`
       |source types are only the slots the identity anchors require. No third-party data and no
       |dataset license applies.
       |
       |This directory is the real output of the ScholarChain Spark job (`SparkAnalytics.run`:
       |identity, coauthor graph, metrics, components, communities, bridges, k-core, paths, temporal
       |comparison, semantic summaries, export tables, load manifests, run manifest, run metrics, and
       |the `_RUN_SUCCESS` completion marker) over the inputs of `SmokeFixture`
       |(`modules/spark/src/test/scala/scholarchain/spark/smoke/`). It is generated, not hand-written.
       |
       |## Values for the human (smoke deploy)
       |
       || Item | Value |
       || --- | --- |
       || snapshot label (`snapshot_label`, `snapshotId`) | `$Snapshot` |
       || run ID | `$runId` |
       || run directory | `${run.runDir}` |
       || run scope | `bounded` |
       || graph windows (`SCHOLARCHAIN_GRAPH_WINDOWS`) | `$Windows` (inclusive year windows) |
       || graph policy (`SCHOLARCHAIN_GRAPH_POLICY_VERSION`) | `$GraphPolicy` |
       || identity policy (`SCHOLARCHAIN_IDENTITY_POLICY_VERSION`) | `$IdentityPolicy` |
       || max path depth (`SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH`) | `$MaxPathDepth` |
       || metric version | `metrics-smoke-v1` |
       || load manifest version | `${LoadManifests.Version}` |
       || total size | $bytes bytes |
       |
       |The size is dominated by the export format itself: about 50 small Parquet files, each with a
       |footer that carries the full Spark schema (every table has a nested `provenance` struct), plus
       |`run/run-metrics.json` (stage timings). Nothing was added beyond what the job writes.
       |
       |Suggested smoke question (names a fixture researcher):
       |
       |    $Question
       |
       |Hand-derivable expectation: Alma Testfixture has coauthors Boris Testfixture (works s1 and s2),
       |Cleo Testfixture (s1) and Dario Testfixture (s3) in window 2020-2021, and Elin Testfixture
       |(s4, s5), Farid Testfixture (s5) and an unresolved "D. Testfixture" (s4) in window 2022-2023.
       |
       |## Placeholder S3 location
       |
       |The storage loaders require a manifest to name the S3 location it is read from. This committed
       |copy names the placeholder `${SmokeFixtureGenerator.PlaceholderRoot}/${run.runDir}` in the four
       |load manifests (`outputRoot`) and in `run/run-metrics.json`. Make a copy that names your real
       |location, then upload that copy's `${run.runDir}` directory to `s3://BUCKET/PREFIX/`:
       |
       |    SMOKE_FIXTURE_S3_ROOT=s3://BUCKET/PREFIX SMOKE_FIXTURE_OUT_DIR=<new empty dir> \\
       |      sbt "sparkAnalytics/testOnly scholarchain.spark.smoke.SmokeFixtureSpec"
       |
       |Only text files change (the placeholder root is replaced); Parquet files are copied unchanged,
       |so the checksums below hold for the committed placeholder form only.
       |
       |## Regeneration
       |
       |    SMOKE_FIXTURE_WRITE=1 sbt "sparkAnalytics/testOnly scholarchain.spark.smoke.SmokeFixtureSpec"
       |
       |`sbt check` runs the same spec without the variable: it regenerates into a temporary directory
       |and asserts equality with this directory. Non-Parquet files are compared byte for byte,
       |except `run/plans/*.txt` (compared with Spark expression IDs such as `#123` masked) and
       |`run/run-metrics.json`, which is compared as JSON without its `stageMetrics` member
       |(wall-clock stage timings and shuffle sizes differ between runs). Parquet tables are compared
       |logically (same schema, same multiset of rows) because row order inside a part file follows
       |shuffle fetch order and is not byte-stable. The Parquet bytes below are those of the
       |committed copy.
       |
       |Normalizations applied by the generator to the raw run directory (no record changes):
       |Hadoop `.crc` files are not copied; the random job UUID is removed from Parquet part file names;
       |the generation-time output directory is replaced by the placeholder S3 location above; the
       |absolute working directory in `run/plans/*.txt` becomes `<WORKDIR>`. The run ID does not depend
       |on the machine: the input paths are fixed relative paths and the code version is 40 zeros.
       |
       |## SHA-256 of every file (same content as `SHA256SUMS`)
       |
       |```
       |${sums.mkString("\n")}
       |```
       |""".stripMargin

  private def writeCommitted(): Unit =
    Files.createDirectories(resourceDir)
    val old = Files.list(resourceDir)
    val stale =
      try old.iterator.asScala.toVector
      finally old.close()
    stale.foreach { p =>
      if Files.isDirectory(p) && p.getFileName.toString.startsWith("run=") then
        val s = Files.walk(p)
        try s.iterator.asScala.toVector.reverse.foreach(Files.delete(_))
        finally s.close()
      else Files.delete(p)
    }
    val gen = SmokeFixtureGenerator.generate(spark, resourceDir)
    val sums = SmokeFixtureGenerator.checksumLines(resourceDir)
    val bytes = SmokeFixtureGenerator.totalBytes(resourceDir)
    Files.write(resourceDir.resolve("SHA256SUMS"), (sums.mkString("\n") + "\n").getBytes(UTF_8))
    Files.write(
      resourceDir.resolve("README.md"),
      readmeText(gen, sums, bytes).getBytes(UTF_8)
    )
    info(s"wrote ${resourceDir.toAbsolutePath}: ${sums.size} files, $bytes bytes, ${gen.runDir}")

  if Writing then
    test("WRITE MODE: regenerate the committed smoke fixture") {
      writeCommitted()
    }

  private def nonWrite(name: String)(body: => Any): Unit =
    if !Writing then test(name)(body)

  private val retargetTo = sys.env.get("SMOKE_FIXTURE_S3_ROOT")
  private val retargetOut = sys.env.get("SMOKE_FIXTURE_OUT_DIR")
  if retargetTo.isDefined && retargetOut.isDefined then
    test("RETARGET MODE: copy the fixture naming the real S3 location") {
      val out = Path.of(retargetOut.get)
      assert(!Files.exists(out) || Files.list(out).count() == 0L, "output dir must be empty")
      Files.createDirectories(out)
      SmokeFixtureGenerator.retarget(committed, out, retargetTo.get)
      info(s"wrote retargeted copy to ${out.toAbsolutePath}")
    }

  if !Writing then
    test("regenerating the fixture reproduces the committed files (bytes; run metrics as JSON)") {
      val tmp = LocalSpark.tempDir("smoke-regen")
      val gen = SmokeFixtureGenerator.generate(spark, tmp)
      val fresh = tmp.resolve(gen.runDir)
      assert(gen.runDir == runDir.getFileName.toString, "run ID drifted")
      val mine = SmokeFixtureGenerator.allFiles(fresh).map(SmokeFixtureGenerator.rel(fresh, _))
      val theirs = SmokeFixtureGenerator.allFiles(runDir).map(SmokeFixtureGenerator.rel(runDir, _))
      assert(mine == theirs, s"file sets differ: ${mine.diff(theirs)} vs ${theirs.diff(mine)}")
      val metrics = "run/run-metrics.json"
      mine.filterNot(_.endsWith(".parquet")).foreach { name =>
        if name == metrics then
          def stable(p: Path) =
            val j = ujson.read(read(p))
            j.obj.remove("stageMetrics")
            j
          assert(stable(fresh.resolve(name)) == stable(runDir.resolve(name)), name)
        else if name.startsWith("run/plans/") then
          // Physical plan text: Spark expression IDs (`#123`) depend on the session's history.
          def plan(p: Path) = read(p).replaceAll("#[0-9]+", "#")
          assert(plan(fresh.resolve(name)) == plan(runDir.resolve(name)), name)
        else
          assert(
            Files.readAllBytes(fresh.resolve(name)).sameElements(
              Files.readAllBytes(runDir.resolve(name))
            ),
            s"$name differs"
          )
      }
      // Parquet: same schema and same multiset of rows per table (row order inside a part file
      // is not byte-stable across runs: it follows shuffle fetch order).
      val tables = ujson.read(read(runDir.resolve(metrics)))("tables").arr.map(_("name").str)
      assert(tables.size == 36)
      tables.foreach { t =>
        val a = spark.read.parquet(s"$fresh/$t")
        val b = spark.read.parquet(s"$runDir/$t")
        assert(a.schema == b.schema, t)
        def rows(df: DataFrame) = df.collect().map(_.toString).sorted.toVector
        assert(rows(a) == rows(b), s"$t rows differ")
      }
    }

  nonWrite(
    "SHA256SUMS lists every committed file with its hash; the README carries the same lines"
  ) {
    val sums = read(committed.resolve("SHA256SUMS")).linesIterator.toVector
    assert(sums == SmokeFixtureGenerator.checksumLines(committed))
    val readme = read(committed.resolve("README.md"))
    sums.foreach(l => assert(readme.contains(l), l))
    assert(readme.contains(Snapshot) && readme.contains(Windows) && readme.contains(GraphPolicy))
    assert(readme.contains(IdentityPolicy) && readme.contains(Question))
    assert(readme.contains(runDir.getFileName.toString))
    assert(Question.length <= 300 && Question.matches("[A-Za-z0-9 .,?:;'()_-]{1,300}"))
  }

  nonWrite("size, bounded scope, completion marker, and no machine-specific text") {
    assert(SmokeFixtureGenerator.totalBytes(committed) < 600 * 1024)
    val allText = SmokeFixtureGenerator.allFiles(runDir).filterNot(_.toString.endsWith(".parquet"))
    allText.foreach { f =>
      val t = read(f)
      val abs = Path.of("").toAbsolutePath.toString
      assert(!t.contains(abs) && !t.contains(abs.replace('\\', '/')), f.toString)
      assert(!t.contains("Users") && !t.contains("konum"), f.toString)
    }
    val runId = json("run/run-manifest.json")("stage").str
    assert(runId == "spark-analytics")
    assert(read(runDir.resolve(SparkAnalytics.CompletionMarker)).trim ==
      json("load-manifests/dynamodb.json")("runId").str)
    assert(RunId.isValid(json("load-manifests/dynamodb.json")("runId").str))
    Seq("neptune", "s3vectors", "s3", "dynamodb").foreach { t =>
      val j = json(s"load-manifests/$t.json")
      assert(j("runScope").str == "bounded" && j("runStatus").str == "COMPLETE", t)
      assert(j("loadable").bool && j("manifestVersion").str == LoadManifests.Version, t)
      assert(
        j("outputRoot").str ==
          s"${SmokeFixtureGenerator.PlaceholderRoot}/${runDir.getFileName}",
        t
      )
    }
    val metrics = json("run/run-metrics.json")
    assert(metrics("invariantFailures").num == 0.0)
    assert(metrics("invariants").obj.values.forall(_.num == 0.0))
    assert(metrics("snapshot").str == Snapshot)
    assert(metrics("graphPolicyVersion").str == GraphPolicy)
    assert(metrics("identityPolicyVersion").str == IdentityPolicy)
    assert(metrics("windows").arr.map(_("key").str).toVector == Vector("2020-2021", "2022-2023"))
  }

  nonWrite("known graph: Alma has 3 distinct coauthors per window and shared works as evidence") {
    def strs(r: Row, c: String) = r.getAs[scala.collection.Seq[String]](c).toVector
    val researchers = table("nodes/researchers").collect()
    val names = researchers.map(r => r.getAs[String]("researcherId")).toSet
    assert(researchers.length == 7 && names.size == 7)
    val mentions = table("nodes/author_mentions").collect()
      .map(r => r.getAs[String]("mentionId") -> r.getAs[String]("resolutionStatus")).toMap
    // Alma's five mentions are one LINKED identity; the UNRESOLVED "D. Testfixture" stays apart.
    assert(mentions(m(4, 3)) != "LINKED" && mentions(m(1, 1)) == "LINKED")
    val alma = table("nodes/researchers").collect()
      .find(r => strs(r, "mentionIds").contains(m(1, 1))).get
    assert(strs(alma, "mentionIds").toSet == Set(m(1, 1), m(2, 1), m(3, 1), m(4, 1), m(5, 1)))
    val id = alma.getAs[String]("researcherId")
    val metrics = table("metrics/researcher").where(col("researcherId") === id).collect()
      .map(r => r.getAs[String]("windowKey") -> r).toMap
    assert(metrics("2020-2021").getAs[Long]("publicationCount") == 3L)
    assert(metrics("2020-2021").getAs[Long]("distinctCoauthorCount") == 3L)
    assert(metrics("2022-2023").getAs[Long]("publicationCount") == 2L)
    assert(metrics("2022-2023").getAs[Long]("distinctCoauthorCount") == 3L)
    assert(strs(metrics("2020-2021"), "maximumTeamWorkIds") == Vector(workId(1)))
    // Joint works with Boris (s1, s2): the COAUTHORED_WITH edge and its support rows.
    val boris = table("nodes/researchers").collect()
      .find(r => strs(r, "mentionIds").contains(m(1, 2))).get.getAs[String]("researcherId")
    val (a, b) = if id < boris then (id, boris) else (boris, id)
    val edge = table("edges/coauthor")
      .where(
        col("researcherA") === a && col("researcherB") === b && col("windowKey") === "2020-2021"
      )
      .collect().head
    assert(edge.getAs[Long]("jointPublicationCount") == 2L)
    assert(edge.getAs[Int]("firstCollaborationYear") == 2020)
    assert(edge.getAs[Int]("lastCollaborationYear") == 2021)
    val support = table("edges/coauthor_support")
      .where(col("edgeId") === edge.getAs[String]("edgeId")).select("workId").collect()
      .map(_.getString(0)).toSet
    assert(support == Set(workId(1), workId(2)))
    // Path: Boris to Dario in the early window, found in 2 hops.
    val p = table("paths/results").where(col("queryId") === "boris-dario" &&
      col("windowKey") === "2020-2021").collect().head
    assert(p.getAs[String]("status") == "FOUND" && p.getAs[Int]("length") == 2)
  }

  nonWrite("semantic summaries name the fixture researcher and carry content hashes") {
    val docs = table("semantic/summaries").collect()
    assert(docs.nonEmpty)
    docs.foreach { r =>
      val t = r.getAs[String]("text")
      assert(r.getAs[String]("textHash") == ContentHash.of(t))
      assert(ChunkId.isValid(r.getAs[String]("summaryId")))
      assert(r.getAs[String]("snapshotId") == Snapshot)
    }
    val profile = docs.filter(_.getAs[String]("documentType") == "researcher-profile")
      .map(_.getAs[String]("text")).filter(_.contains(s"""source_name="$Alma""""))
    assert(profile.length >= 2, "an Alma profile per window")
    assert(profile.exists(_.contains("Publications (P): 3.")))
    assert(profile.exists(_.contains("Distinct coauthors (C): 3.")))
  }

  nonWrite("every exported table carries provenance with run ID, snapshot, schema and policy") {
    val runId = json("load-manifests/dynamodb.json")("runId").str
    val tables = json("run/run-metrics.json")("tables").arr.map(_("name").str)
    assert(tables.size == 36)
    val passThrough = Set(
      "nodes/source_works",
      "nodes/author_mentions",
      "nodes/venues",
      "nodes/institutions",
      "nodes/topics",
      "edges/work_relations"
    )
    tables.foreach { name =>
      val df = table(name)
      assert(df.columns.contains("provenance"), name)
      assert(
        df.where(
          col("provenance.runId").isNull || col("provenance.snapshot").isNull ||
            col("provenance.schemaVersion").isNull || col("provenance.sourceRecordId").isNull
        ).count() == 0L,
        name
      )
      if !passThrough(name) then
        assert(df.where(col("provenance.runId") =!= runId).count() == 0L, name)
        assert(df.where(col("provenance.snapshot") =!= Snapshot).count() == 0L, name)
    }
  }

  nonWrite("retarget replaces the placeholder S3 root in text files and leaves Parquet unchanged") {
    val out = LocalSpark.tempDir("smoke-retarget")
    SmokeFixtureGenerator.retarget(committed, out, "s3://my-bucket.example/a/b")
    val dir = out.resolve(runDir.getFileName)
    val m = ujson.read(read(dir.resolve("load-manifests/neptune.json")))
    assert(m("outputRoot").str == s"s3://my-bucket.example/a/b/${runDir.getFileName}")
    assert(
      !read(dir.resolve("run/run-metrics.json")).contains(SmokeFixtureGenerator.PlaceholderRoot)
    )
    val parquet = SmokeFixtureGenerator.allFiles(runDir).filter(_.toString.endsWith(".parquet"))
    assert(parquet.nonEmpty)
    parquet.foreach { p =>
      val q = dir.resolve(SmokeFixtureGenerator.rel(runDir, p))
      assert(Files.readAllBytes(p).sameElements(Files.readAllBytes(q)))
    }
  }
