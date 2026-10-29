package scholarchain.spark.pipeline

import org.apache.spark.sql.Row
import org.apache.spark.sql.functions.*

import scholarchain.core.json.WireCodec
import scholarchain.core.model.RunManifest
import scholarchain.spark.SparkAnalytics

/** Writes the run record: the core run manifest, structured run metrics (counters, invariant
  * checks, iteration statistics, partition counts, stage and shuffle metrics, per-window graph
  * summaries, metric distributions, community size distribution, path results), physical plans of
  * key DataFrames, and the four load manifests. Everything collected here is an aggregate or a
  * bounded benchmark result, never graph data.
  */
object RunReport:
  val MetricsVersion = "spark-run-metrics-v1"

  private def num(x: Any): ujson.Value = x match
    case null => ujson.Null
    case l: Long => ujson.Num(l.toDouble)
    case i: Int => ujson.Num(i.toDouble)
    case d: Double => if d.isNaN || d.isInfinite then ujson.Null else ujson.Num(d)
    case b: Boolean => ujson.Bool(b)
    case s: String => ujson.Str(s)
    case other => ujson.Str(other.toString)

  private def rowJson(r: Row): ujson.Obj =
    ujson.Obj.from(r.schema.fieldNames.toIndexedSeq.zipWithIndex.collect {
      case (n, i) if n != "provenance" => n -> num(r.get(i))
    })

  def write(
      ctx: RunContext,
      ex: Exporter,
      manifest: RunManifest,
      listener: StageMetricsListener,
      analytics: Analytics.Result,
      paths: PathStage.Result,
      completionMarker: String
  ): Unit =
    ex.writeText("run/run-manifest.json", WireCodec.encodePretty(manifest) + "\n")
    // Every invariant check has run before this point, so the status is final.
    val runStatus =
      if ctx.invariantFailures > 0 then "COMPLETED_WITH_INVARIANT_FAILURES"
      else LoadManifests.Complete

    val windows = analytics.windowSummary.orderBy("startYear", "endYear").collect()
      .map(rowJson)
    val metricCols = Seq(
      "P" -> "publicationCount",
      "C" -> "distinctCoauthorCount",
      "T" -> "totalCoauthorOccurrences",
      "A" -> "averageCoauthorsPerPaper",
      "M" -> "maximumCoauthorsOnOnePaper",
      "W" -> "weightedDegree"
    )
    val distAggs = metricCols.flatMap((sym, c) =>
      Seq(
        min(col(c)).cast("double").as(s"${sym}_min"),
        percentile_approx(col(c).cast("double"), lit(0.5), lit(10000)).as(s"${sym}_p50"),
        percentile_approx(col(c).cast("double"), lit(0.9), lit(10000)).as(s"${sym}_p90"),
        max(col(c)).cast("double").as(s"${sym}_max"),
        avg(col(c)).as(s"${sym}_mean")
      )
    )
    val distributions = analytics.metrics.groupBy("gk").agg(distAggs.head, distAggs.tail*)
      .orderBy("gk").collect().map(rowJson)
    val bucket = pow(lit(2.0), floor(log2(col("size")))).cast("long")
    val commDist = analytics.communities.groupBy(col("gk"), bucket.as("sizeAtLeast"))
      .agg(count(lit(1)).as("communities"))
      .orderBy("gk", "sizeAtLeast").collect().map(rowJson)
    val compDist = analytics.components.groupBy(col("gk"), bucket.as("sizeAtLeast"))
      .agg(count(lit(1)).as("components"))
      .orderBy("gk", "sizeAtLeast").collect().map(rowJson)
    val pathRows = paths.results.select("queryId", "gk", "status", "length", "pathId")
      .orderBy("queryId", "gk").collect().map(rowJson)
    val estimates = paths.lengthEstimates.orderBy("gk").collect().map(rowJson)

    val planFiles = ctx.plans.toVector.map((name, plan) =>
      ex.writeText(s"run/plans/$name.txt", plan + "\n")
    )
    val metrics = ujson.Obj(
      "metricsVersion" -> MetricsVersion,
      "runId" -> ctx.runId,
      "stage" -> "spark-analytics",
      "snapshot" -> ctx.snapshot,
      "graphPolicyVersion" -> ctx.graphPolicy,
      "identityPolicyVersion" -> ctx.identityPolicy,
      "metricVersion" -> ctx.cfg.job.metricVersion,
      "configDigest" -> ctx.cfg.digest,
      "summaryConfigDigest" -> ctx.cfg.summaryConfigDigest,
      "runScope" -> ctx.cfg.runScope.wire,
      "runStatus" -> runStatus,
      "operationalSettings" -> ctx.cfg.operationalJson,
      "summarySourceVersion" -> ctx.summarySourceVersion,
      "summaryFormatVersion" -> Summaries.FormatVersion,
      "checkpoint" -> ujson.Obj(
        "dir" -> ctx.checkpointRoot,
        "stageBoundaries" -> "reliable",
        "iterations" ->
          s"reliable every ${ctx.cfg.job.checkpointInterval} iteration(s), local otherwise",
        "deletedWhen" -> "run status COMPLETE (kept for inspection otherwise)"
      ),
      "planStringLimit" -> ujson.Obj(
        "key" -> "spark.sql.maxPlanStringLength",
        "value" -> SparkAnalytics.MaxPlanStringLength,
        "note" -> "diagnostic plan-text cap for this run only; does not affect any result"
      ),
      "windows" -> ujson.Arr.from(ctx.cfg.windows.map(w =>
        ujson.Obj(
          "key" -> w.key,
          "startYear" -> w.startYear,
          "endYear" -> w.endYear,
          "rule" -> "inclusive"
        )
      )),
      "counters" -> ujson.Obj.from(ctx.counters.toVector.map((k, v) => k -> ujson.Num(v.toDouble))),
      "invariants" -> ujson.Obj.from(ctx.invariants.toVector.map((k, v) =>
        k -> ujson.Num(v.toDouble)
      )),
      "invariantFailures" -> ujson.Num(ctx.invariantFailures.toDouble),
      "iterations" -> ujson.Arr.from(ctx.iterations.toVector.map(s =>
        ujson.Obj(
          "algorithm" -> s.algorithm,
          "iterations" -> s.iterations,
          "converged" -> s.converged,
          "changes" -> ujson.Arr.from(s.changes.map(c => ujson.Num(c.toDouble)))
        )
      )),
      "partitions" -> ujson.Obj.from(ctx.partitions.toVector.map((k, v) =>
        k -> ujson.Num(v.toDouble)
      )),
      "shufflePartitionsSetting" -> ctx.cfg.job.shufflePartitions,
      "stageMetrics" -> listener.toJson(),
      "windowSummary" -> ujson.Arr.from(windows),
      "metricDistributions" -> ujson.Arr.from(distributions),
      "communitySizeDistribution" -> ujson.Arr.from(commDist),
      "componentSizeDistribution" -> ujson.Arr.from(compDist),
      "pathResults" -> ujson.Arr.from(pathRows),
      "pathLengthEstimates" -> ujson.Arr.from(estimates),
      "plans" -> ujson.Arr.from(planFiles.map(ujson.Str(_))),
      "tables" -> ujson.Arr.from(ex.tables.toVector.map(_.toJson))
    )
    ex.writeText("run/run-metrics.json", ujson.write(metrics, indent = 2) + "\n")

    val tables = ex.tables.toVector
    val runFiles = ujson.Obj(
      "runManifest" -> "run/run-manifest.json",
      "runMetrics" -> "run/run-metrics.json"
    )
    ex.writeText(
      "load-manifests/neptune.json",
      LoadManifests.of(
        "neptune",
        ctx.runId,
        ex.outputDir,
        ctx.cfg.runScope.wire,
        tables,
        ujson.Obj(
          "note" -> ("Node tables carry `label` and `idColumn`; edge tables carry `label`, " +
            "`idColumn`, `fromColumn`, `toColumn`; node-properties tables attach per-window " +
            "properties to existing nodes by `idColumn` and `windowKey`. COAUTHORED_WITH is " +
            "undirected; `researcherA` sorts before `researcherB` (core CanonicalOrder). " +
            "Tables with role `evidence` (edges/coauthor_support) are evidence/reference " +
            "tables behind the COAUTHORED_WITH evidence pointer: they are not loaded as nodes " +
            "or edges. `runFiles` names the run manifest and run metrics, as in s3.json."),
          "runFiles" -> runFiles
        ),
        runStatus,
        completionMarker
      )
    )
    ex.writeText(
      "load-manifests/s3vectors.json",
      LoadManifests.of(
        "s3vectors",
        ctx.runId,
        ex.outputDir,
        ctx.cfg.runScope.wire,
        tables,
        S3VectorsManifest.fields(ctx.snapshot),
        runStatus,
        completionMarker
      )
    )
    ex.writeText(
      "load-manifests/s3.json",
      LoadManifests.of(
        "s3",
        ctx.runId,
        ex.outputDir,
        ctx.cfg.runScope.wire,
        tables,
        ujson.Obj("runFiles" -> runFiles),
        runStatus,
        completionMarker
      )
    )
    val dynamo = ujson.Obj(
      "manifestVersion" -> LoadManifests.Version,
      "target" -> "dynamodb",
      "runId" -> ctx.runId,
      "outputRoot" -> ex.outputDir,
      "items" -> ujson.Arr(
        ujson.Obj(
          "role" -> "run-record",
          "key" -> ujson.Obj("runId" -> ctx.runId),
          "attributes" -> ujson.Obj(
            "stage" -> "spark-analytics",
            "status" -> runStatus,
            // D-05: the run table records the scope; never part of the key (runId only).
            "runScope" -> ctx.cfg.runScope.wire,
            "codeVersion" -> manifest.codeVersion,
            "configDigest" -> manifest.configDigest,
            "graphPolicyVersion" -> ctx.graphPolicy,
            "attempt" -> manifest.attempt,
            "invariantFailures" -> ujson.Num(ctx.invariantFailures.toDouble),
            "runManifest" -> "run/run-manifest.json",
            "runMetrics" -> "run/run-metrics.json"
          ),
          "condition" -> "attribute_not_exists(runId)"
        )
      )
    )
    LoadManifests.scopeFields(ctx.cfg.runScope.wire).foreach((k, v) => dynamo(k) = v)
    LoadManifests.statusFields(runStatus, completionMarker).foreach((k, v) => dynamo(k) = v)
    ex.writeText("load-manifests/dynamodb.json", ujson.write(dynamo, indent = 2) + "\n")

