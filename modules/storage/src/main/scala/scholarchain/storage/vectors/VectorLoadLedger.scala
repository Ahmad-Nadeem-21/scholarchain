package scholarchain.storage.vectors

import java.time.Instant

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.ids.RunId
import scholarchain.core.model.RunScope
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{
  AttrValue,
  Condition,
  DynamoItem,
  DynamoStore,
  ItemKey,
  LedgerLayout,
  LedgerResult,
  LedgerScope,
  LedgerWrite,
  RetryPolicy,
  RetryingDynamoStore,
  RunLedger,
  TableDef,
  WriteResult
}
import scholarchain.storage.s3.ObjectStoreRules

/** What the ledger knows about the shared current-run pointer at one moment. */
enum VectorPointerState:
  /** The deployment had no pointer: no load had completed. */
  case Absent

  /** The pointer: the run it names and its generation. */
  case Known(runId: String, generation: Long)

  /** The pointer could not be read when the record was made; it says nothing about the indexes. */
  case Unknown

object VectorPointerState:
  def of(p: Option[VectorRunPointer]): VectorPointerState =
    p.fold[VectorPointerState](Absent)(x => Known(x.runId, x.generation))

  /** `none`, `unknown`, or `<run ID>@<generation>` (run IDs contain no `@`). */
  def encode(s: VectorPointerState): String = s match
    case Absent => "none"
    case Unknown => "unknown"
    case Known(r, g) => s"$r@$g"

  def decode(text: String): Option[VectorPointerState] = text match
    case "none" => Some(Absent)
    case "unknown" => Some(Unknown)
    case other =>
      other.split("@", -1) match
        case Array(r, g)
            if RunId.isValid(r) && g.nonEmpty && g.forall(_.isDigit) && g.length < 17 =>
          Some(Known(r, g.toLong))
        case _ => None

/** How a record states the shared pointer: one string attribute. */
object VectorPointerAttribute:
  def attribute(p: VectorPointerState): AttrValue = AttrValue.S(VectorPointerState.encode(p))

  def read(
      name: String,
      item: DynamoItem,
      problems: scala.collection.mutable.Builder[String, Vector[String]]
  ): VectorPointerState =
    item.attributes.get(name) match
      case Some(AttrValue.S(s)) =>
        VectorPointerState.decode(s) match
          case Some(state) => state
          case None => problems += s"$name: is not a pointer state"; VectorPointerState.Unknown
      case Some(_) => problems += s"$name: must be a string"; VectorPointerState.Unknown
      case None => problems += s"$name: is missing"; VectorPointerState.Unknown

/** A failed vector load: it started to write (a put, or the pointer advance) and stopped. A load
  * refused before that wrote nothing and is not recorded.
  *
  * @param failedStep
  *   short ASCII step name: `put-<index>-batch-<n>`, `advance-pointer` or `rejected-vectors`
  * @param rejectedVectors
  *   vectors that were not written (decoder, metadata, embedding and put rejections together)
  * @param pointerBefore
  *   the shared pointer the load read before the inventories
  * @param pointerAfter
  *   the shared pointer as it stands after the failure (read once, `Unknown` when that read
  *   failed). After a failure before the advance it equals `pointerBefore`: all five indexes stay
  *   served from the previous run.
  */
final case class VectorLoadFailure(
    runId: String,
    environment: DeploymentEnvironment,
    runScope: RunScope,
    failedStep: String,
    error: StorageError,
    rejectedVectors: Int,
    at: Instant,
    pointerBefore: VectorPointerState,
    pointerAfter: VectorPointerState,
    retries: Int = 0,
    queueRedeliveries: Int = 0
)

/** A completed vector load: the shared pointer is, or already was, this run. */
final case class VectorLoadSuccess(
    runId: String,
    environment: DeploymentEnvironment,
    runScope: RunScope,
    rejectedVectors: Int,
    at: Instant,
    pointerBefore: VectorPointerState,
    pointerAfter: VectorPointerState,
    retries: Int = 0,
    queueRedeliveries: Int = 0
)

