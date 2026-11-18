package scholarchain.storage.vectors

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant

import scala.annotation.tailrec
import scala.collection.mutable
import scala.util.control.NonFatal

import scholarchain.core.config.VectorLoadSettings
import scholarchain.core.modelcall.TextEmbedder
import scholarchain.storage.{PointerBounds, StorageError}
import scholarchain.storage.dynamodb.{
  DynamoStore,
  LedgerLayout,
  LedgerOutcome,
  LedgerResult,
  LedgerScope,
  LedgerWrite,
  RetryPolicy,
  RetryingDynamoStore
}
import scholarchain.storage.neptune.{GraphRowSource, PointerStep}
import scholarchain.storage.s3.{ObjectStore, ObjectStoreRules, S3Location, SummaryTextCheck}

/** Where in the load a vector was turned away. */
enum RejectStage:
  /** The decoder refused the record (a typed [[RejectCode]]). Nothing was embedded or put. */
  case Decode

  /** The record is valid but its metadata cannot be stored (a service limit). Not put. */
  case Metadata

  /** The embedder refused the text, or returned a vector of the wrong size. Not put. */
  case Embed

  /** The index refused the vector in a put that was narrowed to this one vector. Not stored. */
  case Put

/** A vector that was not written, with the reason. Rejected vectors are recorded in the load result
  * and in the ledger count; none is dropped silently (law 7).
  */
final case class RejectedVector(
    stage: RejectStage,
    key: Option[String],
    indexType: Option[VectorIndexType],
    code: String,
    detail: String
)

/** How many vectors of one index a load created, re-embedded, rewrote or left alone.
  *
  *   - `created`: a new key, embedded and put;
  *   - `reembedded`: the key existed under another embedding model ID or version (or its stored
  *     embedding could not be reused), embedded again and put;
  *   - `metadataRewritten`: the key existed under the same model; the stored embedding was reused
  *     (no embedding call) and the whole vector was put again with the new metadata;
  *   - `unchanged`: the key existed under the same model with exactly the metadata this run would
  *     write; nothing was written.
  */
final case class IndexChangeCounts(
    created: Int,
    reembedded: Int,
    metadataRewritten: Int,
    unchanged: Int
):
  def written: Int = created + reembedded + metadataRewritten

/** One index's part of a load. The run pointer is not here: it is ONE pointer for all five indexes
  * ([[VectorLoadReport.pointer]], D-39 item 1).
  */
final case class VectorIndexLoad(
    indexType: VectorIndexType,
    index: VectorIndexRef,
    records: Int,
    counts: IndexChangeCounts,
    putBatches: Int
)

/** What one successful `S3VectorsRunLoader.load` did and plans.
  *
  * @param pointer
  *   the shared current-run pointer after the load (it names this run)
  * @param previousPointer
  *   the shared pointer the load read before any inventory
  * @param pointerStep
  *   `Advanced` when the load stored a new generation, `AlreadyCurrent` when the pointer already
  *   was this load's (an unchanged rerun, or a lost acknowledgement)
  * @param embedCalls
  *   calls made to the embedder (through the work queue), retries included
  * @param storedEmbeddingReads
  *   `GetVectors` calls made to reuse stored embeddings
  * @param putCalls
  *   `PutVectors` calls, retries and narrowing calls included
  * @param retries
  *   transient faults that were retried (law 7): store, embedder and queue calls, and the pointer
  *   calls. The same number goes into the RunLedger records (`retries`)
  * @param queueRedeliveries
  *   embedding work messages received for the second time or later (a released message, or one
  *   whose lease ended); also recorded in the RunLedger (`queueRedeliveries`)
  * @param queueDeadLettered
  *   embedding work messages that ended on the dead-letter side; each is also one rejected vector
  *   (stage `Embed`, code `DeadLettered`)
  * @param rejected
  *   the first [[S3VectorsRunLoader.MaxRetainedRejects]] rejected vectors, in the order found
  * @param rejectedTotal
  *   all rejected vectors
  * @param unrecognisedTopicReferences
  *   (D-05 item 1) topic REFERENCES that fail the topic ID format `openalex:T<digits>`, summed over
  *   the run's decoded records, distinct within a record: the `entityId` of a `topic` document that
  *   is not a topic ID, and evidence IDs that are topic-shaped (see
  *   [[TopicIds.unrecognisedReferences]]) but not topic IDs. Other evidence IDs are not counted. A
  *   FLAG, not a reject: it is not in `rejected` or `rejectedTotal`, does not count against
  *   `storage.vector_max_rejects` and does not block the pointer
  * @param unrecognisedTopicSample
  *   the first [[S3VectorsRunLoader.MaxTopicSample]] distinct such references, sorted, each shown
  *   quoted and escaped (`ObjectStoreRules.show`), and cut to
  *   [[S3VectorsRunLoader.MaxTopicSampleChars]] characters
  * @param topicTruncatedRecords
  *   records whose `topicIds` was cut at 16 (`topicIdsTruncated`; their full list stays in
  *   `evidenceIds`); also a flag only
  * @param deselected
  *   records left out by the loader's [[RecordSelection]] (a hold-out or an allowlist, D-07); they
  *   were not planned, embedded or written. 0 without a selection
  * @param allowlistUnmatched
  *   allowlist keys that name no record of the run; 0 without an allowlist
  * @param deletionPlan
  *   what the indexes hold and this run does not contain; data for a human to approve, never
  *   executed by the loader
  */
final case class VectorLoadReport(
    runId: String,
    indexes: Vector[VectorIndexLoad],
    pointer: VectorRunPointer,
    previousPointer: Option[VectorRunPointer],
    pointerStep: PointerStep,
    embedCalls: Int,
    storedEmbeddingReads: Int,
    putCalls: Int,
    retries: Int,
    rejected: Vector[RejectedVector],
    rejectedTotal: Int,
    deletionPlan: VectorDeletionPlan,
    ledger: LedgerOutcome = LedgerOutcome.NotConfigured,
    queueRedeliveries: Int = 0,
    queueDeadLettered: Int = 0,
    unrecognisedTopicReferences: Int = 0,
    unrecognisedTopicSample: Vector[String] = Vector.empty,
    topicTruncatedRecords: Int = 0,
    deselected: Int = 0,
    allowlistUnmatched: Int = 0
):
  def counts: IndexChangeCounts = indexes.map(_.counts).foldLeft(IndexChangeCounts(0, 0, 0, 0))(
    (a, b) =>
      IndexChangeCounts(
        a.created + b.created,
        a.reembedded + b.reembedded,
        a.metadataRewritten + b.metadataRewritten,
        a.unchanged + b.unchanged
      )
  )

