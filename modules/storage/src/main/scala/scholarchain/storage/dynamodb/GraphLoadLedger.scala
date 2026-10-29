package scholarchain.storage.dynamodb

import java.time.Instant

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.ids.RunId
import scholarchain.core.model.RunScope
import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectStoreRules

/** What a graph load has to tell the RunLedger (D-33 item 1). The Neptune loader holds this port,
  * never a DynamoDB store, so it does not depend on any concrete store or fake.
  *
  * Why it exists: the graph has no snapshot isolation (agent-report-13, D-33 item 1). After a load
  * that wrote some of its records and then failed, a reader of the previous run sees that run's
  * data or nothing, never a mix, but the "nothing" is invisible in the graph itself. The ledger
  * makes it visible: the run, the step that failed, the error, and the pointer that stayed current.
  */
trait GraphLoadLedger:
  /** A load of `failure.runId` failed after it had started writing data (or while moving the
    * pointer). Called at most once per failed load. Writes the run's status item and the target's
    * last-attempt item ([[GraphLastAttempt]]).
    */
  def recordFailure(failure: GraphLoadFailure): LedgerResult

  /** A load of `loaded.runId` completed: the pointer is, or already was, this run. Writes the same
    * two items.
    */
  def recordLoaded(loaded: GraphLoadSuccess): LedgerResult

object GraphLoadLedger:
  /** The sort-key value of the graph load status item. `#` cannot occur in the other sort values
    * (`run-record`, `scope`), so the items of one partition never collide.
    */
  val SortKey: String = "load#neptune"

  /** Tries per ledger call when a racing writer changes the item between our read and write. */
  val MaxAttempts: Int = 3

  /** The graph load status of `runId` or `None`, strictly decoded. */
  def get(
      store: DynamoStore,
      layout: LedgerLayout,
      runId: String
  ): Either[StorageError, Option[GraphLoadRecord]] =
    for
      table <- layout.runLedgerTable
      _ <- Either.cond(
        RunId.isValid(runId),
        (),
        StorageError.InvalidArgument(s"malformed run ID ${ObjectStoreRules.show(runId)}")
      )
      found <- store.get(table, ItemKey(runId, Some(SortKey)))
      record <- found match
        case None => Right(None)
        case Some(item) => GraphLoadRecord.fromItem(item).map(Some(_))
    yield record

  /** A ledger that records nothing, for TESTS ONLY. The loader takes a ledger as a required
    * constructor parameter with no default (F2), so a composition root has to name one; naming this
    * object is a visible statement that failed loads are recorded nowhere. The loader then says so
    * in its outcome ([[LedgerOutcome.NotConfigured]]). Production wiring passes a
    * [[DynamoGraphLoadLedger]].
    */
  val NoLedgerForTests: GraphLoadLedger = new GraphLoadLedger:
    def recordFailure(failure: GraphLoadFailure): LedgerResult = LedgerResult.Nothing
    def recordLoaded(loaded: GraphLoadSuccess): LedgerResult = LedgerResult.Nothing

/** What a ledger call did. */
enum LedgerWrite:
  /** The status item did not exist; it was written. */
  case Created

  /** The status item existed and was moved to the new state. */
  case Updated

  /** The status item already said this; nothing was written (the idempotent case). */
  case Unchanged

/** What one ledger call did to its two items: the run's status item (`run`, [[GraphLoadRecord]])
  * and the target's last-attempt item (`lastAttempt`, [[GraphLastAttempt]]). Each is attempted even
  * when the other failed, so one fault does not hide the other record.
  */
final case class LedgerResult(
    run: Either[StorageError, LedgerWrite],
    lastAttempt: Either[StorageError, LedgerWrite]
)

object LedgerResult:
  val Nothing: LedgerResult =
    LedgerResult(Right(LedgerWrite.Unchanged), Right(LedgerWrite.Unchanged))

  def failed(e: StorageError): LedgerResult = LedgerResult(Left(e), Left(e))

/** What the loader reports about its ledger call, beside the load result. A ledger fault never
  * changes the load result: the original error (or success) is returned as it is and this says what
  * happened to the record.
  */
