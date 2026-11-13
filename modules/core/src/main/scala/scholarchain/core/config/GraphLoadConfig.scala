package scholarchain.core.config

/** The Phase 15 graph-load tuning keys (storage S1): names, environment variables, bounds, and the
  * closed word sets. Defaults are in `reference-v1.yaml` (safe operational limits, not thresholds
  * of meaning). `config_version` stays 1: the keys are additive and optional (see ConfigContract).
  *
  * The Neptune bulk loader's own limits are not restated here: the bounds below are ScholarChain's
  * contract ceilings on the configuration itself. The storage module re-validates the same bounds
  * (it also accepts command-line overrides), so the two must stay equal; a cross-module test may
  * pin that.
  */
object GraphLoadContract:
  val RecordsPerJob = "storage.graph_load_records_per_job"
  val RowsPerFile = "storage.graph_load_rows_per_file"
  val Parallelism = "storage.graph_load_parallelism"
  val JobTimeoutBaseSeconds = "storage.graph_load_job_timeout_base_seconds"
  val JobTimeoutSecondsPerThousandRecords =
    "storage.graph_load_job_timeout_seconds_per_thousand_records"
  val PollIntervalMillis = "storage.graph_load_poll_interval_millis"
  val Inventory = "storage.graph_load_inventory"
  val VerifyBatches = "storage.graph_load_verify_batches"
  val Scope = "storage.graph_load_scope"
  val ReducedWindow = "storage.graph_load_reduced_window"
  val InMemoryRowLimit = "storage.graph_load_inmemory_row_limit"

  /** Inclusive integer bounds: key, minimum, maximum. */
  val IntBounds: Vector[(String, Int, Int)] = Vector(
    (RecordsPerJob, 1000, 1000000),
    (RowsPerFile, 1000, 1000000),
    (JobTimeoutBaseSeconds, 60, 7200),
    (JobTimeoutSecondsPerThousandRecords, 0, 600),
    (PollIntervalMillis, 1000, 60000),
    (InMemoryRowLimit, 0, 100000000)
  )

  /** Closed word sets (exact, case-sensitive). */
  val ParallelismWords: Vector[String] = Vector("LOW", "MEDIUM", "HIGH")
  val InventoryWords: Vector[String] = Vector("auto", "full", "lazy")
  val ScopeWords: Vector[String] = Vector("full", "reduced")
  val BoolWords: Vector[String] = Vector("true", "false")

  /** The pattern of `storage.graph_load_reduced_window`; the years are also ordered by the reader.
    */
  val WindowPattern: String = "^([0-9]{4})-([0-9]{4})$"

  private def envOf(key: String): String = "SCHOLARCHAIN_" + key.toUpperCase.replace('.', '_')

  /** (name, environment variable, description) in declaration order. ConfigContract turns these
    * into optional `Key`s appended after every earlier key. Kept as tuples so this object does not
    * depend on ConfigContract (no initialization cycle).
    */
  val specs: Vector[(String, String, String)] = Vector(
    (
      RecordsPerJob,
      envOf(RecordsPerJob),
      "records per Neptune bulk-load job, in [1000, 1000000]; default 100000"
    ),
    (
      RowsPerFile,
      envOf(RowsPerFile),
      "rows per staged CSV file, in [1000, 1000000]; default 100000"
    ),
    (
      Parallelism,
      envOf(Parallelism),
      "bulk-loader parallelism, LOW, MEDIUM or HIGH; default MEDIUM"
    ),
    (
      JobTimeoutBaseSeconds,
      envOf(JobTimeoutBaseSeconds),
      "fixed part of a job's wait bound, seconds, in [60, 7200]; default 600"
    ),
    (
      JobTimeoutSecondsPerThousandRecords,
      envOf(JobTimeoutSecondsPerThousandRecords),
      "added wait seconds per 1000 records of a job, in [0, 600]; default 6"
    ),
    (
      PollIntervalMillis,
      envOf(PollIntervalMillis),
      "bulk-load status poll interval, ms, in [1000, 60000]; default 5000"
    ),
    (Inventory, envOf(Inventory), "graph inventory mode, auto, full or lazy; default auto"),
    (
      VerifyBatches,
      envOf(VerifyBatches),
      "verify each batch by ID lookups, true or false; default true"
    ),
    (Scope, envOf(Scope), "load scope, full or reduced; default full"),
    (
      ReducedWindow,
      envOf(ReducedWindow),
      "YYYY-YYYY window written by a reduced load; only with scope=reduced; unset = latest window"
    ),
    (
      InMemoryRowLimit,
      envOf(InMemoryRowLimit),
      "runs with more rows are read as a stream, in [0, 100000000]; default 200000"
    )
  )

  val AllKeys: Vector[String] = specs.map(_._1)

