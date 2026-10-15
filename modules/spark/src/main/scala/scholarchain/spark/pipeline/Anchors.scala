package scholarchain.spark.pipeline

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.functions.*

import scholarchain.spark.common.Udfs

/** Scheme-v2 researcher IDs (`scr:v2:`) of identity clusters: the core anchor contract
  * (scholarchain.core.ids.ResearcherAnchor), computed as distributed joins and aggregations.
  * Nothing is collected: the run-wide contested-key set is a DataFrame.
  *
  * Rules (all delegated to core; nothing reimplemented here):
  *   1. person key of a mention = core `ResearcherAnchor.personKeyOrNone(work source dataset,
  *      sourceAuthorId)` (dblp → `dblp-person`, openalex → `openalex-author`, semantic_scholar →
  *      `s2-author`; Unicode NFC and whitespace normalization; NULL when it does not normalize);
  *   2. a cluster is linked when it has two or more distinct mention IDs;
  *   3. a key carried by mentions of two or more linked clusters of the WHOLE RUN is contested and
  *      removed from every cluster (one aggregation by key over all linked clusters; a key counts
  *      once per cluster, so repeated or normalized-equal keys inside one cluster never contest
  *      it);
  *   4. a linked cluster's ID is core `ResearcherId.ofCluster(identity policy, its keys minus the
  *      contested keys, its mention IDs)`; a singleton (an unlinked or UNRESOLVED mention) gets
  *      core `ResearcherId.unlinked(identity policy, mention ID)`;
  *   5. the anchor (kind, key) is reported per cluster from core `ResearcherAnchor.choose` on the
  *      same inputs, so the anchor can be checked against core `ResearcherAnchor.assign`.
  *
  * The source-native `sourceAuthorId` is the anchor; the mention's `orcid` and the researcher's
  * `externalIds` stay evidence only (core contract, human decision M2).
  *
  * Shuffle boundaries: aggregation by cluster label; aggregation by person key (contested keys);
  * anti join and re-aggregation by label (uncontested keys); join back by label.
  */
object Anchors:
  final case class Result(clusters: DataFrame, contested: DataFrame)

  private val NoKeys = array().cast("array<string>")

  /** @param mentions
    *   (label, mentionId, sourceDataset, sourceAuthorId): one row per mention; `label` names its
    *   identity cluster; `sourceDataset` is the wire value of the mention's WORK source dataset
    * @return
    *   clusters: (label, members, clusterSize, personKeys, uncontestedKeys, anchorKind, anchorKey,
    *   researcherId), one row per cluster; contested: (personKey, linkedClusters)
    */
  def run(mentions: DataFrame, identityPolicy: String): Result =
    val keyed = mentions.select(
      col("label"),
      col("mentionId"),
      Udfs.personKey(col("sourceDataset"), col("sourceAuthorId")).as("personKey")
    )
    // collect_set drops NULL keys (a mention without a key is not a candidate, core rule 2).
    val clusters0 = keyed.groupBy("label").agg(
      array_sort(collect_set(col("mentionId"))).as("members"),
      array_sort(collect_set(col("personKey"))).as("personKeys")
    ).withColumn("clusterSize", size(col("members")))
    val linkedKeys = clusters0.where(col("clusterSize") >= 2)
      .select(col("label"), explode(col("personKeys")).as("personKey"))
    // One row per (linked cluster, distinct key): the count is the number of linked clusters.
    val contested = linkedKeys.groupBy("personKey")
      .agg(count(lit(1)).as("linkedClusters"))
      .where(col("linkedClusters") >= 2)
    val uncontested = linkedKeys.join(contested.select("personKey"), Seq("personKey"), "left_anti")
      .groupBy("label").agg(array_sort(collect_list(col("personKey"))).as("uncontestedKeys"))
    val linked = col("clusterSize") >= 2
    val clusters = clusters0.join(uncontested, Seq("label"), "left")
      .withColumn(
        "uncontestedKeys",
        when(linked, coalesce(col("uncontestedKeys"), NoKeys)).otherwise(NoKeys)
      )
      .withColumn("anchor", Udfs.clusterAnchor(col("uncontestedKeys"), col("members")))
      .withColumn(
        "researcherId",
        when(
          linked,
          Udfs.researcherIdOfCluster(lit(identityPolicy), col("uncontestedKeys"), col("members"))
        ).otherwise(Udfs.unlinkedResearcherId(lit(identityPolicy), element_at(col("members"), 1)))
      )
      .select(
        col("label"),
        col("members"),
        col("clusterSize"),
        col("personKeys"),
        col("uncontestedKeys"),
        col("anchor.kind").as("anchorKind"),
        col("anchor.key").as("anchorKey"),
        col("researcherId")
      )
    Result(clusters, contested)

  /** Run-level identity checks over `clusters` (review-02 m3 and m4), as counts:
    *   - `notAnchored`: non-NULL researcher IDs that are not scheme v2 (`ResearcherId.isAnchored`);
    *     a v1 ID mixed into the run is a failure;
    *   - `shared`: researcher IDs that name more than one cluster (a silent merge).
    */
  def checks(clusters: DataFrame): (Long, Long) =
    val ids = clusters.where(col("researcherId").isNotNull)
    val notAnchored = ids.where(!Udfs.isAnchoredResearcherId(col("researcherId"))).count()
    val shared = ids.groupBy("researcherId").agg(countDistinct("label").as("clusters"))
      .where(col("clusters") > 1).count()
    (notAnchored, shared)

  /** Distinct researcher IDs over the given (frame, column) pairs that are not scheme v2. Columns
    * may be strings or arrays of strings. Used once per run over every table that carries
    * researcher IDs (review-02 m3).
    */
  def nonAnchored(sources: Seq[(DataFrame, String)]): Long =
    val ids = sources.map { (df, c) =>
      df.schema(c).dataType match
        case _: org.apache.spark.sql.types.ArrayType => df.select(explode(col(c)).as("id"))
        case _ => df.select(col(c).as("id"))
    }.reduce(_.unionByName(_))
    ids.where(col("id").isNotNull).distinct()
      .where(!Udfs.isAnchoredResearcherId(col("id"))).count()
