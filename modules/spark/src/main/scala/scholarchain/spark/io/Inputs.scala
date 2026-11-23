package scholarchain.spark.io

import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.spark.pipeline.{InputDigests, RunContext}

/** Reads one kind of upstream JSON-lines output into typed columns.
  *
  * Steps (all distributed):
  *   1. read every non-blank line of every file under the configured paths (recursive; Hadoop
  *      `_SUCCESS` and `.crc` files are skipped by Spark's hidden-file rule);
  *   2. decode each line with the core codec (Decoders): strict, provenance required, validated; a
  *      failing line becomes a reject with reason `decode_failed`;
  *   3. group by record key: identical copies (the same record read twice) are kept once and
  *      counted; different contents under one key are all rejected as `conflicting_duplicate`
  *      (never resolved by picking one);
  *   4. parse the normalized JSON with the record's Spark schema (`from_json`).
  *
  * Shuffle boundary: step 3 (group by record key).
  */
object Inputs:
  def lines(spark: SparkSession, paths: Vector[String]): DataFrame =
    if paths.isEmpty then
      spark.createDataFrame(
        spark.sparkContext.emptyRDD[Row],
        StructType(Seq(StructField("value", StringType), StructField("source", StringType)))
      )
    else
      spark.read.option("recursiveFileLookup", "true").text(paths*)
        .select(col("value"), col("_metadata.file_path").as("source"))
        .where(length(trim(col("value"))) > 0)

  /** Optional kinds (InputDigests.OptionalKinds, only `oversize-teams`) treat a configured path
    * that does not exist as an empty input and count it as `input.<kind>.paths_missing` (recorded,
    * never silent). Every other kind reads its paths as configured, so a missing path still fails.
    */
  def load(ctx: RunContext, kind: String, configured: Vector[String]): DataFrame =
    val paths =
      if InputDigests.OptionalKinds.contains(kind) then
        val hconf = ctx.spark.sparkContext.hadoopConfiguration
        val (gone, here) =
          configured.partition(p => InputDigests.missingOptional(hconf, kind, p))
        ctx.count(s"input.$kind.paths_missing", gone.size.toLong)
        here
      else configured
    val decoded = lines(ctx.spark, paths)
      .withColumn("r", Decoders.decodeUdf(lit(kind), col("value")))
      .transform(ctx.cut)
    ctx.count(s"input.$kind.lines", decoded.count())
    val bad = decoded.where(col("r.error").isNotNull).select(
      lit("input").as("stage"),
      lit("decode_failed").as("reason"),
      lit(kind).as("recordKind"),
      lit(null).cast("string").as("recordKey"),
      concat(col("r.error"), lit(" | line: "), substring(col("value"), 1, 2000)).as("detail"),
      col("source")
    ).transform(ctx.cut)
    val nBad = ctx.count(s"rejected.input.$kind.decode_failed", bad.count())
    if nBad > 0 then ctx.reject(bad)
    val grouped = decoded.where(col("r.error").isNull)
      .select(col("r.key").as("key"), col("r.json").as("json"), col("source"))
      .groupBy("key")
      .agg(
        countDistinct("json").as("variants"),
        count(lit(1)).as("copies"),
        min("json").as("json"),
        min("source").as("source")
      ).transform(ctx.cut)
    val conflicts = grouped.where(col("variants") > 1).select(
      lit("input").as("stage"),
      lit("conflicting_duplicate").as("reason"),
      lit(kind).as("recordKind"),
      col("key").as("recordKey"),
      concat(lit("distinct contents under one key: "), col("variants").cast("string"))
        .as("detail"),
      col("source")
    ).transform(ctx.cut)
    val nConflicts = ctx.count(s"rejected.input.$kind.conflicting_duplicate", conflicts.count())
    if nConflicts > 0 then ctx.reject(conflicts)
    val dupCopies = grouped.where(col("variants") === 1)
      .agg(coalesce(sum(col("copies") - 1), lit(0L))).first().getLong(0)
    ctx.count(s"input.$kind.identical_duplicates_collapsed", dupCopies)
    val records = grouped.where(col("variants") === 1)
      .select(from_json(col("json"), Decoders.schemaOf(kind)).as("rec"))
      .select("rec.*")
      .transform(ctx.cut)
    ctx.count(s"input.$kind.records", records.count())
    records
