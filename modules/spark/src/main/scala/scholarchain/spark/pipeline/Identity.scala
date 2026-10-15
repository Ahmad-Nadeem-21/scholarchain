package scholarchain.spark.pipeline

import org.apache.spark.sql.{Column, DataFrame}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*

import scholarchain.core.model.{MatchOutcome, RecordKind}
import scholarchain.spark.graph.Components
import scholarchain.spark.io.Decoders

/** Canonical researcher and work identities from entity-resolution decisions (read as data).
  *
  * Identity policy implemented here (documented in the module README, "Identity"):
  *   - Researchers: the identity clusters are the connected components of the graph whose vertices
  *     are all author mentions and whose edges are ACCEPTED MENTION_MENTION decisions. Entity
  *     resolution's component-consistency post-pass guarantees that no component joins mentions it
  *     decided must stay apart; this stage re-checks it and reports any violation as an invariant
  *     failure (it never splits or merges on its own).
  *   - Researcher ID = scheme v2 (`scr:v2:`), the core anchor contract (see Anchors): a linked
  *     cluster anchors on its best uncontested source-native person key (`sourceAuthorId` read in
  *     the namespace of its work's source dataset: dblp-person, then openalex-author, then
  *     s2-author), else on its smallest mention ID (core ResearcherId.ofCluster); a mention in no
  *     ACCEPTED decision gets core ResearcherId.unlinked, its own singleton identity: unresolved
  *     mentions are kept as their own researchers and never merged. Contested keys (carried by two
  *     or more linked clusters) are computed over the whole run. The anchor exception to "external
  *     IDs are never promoted" is the source-native `sourceAuthorId` only: the mention's `orcid`
  *     and the researcher's `externalIds` stay evidence and never form or change a researcher ID.
  *   - Internal disagreement (Phase 6 M1, human decision "flag and audit"): every decided
  *     non-ACCEPTED MENTION_MENTION pair (REJECTED on any path, UNRESOLVED, CONFLICT) whose two
  *     mentions end up in one cluster is written to `identity/internal_disagreements`, counted per
  *     outcome and match path, and the researcher's `identityStatus` becomes
  *     LINKED_WITH_INTERNAL_DISAGREEMENT. The cluster is kept (never split). CONFLICT and REJECTED
  *     on EXACT_ID / DETERMINISTIC_BIBLIOGRAPHIC also stay invariant failures, as before.
  *   - Works: clusters are the components of ACCEPTED WORK_WORK decisions. The canonical work ID is
  *     the smallest member work ID (core CanonicalOrder); that member is the primary record. Teams,
  *     pairs, and metrics use the primary record only, so one paper reported by several sources
  *     counts once. VERSION_OF relations stay distinct works (recorded in work_relations).
  */
