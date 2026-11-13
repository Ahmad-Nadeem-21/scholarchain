package scholarchain.storage.neptune

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant

import scala.util.control.NonFatal

import scholarchain.core.ids.{InputSnapshot, RunId, SnapshotLabel}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{EdgeType, NodeType, RunManifest}
import scholarchain.core.validation.Validators.given
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{
  GraphLoadFailure,
  GraphLoadLedger,
  GraphLoadRecord,
  GraphLoadSuccess,
  LedgerOutcome,
  LedgerResult,
  PointerSnapshot,
  RetryPolicy
}
import scholarchain.storage.manifest.{LoadGate, LoadManifests}
import scholarchain.storage.s3.{KeyLayout, ObjectStore, ObjectStoreRules, S3Location, StorageZone}

/** How many records of one kind a load created, replaced or left alone. */
final case class ChangeCounts(created: Int, updated: Int, unchanged: Int):
  def changed: Int = created + updated

/** What one `NeptuneRunLoader.load` did and plans.
  *
  * @param bulkPlan
  *   openCypher bulk-load files for the records written (the delta); empty when nothing changed
  * @param deletionPlan
  *   what the target holds and this run does not contain; data for a human to approve, never
  *   executed by the loader
  * @param retries
  *   transient faults that were retried (law 7)
  * @param notLoaded
  *   tables the manifest lists that this loader does not load, with the reason
  * @param pointer
  *   the current-run pointer this load made current (or found current)
  * @param previousPointer
  *   the pointer the target held when the load read it (the compare-and-set's expected value)
  * @param pointerStep
  *   `Advanced` when this load moved the pointer (any load that wrote does, to a new generation)
  *   and was told so; `AlreadyCurrent` when nothing was written and it already was this run, and
  *   also when this load did write and its pointer is stored but the acknowledgement was lost: the
  *   retry found its own pointer (generation and token) already there, or, when every attempt's
  *   acknowledgement was lost, the loader's read-back found it (D-35 m-1). Both are successes.
  */
final case class NeptuneLoadReport(
    runId: String,
    targetScope: GraphClaim,
    nodes: ChangeCounts,
    edges: ChangeCounts,
    batches: Int,
    retries: Int,
    windows: Vector[String],
    rowCounts: Vector[(String, Long)],
    notLoaded: Vector[(String, String)],
    bulkPlan: BulkLoadPlan,
    deletionPlan: GraphDeletionPlan,
    pointer: RunPointer,
    previousPointer: Option[RunPointer],
    pointerStep: PointerStep,
    ledger: LedgerOutcome = LedgerOutcome.NotConfigured,
    loadScope: LoadScope = LoadScope.Full,
    mode: LoadMode = LoadMode.InMemory,
    deletionPlanComputed: Boolean = true,
    loadMetrics: Option[LoadMetrics] = None
)

/** A load result together with what happened to its RunLedger record (D-33 item 1). On a failed
  * load `result` is the load's own error, exactly as `load` returns it; `ledger` says whether the
  * failure was recorded, and carries the ledger's own error when recording failed too. Neither
  * hides the other.
  */
final case class NeptuneLoadAttempt(
    result: Either[StorageError, NeptuneLoadReport],
    ledger: LedgerOutcome
)

