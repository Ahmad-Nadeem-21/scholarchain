package scholarchain.spark.pipeline

import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FileSystem, Path}
import org.apache.spark.sql.{DataFrame, SparkSession}
import org.apache.spark.sql.functions.*

/** One written table and what each store loader needs to know about it. */
final case class TableEntry(
    name: String,
    path: String,
    rowCount: Long,
    partitionColumns: Vector[String],
    schemaVersion: String,
    targets: Vector[String],
    role: String,
    label: Option[String],
    idColumn: Option[String],
    fromColumn: Option[String],
    toColumn: Option[String]
):
  def toJson: ujson.Value =
    def opt(o: Option[String]): ujson.Value = o.fold(ujson.Null)(ujson.Str(_))
    ujson.Obj(
      "name" -> name,
      "path" -> path,
      "format" -> "parquet",
      "rowCount" -> ujson.Num(rowCount.toDouble),
      "partitionColumns" -> ujson.Arr.from(partitionColumns.map(ujson.Str(_))),
      "schemaVersion" -> schemaVersion,
      "role" -> role,
      "label" -> opt(label),
      "idColumn" -> opt(idColumn),
      "fromColumn" -> opt(fromColumn),
      "toColumn" -> opt(toColumn)
    )

/** Writes Parquet tables under the run directory and small JSON artifacts through the Hadoop
  * FileSystem API (local, HDFS, or S3 alike). Tables are never overwritten: a run directory is
  * written once (`errorifexists`); see SparkAnalytics for the run-level guard.
  */
final class Exporter(
    spark: SparkSession,
    val outputDir: String,
    maxRecordsPerFile: Int = 0,
    measureParts: Boolean = false
):
  val tables: mutable.ArrayBuffer[TableEntry] = mutable.ArrayBuffer.empty

  /** Part-file sizes of every table written while `measureParts` is true (Phase 15). */
  val partStats: mutable.ArrayBuffer[PartStat] = mutable.ArrayBuffer.empty

  /** `gk` (the internal window key) is exported as `windowKey`. */
  def write(
      name: String,
      df: DataFrame,
      schemaVersion: String,
      targets: Vector[String],
      role: String,
      windowed: Boolean = false,
      label: Option[String] = None,
      idColumn: Option[String] = None,
      fromColumn: Option[String] = None,
      toColumn: Option[String] = None
  ): TableEntry =
    val path = s"$outputDir/$name"
    val out = if df.columns.contains("gk") then df.withColumnRenamed("gk", "windowKey") else df
    // An empty partitioned write leaves no Parquet file (no schema to read back), so an empty
    // table is written unpartitioned as one schema-only file; `windowKey` stays a column and the
    // manifest lists no partition column for it.
    val n = out.count()
    val partitioned = windowed && n > 0
    val base = (if n == 0 then out.coalesce(1) else out).write.mode("errorifexists")
    // Phase 15: at most `maxRecordsPerFile` rows per part file (0 = Spark's default, unlimited).
    // The loaders decode a part file whole, so the settings bound part size through this count.
    val writer =
      if maxRecordsPerFile > 0 then base.option("maxRecordsPerFile", maxRecordsPerFile.toLong)
      else base
    if partitioned then writer.partitionBy("windowKey").parquet(path) else writer.parquet(path)
    if measureParts then
      partStats += Exporter.measure(spark.sparkContext.hadoopConfiguration, path, name)
    val e = TableEntry(
      name,
      name,
      n,
      if partitioned then Vector("windowKey") else Vector.empty,
      schemaVersion,
      targets,
      role,
      label,
      idColumn,
      fromColumn,
      toColumn
    )
    tables += e
    e

  def writeText(relative: String, text: String): String =
    Exporter.writeText(spark.sparkContext.hadoopConfiguration, s"$outputDir/$relative", text)
    relative

