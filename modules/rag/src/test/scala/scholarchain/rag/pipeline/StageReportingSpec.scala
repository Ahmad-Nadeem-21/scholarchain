package scholarchain.rag.pipeline

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.QueryStage as QS
import scholarchain.rag.answer.AnswerFx.*
import scholarchain.rag.pipeline.PromptReading.*
import scholarchain.rag.plan.PlannerTestSupport.{reply as planReply, target as planTarget}
import scholarchain.rag.evidence.EvidenceFx
import scholarchain.rag.evidence.EvidenceFx.Alda
import scholarchain.rag.resolve.FakeGraph
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{
  AttrValue,
  Condition,
  DynamoItem,
  DynamoLimits,
  DynamoStore,
  ItemKey,
  SessionStatus,
  SortCondition,
  TableDef
}

/** A decorator over the in-memory table that sees the stage writes (updates that set `stage`):
  * counts them, records the order, and can fail them.
  */
final class StageSpyStore(
    inner: DynamoStore,
    failFrom: Option[Int] = None,
    failWith: StorageError = StorageError.Transient("throttled")
) extends DynamoStore:
  val stages: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty
  var applyThenFail = false
  var updates = 0
  var puts = 0
  def limits: DynamoLimits = inner.limits
  def put(table: TableDef, item: DynamoItem, condition: Condition) =
    puts += 1
    inner.put(table, item, condition)
  def get(table: TableDef, key: ItemKey) = inner.get(table, key)
  def update(table: TableDef, key: ItemKey, set: Map[String, AttrValue], condition: Condition) =
    updates += 1
    set.get("stage") match
      case Some(AttrValue.S(s)) =>
        stages += s
        if failFrom.exists(stages.size >= _) then
          if applyThenFail then inner.update(table, key, set, condition)
          Left(failWith)
        else inner.update(table, key, set, condition)
      case _ => inner.update(table, key, set, condition)
  def query(
      table: TableDef,
      partition: String,
      sort: Option[SortCondition],
      pageSize: Int,
      startAfter: Option[ItemKey]
  ) = inner.query(table, partition, sort, pageSize, startAfter)

