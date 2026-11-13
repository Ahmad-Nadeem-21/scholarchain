package scholarchain.spark.pipeline

import java.nio.file.Files

import org.apache.spark.sql.Row
import org.apache.spark.sql.functions.input_file_name
import org.apache.spark.sql.types.{LongType, StringType, StructField, StructType}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.spark.config.EffectiveConfig
import scholarchain.spark.testkit.{Fixture, Frames, LocalSpark}

/** FIXTURE: the part-file size knob (`exportMaxRecordsPerFile`) and the ceiling checks.
  *
  * Hand-checkable: five rows in ONE writer task. Unpartitioned with `maxRecordsPerFile` = 2 the
  * task writes ceil(5 / 2) = 3 files (2, 2, 1 rows). Partitioned by window key with 3 rows in `w1`
  * and 2 in `w2` it writes 2 files for `w1` (2, 1) and 1 for `w2` (2): 3 files. Without the knob
  * (0) it writes 1 file for the unpartitioned table.
  */
class ExportPartsSpec extends AnyFunSuite:
  private lazy val spark = LocalSpark.session
  private val Schema = StructType(Seq(
    StructField("gk", StringType, false),
    StructField("v", LongType, false)
  ))
  private def rows = Frames.of(
    Schema,
    Seq(Row("w1", 1L), Row("w1", 2L), Row("w1", 3L), Row("w2", 4L), Row("w2", 5L))
  ).coalesce(1)

  private def perFile(dir: String): Map[String, Long] =
    spark.read.parquet(dir).select(input_file_name().as("f")).groupBy("f").count().collect()
      .map(r => r.getString(0) -> r.getLong(1)).toMap

  private def exporter(max: Int): (Exporter, java.nio.file.Path) =
    val root = LocalSpark.tempDir("export-parts")
    (Exporter(spark, root.toString, max, measureParts = true), root)

  test("at most N rows per part file, partitioned and not") {
    val (ex, root) = exporter(2)
    ex.write("plain", rows, "v", Vector("s3"), "record")
    ex.write("windowed", rows, "v", Vector("s3"), "record", windowed = true)
    val plain = perFile(s"$root/plain")
    assert(plain.values.toSeq.sorted == Seq(1L, 2L, 2L))
    val windowed = perFile(s"$root/windowed")
    assert(windowed.values.sum == 5L && windowed.values.max <= 2L && windowed.size == 3)
    assert(ex.partStats.map(p => p.table -> p.parts).toMap == Map("plain" -> 3, "windowed" -> 3))
    ex.partStats.foreach { p =>
      assert(p.maxPartBytes > 0L && p.totalBytes >= p.maxPartBytes, p)
    }
    // Same rows whatever the knob.
    assert(spark.read.parquet(s"$root/plain").count() == 5L)
    assert(ex.tables.map(_.rowCount) == Seq(5L, 5L))
  }

  test("without the knob a one-task table is one part file, and nothing is measured unless asked") {
    val (ex, root) = exporter(0)
    ex.write("plain", rows, "v", Vector("s3"), "record")
    assert(perFile(s"$root/plain").size == 1)
    assert(ex.partStats.map(_.parts) == Seq(1))
    val quietRoot = LocalSpark.tempDir("export-parts-quiet")
    val quiet = Exporter(spark, quietRoot.toString)
    quiet.write("plain", rows, "v", Vector("s3"), "record")
    assert(quiet.partStats.isEmpty)
    assert(Files.exists(quietRoot.resolve("plain")))
  }

  test("ceiling checks: target counts tables, hard ceiling is an invariant, 0 is unchecked") {
    val root = LocalSpark.tempDir("export-parts-ctx")
    val w = Fixture.write(root.resolve("in"), root.resolve("out"))
    val cfg = EffectiveConfig.of(w.settings, w.config).toOption.get
    def ctx() = RunContext(
      spark,
      cfg,
      "run:v1:" + "a" * 32,
      root.toString,
      root.toString,
      "ssv:v1:" + "0" * 32
    )
    val stats =
      Seq(PartStat("a", 3, 100L, 250L), PartStat("b", 1, 40L, 40L), PartStat("c", 2, 101L, 150L))
    val c = ctx()
    ExportParts.check(c, stats, target = 100L, hard = 100L)
    // Over the target: only c (101 > 100); over the hard ceiling: only c. A part exactly at the
    // limit (a: 100) is within it.
    assert(c.counters("export.parts_over_target") == 1L)
    assert(c.invariants("export_part_over_hard_ceiling") == 1L && c.invariantFailures == 1L)
    val t = ctx()
    ExportParts.check(t, stats, target = 50L, hard = 0L)
    assert(t.counters("export.parts_over_target") == 2L && t.invariants.isEmpty)
    val none = ctx()
    ExportParts.check(none, stats, target = 0L, hard = 0L)
    assert(none.counters.isEmpty && none.invariants.isEmpty)
    val ok = ctx()
    ExportParts.check(ok, stats, target = 1000L, hard = 2000L)
    assert(ok.counters("export.parts_over_target") == 0L && ok.invariantFailures == 0L)
  }