/** What a vector load has to tell the RunLedger (D-38 item 3, the pattern of D-33 and D-34 item 4).
  * The loader holds this port, never a DynamoDB store.
  *
  * Why: a failed load leaves the index in a state a reader of the previous run cannot see. The load
  * overwrites the metadata of reused vectors, including their `runId`, so after a failure the
  * vectors that were rewritten no longer carry the previous run's ID. The ledger makes that
  * visible: which run, which step, which error, and the shared pointer that stayed current.
  */
trait VectorLoadLedger:
  /** Called at most once per failed load. Writes the run's status item and the target's
    * last-attempt item.
    */
  def recordFailure(failure: VectorLoadFailure): LedgerResult

  /** Called once per completed load. Writes the same two items. */
  def recordLoaded(loaded: VectorLoadSuccess): LedgerResult

object VectorLoadLedger:
  /** Sort key of a run's vector load status item. `#` cannot occur in the other sort values
    * (`run-record`, `scope`), and the Neptune item is `load#neptune`.
    */
  val SortKey: String = "load#s3vectors"

  val Target: String = "s3vectors"

  /** Tries per ledger call when a racing writer changes the item between our read and write. */
  val MaxAttempts: Int = 3

  /** A ledger that records nothing, for TESTS ONLY. The loader takes a ledger as a required
    * constructor parameter with no default (D-34 F2 pattern), so a composition root has to name
    * one; naming this object is a visible statement that failed loads are recorded nowhere. The
    * loader then says so in its outcome. Production wiring passes a [[DynamoVectorLoadLedger]].
    */
  val NoVectorLedgerForTests: VectorLoadLedger = new VectorLoadLedger:
    def recordFailure(failure: VectorLoadFailure): LedgerResult = LedgerResult.Nothing
    def recordLoaded(loaded: VectorLoadSuccess): LedgerResult = LedgerResult.Nothing

/** The latest error of a run's vector load. */
final case class VectorLoadFailureNote(
    step: String,
    errorClass: String,
    message: String,
    at: String
):
  def attributes: Map[String, AttrValue] =
    import AttrValue.S
    Map(
      "lastFailedStep" -> S(step),
      "lastErrorClass" -> S(errorClass),
      "lastErrorMessage" -> S(message),
      "lastFailedAt" -> S(at)
    )

/** The status of one run's vector load, as stored in the RunLedger table: partition `runId = <run
  * ID>`, sort key `load#s3vectors`. The partition already holds the run record and, for a run
  * loaded into Neptune, `load#neptune`, so a run's whole story is one Query. No new table, no
  * index, no TTL (a failed load is audit data, law 6).
  *
  * @param status
  *   `FAILED` or `LOADED` (the last thing that happened to the run)
  * @param version
  *   1 for the first write, +1 for each change: the optimistic-lock token of every update
  * @param failureCount
  *   failed loads recorded for this run; never decreases
  * @param rejectedVectors
  *   vectors the latest recorded load did not write
  * @param retries
  *   transient faults the latest recorded load retried (store, embedder, queue and pointer calls;
  *   Phase 8 D-04 item 5). Replaced by each recorded load, like `rejectedVectors`
  * @param queueRedeliveries
  *   embedding work messages the latest recorded load received for the second time or later
  */
final case class VectorLoadRecord(
    runId: String,
    status: String,
    environment: DeploymentEnvironment,
    runScope: RunScope,
    version: Long,
    failureCount: Long,
    rejectedVectors: Long,
    lastFailure: Option[VectorLoadFailureNote],
    lastLoadedAt: Option[String],
    pointerBefore: VectorPointerState,
    pointerAfter: VectorPointerState,
    retries: Long = 0L,
    queueRedeliveries: Long = 0L
):
  def toItem: DynamoItem =
    import AttrValue.S
    val base = Map[String, AttrValue](
      RunLedger.PartitionKey -> S(runId),
      RunLedger.SortKey -> S(VectorLoadLedger.SortKey),
      "recordVersion" -> S(VectorLoadRecord.Version),
      "target" -> S(VectorLoadLedger.Target),
      "status" -> S(status),
      "environment" -> S(environment.wire),
      "runScope" -> S(runScope.wire),
      "version" -> AttrValue.n(version),
      "failureCount" -> AttrValue.n(failureCount),
      "rejectedVectors" -> AttrValue.n(rejectedVectors),
      "retries" -> AttrValue.n(retries),
      "queueRedeliveries" -> AttrValue.n(queueRedeliveries),
      "pointerBefore" -> VectorPointerAttribute.attribute(pointerBefore),
      "pointerAfter" -> VectorPointerAttribute.attribute(pointerAfter)
    )
    DynamoItem(
      base ++ lastFailure.fold(Map.empty[String, AttrValue])(_.attributes) ++
        lastLoadedAt.fold(Map.empty[String, AttrValue])(t => Map("lastLoadedAt" -> S(t)))
    )