object Exporter:
  def writeText(conf: Configuration, uri: String, text: String): Unit =
    val p = new Path(uri)
    val fs = p.getFileSystem(conf)
    val out = fs.create(p, false)
    try out.write(text.getBytes(UTF_8))
    finally out.close()

  /** Writes `text`, replacing an existing file (run pointers only; run files never overwrite). */
  def overwriteText(conf: Configuration, uri: String, text: String): Unit =
    val p = new Path(uri)
    val out = p.getFileSystem(conf).create(p, true)
    try out.write(text.getBytes(UTF_8))
    finally out.close()

  def readText(conf: Configuration, uri: String): String =
    val p = new Path(uri)
    val fs = p.getFileSystem(conf)
    val in = fs.open(p)
    try new String(in.readAllBytes(), UTF_8)
    finally in.close()

  def exists(conf: Configuration, uri: String): Boolean =
    val p = new Path(uri)
    p.getFileSystem(conf).exists(p)

  def fs(conf: Configuration, uri: String): FileSystem = new Path(uri).getFileSystem(conf)

  /** Part-file count and sizes (compressed Parquet bytes) of one written table. This lists file
    * metadata only (one status per part file), never data; the number of files is the table's row
    * count over `exportMaxRecordsPerFile` plus the writer tasks, so it is small.
    */
  def measure(conf: Configuration, uri: String, name: String): PartStat =
    val p = new Path(uri)
    val it = p.getFileSystem(conf).listFiles(p, true)
    var (parts, largest, total) = (0, 0L, 0L)
    while it.hasNext do
      val s = it.next()
      if s.getPath.getName.endsWith(".parquet") then
        parts += 1
        largest = math.max(largest, s.getLen)
        total += s.getLen
    PartStat(name, parts, largest, total)

/** Size of the Parquet part files of one table (compressed bytes). */
final case class PartStat(table: String, parts: Int, maxPartBytes: Long, totalBytes: Long)

/** Checks measured part sizes against the configured target and hard ceiling (Phase 15, storage
  * request: the Neptune loader decodes a part file whole). `exportPartTargetBytes` (0 = unchecked)
  * is advisory: tables whose largest part exceeds it are counted in `export.parts_over_target`.
  * `exportPartHardBytes` (0 = unchecked) is a gate: tables over it are the invariant
  * `export_part_over_hard_ceiling`, so the run is not loadable.
  */
object ExportParts:
  def check(ctx: RunContext, stats: Seq[PartStat], target: Long, hard: Long): Unit =
    if target > 0 then
      ctx.count("export.parts_over_target", stats.count(_.maxPartBytes > target).toLong)
    if hard > 0 then
      ctx.invariant("export_part_over_hard_ceiling", stats.count(_.maxPartBytes > hard).toLong)

/** Load manifests: what each store loader (storage-engineer, `modules/storage`) should load from
  * this run. They are manifests only; this module contains no store client.
  *
  * Every manifest carries the run status and the completion-marker requirement (review m4): a
  * loader may load the listed tables only when `runStatus` is COMPLETE AND the file named by
  * `completionMarker` exists in `outputRoot`. A run with invariant failures still writes its
  * manifests (for diagnosis) with `runStatus` COMPLETED_WITH_INVARIANT_FAILURES and
  * `loadable: false`, and it never writes the marker.
  *
  * Every manifest also carries the run scope (human decision D-05): `runScope` (`bounded` or
  * `full`, core `run.scope`) and `runScopeRule`. Each loader refuses a run whose `runScope` does
  * not match the scope recorded on its target, so bounded and full runs never share a Neptune
  * graph, DynamoDB tables, an S3 Vectors index, or an S3 load target. runScope is never part of any
  * stable entity, edge, chunk or summary ID or key; it IS part of the run ID (via configDigest),
  * and therefore of run-scoped keys such as DynamoDB {runId} and output/checkpoint paths (D-02,
  * D-09 item 4).
  */