/** A load result together with the rejected vectors found and what happened to the RunLedger
  * records. On a failed load `result` is the load's own error, exactly as `load` returns it;
  * `rejections` lists what was rejected up to the failure, and `ledger` says whether the failure
  * was recorded. None hides another.
  */
final case class VectorLoadAttempt(
    result: Either[StorageError, VectorLoadReport],
    rejections: Vector[RejectedVector],
    ledger: LedgerOutcome
)

/** Loads one Spark run into the five S3 Vectors indexes of a deployment from
  * `load-manifests/s3vectors.json` (decisions D-02 to D-05, D-38).
  *
  * Order, stopping at the first refusal. A refusal before the first put writes no vector, calls the
  * embedder zero times and moves no pointer:
  *   1. the ledger layout and the vector layout must name the same (environment, run scope);
  *   2. read and admit the run ([[S3VectorsRunReader]]): manifest `spark-load-manifest-v3`, the
  *      common gate (`runStatus` COMPLETE, `loadable`, `runScope` equal to this deployment's,
  *      completion marker `_RUN_SUCCESS`), the one table, strict decoding. More rejected records
  *      than [[S3VectorsRunLoader.MaxDecodeRejects]] (the number of keys the decoder retains), or a
  *      rejected record without a readable `summaryId`, refuses the load, so every rejected key is
  *      known to the deletion plan;
  *   3. verify every one of the five target indexes with [[VectorIndexGuard]] (read-only): it must
  *      exist and carry the claim (environment, run scope, index type), and its dimension, metric
  *      and non-filterable keys must fit the embedder's model. A mismatch or a missing claim is
  *      refused, and a missing index is [[StorageError.IndexMissing]]. The loader never creates an
  *      index: Terraform does (D-39 item 4, infra-engineer, Phase 12);
  *   4. check the RunLedger table's scope item (written when absent, conditionally);
  *   5. read the ONE shared current-run pointer, THEN the inventory of each index (D-35 M1: the
  *      pointer the advance expects must not be newer than the inventory the delta comes from);
  *   6. decide each record (D-03), against the inventory:
  *      - a new key: embed, put with full metadata;
  *      - an existing key with the same embedding model ID AND version: no embedding call, but the
  *        metadata is ALWAYS rewritten when it differs (runId, snapshotId, sourceVersion,
  *        metricVersion, evidenceIds): never "skip because the key exists". S3 Vectors has no
  *        metadata-only update (a put replaces the vector completely), so the whole vector is put
  *        again with the STORED embedding (`GetVectors`, at most 100 keys per call);
  *      - an existing key under another model ID or version (or a stored embedding of the wrong
  *        size): embed again, put;
  *      - an existing key whose metadata equals what this run would write: nothing;
  *      - an existing key whose key-bound metadata (documentType, entityId, windowKey) or text hash
  *        differs from the record, or whose stored metadata cannot be read, is refused with
  *        [[StorageError.IntegrityFailure]] before any write (law 3);
  *   7. write in batches (see below), index by index. The embeddings a batch needs go through the
  *      embedding work queue ([[EmbeddingWorkQueue]]): references are enqueued, a bounded worker
  *      reads each text from the run's own records (hash-checked), embeds it and acknowledges it,
  *      and the batch is then put with the same semantics as before. A transient fault is retried
  *      within the bounded policy; one vector the index refuses permanently is narrowed down by
  *      halving the batch and recorded as rejected;
  *   8. read only, [[SummaryTextCheck]]: every summary the load serves (also the unchanged ones)
  *      must have its text object in ordinary S3, holding the text its record hashes (D-40 item 2,
  *      written by the S3 load, `S3RunLoader` with a `SummaryTextSource`). A missing or different
  *      object fails the load before the advance: the pointer stays on the previous run, the ledger
  *      records FAILED, and a served `textRef` always resolves;
  *   9. the very last step, taken exactly once: advance the shared pointer ([[VectorRunPointer]])
  *      with a compare-and-set on the GENERATION read in step 5 (next = expected + 1, a fresh
  *      token, the embedder's model identity, the run's window set). It is reached only after every
  *      put of every one of the five indexes succeeded and the rejects are within the tolerance, so
  *      a failure on ANY index leaves the pointer on the previous run for ALL five (D-39 items 1
  *      and 3).
  *
  * Reject tolerance (D-40 item 1). `settings.maxRejects` (core `storage.vector_max_rejects`,
  * default 0 = fail closed) is the most rejected records, of every stage (decode, metadata, embed,
  * put), a load may have and still advance the pointer. Decode and metadata rejects are known
  * before the first write: more than the tolerance refuses the load before any embedding, write or
  * pointer change. Embed and put rejects arise while writing: a total above the tolerance fails the
  * load after its writes and the pointer is not advanced (the ledger records FAILED). At or below
  * the tolerance the pointer advances; the rejects stay in the report (`rejected`, `rejectedTotal`)
  * and the ledger (`rejectedTotal`), and their keys stay out of the deletion plan. The decode
  * limits below ([[S3VectorsRunLoader.MaxDecodeRejects]], a keyless reject) apply whatever the
  * tolerance is.
  *
  * Batches. At most `VectorLimits.maxPutBatch` (500) vectors and `maxRequestPayloadBytes` (20 MiB,
  * estimated as key bytes + 4 bytes per dimension + metadata bytes) per put; vectors are written in
  * key order. Stored embeddings are read 100 keys per call; the inventory is listed 500 per page.
  *
  * Retry. `RetryPolicy` (default 4 attempts: the first try and 3 retries, delay 50, 100, 200 ms,
  * capped at 800 ms, no jitter) for every read, embedding, put and pointer call, and only for
  * `StorageError.Transient`. A fault that is still transient after the last attempt aborts the
  * load; it is never turned into a rejected vector. The retry count is in the report.
  *
  * Idempotency. Keys are Spark's `summaryId`, used verbatim. Every vector this run contains carries
  * this run's `runId`, also a reused one, because the metadata is rewritten whenever it differs.
  * Reloading the SAME run finds every vector with exactly the metadata it would write, so it makes
  * zero embedding calls, zero `GetVectors` and zero put calls, and the pointer already names the
  * run and the model, so it makes no pointer call: the pointer (generation and token) is untouched
  * and the ledger writes nothing. Reloading after a partial failure writes only what differs and
  * then advances the pointer. A load that put anything stores a new generation with a fresh token,
  * even when the pointer already names this run.
  *
  * No delete: [[VectorWritePort]] has none. Keys the indexes hold and the run does not contain are
  * listed in the [[VectorDeletionPlan]] of the report (before, afterLoad and expectedAfter counts
  * and digests, `requiresHumanApproval`). Old keys stay in the index until a human approves a plan;
  * readers exclude them by `runId` through the pointer.
  *
  * Operating rule (D-35 item 2): ONE LOAD PER (environment, runScope) AT A TIME. Correctness is
  * guaranteed for a single loader per scope. Overlapping loads in one scope are out of scope until
  * the Phase 12 per-scope load lease; the generation compare-and-set and the read order above only
  * make a collision fail visibly (`StorageError.StaleState`, recorded in the ledger), they do not
  * make it safe.
  *
  * Visible failure (D-33, D-38). Rewriting the metadata of a reused vector also rewrites its
  * `runId`, so a load that fails after some puts leaves the previous run's readers with only the
  * vectors that still carry the previous run's ID ("the previous run or a part of it"). The state
  * is recorded in the RunLedger through [[VectorLoadLedger]]: when the load failed after its first
  * put or while advancing the pointer, the run's status item becomes `FAILED` with the failed step,
  * the error class and message and the pointer before and after; a completed load is `LOADED`; both
  * also replace the target's last-attempt item ([[VectorLastAttempt]]). A refusal before the first
  * put is not recorded ([[LedgerOutcome.NotRecorded]]). The ledger is written after the outcome is
  * fixed and never changes it. Recovery is a rerun of the same run: it is idempotent. The ledger is
  * a required constructor parameter with no default.
  *
  * Memory: a run is decoded in memory, and so is an index's key and metadata-hash inventory (at
  * most `maxInventory` vectors per index). Embeddings are never held beyond one batch.
  */
