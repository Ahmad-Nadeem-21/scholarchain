package scholarchain.spark.pipeline

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

import scholarchain.core.model.YearWindow

/** Window-to-window changes.
  *
  * Windows are compared in their configured order (sorted by start, then end year): each window
  * with the next one. Every metric of every window is computed with the same inclusion rule (a
  * canonical work belongs to window [s, e] when s <= year <= e; works without a year belong to no
  * window), so values are comparable in definition. They are not always comparable in scale; every
  * comparison row states its limitation:
  *   - `unequal-length`: the windows cover different numbers of years, so counts (P, C, T, W) scale
  *     with length; compare A_r, M_r, and structural measures, or normalize per year;
  *   - `overlapping`: the windows share years, so the same works count in both and changes are
  *     damped;
  *   - `gap`: years between the windows are in neither;
  *   - `community-labels`: community IDs are per window; "same community" means the same seed label
  *     (label propagation's winning researcher), a heuristic, not a matched community.
  *
  * Per-researcher deltas (`deltaP`, ..., `deltaW`) are NULL unless the researcher has a metrics row
  * in both windows (`inFrom` and `inTo`).
  */
object Temporal:
  final case class Result(changes: DataFrame, comparisons: DataFrame)

  def limitations(a: YearWindow, b: YearWindow): Vector[String] =
    val la = a.endYear - a.startYear + 1
    val lb = b.endYear - b.startYear + 1
    Vector(
      Option.when(la != lb)("unequal-length"),
      Option.when(b.startYear <= a.endYear && a.startYear <= b.endYear)("overlapping"),
      Option.when(b.startYear > a.endYear + 1)("gap"),
      Some("community-labels")
    ).flatten

  def run(ctx: RunContext, analytics: Analytics.Result): Result =
    val ws = ctx.cfg.windows
    val pairs = ws.zip(ws.drop(1))
    val rows = pairs.map((a, b) =>
      Row(
        a.key,
        b.key,
        a.endYear - a.startYear + 1,
        b.endYear - b.startYear + 1,
        limitations(a, b).mkString(",")
      )
    )
    val schema = StructType(Seq(
      StructField("fromWindow", StringType, false),
      StructField("toWindow", StringType, false),
      StructField("fromYears", IntegerType, false),
      StructField("toYears", IntegerType, false),
      StructField("limitations", StringType, false)
    ))
    val comparisons = ctx.spark.createDataFrame(ctx.spark.sparkContext.parallelize(rows, 1), schema)
      .withColumn(
        "provenance",
        ctx.provenance(
          concat_ws("->", col("fromWindow"), col("toWindow")),
          "spark-window-comparison-v1",
          Some(ctx.graphPolicy)
        )
      )
      .withColumn("inclusionRule", lit("canonical work year within inclusive window"))
    val m = analytics.metrics.join(
      analytics.communityMembers.select("gk", "researcherId", "communitySeed"),
      Seq("gk", "researcherId"),
      "left"
    ).select(
      col("gk"),
      col("researcherId"),
      col("publicationCount").as("P"),
      col("distinctCoauthorCount").as("C"),
      col("totalCoauthorOccurrences").as("T"),
      col("averageCoauthorsPerPaper").as("A"),
      col("maximumCoauthorsOnOnePaper").as("M"),
      col("weightedDegree").as("W"),
      col("componentId"),
      col("componentSize"),
      col("inLargestComponent"),
      col("communityId"),
      col("communitySeed"),
      col("bridgeScore"),
      col("otherCommunitiesConnected"),
      col("coreness")
    )
    val cols = m.columns.filterNot(c => c == "gk" || c == "researcherId")
    def side(prefix: String, keyName: String) =
      m.select((col("gk").as(keyName) +: col("researcherId") +: cols.toIndexedSeq.map(c =>
        col(c).as(prefix + c.capitalize)
      ))*)
    val keys = comparisons.select("fromWindow", "toWindow", "limitations")
    val from = keys.join(side("from", "fromWindow"), Seq("fromWindow"))
    val to = keys.join(side("to", "toWindow"), Seq("toWindow"))
    val keyed =
      from.join(to, Seq("fromWindow", "toWindow", "limitations", "researcherId"), "full_outer")
    // A delta is defined only when the researcher has a metrics row in BOTH windows; otherwise it
    // is NULL (never "absent = 0": A is undefined without publications, and P, C, T, M, W of a
    // window the researcher is not in are not measurements). `inFrom` / `inTo` say which side
    // exists.
    val inBoth = col("fromP").isNotNull && col("toP").isNotNull
    def delta(name: String) =
      when(inBoth, col("to" + name).cast("double") - col("from" + name).cast("double"))
        .as("delta" + name)
    val changes = keyed.select(
      col("fromWindow"),
      col("toWindow"),
      col("researcherId"),
      col("fromP").isNotNull.as("inFrom"),
      col("toP").isNotNull.as("inTo"),
      col("fromP"),
      col("toP"),
      delta("P"),
      col("fromC"),
      col("toC"),
      delta("C"),
      col("fromT"),
      col("toT"),
      delta("T"),
      col("fromA"),
      col("toA"),
      delta("A"),
      col("fromM"),
      col("toM"),
      delta("M"),
      col("fromW"),
      col("toW"),
      delta("W"),
      col("fromComponentSize"),
      col("toComponentSize"),
      col("fromInLargestComponent"),
      col("toInLargestComponent"),
      col("fromCommunityId"),
      col("toCommunityId"),
      (col("fromCommunitySeed") === col("toCommunitySeed")).as("sameCommunitySeed"),
      col("fromBridgeScore"),
      col("toBridgeScore"),
      (col("toBridgeScore") - col("fromBridgeScore")).as("deltaBridgeScore"),
      col("fromOtherCommunitiesConnected"),
      col("toOtherCommunitiesConnected"),
      col("fromCoreness"),
      col("toCoreness"),
      col("limitations"),
      ctx.provenance(col("researcherId"), "spark-temporal-change-v1", Some(ctx.graphPolicy))
        .as("provenance")
    )
    Result(changes, comparisons)