object LoadManifests:
  /** Version of the load-manifest format. v3 (Phase 7, human decision D-26 item 4) changes the
    * `neptune` manifest only: its table set now also lists `edges/coauthor_support` (role
    * `evidence`, an evidence/reference table that is not loaded as nodes or edges; it stays listed
    * for `s3` too), and it carries the top-level `runFiles` object (`runManifest`, `runMetrics`),
    * the same shape and values as in `s3.json`. The `s3`, `s3vectors` and `dynamodb` manifests are
    * byte-identical to v2 except for the version string. v2 (Phase 7, D-04 m1 and m2, D-05): every
    * manifest adds the top-level `runScope` and `runScopeRule` (and the dynamodb run record a
    * `runScope` attribute); the s3vectors manifest also adds `snapshotId`, `snapshotIdRule`,
    * `overwrittenMetadataColumns`, `keyBoundMetadataColumns`, and `metadataRule`
    * (S3VectorsManifest), and its table records add `runId` and `snapshotId` columns. The version
    * is bumped because the storage readers reject unknown top-level fields and pin the exact
    * neptune table set, so a v2 reader cannot read the v3 neptune manifest.
    */
  val Version = "spark-load-manifest-v3"
  val Complete = "COMPLETE"
  val LoadRule: String =
    "load only when runStatus is COMPLETE and the completion marker exists in outputRoot"

  /** The run-scope rule every manifest states (D-05). */
  val RunScopeRule: String =
    "Refuse this run unless its runScope equals the runScope recorded on the target (Neptune " +
      "graph, DynamoDB tables, S3 Vectors index, S3 load target); bounded and full runs never " +
      "share a target. runScope is never part of any stable entity, edge, chunk or summary ID " +
      "or key; it IS part of the run ID (via configDigest), and therefore of run-scoped keys " +
      "such as DynamoDB {runId} and output/checkpoint paths."

  /** The status and marker fields every manifest carries. */
  def statusFields(runStatus: String, marker: String): Seq[(String, ujson.Value)] = Seq(
    "runStatus" -> ujson.Str(runStatus),
    "loadable" -> ujson.Bool(runStatus == Complete),
    "completionMarker" -> ujson.Str(marker),
    "requiresCompletionMarker" -> ujson.True,
    "loadRule" -> ujson.Str(LoadRule)
  )

  /** The run-scope fields every manifest carries (D-05). `runScope` is the core wire string. */
  def scopeFields(runScope: String): Seq[(String, ujson.Value)] = Seq(
    "runScope" -> ujson.Str(runScope),
    "runScopeRule" -> ujson.Str(RunScopeRule)
  )

  def of(
      target: String,
      runId: String,
      outputDir: String,
      runScope: String,
      tables: Vector[TableEntry],
      extra: ujson.Obj,
      runStatus: String,
      marker: String
  ): String =
    val base = ujson.Obj(
      "manifestVersion" -> Version,
      "target" -> target,
      "runId" -> runId,
      "outputRoot" -> outputDir,
      "tables" -> ujson.Arr.from(tables.filter(_.targets.contains(target)).map(_.toJson))
    )
    scopeFields(runScope).foreach((k, v) => base(k) = v)
    statusFields(runStatus, marker).foreach((k, v) => base(k) = v)
    extra.value.foreach((k, v) => base(k) = v)
    ujson.write(base, indent = 2) + "\n"

/** Graph edges between node tables, as Neptune-ready edge rows. Each edge ID is core GraphEdgeId of
  * (edge type, from, to, graph policy, evidence IDs). An edge whose endpoint is not a node of this
  * run is rejected and counted (integrity check), never written.
  */
object GraphEdges:
  import scholarchain.spark.common.Udfs

  def build(
      ctx: RunContext,
      edgeType: String,
      rows: DataFrame,
      fromNodes: DataFrame,
      toNodes: DataFrame
  ): DataFrame =
    val withIds = rows.withColumn(
      "edgeId",
      Udfs.graphEdgeId(
        lit(edgeType),
        col("fromId"),
        col("toId"),
        lit(ctx.graphPolicy),
        col("evidenceIds")
      )
    )
    val fromOk =
      withIds.join(fromNodes.select(col("nodeId").as("fromId")), Seq("fromId"), "left_semi")
    val ok = fromOk.join(toNodes.select(col("nodeId").as("toId")), Seq("toId"), "left_semi")
      .transform(ctx.cut)
    val bad = withIds.join(ok.select("fromId", "toId"), Seq("fromId", "toId"), "left_anti")
    val n = ctx.rejectRows(
      bad,
      "export",
      s"${edgeType.toLowerCase}_endpoint_missing",
      edgeType,
      concat_ws("|", col("fromId"), col("toId")),
      lit("an endpoint is not a node of this run")
    )
    ctx.count(s"export.edges.$edgeType.endpoint_missing", n)
    ctx.invariant("edge_id_underivable", ok.where(col("edgeId").isNull).count())
    ok.withColumn("edgeType", lit(edgeType))
      .withColumn(
        "provenance",
        ctx.provenance(
          element_at(col("evidenceIds"), 1),
          "spark-graph-edge-v1",
          Some(ctx.graphPolicy)
        )
      )
