package scholarchain.storage.neptune

import scala.collection.mutable.ArrayBuffer

/** The bulk loader's `parallelism` request value. `OVERSUBSCRIBE` is deliberately not offered: the
  * Neptune reference says it takes all resources of the instance and, like `HIGH`, can end in
  * `LOAD_DATA_DEADLOCK` for openCypher data
  * (https://docs.aws.amazon.com/neptune/latest/userguide/load-api-reference-load.html). `HIGH` is
  * accepted for a person who has measured it; the default is `MEDIUM`.
  */
enum LoaderParallelism(val wire: String):
  case Low extends LoaderParallelism("LOW")
  case Medium extends LoaderParallelism("MEDIUM")
  case High extends LoaderParallelism("HIGH")

object LoaderParallelism:
  def parse(s: String): Option[LoaderParallelism] = values.find(_.wire == s)

/** How the loader learns what the graph already holds. */
enum InventoryMode(val wire: String):
  /** Read the whole inventory first (needs a graph small enough for `maxInventoryRows`; also gives
    * a deletion plan). Refused when the graph is larger.
    */
  case Full extends InventoryMode("full")

  /** Never read the whole inventory. The loader streams the run and the target's `upsert` compares
    * each batch with the graph by bounded ID lookups (no deletion plan).
    */
  case Lazy extends InventoryMode("lazy")

  /** Try [[Full]]; when the graph is over the inventory bound, continue as [[Lazy]]. */
  case Auto extends InventoryMode("auto")

object InventoryMode:
  def parse(s: String): Option[InventoryMode] = values.find(_.wire == s)

enum LoadScopeMode(val wire: String):
  case Full extends LoadScopeMode("full")
  case Reduced extends LoadScopeMode("reduced")

/** What part of the run is written to the graph (Phase 15 decision 8).
  *
  * FULL writes every loaded table row. REDUCED writes: the COAUTHORED_WITH edges and per-window
  * researcher metrics of ONE window (`reducedWindow`, or the latest window of the run when absent);
  * no AuthorMention node whose provenance source dataset is not `dblp`; and no RESOLVES_TO edge
  * that starts at such a mention. The run is still read and validated in full, and the load report
  * says which scope was written, so the reduction is visible in evidence.
  */
final case class LoadScope(mode: LoadScopeMode, reducedWindow: Option[String]):
  def isReduced: Boolean = mode == LoadScopeMode.Reduced
  def describe: String = mode match
    case LoadScopeMode.Full => "full"
    case LoadScopeMode.Reduced => s"reduced(window=${reducedWindow.getOrElse("latest")})"

object LoadScope:
  val Full: LoadScope = LoadScope(LoadScopeMode.Full, None)
  val MentionSourceKept: String = "dblp"

/** Every tuning knob of the Neptune graph load, with the documented limits it is checked against.
  *
  * Defaults and why:
  *   - `recordsPerJob` 100000: Neptune documents no record or file-size limit for the bulk loader.
  *     What it documents is job bookkeeping: at most 64 queued jobs and the last 1,024 jobs kept
  *     (https://docs.aws.amazon.com/neptune/latest/userguide/limits.html). 100,000 gives about 45
  *     jobs for 4.5M records, so the fixed per-job cost (staging, start, poll granularity) is under
  *     1% of a job; a failed job replays at most 100,000 idempotent records; and a batch staged in
  *     memory stays near 100 to 200 MB. 250,000 doubles the transient memory for little gain.
  *     `MaxRecordsPerJob` is ScholarChain's own ceiling, not a Neptune limit.
  *   - `rowsPerFile` 100000: the loader splits large CSV files itself and warns that very many tiny
  *     files slow it
  *     (https://docs.aws.amazon.com/neptune/latest/userguide/bulk-load-optimize.html), so one file
  *     per label per job is the aim.
  *   - `parallelism` MEDIUM: HIGH (the AWS default) can deadlock on openCypher data.
  *   - timeout: `jobTimeoutBaseSeconds` + `jobTimeoutSecondsPerThousandRecords` per 1,000 records
  *     of the job. Defaults 600 s and 6 s: 20 minutes for 100,000 records. UNVERIFIED against a
  *     live cluster; the S1 canary measures the real rate.
  *   - `inventory` auto, `verifyBatches` true: the safe settings (see [[InventoryMode]]). Setting
  *     `verifyBatches` false removes the per-batch ID lookups, which is only safe on a graph this
  *     run is loading for the first time; the bulk loader merges rows by ID, so a replay still does
  *     not duplicate a node or a relationship.
  *   - `inMemoryRowLimit` 200000: a run with more rows than this is read and checked as a stream.
  */