object VectorLoadFailureNote:
  val Names: Vector[String] =
    Vector("lastFailedStep", "lastErrorClass", "lastErrorMessage", "lastFailedAt")

  def of(f: VectorLoadFailure): VectorLoadFailureNote =
    val errorClass = f.error match
      case p: Product => p.productPrefix
      case null => "null"
    VectorLoadFailureNote(
      StorageError.ascii(f.failedStep).take(64),
      errorClass,
      StorageError.ascii(f.error.message).take(VectorLoadRecord.MaxMessage),
      f.at.toString
    )

/** Shared strict reading of ledger items: every problem is collected, none is skipped. */
private final class StrictItem(item: DynamoItem):
  val problems: scala.collection.mutable.Builder[String, Vector[String]] = Vector.newBuilder[String]
  private def show(s: String) = ObjectStoreRules.show(s)

  def text(name: String): String = item.attributes.get(name) match
    case Some(AttrValue.S(s)) if s.trim.nonEmpty => s
    case Some(AttrValue.S(_)) => problems += s"$name: is blank"; ""
    case Some(_) => problems += s"$name: must be a string"; ""
    case None => problems += s"$name: is missing"; ""

  def optional(name: String): Option[String] = item.attributes.get(name) match
    case Some(AttrValue.NullValue) => None
    case Some(_) => Some(text(name))
    case None => problems += s"$name: is missing"; None

  def whole(name: String, min: Long): Long = item.attributes.get(name) match
    case Some(AttrValue.N(d)) if d.isWhole && d >= min && d.isValidLong => d.toLong
    case Some(_) => problems += s"$name: must be a whole number of at least $min"; min
    case None => problems += s"$name: is missing"; min

  def unknown(allowed: Set[String]): Unit =
    item.attributes.keys.toVector.filterNot(allowed.contains).sorted.foreach(k =>
      problems += s"${show(k)}: unknown attribute"
    )

  def environment(name: String): DeploymentEnvironment =
    val t = text(name)
    DeploymentEnvironment.values.find(_.wire == t) match
      case Some(e) => e
      case None =>
        if t.nonEmpty then problems += s"$name: ${show(t)} is not a deployment environment"
        DeploymentEnvironment.Dev

  def scope(name: String): RunScope =
    val t = text(name)
    RunScope.parse(t) match
      case Right(s) => s
      case Left(_) =>
        if t.nonEmpty then problems += s"$name: ${show(t)} is not bounded or full"
        RunScope.Bounded

  def must(ok: Boolean, problem: => String): Unit = if !ok then problems += problem
  def result: Vector[String] = problems.result()

