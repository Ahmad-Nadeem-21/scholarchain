package scholarchain.storage.dynamodb

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.ids.RunId
import scholarchain.core.model.RunScope
import scholarchain.storage.{PointerBounds, StorageError}
import scholarchain.storage.s3.ObjectStoreRules

/** The graph's current-run pointer as a ledger record states it (D-34 item 4). The ledger port
  * lives in the DynamoDB package and does not import the graph types, so the pointer is copied into
  * this small value: the run, the monotonic generation and the window set. The load token is not
  * kept; the generation already identifies the pointer.
  */
enum PointerSnapshot:
  /** The graph had no pointer. */
  case Absent

  /** The graph's pointer. */
  case Known(runId: String, generation: Long, windows: Vector[String])

  /** The pointer could not be read when the record was made. It says nothing about the graph. */
  case Unknown

object PointerSnapshot:
  private val Absentee = "none"
  private val Present = "present"
  private val Unreadable = "unknown"

  private def parts(prefix: String): (String, String, String, String) =
    (prefix + "State", prefix + "RunId", prefix + "Generation", prefix + "Windows")

  private def names(prefix: String): Vector[String] =
    val (a, b, c, d) = parts(prefix)
    Vector(a, b, c, d)

  /** The four attributes of a snapshot; all are always present (null when not applicable), so an
    * update can overwrite them without removing any attribute (the store has no removal).
    */
  private[dynamodb] def attributes(prefix: String, p: PointerSnapshot): Map[String, AttrValue] =
    import AttrValue.{NullValue, S}
    val (state, run, generation, windows) = parts(prefix)
    p match
      case Absent =>
        Map(state -> S(Absentee), run -> NullValue, generation -> NullValue, windows -> NullValue)
      case Unknown =>
        Map(state -> S(Unreadable), run -> NullValue, generation -> NullValue, windows -> NullValue)
      case Known(r, g, ws) =>
        Map(
          state -> S(Present),
          run -> S(r),
          generation -> AttrValue.n(g),
          windows -> AttrValue.L(ws.map(S(_)))
        )

  private[dynamodb] def attributeNames(prefix: String): Vector[String] = names(prefix)

  /** Strict read of a snapshot; every problem is added to `problems`. */
  private[dynamodb] def read(
      prefix: String,
      item: DynamoItem,
      problems: scala.collection.mutable.Builder[String, Vector[String]]
  ): PointerSnapshot =
    import AttrValue.{NullValue, S}
    val (state, run, generation, windows) = parts(prefix)
    names(prefix).filterNot(item.attributes.contains).foreach(n => problems += s"$n: is missing")
    def get(n: String) = item.attributes.getOrElse(n, NullValue)
    def mustBeNull(n: String): Unit =
      if get(n) != NullValue then problems += s"$n: must be null unless $state is $Present"
    get(state) match
      case S(Absentee) =>
        Vector(run, generation, windows).foreach(mustBeNull)
        Absent
      case S(Unreadable) =>
        Vector(run, generation, windows).foreach(mustBeNull)
        Unknown
      case S(Present) =>
        val r = get(run) match
          case S(v) if RunId.isValid(v) => v
          case _ => problems += s"$run: must be a run ID"; ""
        val g = get(generation) match
          case AttrValue.N(d) if d.isWhole && d >= 1 && d.isValidLong =>
            val v = d.toLong
            PointerBounds.generationProblems(v).foreach(p => problems += s"$generation: $p")
            v
          case _ =>
            problems += s"$generation: must be a whole number of at least 1"
            0L
        val ws = get(windows) match
          case AttrValue.L(xs) if xs.forall(_.isInstanceOf[S]) =>
            val keys = xs.collect { case S(v) => v }
            PointerBounds.windowProblems(keys).foreach(p => problems += s"$windows: $p")
            keys
          case _ => problems += s"$windows: must be a list of strings"; Vector.empty[String]
        Known(r, g, ws)
      case _ =>
        problems += s"$state: must be $Absentee, $Present or $Unreadable"
        Unknown