enum LedgerOutcome:
  /** The loader has no ledger ([[GraphLoadLedger.NoLedgerForTests]]). */
  case NotConfigured

  /** Nothing needed recording: the load was refused before it wrote any data. `reason` says why. */
  case NotRecorded(reason: String)

  /** Both records were written (or were already there): the run's status item (`write`) and the
    * target's last-attempt item (`lastAttempt`).
    */
  case Recorded(status: String, write: LedgerWrite, lastAttempt: LedgerWrite)

  /** At least one of the two records could not be written; `error` is the ledger's own error (the
    * run item's when both failed). The other record may have been written.
    */
  case Failed(error: StorageError)

/** A failed graph load.
  *
  * @param failedStep
  *   short ASCII step name: `upsert-batch-<n>-of-<total>` or `advance-pointer`
  * @param error
  *   the error the load returned
  * @param previousRunId
  *   the run the graph's pointer named when the load read it, if any
  * @param previousWindows
  *   that pointer's window set
  * @param pointerBefore
  *   the pointer the load read when it started, with its generation
  * @param pointerAfter
  *   the pointer as the target holds it after the failure (read once, best effort: `Unknown` when
  *   that read failed). The load never moves the pointer before it succeeds, so this is normally
  *   `pointerBefore`, and differs when another load moved the pointer meanwhile
  */
final case class GraphLoadFailure(
    runId: String,
    environment: DeploymentEnvironment,
    runScope: RunScope,
    failedStep: String,
    error: StorageError,
    previousRunId: Option[String],
    previousWindows: Vector[String],
    at: Instant,
    pointerBefore: PointerSnapshot,
    pointerAfter: PointerSnapshot
)

/** A completed graph load. `previous*` is the pointer the load replaced (none on a first load). */
final case class GraphLoadSuccess(
    runId: String,
    environment: DeploymentEnvironment,
    runScope: RunScope,
    previousRunId: Option[String],
    previousWindows: Vector[String],
    at: Instant,
    pointerBefore: PointerSnapshot,
    pointerAfter: PointerSnapshot
)

/** The status of one run's graph load, as stored in the RunLedger table.
  *
  * One item per run and target, in the run's own partition: `runId = <run ID>`,
  * `sk = "load#neptune"` ([[GraphLoadLedger.SortKey]]). The partition already holds the run record
  * (`sk = "run-record"`), so reading a run's whole story is one Query. No new table, no index, no
  * TTL (a failed load is audit data, law 6).
  *
  * @param status
  *   `FAILED` or `LOADED` (the last thing that happened to the run)
  * @param version
  *   1 for the first write, +1 for each change: the optimistic-lock token of every update
  * @param failureCount
  *   failed loads recorded for this run; never decreases, so a later success keeps the history
  * @param lastFailure
  *   the latest failure, kept after a later success
  * @param lastLoadedAt
  *   when the latest success was recorded
  */
final case class GraphLoadRecord(
    runId: String,
    target: String,
    status: String,
    environment: DeploymentEnvironment,
    runScope: RunScope,
    version: Long,
    failureCount: Long,
    lastFailure: Option[GraphLoadFailureNote],
    lastLoadedAt: Option[String]
):
  def toItem: DynamoItem =
    import AttrValue.S
    val base = Map[String, AttrValue](
      RunLedger.PartitionKey -> S(runId),
      RunLedger.SortKey -> S(GraphLoadLedger.SortKey),
      "recordVersion" -> S(GraphLoadRecord.Version),
      "target" -> S(target),
      "status" -> S(status),
      "environment" -> S(environment.wire),
      "runScope" -> S(runScope.wire),
      "version" -> AttrValue.n(version),
      "failureCount" -> AttrValue.n(failureCount)
    )
    val failure = lastFailure.fold(Map.empty[String, AttrValue])(_.attributes)
    val loaded = lastLoadedAt.fold(Map.empty[String, AttrValue])(t => Map("lastLoadedAt" -> S(t)))
    DynamoItem(base ++ failure ++ loaded)

/** The latest failure of a run's graph load. `previousRunId` and `previousWindows` are the pointer
  * that stayed current (absent for a first load).
  */
final case class GraphLoadFailureNote(
    step: String,
    errorClass: String,
    errorMessage: String,
    at: String,
    previousRunId: Option[String],
    previousWindows: Vector[String]
):
  def attributes: Map[String, AttrValue] =
    import AttrValue.S
    Map(
      "lastFailedStep" -> S(step),
      "lastErrorClass" -> S(errorClass),
      "lastErrorMessage" -> S(errorMessage),
      "lastFailedAt" -> S(at),
      "previousPointerRunId" -> previousRunId.fold[AttrValue](AttrValue.NullValue)(S(_)),
      "previousPointerWindows" -> (
        if previousRunId.isEmpty then AttrValue.NullValue
        else AttrValue.L(previousWindows.map(S(_)))
      )
    )