object VectorLoadRecord:
  val Version: String = "dynamodb-vector-load-status-v3"
  val Failed: String = "FAILED"
  val Loaded: String = "LOADED"

  /** Longest error message kept (ASCII). */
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
    "rejectedVectors",
    "retries",
    "queueRedeliveries",
    "pointerBefore",
    "pointerAfter",
    "lastLoadedAt"
  ) ++ VectorLoadFailureNote.Names

  /** Strict: the exact attributes `toItem` writes. */
  def fromItem(item: DynamoItem): Either[StorageError, VectorLoadRecord] =
    val s = new StrictItem(item)
    s.unknown(Names)
    val runId = s.text(RunLedger.PartitionKey)
    val sk = s.text(RunLedger.SortKey)
    val recordVersion = s.text("recordVersion")
    val target = s.text("target")
    val status = s.text("status")
    val env = s.environment("environment")
    val scope = s.scope("runScope")
    val version = s.whole("version", 1)
    val failureCount = s.whole("failureCount", 0)
    val rejected = s.whole("rejectedVectors", 0)
    val retries = s.whole("retries", 0)
    val redeliveries = s.whole("queueRedeliveries", 0)
    val before = VectorPointerAttribute.read("pointerBefore", item, s.problems)
    val after = VectorPointerAttribute.read("pointerAfter", item, s.problems)
    s.must(sk.isEmpty || sk == VectorLoadLedger.SortKey, s"sk: is not ${VectorLoadLedger.SortKey}")
    s.must(recordVersion.isEmpty || recordVersion == Version, s"recordVersion: is not $Version")
    s.must(runId.isEmpty || RunId.isValid(runId), "runId: malformed")
    s.must(
      target.isEmpty || target == VectorLoadLedger.Target,
      s"target: is not ${VectorLoadLedger.Target}"
    )
    s.must(
      status.isEmpty || status == Failed || status == Loaded,
      s"status: is not $Failed or $Loaded"
    )
    val present = VectorLoadFailureNote.Names.filter(item.attributes.contains)
    val failure =
      if present.isEmpty then
        s.must(failureCount == 0, "failureCount: is positive but no failure is recorded")
        None
      else if present.size != VectorLoadFailureNote.Names.size then
        s.problems += "lastFailure: incomplete"
        None
      else
        s.must(failureCount >= 1, "failureCount: a failure is recorded but the count is 0")
        Some(
          VectorLoadFailureNote(
            s.text("lastFailedStep"),
            s.text("lastErrorClass"),
            s.text("lastErrorMessage"),
            s.text("lastFailedAt")
          )
        )
    val loadedAt = item.attributes.get("lastLoadedAt").map(_ => s.text("lastLoadedAt"))
    s.must(status != Loaded || loadedAt.isDefined, "lastLoadedAt: is missing for a LOADED status")
    s.must(status != Failed || failure.isDefined, "lastFailedStep: is missing for a FAILED status")
    val found = s.result
    if found.nonEmpty then Left(StorageError.Invalid("dynamodb vector load status", found))
    else
      Right(
        VectorLoadRecord(
          runId,
          status,
          env,
          scope,
          version,
          failureCount,
          rejected,
          failure,
          loadedAt,
          before,
          after,
          retries,
          redeliveries
        )
      )

  def get(
      store: DynamoStore,
      layout: LedgerLayout,
      runId: String
  ): Either[StorageError, Option[VectorLoadRecord]] =
    for
      table <- layout.runLedgerTable
      _ <- Either.cond(
        RunId.isValid(runId),
        (),
        StorageError.InvalidArgument(s"malformed run ID ${ObjectStoreRules.show(runId)}")
      )
      found <- store.get(table, ItemKey(runId, Some(VectorLoadLedger.SortKey)))
      record <- found match
        case None => Right(None)
        case Some(item) => fromItem(item).map(Some(_))
    yield record

/** The latest vector load attempt of one target (D-34 item 4, Q2 pattern). Keyed by the TARGET, not
  * the run: partition `runId = "scholarchain-target"`, sort key
  * `last-attempt#s3vectors#<environment># <run scope>`. One item that every recorded attempt
  * replaces, so a failed load of run B is found from the deployment whose shared pointer still
  * names run A. Under concurrent loads (out of scope: one load per (environment, runScope) at a
  * time, D-35) it is the last ledger writer's attempt; compare its `at` with the per-run items'
  * timestamps to find the latest attempt.
  */