/** The latest graph load attempt of one target (D-34 item 4, review-report-10-m1 Q2).
  *
  * The per-run item ([[GraphLoadRecord]]) is keyed by the run that was loaded, so someone who looks
  * at the graph's current pointer (run A) cannot find the failed load of run B from it. This item
  * is keyed by the TARGET instead: partition `runId = "scholarchain-target"` (the partition of the
  * table's scope item), sort key `last-attempt#neptune#<environment>#<run scope>`
  * ([[GraphLastAttempt.sortKey]]). It is one item per target that every recorded attempt replaces,
  * so a reader finds it with one `get` and sees what the latest attempt was, how it ended, and the
  * pointer (with its generation) before and after. It is additive: no new table, no index, no TTL
  * (it is audit data, law 6). History stays in the per-run items.
  *
  * Under concurrent loads (which are out of scope: one load per (environment, runScope) at a time,
  * until the Phase 12 lease) this item is the LAST LEDGER WRITER's attempt, not necessarily the
  * latest attempt by time: to find the latest attempt, compare its `at` with the timestamps of the
  * per-run items (D-35 Q-b).
  *
  * Only attempts that wrote data or moved the pointer are recorded, like the per-run item: a load
  * refused before it wrote anything hides nothing and leaves the item as it was.
  *
  * @param version
  *   1 for the first write, +1 for each change: the optimistic-lock token of every update
  * @param attemptRunId
  *   the run the latest attempt loaded
  * @param outcome
  *   `FAILED` or `LOADED`
  * @param at
  *   when the attempt ended (ISO-8601, UTC)
  * @param failedStep
  *   `upsert-batch-<n>-of-<total>` or `advance-pointer`; only for FAILED
  * @param errorClass
  *   the error's type name; only for FAILED
  */
final case class GraphLastAttempt(
    environment: DeploymentEnvironment,
    runScope: RunScope,
    version: Long,
    attemptRunId: String,
    outcome: String,
    at: String,
    failedStep: Option[String],
    errorClass: Option[String],
    pointerBefore: PointerSnapshot,
    pointerAfter: PointerSnapshot
):
  def itemKey: ItemKey = ItemKey(
    RunLedger.TargetPartition,
    Some(GraphLastAttempt.sortKey(environment, runScope))
  )

  def toItem: DynamoItem =
    import AttrValue.{NullValue, S}
    DynamoItem(
      Map[String, AttrValue](
        RunLedger.PartitionKey -> S(RunLedger.TargetPartition),
        RunLedger.SortKey -> S(GraphLastAttempt.sortKey(environment, runScope)),
        "recordVersion" -> S(GraphLastAttempt.Version),
        "target" -> S(GraphLastAttempt.Target),
        "environment" -> S(environment.wire),
        "runScope" -> S(runScope.wire),
        "version" -> AttrValue.n(version),
        "attemptRunId" -> S(attemptRunId),
        "outcome" -> S(outcome),
        "at" -> S(at),
        "failedStep" -> failedStep.fold[AttrValue](NullValue)(S(_)),
        "errorClass" -> errorClass.fold[AttrValue](NullValue)(S(_))
      ) ++ PointerSnapshot.attributes("pointerBefore", pointerBefore) ++
        PointerSnapshot.attributes("pointerAfter", pointerAfter)
    )

  /** The same attempt, whatever the version: what makes a retried call a no-op. A LOADED attempt
    * that moved nothing (the pointer before is the pointer after: the rerun of the current run) and
    * finds the record already saying that this run was loaded and left that pointer is also the
    * same attempt, whatever the time, so an unchanged rerun writes nothing.
    */
  def sameAttempt(other: GraphLastAttempt): Boolean =
    copy(version = other.version) == other ||
      (outcome == GraphLastAttempt.Loaded && pointerBefore == pointerAfter &&
        other.outcome == GraphLastAttempt.Loaded && other.attemptRunId == attemptRunId &&
        other.pointerAfter == pointerAfter)