/** Typed graph-load tuning as the configuration holds it. `parallelism`, `inventory` and `scope`
  * are the exact wire words (core cannot see storage's enums). `reducedWindow` is `None` when
  * unset, which a reduced load reads as "the latest window".
  */
final case class GraphLoadSettings(
    recordsPerJob: Int,
    rowsPerFile: Int,
    parallelism: String,
    jobTimeoutBaseSeconds: Int,
    jobTimeoutSecondsPerThousandRecords: Int,
    pollIntervalMillis: Long,
    inventory: String,
    verifyBatches: Boolean,
    scope: String,
    reducedWindow: Option[String],
    inMemoryRowLimit: Long
)

object GraphLoadConfig:
  import GraphLoadContract.*

  private def env(key: String): String = ConfigContract.byName(key).envVar

  /** Reads and validates every `storage.graph_load_*` key. All errors are collected; each names its
    * key and environment variable and never echoes the rejected value. Every key has a reference
    * default, so an unset key is an error only when a deployment replaced it with an empty value
    * (reduced_window excepted: unset is valid).
    */
  def read(v: ConfigValues): Either[Vector[ConfigError], GraphLoadSettings] =
    val r = SectionReader(v)
    val ints = IntBounds.map((k, lo, hi) => k -> r.rangedInt(k, lo, hi)).toMap

    def word(key: String, allowed: Vector[String]): String =
      val s = r.str(key)
      r.check(
        s.isEmpty || allowed.contains(s),
        key,
        s"must be exactly one of ${allowed.mkString(", ")} (env ${env(key)})"
      )
      if allowed.contains(s) then s else ""

    val parallelism = word(Parallelism, ParallelismWords)
    val inventory = word(Inventory, InventoryWords)
    val verify = word(VerifyBatches, BoolWords)
    val scope = word(Scope, ScopeWords)

    val window = r.optStr(ReducedWindow)
    window.foreach { w =>
      val m = WindowPattern.r.findFirstMatchIn(w)
      r.check(
        m.isDefined,
        ReducedWindow,
        s"must be YYYY-YYYY written with ASCII digits (env ${env(ReducedWindow)})"
      )
      m.foreach { g =>
        r.check(
          g.group(1).toInt <= g.group(2).toInt,
          ReducedWindow,
          s"start year exceeds end year (env ${env(ReducedWindow)})"
        )
      }
      // only judged when the scope itself is valid; an invalid scope already has its own error
      r.check(
        scope.isEmpty || scope == "reduced",
        ReducedWindow,
        s"is only allowed with $Scope=reduced (env ${env(ReducedWindow)})"
      )
    }

    r.result(
      GraphLoadSettings(
        recordsPerJob = ints(RecordsPerJob),
        rowsPerFile = ints(RowsPerFile),
        parallelism = parallelism,
        jobTimeoutBaseSeconds = ints(JobTimeoutBaseSeconds),
        jobTimeoutSecondsPerThousandRecords = ints(JobTimeoutSecondsPerThousandRecords),
        pollIntervalMillis = ints(PollIntervalMillis).toLong,
        inventory = inventory,
        verifyBatches = verify == "true",
        scope = scope,
        reducedWindow = window,
        inMemoryRowLimit = ints(InMemoryRowLimit).toLong
      )
    )
