package scholarchain.spark.pipeline

import scala.collection.mutable

import org.apache.spark.SparkContext
import org.apache.spark.scheduler.{SparkListener, SparkListenerStageCompleted}
import org.apache.spark.sql.{Column, DataFrame, Row, SparkSession}
import org.apache.spark.sql.functions.*

import scholarchain.spark.config.EffectiveConfig
import scholarchain.spark.graph.{Checkpointer, IterationStats}
import scholarchain.spark.io.Schemas

/** Driver-side state of one run: configuration, run identity, counters, invariant failures,
  * rejected records, iteration statistics, and diagnostic plans. Counters hold the results of
  * `count()` actions and small aggregates only; no graph data is held here.
  */
final class RunContext(
    val spark: SparkSession,
    val cfg: EffectiveConfig,
    val runId: String,
    val outputDir: String,
    val checkpointRoot: String,
    val summarySourceVersion: String
):
  /** Wall-clock start of the stages (run-stats elapsed time; never part of any result row). */
  val startedAtMillis: Long = System.currentTimeMillis()
  val snapshot: String = cfg.job.snapshot
  val graphPolicy: String = cfg.graph.policyVersion
  val identityPolicy: String = cfg.graph.identityPolicyVersion
  val ckpt: Checkpointer = Checkpointer(cfg.job.checkpointInterval)

  val counters: mutable.LinkedHashMap[String, Long] = mutable.LinkedHashMap.empty
  val invariants: mutable.LinkedHashMap[String, Long] = mutable.LinkedHashMap.empty
  val iterations: mutable.ArrayBuffer[IterationStats] = mutable.ArrayBuffer.empty
  val plans: mutable.LinkedHashMap[String, String] = mutable.LinkedHashMap.empty
  val partitions: mutable.LinkedHashMap[String, Int] = mutable.LinkedHashMap.empty
  val facts: mutable.LinkedHashMap[String, ujson.Value] = mutable.LinkedHashMap.empty
  private val rejectParts = mutable.ArrayBuffer.empty[DataFrame]

  /** Stage boundary: materializes `df` as a reliable checkpoint and returns a DataFrame whose plan
    * is a single leaf. Every stage output goes through here, so logical plans stay small however
    * many stages reuse it (a persisted DataFrame keeps its full lineage, and plans that reuse
    * subtrees grow very large when Spark analyzes or prints them).
    *
    * Why reliable and not `localCheckpoint` (review m3, justified): (1) plan size needs a cut at
    * each of these boundaries, and both kinds cut equally; (2) a local checkpoint lives only in
    * executor storage, so losing one executor (spot interruption, decommissioning, dynamic
    * allocation) makes every later stage fail with no way to recompute, whereas a reliable
    * checkpoint survives it. The cost is extra writes to the checkpoint directory, which is
    * run-scoped (`checkpointRoot` = `<checkpointDir>/run=<runId>`), recorded in run metrics, and
    * deleted when the run is COMPLETE. Use HDFS (cluster-local) for `checkpointDir` on EMR.
    */
  def cut(df: DataFrame): DataFrame =
    scholarchain.spark.graph.Checkpointer.resetEstimate(df.checkpoint(true))

  def count(name: String, n: Long): Long =
    counters(name) = counters.getOrElse(name, 0L) + n
    n

  /** Records an invariant check. A value > 0 is a failure; the run reports it and exits non-zero.
    */
  def invariant(name: String, failures: Long): Unit =
    invariants(name) = invariants.getOrElse(name, 0L) + failures

  def invariantFailures: Long = invariants.values.sum

  /** Adds rejected records (Schemas.Reject columns). */
  def reject(df: DataFrame): Unit =
    rejectParts += df.select(Schemas.Reject.fieldNames.toIndexedSeq.map(col)*)

  /** Rejects as one DataFrame with run provenance (`runId` and `snapshot` columns, kept for
    * readers, and the provenance struct every exported table carries).
    */
  def rejects: DataFrame =
    val empty = spark.createDataFrame(
      spark.sparkContext.emptyRDD[Row],
      Schemas.Reject
    )
    rejectParts.foldLeft(empty)(_.unionByName(_))
      .withColumn("runId", lit(runId))
      .withColumn("snapshot", lit(snapshot))
      .withColumn(
        "provenance",
        provenance(
          coalesce(col("recordKey"), col("source"), col("recordKind")),
          "spark-reject-v1",
          Some(graphPolicy)
        )
      )

  /** Rejected records built from rows of `df`. */
  def rejectRows(
      df: DataFrame,
      stage: String,
      reason: String,
      kind: String,
      key: Column,
      detail: Column
  ): Long =
    val r = df.select(
      lit(stage).as("stage"),
      lit(reason).as("reason"),
      lit(kind).as("recordKind"),
      key.cast("string").as("recordKey"),
      detail.cast("string").as("detail"),
      lit(null).cast("string").as("source")
    ).transform(cut)
    val n = r.count()
    count(s"rejected.$stage.$reason", n)
    if n > 0 then reject(r)
    n

  /** Provenance of a derived row: source dataset `scholarchain`, the primary input's stable ID,
    * this run's snapshot label and run ID, the record's schema version, and the policy version.
    */
  def provenance(sourceRecordId: Column, schemaVersion: String, policy: Option[String]): Column =
    struct(
      lit("scholarchain").as("sourceDataset"),
      sourceRecordId.cast("string").as("sourceRecordId"),
      lit(snapshot).as("snapshot"),
      lit(runId).as("runId"),
      lit(schemaVersion).as("schemaVersion"),
      policy.fold(lit(null).cast("string"))(lit(_)).as("policyVersion"),
      lit(null).cast("string").as("promptVersion"),
      lit(null).cast("string").as("modelVersion"),
      lit(null).cast("string").as("contentHash")
    )

  /** Keeps the physical plan and partition count of a key DataFrame for the run record. */
  def explain(name: String, df: DataFrame): Unit =
    plans(name) = df.queryExecution.executedPlan.toString
    partitions(name) = df.rdd.getNumPartitions

