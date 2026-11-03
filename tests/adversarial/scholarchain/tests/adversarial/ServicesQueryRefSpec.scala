package scholarchain.tests.adversarial

import java.util.concurrent.CountDownLatch

import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.QueryId
import scholarchain.storage.dynamodb.{QuerySessions, SessionLookup}
import scholarchain.tests.support.*

/** P2-M1 across storage, rag and services (T-F): the query-ID lookup item is written after the
  * session at `begin`; when that write fails transiently the query still answers 200, the failure
  * is counted in `scholarchain_query_ref_missing_total{kind="transient"}`, and the lookup is
  * repaired by a later path (the terminal write, or a replay under a new request ID), after which
  * `GET /v1/explain/{queryId}` resolves to the right audit.
  */
class ServicesQueryRefSpec extends AnyFunSuite with BeforeAndAfterAll:
  private given ExecutionContext = ExecutionContext.global
  private val rigs = scala.collection.mutable.ArrayBuffer.empty[ServicesRig]

  override def afterAll(): Unit = rigs.foreach(_.close())

  private def newRig(): ServicesRig =
    val r = new ServicesRig(Map.empty, new SvcClock)
    rigs += r
    r

  private def transientCount(rig: ServicesRig): Long =
    rig.get("/metrics", SvcKeys.Scrape).body.linesIterator
      .find(_.startsWith("""scholarchain_query_ref_missing_total{kind="transient"}"""))
      .map(_.split(" ").last.toDouble.toLong).getOrElse(-1L)

  private def integrityCount(rig: ServicesRig): Long =
    rig.get("/metrics", SvcKeys.Scrape).body.linesIterator
      .find(_.startsWith("""scholarchain_query_ref_missing_total{kind="integrity"}"""))
      .map(_.split(" ").last.toDouble.toLong).getOrElse(-1L)

  private def queryIdOf(rig: ServicesRig, key: String): String =
    val sid = QuerySessions.sessionIdFor("alice", key).toOption.get
    // epoch seconds of the test clock (1_800_000_000_000 ms)
    QuerySessions.get(rig.dynamo, rig.ledger, sid, 1_800_000_000L) match
      case Right(SessionLookup.Live(r)) =>
        QueryId.forIncarnation(r.sessionId, r.createdAt).toOption.get
      case other => throw new AssertionError(other.toString)

  test(
    "P2-M1: lookup write fails at begin only: the query answers 200, the metric counts transient, the terminal write repairs it and explain resolves the right audit"
  ) {
    val rig = newRig()
    val key = Api.fresh("qref-begin")
    assert(transientCount(rig) == 0L, "the counter starts at zero")
    rig.faultyDynamo.failOnly = Some(Set(SvcFaultyDynamo.QueryRefPutTag))
    rig.faultyDynamo.failAll = true
    val gate = new CountDownLatch(1)
    rig.plannerLlm.gate = Some(gate)
    val held = Future(rig.post(SvcQuestions.Ok, key))
    val deadline = System.nanoTime() + 20_000_000_000L
    while rig.plannerLlm.calls.get < 1 && System.nanoTime() < deadline do Thread.sleep(10)
    assert(rig.plannerLlm.calls.get >= 1, "the pipeline never reached the planner")
    // begin has run: its lookup write was refused
    assert(rig.faultyDynamo.calls(SvcFaultyDynamo.QueryRefPutTag) >= 1, "the fault was not hit")
    assert(transientCount(rig) >= 1L, "the missing lookup at begin was not counted")
    val qid = queryIdOf(rig, key)
    val early = rig.get(s"/v1/explain/$qid")
    assert(early.status == 404, s"explain before any repair: ${early.status} ${early.body}")
    // the store recovers before the terminal write
    rig.faultyDynamo.clearFaults()
    gate.countDown()
    val r = Await.result(held, 60.seconds)
    assert(r.status == 200 && r.json("status").str == "ANSWERED", r.body)
    assert(r.json("queryId").str == qid, s"${r.json("queryId").str} vs $qid")
    // recordAnswer re-ensured the lookup
    val ex = rig.get(s"/v1/explain/$qid")
    assert(ex.status == 200 && ex.json("queryId").str == qid, s"${ex.status} ${ex.body}")
    assert(ex.json("audit")("evidence")("bundleId") == r.json("evidenceBundleId"), ex.body)
    assert(integrityCount(rig) == 0L, "a transient failure must not count as integrity")
  }

  test(
    "P2-M1: lookup write fails through begin and the terminal write: 200, counted at least twice, explain 404, then a replay under a new request ID repairs it"
  ) {
    val rig = newRig()
    val key = Api.fresh("qref-replay")
    rig.faultyDynamo.failOnly = Some(Set(SvcFaultyDynamo.QueryRefPutTag))
    rig.faultyDynamo.failAll = true
    val r = rig.post(SvcQuestions.Ok, key)
    assert(r.status == 200 && r.json("status").str == "ANSWERED", r.body)
    assert(
      transientCount(rig) >= 2L,
      s"begin and recordAnswer both fail: ${transientCount(rig)}"
    )
    assert(integrityCount(rig) == 0L)
    val qid = r.json("queryId").str
    assert(qid == queryIdOf(rig, key))
    val missing = rig.get(s"/v1/explain/$qid")
    assert(missing.status == 404, s"${missing.status} ${missing.body}")
    assert(!missing.body.contains(SvcFaults.Marker), "no store text in the 404")
    // the store recovers; the client retries (a new request ID, the same key)
    rig.faultyDynamo.clearFaults()
    val replay = rig.post(SvcQuestions.Ok, key)
    assert(replay.status == 200, replay.body)
    assert(replay.header("Idempotent-Replay").contains("true"), "the retry is a replay")
    assert(replay.json("queryId").str == qid)
    val ex = rig.get(s"/v1/explain/$qid")
    assert(ex.status == 200 && ex.json("queryId").str == qid, s"${ex.status} ${ex.body}")
    assert(ex.json("audit")("evidence")("bundleId") == r.json("evidenceBundleId"), ex.body)
  }

  test(
    "P2-M1: the lookup write keeps failing: every query still answers 200, the counter keeps counting, no crash, the service stays ready"
  ) {
    val rig = newRig()
    rig.faultyDynamo.failOnly = Some(Set(SvcFaultyDynamo.QueryRefPutTag))
    rig.faultyDynamo.failAll = true
    val replies = (1 to 3).map(i => rig.post(SvcQuestions.Ok, Api.fresh(s"qref-persist$i")))
    assert(replies.forall(_.status == 200), replies.map(_.status).toString)
    assert(replies.forall(_.json("status").str == "ANSWERED"), replies.map(_.body).toString)
    assert(transientCount(rig) >= 6L, s"3 queries x (begin + terminal): ${transientCount(rig)}")
    replies.foreach { x =>
      assert(rig.get(s"/v1/explain/${x.json("queryId").str}").status == 404)
    }
    val health = rig.get("/metrics", SvcKeys.Scrape)
    assert(health.status == 200, "the service still serves after repeated lookup failures")
  }