object GraphLastAttempt:
  val Version: String = "dynamodb-graph-last-attempt-v1"
  val Target: String = "neptune"
  val Failed: String = GraphLoadRecord.Failed
  val Loaded: String = GraphLoadRecord.Loaded

  /** The sort key of a target's item. The table already belongs to one environment and run scope;
    * both are in the key too, so the item names the target it describes.
    */
  def sortKey(environment: DeploymentEnvironment, runScope: RunScope): String =
    s"last-attempt#$Target#${environment.wire}#${runScope.wire}"

  def of(f: GraphLoadFailure): GraphLastAttempt =
    val note = GraphLoadRecord.noteOf(f)
    GraphLastAttempt(
      f.environment,
      f.runScope,
      1L,
      f.runId,
      Failed,
      note.at,
      Some(note.step),
      Some(note.errorClass),
      f.pointerBefore,
      f.pointerAfter
    )

  def of(s: GraphLoadSuccess): GraphLastAttempt =
    GraphLastAttempt(
      s.environment,
      s.runScope,
      1L,
      s.runId,
      Loaded,
      s.at.toString,
      None,
      None,
      s.pointerBefore,
      s.pointerAfter
    )

  private val Names: Set[String] =
    Set(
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
      "errorClass"
    ) ++ PointerSnapshot.attributeNames("pointerBefore") ++
      PointerSnapshot.attributeNames("pointerAfter")

  /** The target's latest attempt record, strictly decoded, or `None`. The layout's environment and
    * run scope pick the key, and a stored item that names another scope is refused.
    */
  def get(
      store: DynamoStore,
      layout: LedgerLayout
  ): Either[StorageError, Option[GraphLastAttempt]] =
    for
      table <- layout.runLedgerTable
      key = ItemKey(
        RunLedger.TargetPartition,
        Some(sortKey(layout.environment, layout.runScope))
      )
      found <- store.get(table, key)
      record <- found match
        case None => Right(None)
        case Some(item) =>
          fromItem(item).flatMap { r =>
            if r.environment != layout.environment || r.runScope != layout.runScope then
              Left(
                StorageError.ScopeMismatch(
                  "graph last load attempt",
                  s"${layout.environment.wire}/${layout.runScope.wire}",
                  s"${r.environment.wire}/${r.runScope.wire}"
                )
              )
            else Right(Some(r))
          }
    yield record

  /** Strict: the exact attributes `toItem` writes. A missing, extra, mistyped or contradictory one
    * is refused with every problem listed.
    */
  def fromItem(item: DynamoItem): Either[StorageError, GraphLastAttempt] =
    val problems = Vector.newBuilder[String]
    def show(s: String) = ObjectStoreRules.show(s)
    def text(name: String): String = item.attributes.get(name) match
      case Some(AttrValue.S(s)) if s.trim.nonEmpty => s
      case Some(AttrValue.S(_)) => problems += s"$name: is blank"; ""
      case Some(_) => problems += s"$name: must be a string"; ""
      case None => problems += s"$name: is missing"; ""
    def optText(name: String): Option[String] = item.attributes.get(name) match
      case Some(AttrValue.NullValue) => None
      case Some(_) => Some(text(name))
      case None => problems += s"$name: is missing"; None

    item.attributes.keys.toVector.filterNot(Names.contains).sorted.foreach(k =>
      problems += s"${show(k)}: unknown attribute"
    )
    val partition = text(RunLedger.PartitionKey)
    val sk = text(RunLedger.SortKey)
    val recordVersion = text("recordVersion")
    val target = text("target")
    val envText = text("environment")
    val scopeText = text("runScope")
    val version = item.attributes.get("version") match
      case Some(AttrValue.N(d)) if d.isWhole && d >= 1 && d.isValidLong => d.toLong
      case Some(_) => problems += "version: must be a whole number of at least 1"; 1L
      case None => problems += "version: is missing"; 1L
    val runId = text("attemptRunId")
    val outcome = text("outcome")
    val at = text("at")
    val step = optText("failedStep")
    val errorClass = optText("errorClass")
    val before = PointerSnapshot.read("pointerBefore", item, problems)
    val after = PointerSnapshot.read("pointerAfter", item, problems)

    if partition.nonEmpty && partition != RunLedger.TargetPartition then
      problems += s"runId: ${show(partition)} is not ${RunLedger.TargetPartition}"
    if recordVersion.nonEmpty && recordVersion != Version then
      problems += s"recordVersion: ${show(recordVersion)} is not $Version"
    if target.nonEmpty && target != Target then
      problems += s"target: ${show(target)} is not $Target"
    if runId.nonEmpty && !RunId.isValid(runId) then
      problems += s"attemptRunId: malformed ${show(runId)}"
    if outcome.nonEmpty && outcome != Failed && outcome != Loaded then
      problems += s"outcome: ${show(outcome)} is not $Failed or $Loaded"
    if outcome == Failed && (step.isEmpty || errorClass.isEmpty) then
      problems += "failedStep: a FAILED attempt needs failedStep and errorClass"
    if outcome == Loaded && (step.isDefined || errorClass.isDefined) then
      problems += "failedStep: a LOADED attempt has no failedStep or errorClass"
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
    if sk.nonEmpty && sk != sortKey(env, scope) then
      problems += s"sk: ${show(sk)} is not ${sortKey(env, scope)}"

    val found = problems.result()
    if found.nonEmpty then Left(StorageError.Invalid("dynamodb graph last load attempt", found))
    else
      Right(GraphLastAttempt(
        env,
        scope,
        version,
        runId,
        outcome,
        at,
        step,
        errorClass,
        before,
        after
      ))
