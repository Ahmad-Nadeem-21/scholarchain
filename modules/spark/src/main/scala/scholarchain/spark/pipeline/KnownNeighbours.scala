package scholarchain.spark.pipeline

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*

import scholarchain.spark.config.SparkJobSettings

/** `run/known-neighbours.json` (Phase 15, M3): ground truth for a retrieval-correctness check of
  * the live graph and vector stores against this run's Spark outputs. Written only when
  * `SparkJobSettings.knownNeighbourCount` > 0.
  *
  * Researchers: the first `knownNeighbourCount` researchers in the module's researcher order
  * (SemanticCap.researcherScores: weighted degree W summed over all windows, descending, then
  * publications P, then researcher ID). They are the first the profile cap keeps, so each has a
  * researcher-profile document in `semantic/summaries` for every window (the file states the
  * `profileSummaryId`, null when none exists).
  *
  * For each researcher and each window in which the researcher has a metrics row (P > 0 in that
  * inclusive window): P, C, W, component, community and its size, coreness, the `topK` coauthors
  * with the most joint publications (ties by researcher ID; `coauthorsListed` of
  * `distinctCoauthorCount`, and `coauthorsTruncated` when the list is cut), and the `topK` topics
  * of the works behind P (ties by topic ID). `topK` is `summaryTopK`, the same k as the summary
  * text uses. Every number is read from the computed tables of the same run; nothing is derived
  * from a model.
  *
  * Bounded: at most `knownNeighbourCount` (ceiling 200) x windows x `topK` x 2 small rows are
  * collected to build the file; no graph table is collected.
  *
  * Labels: `provenance.label` is `derived-from-spark-output`; the file is ground truth for the
  * stores only for the same run ID and snapshot. Display names are untrusted source text: JSON
  * strings only.
  */