final case class VectorLastAttempt(
    environment: DeploymentEnvironment,
    runScope: RunScope,
    version: Long,
    attemptRunId: String,
    outcome: String,
    at: String,
    failedStep: Option[String],
    errorClass: Option[String],
    rejectedVectors: Long,
    pointerBefore: VectorPointerState,
    pointerAfter: VectorPointerState,
    retries: Long = 0L,
    queueRedeliveries: Long = 0L
):
  def itemKey: ItemKey =
    ItemKey(RunLedger.TargetPartition, Some(VectorLastAttempt.sortKey(environment, runScope)))

  def toItem: DynamoItem =
    import AttrValue.{NullValue, S}
    DynamoItem(
      Map[String, AttrValue](
        RunLedger.PartitionKey -> S(RunLedger.TargetPartition),
        RunLedger.SortKey -> S(VectorLastAttempt.sortKey(environment, runScope)),
        "recordVersion" -> S(VectorLastAttempt.Version),
        "target" -> S(VectorLoadLedger.Target),
        "environment" -> S(environment.wire),
        "runScope" -> S(runScope.wire),
        "version" -> AttrValue.n(version),
        "attemptRunId" -> S(attemptRunId),
        "outcome" -> S(outcome),
        "at" -> S(at),
        "failedStep" -> failedStep.fold[AttrValue](NullValue)(S(_)),
        "errorClass" -> errorClass.fold[AttrValue](NullValue)(S(_)),
        "rejectedVectors" -> AttrValue.n(rejectedVectors),
        "retries" -> AttrValue.n(retries),
        "queueRedeliveries" -> AttrValue.n(queueRedeliveries),
        "pointerBefore" -> VectorPointerAttribute.attribute(pointerBefore),
        "pointerAfter" -> VectorPointerAttribute.attribute(pointerAfter)
      )
    )

  /** The same attempt whatever the version and, for an unchanged rerun, whatever the time: a LOADED
    * attempt that moved no pointer, of a run the record already says was loaded and left the
    * pointer as it was.
    */
  def sameAttempt(other: VectorLastAttempt): Boolean =
    copy(version = other.version) == other ||
      (outcome == VectorLoadRecord.Loaded && pointerBefore == pointerAfter &&
        other.outcome == VectorLoadRecord.Loaded && other.attemptRunId == attemptRunId &&
        other.pointerAfter == pointerAfter)