final case class GraphLoadTuning(
    recordsPerJob: Int,
    rowsPerFile: Int,
    parallelism: LoaderParallelism,
    jobTimeoutBaseSeconds: Int,
    jobTimeoutSecondsPerThousandRecords: Int,
    pollIntervalMillis: Long,
    inventory: InventoryMode,
    verifyBatches: Boolean,
    scope: LoadScope,
    inMemoryRowLimit: Long
):
  /** The wait bound for one bulk-load job of `records` records, in seconds. */
  def jobTimeoutSeconds(records: Int): Long =
    jobTimeoutBaseSeconds.toLong +
      ((records.toLong + 999L) / 1000L) * jobTimeoutSecondsPerThousandRecords.toLong

  /** Status reads that cover [[jobTimeoutSeconds]] at the poll interval. */
  def maxPollsFor(records: Int): Int =
    val polls = (jobTimeoutSeconds(records) * 1000L + pollIntervalMillis - 1L) / pollIntervalMillis
    math.max(1L, math.min(polls, 100000L)).toInt

  /** The most jobs a run of `totalRecords` records needs. */
  def jobsFor(totalRecords: Long): Long = (totalRecords + recordsPerJob - 1L) / recordsPerJob

object GraphLoadTuning:
  import GraphLoadKeys.*

  val MinRecordsPerJob: Int = 1000
  val MaxRecordsPerJob: Int = 1000000
  val MinRowsPerFile: Int = 1000
  val MaxRowsPerFile: Int = 1000000

  /** Neptune keeps the status of only the last 1,024 bulk-load jobs. */
  val NeptuneTrackedJobs: Int = 1024

  val Default: GraphLoadTuning = GraphLoadTuning(
    recordsPerJob = 100000,
    rowsPerFile = 100000,
    parallelism = LoaderParallelism.Medium,
    jobTimeoutBaseSeconds = 600,
    jobTimeoutSecondsPerThousandRecords = 6,
    pollIntervalMillis = 5000L,
    inventory = InventoryMode.Auto,
    verifyBatches = true,
    scope = LoadScope.Full,
    inMemoryRowLimit = 200000L
  )

  private val Window = "^[0-9]{4}-[0-9]{4}$".r

  /** Problems of a tuning value, each naming its key; empty when valid. */
  def problems(t: GraphLoadTuning): Vector[String] =
    def range(key: String, v: Long, lo: Long, hi: Long) =
      Option.when(v < lo || v > hi)(s"$key must be in [$lo, $hi], got $v")
    Vector(
      range(RecordsPerJob, t.recordsPerJob.toLong, MinRecordsPerJob, MaxRecordsPerJob),
      range(RowsPerFile, t.rowsPerFile.toLong, MinRowsPerFile, MaxRowsPerFile),
      range(JobTimeoutBase, t.jobTimeoutBaseSeconds.toLong, 60, 7200),
      range(JobTimeoutPerThousand, t.jobTimeoutSecondsPerThousandRecords.toLong, 0, 600),
      range(PollInterval, t.pollIntervalMillis, 1000, 60000),
      range(InMemoryRowLimit, t.inMemoryRowLimit, 0, 100000000L),
      Option.when(t.scope.reducedWindow.exists(w => !Window.matches(w)))(
        s"$ReducedWindow must look like 2010-2014"
      ),
      Option.when(!t.scope.isReduced && t.scope.reducedWindow.isDefined)(
        s"$ReducedWindow is only valid with $Scope=reduced"
      )
    ).flatten

  /** Run-size check: Neptune tracks only the last 1,024 bulk-load jobs, so a plan that needs more
    * jobs than that is refused before anything is written.
    */
  def runProblems(t: GraphLoadTuning, totalRecords: Long): Vector[String] =
    val jobs = t.jobsFor(totalRecords)
    if jobs > NeptuneTrackedJobs then
      Vector(
        s"$RecordsPerJob ${t.recordsPerJob} would need $jobs bulk-load jobs for $totalRecords " +
          s"records; Neptune keeps the status of only the last $NeptuneTrackedJobs jobs"
      )
    else Vector.empty

  /** Resolves the tuning from a lookup (an override map first, then core configuration), with the
    * defaults for an absent key. Every problem is reported with its key; a value is never repeated
    * except the number or word that was rejected (no secret can be here).
    */
  def resolve(lookup: String => Option[String]): Either[Vector[String], GraphLoadTuning] =
    val errs = ArrayBuffer.empty[String]
    def int(key: String, d: Int): Int =
      lookup(key) match
        case None => d
        case Some(s) =>
          s.trim.toIntOption.getOrElse { errs += s"$key must be a whole number"; d }
    def long(key: String, d: Long): Long =
      lookup(key) match
        case None => d
        case Some(s) =>
          s.trim.toLongOption.getOrElse { errs += s"$key must be a whole number"; d }
    def bool(key: String, d: Boolean): Boolean =
      lookup(key).map(_.trim) match
        case None => d
        case Some("true") => true
        case Some("false") => false
        case Some(_) => errs += s"$key must be true or false"; d
    def word[A](key: String, d: A, parse: String => Option[A], allowed: String): A =
      lookup(key) match
        case None => d
        case Some(s) => parse(s.trim).getOrElse { errs += s"$key must be one of $allowed"; d }
    val d = Default
    val mode = word(
      Scope,
      LoadScopeMode.Full,
      s => LoadScopeMode.values.find(_.wire == s),
      "full, reduced"
    )
    val tuning = GraphLoadTuning(
      recordsPerJob = int(RecordsPerJob, d.recordsPerJob),
      rowsPerFile = int(RowsPerFile, d.rowsPerFile),
      parallelism =
        word(Parallelism, d.parallelism, LoaderParallelism.parse, "LOW, MEDIUM, HIGH"),
      jobTimeoutBaseSeconds = int(JobTimeoutBase, d.jobTimeoutBaseSeconds),
      jobTimeoutSecondsPerThousandRecords =
        int(JobTimeoutPerThousand, d.jobTimeoutSecondsPerThousandRecords),
      pollIntervalMillis = long(PollInterval, d.pollIntervalMillis),
      inventory = word(Inventory, d.inventory, InventoryMode.parse, "auto, full, lazy"),
      verifyBatches = bool(VerifyBatches, d.verifyBatches),
      scope = LoadScope(mode, lookup(ReducedWindow).map(_.trim).filter(_.nonEmpty)),
      inMemoryRowLimit = long(InMemoryRowLimit, d.inMemoryRowLimit)
    )
    val all = errs.toVector ++ (if errs.isEmpty then problems(tuning) else Vector.empty)
    if all.isEmpty then Right(tuning) else Left(all.distinct)

