package scholarchain.spark

import java.nio.file.{Files, Path}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigContract, ConfigEntry, ConfigSource, ConfigValues}
import scholarchain.spark.config.{EffectiveConfig, PathQuery, SparkJobSettings}
import scholarchain.spark.pipeline.InputDigests
import scholarchain.spark.testkit.{Fixture, LocalSpark}

/** Configuration-size limits (Phase 6 backlog NIT-3, Phase 7 D-06 b): `maxPathQueries` and
  * `maxInputFiles` in the Spark job settings, and the core `graph.max_windows` cap as Spark records
  * it. Each limit is a configured value; exceeding it is a configuration error before any output is
  * written (exit 2).
  *
  * Hand-checkable expectations:
  *   - the Fixture has 4 path queries and 11 visible input files: one `part-r-00000` per (input,
  *     dataset) partition, i.e. works, teams and pairs 2 each (dblp and openalex), oversize-teams,
  *     venues, topics and institutions 1 each, plus the er-decisions file = 11; `_SUCCESS` files
  *     are hidden and not counted;
  *   - limit = count is accepted, limit = count - 1 is rejected;
  *   - each limit itself must lie in [1, ceiling];
  *   - the limits are operational: recorded in operationalJson, never in the config digest.
  */
class LimitsSpec extends AnyFunSuite:
  private val root = LocalSpark.tempDir("limits")
  private val written = Fixture.write(root.resolve("in"), root.resolve("out"))
  private val job = written.settings

  test("maxPathQueries: at the limit accepted, one more rejected with a single error") {
    val n = job.pathQueries.size
    assert(n == 4)
    assert(SparkJobSettings.validate(job.copy(maxPathQueries = n)).isRight)
    val over = SparkJobSettings.validate(job.copy(maxPathQueries = n - 1)).left.toOption.get
    assert(over == Vector(s"pathQueries: $n queries exceed maxPathQueries = ${n - 1}"))
    // An over-limit list is reported once; its entries are not checked or echoed one by one.
    val many = (1 to 5).map(i => PathQuery("bad id", " ", s"t$i")).toVector
    val errs = SparkJobSettings.validate(job.copy(pathQueries = many, maxPathQueries = 4))
      .left.toOption.get
    assert(errs == Vector("pathQueries: 5 queries exceed maxPathQueries = 4"))
  }

  test("maxPathQueries and maxInputFiles must each lie in [1, ceiling]") {
    assert(SparkJobSettings.MaxPathQueriesCeiling == 1000)
    assert(SparkJobSettings.MaxInputFilesCeiling == 100000)
    def ok(s: SparkJobSettings) = SparkJobSettings.validate(s).isRight
    assert(ok(job.copy(maxPathQueries = SparkJobSettings.MaxPathQueriesCeiling)))
    assert(ok(job.copy(maxInputFiles = SparkJobSettings.MaxInputFilesCeiling)))
    assert(!ok(job.copy(maxPathQueries = SparkJobSettings.MaxPathQueriesCeiling + 1)))
    assert(!ok(job.copy(maxInputFiles = SparkJobSettings.MaxInputFilesCeiling + 1)))
    Seq(0, -1).foreach { v =>
      val e1 = SparkJobSettings.validate(job.copy(maxPathQueries = v)).left.toOption.get
      assert(e1.exists(_.startsWith("maxPathQueries must be >= 1")), e1)
      val e2 = SparkJobSettings.validate(job.copy(maxInputFiles = v)).left.toOption.get
      assert(e2.exists(_.startsWith("maxInputFiles must be >= 1")), e2)
    }
    // Both limits are required fields of spark-job-settings-v2; a file without one is refused,
    // and a v1 file (which never had them) is refused by version.
    val json = ujson.read(upickle.default.write(job))
    Seq("maxPathQueries", "maxInputFiles").foreach { k =>
      val j = ujson.copy(json)
      j.obj.remove(k)
      assert(SparkJobSettings.parse(ujson.write(j)).isLeft, k)
    }
    val v1 = ujson.copy(json)
    v1("settingsVersion") = "spark-job-settings-v1"
    assert(SparkJobSettings.parse(ujson.write(v1)).isLeft)
    assert(SparkJobSettings.Version == "spark-job-settings-v2")
  }

  test("an over-limit pathQueries list fails main's composition before the job runs") {
    val text = upickle.default.write(job.copy(maxPathQueries = 3))
    var executed = 0
    val result = SparkAnalytics.runConfigured(
      text,
      Right(written.config),
      _ => {
        executed += 1
        Left(Vector("not reached"))
      }
    )
    assert(executed == 0)
    assert(result == Left(Vector("pathQueries: 4 queries exceed maxPathQueries = 3")))
    assert(SparkAnalytics.exitCode(result) == 2)
  }

  private def hconf = LocalSpark.session.sparkContext.hadoopConfiguration

  test("maxInputFiles: InputDigests.list accepts the exact file count, rejects one fewer") {
    val all = InputDigests.list(hconf, job.inputs.all, SparkJobSettings.MaxInputFilesCeiling)
      .toOption.get
    val n = all.map(_._3.size).sum
    assert(n == 11, all)
    assert(all.forall(_._3.forall(f => !f.contains("_SUCCESS"))))
    val atLimit = InputDigests.list(hconf, job.inputs.all, n)
    assert(atLimit == Right(all))
    val over = InputDigests.list(hconf, job.inputs.all, n - 1).left.toOption.get
    assert(
      over.size == 1 && over.forall(_.startsWith(s"inputs: more than maxInputFiles = ${n - 1}"))
    )
    // The per-input listing stops at its bound: never more than `stopAfter` names.
    val works = job.inputs.works.mkString
    assert(InputDigests.files(hconf, works, 1).size == 1)
    assert(InputDigests.files(hconf, works, 100).size == 2)
  }

  test("maxInputFiles exceeded: main's composition exits 2 and writes no output or checkpoint") {
    val outRoot = Path.of(job.outputRoot)
    val checkpoints = Path.of(job.checkpointDir)
    val text = upickle.default.write(job.copy(maxInputFiles = 10))
    var executed = 0
    val result = SparkAnalytics.runConfigured(
      text,
      Right(written.config),
      cfg => {
        executed += 1
        SparkAnalytics.runChecked(LocalSpark.session, cfg)
      }
    )
    assert(executed == 1)
    assert(result.isLeft, result)
    assert(result.left.toOption.get.exists(_.startsWith("inputs: more than maxInputFiles = 10")))
    assert(SparkAnalytics.exitCode(result) == SparkAnalytics.ConfigurationErrorExit)
    assert(!Files.exists(outRoot), outRoot)
    assert(!Files.exists(checkpoints), checkpoints)
    // `run` (the non-Either entry point) refuses the same configuration by exception.
    val cfg = EffectiveConfig.of(job.copy(maxInputFiles = 10), written.config).toOption.get
    assertThrows[IllegalArgumentException](SparkAnalytics.run(LocalSpark.session, cfg))
    assert(!Files.exists(outRoot), outRoot)
  }

  test("limits are operational: in operationalJson, never in the config digest") {
    val cfg = EffectiveConfig.of(job, written.config).toOption.get
    val other = cfg.copy(job = job.copy(maxPathQueries = 7, maxInputFiles = 11))
    assert(other.digest == cfg.digest && other.summaryConfigDigest == cfg.summaryConfigDigest)
    Seq("maxPathQueries", "maxInputFiles").foreach(k => assert(!cfg.canonicalJson.contains(k), k))
    assert(!cfg.canonicalJson.contains(ConfigContract.MaxWindowsKey))
    val op = other.operationalJson
    assert(op("job.maxPathQueries").num == 7.0)
    assert(op("job.maxInputFiles").num == 11.0)
    // Core graph.max_windows (reference default 64) is recorded with the other limits.
    assert(EffectiveConfig.MaxWindowsOperationalKey == "core.graph.max_windows")
    assert(op(EffectiveConfig.MaxWindowsOperationalKey).num == cfg.graph.maxWindows.toDouble)
    assert(cfg.graph.maxWindows == 64)
    val capped = ConfigValues(written.config.entries.updated(
      ConfigContract.MaxWindowsKey,
      ConfigEntry(Some("2"), ConfigSource.Environment)
    ))
    val c2 = EffectiveConfig.of(job, capped).toOption.get
    assert(c2.operationalJson(EffectiveConfig.MaxWindowsOperationalKey).num == 2.0)
    assert(c2.digest == cfg.digest)
    // One window over the cap is a configuration error from core (Fixture has 2 windows).
    val tight = ConfigValues(written.config.entries.updated(
      ConfigContract.MaxWindowsKey,
      ConfigEntry(Some("1"), ConfigSource.Environment)
    ))
    assert(EffectiveConfig.of(job, tight).left.toOption.get.exists(_.startsWith("graph.windows")))
  }