/** Collects per-stage task and shuffle metrics from the scheduler (driver-side listener). One
  * listener belongs to one run: `attach` registers it and `detach` removes it (SparkAnalytics.run
  * detaches in `finally`, review m2). `run-metrics.json` holds the totals over every stage and the
  * `StageListLimit` stages with the most shuffle bytes (review n6), never an unbounded list.
  */
final class StageMetricsListener extends SparkListener:
  import StageMetricsListener.StageRow

  private val rows = mutable.ArrayBuffer.empty[StageRow]

  override def onStageCompleted(e: SparkListenerStageCompleted): Unit =
    val i = e.stageInfo
    val m = i.taskMetrics
    record(StageRow(
      i.stageId,
      i.name,
      i.numTasks,
      if m == null then 0L else m.shuffleReadMetrics.totalBytesRead,
      if m == null then 0L else m.shuffleWriteMetrics.bytesWritten,
      if m == null then 0L else m.shuffleReadMetrics.recordsRead,
      if m == null then 0L else m.shuffleWriteMetrics.recordsWritten,
      if m == null then 0L else m.inputMetrics.recordsRead,
      if m == null then 0L else m.outputMetrics.recordsWritten,
      (for s <- i.submissionTime; c <- i.completionTime yield math.max(0L, c - s)).getOrElse(0L)
    ))

  /** Adds one completed stage (the scheduler callback above; tests call it directly). */
  def record(r: StageRow): Unit = synchronized { rows += r }

  def snapshot(): Vector[StageRow] = synchronized(rows.toVector.sortBy(_.stageId))

  /** Registers this listener on `sc` (counted in StageMetricsListener.attached). */
  def attach(sc: SparkContext): Unit =
    sc.addSparkListener(this)
    StageMetricsListener.live.incrementAndGet()

  /** Removes this listener from `sc`; later stages are no longer recorded. */
  def detach(sc: SparkContext): Unit =
    sc.removeSparkListener(this)
    StageMetricsListener.live.decrementAndGet()

  /** Stage durations (Phase 15, M1): the sum of stage wall-clock times (stages can overlap, so the
    * sum can exceed the run's elapsed time), and the `limit` longest stages (ties by stage ID),
    * listed in stage order. Written to `run/run-stats.json` only, never to `run-metrics.json`.
    */
  def durationJson(limit: Int = StageMetricsListener.StageListLimit): ujson.Value =
    val s = snapshot()
    val longest = s.sortBy(r => (-r.durationMs, r.stageId)).take(limit).sortBy(_.stageId)
    ujson.Obj(
      "stages" -> s.size,
      "sumStageDurationMs" -> ujson.Num(s.map(_.durationMs).sum.toDouble),
      "stageListLimit" -> limit,
      "stageListOrder" -> "longest stages by duration, listed by stage ID",
      "stageList" -> ujson.Arr.from(longest.map(r =>
        ujson.Obj(
          "stageId" -> r.stageId,
          "name" -> r.name,
          "tasks" -> r.tasks,
          "durationMs" -> ujson.Num(r.durationMs.toDouble),
          "shuffleReadBytes" -> ujson.Num(r.shuffleReadBytes.toDouble),
          "shuffleWriteBytes" -> ujson.Num(r.shuffleWriteBytes.toDouble)
        )
      ))
    )

  /** Totals over every stage, plus the `limit` stages with the most shuffle bytes (read + write;
    * ties by stage ID), listed in stage order. `stagesListed` and `stagesOmitted` say how many.
    */
  def toJson(limit: Int = StageMetricsListener.StageListLimit): ujson.Value =
    val s = snapshot()
    val listed = s.sortBy(r => (-(r.shuffleReadBytes + r.shuffleWriteBytes), r.stageId))
      .take(limit).sortBy(_.stageId)
    ujson.Obj(
      "stages" -> s.size,
      "tasks" -> ujson.Num((s.map(_.tasks.toLong).sum).toDouble),
      "shuffleReadBytes" -> ujson.Num((s.map(_.shuffleReadBytes).sum).toDouble),
      "shuffleWriteBytes" -> ujson.Num((s.map(_.shuffleWriteBytes).sum).toDouble),
      "shuffleRecordsRead" -> ujson.Num((s.map(_.shuffleRecordsRead).sum).toDouble),
      "shuffleRecordsWritten" -> ujson.Num((s.map(_.shuffleRecordsWritten).sum).toDouble),
      "stageListLimit" -> limit,
      "stageListOrder" -> "largest shuffle bytes (read + write), listed by stage ID",
      "stagesListed" -> listed.size,
      "stagesOmitted" -> (s.size - listed.size),
      "stageList" -> ujson.Arr.from(listed.map(r =>
        ujson.Obj(
          "stageId" -> r.stageId,
          "name" -> r.name,
          "tasks" -> r.tasks,
          "shuffleReadBytes" -> ujson.Num(r.shuffleReadBytes.toDouble),
          "shuffleWriteBytes" -> ujson.Num(r.shuffleWriteBytes.toDouble),
          "shuffleRecordsRead" -> ujson.Num(r.shuffleRecordsRead.toDouble),
          "shuffleRecordsWritten" -> ujson.Num(r.shuffleRecordsWritten.toDouble),
          "inputRecords" -> ujson.Num(r.inputRecords.toDouble),
          "outputRecords" -> ujson.Num(r.outputRecords.toDouble)
        )
      ))
    )

object StageMetricsListener:
  /** Most stages listed individually in run metrics (the totals always cover every stage). */
  val StageListLimit: Int = 100

  final case class StageRow(
      stageId: Int,
      name: String,
      tasks: Int,
      shuffleReadBytes: Long,
      shuffleWriteBytes: Long,
      shuffleRecordsRead: Long,
      shuffleRecordsWritten: Long,
      inputRecords: Long,
      outputRecords: Long,
      durationMs: Long = 0L
  )

  private val live = new java.util.concurrent.atomic.AtomicInteger(0)

  /** Listeners attached and not yet detached in this JVM (0 between runs). */
  def attached: Int = live.get()