object KnownNeighbours:
  val Version: String = "spark-known-neighbours-v1"
  val Path: String = "run/known-neighbours.json"

  val Rule: String =
    "first N researchers in the order (sum of weighted degree over windows desc, sum of " +
      "publications desc, researcherId); per window with a metrics row: coauthors by joint " +
      "publications desc then researcherId (top k), topics by works desc then topicId (top k)"

  def write(
      ctx: RunContext,
      ex: Exporter,
      identity: Identity.Result,
      graph: CoauthorGraph.Result,
      analytics: Analytics.Result,
      topics: DataFrame,
      summaries: DataFrame
  ): String =
    val n = ctx.cfg.job.knownNeighbourCount
    // Collect bound (visible at both collects below): validation already limits summaryTopK to
    // SummaryTopKCeiling; the clamp keeps the bound true for a config built in code. Each collect
    // holds at most n x windows x k rows, and EffectiveConfig.of refuses a configuration where
    // that product exceeds SparkJobSettings.KnownNeighbourRowCeiling (100,000).
    val k = math.min(ctx.cfg.job.summaryTopK, SparkJobSettings.SummaryTopKCeiling)
    require(n >= 1, "knownNeighbourCount must be >= 1 to write the file")
    val names = identity.researchers.select(col("researcherId"), col("displayName"))
    val scores = SemanticCap.researcherScores(analytics.metrics).join(names, "researcherId")
    val seeds = scores.orderBy(col("s1").desc, col("s2").desc, col("researcherId").asc)
      .limit(n).transform(ctx.cut)
    val seedRows = seeds.orderBy(col("s1").desc, col("s2").desc, col("researcherId").asc)
      .collect().toVector
    val ranks =
      seedRows.zipWithIndex.map((r, i) => r.getAs[String]("researcherId") -> (i + 1)).toMap
    val seedIds = seeds.select("researcherId")

    val rows = analytics.metrics.join(seedIds, "researcherId", "left_semi").select(
      "researcherId",
      "gk",
      "publicationCount",
      "distinctCoauthorCount",
      "weightedDegree",
      "componentId",
      "communityId",
      "communitySize",
      "coreness"
    ).collect().toVector

    val edges = graph.edges
    val ends = edges.select(
      col("gk"),
      col("researcherA").as("researcherId"),
      col("researcherB").as("coauthor"),
      col("jointPublicationCount").as("joint")
    ).unionByName(edges.select(
      col("gk"),
      col("researcherB").as("researcherId"),
      col("researcherA").as("coauthor"),
      col("jointPublicationCount").as("joint")
    )).join(seedIds, "researcherId", "left_semi")
      .join(names.toDF("coauthor", "coauthorName"), "coauthor")
    val coauthors = ends.withColumn(
      "rk",
      row_number().over(
        Window.partitionBy("gk", "researcherId").orderBy(col("joint").desc, col("coauthor"))
      )
    ).where(col("rk") <= k).collect().toVector

    val topicNames = topics.select(col("topicId"), col("name").as("topicName"))
    val topicRows = analytics.metricWorks.select("gk", "researcherId", "workId")
      .join(seedIds, "researcherId", "left_semi")
      .join(
        identity.canonicalWorks.select(col("canonicalWorkId").as("workId"), col("topicIds")),
        "workId"
      )
      .select(col("gk"), col("researcherId"), explode(col("topicIds")).as("topicId"))
      .join(topicNames, "topicId")
      .groupBy("gk", "researcherId", "topicId", "topicName").agg(count(lit(1)).as("works"))
      .withColumn(
        "rk",
        row_number().over(
          Window.partitionBy("gk", "researcherId").orderBy(col("works").desc, col("topicId"))
        )
      ).where(col("rk") <= k).collect().toVector

    val profileIds = summaries.where(col("documentType") === "researcher-profile")
      .join(seedIds.select(col("researcherId").as("entityId")), "entityId", "left_semi")
      .select("entityId", "gk", "summaryId").collect().toVector
      .map(r => (r.getString(0), r.getString(1)) -> r.getString(2)).toMap

    def key(r: Row): (String, String) = (r.getAs[String]("researcherId"), r.getAs[String]("gk"))
    val coBy = coauthors.groupBy(key)
    val toBy = topicRows.groupBy(key)
    val windowMeta = ctx.cfg.windows.map(w => w.key -> w).toMap
    val windowKeys = ctx.cfg.windows.map(_.key)

    def num(r: Row, c: String): ujson.Value = r.getAs[Any](c) match
      case x: Number => ujson.Num(x.doubleValue)
      case _ => ujson.Null
    def str(r: Row, c: String): ujson.Value =
      Option(r.getAs[String](c)).fold[ujson.Value](ujson.Null)(ujson.Str(_))

    def researcherJson(row: Row): ujson.Value =
      val id = row.getAs[String]("researcherId")
      val perWindow = rows.filter(_.getAs[String]("researcherId") == id)
        .sortBy(r => windowKeys.indexOf(r.getAs[String]("gk")))
        .map { r =>
          val gk = r.getAs[String]("gk")
          val w = windowMeta(gk)
          val cos = coBy.getOrElse((id, gk), Vector.empty).sortBy(_.getAs[Int]("rk"))
          val c = r.getAs[Long]("distinctCoauthorCount")
          ujson.Obj(
            "windowKey" -> gk,
            "startYear" -> w.startYear,
            "endYear" -> w.endYear,
            "publicationCount" -> num(r, "publicationCount"),
            "distinctCoauthorCount" -> num(r, "distinctCoauthorCount"),
            "weightedDegree" -> num(r, "weightedDegree"),
            "componentId" -> str(r, "componentId"),
            "communityId" -> str(r, "communityId"),
            "communitySize" -> num(r, "communitySize"),
            "coreness" -> num(r, "coreness"),
            "profileSummaryId" -> profileIds.get((
              id,
              gk
            )).fold[ujson.Value](ujson.Null)(ujson.Str(_)),
            "coauthorsListed" -> cos.size,
            "coauthorsTruncated" -> (cos.size.toLong < c),
            "topCoauthors" -> ujson.Arr.from(cos.map(x =>
              ujson.Obj(
                "researcherId" -> str(x, "coauthor"),
                "displayName" -> str(x, "coauthorName"),
                "jointPublicationCount" -> num(x, "joint")
              )
            )),
            "topTopics" -> ujson.Arr.from(
              toBy.getOrElse((id, gk), Vector.empty).sortBy(_.getAs[Int]("rk")).map(x =>
                ujson.Obj(
                  "topicId" -> str(x, "topicId"),
                  "name" -> str(x, "topicName"),
                  "workCount" -> num(x, "works")
                )
              )
            )
          )
        }
      ujson.Obj(
        "rank" -> ranks(id),
        "researcherId" -> id,
        "displayName" -> str(row, "displayName"),
        "weightedDegreeSum" -> num(row, "s1"),
        "publicationSum" -> num(row, "s2"),
        "windows" -> ujson.Arr.from(perWindow)
      )

    val file = ujson.Obj(
      "version" -> Version,
      "provenance" -> ujson.Obj(
        "label" -> "derived-from-spark-output",
        "sourceDataset" -> "scholarchain",
        "runId" -> ctx.runId,
        "snapshot" -> ctx.snapshot,
        "runScope" -> ctx.cfg.runScope.wire,
        "graphPolicyVersion" -> ctx.graphPolicy,
        "identityPolicyVersion" -> ctx.identityPolicy,
        "metricVersion" -> ctx.cfg.job.metricVersion,
        "summarySourceVersion" -> ctx.summarySourceVersion
      ),
      "selectionRule" -> Rule,
      "researcherCount" -> seedRows.size,
      "topK" -> k,
      "windowRule" -> "inclusive",
      "windows" -> ujson.Arr.from(ctx.cfg.windows.map(w =>
        ujson.Obj("key" -> w.key, "startYear" -> w.startYear, "endYear" -> w.endYear)
      )),
      "researchers" -> ujson.Arr.from(seedRows.map(researcherJson))
    )
    ex.writeText(Path, ujson.write(file, indent = 2) + "\n")
