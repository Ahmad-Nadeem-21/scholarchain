package scholarchain.spark

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.spark.config.{EffectiveConfig, SparkJobSettings}
import scholarchain.spark.testkit.{Fixture, LocalSpark}

/** FIXTURE: the three optional Phase 15 settings (`maxSummariesPerType`, `knownNeighbourCount`,
  * `emitRunStats`) keep every existing settings file and run identity unchanged and validate their
  * values.
  *
  * Hand-checkable expectations:
  *   - a settings file without the keys parses (all three take their defaults) and writing the
  *     defaults omits the keys, so the canonical JSON, the run digest, and the operational JSON of
  *     a run without them are exactly what they were before the fields existed;
  *   - a non-empty cap map is a logical setting (it changes which summary rows exist): it changes
  *     both digests; `knownNeighbourCount` and `emitRunStats` only add files, so they change
  *     neither digest and appear in the operational JSON;
  *   - rejected: an unknown document type, a cap of 0 or below, a cap above the ceiling, a negative
  *     or too large `knownNeighbourCount`.
  */
class SemanticCapSettingsSpec extends AnyFunSuite:
  private val root = LocalSpark.tempDir("semantic-cap-settings")
  private val written = Fixture.write(root.resolve("in"), root.resolve("out"))
  private val job = written.settings
  private def cfg(j: SparkJobSettings) = EffectiveConfig.of(j, written.config).toOption.get

  test("defaults: keys omitted when written, absent keys parse to the defaults") {
    assert(job.maxSummariesPerType.isEmpty && job.knownNeighbourCount == 0 && !job.emitRunStats)
    val json = upickle.default.writeJs(job).obj
    Seq("maxSummariesPerType", "knownNeighbourCount", "emitRunStats")
      .foreach(k => assert(!json.contains(k), k))
    val parsed = SparkJobSettings.parse(upickle.default.write(job))
    assert(parsed == Right(job))
  }

  test("defaults leave the canonical JSON, digests, and operational JSON as they were") {
    val c = cfg(job)
    Seq("maxSummariesPerType", "knownNeighbourCount", "emitRunStats").foreach { k =>
      assert(!c.canonicalJson.contains(k), k)
      assert(!c.summaryConfigJson.contains(k), k)
      assert(!c.operationalJson.obj.contains(s"job.$k"), k)
    }
  }

  test("a cap map round-trips, is part of both digests, and is not operational") {
    val capped = job.copy(maxSummariesPerType = Map("paper" -> 3, "researcher-profile" -> 5))
    assert(SparkJobSettings.validate(capped) == Right(capped))
    assert(SparkJobSettings.parse(upickle.default.write(capped)) == Right(capped))
    val (a, b) = (cfg(job), cfg(capped))
    assert(a.digest != b.digest && a.summaryConfigDigest != b.summaryConfigDigest)
    assert(b.canonicalJson.contains("\"paper\":3"))
    assert(!b.operationalJson.obj.contains("job.maxSummariesPerType"))
    // Different order of the same entries is the same configuration (canonical, sorted keys).
    val reordered = job.copy(maxSummariesPerType = Map("researcher-profile" -> 5, "paper" -> 3))
    assert(cfg(reordered).digest == b.digest)
    // A different cap value is a different configuration.
    assert(cfg(job.copy(maxSummariesPerType = Map("paper" -> 4))).digest !=
      cfg(job.copy(maxSummariesPerType = Map("paper" -> 3))).digest)
  }

  test("knownNeighbourCount and emitRunStats add files only: operational, not run identity") {
    val on = job.copy(knownNeighbourCount = 10, emitRunStats = true)
    assert(SparkJobSettings.parse(upickle.default.write(on)) == Right(on))
    val (a, b) = (cfg(job), cfg(on))
    assert(a.digest == b.digest && a.summaryConfigDigest == b.summaryConfigDigest)
    assert(a.canonicalJson == b.canonicalJson)
    assert(b.operationalJson("job.knownNeighbourCount").num == 10.0)
    assert(b.operationalJson("job.emitRunStats").bool)
  }

  private val PartKeys =
    Seq("exportMaxRecordsPerFile", "exportPartTargetBytes", "exportPartHardBytes")

  test("part-size settings: omitted at their defaults, operational when set, validated") {
    assert(job.exportMaxRecordsPerFile == 0 && job.exportPartTargetBytes == 0L)
    assert(job.exportPartHardBytes == 0L)
    val json = upickle.default.writeJs(job).obj
    PartKeys.foreach(k => assert(!json.contains(k), k))
    val on = job.copy(
      exportMaxRecordsPerFile = 50000,
      exportPartTargetBytes = 16777216L,
      exportPartHardBytes = 67108864L
    )
    assert(SparkJobSettings.validate(on) == Right(on))
    assert(SparkJobSettings.parse(upickle.default.write(on)) == Right(on))
    val (a, b) = (cfg(job), cfg(on))
    // Layout only: not run identity, recorded in the operational JSON.
    assert(a.digest == b.digest && a.summaryConfigDigest == b.summaryConfigDigest)
    assert(b.operationalJson("job.exportMaxRecordsPerFile").num == 50000.0)
    assert(b.operationalJson("job.exportPartHardBytes").num == 67108864.0)
    PartKeys.foreach(k => assert(!a.operationalJson.obj.contains(s"job.$k"), k))
    def errs(j: SparkJobSettings) = SparkJobSettings.validate(j).left.getOrElse(Vector.empty)
    assert(errs(job.copy(exportMaxRecordsPerFile =
      -1
    )).exists(_.startsWith("exportMaxRecordsPerFile")))
    assert(errs(job.copy(exportMaxRecordsPerFile =
      SparkJobSettings.MaxRecordsPerFileCeiling + 1
    )).nonEmpty)
    assert(errs(job.copy(exportPartTargetBytes =
      -1L
    )).exists(_.startsWith("exportPartTargetBytes")))
    assert(errs(job.copy(exportPartHardBytes = SparkJobSettings.PartBytesCeiling + 1)).nonEmpty)
    // The target may not exceed the hard ceiling; either alone is fine.
    assert(errs(job.copy(exportPartTargetBytes = 10L, exportPartHardBytes = 9L)).contains(
      "exportPartTargetBytes must not exceed exportPartHardBytes"
    ))
    assert(errs(job.copy(exportPartTargetBytes = 10L, exportPartHardBytes = 10L)).isEmpty)
    assert(errs(job.copy(exportPartTargetBytes = 10L)).isEmpty)
    assert(errs(job.copy(exportPartHardBytes = 9L)).isEmpty)
  }

  test("known-neighbour rows: knownNeighbourCount x windows x summaryTopK <= 100000") {
    assert(SparkJobSettings.KnownNeighbourRowCeiling == 100000L)
    def windows(n: Int) = (1 to n).map(i => s"${2000 + i}-${2000 + i}").mkString(",")
    def of(n: Int, k: Int, w: Int) =
      EffectiveConfig.of(
        job.copy(knownNeighbourCount = n, summaryTopK = k),
        Fixture.coreConfig(windows(w), 2)
      )
    // 200 x 5 x 100 = 100000: at the ceiling, accepted. One more window: 120000, rejected.
    assert(of(200, 100, 5).isRight)
    val over = of(200, 100, 6).left.getOrElse(Vector.empty)
    assert(over.contains("knownNeighbourCount x windows x summaryTopK = 120000 exceeds 100000"))
    // The S1 template (10 x 3 x 5 = 150) and the fixture (2 windows) are far below it.
    assert(of(10, 5, 3).isRight && of(2, 3, 2).isRight)
    // The product is only checked when the file is requested.
    assert(of(0, 100, 6).isRight)
  }

  test(
    "writeRunPointer: omitted at its default, operational when set, pointer path is settings-derived"
  ) {
    assert(!job.writeRunPointer)
    assert(!upickle.default.writeJs(job).obj.contains("writeRunPointer"))
    val on = job.copy(writeRunPointer = true)
    assert(SparkJobSettings.parse(upickle.default.write(on)) == Right(on))
    val (a, b) = (cfg(job), cfg(on))
    assert(a.digest == b.digest && b.operationalJson("job.writeRunPointer").bool)
    assert(!a.operationalJson.obj.contains("job.writeRunPointer"))
    assert(SparkAnalytics.pointerPath("s3://b/out/", "bounded", "snap-1", 2) ==
      "s3://b/out/_pointers/scope=bounded/snapshot=snap-1/attempt=2.json")
  }

  test("summaryTopK has a ceiling: the ceiling is accepted, ceiling + 1 is rejected") {
    val c = SparkJobSettings.SummaryTopKCeiling
    assert(c == 100)
    assert(SparkJobSettings.validate(job.copy(summaryTopK = c)).isRight)
    assert(SparkJobSettings.validate(job.copy(summaryTopK = c + 1)).left.getOrElse(Vector.empty)
      .contains(s"summaryTopK must be at most $c, got ${c + 1}"))
    // The lower bound is unchanged, and every committed value (largest 5) is accepted.
    assert(SparkJobSettings.validate(job.copy(summaryTopK = 0)).isLeft)
    assert(SparkJobSettings.validate(job.copy(summaryTopK = 5)).isRight)
  }

  test("invalid values are configuration errors") {
    def errs(j: SparkJobSettings) = SparkJobSettings.validate(j).left.getOrElse(Vector.empty)
    assert(errs(job.copy(maxSummariesPerType = Map("paperz" -> 3))).exists(
      _.startsWith("maxSummariesPerType has an unknown document type")
    ))
    Seq(0, -1, SparkJobSettings.MaxSummariesPerTypeCeiling + 1).foreach { n =>
      assert(
        errs(job.copy(maxSummariesPerType = Map("paper" -> n))).exists(
          _.startsWith("maxSummariesPerType entries must be in [1,")
        ),
        n
      )
    }
    Seq(-1, SparkJobSettings.KnownNeighbourCeiling + 1).foreach { n =>
      assert(errs(job.copy(knownNeighbourCount = n)).exists(_.startsWith("knownNeighbourCount")), n)
    }
    // The edges of the ranges are accepted.
    assert(SparkJobSettings.validate(job.copy(
      maxSummariesPerType =
        Map("topic" -> 1, "community" -> SparkJobSettings.MaxSummariesPerTypeCeiling),
      knownNeighbourCount = SparkJobSettings.KnownNeighbourCeiling
    )).isRight)
    // A wrong-typed value is a parse error that names no input text.
    val bad = ujson.read(upickle.default.write(job))
    bad("maxSummariesPerType") = ujson.Obj("paper" -> "many")
    assert(SparkJobSettings.parse(ujson.write(bad)).isLeft)
  }