final class S3VectorsRunLoader(
    source: ObjectStore,
    rows: GraphRowSource,
    layout: VectorLayout,
    admin: VectorIndexAdmin,
    vectors: VectorWritePort,
    embedder: TextEmbedder,
    pointerStore: DynamoStore,
    ledgerLayout: LedgerLayout,
    ledger: VectorLoadLedger,
    texts: SummaryTextCheck,
    retry: RetryPolicy = RetryPolicy.Default,
    clock: () => Instant = () => Instant.now(),
    loadTokens: () => String = () => VectorRunPointer.freshToken(),
    maxInventory: Int = S3VectorsRunLoader.MaxInventoryPerIndex,
    settings: VectorLoadSettings = VectorLoadSettings(0),
    workQueue: () => EmbeddingWorkQueue = () => InMemoryEmbeddingWorkQueue.inProcess(),
    selection: RecordSelection = RecordSelection.All
):
  import S3VectorsRunLoader.*

  private val model = embedder.model

  private enum Action:
    case New, Reembed, Rewrite, Unchanged

  /** `item` is the embedding work this record would need if its embedding cannot be reused; absent
    * for an unchanged record.
    */
  private final case class Planned(
      record: SummaryRecord,
      metadata: VectorMetadata,
      action: Action,
      item: Option[EmbeddingWorkItem]
  )

  private final class IndexState(val t: VectorIndexType):
    var records: Vector[Planned] = Vector.empty
    var inventory: Vector[InventoryVector] = Vector.empty
    var rejectedKeys: Set[String] = Set.empty
    var created = 0
    var reembedded = 0
    var rewritten = 0
    var batches = 0
    val written: mutable.Map[String, String] = mutable.Map.empty
    def unchanged: Int = records.count(_.action == Action.Unchanged)
    def counts: IndexChangeCounts = IndexChangeCounts(created, reembedded, rewritten, unchanged)

  /** What the load had done when it stopped: enough to build the ledger record. */
  private final class LoadState:
    var runId: Option[String] = None
    var phase: String = "start"
    var wrote: Boolean = false

    /** A failure after the writes were decided, that must reach the ledger even when this load put
      * nothing: the reject budget was exceeded, or a summary text is missing (D-40 items 1, 2).
      */
    var visibleFailure: Boolean = false
    var before: VectorPointerState = VectorPointerState.Absent
    val rejected: mutable.ArrayBuffer[RejectedVector] = mutable.ArrayBuffer.empty
    var rejectedTotal = 0
    var writeRejects = 0
    var getCalls = 0
    var putCalls = 0
    var retries = 0

    /** The embedding work of this load: counters shared with the worker, the queue it drains, the
      * pointer store (its retries), and what the queue did with items that never got an answer.
      */
    val worker: WorkerCounters = new WorkerCounters
    var queue: Option[EmbeddingWorkQueue] = None
    var pointerStore: Option[RetryingDynamoStore] = None
    var deadLettered = 0

    /** Topic format flags (D-05 item 1): counted from the decoded records, never rejects. */
    var topicRefs = 0
    var topicTruncated = 0

    /** Records the selection left out, and allowlist keys that name no record (D-07). */
    var deselected = 0
    var allowlistUnmatched = 0
    val topicSample: mutable.TreeSet[String] = mutable.TreeSet.empty

    def embedCalls: Int = worker.embedCalls

    /** Transient faults retried by the loader, the embedding worker and the pointer calls. */
    def totalRetries: Int = retries + worker.retries + pointerStore.fold(0)(_.retries)

    def reject(r: RejectedVector): Unit =
      rejectedTotal += 1
      if rejected.size < MaxRetainedRejects then rejected += r

  /** Loads the run. The result is always a [[VectorLoadAttempt]]: the load's own result, success or
    * error, the rejected vectors, and what happened to its RunLedger records.
    */
  def load(outputRoot: String): VectorLoadAttempt =
    val st = new LoadState
    val result = loadRun(outputRoot, st)
    result match
      case Right(report) =>
        val outcome = recordSuccess(report, st)
        VectorLoadAttempt(
          Right(report.copy(ledger = outcome)),
          st.rejected.toVector,
          outcome
        )
      case Left(error) =>
        VectorLoadAttempt(Left(error), st.rejected.toVector, recordFailure(st, error))

  // ------------------------------------------------------------------ ledger

  private def recordSuccess(report: VectorLoadReport, st: LoadState): LedgerOutcome =
    if ledger eq VectorLoadLedger.NoVectorLedgerForTests then LedgerOutcome.NotConfigured
    else
      val after: VectorPointerState = VectorPointerState.of(Some(report.pointer))
      toOutcome(
        VectorLoadRecord.Loaded,
        safely {
          ledger.recordLoaded(
            VectorLoadSuccess(
              report.runId,
              layout.environment,
              layout.runScope,
              report.rejectedTotal,
              clock(),
              st.before,
              after,
              st.totalRetries,
              st.worker.redeliveries
            )
          )
        }
      )

  private def recordFailure(st: LoadState, error: StorageError): LedgerOutcome =
    if ledger eq VectorLoadLedger.NoVectorLedgerForTests then LedgerOutcome.NotConfigured
    else
      (st.runId, st.wrote || st.visibleFailure) match
        case (Some(runId), true) =>
          toOutcome(
            VectorLoadRecord.Failed,
            safely {
              ledger.recordFailure(
                VectorLoadFailure(
                  runId,
                  layout.environment,
                  layout.runScope,
                  st.phase,
                  error,
                  st.rejectedTotal,
                  clock(),
                  st.before,
                  pointerNow(),
                  st.totalRetries,
                  st.worker.redeliveries
                )
              )
            }
          )
        case _ =>
          LedgerOutcome.NotRecorded(
            "the load was refused before it wrote any vector: nothing is hidden from readers"
          )

  /** The shared pointer as it stands after a failed load: one read, with the usual bounded retry. A
    * failed read (or a store that throws) is `Unknown`, never a guess.
    */
  private def pointerNow(): VectorPointerState =
    val store = new RetryingDynamoStore(pointerStore, retry)
    try
      VectorRunPointers.read(store, ledgerLayout, layout) match
        case Right(p) => VectorPointerState.of(p)
        case Left(_) => VectorPointerState.Unknown
    catch case NonFatal(_) => VectorPointerState.Unknown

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
          StorageError.IntegrityFailure("the vector load ledger threw " + e.getClass.getSimpleName)
        )

  // ------------------------------------------------------------------ the load

  private def loadRun(
      outputRoot: String,
      st: LoadState
  ): Either[StorageError, VectorLoadReport] =
    val ptrs = new RetryingDynamoStore(pointerStore, retry)
    st.pointerStore = Some(ptrs)
    for
      _ <- scopesAgree
      _ <- settingsValid
      _ <- queueValid(st)
      root <- S3Location.parse(outputRoot)
      whole <- S3VectorsRunReader.read(source, rows, root, layout)
      // D-07 items 4, 15: a hold-out or an allowlist narrows the records BEFORE anything is
      // checked, planned, embedded or written; what it leaves out is never touched
      picked = selection(whole.summaries.records)
      run = whole.copy(summaries = whole.summaries.copy(records = picked.kept))
      _ = st.deselected = picked.deselected
      _ = st.allowlistUnmatched = picked.allowlistUnmatched
      runId = run.manifest.header.runId
      _ = st.runId = Some(runId)
      _ <- takeDecodeRejects(run, st)
      // metadata that cannot be stored is a pure function of the record, so it too is known (and
      // counted against the tolerance) before anything is read from a store or written
      _ <- takeMetadataRejects(run, st)
      _ = tallyTopicFlags(run, st)
      _ <- verifyIndexes(st)
      _ <- LedgerScope.verifyOrClaim(ptrs, ledgerLayout)
      // D-35 M1: the shared pointer is read BEFORE any inventory, so the pointer the advance
      // expects is not newer than the inventory the delta is built from.
      previous <- readPointer(ptrs, st)
      states <- readInventories(st)
      _ <- decide(run, states, st)
      // D-40 items 1 and 4: everything known before the first write is checked before it
      _ <- checkRejectBudget(st, "before the first write")
      _ <- servedWindows(states)
      _ <- execute(states, st)
      // D-40 item 2: every summary this load serves must have its text object (read only)
      _ <- checkTexts(states, st)
      // the window set of what is actually served (records rejected while writing are not)
      windows <- servedWindows(states)
      // the very last step, taken once, only after every index was written within the reject budget
      advanced <- advancePointer(ptrs, previous, runId, states, windows, st)
    yield report(runId, states, previous, advanced, st)

  private def settingsValid: Either[StorageError, Unit] =
    if settings == null || settings.maxRejects < 0 || settings.maxRejects > MaxDecodeRejects then
      Left(
        StorageError.InvalidArgument(
          s"the reject tolerance must be in 0..$MaxDecodeRejects"
        )
      )
    else Right(())

  /** The load's own embedding queue (one per load) must hold at least one put batch of work. */
  private def queueValid(st: LoadState): Either[StorageError, Unit] =
    val q = workQueue()
    st.queue = Some(q)
    if q.config.maxDepth < vectors.limits.maxPutBatch then
      Left(
        StorageError.InvalidArgument(
          s"the embedding work queue holds ${q.config.maxDepth} messages, fewer than the " +
            s"${vectors.limits.maxPutBatch} vectors of one put batch"
        )
      )
    else Right(())

  /** D-40 item 1: the rejected records of every stage count against the configured maximum. At or
    * below it the pointer may advance; above it the load is refused. Called with what is known
    * before the first write (decode and metadata rejects): then nothing was embedded or written.
    */
  private def checkRejectBudget(st: LoadState, when: String): Either[StorageError, Unit] =
    if st.rejectedTotal > settings.maxRejects then
      Left(
        StorageError.TooLarge(
          s"rejected vectors $when (the configured tolerance)",
          st.rejectedTotal.toLong,
          settings.maxRejects.toLong
        )
      )
    else Right(())

  /** The window set the run serves (D-40 item 4): the windows of the planned, not rejected records
    * of windowed document types, sorted and distinct. A set over the pointer's bound is refused
    * before the first write.
    */
  private def servedWindows(states: Vector[IndexState]): Either[StorageError, Vector[String]] =
    val windows = states
      .flatMap(s => s.records.filterNot(p => s.rejectedKeys.contains(p.record.vectorKey)))
      .flatMap(_.record.windowKey)
      .distinct
      .sorted
    val problems = PointerBounds.windowProblems(windows)
    if problems.isEmpty then Right(windows)
    else Left(StorageError.Invalid("the run's window set", problems))

  private def scopesAgree: Either[StorageError, Unit] =
    if ledgerLayout.environment != layout.environment then
      Left(
        StorageError.ScopeMismatch(
          "run ledger layout (environment)",
          layout.environment.wire,
          ledgerLayout.environment.wire
        )
      )
    else if ledgerLayout.runScope != layout.runScope then
      Left(
        StorageError.ScopeMismatch(
          "run ledger layout (runScope)",
          layout.runScope.wire,
          ledgerLayout.runScope.wire
        )
      )
    else if texts.environment != layout.environment then
      Left(
        StorageError.ScopeMismatch(
          "summary text layout (environment)",
          layout.environment.wire,
          texts.environment.wire
        )
      )
    else if texts.runScope != layout.runScope then
      Left(
        StorageError.ScopeMismatch(
          "summary text layout (runScope)",
          layout.runScope.wire,
          texts.runScope.wire
        )
      )
    else Right(())

  private def takeDecodeRejects(run: S3VectorsRun, st: LoadState): Either[StorageError, Unit] =
    val d = run.summaries
    d.rejected.foreach(r =>
      st.reject(
        RejectedVector(
          RejectStage.Decode,
          r.summaryId,
          None,
          r.reason.code.toString,
          s"row ${r.row}: ${r.reason.message}"
        )
      )
    )
    st.rejectedTotal += d.rejectedTotal - d.rejected.size
    // m1 (review-report-13): the deletion plan can only keep out the keys it knows. The decoder
    // retains the first MaxDecodeRejects rejects with their keys, so more than that, or a reject
    // without a readable summaryId, refuses the run before the first write.
    val keyless = d.rejected.count(_.summaryId.isEmpty)
    if d.rejectedTotal > MaxDecodeRejects || d.rejectedTotal > d.rejected.size then
      Left(
        StorageError.TooLarge(
          "rejected summary records",
          d.rejectedTotal.toLong,
          MaxDecodeRejects.toLong
        )
      )
    else if keyless > 0 then
      Left(
        StorageError.Invalid(
          "rejected summary records",
          Vector(
            s"$keyless rejected record(s) have no readable summaryId, so their keys cannot be kept out of the deletion plan"
          )
        )
      )
    else checkRejectBudget(st, "after decoding")

  /** Records whose metadata cannot be stored (a service limit) are rejected here, once, in record
    * order. `decide` leaves them out of the plan again without counting them twice.
    */
  private def takeMetadataRejects(run: S3VectorsRun, st: LoadState): Either[StorageError, Unit] =
    run.summaries.records.foreach { r =>
      VectorMetadata.of(r, model, vectors.limits) match
        case Left(e) =>
          st.reject(
            RejectedVector(
              RejectStage.Metadata,
              Some(r.vectorKey),
              Some(r.indexType),
              errorCode(e),
              e.message
            )
          )
        case Right(_) => ()
    }
    checkRejectBudget(st, "after decoding and checking metadata")

  /** D-05 item 1: counts, over every decoded record, the topic references that fail the format and
    * the records whose topic list is cut at 16. Flags only: nothing is rejected, so the tolerance
    * and the pointer are unaffected. The sample keeps the smallest [[MaxTopicSample]] references
    * (bounded memory whatever the run holds).
    */
  private def tallyTopicFlags(run: S3VectorsRun, st: LoadState): Unit =
    run.summaries.records.foreach { r =>
      val refs = TopicIds.unrecognisedReferences(r.documentType, r.entityId, r.evidenceIds)
      st.topicRefs += refs.size
      refs.foreach { x =>
        st.topicSample += show(x.take(MaxTopicSampleChars))
        if st.topicSample.size > MaxTopicSample then st.topicSample -= st.topicSample.last
      }
      if TopicIds.from(r.evidenceIds)._2 then st.topicTruncated += 1
    }

  /** Bounded retry of transient faults, and nothing else (law 7). */
  private def retrying[A](st: LoadState)(call: => Either[StorageError, A])
      : Either[StorageError, A] =
    @tailrec
    def loop(attempt: Int): Either[StorageError, A] =
      call match
        case Left(e) if e.transient && attempt < retry.maxAttempts =>
          st.retries += 1
          retry.sleep(retry.delayBefore(attempt))
          loop(attempt + 1)
        case other => other
    loop(1)

  private def verifyIndexes(st: LoadState): Either[StorageError, Unit] =
    st.phase = "verify-indexes"
    VectorIndexType.values.toVector.foldLeft[Either[StorageError, Unit]](Right(()))((acc, t) =>
      acc.flatMap(_ => retrying(st)(VectorIndexGuard.verify(admin, layout, t, model)))
    )

  private def readPointer(
      ptrs: DynamoStore,
      st: LoadState
  ): Either[StorageError, Option[VectorRunPointer]] =
    st.phase = "read-pointer"
    VectorRunPointers.read(ptrs, ledgerLayout, layout).map { p =>
      st.before = VectorPointerState.of(p)
      p
    }

  private def readInventories(
      st: LoadState
  ): Either[StorageError, Vector[IndexState]] =
    st.phase = "read-inventory"
    VectorIndexType.values.toVector.foldLeft[Either[StorageError, Vector[IndexState]]](
      Right(Vector.empty)
    ) { (acc, t) =>
      acc.flatMap { done =>
        inventoryOf(layout.indexRef(t), st).map { inv =>
          val s = new IndexState(t)
          s.inventory = inv
          done :+ s
        }
      }
    }

  private def inventoryOf(
      ref: VectorIndexRef,
      st: LoadState
  ): Either[StorageError, Vector[InventoryVector]] =
    val maxPages = maxInventory / ListPageSize + 3
    @tailrec
    def loop(
        token: Option[String],
        acc: Vector[InventoryVector],
        pages: Int
    ): Either[StorageError, Vector[InventoryVector]] =
      if pages >= maxPages then
        Left(StorageError.TooLarge("vector listing pages", pages.toLong, maxPages.toLong))
      else
        retrying(st)(vectors.list(ref, token, ListPageSize)) match
          case Left(e) => Left(e)
          case Right(page) =>
            val all = acc ++ page.vectors.map(InventoryVector.of(_, vectors.limits))
            if all.size > maxInventory then
              Left(StorageError.TooLarge(
                s"vectors in ${ref.show}",
                all.size.toLong,
                maxInventory.toLong
              ))
            else
              page.next match
                case None => Right(all)
                case Some(next) if token.contains(next) =>
                  Left(StorageError.IntegrityFailure(s"the listing of ${ref.show} did not advance"))
                case Some(next) => loop(Some(next), all, pages + 1)
    loop(None, Vector.empty, 0).flatMap { all =>
      if all.map(_.key).distinct.size != all.size then
        Left(StorageError.IntegrityFailure(s"the listing of ${ref.show} repeats a key"))
      else Right(all)
    }

  private def show(s: String): String = ObjectStoreRules.show(s)

  private def errorCode(e: StorageError): String = e match
    case p: Product => p.productPrefix
    case null => "null"

  /** D-03 for every record, as pure decisions: no embedding, no write. A refusal here (a stored
    * vector that does not fit its key, or that cannot be read) stops the load before anything is
    * embedded or written.
    */
  private def decide(
      run: S3VectorsRun,
      states: Vector[IndexState],
      st: LoadState
  ): Either[StorageError, Unit] =
    st.phase = "decide"
    val decodeRejected = st.rejected.filter(_.stage == RejectStage.Decode).flatMap(_.key).toSet
    states.foldLeft[Either[StorageError, Unit]](Right(())) { (acc, s) =>
      acc.flatMap { _ =>
        val ref = layout.indexRef(s.t)
        val stored = s.inventory.map(v => v.key -> v).toMap
        s.rejectedKeys = decodeRejected
        run.summaries.records
          .filter(_.indexType == s.t)
          .foldLeft[Either[StorageError, Vector[Planned]]](Right(Vector.empty)) { (acc2, r) =>
            acc2.flatMap { done =>
              VectorMetadata.of(r, model, vectors.limits) match
                case Left(_) =>
                  // already counted and reported by takeMetadataRejects
                  s.rejectedKeys = s.rejectedKeys + r.vectorKey
                  Right(done)
                case Right(meta) =>
                  for
                    a <- classify(ref, r, meta, stored.get(r.vectorKey))
                    item <-
                      if a == Action.Unchanged then Right(None)
                      else workItem(r, st).map(Some(_))
                  yield done :+ Planned(r, meta, a, item)
            }
          }
          .map(planned => s.records = planned)
      }
    }

  /** The queue message for a record: references only. A record whose message cannot be built (the
    * text object cannot be named, the message is over the size bound) refuses the load here, before
    * anything is embedded or written.
    */
  private def workItem(r: SummaryRecord, st: LoadState): Either[StorageError, EmbeddingWorkItem] =
    for
      ref <- texts.textRef(r.summaryId)
      limits = st.queue.fold(QueueLimits.Default)(_.config.limits)
      item <-
        EmbeddingWorkItem.of(r.indexType, r.summaryId, ref, r.textHash, model, r.runId, limits)
    yield item

  private def classify(
      ref: VectorIndexRef,
      r: SummaryRecord,
      meta: VectorMetadata,
      existing: Option[InventoryVector]
  ): Either[StorageError, Action] =
    existing match
      case None => Right(Action.New)
      case Some(inv) =>
        inv.metadata match
          case None =>
            Left(
              StorageError.IntegrityFailure(
                s"vector ${show(r.vectorKey)} in ${ref.show} exists but its metadata cannot be " +
                  "read; it is not overwritten"
              )
            )
          case Some(old) =>
            // the one shared rule set; a stored embedding of the wrong size is handled in `resolve`
            // (the Rewrite is then embedded and counted as re-embedded), as `VectorDecision.of` does
            VectorDecision.ofMetadata(meta, model, old) match
              case VectorDecision.MetadataOnly.KeyConflict(fields) =>
                Left(
                  StorageError.IntegrityFailure(
                    s"vector ${show(r.vectorKey)} in ${ref.show} holds another " +
                      fields.mkString(", ") +
                      " than the record: a key never refers to different text, so the record is " +
                      "not attached to it"
                  )
                )
              case VectorDecision.MetadataOnly.Reembed => Right(Action.Reembed)
              case VectorDecision.MetadataOnly.Unchanged => Right(Action.Unchanged)
              case VectorDecision.MetadataOnly.Rewrite => Right(Action.Rewrite)

  // ------------------------------------------------------------------ writing

  private def execute(states: Vector[IndexState], st: LoadState): Either[StorageError, Unit] =
    states
      .foldLeft[Either[StorageError, Unit]](Right(()))((acc, s) =>
        acc.flatMap(_ => writeIndex(s, st))
      )
      .flatMap { _ =>
        // D-40 item 1: rejects of every stage count. At or below the tolerance the pointer may
        // advance (the rejects stay in the report and the ledger); above it, or whenever the
        // tolerance is 0 and a vector was rejected while writing, the load fails and the pointer
        // stays on the previous run.
        if st.writeRejects > 0 && st.rejectedTotal > settings.maxRejects then
          st.phase = "rejected-vectors"
          st.visibleFailure = true
          Left(
            StorageError.IntegrityFailure(
              s"${st.rejectedTotal} vector(s) were rejected (${st.writeRejects} while embedding or " +
                s"writing), over the tolerance of ${settings.maxRejects}; no pointer was " +
                "advanced, so readers stay on the previous run"
            )
          )
        else Right(())
      }

  /** D-40 item 2, read only: every summary this load serves (planned and not rejected, also the
    * unchanged ones) has its text object, holding the text its record hashes. The first missing or
    * wrong object stops the check: the load fails, the pointer stays on the previous run and the
    * failure is recorded in the ledger, so a `textRef` of the served run always resolves. Transient
    * faults are retried within the bounded policy.
    */
  private def checkTexts(states: Vector[IndexState], st: LoadState): Either[StorageError, Unit] =
    st.phase = "check-summary-text"
    val served = states.flatMap(s =>
      s.records.filterNot(p => s.rejectedKeys.contains(p.record.vectorKey)).map(_.record)
    )
    val result = served.foldLeft[Either[StorageError, Unit]](Right(()))((acc, r) =>
      acc.flatMap(_ => retrying(st)(texts.verify(r.summaryId, r.textHash)))
    )
    if result.isLeft then st.visibleFailure = true
    result

  private def bytesOf(p: Planned): Long =
    p.record.vectorKey.getBytes(UTF_8).length.toLong + 4L * model.dimension + p.metadata.totalBytes

  /** Batches of at most `maxPutBatch` vectors and `maxRequestPayloadBytes` estimated bytes. */
  private def groups(items: Vector[Planned]): Vector[Vector[Planned]] =
    val maxCount = vectors.limits.maxPutBatch
    val maxBytes = vectors.limits.maxRequestPayloadBytes
    val out = Vector.newBuilder[Vector[Planned]]
    var cur = Vector.newBuilder[Planned]
    var n = 0
    var bytes = 0L
    items.foreach { p =>
      val b = bytesOf(p)
      if n > 0 && (n >= maxCount || bytes + b > maxBytes) then
        out += cur.result()
        cur = Vector.newBuilder[Planned]
        n = 0
        bytes = 0L
      cur += p
      n += 1
      bytes += b
    }
    if n > 0 then out += cur.result()
    out.result()

  private def writeIndex(s: IndexState, st: LoadState): Either[StorageError, Unit] =
    val ref = layout.indexRef(s.t)
    val todo = s.records.filter(_.action != Action.Unchanged)
    groups(todo).zipWithIndex.foldLeft[Either[StorageError, Unit]](Right(())) {
      case (acc, (group, i)) =>
        acc.flatMap { _ =>
          s.batches += 1
          st.phase = s"embed-${s.t.wire}-batch-${i + 1}"
          resolve(ref, s, group, st).flatMap { resolved =>
            if resolved.isEmpty then Right(())
            else
              st.phase = s"put-${s.t.wire}-batch-${i + 1}"
              st.wrote = true
              val actions = resolved.map((v, a) => v.key -> a).toMap
              putIsolating(ref, resolved.map(_._1), st).map { (ok, rejected) =>
                ok.foreach { v =>
                  s.written(v.key) = InventoryVector.hashOf(v.metadata.toJson)
                  actions(v.key) match
                    case Action.New => s.created += 1
                    case Action.Reembed => s.reembedded += 1
                    case _ => s.rewritten += 1
                }
                rejected.foreach { r =>
                  st.reject(r.copy(indexType = Some(s.t)))
                  st.writeRejects += 1
                  r.key.foreach(k => s.rejectedKeys = s.rejectedKeys + k)
                }
              }
          }
        }
    }

  /** The vectors of one batch with their embeddings. A reused embedding is the stored one (no
    * embedder call); everything else is embedded THROUGH THE QUEUE ([[embedViaQueue]]). An
    * embedding the model refuses permanently, and a message that ends on the dead-letter side,
    * reject that one record; a transient fault that outlasts the retries aborts the load.
    */
  private def resolve(
      ref: VectorIndexRef,
      s: IndexState,
      group: Vector[Planned],
      st: LoadState
  ): Either[StorageError, Vector[(VectorToPut, Action)]] =
    storedEmbeddings(ref, group.filter(_.action == Action.Rewrite).map(_.record.vectorKey), st)
      .flatMap { stored =>
        def reusable(p: Planned): Option[Vector[Float]] =
          if p.action == Action.Rewrite then
            stored.get(p.record.vectorKey).filter(_.size == model.dimension)
          else None
        embedViaQueue(group.filter(p => reusable(p).isEmpty), st).map { answers =>
          group.foldLeft(Vector.empty[(VectorToPut, Action)]) { (out, p) =>
            val key = p.record.vectorKey
            reusable(p) match
              case Some(e) => out :+ (VectorToPut(key, e, p.metadata) -> Action.Rewrite)
              case None =>
                answers(key) match
                  case Right(e) =>
                    val action = if p.action == Action.New then Action.New else Action.Reembed
                    out :+ (VectorToPut(key, e, p.metadata) -> action)
                  case Left((code, detail)) =>
                    st.reject(RejectedVector(RejectStage.Embed, Some(key), Some(s.t), code, detail))
                    st.writeRejects += 1
                    s.rejectedKeys = s.rejectedKeys + key
                    out
          }
        }
      }

  /** Embeds the records of `items` through the load's work queue (Phase 8, D-04): the producer
    * enqueues one message per record (references only, never the text), a bounded worker drains the
    * queue, reads each text from this run's own decoded records (checked against the hash), embeds
    * it and acknowledges it. The answer per record key is the embedding or the code and detail of
    * its rejection.
    *
    * The embeddings are held in memory for one batch only; the queue is this load's own, so an
    * acknowledged message is not work to redo: a rerun decides again from the index (D-03) and
    * enqueues only what still needs an embedding.
    */
  private def embedViaQueue(
      items: Vector[Planned],
      st: LoadState
  ): Either[StorageError, Map[String, Either[(String, String), Vector[Float]]]] =
    if items.isEmpty then Right(Map.empty)
    else
      val q = st.queue.get
      val byId = items.map(p => p.record.summaryId -> p.record.text).toMap
      val source = new EmbeddingTextSource:
        def text(item: EmbeddingWorkItem): Either[StorageError, String] =
          byId.get(item.summaryId).toRight[StorageError](StorageError.NotFound(item.textRef.uri))
            .flatMap(EmbeddingTextSource.verified(item, _))
      val worker = new EmbeddingWorker(q, embedder, source, retry)
      for
        _ <- items.flatMap(_.item).grouped(q.config.limits.maxBatch).foldLeft[
          Either[StorageError, Unit]
        ](Right(())) { (acc, chunk) =>
          acc.flatMap { _ =>
            retrying(st)(q.enqueue(chunk)).flatMap(r =>
              Either.cond(
                r.accepted == chunk.size,
                (),
                StorageError.IntegrityFailure(
                  s"the embedding queue accepted ${r.accepted} of ${chunk.size} work items"
                )
              )
            )
          }
        }
        drained <- worker.drain(st.worker)
        answers: Map[String, Either[(String, String), Vector[Float]]] =
          drained.embedded.map((i, v) => i.summaryId -> Right(v)).toMap ++
            drained.refused.map((i, e) => i.summaryId -> Left((errorCode(e), e.message))) ++
            drained.deadLettered.map(d => d.item.summaryId -> Left(("DeadLettered", d.reason)))
        _ = st.deadLettered += drained.deadLettered.size
        _ <- items.find(p => !answers.contains(p.record.summaryId)) match
          case Some(p) =>
            Left(
              StorageError.IntegrityFailure(
                s"the embedding queue gave no answer for ${show(p.record.summaryId)}"
              )
            )
          case None => Right(())
      yield answers

  /** The stored embeddings of `keys`, at most `maxGetBatch` keys per call. */
  private def storedEmbeddings(
      ref: VectorIndexRef,
      keys: Vector[String],
      st: LoadState
  ): Either[StorageError, Map[String, Vector[Float]]] =
    keys.grouped(vectors.limits.maxGetBatch).foldLeft[Either[
      StorageError,
      Map[String, Vector[Float]]
    ]](
      Right(Map.empty)
    ) { (acc, chunk) =>
      acc.flatMap { done =>
        retrying(st) {
          st.getCalls += 1
          vectors.get(ref, chunk)
        }.map(found => done ++ found.flatMap(v => v.embedding.map(v.key -> _)))
      }
    }

  /** Errors that name the content of one vector: narrowing the batch can find the culprit. Any
    * other permanent error (a missing index, an integrity fault) is not about one vector and aborts
    * the load.
    */
  private def aboutOneVector(e: StorageError): Boolean = e match
    case _: StorageError.InvalidArgument | _: StorageError.Invalid | _: StorageError.TooLarge =>
      true
    case _ => false

  /** Puts a batch. A permanent error about content halves the batch until the vector the index
    * refuses stands alone; that vector is returned as rejected and the others are put. At most
    * `2n - 1` calls for a batch of `n`. Returns the vectors that were stored and the rejected ones.
    */
  private def putIsolating(
      ref: VectorIndexRef,
      batch: Vector[VectorToPut],
      st: LoadState
  ): Either[StorageError, (Vector[VectorToPut], Vector[RejectedVector])] =
    retrying(st) {
      st.putCalls += 1
      vectors.put(ref, batch)
    } match
      case Right(_) => Right((batch, Vector.empty))
      case Left(e) if aboutOneVector(e) && batch.size > 1 =>
        val (a, b) = batch.splitAt(batch.size / 2)
        for
          left <- putIsolating(ref, a, st)
          right <- putIsolating(ref, b, st)
        yield (left._1 ++ right._1, left._2 ++ right._2)
      case Left(e) if aboutOneVector(e) =>
        Right(
          (
            Vector.empty,
            Vector(RejectedVector(
              RejectStage.Put,
              Some(batch.head.key),
              None,
              errorCode(e),
              e.message
            ))
          )
        )
      case Left(e) => Left(e)

  // ------------------------------------------------------------------ pointer

  /** The last step, taken exactly once for all five indexes: a compare-and-set on the generation
    * read before the inventory. Nothing written in any index and a pointer that already names this
    * run and this model is skipped: no call at all (the unchanged rerun). After any put the call is
    * always made and it always stores a new generation with a fresh token, even when the pointer
    * already names this run.
    */
  private def advancePointer(
      ptrs: DynamoStore,
      previous: Option[VectorRunPointer],
      runId: String,
      states: Vector[IndexState],
      windows: Vector[String],
      st: LoadState
  ): Either[StorageError, (VectorRunPointer, PointerStep)] =
    val wrote = states.exists(_.written.nonEmpty)
    val next: Either[StorageError, VectorRunPointer] = previous match
      case Some(p) if !wrote && p.runId == runId && p.model == model && p.windows == windows =>
        Right(p)
      case _ => VectorRunPointer.next(previous, runId, loadTokens(), model, windows)
    next.flatMap { n =>
      val step: Either[StorageError, PointerStep] =
        if !wrote && previous.contains(n) then Right(PointerStep.AlreadyCurrent)
        else
          st.wrote = true
          st.phase = "advance-pointer"
          VectorRunPointers.advance(ptrs, ledgerLayout, layout, previous, n) match
            case Left(e) if e.transient && appliedAsOwnWrite(ptrs, n) =>
              Right(PointerStep.AlreadyCurrent)
            case other => other
      step.map(x => (n, x))
    }

  /** After an advance that failed with a transient error (the only kind that can hide an applied
    * write), one read-back: a stored pointer equal to `next` (generation AND this load's fresh
    * token) can only be this load's own write whose every acknowledgement was lost, so the advance
    * did apply. A pointer that differs, or a read-back that fails or throws, changes nothing: the
    * original error stands.
    */
  private def appliedAsOwnWrite(ptrs: DynamoStore, next: VectorRunPointer): Boolean =
    try VectorRunPointers.read(ptrs, ledgerLayout, layout).exists(_.contains(next))
    catch case NonFatal(_) => false

  private def report(
      runId: String,
      states: Vector[IndexState],
      previous: Option[VectorRunPointer],
      advanced: (VectorRunPointer, PointerStep),
      st: LoadState
  ): VectorLoadReport =
    val loads = states.map { s =>
      VectorIndexLoad(s.t, layout.indexRef(s.t), s.records.size, s.counts, s.batches)
    }
    val plan = VectorDeletionPlan.build(
      runId,
      layout.environment,
      layout.runScope,
      states.map(s =>
        VectorDeletionPlan.IndexInput(
          s.t,
          layout.indexName(s.t),
          s.inventory,
          s.records.map(_.record.vectorKey).toSet,
          s.written.toMap,
          s.rejectedKeys
        )
      )
    )
    VectorLoadReport(
      runId,
      loads,
      advanced._1,
      previous,
      advanced._2,
      st.embedCalls,
      st.getCalls,
      st.putCalls,
      st.totalRetries,
      st.rejected.toVector,
      st.rejectedTotal,
      plan,
      queueRedeliveries = st.worker.redeliveries,
      queueDeadLettered = st.deadLettered,
      unrecognisedTopicReferences = st.topicRefs,
      unrecognisedTopicSample = st.topicSample.toVector,
      topicTruncatedRecords = st.topicTruncated,
      deselected = st.deselected,
      allowlistUnmatched = st.allowlistUnmatched
    )

object S3VectorsRunLoader:
  /** References kept in `unrecognisedTopicSample`, and the characters kept of each. */
  val MaxTopicSample: Int = 20
  val MaxTopicSampleChars: Int = 80

  /** Most vectors listed from one index: a bound on memory, since the inventory is held whole. */
  val MaxInventoryPerIndex: Int = 2000000

  /** Vectors per `ListVectors` page (the service default; the maximum is 1,000). */
  val ListPageSize: Int = 500

  /** Rejected records (all stages) kept with their detail in a result. The count is always
    * complete. This is a reporting bound only; it does not decide what a load tolerates.
    */
  val MaxRetainedRejects: Int = 1000

  /** Decoder rejects tolerated by a load: the decoder retains exactly this many rejects with their
    * keys. More, or a reject without a readable `summaryId`, refuses the whole run before the first
    * write (zero writes, zero embeds, no pointer change), so that every rejected key is known and
    * kept out of the deletion plan.
    */
  val MaxDecodeRejects: Int = SummaryDecoder.MaxRetainedRejects
