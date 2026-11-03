package scholarchain.rag.pipeline

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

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
  QueryRef,
  SessionStatus,
  SortCondition,
  TableDef
}

/** A store whose query-reference puts fail transiently for the first `failures` attempts. */
final class FlakyQueryRefStore(inner: DynamoStore, var failures: Int) extends DynamoStore:
  var refPuts = 0
  def limits: DynamoLimits = inner.limits
  def put(table: TableDef, item: DynamoItem, condition: Condition) =
    if item.str("sk").contains(QueryRef.Sort) then
      refPuts += 1
      if failures > 0 then
        failures -= 1
        Left(StorageError.Transient("store unavailable"))
      else inner.put(table, item, condition)
    else inner.put(table, item, condition)
  def get(table: TableDef, key: ItemKey) = inner.get(table, key)
  def update(table: TableDef, key: ItemKey, set: Map[String, AttrValue], condition: Condition) =
    inner.update(table, key, set, condition)
  def query(
      table: TableDef,
      partition: String,
      sort: Option[SortCondition],
      pageSize: Int,
      startAfter: Option[ItemKey]
  ) = inner.query(table, partition, sort, pageSize, startAfter)

/** Phase 11 repair R-R4: a missing query reference is visible to operations (the
  * `onQueryRefWarning` hook) and never changes the answer.
  */
class QueryRefWarningSpec extends AnyFunSuite:

  private val QComm =
    "Compare the communities of Alda Quorvane and Sered Vask between 2015 and 2019."
  private val Both = Seq("Alda Quorvane", "Sered Vask")
  private def commPlan = planReply(
    Seq("COMMUNITY_COMPARISON"),
    Seq(planTarget("COMMUNITY_COMPARISON", Both)),
    Both,
    windows = Seq((2015, 2019))
  )

  private def honest(req: scholarchain.core.modelcall.LlmRequest): String =
    val l = graphLines(req.prompt)
    jreply(
      jclaim(
        "METRIC",
        Vector(metricId(l, "collaboration", Alda, 2015)),
        Some("DISTINCT_COAUTHOR_COUNT"),
        Some("3"),
        Some((2015, 2019)),
        Vector(Alda)
      )
    )

  private var flaky: FlakyQueryRefStore = null
  private def flakyWith(n: Int)(d: DynamoStore): DynamoStore =
    flaky = new FlakyQueryRefStore(d, n)
    flaky

  test("a transient reference-write failure at begin: the query answers, one warning is reported") {
    val seen = mutable.ArrayBuffer.empty[QueryRefWarning]
    val rig = new Rig(
      QComm,
      commPlan,
      honest,
      wrapDynamo = flakyWith(1),
      onQueryRefWarning = seen += _
    )
    val a = rig.pipeline.run(rig.request()) match
      case x: PipelineResult.Answered => x
      case other => fail(other.toString)
    assert(rig.session(a.sessionId).status == SessionStatus.Answered)
    // begin failed once; the terminal write repaired the reference, so exactly one warning
    assert(seen.size == 1, seen.toString)
    assert(seen.head.sessionId == a.sessionId && seen.head.phase == "begin")
    assert(seen.head.warning.contains("transient"))
    assert(!seen.head.warning.contains("Alda"), "no question text")
    assert(flaky.refPuts == 2)
  }

  test("the outcome is the same with and without the fault") {
    val ok = new Rig(QComm, commPlan, honest)
    val bad = new Rig(QComm, commPlan, honest, wrapDynamo = flakyWith(5))
    val a = ok.pipeline.run(ok.request()) match
      case x: PipelineResult.Answered => x
      case other => fail(other.toString)
    val b = bad.pipeline.run(bad.request()) match
      case x: PipelineResult.Answered => x
      case other => fail(other.toString)
    assert(a.answer.verificationStatus == b.answer.verificationStatus)
    assert(a.answer.claims.size == b.answer.claims.size)
    assert(a.audit.verificationStatus == b.audit.verificationStatus)
  }

  test("a reference that stays unwritten is reported at begin and again at the terminal write") {
    val seen = mutable.ArrayBuffer.empty[QueryRefWarning]
    val rig = new Rig(
      QComm,
      commPlan,
      honest,
      wrapDynamo = flakyWith(100),
      onQueryRefWarning = seen += _
    )
    rig.pipeline.run(rig.request()) match
      case _: PipelineResult.Answered => ()
      case other => fail(other.toString)
    assert(seen.map(_.phase).toVector == Vector("begin", "recordAnswer"))
  }

  test("a failed query (full abstention) also reports a missing reference at recordFailure") {
    val seen = mutable.ArrayBuffer.empty[QueryRefWarning]
    val rig = new Rig(
      QComm,
      commPlan,
      _ => "not json",
      wrapDynamo = flakyWith(100),
      onQueryRefWarning = seen += _
    )
    rig.pipeline.run(rig.request()) match
      case _: PipelineResult.Abstained => ()
      case other => fail(other.toString)
    assert(seen.map(_.phase).toVector == Vector("begin", "recordFailure"))
  }

  test("control: no fault means no warning") {
    val seen = mutable.ArrayBuffer.empty[QueryRefWarning]
    val rig = new Rig(
      QComm,
      commPlan,
      honest,
      wrapDynamo = flakyWith(0),
      onQueryRefWarning = seen += _
    )
    rig.pipeline.run(rig.request()) match
      case _: PipelineResult.Answered => ()
      case other => fail(other.toString)
    assert(seen.isEmpty, seen.toString)
  }

  test("a hook that throws does not change the answer") {
    val rig = new Rig(
      QComm,
      commPlan,
      honest,
      wrapDynamo = flakyWith(1),
      onQueryRefWarning = _ => throw new IllegalStateException("boom")
    )
    rig.pipeline.run(rig.request()) match
      case _: PipelineResult.Answered => ()
      case other => fail(other.toString)
  }
end QueryRefWarningSpec
