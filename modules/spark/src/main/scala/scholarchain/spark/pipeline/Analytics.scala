package scholarchain.spark.pipeline

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*

import scholarchain.core.model.RecordKind
import scholarchain.spark.common.Udfs
import scholarchain.spark.config.BridgeAlgorithms
import scholarchain.spark.graph.{Bridges, Communities, Components, KCore}
import scholarchain.spark.io.Schemas

/** Per-window researcher metrics and graph structure.
  *
  * Metric definitions (per researcher r and window w; README, "Metrics"):
  *   - P_r: distinct canonical works of r with canonical year in w (team records of primary works,
  *     including single-author and oversize-team works);
  *   - T_r: sum over those works of (resolved team size - 1), where the resolved team size is the
  *     number of distinct researchers on the work's mention team;
  *   - A_r = T_r / P_r;
  *   - M_r: maximum of (resolved team size - 1) over those works; `maximumTeamWorkIds` are the
  *     works reaching it (smallest IDs, capped; `maximumTeamWorkCount` gives the full count);
  *   - C_r: number of distinct coauthors = degree of r in the window's coauthor graph;
  *   - W_r: weighted degree = sum of jointPublicationCount over r's edges in the window.
  * C_r and W_r come from expanded pairs, so they exclude oversize-team works (Hadoop does not
  * expand them) and pairs dropped by the pair rule; `oversizeWorkCount` keeps the gap visible. The
  * window's vertex set is every researcher with P_r > 0.
  */