/** Loads one Spark run into the Neptune graph from `load-manifests/neptune.json`.
  *
  * Order, stopping at the first refusal. Nothing is written until every check, read and comparison
  * has passed, and a refusal before step 6 makes no write call at all:
  *   1. read and parse `neptune.json` (exact `spark-load-manifest-v3` shape; the table set is the
  *      one Spark exports, including the `edges/coauthor_support` evidence table; `runFiles` names
  *      the two run files; no missing or unknown field), and check that it sits in the run
  *      directory it names. A v2 manifest, or one without `runFiles` or the evidence table, is
  *      refused here, before any other read;
  *   2. gate ([[LoadGate.admit]]): `runStatus` COMPLETE, `loadable`, `runScope` equal to this
  *      loader's scope, and the completion marker `_RUN_SUCCESS` (fixed name) in the output root;
  *   3. read the two run files at the paths `neptune.json` names (`runFiles`) and check them
  *      against the manifest: derived run ID, input snapshots (core [[InputSnapshot]]), metrics
  *      run, scope and status, the snapshot label (core [[SnapshotLabel]]) and that every input
  *      label equals it;
  *   4. read every loaded table and decode it ([[GraphRunDecoder]]): core validators for core
  *      records, strict decoding for the rest, this run's provenance on derived rows, unique IDs,
  *      typed endpoints that exist, coauthor edges with loaded endpoints and loaded evidence works;
  *   5. read the target's recorded scope and refuse a different (environment, runScope) pair
  *      (D-05), read the current-run pointer, THEN read the inventory (D-35 M1: the pointer the
  *      advance expects must not be newer than the inventory the delta comes from), and compare the
  *      inventory with the run: create, replace, or leave alone each record by content hash. A node
  *      or relationship that exists with another type or endpoint is refused. A node that already
  *      holds every property of the run's node counts as unchanged even if it holds more (stale
  *      properties, which no write removes). The deletion plan (nodes, relationships, and stale
  *      node properties) and the bulk-load plan are built here;
  *   6. record the target's scope when it has none (a conditional write), then write the delta in
  *      bounded batches, all nodes before any relationship, with a bounded retry of transient
  *      faults. Within each kind the records a reader serves (Researcher nodes, then
  *      COAUTHORED_WITH relationships) come last, so a failure before them leaves everything a
  *      reader serves untouched;
  *   7. the very last step: advance the current-run pointer ([[RunPointer]]: this run's ID, its
  *      window set, a generation one above the pointer read in step 5, and this load's own token)
  *      with a compare-and-set on the GENERATION read in step 5 (D-34 item 2), never on the run ID.
  *      Any failure before this step, in any batch, leaves the pointer on the previous run. A
  *      concurrent load that moved the pointer in between, even one that moved it away and back to
  *      the same run (ABA), makes the advance fail with `StorageError.StaleState`; the load reports
  *      that error and never overwrites the other load's pointer. A retry after a lost
  *      acknowledgement is recognised by generation and token together. A load that wrote anything
  *      always stores a new generation with a fresh token, even for a rerun of the current run and
  *      windows (D-35 m1). Only an unchanged rerun (nothing to write, the pointer already is this
  *      run and window set) leaves the pointer as it is and makes no pointer call.
  *
  * Operating rule (D-35 item 2): ONE LOAD PER (environment, runScope) AT A TIME. Correctness (the
  * previous run or nothing, never a mix; the pointer moved only by a load that finished its writes,
  * and a load whose advance applied but whose acknowledgements were all lost is a success, found by
  * one read-back of its own pointer, generation and token, D-35 m-1) is guaranteed for a single
  * loader per scope. Overlapping loads in one scope are out of scope until the Phase 12 per-scope
  * load lease; the generation compare-and-set and the read order above only make a collision fail
  * visibly (`StaleState`, recorded in the ledger), they do not make it safe.
  *
  * Idempotency: identifiers are Spark's, used verbatim, and a record is written only when it is
  * absent or its content hash differs, so reloading the same run writes nothing (no claim, no
  * upsert call, and no pointer call when the pointer already is this run) and returns an empty
  * deletion plan. Reloading after a partial failure writes only what is still missing and then
  * advances the pointer. Every derived record this run produces carries this run's `prov_runId`,
  * and every metrics window it produces for a researcher carries `m_<w>_runId` (D-34 item 1), so
  * each differs from the previous run's copy even if nothing else changed, and is written: the read
  * side filters on those properties.
  *
  * No delete: the [[GraphTarget]] has none. See [[GraphDeletionPlan]].
  *
  * Visible failure (D-33 item 1). The graph has no snapshot isolation: writes merge in place, so a
  * load that fails after writing some records can hide the previous run's Researcher nodes or
  * COAUTHORED_WITH edges from its readers ("the previous run or nothing, never a mix"). The hidden
  * state is recorded in the RunLedger through the [[GraphLoadLedger]] port:
  *   - when: the load failed after it started the data writes (any upsert call, including the
  *     first) or while advancing the pointer (a conflict with a concurrent load included), and the
  *     pointer read back afterwards is not this load's own. An advance that applied but failed to
  *     acknowledge is not a failure: one read-back finds this load's pointer (generation and token)
  *     and the load is a success, recorded `LOADED` (D-35 m-1). If the read-back fails, the failure
  *     is recorded and the pointer after it is `Unknown`. A refusal before that (manifest, gate,
  *     decode, scope, inventory, claim) wrote no data, hides nothing, and is not recorded
  *     ([[LedgerOutcome.NotRecorded]]);
  *   - what: run, environment, run scope, failed step, error class and message, the previous
  *     pointer (which stayed current) and a timestamp ([[GraphLoadFailure]]);
  *   - a completed load (pointer advanced, or already current) is recorded as `LOADED`, so a later
  *     success is visible as a status change;
  *   - D-34 item 4: the same call also replaces the target's last-attempt record
  *     ([[scholarchain.storage.dynamodb.GraphLastAttempt]], keyed by the target and not by the
  *     run), which holds the latest recorded attempt's run, outcome, failed step, error class,
  *     time, and the pointer with its generation before and after; so a failed load of run B is
  *     found from the target whose pointer still names run A. Under concurrent loads (out of scope,
  *     see the operating rule) it is the last ledger writer, not necessarily the latest attempt: to
  *     find the latest attempt, compare its `at` with the timestamps of the per-run items;
  *   - the ledger is written after the load's outcome is fixed and never changes it: a ledger fault
  *     is reported next to the load result (`NeptuneLoadAttempt.ledger`), not instead of it.
  *
  * `load` returns a [[NeptuneLoadAttempt]]: the load result together with the ledger outcome, on
  * success and on failure alike (for a success the outcome is also `NeptuneLoadReport.ledger`). The
  * ledger is a required constructor parameter with no default; tests that do not care pass
  * [[GraphLoadLedger.NoLedgerForTests]].
  *
  * Memory (Phase 15): a run of at most `tuning.inMemoryRowLimit` rows is decoded in memory as
  * described above (full inventory, deletion plan). A larger run, or `inventory=lazy`, takes the
  * streamed path ([[StreamedRun]]): two passes over the Parquet part files (validate, then write),
  * compact ID indexes only, batches of `recordsPerJob`, no inventory read and no deletion plan.
  * Both paths apply the same `LoadScope` (full, or the reduced scope of decision 8) and report it.
  */