object VectorLastAttempt:
  val Version: String = "dynamodb-vector-last-attempt-v3"

  def sortKey(environment: DeploymentEnvironment, runScope: RunScope): String =
    s"last-attempt#${VectorLoadLedger.Target}#${environment.wire}#${runScope.wire}"

  def of(f: VectorLoadFailure): VectorLastAttempt =
    val note = VectorLoadFailureNote.of(f)
    VectorLastAttempt(
      f.environment,
      f.runScope,
      1L,
      f.runId,
      VectorLoadRecord.Failed,
      note.at,
      Some(note.step),
      Some(note.errorClass),
      f.rejectedVectors.toLong,
      f.pointerBefore,
      f.pointerAfter,
      f.retries.toLong,
      f.queueRedeliveries.toLong
    )

  def of(s: VectorLoadSuccess): VectorLastAttempt =
    VectorLastAttempt(
      s.environment,
      s.runScope,
      1L,
      s.runId,
      VectorLoadRecord.Loaded,
      s.at.toString,
      None,
      None,
      s.rejectedVectors.toLong,
      s.pointerBefore,
      s.pointerAfter,
      s.retries.toLong,
      s.queueRedeliveries.toLong
    )

  private val Names: Set[String] = Set(
    RunLedger.PartitionKey,
    RunLedger.SortKey,
    "recordVersion",
    "target",
    "environment",
    "runScope",
    "version",
    "attemptRunId",
    "outcome",
    "at",
    "failedStep",
    "errorClass",
    "rejectedVectors",
    "retries",
    "queueRedeliveries",
    "pointerBefore",
    "pointerAfter"
  )

  def get(
      store: DynamoStore,
      layout: LedgerLayout
  ): Either[StorageError, Option[VectorLastAttempt]] =
    for
      table <- layout.runLedgerTable
      found <- store.get(
        table,
        ItemKey(RunLedger.TargetPartition, Some(sortKey(layout.environment, layout.runScope)))
      )
      record <- found match
        case None => Right(None)
        case Some(item) =>
          fromItem(item).flatMap { r =>
            if r.environment != layout.environment || r.runScope != layout.runScope then
              Left(
                StorageError.ScopeMismatch(
                  "vector last load attempt",
                  s"${layout.environment.wire}/${layout.runScope.wire}",
                  s"${r.environment.wire}/${r.runScope.wire}"
                )
              )
            else Right(Some(r))
          }
    yield record

  /** Strict: the exact attributes `toItem` writes. */
  def fromItem(item: DynamoItem): Either[StorageError, VectorLastAttempt] =
    val s = new StrictItem(item)
    s.unknown(Names)
    val partition = s.text(RunLedger.PartitionKey)
    val sk = s.text(RunLedger.SortKey)
    val recordVersion = s.text("recordVersion")
    val target = s.text("target")
    val env = s.environment("environment")
    val scope = s.scope("runScope")
    val version = s.whole("version", 1)
    val runId = s.text("attemptRunId")
    val outcome = s.text("outcome")
    val at = s.text("at")
    val step = s.optional("failedStep")
    val errorClass = s.optional("errorClass")
    val rejected = s.whole("rejectedVectors", 0)
    val retries = s.whole("retries", 0)
    val redeliveries = s.whole("queueRedeliveries", 0)
    val before = VectorPointerAttribute.read("pointerBefore", item, s.problems)
    val after = VectorPointerAttribute.read("pointerAfter", item, s.problems)
    s.must(
      partition.isEmpty || partition == RunLedger.TargetPartition,
      s"runId: is not ${RunLedger.TargetPartition}"
    )
    s.must(recordVersion.isEmpty || recordVersion == Version, s"recordVersion: is not $Version")
    s.must(
      target.isEmpty || target == VectorLoadLedger.Target,
      s"target: is not ${VectorLoadLedger.Target}"
    )
    s.must(runId.isEmpty || RunId.isValid(runId), "attemptRunId: malformed")
    s.must(
      outcome.isEmpty || outcome == VectorLoadRecord.Failed || outcome == VectorLoadRecord.Loaded,
      "outcome: is not FAILED or LOADED"
    )
    s.must(
      outcome != VectorLoadRecord.Failed || (step.isDefined && errorClass.isDefined),
      "failedStep: a FAILED attempt needs failedStep and errorClass"
    )
    s.must(
      outcome != VectorLoadRecord.Loaded || (step.isEmpty && errorClass.isEmpty),
      "failedStep: a LOADED attempt has no failedStep or errorClass"
    )
    s.must(sk.isEmpty || sk == sortKey(env, scope), s"sk: is not ${sortKey(env, scope)}")
    val found = s.result
    if found.nonEmpty then Left(StorageError.Invalid("dynamodb vector last load attempt", found))
    else
      Right(
        VectorLastAttempt(
          env,
          scope,
          version,
          runId,
          outcome,
          at,
          step,
          errorClass,
          rejected,
          before,
          after,
          retries,
          redeliveries
        )
      )

/** The ledger kept in the RunLedger table: [[VectorLoadRecord]] per run and [[VectorLastAttempt]]
  * per target. It adds two sort-key values to the existing layout and changes nothing else.
  *
  * Write rules (all conditional, none unconditional, none deleting): the first record is a
  * `putIfAbsent`; every later change is an `update` conditioned on `version = <the version just
  * read>` and setting `version + 1`, so two writers cannot both win and a lost acknowledgement is
  * recognised ([[RetryingDynamoStore]]). A lost race is re-read and tried again, at most
  * [[VectorLoadLedger.MaxAttempts]] times in all, then `StaleState`. The table's scope item is
  * checked (and written when absent, conditionally) before the first write, so a record can never
  * land in a table of another environment or run scope. Both items are attempted whatever the other
  * did, and [[LedgerResult]] reports each.
  *
  * Idempotency: recording `LOADED` for a run whose item already says `LOADED` writes nothing, and a
  * LOADED attempt that moved no pointer and repeats the stored one writes nothing either, so an
  * unchanged rerun makes no ledger write. A failure is an event, not a state: each failed load
  * increments `failureCount` and replaces `lastFailure`.
  */