/** The configuration keys of [[GraphLoadTuning]]. They are in the core configuration contract
  * (`GraphLoadConfig` and `Phase15Keys` in core, owned by domain-engineer); the loader reads them
  * through `ConfigValues.get`, and its command-line flags override them. The environment variable
  * of each is the key upper-cased with dots replaced by underscores and the prefix `SCHOLARCHAIN_`.
  */
object GraphLoadKeys:
  val RecordsPerJob = "storage.graph_load_records_per_job"
  val RowsPerFile = "storage.graph_load_rows_per_file"
  val Parallelism = "storage.graph_load_parallelism"
  val JobTimeoutBase = "storage.graph_load_job_timeout_base_seconds"
  val JobTimeoutPerThousand = "storage.graph_load_job_timeout_seconds_per_thousand_records"
  val PollInterval = "storage.graph_load_poll_interval_millis"
  val Inventory = "storage.graph_load_inventory"
  val VerifyBatches = "storage.graph_load_verify_batches"
  val Scope = "storage.graph_load_scope"
  val ReducedWindow = "storage.graph_load_reduced_window"
  val InMemoryRowLimit = "storage.graph_load_inmemory_row_limit"

  /** Loader command-line flag to key. */
  val Flags: Map[String, String] = Map(
    "--records-per-job" -> RecordsPerJob,
    "--rows-per-file" -> RowsPerFile,
    "--loader-parallelism" -> Parallelism,
    "--inventory" -> Inventory,
    "--verify-batches" -> VerifyBatches,
    "--load-scope" -> Scope,
    "--reduced-window" -> ReducedWindow
  )

  val All: Vector[String] = Vector(
    RecordsPerJob,
    RowsPerFile,
    Parallelism,
    JobTimeoutBase,
    JobTimeoutPerThousand,
    PollInterval,
    Inventory,
    VerifyBatches,
    Scope,
    ReducedWindow,
    InMemoryRowLimit
  )
