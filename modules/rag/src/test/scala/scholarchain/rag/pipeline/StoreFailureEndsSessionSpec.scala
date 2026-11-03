package scholarchain.rag.pipeline

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.RunScope
import scholarchain.rag.answer.AnswerFx.*
import scholarchain.rag.pipeline.PromptReading.*
import scholarchain.rag.plan.PlannerTestSupport.{reply as planReply, target as planTarget}
import scholarchain.rag.evidence.EvidenceFx.Alda
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{
  AttrValue,
  Condition,
  DynamoItem,
  DynamoLimits,
  DynamoStore,
  ItemKey,
  LedgerLayout,
  QuerySessions,
  SessionStatus,
  SortCondition,
  TableDef,
  WriteResult
}

/** A decorator over the in-memory table with PER-OPERATION faults: a put (by table and item), an
  * update (by what it sets), or a get (by table). Nothing here is "the next call of any kind".
  *
  * An update fault names the error and whether the store applies the write first (a write that
  * landed but whose acknowledgement was lost).
  */
final class OpFaultStore(inner: DynamoStore, layout: LedgerLayout) extends DynamoStore:
  val sessionTable: TableDef = layout.querySessionTable.toOption.get
  val bundleTable: TableDef = layout.evidenceBundleTable.toOption.get

  var updateFault: Map[String, AttrValue] => Option[(StorageError, Boolean)] = _ => None
  var putFault: (TableDef, DynamoItem) => Option[StorageError] = (_, _) => None
  var getFault: TableDef => Option[StorageError] = _ => None
  var beforeUpdate: (ItemKey, Map[String, AttrValue]) => Unit = (_, _) => ()

  val updates: mutable.ArrayBuffer[Map[String, AttrValue]] = mutable.ArrayBuffer.empty
  var gets = 0
  val getsAtUpdate: mutable.ArrayBuffer[Int] = mutable.ArrayBuffer.empty

  def statusOf(set: Map[String, AttrValue]): Option[String] = set.get("status") match
    case Some(AttrValue.S(s)) => Some(s)
    case _ => None

  def updatesTo(status: SessionStatus): Int = updates.count(statusOf(_).contains(status.wire))

  def limits: DynamoLimits = inner.limits

  def put(table: TableDef, item: DynamoItem, condition: Condition) =
    putFault(table, item) match
      case Some(e) => Left(e)
      case None => inner.put(table, item, condition)

  def get(table: TableDef, key: ItemKey) =
    if table == sessionTable then gets += 1
    getFault(table) match
      case Some(e) => Left(e)
      case None => inner.get(table, key)

  def update(table: TableDef, key: ItemKey, set: Map[String, AttrValue], condition: Condition) =
    updates += set
    getsAtUpdate += gets
    beforeUpdate(key, set)
    updateFault(set) match
      case Some((e, applyFirst)) =>
        if applyFirst then inner.update(table, key, set, condition): Unit
        Left(e)
      case None => inner.update(table, key, set, condition)

  def query(
      table: TableDef,
      partition: String,
      sort: Option[SortCondition],
      pageSize: Int,
      startAfter: Option[ItemKey]
  ) = inner.query(table, partition, sort, pageSize, startAfter)
end OpFaultStore

/** Phase 10 repair R-2 (review finding F1): every store failure after `begin` ends the session
  * FAILED with `STORE_UNAVAILABLE` (one best-effort attempt), and a stage write that landed but
  * reported Transient does not change the outcome.
  */