object Analytics:
  final case class Result(
      metrics: DataFrame,
      metricWorks: DataFrame,
      publicationTeams: DataFrame,
      componentMembers: DataFrame,
      components: DataFrame,
      communityMembers: DataFrame,
      communities: DataFrame,
      crossCommunityEdges: DataFrame,
      windowSummary: DataFrame
  )

  def teamsResolved(
      ctx: RunContext,
      teams: DataFrame,
      oversize: DataFrame,
      identity: Identity.Result
  ): DataFrame =
    val withWork = teams.join(
      identity.workMap.select("workId", "canonicalWorkId", "isPrimary", "canonicalYear"),
      Seq("workId"),
      "left"
    )
    ctx.rejectRows(
      withWork.where(col("canonicalWorkId").isNull),
      "metrics",
      "team_unknown_work",
      "publication-mention-team",
      col("workId"),
      lit("work ID not among the curated works")
    )
    val primary = withWork.where(col("canonicalWorkId").isNotNull && col("isPrimary"))
    ctx.count(
      "metrics.teams_non_primary_skipped",
      withWork.where(col("canonicalWorkId").isNotNull && !col("isPrimary")).count()
    )
    val exploded = primary.select(
      col("canonicalWorkId"),
      col("canonicalYear"),
      explode(col("mentionIds")).as("mentionId")
    ).join(identity.mentions.select("mentionId", "researcherId"), Seq("mentionId"), "left")
      .transform(ctx.cut)
    ctx.rejectRows(
      exploded.where(col("researcherId").isNull),
      "metrics",
      "team_unknown_mention",
      "publication-mention-team",
      concat_ws("|", col("canonicalWorkId"), col("mentionId")),
      lit("team mention ID not among the curated works' author mentions")
    )
    val oversizeCanonical = oversize.select("workId")
      .join(identity.workMap.select("workId", "canonicalWorkId"), Seq("workId"))
      .select("canonicalWorkId").distinct().withColumn("oversize", lit(true))
    val resolved = exploded.where(col("researcherId").isNotNull)
      .groupBy("canonicalWorkId", "canonicalYear")
      .agg(array_sort(collect_set(col("researcherId"))).as("researcherIds"))
      .join(oversizeCanonical, Seq("canonicalWorkId"), "left")
      .select(
        col("canonicalWorkId").as("workId"),
        col("canonicalYear").as("year"),
        col("researcherIds"),
        size(col("researcherIds")).as("teamSize"),
        ctx.provenance(
          col("canonicalWorkId"),
          RecordKind.PublicationTeam.current,
          Some(ctx.graphPolicy)
        ).as("provenance"),
        coalesce(col("oversize"), lit(false)).as("oversize")
      )
    val validated = CoreChecks.validated(
      ctx,
      resolved,
      "publication-team",
      Schemas.PublicationTeam.fieldNames.toIndexedSeq,
      col("workId")
    ).transform(ctx.cut)
    ctx.count("metrics.publication_teams", validated.count())
    ctx.count("metrics.oversize_teams", validated.where(col("oversize")).count())
    validated

  def run(
      ctx: RunContext,
      teamsR: DataFrame,
      graph: CoauthorGraph.Result
  ): Result =
    val limit = ctx.cfg.job.representativeWorkLimit
    val policy = ctx.graphPolicy
    val windowed = teamsR.where(col("year").isNotNull)
      .join(
        broadcast(graph.windows),
        col("year") >= col("startYear") && col("year") <= col("endYear")
      )
      .select(
        col("gk"),
        col("startYear"),
        col("endYear"),
        col("workId"),
        col("teamSize"),
        col("oversize"),
        explode(col("researcherIds")).as("researcherId")
      ).transform(ctx.cut)
    val base = windowed.groupBy("gk", "startYear", "endYear", "researcherId").agg(
      countDistinct("workId").as("P"),
      sum(col("teamSize") - 1).as("T"),
      max(col("teamSize") - 1).as("M"),
      sum(when(col("oversize"), 1).otherwise(0)).cast("long").as("oversizeWorkCount")
    )
    val mWorks = windowed.join(base.select("gk", "researcherId", "M"), Seq("gk", "researcherId"))
      .where(col("teamSize") - 1 === col("M"))
      .groupBy("gk", "researcherId")
      .agg(array_sort(collect_set(col("workId"))).as("mWorks"))
    val metricWorks = windowed.select(
      col("gk"),
      col("researcherId"),
      col("workId"),
      col("teamSize"),
      col("oversize"),
      ctx.provenance(col("workId"), "spark-metric-works-v1", Some(policy)).as("provenance")
    )

    // Edge-side measures.
    val edges = graph.edges
    val ends = edges.select(
      col("gk"),
      col("researcherA").as("researcherId"),
      col("researcherB").as("coauthor"),
      col("jointPublicationCount").as("w")
    ).unionByName(edges.select(
      col("gk"),
      col("researcherB").as("researcherId"),
      col("researcherA").as("coauthor"),
      col("jointPublicationCount").as("w")
    ))
    val degree = ends.groupBy("gk", "researcherId")
      .agg(count(lit(1)).as("C"), sum("w").as("W"))

    val vertices = base.select(col("gk"), col("researcherId").as("id")).transform(ctx.cut)
    val gEdges = edges.select(
      col("gk"),
      col("researcherA").as("a"),
      col("researcherB").as("b"),
      col("jointPublicationCount").as("w")
    ).transform(ctx.cut)
    val strayEnds = ends.select(col("gk"), col("researcherId").as("id")).distinct()
      .join(vertices, Seq("gk", "id"), "left_anti").count()
    ctx.invariant("edge_endpoint_outside_window_vertices", strayEnds)
    ctx.count("graph.window_vertices", vertices.count())
    ctx.count("graph.window_edges", gEdges.count())

    // Components.
    val (cLabels, cStats) =
      Components.run(vertices, gEdges, ctx.cfg.job.maxComponentIterations, ctx.ckpt)
    ctx.iterations += cStats
    ctx.invariant("components_not_converged", if cStats.converged then 0L else 1L)
    // Core ComponentId.of(window, graph policy, seed); the seed must be the smallest member by
    // CanonicalOrder (= ComponentId.ofMembers). At convergence the min-label is exactly that
    // (Spark string order is binary UTF-8 order); `minMember` re-checks it per component.
    val windowYears = broadcast(graph.windows.select("gk", "startYear", "endYear"))
    val compSize = cLabels.groupBy("gk", "label")
      .agg(count(lit(1)).as("componentSize"), min("id").as("minMember"))
    ctx.invariant(
      "component_seed_not_smallest_member",
      compSize.where(col("label") =!= col("minMember")).count()
    )
    val componentMembers = cLabels.join(compSize, Seq("gk", "label"))
      .join(windowYears, Seq("gk"))
      .withColumn(
        "componentId",
        Udfs.componentId(col("startYear"), col("endYear"), lit(policy), col("label"))
      ).select(
        col("gk"),
        col("id").as("researcherId"),
        col("componentId"),
        col("componentSize"),
        col("label").as("componentSeed"),
        ctx.provenance(col("id"), "spark-component-member-v1", Some(policy)).as("provenance")
      ).transform(ctx.cut)
    ctx.invariant(
      "component_id_underivable",
      componentMembers.where(col("componentId").isNull).count()
    )
    val edgeComp = gEdges.join(
      componentMembers.select(col("gk"), col("researcherId").as("a"), col("componentId")),
      Seq("gk", "a")
    ).groupBy("gk", "componentId").agg(count(lit(1)).as("edgeCount"), sum("w").as("weight"))
    val largestRank = Window.partitionBy("gk").orderBy(col("size").desc, col("componentId"))
    val components = componentMembers.groupBy("gk", "componentId", "componentSeed")
      .agg(count(lit(1)).as("size"))
      .join(edgeComp, Seq("gk", "componentId"), "left")
      .select(
        col("gk"),
        col("componentId"),
        col("componentSeed"),
        col("size"),
        coalesce(col("edgeCount"), lit(0L)).as("edgeCount"),
        coalesce(col("weight"), lit(0L)).as("weight"),
        (row_number().over(largestRank) === 1).as("isLargest"),
        ctx.provenance(col("componentSeed"), "spark-component-v1", Some(policy)).as("provenance")
      ).transform(ctx.cut)
    val largestOf = components.where(col("isLargest")).select(
      col("gk"),
      col("componentId")
        .as("largestComponentId")
    )

    // Communities.
    val (lLabels, lStats) =
      Communities.run(vertices, gEdges, ctx.cfg.job.maxCommunityIterations, ctx.ckpt)
    ctx.iterations += lStats
    ctx.count("communities.not_converged", if lStats.converged then 0L else 1L)
    // Core CommunityId.of(window, graph policy, metric version, label). The metric version is the
    // configured `metricVersion` (job settings): a change of the community method or its
    // parameters is a new metric version, so communities of two versions never share an ID.
    val metricVersion = ctx.cfg.job.metricVersion
    val communityMembers0 = lLabels.join(windowYears, Seq("gk")).withColumn(
      "communityId",
      Udfs.communityId(
        col("startYear"),
        col("endYear"),
        lit(policy),
        lit(metricVersion),
        col("label")
      )
    ).select(
      col("gk"),
      col("id").as("researcherId"),
      col("communityId"),
      col("label").as("communitySeed")
    )
    val commSize = communityMembers0.groupBy("gk", "communityId")
      .agg(count(lit(1)).as("communitySize"))
    val communityMembers = communityMembers0.join(commSize, Seq("gk", "communityId"))
      .withColumn(
        "provenance",
        ctx.provenance(col("researcherId"), "spark-community-member-v1", Some(policy))
      ).transform(ctx.cut)
    ctx.invariant(
      "community_id_underivable",
      communityMembers.where(col("communityId").isNull).count()
    )
    val commOf = communityMembers.select("gk", "researcherId", "communityId")
    val edgeComm = gEdges
      .join(commOf.toDF("gk", "a", "communityA"), Seq("gk", "a"))
      .join(commOf.toDF("gk", "b", "communityB"), Seq("gk", "b"))
      .transform(ctx.cut)
    val crossCommunityEdges = edgeComm.where(col("communityA") =!= col("communityB"))
      .join(
        edges.select(
          col("gk"),
          col("researcherA").as("a"),
          col("researcherB").as("b"),
          col("edgeId")
        ),
        Seq("gk", "a", "b")
      ).select(
        col("gk"),
        col("edgeId"),
        col("a").as("researcherA"),
        col("b").as("researcherB"),
        col("communityA"),
        col("communityB"),
        col("w").as("jointPublicationCount"),
        ctx.provenance(col("edgeId"), "spark-cross-community-edge-v1", Some(policy))
          .as("provenance")
      )
    val internal = edgeComm.where(col("communityA") === col("communityB"))
      .groupBy(col("gk"), col("communityA").as("communityId"))
      .agg(count(lit(1)).as("internalEdges"), sum("w").as("internalWeight"))
    val crossSides = edgeComm.where(col("communityA") =!= col("communityB"))
      .select(col("gk"), col("communityA").as("communityId"), col("w"))
      .unionByName(edgeComm.where(col("communityA") =!= col("communityB"))
        .select(col("gk"), col("communityB").as("communityId"), col("w")))
      .groupBy("gk", "communityId").agg(count(lit(1)).as("crossEdges"), sum("w").as("crossWeight"))
    val commComponent = communityMembers.join(
      componentMembers.select("gk", "researcherId", "componentId"),
      Seq("gk", "researcherId")
    ).groupBy("gk", "communityId").agg(
      countDistinct("componentId").as("componentsSpanned"),
      min("componentId").as("componentId")
    )
    ctx.invariant(
      "community_spans_components",
      commComponent.where(col("componentsSpanned") > 1).count()
    )
    val communities = communityMembers.groupBy("gk", "communityId", "communitySeed")
      .agg(count(lit(1)).as("size"))
      .join(internal, Seq("gk", "communityId"), "left")
      .join(crossSides, Seq("gk", "communityId"), "left")
      .join(commComponent.drop("componentsSpanned"), Seq("gk", "communityId"), "left")
      .select(
        col("gk"),
        col("communityId"),
        col("communitySeed"),
        col("size"),
        coalesce(col("internalEdges"), lit(0L)).as("internalEdges"),
        coalesce(col("internalWeight"), lit(0L)).as("internalWeight"),
        coalesce(col("crossEdges"), lit(0L)).as("crossEdges"),
        coalesce(col("crossWeight"), lit(0L)).as("crossWeight"),
        col("componentId"),
        lit("label-propagation-v1").as("method"),
        ctx.provenance(col("communitySeed"), "spark-community-v1", Some(policy))
          .as("provenance")
      ).transform(ctx.cut)

    // Bridges: participation coefficient over communities (weighted).
    val bridge = Bridges.run(gEdges, commOf.toDF("gk", "id", "community")).select(
      col("gk"),
      col("id").as("researcherId"),
      col("participation"),
      col("crossCommunityDegree"),
      col("crossCommunityWeight"),
      col("otherCommunitiesConnected")
    )

    // K-core.
    val (core, kStats) = KCore.run(vertices, gEdges, ctx.cfg.job.maxCoreIterations, ctx.ckpt)
    ctx.iterations += kStats
    ctx.invariant("k_core_not_converged", if kStats.converged then 0L else 1L)

    val assembled = base
      .join(mWorks, Seq("gk", "researcherId"), "left")
      .join(degree, Seq("gk", "researcherId"), "left")
      .join(componentMembers.drop("provenance"), Seq("gk", "researcherId"), "left")
      .join(largestOf, Seq("gk"), "left")
      .join(
        communityMembers.drop("communitySeed", "provenance"),
        Seq("gk", "researcherId"),
        "left"
      )
      .join(bridge, Seq("gk", "researcherId"), "left")
      .join(core.withColumnRenamed("id", "researcherId"), Seq("gk", "researcherId"), "left")
    val hasEdges = coalesce(col("C"), lit(0L)) > 0
    val metrics1 = assembled.select(
      col("researcherId"),
      struct(col("startYear"), col("endYear")).as("window"),
      col("P").cast("long").as("publicationCount"),
      coalesce(col("C"), lit(0L)).cast("long").as("distinctCoauthorCount"),
      col("T").cast("long").as("totalCoauthorOccurrences"),
      (col("T").cast("double") / col("P").cast("double")).as("averageCoauthorsPerPaper"),
      col("M").cast("long").as("maximumCoauthorsOnOnePaper"),
      slice(col("mWorks"), 1, limit).as("maximumTeamWorkIds"),
      coalesce(col("W"), lit(0L)).cast("double").as("weightedDegree"),
      col("componentId"),
      col("communityId"),
      when(hasEdges, col("participation")).as("bridgeScore"),
      when(hasEdges, lit(BridgeAlgorithms.ParticipationCoefficient)).as("bridgeMethod"),
      col("coreness"),
      lit(ctx.cfg.job.metricVersion).as("metricVersion"),
      ctx.provenance(col("researcherId"), RecordKind.ResearcherMetrics.current, Some(policy))
        .as("provenance"),
      col("gk"),
      size(col("mWorks")).as("maximumTeamWorkCount"),
      col("oversizeWorkCount"),
      col("componentSize"),
      (col("componentId") === col("largestComponentId")).as("inLargestComponent"),
      col("communitySize"),
      coalesce(col("crossCommunityDegree"), lit(0L)).as("crossCommunityDegree"),
      coalesce(col("crossCommunityWeight"), lit(0L)).as("crossCommunityWeight"),
      coalesce(col("otherCommunitiesConnected"), lit(0L)).as("otherCommunitiesConnected")
    )
    val metrics = CoreChecks.validated(
      ctx,
      metrics1,
      "researcher-metrics",
      Schemas.ResearcherMetrics.fieldNames.toIndexedSeq,
      concat_ws("|", col("gk"), col("researcherId"))
    ).repartition(ctx.cfg.job.shufflePartitions, col("gk"), col("researcherId")).transform(ctx.cut)
    ctx.count("metrics.researcher_window_rows", metrics.count())

    val windowSummary = summary(ctx, vertices, gEdges, components, communities, graph.windows)
    Result(
      metrics,
      metricWorks,
      teamsR,
      componentMembers,
      components,
      communityMembers,
      communities,
      crossCommunityEdges,
      windowSummary
    )

  /** One row per window: vertex, edge, component, and community counts (aggregates only). */
  private def summary(
      ctx: RunContext,
      vertices: DataFrame,
      edges: DataFrame,
      components: DataFrame,
      communities: DataFrame,
      windows: DataFrame
  ): DataFrame =
    val v = vertices.groupBy("gk").agg(count(lit(1)).as("vertices"))
    val e = edges.groupBy("gk").agg(count(lit(1)).as("edges"), sum("w").as("totalWeight"))
    val c = components.groupBy("gk").agg(
      count(lit(1)).as("components"),
      max("size").as("largestComponentSize"),
      sum(when(col("size") === 1, 1).otherwise(0)).cast("long").as("singletons")
    )
    val m = communities.groupBy("gk").agg(
      count(lit(1)).as("communities"),
      max("size").as("largestCommunitySize"),
      sum(when(col("size") === 1, 1).otherwise(0)).cast("long").as("singletonCommunities")
    )
    windows.join(v, Seq("gk"), "left").join(e, Seq("gk"), "left").join(c, Seq("gk"), "left")
      .join(m, Seq("gk"), "left")
      .select(
        col("gk"),
        col("startYear"),
        col("endYear"),
        coalesce(col("vertices"), lit(0L)).as("vertices"),
        coalesce(col("edges"), lit(0L)).as("edges"),
        coalesce(col("totalWeight"), lit(0L)).as("totalWeight"),
        coalesce(col("components"), lit(0L)).as("components"),
        coalesce(col("largestComponentSize"), lit(0L)).as("largestComponentSize"),
        when(
          coalesce(col("vertices"), lit(0L)) > 0,
          col("largestComponentSize").cast("double") / col("vertices").cast("double")
        ).as("largestComponentFraction"),
        coalesce(col("singletons"), lit(0L)).as("singletons"),
        coalesce(col("communities"), lit(0L)).as("communities"),
        coalesce(col("largestCommunitySize"), lit(0L)).as("largestCommunitySize"),
        coalesce(col("singletonCommunities"), lit(0L)).as("singletonCommunities"),
        ctx.provenance(col("gk"), "spark-window-summary-v1", Some(ctx.graphPolicy))
          .as("provenance")
      )
