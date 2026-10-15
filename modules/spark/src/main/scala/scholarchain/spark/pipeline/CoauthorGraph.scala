package scholarchain.spark.pipeline

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.core.model.{MatchOutcome, RecordKind}
import scholarchain.spark.common.Udfs
import scholarchain.spark.io.Schemas

/** Temporal weighted coauthorship graph.
  *
  * Pair rule (documented in the README, "Coauthorship graph"):
  *   1. a Hadoop pair candidate is used only when its work is the primary record of its canonical
  *      work (other members of the cluster are the same paper from another source);
  *   2. both mentions are mapped to their researchers (Identity); a pair whose two mentions belong
  *      to one researcher is a self-pair created by identity resolution and is dropped and counted;
  *   3. a pair flagged `sameSourceAuthor` is used only when entity resolution REJECTED that mention
  *      pair (two distinct people); without that decision it is dropped and counted (core contract
  *      of CoauthorPairCandidate);
  *   4. the researcher pair is ordered with core CanonicalOrder (Udfs.canonicalPair) and duplicates
  *      on one canonical work collapse to one joint publication;
  *   5. a work joins window [s, e] when its canonical year y satisfies s <= y <= e (inclusive, as
  *      core YearWindow); works without a year join no window and are counted.
  *
  * Edge per (window, researcherA, researcherB): jointPublicationCount = distinct canonical works,
  * first/last collaboration year, representative work IDs (the smallest `representativeWorkLimit`
  * IDs), and the complete list as a stable pointer in the edge support table (edgeId, workId). Edge
  * ID = core CoauthorEdgeId.
  *
  * Shuffle boundaries: pair-to-researcher joins (by mention ID), the sameSourceAuthor decision join
  * (by mention pair), the distinct per canonical work, and the aggregation by (window, pair). The
  * windows table is tiny and broadcast.
  */