class StoreFailureEndsSessionSpec extends AnyFunSuite:

  private val Code = QueryPipeline.StoreUnavailable
  private val QComm =
    "Compare the communities of Alda Quorvane and Sered Vask between 2015 and 2019."
  private val Both = Seq("Alda Quorvane", "Sered Vask")
  private def commPlan = planReply(
    Seq("COMMUNITY_COMPARISON"),
    Seq(planTarget("COMMUNITY_COMPARISON", Both)),
    Both,
    windows = Seq((2015, 2019))
  )
  private val W = Some((2015, 2019))

  private def honest(req: scholarchain.core.modelcall.LlmRequest): String =
    val l = graphLines(req.prompt)
    jreply(
      jclaim(
        "METRIC",
        Vector(metricId(l, "collaboration", Alda, 2015)),
        Some("DISTINCT_COAUTHOR_COUNT"),
        Some("3"),
        W,
        Vector(Alda)
      )
    )

  private val transient = StorageError.Transient("throttled")

  private var faults: OpFaultStore = null
  private def wrap(d: DynamoStore): DynamoStore =
    faults = new OpFaultStore(
      d,
      new LedgerLayout("sc-test", DeploymentEnvironment.Dev, RunScope.Bounded)
    )
    faults

  private def sessionId: String =
    QuerySessions.sessionIdFor(Rig.Principal, "key-1").toOption.get

  private def failedAt(r: PipelineResult, step: String, err: StorageError): Unit = r match
    case PipelineResult.StoreFailed(sid, qid, s, e) =>
      assert(sid == sessionId && qid.forall(q => q.startsWith("qi:v1:") && q != sid))
      assert(s == step, s)
      assert(e == err, e.toString)
    case other => fail(other.toString)

  /** The session ended FAILED with the closed code, and a same-key retry replays that. */
  private def assertEndedAndReplays(rig: Rig): Unit =
    val s = rig.session(sessionId)
    assert(s.status == SessionStatus.Failed && s.failureCode.contains(Code), s.toString)
    rig.pipeline.run(rig.request(requestId = "req-2")) match
      case PipelineResult.Replayed(rec) =>
        assert(rec.status == SessionStatus.Failed && rec.failureCode.contains(Code))
      case other => fail(other.toString)

  private def isFailedUpdate(set: Map[String, AttrValue]): Boolean =
    set.get("status").contains(AttrValue.S(SessionStatus.Failed.wire))

  /** Fails only the FIRST update that sets FAILED (not applied). */
  private def failFirstFailedUpdate(): Unit =
    var done = false
    faults.updateFault = set =>
      if !done && isFailedUpdate(set) then
        done = true
        Some((transient, false))
      else None

  // ---------------------------------------------------------------- the exit points

  test("exit recordPlan: a failed plan write ends the session FAILED; the key replays FAILED") {
    val rig = new Rig(QComm, commPlan, honest, wrapDynamo = wrap)
    faults.updateFault = set =>
      if set.get("status").contains(AttrValue.S(SessionStatus.Planned.wire)) then
        Some((transient, false))
      else None
    failedAt(rig.pipeline.run(rig.request()), "recordPlan", transient)
    assert(faults.updatesTo(SessionStatus.Failed) == 1)
    assertEndedAndReplays(rig)
  }

  test("exit recordBundle: a failed bundle write ends the session FAILED; the key replays FAILED") {
    val rig = new Rig(QComm, commPlan, honest, wrapDynamo = wrap)
    faults.putFault = (t, _) => if t == faults.bundleTable then Some(transient) else None
    failedAt(rig.pipeline.run(rig.request()), "recordBundle", transient)
    assertEndedAndReplays(rig)
  }

  test("exit recordAnswer: a failed answer write ends the session FAILED; the key replays FAILED") {
    val rig = new Rig(QComm, commPlan, honest, wrapDynamo = wrap)
    faults.updateFault = set =>
      if set.get("status").contains(AttrValue.S(SessionStatus.Answered.wire)) then
        Some((transient, false))
      else None
    failedAt(rig.pipeline.run(rig.request()), "recordAnswer", transient)
    assertEndedAndReplays(rig)
  }

  test("exit recordFailure after a plan (abstention): ends FAILED with STORE_UNAVAILABLE") {
    val rig = new Rig(QComm, commPlan, _ => "not json", wrapDynamo = wrap)
    failFirstFailedUpdate()
    failedAt(rig.pipeline.run(rig.request()), "recordFailure", transient)
    assert(faults.updatesTo(SessionStatus.Failed) == 2, "the original write and one attempt")
    assertEndedAndReplays(rig)
  }

  test("exit recordFailure before a plan (early failure): ends FAILED with STORE_UNAVAILABLE") {
    val rig = new Rig(QComm, commPlan, honest, planText = Some("not a plan"), wrapDynamo = wrap)
    failFirstFailedUpdate()
    failedAt(rig.pipeline.run(rig.request()), "recordFailure", transient)
    assert(faults.updatesTo(SessionStatus.Failed) == 2)
    assertEndedAndReplays(rig)
  }

  test("exit recordAudit: the session is already terminal and is never overwritten") {
    val rig = new Rig(QComm, commPlan, honest, wrapDynamo = wrap)
    // the only session-table put after the ANSWERED update is the audit item
    faults.putFault = (t, _) =>
      if t == faults.sessionTable && faults.updatesTo(SessionStatus.Answered) > 0 then
        Some(transient)
      else None
    failedAt(rig.pipeline.run(rig.request()), "recordAudit", transient)
    val s = rig.session(sessionId)
    assert(s.status == SessionStatus.Answered && s.failureCode.isEmpty)
    assert(faults.updatesTo(SessionStatus.Failed) == 0)
  }

  test("a recordAnswer that landed but reported Transient leaves ANSWERED (never overwritten)") {
    val rig = new Rig(QComm, commPlan, honest, wrapDynamo = wrap)
    faults.updateFault = set =>
      if set.get("status").contains(AttrValue.S(SessionStatus.Answered.wire)) then
        Some((transient, true))
      else None
    failedAt(rig.pipeline.run(rig.request()), "recordAnswer", transient)
    assert(rig.session(sessionId).status == SessionStatus.Answered)
    assert(faults.updatesTo(SessionStatus.Failed) == 0)
  }

  // ---------------------------------------------------------------- the best-effort write

  test("a failure of the best-effort write returns the original error, once, and does not loop") {
    val rig = new Rig(QComm, commPlan, _ => "not json", wrapDynamo = wrap)
    faults.updateFault = set => if isFailedUpdate(set) then Some((transient, false)) else None
    failedAt(rig.pipeline.run(rig.request()), "recordFailure", transient)
    assert(faults.updatesTo(SessionStatus.Failed) == 2, "original write plus ONE attempt")
    assert(faults.gets - faults.getsAtUpdate.head == 1, "one re-read after the first write")
    val s = rig.session(sessionId)
    assert(!s.status.isTerminal, s"the session may stay non-terminal: ${s.status}")
  }

  test("a failure of the re-read returns the original error and writes nothing more") {
    val rig = new Rig(QComm, commPlan, honest, wrapDynamo = wrap)
    faults.updateFault = set =>
      if set.get("status").contains(AttrValue.S(SessionStatus.Planned.wire)) then
        Some((transient, false))
      else None
    // armed once the plan write has been attempted, so only the re-read fails
    faults.getFault = t =>
      if t == faults.sessionTable && faults.updatesTo(SessionStatus.Planned) > 0 then
        Some(transient)
      else None
    failedAt(rig.pipeline.run(rig.request()), "recordPlan", transient)
    assert(faults.gets - faults.getsAtUpdate.last == 1, "one failed re-read")
    assert(faults.updatesTo(SessionStatus.Failed) == 0)
    assert(!rig.session(sessionId).status.isTerminal)
  }

  // ---------------------------------------------------------------- stage-write version recovery

  test("a stage write that landed but reported Transient still ends ANSWERED") {
    val seen = mutable.ArrayBuffer.empty[StageWriteFailure]
    val rig = new Rig(
      QComm,
      commPlan,
      honest,
      wrapDynamo = wrap,
      onStageWriteFailure = seen += _
    )
    faults.updateFault = set =>
      if set.get("stage").contains(AttrValue.S("RETRIEVE")) then Some((transient, true))
      else None
    rig.pipeline.run(rig.request()) match
      case _: PipelineResult.Answered => ()
      case other => fail(other.toString)
    assert(seen.size == 1 && seen.head.error == transient, "reported once")
    val s = rig.session(sessionId)
    assert(s.status == SessionStatus.Answered)
    val retrieveAt = faults.updates.indexWhere(_.get("stage").contains(AttrValue.S("RETRIEVE")))
    val answerAt = faults.updates.indexWhere(faults.statusOf(_).contains("ANSWERED"))
    assert(
      faults.getsAtUpdate(answerAt) - faults.getsAtUpdate(retrieveAt) == 1,
      "one re-read for the event"
    )
    assert(faults.updatesTo(SessionStatus.Failed) == 0)
  }

  test("a stage write that did not land keeps the held version, and the answer is written") {
    val rig = new Rig(QComm, commPlan, honest, wrapDynamo = wrap)
    faults.updateFault = set =>
      if set.get("stage").contains(AttrValue.S("RETRIEVE")) then Some((transient, false))
      else None
    rig.pipeline.run(rig.request()) match
      case _: PipelineResult.Answered => ()
      case other => fail(other.toString)
    assert(rig.session(sessionId).status == SessionStatus.Answered)
  }

  test(
    "a real concurrent conflict still gives StaleState and the other result is not overwritten"
  ) {
    val rig = new Rig(QComm, commPlan, honest, wrapDynamo = wrap)
    var raced = false
    faults.beforeUpdate = (key, set) =>
      if !raced && set.get("status").contains(AttrValue.S(SessionStatus.Answered.wire)) then
        raced = true
        // another writer ends the session first
        rigInner(rig).update(
          faults.sessionTable,
          key,
          Map(
            "status" -> AttrValue.S(SessionStatus.Failed.wire),
            "failureCode" -> AttrValue.S("OTHER_ATTEMPT"),
            "version" -> AttrValue.n(1000L)
          ),
          Condition.AttributeEquals("status", AttrValue.S(SessionStatus.Planned.wire))
        ): Unit
    rig.pipeline.run(rig.request()) match
      case PipelineResult.StoreFailed(_, _, "recordAnswer", _: StorageError.StaleState) => ()
      case other => fail(other.toString)
    val s = rig.session(sessionId)
    assert(s.status == SessionStatus.Failed && s.failureCode.contains("OTHER_ATTEMPT"), s.toString)
    assert(faults.updatesTo(SessionStatus.Failed) == 0, "the terminal session is never written")
  }

  private def rigInner(rig: Rig): DynamoStore = rig.dynamo
end StoreFailureEndsSessionSpec