object GraphLoadRecord:
  val Version: String = "dynamodb-graph-load-status-v1"
  val Target: String = "neptune"
  val Failed: String = "FAILED"
  val Loaded: String = "LOADED"

  /** Longest error message kept (ASCII; the item limit is 400 KB, this is a courtesy bound). */
  val MaxMessage: Int = 512

  private val Names: Set[String] = Set(
    RunLedger.PartitionKey,
    RunLedger.SortKey,
    "recordVersion",
    "target",
    "status",
    "environment",
    "runScope",
    "version",
    "failureCount",
    "lastFailedStep",
    "lastErrorClass",
    "lastErrorMessage",
    "lastFailedAt",
    "previousPointerRunId",
    "previousPointerWindows",
    "lastLoadedAt"
  )

  private val FailureNames = Vector(
    "lastFailedStep",
    "lastErrorClass",
    "lastErrorMessage",
    "lastFailedAt",
    "previousPointerRunId",
    "previousPointerWindows"
  )

  def noteOf(f: GraphLoadFailure): GraphLoadFailureNote =
    val errorClass = f.error match
      case p: Product => p.productPrefix
      case null => "null"
    GraphLoadFailureNote(
      step = StorageError.ascii(f.failedStep).take(64),
      errorClass = errorClass,
      errorMessage = StorageError.ascii(f.error.message).take(MaxMessage),
      at = f.at.toString,
      previousRunId = f.previousRunId,
      previousWindows = if f.previousRunId.isEmpty then Vector.empty else f.previousWindows
    )

  /** Strict: the exact attributes `toItem` writes. A missing, extra, mistyped or contradictory one
    * is refused with every problem listed.
    */
  def fromItem(item: DynamoItem): Either[StorageError, GraphLoadRecord] =
    val problems = Vector.newBuilder[String]
    def show(s: String) = ObjectStoreRules.show(s)
    def text(name: String): String = item.attributes.get(name) match
      case Some(AttrValue.S(s)) if s.trim.nonEmpty => s
      case Some(AttrValue.S(_)) => problems += s"$name: is blank"; ""
      case Some(_) => problems += s"$name: must be a string"; ""
      case None => problems += s"$name: is missing"; ""
    def whole(name: String): Long = item.attributes.get(name) match
      case Some(AttrValue.N(d)) if d.isWhole && d >= 0 && d.isValidLong => d.toLong
      case Some(_) => problems += s"$name: must be a non-negative whole number"; 0L
      case None => problems += s"$name: is missing"; 0L

    item.attributes.keys.toVector.filterNot(Names.contains).sorted.foreach(k =>
      problems += s"${show(k)}: unknown attribute"
    )
    val runId = text(RunLedger.PartitionKey)
    val sk = text(RunLedger.SortKey)
    val recordVersion = text("recordVersion")
    val target = text("target")
    val status = text("status")
    val envText = text("environment")
    val scopeText = text("runScope")
    val version = whole("version")
    val failureCount = whole("failureCount")

    if sk.nonEmpty && sk != GraphLoadLedger.SortKey then
      problems += s"sk: ${show(sk)} is not ${GraphLoadLedger.SortKey}"
    if recordVersion.nonEmpty && recordVersion != Version then
      problems += s"recordVersion: ${show(recordVersion)} is not $Version"
    if runId.nonEmpty && !RunId.isValid(runId) then problems += s"runId: malformed ${show(runId)}"
    if target.nonEmpty && target != Target then
      problems += s"target: ${show(target)} is not $Target"
    if status.nonEmpty && status != Failed && status != Loaded then
      problems += s"status: ${show(status)} is not $Failed or $Loaded"
    if version < 1 then problems += "version: must be at least 1"
    val scope = RunScope.parse(scopeText) match
      case Right(s) => s
      case Left(_) =>
        if scopeText.nonEmpty then
          problems += s"runScope: ${show(scopeText)} is not bounded or full"
        RunScope.Bounded
    val env = DeploymentEnvironment.values.find(_.wire == envText) match
      case Some(e) => e
      case None =>
        if envText.nonEmpty then
          problems += s"environment: ${show(envText)} is not " +
            DeploymentEnvironment.values.map(_.wire).mkString(" or ")
        DeploymentEnvironment.Dev

    val failurePresent = FailureNames.filter(item.attributes.contains)
    val failure: Option[GraphLoadFailureNote] =
      if failurePresent.isEmpty then
        if failureCount > 0 then problems += "failureCount: is positive but no failure is recorded"
        None
      else if failurePresent.size != FailureNames.size then
        problems += s"lastFailure: incomplete, missing ${FailureNames.filterNot(failurePresent.contains).mkString(", ")}"
        None
      else
        if failureCount < 1 then
          problems += "failureCount: a failure is recorded but the count is 0"
        val prevRun = item.attributes("previousPointerRunId") match
          case AttrValue.NullValue => None
          case AttrValue.S(s) if RunId.isValid(s) => Some(s)
          case _ =>
            problems += "previousPointerRunId: must be a run ID or null"
            None
        val prevWindows = item.attributes("previousPointerWindows") match
          case AttrValue.NullValue => Vector.empty[String]
          case AttrValue.L(xs) if xs.forall(_.isInstanceOf[AttrValue.S]) =>
            xs.collect { case AttrValue.S(s) => s }
          case _ =>
            problems += "previousPointerWindows: must be a list of strings or null"
            Vector.empty[String]
        if prevRun.isEmpty != (item.attributes("previousPointerWindows") == AttrValue.NullValue)
        then problems += "previousPointerWindows: must be null exactly when previousPointerRunId is"
        Some(
          GraphLoadFailureNote(
            text("lastFailedStep"),
            text("lastErrorClass"),
            text("lastErrorMessage"),
            text("lastFailedAt"),
            prevRun,
            prevWindows
          )
        )
    val loadedAt = item.attributes.get("lastLoadedAt").map(_ => text("lastLoadedAt"))
    if status == Loaded && loadedAt.isEmpty then
      problems += "lastLoadedAt: is missing for a LOADED status"
    if status == Failed && failure.isEmpty then
      problems += "lastFailedStep: is missing for a FAILED status"

    val found = problems.result()
    if found.nonEmpty then Left(StorageError.Invalid("dynamodb graph load status", found))
    else
      Right(GraphLoadRecord(
        runId,
        target,
        status,
        env,
        scope,
        version,
        failureCount,
        failure,
        loadedAt
      ))