/** The s3vectors-specific fields of `load-manifests/s3vectors.json` (the vector loader contract,
  * human decisions D-01 to D-05). Besides the common manifest fields (LoadManifests.of: version,
  * target, runId, outputRoot, `runScope` and `runScopeRule`, tables, run status, completion
  * marker):
  *
  *   - (common) `runScope`: `bounded` or `full` (core `run.scope`, D-04 m2, D-05). The loader keeps
  *     one index per (runScope, environment) and refuses a run whose pair does not match the
  *     index's pair; the environment comes from the loader's own deployment config, not from here.
  *   - `snapshotId`: the run's snapshot label (SparkJobSettings.snapshot), the same value as every
  *     record's `snapshotId` column and `provenance.snapshot` (D-04 m1). Provenance only, never
  *     identity or a key (D-05); `snapshotIdRule` states it.
  *   - `keyColumn` / `keyFormula` / `summaryFormatVersion`: the key (D-02). Never recomputed.
  *   - `metadataColumns`: every vector metadata column = `keyBoundMetadataColumns` ++
  *     `overwrittenMetadataColumns`; each is a column of every record of the listed table.
  *   - `overwrittenMetadataColumns`: overwritten on EVERY load, also for an existing key whose
  *     embedding is reused (Summaries.OverwrittenMetadataColumns).
  */
