package scholarchain.spark.pipeline

import java.nio.file.{Files, Path}

import org.apache.spark.sql.DataFrame

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.spark.{RunOutcome, SparkAnalytics}
import scholarchain.spark.config.EffectiveConfig
import scholarchain.spark.io.{Decoders, Inputs}
import scholarchain.spark.testkit.{Fixture, LocalSpark}

/** Real-data rehearsal defect (Phase 15, local n10000): Hadoop's TeamPairJob creates
  * `team-pairs/oversize-teams/` only when at least one oversize team exists, so a run with none
  * leaves no path, and Spark failed with "Path does not exist". Only that one optional input may be
  * missing (counted as `input.oversize-teams.paths_missing`); required inputs still fail.
  *
  * Known inputs: the Fixture (its one oversize team is W8). Cases: (1) oversize path missing, (2)
  * oversize path present but empty (only `_SUCCESS`), (3) the Fixture's oversize path, (4) a
  * missing required path (works).
  */
class OptionalOversizeInputSpec extends AnyFunSuite:
  private lazy val spark = LocalSpark.session
  private lazy val root: Path = LocalSpark.tempDir("optional-oversize")
  private lazy val written = Fixture.write(root.resolve("in"), root.resolve("out"))

  private def settingsWith(oversize: Vector[String], out: String) =
    written.settings.copy(
      inputs = written.settings.inputs.copy(oversizeTeams = oversize),
      outputRoot = root.resolve(out).toString,
      checkpointDir = root.resolve(s"ckpt-$out").toString
    )

  private def runWith(oversize: Vector[String], out: String): RunOutcome =
    val cfg = EffectiveConfig.of(settingsWith(oversize, out), written.config).toOption.get
    SparkAnalytics.run(spark, cfg)

  private lazy val missingDir: String = root.resolve("no-such-oversize-teams").toString
  private lazy val emptyDir: String =
    val d = root.resolve("empty-oversize-teams")
    Files.createDirectories(d)
    Files.write(d.resolve("_SUCCESS"), Array.emptyByteArray)
    d.toString

  private lazy val missing: RunOutcome = runWith(Vector(missingDir), "o-missing")
  private lazy val empty: RunOutcome = runWith(Vector(emptyDir), "o-empty")
  private lazy val present: RunOutcome = runWith(written.settings.inputs.oversizeTeams, "o-present")

  private def table(o: RunOutcome, name: String): DataFrame =
    spark.read.parquet(s"${o.outputDir}/$name")

  /** Data columns only: the run-scoped columns (the `provenance` struct carries the run ID, and a
    * few tables have a `runId` column) differ by design, because the configured oversize path is
    * part of the input digests and so of the run ID.
    */
  private val RunScoped = Seq("provenance", "runId")

  private def rows(o: RunOutcome, name: String): Set[String] =
    val t = table(o, name)
    t.select(t.columns.filterNot(RunScoped.contains).map(t.col)*).collect().map(_.toString).toSet

  test("a missing oversize-teams path is an empty input: the run completes and counts it") {
    assert(!Files.exists(Path.of(missingDir)))
    assert(missing.status == "COMPLETE", missing.invariants.filter(_._2 > 0))
    assert(missing.exitCode == 0)
    assert(missing.counters("input.oversize-teams.paths_missing") == 1L)
    assert(missing.counters("input.oversize-teams.records") == 0L)
    assert(missing.invariants.values.forall(_ == 0L))
  }

  test("a present (empty) oversize-teams path does not count as missing") {
    assert(empty.status == "COMPLETE")
    assert(empty.counters("input.oversize-teams.paths_missing") == 0L)
  }

  test("missing oversize path gives the same outputs as an empty oversize input") {
    // The run IDs differ (the configured input path is part of the run identity), so the tables
    // are compared by data columns, without the run-scoped provenance.
    assert(missing.runId != empty.runId)
    assert(missing.status == "COMPLETE" && empty.status == "COMPLETE")
    assert(missing.counters("input.oversize-teams.paths_missing") == 1L)
    assert(empty.counters("input.oversize-teams.paths_missing") == 0L)
    Seq(
      "nodes/researchers",
      "edges/coauthor",
      "edges/coauthor_support",
      "metrics/researcher",
      "components/members",
      "communities/members"
    ).foreach(t => assert(rows(missing, t) == rows(empty, t), t))
    assert(rows(missing, "nodes/researchers").nonEmpty)
    // Without the oversize report no work is marked oversize (visible, not hidden).
    assert(missing.counters("metrics.oversize_teams") == 0L)
  }

  test("an existing oversize path is still read") {
    assert(present.status == "COMPLETE")
    assert(present.counters("input.oversize-teams.paths_missing") == 0L)
    assert(present.counters("input.oversize-teams.records") == 1L)
    assert(present.counters("metrics.oversize_teams") == 1L)
  }

  test("a missing required path still fails") {
    val bad = written.settings.copy(
      inputs = written.settings.inputs.copy(works = Vector(root.resolve("no-such-works").toString))
    )
    val cfg = EffectiveConfig.of(bad, written.config).toOption.get
    val e = intercept[IllegalArgumentException](SparkAnalytics.run(spark, cfg))
    assert(e.getMessage.contains("inputs.works"), e.getMessage)
    assert(e.getMessage.contains("does not exist"))
  }

  test("Inputs.load: a missing required path fails, the optional kind returns zero records") {
    val ctx = RunContext(
      spark,
      EffectiveConfig.of(written.settings, written.config).toOption.get,
      "test-run-optional-oversize",
      root.resolve("out-direct").toString,
      root.resolve("ckpt-direct").toString,
      "ssv:test"
    )
    spark.sparkContext.setCheckpointDir(root.resolve("ckpt-direct").toString)
    assert(Inputs.load(ctx, Decoders.OversizeTeams, Vector(missingDir)).count() == 0L)
    assert(ctx.counters("input.oversize-teams.paths_missing") == 1L)
    intercept[org.apache.spark.sql.AnalysisException](
      Inputs.load(ctx, Decoders.Works, Vector(root.resolve("no-such-works").toString)).count()
    )
  }
