package scholarchain.spark.pipeline

import org.apache.spark.sql.{Column, DataFrame}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*

/** Deterministic per-document-type cap of the semantic summaries (Phase 15, decision 7;
  * `SparkJobSettings.maxSummariesPerType`). The vector loader embeds every row of
  * `semantic/summaries`, so the cap is applied here, before the table is written.
  *
  * Rule (`Rule`): for each capped type the candidate documents are ordered by a TOTAL order and the
  * first `cap` are kept. The order is
  * {{{
  *   (score1 DESC, score2 DESC, entityId ASC, window key ASC, sub key ASC)
  * }}}
  * where the two scores come from computed rows only (Summaries.run states them per type). The last
  * three keys are unique per document, so the order has no ties and the result depends on the data
  * only: no randomness, no seed, no dependence on partitioning, input order, or run ID. Scores are
  * chosen so that the kept documents are connected, in this order (each step reads the previous
  * steps' kept sets, which are at most `cap` rows and are never collected to the driver):
  *   1. researcher-profile: whole researchers by weighted degree W summed over all windows, then
  *      publications P summed over all windows (top-degree entities first; a researcher's windows
  *      stay together, only the last researcher can be cut);
  *   2. community: communities holding the most KEPT researchers, then community size;
  *   3. paper: canonical works with the most KEPT researchers among their authors;
  *   4. topic: topics of the most KEPT papers, then topics with the most works;
  *   5. collaboration-path: found paths with the most KEPT researchers as endpoints (2, 1, 0), then
  *      the longer path.
  * With no cap on a type, its kept set is the complete set, and later steps read that.
  *
  * Reporting: for each type the counts before and after the cap are run counters
  * (`summaries.before_cap.<type>`, `summaries.after_cap.<type>`, `summaries.capped_out.<type>`) and
  * are copied into `run/run-stats.json`. Nothing is dropped silently.
  *
  * Limitations: the kept set is a function of the computed scores, so for nested inputs (a subset
  * of works inside a larger one) the selections are equal only where the extra data does not change
  * the scores or the rank order of the kept entities; the scores of a hub change as its
  * neighbourhood grows. Within one input the selection is exactly reproducible. The cap keeps
  * connected neighbourhoods of the highest-degree researchers; it is not a random sample and does
  * not represent low-degree researchers.
  */
object SemanticCap:
  val Version: String = "spark-semantic-cap-v1"

  /** Every document type `Summaries.run` writes (the legal keys of `maxSummariesPerType`). */
  val DocumentTypes: Vector[String] =
    Vector("researcher-profile", "community", "collaboration-path", "paper", "topic")

  val Rule: String =
    "per document type, keep the first N documents of a total order (score1 desc, score2 desc, " +
      "entityId, window key, sub key); scores come from computed rows. researcher-profile: sum of " +
      "weighted degree over windows, then sum of publications; community: kept researchers it " +
      "holds, then size; paper: kept researchers among its authors; topic: kept papers it " +
      "labels, then works; collaboration-path: kept researchers among its endpoints, then " +
      "length. No randomness."

  /** Kept keys of one type and the counts. `rows` has `entityId`, `capGk`, `capSub`, `capRank`
    * (1-based position in the order); at most `cap` rows. `before` is the candidate count.
    */
  final case class Selection(rows: DataFrame, before: Long, after: Long):
    def cappedOut: Long = before - after

  /** Candidate frame columns for [[select]]. */
  val KeyColumns: Vector[String] = Vector("entityId", "gk", "sub", "s1", "s2")

  private def order: Seq[Column] =
    Seq(
      col("s1").desc,
      col("s2").desc,
      col("entityId").asc,
      col("capGk").asc,
      col("capSub").asc
    )

  /** Keeps the first `cap` of `keys` in the total order above.
    *
    * @param keys
    *   one row per candidate document: `entityId` (string), `gk` (window key, nullable: paper and
    *   topic), `sub` (string, "" unless one entity has several documents in a window, as a path
    *   found by several queries), `s1` and `s2` (long scores, larger is earlier). The rows
    *   (entityId, gk, sub) must be unique.
    */
  def select(ctx: RunContext, keys: DataFrame, cap: Int): Selection =
    require(cap >= 1, s"cap must be >= 1, got $cap")
    val prepared = keys.select(
      col("entityId"),
      coalesce(col("gk"), lit("")).as("capGk"),
      col("sub").as("capSub"),
      col("s1").cast("long").as("s1"),
      col("s2").cast("long").as("s2")
    ).transform(ctx.cut)
    val before = prepared.count()
    // orderBy + limit is a distributed top-N (per-partition top-N, then a merge); the kept rows
    // are tiny, so the ranking window below runs on at most `cap` rows.
    val kept = prepared.orderBy(order*).limit(cap)
      .withColumn("capRank", row_number().over(Window.orderBy(order*)))
      .select("entityId", "capGk", "capSub", "capRank")
      .transform(ctx.cut)
    Selection(kept, before, kept.count())

  /** The documents of `docs` whose key is in `sel`. `docs` needs `entityId` and `gk`; `sub` is the
    * sub key of each document (`lit("")` for every type but collaboration-path).
    */
  def restrict(docs: DataFrame, sel: Selection, sub: Column): DataFrame =
    docs
      .withColumn("capGk", coalesce(col("gk"), lit("")))
      .withColumn("capSub", sub)
      .join(
        sel.rows.select("entityId", "capGk", "capSub"),
        Seq("entityId", "capGk", "capSub"),
        "left_semi"
      )
      .select(docs.columns.toIndexedSeq.map(c => col(s"`$c`"))*)

  /** Per-researcher score over every window of `metrics` (columns `researcherId`, `weightedDegree`,
    * `publicationCount`): `s1` = round(sum of W), `s2` = sum of P. The one researcher order of the
    * module: used by the profile cap and by the known-neighbour selection.
    */
  def researcherScores(metrics: DataFrame): DataFrame =
    metrics.groupBy("researcherId").agg(
      // W is an integer-valued double (a Long weight cast to double), so casting each value to
      // long first makes the sum exact integer arithmetic: order-independent, no rounding.
      sum(col("weightedDegree").cast("long")).as("s1"),
      sum("publicationCount").cast("long").as("s2")
    )
