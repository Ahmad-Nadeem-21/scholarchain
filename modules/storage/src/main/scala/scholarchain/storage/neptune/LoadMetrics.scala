package scholarchain.storage.neptune

import scala.collection.mutable.ArrayBuffer

/** What one Neptune bulk-load job did, as the adapter saw it (Phase 15 experiment A evidence).
  *
  * @param batchId
  *   the content-addressed name of the staged batch (also its S3 sub-prefix)
  * @param loadId
  *   the loader job ID Neptune returned; empty when the job was never started
  * @param nodes
  *   records of the job per node label
  * @param edges
  *   records of the job per relationship type
  * @param polls
  *   status reads made
  * @param durationMillis
  *   from the first staged file to the job's end (or to the failure)
  * @param outcome
  *   `completed`, or `failed: <reason class>`
  */
final case class LoadJobStat(
    batchId: String,
    loadId: String,
    nodes: Map[String, Int],
    edges: Map[String, Int],
    polls: Int,
    durationMillis: Long,
    outcome: String
):
  def records: Int = nodes.values.sum + edges.values.sum
  def succeeded: Boolean = outcome == LoadJobStat.Completed

object LoadJobStat:
  val Completed = "completed"

/** Receives a [[LoadJobStat]] when a bulk-load job ends, successfully or not. Must not throw. */
trait LoadJobObserver:
  def jobFinished(stat: LoadJobStat): Unit

object LoadJobObserver:
  val None: LoadJobObserver = _ => ()

/** Collects job statistics from a graph target. Thread safe. */
final class GraphLoadMetrics extends LoadJobObserver:
  private val lock = new Object
  private val buf = ArrayBuffer.empty[LoadJobStat]

  def jobFinished(stat: LoadJobStat): Unit = lock.synchronized { buf += stat }
  def jobs: Vector[LoadJobStat] = lock.synchronized(buf.toVector)

  /** Job statistics as JSON (no secret, no record content). */
  def jobsJson: ujson.Value =
    val js = jobs
    val durations = js.map(_.durationMillis)
    ujson.Obj(
      "jobCount" -> js.size,
      "failedJobs" -> js.count(!_.succeeded),
      "jobRecordsTotal" -> js.map(_.records.toLong).sum.toDouble,
      "jobMillisTotal" -> durations.sum.toDouble,
      "jobMillisMin" -> durations.minOption.getOrElse(0L).toDouble,
      "jobMillisMax" -> durations.maxOption.getOrElse(0L).toDouble,
      "jobs" -> ujson.Arr.from(js.map(j =>
        ujson.Obj(
          "batchId" -> j.batchId,
          "loadId" -> j.loadId,
          "records" -> j.records,
          "polls" -> j.polls,
          "durationMillis" -> j.durationMillis.toDouble,
          "outcome" -> j.outcome
        )
      ))
    )

/** How the run was read: whole in memory (small runs) or as a stream (large runs). */
enum LoadMode(val wire: String):
  case InMemory extends LoadMode("in-memory")
  case Streamed extends LoadMode("streamed")

/** Records of one node label or relationship type: in the run, sent to the graph target, and left
  * out by the load scope.
  */
final case class LabelCount(
    kind: String,
    label: String,
    inRun: Long,
    sent: Long,
    skippedByScope: Long
)

/** The structured load record for experiment A (labelled with the run ID): what was read, what was
  * sent per label, what the bulk loader did per job, how long each phase took, and how often a
  * transient fault was retried. No record content, secret or configuration value.
  */
final case class LoadMetrics(
    runId: String,
    mode: LoadMode,
    scope: LoadScope,
    recordsPerJob: Int,
    parallelism: String,
    deletionPlanComputed: Boolean,
    tableRows: Vector[(String, Long)],
    labels: Vector[LabelCount],
    jobs: Vector[LoadJobStat],
    upsertCalls: Int,
    retries: Int,
    validateMillis: Long,
    writeMillis: Long,
    totalMillis: Long
):
  def jobCount: Int = jobs.size
  def failedJobs: Int = jobs.count(!_.succeeded)

  def toJson: ujson.Value =
    ujson.Obj(
      "event" -> "graph-load-metrics",
      "runId" -> runId,
      "mode" -> mode.wire,
      "loadScope" -> scope.describe,
      "scopeReduced" -> scope.isReduced,
      "recordsPerJob" -> recordsPerJob,
      "parallelism" -> parallelism,
      "deletionPlanComputed" -> deletionPlanComputed,
      "tableRows" -> ujson.Obj.from(tableRows.map((k, v) => k -> ujson.Num(v.toDouble))),
      "labels" -> ujson.Arr.from(labels.map(l =>
        ujson.Obj(
          "kind" -> l.kind,
          "label" -> l.label,
          "inRun" -> l.inRun.toDouble,
          "sent" -> l.sent.toDouble,
          "skippedByScope" -> l.skippedByScope.toDouble
        )
      )),
      "bulkLoadJobs" -> ujson.Obj(
        "count" -> jobCount,
        "failed" -> failedJobs,
        "durationMillisTotal" -> jobs.map(_.durationMillis).sum.toDouble,
        "durationMillisMin" -> jobs.map(_.durationMillis).minOption.getOrElse(0L).toDouble,
        "durationMillisMax" -> jobs.map(_.durationMillis).maxOption.getOrElse(0L).toDouble,
        "records" -> jobs.map(_.records.toLong).sum.toDouble,
        "perJob" -> ujson.Arr.from(jobs.map(j =>
          ujson.Obj(
            "batchId" -> j.batchId,
            "records" -> j.records,
            "durationMillis" -> j.durationMillis.toDouble,
            "polls" -> j.polls,
            "outcome" -> j.outcome
          )
        ))
      ),
      "upsertCalls" -> upsertCalls,
      "retries" -> retries,
      "validateMillis" -> validateMillis.toDouble,
      "writeMillis" -> writeMillis.toDouble,
      "totalMillis" -> totalMillis.toDouble
    )

  /** One log line: compact JSON. */
  def line: String = ujson.write(toJson)