/** The ledger kept in the RunLedger table (D-33 item 1). It adds ONE sort-key value to the existing
  * partition-per-run layout and changes nothing about the run record, the key schema, the scope
  * item or the table.
  *
  * Write rules (all conditional, none unconditional, none deleting):
  *   - first record of a run: `putIfAbsent` (`attribute_not_exists(runId)` on the partition key);
  *   - every later change: `update` conditioned on `version = <the version just read>` and setting
  *     `version + 1`, so two writers cannot both win and a lost acknowledgement is recognised
  *     ([[RetryingDynamoStore]]);
  *   - a lost race is re-read and tried again, at most [[MaxAttempts]] times in all, then
  *     `StaleState`;
  *   - the table's scope item is checked (and written when absent, conditionally) before the first
  *     write, like every other loader ([[LedgerScope]]), so a record can never land in a table of
  *     another environment or run scope.
  *
  * Each call also writes the target's last-attempt item ([[GraphLastAttempt]], D-34 item 4): one
  * item per target, in the partition of the table's scope item, replaced by every recorded attempt.
  * Both writes are attempted whatever the other did, and [[LedgerResult]] reports each.
  *
  * Idempotency: recording `LOADED` for a run whose item already says `LOADED` writes nothing. A
  * failure is an event, not a state: each failed load increments `failureCount` and replaces
  * `lastFailure`. The same failed load is recorded once because the loader calls this once per
  * load; a transient fault inside a call is retried under [[RetryPolicy]] without double counting
  * (the `version` bump makes the retried update recognisable).
  */