final class NeptuneRunLoader(
    source: ObjectStore,
    rows: GraphRowSource,
    target: GraphTarget,
    layout: KeyLayout,
    ledger: GraphLoadLedger,
    retry: RetryPolicy = RetryPolicy.Default,
    clock: () => Instant = () => Instant.now(),
    loadTokens: () => String = () => RunPointer.freshToken(),
    tuning: GraphLoadTuning = GraphLoadTuning.Default,
    jobMetrics: GraphLoadMetrics = new GraphLoadMetrics,
    nanoClock: () => Long = () => System.nanoTime()
):
  private val scope = GraphScope(layout.environment, layout.runScope)

  /** Loads the run. The result is always a [[NeptuneLoadAttempt]]: the load's own result, success
    * or error, together with what happened to its RunLedger records (see the class comment). The
    * ledger is a required constructor parameter and the outcome cannot be dropped by accident (F2,
    * review-report-10-m1).
    */
  def load(outputRoot: String): NeptuneLoadAttempt =
    val progress = new LoadProgress
    val result = loadRun(outputRoot, progress)
    result match
      case Right(report) =>
        val outcome = recordSuccess(report)
        NeptuneLoadAttempt(Right(report.copy(ledger = outcome)), outcome)
      case Left(error) =>
        NeptuneLoadAttempt(Left(error), recordFailure(progress, error))

  /** What the load had done when it stopped: enough to build the ledger record. */
  private final class LoadProgress:
    var runId: Option[String] = None
    var previous: Option[RunPointer] = None

    /** The data-write step that was entered last; set only by an upsert or the pointer advance. */
    var step: Option[String] = None

  private def snapshotOf(p: Option[RunPointer]): PointerSnapshot =
    p.fold[PointerSnapshot](PointerSnapshot.Absent)(x =>
      PointerSnapshot.Known(x.runId, x.generation, x.windows)
    )

  private def recordSuccess(report: NeptuneLoadReport): LedgerOutcome =
    if ledger eq GraphLoadLedger.NoLedgerForTests then LedgerOutcome.NotConfigured
    else
      // the clock is read inside the guarded block: a throwing clock is a ledger fault, and never
      // replaces the load result (D-35 n3)
      toOutcome(
        GraphLoadRecord.Loaded,
        safely {
          ledger.recordLoaded(
            GraphLoadSuccess(
              report.runId,
              layout.environment,
              layout.runScope,
              report.previousPointer.map(_.runId),
              report.previousPointer.fold(Vector.empty[String])(_.windows),
              clock(),
              snapshotOf(report.previousPointer),
              snapshotOf(Some(report.pointer))
            )
          )
        }
      )

  private def recordFailure(p: LoadProgress, error: StorageError): LedgerOutcome =
    if ledger eq GraphLoadLedger.NoLedgerForTests then LedgerOutcome.NotConfigured
    else
      (p.runId, p.step) match
        case (Some(runId), Some(step)) =>
          toOutcome(
            GraphLoadRecord.Failed,
            safely {
              ledger.recordFailure(
                GraphLoadFailure(
                  runId,
                  layout.environment,
                  layout.runScope,
                  step,
                  error,
                  p.previous.map(_.runId),
                  p.previous.fold(Vector.empty[String])(_.windows),
                  clock(),
                  snapshotOf(p.previous),
                  pointerNow()
                )
              )
            }
          )
        case _ =>
          LedgerOutcome.NotRecorded(
            "the load was refused before it wrote any data: nothing is hidden from readers"
          )

  /** The pointer as the target holds it after a failed load: one read, with the usual bounded
    * retry. A failed read (or a target that throws) is `Unknown`, never a guess.
    */
  private def pointerNow(): PointerSnapshot =
    try
      new RetryingGraphTarget(target, retry).currentPointer match
        case Right(p) => snapshotOf(p)
        case Left(_) => PointerSnapshot.Unknown
    catch case NonFatal(_) => PointerSnapshot.Unknown

  /** Both ledger records written: `Recorded`. Either one failed: `Failed` with its error (the run
    * item's first). Neither error changes the load result.
    */
  private def toOutcome(status: String, r: LedgerResult): LedgerOutcome =
    (r.run, r.lastAttempt) match
      case (Right(w), Right(last)) => LedgerOutcome.Recorded(status, w, last)
      case (Left(e), _) => LedgerOutcome.Failed(e)
      case (_, Left(e)) => LedgerOutcome.Failed(e)

  /** A ledger that throws, or a clock that throws while its event is built, must not replace the
    * load's own result.
    */
  private def safely(call: => LedgerResult): LedgerResult =
    try call
    catch
      case NonFatal(e) =>
        LedgerResult.failed(
          StorageError.IntegrityFailure("the graph load ledger threw " + e.getClass.getSimpleName)
        )

  private def loadRun(
      outputRoot: String,
      progress: LoadProgress
  ): Either[StorageError, NeptuneLoadReport] =
    val guarded = new RetryingGraphTarget(target, retry)
    val started = nanoClock()
    for
      root <- S3Location.parse(outputRoot)
      manifest <- readManifest(root)
      _ <- LoadGate.checkLocation(root, manifest.header)
      _ <- LoadGate.admit(manifest.header, layout, source)
      snapshot <- checkRunFiles(root, manifest)
      totalRows = manifest.loadedTables.map(_.table.rowCount).sum
      _ <- checkTuning(totalRows)
      streamed <- chooseStreamed(totalRows)
      report <-
        if streamed then loadStreamed(guarded, progress, root, manifest, snapshot, started)
        else loadInMemory(guarded, progress, root, manifest, snapshot, started)
    yield report

  /** The tuning must be valid and the run must fit Neptune's job bookkeeping. Nothing is read from
    * the graph or written before this check.
    */
  private def checkTuning(totalRows: Long): Either[StorageError, Unit] =
    val own = GraphLoadTuning.problems(tuning)
    val problems = if own.nonEmpty then own else GraphLoadTuning.runProblems(tuning, totalRows)
    if problems.isEmpty then Right(())
    else Left(StorageError.InvalidArgument(problems.mkString("; ")))

  /** Small runs are decoded in memory, with the full inventory and a deletion plan (unchanged
    * behaviour). A run over `inMemoryRowLimit` rows, or any run when the inventory mode is `lazy`,
    * is read as a stream. `inventory=full` cannot be honoured for a streamed run and is refused.
    */
  private def chooseStreamed(totalRows: Long): Either[StorageError, Boolean] =
    val big = totalRows > tuning.inMemoryRowLimit
    (tuning.inventory, big) match
      case (InventoryMode.Lazy, _) => Right(true)
      case (InventoryMode.Full, true) =>
        Left(
          StorageError.InvalidArgument(
            s"inventory=full needs the in-memory path, but the run has $totalRows rows, over the " +
              s"in-memory limit ${tuning.inMemoryRowLimit}; use inventory=auto or lazy"
          )
        )
      case (_, true) => Right(true)
      case (_, false) => Right(false)

  private def millis(from: Long): Long = (nanoClock() - from) / 1000000L

  private def labelCounts(
      kind: String,
      inRun: Map[String, Long],
      sent: Map[String, Long],
      skipped: Map[String, Long]
  ): Vector[LabelCount] =
    inRun.toVector.sortBy(_._1).map((l, n) =>
      LabelCount(kind, l, n, sent.getOrElse(l, 0L), skipped.getOrElse(l, 0L))
    )

  private def perLabel[A](xs: Vector[A], f: A => String): Map[String, Long] =
    xs.groupBy(f).view.mapValues(_.size.toLong).toMap

  private def loadInMemory(
      guarded: RetryingGraphTarget,
      progress: LoadProgress,
      root: S3Location,
      manifest: NeptuneLoadManifest,
      snapshot: String,
      started: Long
  ): Either[StorageError, NeptuneLoadReport] =
    val v0 = nanoClock()
    var validateMs = 0L
    for
      full <- new GraphRunDecoder(manifest.header.runId, snapshot).decode(manifest, root, rows)
      scoped <- LoadScopeFilter(full, tuning.scope)
      graph = scoped.graph
      _ = validateMs = millis(v0)
      recorded <- recordedScopeMatches(guarded)
      // D-35 M1: the pointer is read BEFORE the inventory, so the pointer the compare-and-set
      // expects is never newer than the inventory the delta is built from. A load that completes
      // in between moves the pointer, and this load's advance then fails with StaleState.
      previous <- guarded.currentPointer
      before <- guarded.inventory
      _ = progress.runId = Some(manifest.header.runId)
      _ = progress.previous = previous
      delta <- GraphDelta.compute(before, graph)
      next <- nextPointer(
        previous,
        manifest.header.runId,
        graph.pointerWindows,
        wrote = !delta.batch.isEmpty
      )
      staging <- stagingPrefix(manifest.header.runId)
      bulk <- BulkLoadPlan.of(manifest.header.runId, staging, delta.batch)
      plan = GraphDeletionPlan.build(manifest.header.runId, scope, before, graph, delta.batch)
      claim <- claimIfNeeded(guarded, recorded)
      w0 = nanoClock()
      written <- write(guarded, delta.batch, progress)
      writeMs = millis(w0)
      step <- advance(guarded, previous, next, wrote = !delta.batch.isEmpty, progress)
    yield
      val metrics = LoadMetrics(
        manifest.header.runId,
        LoadMode.InMemory,
        tuning.scope,
        tuning.recordsPerJob,
        tuning.parallelism.wire,
        deletionPlanComputed = true,
        graph.rowCounts,
        labelCounts(
          "node",
          perLabel(full.nodes, _.nodeType.wire),
          perLabel(delta.batch.nodes, _.nodeType.wire),
          scoped.skippedNodes
        ) ++ labelCounts(
          "relationship",
          perLabel(full.edges, _.edgeType.wire),
          perLabel(delta.batch.edges, _.edgeType.wire),
          scoped.skippedEdges
        ),
        jobMetrics.jobs,
        written._2,
        guarded.retries,
        validateMs,
        writeMs,
        millis(started)
      )
      NeptuneLoadReport(
        manifest.header.runId,
        claim,
        delta.nodeCounts,
        delta.edgeCounts,
        written._2,
        guarded.retries,
        graph.windows,
        graph.rowCounts,
        manifest.notLoadedTables.map(t => t.spec.name -> NeptuneTables.NotLoadedReason),
        bulk,
        plan,
        next,
        previous,
        step,
        loadScope = tuning.scope,
        mode = LoadMode.InMemory,
        deletionPlanComputed = true,
        loadMetrics = Some(metrics)
      )

  /** The streamed load of a run too large to hold (Phase 15 task 2).
    *
    * Memory does not grow with the run: pass 1 reads every table part file by part file, runs every
    * row and cross-table check, and keeps only compact ID indexes (8 bytes per ID plus a few
    * columns per researcher and mention); pass 2 reads the tables again and writes records in
    * batches of at most `recordsPerJob`. Nothing is written until pass 1 has passed. The inventory
    * is never read: the target compares each batch with the graph by bounded ID lookups, and a
    * record it already holds is not written again, so a rerun after a partial failure completes the
    * missing records and creates no duplicate. The price is that no deletion plan is computed
    * (`deletionPlanComputed = false`).
    */
  private def loadStreamed(
      guarded: RetryingGraphTarget,
      progress: LoadProgress,
      root: S3Location,
      manifest: NeptuneLoadManifest,
      snapshot: String,
      started: Long
  ): Either[StorageError, NeptuneLoadReport] =
    val runId = manifest.header.runId
    val run =
      new StreamedRun(new GraphRunDecoder(runId, snapshot), manifest, root, rows, tuning.scope)
    val v0 = nanoClock()
    var validateMs = 0L
    val sink = new BatchSink(
      math.min(tuning.recordsPerJob, target.limits.maxBatchRecords),
      b => guarded.upsert(scope, b),
      n => progress.step = Some(s"upsert-batch-$n")
    )
    for
      _ <- run.validate()
      _ = validateMs = millis(v0)
      chosen <- run.chosenWindow
      recorded <- recordedScopeMatches(guarded)
      previous <- guarded.currentPointer
      _ = progress.runId = Some(runId)
      _ = progress.previous = previous
      windows = run.pointerWindows(chosen)
      candidate <- RunPointer.next(previous, runId, windows, loadTokens())
      staging <- stagingPrefix(runId)
      bulk <- BulkLoadPlan.of(runId, staging, GraphWriteBatch(Vector.empty, Vector.empty))
      claim <- claimIfNeeded(guarded, recorded)
      w0 = nanoClock()
      _ <- run.write(sink)
      writeMs = millis(w0)
      result = sink.result
      changed = result.nodesCreated + result.nodesUpdated + result.edgesCreated +
        result.edgesUpdated > 0
      // nothing changed and the pointer already is this run and window set: the unchanged rerun
      next = previous
        .filter(p => !changed && p.runId == runId && p.windows == windows)
        .getOrElse(candidate)
      step <- advance(guarded, previous, next, wrote = changed, progress)
    yield
      val sentN = sink.sentNodes.values.sum
      val sentE = sink.sentEdges.values.sum
      val metrics = LoadMetrics(
        runId,
        LoadMode.Streamed,
        tuning.scope,
        tuning.recordsPerJob,
        tuning.parallelism.wire,
        deletionPlanComputed = false,
        run.rowCounts,
        labelCounts("node", run.nodeCounts, sink.sentNodes.toMap, run.skippedNodes.toMap) ++
          labelCounts(
            "relationship",
            run.edgeCounts,
            sink.sentEdges.toMap,
            run.skippedEdges.toMap
          ),
        jobMetrics.jobs,
        sink.batches,
        guarded.retries,
        validateMs,
        writeMs,
        millis(started)
      )
      NeptuneLoadReport(
        runId,
        claim,
        ChangeCounts(
          result.nodesCreated,
          result.nodesUpdated,
          math.max(0L, sentN - result.nodesCreated - result.nodesUpdated).toInt
        ),
        ChangeCounts(
          result.edgesCreated,
          result.edgesUpdated,
          math.max(0L, sentE - result.edgesCreated - result.edgesUpdated).toInt
        ),
        sink.batches,
        guarded.retries,
        windows,
        run.rowCounts,
        manifest.notLoadedTables.map(t => t.spec.name -> NeptuneTables.NotLoadedReason),
        bulk,
        GraphDeletionPlan.build(
          runId,
          scope,
          GraphInventory.Empty,
          DecodedGraph(Vector.empty, Vector.empty, run.windows, run.rowCounts),
          GraphWriteBatch(Vector.empty, Vector.empty)
        ),
        next,
        previous,
        step,
        loadScope = tuning.scope,
        mode = LoadMode.Streamed,
        deletionPlanComputed = false,
        loadMetrics = Some(metrics)
      )

  /** The pointer this load will store. When the load writes anything (`wrote`) it is always a NEW
    * generation (one above what the load read) with this load's own fresh token, even for a rerun
    * of the current run and windows (D-35 m1): a load that rewrote records must not be mistaken for
    * the pointer it found, or a slower load that read the old pointer could advance over it and
    * hide what this one wrote. Only when nothing is written and the pointer already is this run and
    * window set is it that very pointer (generation and token unchanged): the unchanged rerun,
    * which makes no pointer call and does not grow the generation (D-34 item 2).
    */
  private def nextPointer(
      previous: Option[RunPointer],
      runId: String,
      windows: Vector[String],
      wrote: Boolean
  ): Either[StorageError, RunPointer] =
    previous match
      case Some(p) if !wrote && p.runId == runId && p.windows == windows => Right(p)
      case _ => RunPointer.next(previous, runId, windows, loadTokens())

  private def readManifest(root: S3Location): Either[StorageError, NeptuneLoadManifest] =
    for
      ref <- root.child(NeptuneManifestReader.Path)
      got <- source.get(ref, LoadManifests.MaxManifestBytes)
      obj <- got.toRight[StorageError](StorageError.NotFound(ref.uri))
      m <- NeptuneManifestReader.parse(obj.text)
    yield m

  /** The target must record no scope or exactly this loader's scope. Reads only. */
  private def recordedScopeMatches(t: GraphTarget): Either[StorageError, Option[GraphScope]] =
    t.recordedScope.flatMap {
      case None => Right(None)
      case Some(recorded) => GraphTargets.compare(recorded, scope).map(_ => Some(recorded))
    }

  private def stagingPrefix(runId: String): Either[StorageError, String] =
    layout.runScoped(StorageZone.Graph, runId, "neptune-bulk").map(_.uri)

  /** Records the scope when the target has none (a conditional write). A target that already
    * records this scope is not written to: an unchanged rerun makes no write call.
    */
  private def claimIfNeeded(
      t: GraphTarget,
      recorded: Option[GraphScope]
  ): Either[StorageError, GraphClaim] =
    recorded match
      case Some(_) => Right(GraphClaim.Verified)
      case None => t.claimScope(scope)

  /** The last step. The pointer is advanced by a compare-and-set on the value read at the start. It
    * is skipped (no call at all) only when nothing was written and the pointer already is this run:
    * the unchanged rerun. After a write the call is always made, and it always stores a new
    * generation (D-35 m1), even when the pointer already names this run.
    */
  private def advance(
      t: GraphTarget,
      previous: Option[RunPointer],
      next: RunPointer,
      wrote: Boolean,
      progress: LoadProgress
  ): Either[StorageError, PointerStep] =
    if !wrote && previous.contains(next) then Right(PointerStep.AlreadyCurrent)
    else
      progress.step = Some("advance-pointer")
      t.advancePointer(scope, previous, next) match
        case Left(error) =>
          if error.transient && appliedAsOwnWrite(t, next) then Right(PointerStep.AlreadyCurrent)
          else Left(error)
        case stepped => stepped

  /** D-35 m-1. After an advance that failed with a transient error (the only kind that can hide an
    * applied write; a definite refusal such as `StaleState` is final and costs no extra read), one
    * read-back: the stored pointer equal to `next` (generation AND this load's fresh token) can
    * only be this load's own write whose every acknowledgement was lost, so the advance did apply
    * and the load is a success. A pointer that differs, or a read-back that fails or throws,
    * changes nothing: the original error stands.
    */
  private def appliedAsOwnWrite(t: GraphTarget, next: RunPointer): Boolean =
    try t.currentPointer.exists(_.contains(next))
    catch case NonFatal(_) => false

  /** Writes node batches, then relationship batches. Returns the totals and the batch count. The
    * records a reader serves come last in their kind (Researcher nodes, COAUTHORED_WITH
    * relationships), each group ordered by ID, so the data the current pointer serves stays
    * untouched for as long as possible if a load fails.
    */
  private def write(
      t: GraphTarget,
      batch: GraphWriteBatch,
      progress: LoadProgress
  ): Either[StorageError, (GraphWriteResult, Int)] =
    val size = t.limits.maxBatchRecords
    val nodes = batch.nodes.sortBy(n => (n.nodeType == NodeType.Researcher, n.id))
    val edges = batch.edges.sortBy(e => (e.edgeType == EdgeType.CoauthoredWith, e.id))
    val nodeBatches = nodes.grouped(size).map(GraphWriteBatch(_, Vector.empty)).toVector
    val edgeBatches = edges.grouped(size).map(GraphWriteBatch(Vector.empty, _)).toVector
    val all = nodeBatches ++ edgeBatches
    all.foldLeft[Either[StorageError, (GraphWriteResult, Int)]](
      Right((GraphWriteResult.Zero, 0))
    ) { (acc, b) =>
      acc.flatMap { (sum, n) =>
        progress.step = Some(s"upsert-batch-${n + 1}-of-${all.size}")
        t.upsert(scope, b).map(r => (sum + r, n + 1))
      }
    }

  // ------------------------------------------------------------------ run files

  private def fetch(root: S3Location, relative: String): Either[StorageError, (String, String)] =
    for
      ref <- root.child(relative)
      got <- source.get(ref, source.limits.maxObjectBytes)
      obj <- got.toRight[StorageError](StorageError.NotFound(ref.uri))
    yield (ref.uri, new String(obj.bytes, UTF_8))

  /** Returns the run's snapshot label. */
  private def checkRunFiles(
      root: S3Location,
      m: NeptuneLoadManifest
  ): Either[StorageError, String] =
    val h = m.header
    for
      rm <- fetch(root, m.runFiles.runManifest)
      runManifest <- WireCodec
        .decode[RunManifest](rm._2)
        .left
        .map(es => StorageError.Invalid(rm._1, es.map(e => ObjectStoreRules.show(e.toString))))
      _ <- Either.cond(
        RunId.of(runManifest) == h.runId,
        (),
        StorageError.IntegrityFailure(
          s"${rm._1} derives run ID ${RunId.of(runManifest)}, not ${h.runId}"
        )
      )
      labels <- inputLabels(runManifest, rm._1)
      mt <- fetch(root, m.runFiles.runMetrics)
      snapshot <- checkMetrics(mt._2, mt._1, m)
      _ <- Either.cond(
        labels.forall(_ == snapshot),
        (),
        StorageError.Invalid(
          rm._1,
          labels.filter(_ != snapshot).map(l =>
            s"inputs: label ${ObjectStoreRules.show(l)} is not the run snapshot label ${ObjectStoreRules.show(snapshot)}"
          )
        )
      )
    yield snapshot

  /** Each input snapshot must be Spark's `<label>#<kind>` ([[InputSnapshot.parse]]). */
  private def inputLabels(r: RunManifest, where: String): Either[StorageError, Vector[String]] =
    val parsed = r.inputs.map(_.snapshot).distinct.sorted.map(s => InputSnapshot.parse(s))
    val problems = parsed.flatMap(_.left.toOption)
    if problems.nonEmpty then Left(StorageError.Invalid(where, problems.map(p => s"inputs: $p")))
    else Right(parsed.flatMap(_.toOption).map(_.label).distinct)

  private def checkMetrics(
      text: String,
      where: String,
      m: NeptuneLoadManifest
  ): Either[StorageError, String] =
    val h = m.header
    try
      val json = ujson.read(text).obj
      def str(k: String): Either[StorageError, String] =
        json.get(k) match
          case Some(ujson.Str(s)) if s.trim.nonEmpty => Right(s)
          case _ => Left(StorageError.Invalid(where, Vector(s"$$.$k is missing or not a string")))
      for
        id <- str("runId")
        sc <- str("runScope")
        st <- str("runStatus")
        snap <- str("snapshot")
        _ <- Either.cond(
          id == h.runId,
          (),
          StorageError.IntegrityFailure(
            s"$where names run ${ObjectStoreRules.show(id)}, not ${h.runId}"
          )
        )
        _ <- Either.cond(
          sc == h.runScope.wire,
          (),
          StorageError.ScopeMismatch(where, h.runScope.wire, sc)
        )
        _ <- Either.cond(
          st == LoadManifests.Complete,
          (),
          StorageError.IntegrityFailure(s"$where has runStatus ${ObjectStoreRules.show(st)}")
        )
        _ <- SnapshotLabel.parse(snap).left.map(msg => StorageError.Invalid(where, Vector(msg)))
      yield snap
    catch
      case NonFatal(e) =>
        Left(
          StorageError.Invalid(
            where,
            Vector(ObjectStoreRules.show(Option(e.getMessage).getOrElse("not a JSON object")))
          )
        )