object S3VectorsManifest:
  val MetadataRule: String =
    "For an existing summaryId, re-embedding may be skipped (when the embedding model and version " +
      "are unchanged) but every overwrittenMetadataColumns value is ALWAYS overwritten; never skip " +
      "a record because its key exists. The key is never recomputed or altered."

  /** D-05: what a loader may do with `snapshotId` (top level and per record). */
  val SnapshotIdRule: String =
    "snapshotId is the run's snapshot label (provenance.snapshot): provenance only, never " +
      "identity or a key; it is overwritten on every load like the other run metadata."

  /** The s3vectors-only fields; `runScope` is a common field of every manifest (LoadManifests). */
  def fields(snapshotId: String): ujson.Obj =
    def arr(xs: Vector[String]) = ujson.Arr.from(xs.map(ujson.Str(_)))
    ujson.Obj(
      "snapshotId" -> snapshotId,
      "snapshotIdRule" -> SnapshotIdRule,
      "keyColumn" -> "summaryId",
      "keyFormula" ->
        "core ChunkId.of(entityId, summaryFormatVersion, documentType, None, textHash)",
      "summaryFormatVersion" -> Summaries.FormatVersion,
      "textColumn" -> "text",
      "textHashColumn" -> "textHash",
      "metadataColumns" ->
        arr(Summaries.KeyBoundMetadataColumns ++ Summaries.OverwrittenMetadataColumns),
      "keyBoundMetadataColumns" -> arr(Summaries.KeyBoundMetadataColumns),
      "overwrittenMetadataColumns" -> arr(Summaries.OverwrittenMetadataColumns),
      "metadataRule" -> MetadataRule,
      "embeddingModel" -> ujson.Null,
      "note" -> ("Embeddings are not computed here; the embedding model is chosen by rag. " +
        "The key identifies the summary text only (D-02). runScope, runId, snapshotId, and " +
        "sourceVersion are never part of the key.")
    )