final class DynamoGraphLoadLedger(
    ledger: DynamoStore,
    layout: LedgerLayout,
    retry: RetryPolicy = RetryPolicy.Default
) extends GraphLoadLedger:
  import GraphLoadLedger.{MaxAttempts, SortKey}

  def recordFailure(f: GraphLoadFailure): LedgerResult =
    if f == null || f.error == null then
      LedgerResult.failed(StorageError.InvalidArgument("a failure record is missing"))
    else LedgerResult(recordFailureItem(f), recordLastAttempt(GraphLastAttempt.of(f)))

  def recordLoaded(s: GraphLoadSuccess): LedgerResult =
    if s == null then LedgerResult.failed(StorageError.InvalidArgument("a load record is missing"))
    else LedgerResult(recordLoadedItem(s), recordLastAttempt(GraphLastAttempt.of(s)))

  private def recordFailureItem(f: GraphLoadFailure): Either[StorageError, LedgerWrite] =
    write(f.runId, f.environment, f.runScope) { (existing, store, table) =>
      val note = GraphLoadRecord.noteOf(f)
      existing match
        case None =>
          val rec = GraphLoadRecord(
            f.runId,
            GraphLoadRecord.Target,
            GraphLoadRecord.Failed,
            f.environment,
            f.runScope,
            1L,
            1L,
            Some(note),
            None
          )
          create(store, table, rec)
        case Some(old) =>
          val set = note.attributes ++ Map(
            "status" -> AttrValue.S(GraphLoadRecord.Failed),
            "failureCount" -> AttrValue.n(old.failureCount + 1),
            "version" -> AttrValue.n(old.version + 1)
          )
          store
            .update(table, key(f.runId), set, versionIs(old.version))
            .map(r => (r, LedgerWrite.Updated))
    }

  private def recordLoadedItem(s: GraphLoadSuccess): Either[StorageError, LedgerWrite] =
    write(s.runId, s.environment, s.runScope) { (existing, store, table) =>
      existing match
        case Some(old) if old.status == GraphLoadRecord.Loaded =>
          Right((WriteResult.Applied(old.toItem), LedgerWrite.Unchanged))
        case None =>
          val rec = GraphLoadRecord(
            s.runId,
            GraphLoadRecord.Target,
            GraphLoadRecord.Loaded,
            s.environment,
            s.runScope,
            1L,
            0L,
            None,
            Some(s.at.toString)
          )
          create(store, table, rec)
        case Some(old) =>
          val set = Map[String, AttrValue](
            "status" -> AttrValue.S(GraphLoadRecord.Loaded),
            "lastLoadedAt" -> AttrValue.S(s.at.toString),
            "version" -> AttrValue.n(old.version + 1)
          )
          store
            .update(table, key(s.runId), set, versionIs(old.version))
            .map(r => (r, LedgerWrite.Updated))
    }

  /** The write-once put. When an earlier attempt of this very call was applied but its
    * acknowledgement was lost, the retry finds exactly this item: that is our own write, not a
    * conflict, and it is not counted twice.
    */
  private def create(
      store: DynamoStore,
      table: TableDef,
      rec: GraphLoadRecord
  ): Either[StorageError, (WriteResult, LedgerWrite)] =
    val item = rec.toItem
    store.putIfAbsent(table, item).map {
      case WriteResult.ConditionFailed(Some(held)) if held == item =>
        (WriteResult.Applied(item), LedgerWrite.Created)
      case other => (other, LedgerWrite.Created)
    }

  /** Writes the target's last-attempt item ([[GraphLastAttempt]]), conditionally and idempotently:
    *   - no item yet: `putIfAbsent`; our own earlier write whose acknowledgement was lost is found
    *     as exactly this item and is not a conflict;
    *   - the item already says this very attempt (same run, outcome, time, error and pointers):
    *     nothing is written (`Unchanged`), so a retried call is a no-op;
    *   - otherwise an `update` conditioned on `version = <the version just read>`, setting
    *     `version + 1`. A lost race is re-read and tried again, at most
    *     [[GraphLoadLedger.MaxAttempts]] times, then `StaleState`.
    * The table's scope item is verified first, like every other ledger write.
    */
  private def recordLastAttempt(a: GraphLastAttempt): Either[StorageError, LedgerWrite] =
    val store = new RetryingDynamoStore(ledger, retry)
    def attempt(n: Int): Either[StorageError, LedgerWrite] =
      for
        table <- layout.runLedgerTable
        existing <- GraphLastAttempt.get(store, layout)
        done <- existing match
          case None =>
            val item = a.copy(version = 1L).toItem
            store.putIfAbsent(table, item).map {
              case WriteResult.ConditionFailed(Some(held)) if held == item =>
                (WriteResult.Applied(item), LedgerWrite.Created)
              case other => (other, LedgerWrite.Created)
            }
          case Some(old) if a.sameAttempt(old) =>
            Right((WriteResult.Applied(old.toItem), LedgerWrite.Unchanged))
          case Some(old) =>
            val next = a.copy(version = old.version + 1)
            val set = next.toItem.attributes -- Vector(RunLedger.PartitionKey, RunLedger.SortKey)
            store.update(table, next.itemKey, set, versionIs(old.version)).map(r =>
              (r, LedgerWrite.Updated)
            )
        out <- done match
          case (WriteResult.Applied(_), kind) => Right(kind)
          case (WriteResult.ConditionFailed(_), _) if n < MaxAttempts => attempt(n + 1)
          case (WriteResult.ConditionFailed(_), _) =>
            Left(
              StorageError.StaleState(
                "run ledger last graph load attempt",
                "the version that was read",
                s"changed by another writer $MaxAttempts times"
              )
            )
      yield out
    for
      _ <- Either.cond(
        a.environment == layout.environment && a.runScope == layout.runScope,
        (),
        StorageError.ScopeMismatch(
          s"last graph load attempt of run ${a.attemptRunId}",
          s"${layout.environment.wire}/${layout.runScope.wire}",
          s"${a.environment.wire}/${a.runScope.wire}"
        )
      )
      _ <- LedgerScope.verifyOrClaim(store, layout)
      out <- attempt(1)
    yield out

  /** The target's latest recorded attempt, or `None`. A malformed stored item is an error. */
  def lastAttempt: Either[StorageError, Option[GraphLastAttempt]] =
    GraphLastAttempt.get(new RetryingDynamoStore(ledger, retry), layout)

  private def key(runId: String): ItemKey = ItemKey(runId, Some(SortKey))

  private def versionIs(v: Long): Condition =
    Condition.AttributeEquals("version", AttrValue.n(v))

  /** The record of `runId`'s graph load, or `None`. A malformed stored item is an error. */
  def get(runId: String): Either[StorageError, Option[GraphLoadRecord]] =
    GraphLoadLedger.get(new RetryingDynamoStore(ledger, retry), layout, runId)

  /** Verifies the table's scope, then reads, decides and writes, re-reading when a racing writer
    * won. `step` gets the record as read and returns the write result with what it means.
    */
  private def write(runId: String, env: DeploymentEnvironment, scope: RunScope)(
      step: (
          Option[GraphLoadRecord],
          DynamoStore,
          TableDef
      ) => Either[StorageError, (WriteResult, LedgerWrite)]
  ): Either[StorageError, LedgerWrite] =
    val store = new RetryingDynamoStore(ledger, retry)
    def attempt(n: Int): Either[StorageError, LedgerWrite] =
      for
        table <- layout.runLedgerTable
        existing <- GraphLoadLedger.get(store, layout, runId)
        _ <- sameScope(existing, env, scope)
        done <- step(existing, store, table)
        out <- done match
          case (WriteResult.Applied(_), kind) => Right(kind)
          case (WriteResult.ConditionFailed(_), _) if n < MaxAttempts => attempt(n + 1)
          case (WriteResult.ConditionFailed(_), _) =>
            Left(
              StorageError.StaleState(
                s"run ledger graph load status of $runId",
                "the version that was read",
                s"changed by another writer $MaxAttempts times"
              )
            )
      yield out
    for
      _ <- Either.cond(
        env == layout.environment && scope == layout.runScope,
        (),
        StorageError.ScopeMismatch(
          s"run $runId",
          s"${layout.environment.wire}/${layout.runScope.wire}",
          s"${env.wire}/${scope.wire}"
        )
      )
      _ <- Either.cond(
        RunId.isValid(runId),
        (),
        StorageError.InvalidArgument(s"malformed run ID ${ObjectStoreRules.show(runId)}")
      )
      _ <- LedgerScope.verifyOrClaim(store, layout)
      out <- attempt(1)
    yield out

  private def sameScope(
      existing: Option[GraphLoadRecord],
      env: DeploymentEnvironment,
      scope: RunScope
  ): Either[StorageError, Unit] =
    existing match
      case Some(r) if r.environment != env || r.runScope != scope =>
        Left(
          StorageError.ScopeMismatch(
            s"graph load status of run ${r.runId}",
            s"${env.wire}/${scope.wire}",
            s"${r.environment.wire}/${r.runScope.wire}"
          )
        )
      case _ => Right(())