/** The comparison of a run with what the target holds. */
final case class GraphDelta(
    batch: GraphWriteBatch,
    nodeCounts: ChangeCounts,
    edgeCounts: ChangeCounts
)

object GraphDelta:
  private def show(s: String): String = ObjectStoreRules.show(s)

  /** A record is written when the target has no record with its ID (create) or holds one whose
    * content hash differs (replace). A record whose ID exists with another type, or a relationship
    * whose ID exists with other endpoints, is a conflict: refused, nothing written. Records are
    * ordered by ID so the batches are deterministic.
    */
  def compute(inventory: GraphInventory, run: DecodedGraph): Either[StorageError, GraphDelta] =
    val nodeClash = run.nodes.collectFirst {
      case n if inventory.nodes.get(n.id).exists(_.nodeType != n.nodeType) => n
    }
    val edgeClash = run.edges.collectFirst {
      case e
          if inventory.edges.get(e.id).exists(o =>
            o.edgeType != e.edgeType || o.fromId != e.fromId || o.toId != e.toId
          ) => e
    }
    // a differing node whose property hashes the target did not report: stale properties cannot
    // be found, so the node is not touched (fail closed; the adapter must report them)
    val unreported = run.nodes.collectFirst {
      case n
          if inventory.nodes.get(n.id).exists(h =>
            h.nodeType == n.nodeType && h.contentHash != n.contentHash && h.propertyHashes.isEmpty
          ) => n
    }
    nodeClash.map(n =>
      Left(
        StorageError.IntegrityFailure(
          s"node ${show(n.id)} exists in the graph with another label than ${n.nodeType.wire}"
        )
      )
    ).orElse(unreported.map(n =>
      Left(
        StorageError.IntegrityFailure(
          s"the graph target did not report the property hashes of node ${show(n.id)}, so " +
            "stale properties cannot be planned for removal"
        )
      )
    )).orElse(edgeClash.map(e =>
      Left(
        StorageError.IntegrityFailure(
          s"relationship ${show(e.id)} exists in the graph with another type or endpoint"
        )
      )
    )).getOrElse {
      val nodes = run.nodes.sortBy(_.id)
      val edges = run.edges.sortBy(_.id)
      // a node that holds every property of the run's node is unchanged, even with extra (stale)
      // properties: a write could not remove them, and they are reported in the deletion plan
      val ns = nodes.map { n =>
        n -> (inventory.nodes.get(n.id) match
          case None => 0
          case Some(h) if h.covers(n) => 2
          case Some(_) => 1)
      }
      // the same for a relationship: one that already holds every property of the run's
      // relationship is unchanged even if it holds more (a write merges and removes none;
      // relationship property removals are backlog, D-28 item 4)
      val es = edges.map { e =>
        e -> (inventory.edges.get(e.id) match
          case None => 0
          case Some(h) if h.covers(e) => 2
          case Some(_) => 1)
      }
      Right(
        GraphDelta(
          GraphWriteBatch(
            ns.collect { case (n, s) if s < 2 => n },
            es.collect { case (e, s) if s < 2 => e }
          ),
          ChangeCounts(ns.count(_._2 == 0), ns.count(_._2 == 1), ns.count(_._2 == 2)),
          ChangeCounts(es.count(_._2 == 0), es.count(_._2 == 1), es.count(_._2 == 2))
        )
      )
    }