object Identity:
  final case class Result(
      mentions: DataFrame,
      workMap: DataFrame,
      canonicalWorks: DataFrame,
      sourceWorks: DataFrame,
      researchers: DataFrame,
      authorship: DataFrame,
      workRelations: DataFrame,
      researcherDecisions: DataFrame,
      clusters: DataFrame,
      contestedKeys: DataFrame,
      internalDisagreements: DataFrame
  )

  val LinkedWithInternalDisagreement = "LINKED_WITH_INTERNAL_DISAGREEMENT"

  private val Accepted = MatchOutcome.Accepted.wire
  private val Unresolved = MatchOutcome.Unresolved.wire
  private val Conflict = MatchOutcome.Conflict.wire
  private val Rejected = MatchOutcome.Rejected.wire
  private val RulePaths = Decoders.ErRulePaths
  private val KnownPaths = Decoders.ErMatchPaths

  def run(ctx: RunContext, works: DataFrame, decisions: DataFrame): Result =
    // The decoder already rejects any matchPath outside the ER set (decode_failed); this re-check
    // keeps the per-path counters and their driver collection bounded even if it ever did not.
    ctx.invariant(
      "identity_er_decision_unknown_match_path",
      decisions.where(col("matchPath").isNull || !col("matchPath").isin(KnownPaths*)).count()
    )

    val mentions0 = works.select(
      col("workId"),
      col("provenance.sourceDataset").as("workSource"),
      explode(col("authors")).as("m")
    ).select(
      col("m.mentionId").as("mentionId"),
      col("workId"),
      col("m.position").as("position"),
      col("m.rawName").as("rawName"),
      col("m.normalizedName").as("normalizedName"),
      col("m.sourceAuthorId").as("sourceAuthorId"),
      col("m.orcid").as("orcid"),
      col("m.affiliationIds").as("affiliationIds"),
      col("m.affiliationNames").as("affiliationNames"),
      col("m.provenance.sourceDataset").as("mentionSource"),
      // The work's source dataset names the person-key namespace (core anchor rule 1).
      col("workSource"),
      col("m.provenance").as("provenance")
    ).transform(ctx.cut)
    ctx.count("identity.mentions", mentions0.count())

    // ---------------------------------------------------------------- researcher decisions
    val rDec = decisions.where(col("candidateType") === "MENTION_MENTION")
    val knownMention = mentions0.select("mentionId")
    val rKnown = rDec
      .join(knownMention.withColumnRenamed("mentionId", "leftId"), Seq("leftId"), "left_semi")
      .join(knownMention.withColumnRenamed("mentionId", "rightId"), Seq("rightId"), "left_semi")
      .transform(ctx.cut)
    ctx.rejectRows(
      rDec.join(rKnown.select("pairId"), Seq("pairId"), "left_anti"),
      "identity",
      "er_decision_unknown_mention",
      "er-decision",
      col("pairId"),
      concat_ws(" ", col("leftId"), col("rightId"))
    )
    ctx.count("identity.researcher_decisions", rKnown.count())

    val (mLabels, mStats) = Components.run(
      mentions0.select(lit("identity").as("gk"), col("mentionId").as("id")),
      rKnown.where(col("outcome") === Accepted)
        .select(lit("identity").as("gk"), col("leftId").as("a"), col("rightId").as("b")),
      ctx.cfg.job.maxIdentityIterations,
      ctx.ckpt
    )
    ctx.iterations += mStats
    ctx.invariant("identity_clustering_not_converged", if mStats.converged then 0L else 1L)

    // Scheme-v2 researcher IDs (core anchor contract; contested keys over the whole run).
    val anchors = Anchors.run(
      mLabels.select(col("label"), col("id").as("mentionId")).join(
        mentions0.select(
          col("mentionId"),
          col("workSource").as("sourceDataset"),
          col("sourceAuthorId")
        ),
        Seq("mentionId")
      ),
      ctx.identityPolicy
    )
    val clusters = anchors.clusters.transform(ctx.cut)
    val contestedKeys = anchors.contested.select(
      col("personKey"),
      col("linkedClusters"),
      ctx.provenance(col("personKey"), "spark-contested-person-key-v1", Some(ctx.identityPolicy))
        .as("provenance")
    ).transform(ctx.cut)
    ctx.count("identity.contested_person_keys", contestedKeys.count())
    ctx.count("identity.clusters", clusters.count())
    ctx.count(
      "identity.clusters_anchored_on_person_key",
      clusters.where(col("anchorKind") === "person-key").count()
    )
    ctx.invariant(
      "identity_researcher_id_underivable",
      clusters.where(col("researcherId").isNull).count()
    )
    val (notAnchored, shared) = Anchors.checks(clusters)
    ctx.invariant("identity_researcher_id_not_anchored", notAnchored)
    ctx.invariant("identity_researcher_id_shared_by_clusters", shared)

    // Per-mention decision summary: which outcomes touch the mention.
    val touch = rKnown.select(col("leftId").as("mentionId"), col("outcome"), col("confidence"))
      .unionByName(rKnown.select(col("rightId").as("mentionId"), col("outcome"), col("confidence")))
      .groupBy("mentionId").agg(
        max(when(col("outcome") === Conflict, 1).otherwise(0)).as("hasConflict"),
        max(when(col("outcome") === Unresolved, 1).otherwise(0)).as("hasUnresolved"),
        max(when(col("outcome") === Rejected, 1).otherwise(0)).as("hasRejected"),
        max(when(col("outcome") === Accepted, col("confidence"))).as("acceptedConfidence"),
        max(when(col("outcome").isin(Unresolved, Conflict), col("confidence")))
          .as("openConfidence")
      )

    val mentions = mentions0
      .join(mLabels.select(col("id").as("mentionId"), col("label")), Seq("mentionId"))
      .join(clusters.select("label", "researcherId", "clusterSize"), Seq("label"))
      .join(touch, Seq("mentionId"), "left")
      .withColumn(
        "resolutionStatus",
        when(col("clusterSize") > 1, "LINKED")
          .when(col("hasConflict") === 1, "CONFLICT_CANDIDATE")
          .when(col("hasUnresolved") === 1, "UNRESOLVED_CANDIDATE")
          .when(col("hasRejected") === 1, "REJECTED_ONLY")
          .otherwise("NO_CANDIDATE")
      )
      .withColumn("matchOutcome", when(col("clusterSize") > 1, Accepted).otherwise(Unresolved))
      .withColumn(
        "confidence",
        when(col("clusterSize") > 1, coalesce(col("acceptedConfidence"), lit(0.0)))
          .otherwise(coalesce(col("openConfidence"), lit(0.0)))
      )
      .drop(
        "label",
        "hasConflict",
        "hasUnresolved",
        "hasRejected",
        "acceptedConfidence",
        "openConfidence"
      )
      .transform(ctx.cut)
    mentions.groupBy("resolutionStatus").count().collect().foreach(r =>
      ctx.count(s"identity.mentions.${r.getString(0)}", r.getLong(1))
    )

    // Invariant: no decided CONFLICT pair, and no pair REJECTED by an identifier or deterministic
    // rule, may end up inside one researcher cluster.
    val rOf = mentions.select("mentionId", "researcherId")
    val inCluster = rKnown
      .where(col("outcome") === Conflict ||
        (col("outcome") === Rejected && col("matchPath").isin(RulePaths*)))
      .join(rOf.toDF("leftId", "rl"), Seq("leftId"))
      .join(rOf.toDF("rightId", "rr"), Seq("rightId"))
      .where(col("rl") === col("rr"))
    val nIn = ctx.rejectRows(
      inCluster,
      "identity",
      "cluster_contains_conflicting_pair",
      "er-decision",
      col("pairId"),
      concat_ws(" ", col("outcome"), col("matchPath"), col("rl"))
    )
    ctx.invariant("identity_cluster_contains_conflicting_pair", nIn)

    // Flag and audit (M1): every decided non-ACCEPTED pair inside one cluster, on any match path.
    val internalDisagreements = rKnown.where(col("outcome") =!= Accepted)
      .join(rOf.toDF("leftId", "rl"), Seq("leftId"))
      .join(rOf.toDF("rightId", "rr"), Seq("rightId"))
      .where(col("rl") === col("rr"))
      .select(
        col("pairId"),
        col("leftId"),
        col("rightId"),
        col("outcome"),
        col("matchPath"),
        col("confidence"),
        col("policyVersion").as("erPolicyVersion"),
        col("rl").as("researcherId"),
        ctx.provenance(
          col("pairId"),
          "spark-identity-disagreement-v1",
          Some(ctx.identityPolicy)
        ).as("provenance")
      ).transform(ctx.cut)
    ctx.count("identity.internal_disagreements", internalDisagreements.count())
    // One row per (outcome, match path) present: at most 3 non-ACCEPTED outcomes (core
    // MatchOutcome, validated by the core codec) x 4 ER match paths (Decoders.ErMatchPaths, the
    // only values the decoder lets through; filtered again here) = 12 rows. Counter names are
    // therefore built from fixed, known keys only.
    internalDisagreements
      .where(col("matchPath").isin(KnownPaths*))
      .groupBy("outcome", "matchPath").count().collect().foreach(r =>
        ctx.count(
          s"identity.internal_disagreements.${r.getString(0)}.${r.getString(1)}",
          r.getLong(2)
        )
      )
    val disagreeing = internalDisagreements.select("researcherId").distinct()
      .withColumn("hasInternalDisagreement", lit(true))

    // ---------------------------------------------------------------- works
    val wDec = decisions.where(col("candidateType") === "WORK_WORK")
    val knownWork = works.select("workId")
    val wKnown = wDec
      .join(knownWork.withColumnRenamed("workId", "leftId"), Seq("leftId"), "left_semi")
      .join(knownWork.withColumnRenamed("workId", "rightId"), Seq("rightId"), "left_semi")
      .transform(ctx.cut)
    ctx.rejectRows(
      wDec.join(wKnown.select("pairId"), Seq("pairId"), "left_anti"),
      "identity",
      "er_decision_unknown_work",
      "er-decision",
      col("pairId"),
      concat_ws(" ", col("leftId"), col("rightId"))
    )
    val (wLabels, wStats) = Components.run(
      works.select(lit("work-identity").as("gk"), col("workId").as("id")),
      wKnown.where(col("outcome") === Accepted)
        .select(lit("work-identity").as("gk"), col("leftId").as("a"), col("rightId").as("b")),
      ctx.cfg.job.maxIdentityIterations,
      ctx.ckpt
    )
    ctx.iterations += wStats.copy(algorithm = "work-identity-components")
    ctx.invariant("work_clustering_not_converged", if wStats.converged then 0L else 1L)
    val workMap0 = wLabels.select(col("id").as("workId"), col("label").as("canonicalWorkId"))
      .withColumn("isPrimary", col("workId") === col("canonicalWorkId"))
    val wInCluster = wKnown
      .where(col("outcome") === Conflict ||
        (col("outcome") === Rejected && col("matchPath").isin(RulePaths*)))
      .join(
        workMap0.select(col("workId").as("leftId"), col("canonicalWorkId").as("cl")),
        Seq(
          "leftId"
        )
      )
      .join(
        workMap0.select(col("workId").as("rightId"), col("canonicalWorkId").as("cr")),
        Seq(
          "rightId"
        )
      )
      .where(col("cl") === col("cr"))
    val nWIn = ctx.rejectRows(
      wInCluster,
      "identity",
      "work_cluster_contains_conflicting_pair",
      "er-decision",
      col("pairId"),
      concat_ws(" ", col("outcome"), col("matchPath"), col("cl"))
    )
    ctx.invariant("work_cluster_contains_conflicting_pair", nWIn)

    // Canonical year: the primary record's year, else the earliest member year.
    val memberInfo = works.select("workId", "year", "topicIds", "provenance")
      .join(workMap0, Seq("workId"))
      .groupBy("canonicalWorkId").agg(
        array_sort(collect_list(col("workId"))).as("memberWorkIds"),
        array_sort(collect_set(col("provenance.sourceDataset"))).as("sourceDatasets"),
        min("year").as("earliestYear"),
        array_sort(array_distinct(flatten(collect_list(col("topicIds"))))).as("topicIds")
      )
    val canonicalWorks = works.join(workMap0.where(col("isPrimary")), Seq("workId"))
      .drop("topicIds")
      .join(memberInfo, Seq("canonicalWorkId"))
      .select(
        col("canonicalWorkId"),
        col("title"),
        col("normalizedTitle"),
        coalesce(col("year"), col("earliestYear")).as("year"),
        col("year").isNull.and(col("earliestYear").isNotNull).as("yearFromOtherMember"),
        col("recordType"),
        col("venueId"),
        col("venueName"),
        col("doi"),
        col("arxivId"),
        col("memberWorkIds"),
        size(col("memberWorkIds")).as("memberCount"),
        col("sourceDatasets"),
        col("topicIds"),
        size(col("authors")).as("primaryMentionCount"),
        col("provenance").as("primaryProvenance"),
        ctx.provenance(col("canonicalWorkId"), "spark-canonical-work-v1", Some(ctx.identityPolicy))
          .as("provenance")
      ).transform(ctx.cut)
    ctx.count("identity.canonical_works", canonicalWorks.count())
    ctx.count("identity.source_works", works.count())
    val workMap = workMap0
      .join(canonicalWorks.select("canonicalWorkId", "year"), Seq("canonicalWorkId"))
      .withColumnRenamed("year", "canonicalYear")
      .transform(ctx.cut)
    ctx.count(
      "identity.canonical_works_without_year",
      canonicalWorks.where(col("year").isNull).count()
    )

    val sourceWorks = works.join(
      workMap.select("workId", "canonicalWorkId", "isPrimary"),
      Seq(
        "workId"
      )
    ).select(
      col("workId"),
      col("canonicalWorkId"),
      col("isPrimary"),
      col("source"),
      col("sourceRecordId"),
      col("recordType"),
      col("title"),
      col("year"),
      col("venueId"),
      col("venueName"),
      col("doi"),
      col("arxivId"),
      col("externalIds"),
      col("topicIds"),
      size(col("authors")).as("mentionCount"),
      col("provenance")
    )

    val workRelations = wKnown.where(col("relationType").isNotNull).select(
      col("relationType"),
      col("relationFrom").as("fromWorkId"),
      col("relationTo").as("toWorkId"),
      col("pairId").as("evidencePairId"),
      col("outcome"),
      col("matchPath"),
      col("provenance")
    )

    // ---------------------------------------------------------------- researchers
    val nameCounts = mentions.groupBy("researcherId", "rawName").agg(count(lit(1)).as("n"))
    val display = nameCounts.withColumn(
      "r",
      row_number().over(Window.partitionBy("researcherId").orderBy(col("n").desc, col("rawName")))
    ).where(col("r") === 1).select(col("researcherId"), col("rawName").as("displayName"))
    val ext = externalIds(ctx, mentions)
    val researchers0 = mentions.groupBy("researcherId").agg(
      array_sort(collect_set(col("rawName"))).as("allNames"),
      array_sort(collect_list(col("mentionId"))).as("mentionIds"),
      first(col("clusterSize")).as("clusterSize"),
      min(col("resolutionStatus")).as("anyStatus"),
      array_sort(collect_set(col("mentionSource"))).as("sourceDatasets")
    ).join(display, Seq("researcherId"))
      .join(ext, Seq("researcherId"), "left")
      .join(clusters.select("researcherId", "anchorKind", "anchorKey"), Seq("researcherId"), "left")
      .join(disagreeing, Seq("researcherId"), "left")
    val researchers1 = researchers0.select(
      col("researcherId"),
      col("displayName"),
      array_remove(col("allNames"), col("displayName")).as("nameVariants"),
      coalesce(
        col("externalIds"),
        map_from_arrays(array().cast("array<string>"), array().cast("array<string>"))
      ).as("externalIds"),
      lit(ctx.identityPolicy).as("identityPolicyVersion"),
      ctx.provenance(
        element_at(col("mentionIds"), 1),
        RecordKind.CanonicalResearcher.current,
        Some(ctx.identityPolicy)
      ).as("provenance"),
      col("mentionIds"),
      col("clusterSize").as("mentionCount"),
      when(col("hasInternalDisagreement"), LinkedWithInternalDisagreement)
        .when(col("clusterSize") > 1, "LINKED")
        .otherwise(col("anyStatus")).as("identityStatus"),
      col("sourceDatasets"),
      col("anchorKind"),
      col("anchorKey")
    )
    val researchers = CoreChecks.validated(
      ctx,
      researchers1,
      "canonical-researcher",
      scholarchain.spark.io.Schemas.CanonicalResearcher.fieldNames.toIndexedSeq,
      col("researcherId")
    ).transform(ctx.cut)
    ctx.count("identity.researchers", researchers.count())
    ctx.count(
      "identity.researchers_with_internal_disagreement",
      researchers.where(col("identityStatus") === LinkedWithInternalDisagreement).count()
    )

    // ---------------------------------------------------------------- authorship
    val authorship1 = mentions.select(
      col("workId"),
      col("researcherId"),
      col("mentionId"),
      col("position"),
      col("matchOutcome"),
      col("confidence"),
      ctx.provenance(col("mentionId"), RecordKind.Authorship.current, Some(ctx.identityPolicy))
        .as("provenance"),
      col("resolutionStatus")
    )
    val authorship = CoreChecks.validated(
      ctx,
      authorship1,
      "authorship",
      scholarchain.spark.io.Schemas.AuthorshipRecord.fieldNames.toIndexedSeq,
      col("mentionId")
    ).transform(ctx.cut)
    ctx.count("identity.authorship_records", authorship.count())

    Result(
      mentions,
      workMap,
      canonicalWorks,
      sourceWorks,
      researchers,
      authorship,
      workRelations,
      rKnown,
      clusters,
      contestedKeys,
      internalDisagreements
    )

  /** External identifiers asserted by a cluster's mentions, by namespace: `orcid` (mention ORCID),
    * and the source-native author key under `dblp`, `openalex`, or `s2` by the mention's source
    * dataset. A namespace with more than one distinct value in one cluster is left out (and
    * counted): disagreeing assertions are evidence of a problem, not an identifier.
    */
  private def externalIds(ctx: RunContext, mentions: DataFrame): DataFrame =
    val nsOfSource: Column =
      when(col("mentionSource") === "dblp", "dblp")
        .when(col("mentionSource") === "openalex", "openalex")
        .when(col("mentionSource") === "semantic_scholar", "s2")
    val pairs = mentions.select(col("researcherId"), lit("orcid").as("ns"), col("orcid").as("v"))
      .unionByName(mentions.select(
        col("researcherId"),
        nsOfSource.as("ns"),
        col("sourceAuthorId").as("v")
      ))
      .where(col("ns").isNotNull && col("v").isNotNull && length(trim(col("v"))) > 0)
    val agg = pairs.groupBy("researcherId", "ns")
      .agg(countDistinct("v").as("values"), min("v").as("v")).transform(ctx.cut)
    ctx.count(
      "identity.researcher_external_id_disagreements",
      agg.where(col("values") > 1).count()
    )
    agg.where(col("values") === 1).groupBy("researcherId")
      .agg(map_from_entries(array_sort(collect_list(struct(col("ns"), col("v"))))).as(
        "externalIds"
      ))

/** Core validation of derived records before they are used or written. */
object CoreChecks:
  /** Rows of `df` whose projection onto `coreFields` is a valid core record of `kind`. Failing rows
    * go to the rejects table (stage `core-validation`) and are counted as invariant failures: this
    * stage built them, so a failure is a defect, not bad input.
    */
  def validated(
      ctx: RunContext,
      df: DataFrame,
      kind: String,
      coreFields: Seq[String],
      key: Column
  ): DataFrame =
    val checked = df.withColumn(
      "__err",
      scholarchain.spark.io.CoreValidation.checkUdf(
        lit(kind),
        to_json(struct(coreFields.map(col)*), Map("ignoreNullFields" -> "false"))
      )
    ).transform(ctx.cut)
    val n = ctx.rejectRows(
      checked.where(col("__err").isNotNull),
      "core-validation",
      s"invalid_$kind",
      kind,
      key,
      col("__err")
    )
    ctx.invariant(s"core_validation_failed.$kind", n)
    checked.where(col("__err").isNull).drop("__err")