final class DynamoVectorLoadLedger(
    ledger: DynamoStore,
    layout: LedgerLayout,
    retry: RetryPolicy = RetryPolicy.Default
) extends VectorLoadLedger:
  import VectorLoadLedger.{MaxAttempts, SortKey}

  private enum Decision:
    case Nothing
    case Create(item: DynamoItem)
    case Change(set: Map[String, AttrValue])

  def recordFailure(f: VectorLoadFailure): LedgerResult =
    if f == null || f.error == null then
      LedgerResult.failed(StorageError.InvalidArgument("a failure record is missing"))
    else
      LedgerResult(
        runItem(f.runId, f.environment, f.runScope)(existing => failureDecision(f, existing)),
        lastAttempt(VectorLastAttempt.of(f))
      )

  def recordLoaded(s: VectorLoadSuccess): LedgerResult =
    if s == null then LedgerResult.failed(StorageError.InvalidArgument("a load record is missing"))
    else
      LedgerResult(
        runItem(s.runId, s.environment, s.runScope)(existing => loadedDecision(s, existing)),
        lastAttempt(VectorLastAttempt.of(s))
      )

  private def failureDecision(f: VectorLoadFailure, existing: Option[VectorLoadRecord]): Decision =
    val note = VectorLoadFailureNote.of(f)
    existing match
      case None =>
        Decision.Create(
          VectorLoadRecord(
            f.runId,
            VectorLoadRecord.Failed,
            f.environment,
            f.runScope,
            1L,
            1L,
            f.rejectedVectors.toLong,
            Some(note),
            None,
            f.pointerBefore,
            f.pointerAfter,
            f.retries.toLong,
            f.queueRedeliveries.toLong
          ).toItem
        )
      case Some(old) =>
        Decision.Change(
          note.attributes ++ Map(
            "status" -> AttrValue.S(VectorLoadRecord.Failed),
            "failureCount" -> AttrValue.n(old.failureCount + 1),
            "rejectedVectors" -> AttrValue.n(f.rejectedVectors.toLong),
            "retries" -> AttrValue.n(f.retries.toLong),
            "queueRedeliveries" -> AttrValue.n(f.queueRedeliveries.toLong),
            "pointerBefore" -> VectorPointerAttribute.attribute(f.pointerBefore),
            "pointerAfter" -> VectorPointerAttribute.attribute(f.pointerAfter),
            "version" -> AttrValue.n(old.version + 1)
          )
        )

  private def loadedDecision(s: VectorLoadSuccess, existing: Option[VectorLoadRecord]): Decision =
    existing match
      case Some(old) if old.status == VectorLoadRecord.Loaded => Decision.Nothing
      case None =>
        Decision.Create(
          VectorLoadRecord(
            s.runId,
            VectorLoadRecord.Loaded,
            s.environment,
            s.runScope,
            1L,
            0L,
            s.rejectedVectors.toLong,
            None,
            Some(s.at.toString),
            s.pointerBefore,
            s.pointerAfter,
            s.retries.toLong,
            s.queueRedeliveries.toLong
          ).toItem
        )
      case Some(old) =>
        Decision.Change(
          Map(
            "status" -> AttrValue.S(VectorLoadRecord.Loaded),
            "lastLoadedAt" -> AttrValue.S(s.at.toString),
            "rejectedVectors" -> AttrValue.n(s.rejectedVectors.toLong),
            "retries" -> AttrValue.n(s.retries.toLong),
            "queueRedeliveries" -> AttrValue.n(s.queueRedeliveries.toLong),
            "pointerBefore" -> VectorPointerAttribute.attribute(s.pointerBefore),
            "pointerAfter" -> VectorPointerAttribute.attribute(s.pointerAfter),
            "version" -> AttrValue.n(old.version + 1)
          )
        )

  private def sameScope(
      expectedEnv: DeploymentEnvironment,
      expectedScope: RunScope,
      what: String
  ): Either[StorageError, Unit] =
    Either.cond(
      expectedEnv == layout.environment && expectedScope == layout.runScope,
      (),
      StorageError.ScopeMismatch(
        what,
        s"${layout.environment.wire}/${layout.runScope.wire}",
        s"${expectedEnv.wire}/${expectedScope.wire}"
      )
    )

  private def runItem(runId: String, env: DeploymentEnvironment, scope: RunScope)(
      decide: Option[VectorLoadRecord] => Decision
  ): Either[StorageError, LedgerWrite] =
    val store = new RetryingDynamoStore(ledger, retry)
    for
      _ <- sameScope(env, scope, s"run $runId")
      _ <- Either.cond(
        RunId.isValid(runId),
        (),
        StorageError.InvalidArgument(s"malformed run ID ${ObjectStoreRules.show(runId)}")
      )
      _ <- LedgerScope.verifyOrClaim(store, layout)
      table <- layout.runLedgerTable
      out <- versioned[VectorLoadRecord](
        store,
        table,
        ItemKey(runId, Some(SortKey)),
        s"run ledger vector load status of $runId",
        item => VectorLoadRecord.fromItem(item),
        _.version,
        old =>
          old match
            case Some(r) if r.environment != env || r.runScope != scope =>
              None
            case _ => Some(decide(old))
      )
    yield out

  private def lastAttempt(a: VectorLastAttempt): Either[StorageError, LedgerWrite] =
    val store = new RetryingDynamoStore(ledger, retry)
    for
      _ <-
        sameScope(a.environment, a.runScope, s"last vector load attempt of run ${a.attemptRunId}")
      _ <- LedgerScope.verifyOrClaim(store, layout)
      table <- layout.runLedgerTable
      out <- versioned[VectorLastAttempt](
        store,
        table,
        a.itemKey,
        "run ledger last vector load attempt",
        item => VectorLastAttempt.fromItem(item),
        _.version,
        {
          case None => Some(Decision.Create(a.copy(version = 1L).toItem))
          case Some(old) if a.sameAttempt(old) => Some(Decision.Nothing)
          case Some(old) =>
            val next = a.copy(version = old.version + 1)
            Some(
              Decision.Change(
                next.toItem.attributes -- Vector(RunLedger.PartitionKey, RunLedger.SortKey)
              )
            )
        }
      )
    yield out

  /** Reads the item, decides, and writes conditionally. `None` from `decide` means the stored item
    * belongs to another scope: refused. A lost race is re-read, at most [[MaxAttempts]] times.
    */
  private def versioned[A](
      store: DynamoStore,
      table: TableDef,
      key: ItemKey,
      what: String,
      read: DynamoItem => Either[StorageError, A],
      version: A => Long,
      decide: Option[A] => Option[Decision]
  ): Either[StorageError, LedgerWrite] =
    def attempt(n: Int): Either[StorageError, LedgerWrite] =
      for
        found <- store.get(table, key)
        existing <- found match
          case None => Right(None)
          case Some(item) => read(item).map(Some(_))
        decision <- decide(existing).toRight[StorageError](
          StorageError.ScopeMismatch(
            what,
            s"${layout.environment.wire}/${layout.runScope.wire}",
            "another scope"
          )
        )
        written <- decision match
          case Decision.Nothing => Right(Some(LedgerWrite.Unchanged))
          case Decision.Create(item) =>
            store.putIfAbsent(table, item).map {
              case WriteResult.Applied(_) => Some(LedgerWrite.Created)
              // our own earlier write whose acknowledgement was lost
              case WriteResult.ConditionFailed(Some(held)) if held == item =>
                Some(LedgerWrite.Created)
              case WriteResult.ConditionFailed(_) => None
            }
          case Decision.Change(set) =>
            existing match
              case None => Right(None)
              case Some(old) =>
                store
                  .update(
                    table,
                    key,
                    set,
                    Condition.AttributeEquals("version", AttrValue.n(version(old)))
                  )
                  .map {
                    case WriteResult.Applied(_) => Some(LedgerWrite.Updated)
                    case WriteResult.ConditionFailed(_) => None
                  }
        out <- written match
          case Some(w) => Right(w)
          case None if n < MaxAttempts => attempt(n + 1)
          case None =>
            Left(
              StorageError.StaleState(
                what,
                "the version that was read",
                s"changed by another writer $MaxAttempts times"
              )
            )
      yield out
    attempt(1)

  /** The record of `runId`'s vector load, or `None`. */
  def get(runId: String): Either[StorageError, Option[VectorLoadRecord]] =
    VectorLoadRecord.get(new RetryingDynamoStore(ledger, retry), layout, runId)

  /** The target's latest recorded attempt, or `None`. */
  def latestAttempt: Either[StorageError, Option[VectorLastAttempt]] =
    VectorLastAttempt.get(new RetryingDynamoStore(ledger, retry), layout)
