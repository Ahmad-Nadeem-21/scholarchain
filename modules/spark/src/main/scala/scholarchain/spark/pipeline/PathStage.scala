package scholarchain.spark.pipeline

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.spark.common.Udfs
import scholarchain.spark.graph.{BidirectionalBfs, GraphFrames, PathLengthSample}

/** Shortest-path evidence for the configured benchmark queries and sampled path-length estimates.
  *
  * Every configured query runs in every window. Status per (query, window):
  *   - UNKNOWN_ENDPOINT: an endpoint is neither a researcher of this run nor a mention of one;
  *   - NOT_IN_WINDOW: an endpoint has no publication in the window (not a vertex);
  *   - NOT_CONNECTED: the endpoints are in different connected components (no search needed);
  *   - FOUND: a shortest path of length <= query.max_path_depth was found (bidirectional BFS);
  *   - DEPTH_EXCEEDED: same component, but no path within query.max_path_depth.
  * A FOUND path is materialized as hop rows joined to the coauthor edges, so every hop carries its
  * edge ID, joint publication count, years, and representative works (evidence).
  */
object PathStage:
  final case class Result(
      results: DataFrame,
      hops: DataFrame,
      lengthHistogram: DataFrame,
      lengthEstimates: DataFrame
  )

  def run(
      ctx: RunContext,
      identity: Identity.Result,
      graph: CoauthorGraph.Result,
      analytics: Analytics.Result
  ): Result =
    val spark = ctx.spark
    val queryRows = ctx.cfg.job.pathQueries.map(q => Row(q.queryId, q.source, q.target))
    val querySchema = StructType(Seq(
      StructField("queryId", StringType, false),
      StructField("sourceEndpoint", StringType, false),
      StructField("targetEndpoint", StringType, false)
    ))
    val queries0 = spark.createDataFrame(spark.sparkContext.parallelize(queryRows, 1), querySchema)
    val endpointMap = identity.mentions.select(col("mentionId").as("endpoint"), col("researcherId"))
      .unionByName(identity.researchers.select(
        col("researcherId").as("endpoint"),
        col("researcherId")
      ))
    val resolved = queries0
      .join(endpointMap.toDF("sourceEndpoint", "source"), Seq("sourceEndpoint"), "left")
      .join(endpointMap.toDF("targetEndpoint", "target"), Seq("targetEndpoint"), "left")
      .crossJoin(graph.windows.select("gk", "startYear", "endYear"))
    val cm = analytics.componentMembers.select("gk", "researcherId", "componentId")
    val placed = resolved
      .join(cm.toDF("gk", "source", "sourceComponent"), Seq("gk", "source"), "left")
      .join(cm.toDF("gk", "target", "targetComponent"), Seq("gk", "target"), "left")
      .withColumn(
        "status0",
        when(col("source").isNull || col("target").isNull, "UNKNOWN_ENDPOINT")
          .when(col("sourceComponent").isNull || col("targetComponent").isNull, "NOT_IN_WINDOW")
          .when(col("sourceComponent") =!= col("targetComponent"), "NOT_CONNECTED")
      ).transform(ctx.cut)
    val searchable = placed.where(col("status0").isNull)
      .select(
        concat_ws("@", col("queryId"), col("gk")).as("queryId"),
        col("gk"),
        col("source"),
        col("target")
      )
    val adjacency = GraphFrames.adjacency(
      graph.edges.select(col("gk"), col("researcherA").as("a"), col("researcherB").as("b")),
      weighted = false
    ).transform(ctx.cut)
    val maxDepth = ctx.cfg.maxPathDepth
    val (found, bfsStats) = BidirectionalBfs.run(searchable, adjacency, maxDepth, ctx.ckpt)
    ctx.iterations += bfsStats
    val foundBy = found.select(
      split(col("queryId"), "@").getItem(0).as("queryId"),
      col("gk"),
      col("length"),
      col("nodes")
    )
    val results = placed.join(foundBy, Seq("queryId", "gk"), "left").select(
      col("queryId"),
      col("gk"),
      col("sourceEndpoint"),
      col("targetEndpoint"),
      col("source").as("sourceResearcherId"),
      col("target").as("targetResearcherId"),
      coalesce(
        col("status0"),
        when(col("nodes").isNotNull, "FOUND").otherwise("DEPTH_EXCEEDED")
      ).as("status"),
      col("length"),
      col("nodes"),
      lit(maxDepth).as("maxDepth"),
      lit("bidirectional-bfs-v1").as("method"),
      // Core PathId.of(window, graph policy, nodes): the path itself, not the query (two queries
      // that find the same path cite the same path evidence; the query stays on this row).
      when(
        col("nodes").isNotNull,
        Udfs.pathId(col("startYear"), col("endYear"), lit(ctx.graphPolicy), col("nodes"))
      ).as("pathId"),
      ctx.provenance(col("queryId"), "spark-path-result-v1", Some(ctx.graphPolicy))
        .as("provenance")
    ).transform(ctx.cut)
    ctx.invariant(
      "path_id_underivable",
      results.where(col("nodes").isNotNull && col("pathId").isNull).count()
    )
    results.groupBy("status").count().collect().foreach(r =>
      ctx.count(s"paths.${r.getString(0)}", r.getLong(1))
    )

    // Hop evidence for FOUND paths.
    val hopRows = results.where(col("status") === "FOUND" && col("length") > 0)
      .select(
        col("pathId"),
        col("queryId"),
        col("gk"),
        posexplode(col("nodes")).as(Seq(
          "hop",
          "fromId"
        )),
        col("nodes")
      )
      .where(col("hop") < size(col("nodes")) - 1)
      .withColumn("toId", element_at(col("nodes"), col("hop") + 2))
      .withColumn("p", Udfs.canonicalPair(col("fromId"), col("toId")))
    val edgeSide = graph.edges.select(
      col("gk").as("edgeGk"),
      col("researcherA").as("pa"),
      col("researcherB").as("pb"),
      col("edgeId"),
      col("jointPublicationCount"),
      col("firstCollaborationYear"),
      col("lastCollaborationYear"),
      col("representativeWorkIds")
    )
    val hopEvidence = hopRows.join(
      edgeSide,
      col("p.a") === col("pa") && col("p.b") === col("pb") && col("gk") === col("edgeGk"),
      "left"
    ).select(
      col("pathId"),
      col("queryId"),
      col("gk"),
      col("hop"),
      col("fromId"),
      col("toId"),
      col("edgeId"),
      col("jointPublicationCount"),
      col("firstCollaborationYear"),
      col("lastCollaborationYear"),
      col("representativeWorkIds"),
      ctx.provenance(col("pathId"), "spark-path-hop-v1", Some(ctx.graphPolicy)).as("provenance")
    ).transform(ctx.cut)
    ctx.invariant("path_hop_without_edge", hopEvidence.where(col("edgeId").isNull).count())

    // Sampled path lengths.
    val (hist, perGraph) = PathLengthSample.run(
      analytics.componentMembers.select(col("gk"), col("researcherId").as("id")),
      adjacency,
      ctx.cfg.job.pathSampleSources,
      ctx.cfg.job.pathSampleSeed,
      ctx.cfg.job.pathSampleMaxDepth,
      ctx.ckpt
    )
    val histogram = ctx.cut(hist.withColumn(
      "provenance",
      ctx.provenance(
        concat_ws("#", col("gk"), col("dist").cast("string")),
        "spark-path-length-histogram-v1",
        Some(ctx.graphPolicy)
      )
    ))
    val totals = histogram.groupBy("gk").agg(
      sum("pairs").as("reachablePairs"),
      sum(col("pairs") * col("dist")).as("distanceSum"),
      max("dist").as("maxObservedDistance")
    )
    val cumulative = histogram.withColumn(
      "cum",
      sum("pairs").over(Window.partitionBy("gk").orderBy("dist")
        .rowsBetween(Window.unboundedPreceding, Window.currentRow))
    ).join(totals.select("gk", "reachablePairs"), Seq("gk"))
      .where(col("cum") >= lit(0.9) * col("reachablePairs"))
      .groupBy("gk").agg(min("dist").as("effectiveDiameter90"))
    val estimates = graph.windows.select("gk")
      .join(perGraph, Seq("gk"), "left")
      .join(totals, Seq("gk"), "left")
      .join(cumulative, Seq("gk"), "left")
      .select(
        col("gk"),
        coalesce(col("sources"), lit(0L)).as("sampledSources"),
        coalesce(col("reachablePairs"), lit(0L)).as("reachablePairs"),
        when(col("reachablePairs") > 0, col("distanceSum") / col("reachablePairs"))
          .as("averagePathLength"),
        col("effectiveDiameter90"),
        col("maxObservedDistance"),
        coalesce(col("truncated"), lit(false)).as("truncatedAtMaxDepth"),
        lit(ctx.cfg.job.pathSampleSources).as("sampleSize"),
        lit(ctx.cfg.job.pathSampleSeed).as("seed"),
        lit(ctx.cfg.job.pathSampleMaxDepth).as("maxDepth"),
        lit("seeded-source-sample-bfs-v1").as("method"),
        ctx.provenance(col("gk"), "spark-path-length-estimate-v1", Some(ctx.graphPolicy))
          .as("provenance")
      )
    Result(results, hopEvidence, histogram, estimates)