/** Phase 10 (work order 10-2r): the pipeline reports the stage it enters on the session. */
class StageReportingSpec extends AnyFunSuite:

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

  private def aldaAmbiguous =
    val g = EvidenceFx.names
    g.candidatesByKey += ("alda quorvane" -> Vector(
      FakeGraph.candidate(1, "Alda Quorvane"),
      FakeGraph.candidate(5, "Alda Quorvane")
    ))
    g

  private var spy: StageSpyStore = null
  private def wrap(failFrom: Option[Int] = None, err: StorageError = StorageError.Transient("x"))(
      d: DynamoStore
  ): DynamoStore =
    spy = new StageSpyStore(d, failFrom, err)
    spy

  test(
    "a successful run reports PLAN, RETRIEVE, SYNTHESIZE, VERIFY in order; the session ends on VERIFY"
  ) {
    val rig = new Rig(QComm, commPlan, honest, wrapDynamo = wrap())
    val a = rig.pipeline.run(rig.request()) match
      case x: PipelineResult.Answered => x
      case other => fail(other.toString)
    assert(spy.stages.toVector == Vector("PLAN", "RETRIEVE", "SYNTHESIZE", "VERIFY"))
    assert(spy.stages.toVector == QueryPipeline.ReportedStages.map(_.wire))
    val s = rig.session(a.sessionId)
    assert(s.status == SessionStatus.Answered && s.stage.contains(QS.Verify))
    assert(s.answer.isDefined)
  }

  test("an abstention before synthesis reports the stages it reached and ends FAILED on RETRIEVE") {
    val q = "Which connected component is Alda Quorvane in between 2015 and 2019?"
    val plan = planReply(
      Seq("COMPONENT_LOOKUP"),
      Seq(planTarget("COMPONENT_LOOKUP", Seq("Alda Quorvane"))),
      Seq("Alda Quorvane"),
      windows = Seq((2015, 2019))
    )
    val rig = new Rig(q, plan, _ => "unused", names = aldaAmbiguous, wrapDynamo = wrap())
    val ab = rig.pipeline.run(rig.request()) match
      case x: PipelineResult.Abstained => x
      case other => fail(other.toString)
    assert(spy.stages.toVector == Vector("PLAN", "RETRIEVE"))
    val s = rig.session(ab.sessionId)
    assert(s.status == SessionStatus.Failed && s.stage.contains(QS.Retrieve))
  }

  test("a synthesis that fails stops at SYNTHESIZE; VERIFY is never reported") {
    val rig = new Rig(QComm, commPlan, _ => "not json", wrapDynamo = wrap())
    val ab = rig.pipeline.run(rig.request()) match
      case x: PipelineResult.Abstained => x
      case other => fail(other.toString)
    assert(spy.stages.toVector == Vector("PLAN", "RETRIEVE", "SYNTHESIZE"))
    assert(rig.session(ab.sessionId).stage.contains(QS.Synthesize))
  }

  test("a graph that is down reports no stage; a plan that fails reports PLAN only") {
    val down = new Rig(QComm, commPlan, honest, breakGraph = true, wrapDynamo = wrap())
    down.pipeline.run(down.request())
    assert(spy.stages.isEmpty)
    val bad = new Rig(QComm, commPlan, honest, planText = Some("not a plan"), wrapDynamo = wrap())
    val ab = bad.pipeline.run(bad.request()) match
      case x: PipelineResult.Abstained => x
      case other => fail(other.toString)
    assert(spy.stages.toVector == Vector("PLAN"))
    val s = bad.session(ab.sessionId)
    assert(s.status == SessionStatus.Failed && s.stage.contains(QS.Plan))
  }

  test(
    "a transient stage-write failure is reported once, not retried, and does not change the answer"
  ) {
    val seen = mutable.ArrayBuffer.empty[StageWriteFailure]
    val rig = new Rig(
      QComm,
      commPlan,
      honest,
      wrapDynamo = wrap(failFrom = Some(2)),
      onStageWriteFailure = seen += _
    )
    val a = rig.pipeline.run(rig.request()) match
      case x: PipelineResult.Answered => x
      case other => fail(other.toString)
    // PLAN applied; RETRIEVE failed once; no later stage is attempted
    assert(spy.stages.toVector == Vector("PLAN", "RETRIEVE"))
    assert(seen.map(f => (f.stage, f.sessionId)).toVector == Vector((QS.Retrieve, a.sessionId)))
    assert(seen.head.error.isInstanceOf[StorageError.Transient])
    val s = rig.session(a.sessionId)
    assert(s.status == SessionStatus.Answered && s.stage.contains(QS.Plan), "terminal state wins")
  }

  test(
    "a stale stage write is not retried, and the terminal transition makes the conflict visible"
  ) {
    // the RETRIEVE write is applied by the store but reported as stale, so the held record is
    // behind the stored one: the query stops writing stages, and the final write is refused
    val stale = StorageError.StaleState("session", "3", "4")
    val seen = mutable.ArrayBuffer.empty[StageWriteFailure]
    val rig = new Rig(
      QComm,
      commPlan,
      honest,
      wrapDynamo = d =>
        wrap(failFrom = Some(2), err = stale)(d)
        spy.applyThenFail = true
        spy
      ,
      onStageWriteFailure = seen += _
    )
    rig.pipeline.run(rig.request()) match
      case PipelineResult.StoreFailed(_, step, _: StorageError.StaleState) =>
        assert(step == "recordAnswer", step)
      case other => fail(other.toString)
    assert(spy.stages.toVector == Vector("PLAN", "RETRIEVE"), "no retry, no later stage")
    assert(seen.size == 1 && seen.head.error == stale)
  }

  test("a replay writes no stage and no session change") {
    val rig = new Rig(QComm, commPlan, honest, wrapDynamo = wrap())
    rig.pipeline.run(rig.request())
    // the begin attempt is one refused put-if-absent; it is not a stage or a session change
    val (updates, stages) = (spy.updates, spy.stages.toVector)
    rig.pipeline.run(rig.request(requestId = "req-2")) match
      case PipelineResult.Replayed(_, _) => ()
      case other => fail(other.toString)
    assert((spy.updates, spy.stages.toVector) == (updates, stages))
  }

  test("cost: a full run makes exactly four stage writes") {
    val rig = new Rig(QComm, commPlan, honest, wrapDynamo = wrap())
    rig.pipeline.run(rig.request())
    assert(spy.stages.size == 4 && QueryPipeline.ReportedStages.size == 4)
  }
end StageReportingSpec