object CoauthorGraph:
  final case class Result(
      pairWorks: DataFrame,
      edges: DataFrame,
      support: DataFrame,
      dropped: DataFrame,
      windows: DataFrame
  )

  def windowsFrame(ctx: RunContext): DataFrame =
    val rows = ctx.cfg.windows.map(w => Row(w.key, w.startYear, w.endYear))
    ctx.spark.createDataFrame(
      ctx.spark.sparkContext.parallelize(rows, 1),
      StructType(Seq(
        StructField("gk", StringType, false),
        StructField("startYear", IntegerType, false),
        StructField("endYear", IntegerType, false)
      ))
    )

  def run(
      ctx: RunContext,
      pairs: DataFrame,
      teams: DataFrame,
      identity: Identity.Result
  ): Result =
    val limit = ctx.cfg.job.representativeWorkLimit
    val windows = windowsFrame(ctx).transform(ctx.cut)
    val withWork = pairs.join(
      identity.workMap.select("workId", "canonicalWorkId", "isPrimary", "canonicalYear"),
      Seq("workId"),
      "left"
    )
    ctx.rejectRows(
      withWork.where(col("canonicalWorkId").isNull),
      "graph",
      "pair_unknown_work",
      "coauthor-pair-candidate",
      concat_ws("|", col("workId"), col("mentionA"), col("mentionB")),
      lit("work ID not among the curated works")
    )
    val rOf = identity.mentions.select("mentionId", "researcherId")
    val mapped = withWork.where(col("canonicalWorkId").isNotNull)
      .join(rOf.toDF("mentionA", "researcherOfA"), Seq("mentionA"), "left")
      .join(rOf.toDF("mentionB", "researcherOfB"), Seq("mentionB"), "left")
      .transform(ctx.cut)
    ctx.rejectRows(
      mapped.where(col("researcherOfA").isNull || col("researcherOfB").isNull),
      "graph",
      "pair_unknown_mention",
      "coauthor-pair-candidate",
      concat_ws("|", col("workId"), col("mentionA"), col("mentionB")),
      lit("mention ID not among the curated works' author mentions")
    )
    val teamWorks = teams.select("workId").distinct()
    val known = mapped.where(col("researcherOfA").isNotNull && col("researcherOfB").isNotNull)
    ctx.rejectRows(
      known.join(teamWorks, Seq("workId"), "left_anti"),
      "graph",
      "pair_without_team",
      "coauthor-pair-candidate",
      concat_ws("|", col("workId"), col("mentionA"), col("mentionB")),
      lit("no publication mention team for the pair's work")
    )
    val decided = identity.researcherDecisions.select(
      col("leftId").as("mentionA"),
      col("rightId").as("mentionB"),
      col("outcome").as("pairDecision")
    )
    val classified = known.join(teamWorks, Seq("workId"), "left_semi")
      .join(decided, Seq("mentionA", "mentionB"), "left")
      .withColumn(
        "dropReason",
        when(!col("isPrimary"), "non_primary_work")
          .when(col("researcherOfA") === col("researcherOfB"), "self_pair_identity_resolution")
          .when(
            col("sameSourceAuthor") &&
              coalesce(col("pairDecision"), lit("NONE")) =!= MatchOutcome.Rejected.wire,
            "same_source_author_undecided"
          )
          .when(col("canonicalYear").isNull, "no_year")
      ).transform(ctx.cut)
    val dropped = classified.where(col("dropReason").isNotNull).select(
      col("dropReason"),
      col("workId"),
      col("canonicalWorkId"),
      col("mentionA"),
      col("mentionB"),
      col("researcherOfA").as("researcherA"),
      col("researcherOfB").as("researcherB"),
      col("sameSourceAuthor"),
      col("pairDecision"),
      ctx.provenance(col("workId"), "spark-dropped-pair-v1", Some(ctx.graphPolicy))
        .as("provenance")
    ).transform(ctx.cut)
    dropped.groupBy("dropReason").count().collect().foreach(r =>
      ctx.count(s"graph.pairs_dropped.${r.getString(0)}", r.getLong(1))
    )
    ctx.count(
      "graph.same_source_author_pairs_kept_rejected",
      classified.where(col("dropReason").isNull && col("sameSourceAuthor")).count()
    )
    val usable = classified.where(col("dropReason").isNull)
      .withColumn("p", Udfs.canonicalPair(col("researcherOfA"), col("researcherOfB")))
    ctx.invariant("graph_pair_not_canonicalizable", usable.where(col("p").isNull).count())
    val pairWorks = usable.where(col("p").isNotNull).select(
      col("p.a").as("a"),
      col("p.b").as("b"),
      col("canonicalWorkId").as("workId"),
      col("canonicalYear").as("year")
    ).distinct().transform(ctx.cut)
    ctx.count("graph.pair_works", pairWorks.count())

    val windowed = pairWorks.join(
      broadcast(windows),
      col("year") >= col("startYear") && col("year") <= col("endYear")
    )
    val agg = windowed.groupBy("gk", "startYear", "endYear", "a", "b").agg(
      count(lit(1)).as("jointPublicationCount"),
      min("year").as("firstCollaborationYear"),
      max("year").as("lastCollaborationYear"),
      array_sort(collect_list(col("workId"))).as("allWorkIds")
    ).withColumn(
      "edgeId",
      Udfs.coauthorEdgeId(
        col("a"),
        col("b"),
        col("startYear"),
        col("endYear"),
        lit(ctx.graphPolicy)
      )
    )
    val edges1 = agg.select(
      col("edgeId"),
      col("a").as("researcherA"),
      col("b").as("researcherB"),
      struct(col("startYear"), col("endYear")).as("window"),
      col("jointPublicationCount"),
      col("firstCollaborationYear"),
      col("lastCollaborationYear"),
      slice(col("allWorkIds"), 1, limit).as("representativeWorkIds"),
      lit(ctx.graphPolicy).as("policyVersion"),
      ctx.provenance(
        element_at(col("allWorkIds"), 1),
        RecordKind.CoauthorEdge.current,
        Some(ctx.graphPolicy)
      ).as("provenance"),
      col("gk"),
      col("allWorkIds")
    )
    val edges = CoreChecks.validated(
      ctx,
      edges1,
      "coauthor-edge",
      Schemas.CoauthorEdge.fieldNames.toIndexedSeq,
      col("edgeId")
    ).repartition(ctx.cfg.job.shufflePartitions, col("gk"), col("researcherA")).transform(ctx.cut)
    val support = edges.select(
      col("edgeId"),
      col("gk"),
      explode(col("allWorkIds")).as("workId")
    ).withColumn(
      "provenance",
      ctx.provenance(col("workId"), "spark-coauthor-support-v1", Some(ctx.graphPolicy))
    )
    Result(pairWorks, edges.drop("allWorkIds"), support, dropped, windows)
