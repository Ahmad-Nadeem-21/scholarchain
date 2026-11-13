package scholarchain.spark.pipeline

import org.apache.spark.sql.Row
import org.apache.spark.sql.functions.*

/** `run/run-stats.json` (Phase 15, M1 and M9): the per-run evidence an experiment collector needs,
  * written only when `SparkJobSettings.emitRunStats` is true. A separate file, so
  * `run-metrics.json` (hashed and loaded by the S3 loader, `spark-run-metrics-v1`) and every table
  * are unchanged.
  *
  * Content (`spark-run-stats-v1`):
  *   - `coauthoredWith`: COAUTHORED_WITH edge rows in total (one per window and researcher pair,
  *     which is what Neptune holds), distinct researcher pairs, and per window the edge rows, the
  *     sum of joint publication counts, and the active researchers (vertices);
  *   - `nodeCounts` and `edgeCounts`: row counts of the node and edge tables by graph label;
  *   - `summaries`: per document type the candidates before the cap, the documents after it, the
  *     capped-out count, and the cap (null when uncapped), with the cap rule;
  *   - `stageDurations`: Spark stage wall-clock times (sum and the longest stages) and the elapsed
  *     time until this file is written. Shuffle bytes per stage are in `run-metrics.json`
  *     (`stageMetrics`).
  *
  * Not available from the job and so left to the experiment collector: EMR step start/stop times,
  * cluster provisioning time, instance-hours and cost, and S3 request counts.
  *
  * Everything collected here is a bounded aggregate (windows are limited by core
  * `graph.max_windows`; labels and document types are fixed sets), never graph data.
  */
object RunStats:
  val Version: String = "spark-run-stats-v1"
  val Path: String = "run/run-stats.json"

  private def n(x: Long): ujson.Value = ujson.Num(x.toDouble)

  def write(
      ctx: RunContext,
      ex: Exporter,
      listener: StageMetricsListener,
      graph: CoauthorGraph.Result,
      analytics: Analytics.Result
  ): String =
    val edges = graph.edges
    val perWindowRows = graph.windows.join(
      edges.groupBy("gk").agg(
        count(lit(1)).as("edges"),
        sum("jointPublicationCount").cast("long").as("joint")
      ),
      Seq("gk"),
      "left"
    ).join(analytics.windowSummary.select("gk", "vertices"), Seq("gk"), "left")
      .select(
        col("gk"),
        col("startYear"),
        col("endYear"),
        coalesce(col("edges"), lit(0L)).as("edges"),
        coalesce(col("joint"), lit(0L)).as("joint"),
        coalesce(col("vertices"), lit(0L)).as("vertices")
      )
      .orderBy("startYear", "endYear").collect()
    def window(r: Row): ujson.Value = ujson.Obj(
      "windowKey" -> r.getString(0),
      "startYear" -> r.getInt(1),
      "endYear" -> r.getInt(2),
      "rule" -> "inclusive",
      "edgeRows" -> n(r.getLong(3)),
      "jointPublicationsSum" -> n(r.getLong(4)),
      "activeResearchers" -> n(r.getLong(5))
    )
    val pairs = edges.select("researcherA", "researcherB").distinct().count()
    val tables = ex.tables.toVector
    def byLabel(role: String): ujson.Value = ujson.Obj.from(
      tables.filter(t => t.role == role && t.label.isDefined)
        .sortBy(_.label.get)
        .map(t => t.label.get -> n(t.rowCount))
    )
    val counts = ctx.facts.getOrElse("summaryCounts", ujson.Obj())
    val caps = ctx.cfg.job.maxSummariesPerType
    val totalAfter = counts.obj.values.map(_("afterCap").num).sum
    val totalBefore = counts.obj.values.map(_("beforeCap").num).sum
    val stats = ujson.Obj(
      "statsVersion" -> Version,
      "runId" -> ctx.runId,
      "stage" -> "spark-analytics",
      "snapshot" -> ctx.snapshot,
      "runScope" -> ctx.cfg.runScope.wire,
      "graphPolicyVersion" -> ctx.graphPolicy,
      "identityPolicyVersion" -> ctx.identityPolicy,
      "metricVersion" -> ctx.cfg.job.metricVersion,
      "windowRule" -> "inclusive; works without a year are in no window",
      "coauthoredWith" -> ujson.Obj(
        "edgeRows" -> n(tables.find(_.name == "edges/coauthor").fold(0L)(_.rowCount)),
        "distinctResearcherPairs" -> n(pairs),
        "perWindow" -> ujson.Arr.from(perWindowRows.toVector.map(window))
      ),
      "nodeCounts" -> byLabel("node"),
      "edgeCounts" -> byLabel("edge"),
      "summaries" -> ujson.Obj(
        "perType" -> counts,
        "totalBeforeCap" -> ujson.Num(totalBefore),
        "totalAfterCap" -> ujson.Num(totalAfter),
        "totalCappedOut" -> ujson.Num(totalBefore - totalAfter),
        "capConfigured" -> caps.nonEmpty,
        "capVersion" -> SemanticCap.Version,
        "capRule" -> SemanticCap.Rule,
        "table" -> "semantic/summaries"
      ),
      "exportParts" -> ujson.Obj(
        "maxRecordsPerFile" -> ctx.cfg.job.exportMaxRecordsPerFile,
        "targetBytes" -> ujson.Num(ctx.cfg.job.exportPartTargetBytes.toDouble),
        "hardBytes" -> ujson.Num(ctx.cfg.job.exportPartHardBytes.toDouble),
        "unit" -> "compressed Parquet file bytes",
        "largestPartBytes" -> n(ex.partStats.map(_.maxPartBytes).maxOption.getOrElse(0L)),
        "tables" -> ujson.Arr.from(ex.partStats.toVector.sortBy(_.table).map(p =>
          ujson.Obj(
            "table" -> p.table,
            "parts" -> p.parts,
            "maxPartBytes" -> n(p.maxPartBytes),
            "totalBytes" -> n(p.totalBytes)
          )
        ))
      ),
      "stageDurations" -> listener.durationJson(),
      "elapsedMsAtWrite" -> n(System.currentTimeMillis() - ctx.startedAtMillis),
      "collectorMustAdd" -> ujson.Arr(
        "EMR step start/stop times and cluster provisioning time",
        "instance-hours and cost",
        "S3 request counts"
      )
    )
    ex.writeText(Path, ujson.write(stats, indent = 2) + "\n")
