package scholarchain.tests.adversarial

import java.util.concurrent.{CountDownLatch, TimeUnit}

import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.tests.support.*

/** T1, item 7 (overload and failure). The pool and queue limits, the breaker cycle, a downstream
  * timeout and the readiness flips are driven through HTTP against the real composition. A manual
  * clock moves the breaker; real time runs the request deadlines. Each scenario has its own service
  * so the counters are exact.
  */
class ServicesResilienceSpec extends AnyFunSuite with BeforeAndAfterAll:
  private val rigs = scala.collection.mutable.ArrayBuffer.empty[ServicesRig]
  private given ExecutionContext = ExecutionContext.global

  private def newRig(
      env: Map[String, String] = Map.empty,
      clock: SvcClock = new SvcClock
  ): ServicesRig =
    val r = new ServicesRig(env, clock)
    rigs += r
    r

  override def afterAll(): Unit =
    rigs.foreach(_.close())
    LogCapture.assertClean()

  private val Alice = Phase9Graph.id("alice")

  private def waitFor(what: String, seconds: Int = 10)(cond: => Boolean): Unit =
    val deadline = System.nanoTime() + seconds * 1_000_000_000L
    while !cond && System.nanoTime() < deadline do Thread.sleep(10)
    assert(cond, s"timed out waiting for $what")

  private def node(r: ServicesRig): Reply = r.get(s"/v1/graph/nodes/$Alice")

  private def assertDownstream(label: String, r: Reply): Unit =
    assert(
      r.status == 503 && r.errorCode == "DOWNSTREAM_UNAVAILABLE",
      s"$label: ${r.status} ${r.body}"
    )
    assert(r.header("Retry-After").exists(_.toInt >= 1), s"$label: no Retry-After")
    assert(!r.body.contains(SvcFaults.Marker), s"$label: downstream text leaked: ${r.body}")

  // ---------------------------------------------------------------- full request pool

  test(
    "a full request pool answers 503 OVERLOADED with Retry-After and recovers when work finishes"
  ) {
    val rig = newRig(Map(
      ServicesRig.svc("MAX_CONCURRENT_REQUESTS", 1),
      ServicesRig.svc("SYNC_WAIT_MS", 4000)
    ))
    val gate = new CountDownLatch(1)
    rig.plannerLlm.gate = Some(gate)
    val a = Future(rig.post(SvcQuestions.Ok, Api.fresh("res-poolA")))
    waitFor("the first request to reach the model")(rig.plannerLlm.calls.get >= 1)
    val b = Future(rig.post(SvcQuestions.Ok, Api.fresh("res-poolB"))) // waits in the pool queue
    Thread.sleep(500)
    val c = rig.post(SvcQuestions.Ok, Api.fresh("res-poolC"))
    assert(c.status == 503 && c.errorCode == "OVERLOADED", s"${c.status} ${c.body}")
    assert(c.header("Retry-After").contains("1"), c.toString)
    assert(c.json("error")("traceId").str.length == 32)
    gate.countDown()
    val ra = Await.result(a, 30.seconds)
    val rb = Await.result(b, 30.seconds)
    assert(ra.status == 200 && rb.status == 200, s"${ra.body} / ${rb.body}")
    // the rejected request started nothing, and the pool is usable again
    assert(rig.plannerLlm.calls.get == 2)
    rig.plannerLlm.gate = None
    assert(rig.post(SvcQuestions.Ok, Api.fresh("res-poolD")).status == 200)
    assert(rig.get(
      "/metrics",
      SvcKeys.Scrape
    ).body.contains("scholarchain_http_rejections_total{reason=\"overloaded\"} 1"))
  }

  test(
    "regression D-3 (service-engineer, fixed in S-1): /healthz stays 200 while the request pool is full"
  ) {
    val rig = newRig(Map(
      ServicesRig.svc("MAX_CONCURRENT_REQUESTS", 1),
      ServicesRig.svc("SYNC_WAIT_MS", 4000)
    ))
    val gate = new CountDownLatch(1)
    rig.plannerLlm.gate = Some(gate)
    val a = Future(rig.post(SvcQuestions.Ok, Api.fresh("res-liveA")))
    waitFor("the first request to reach the model")(rig.plannerLlm.calls.get >= 1)
    val b = Future(rig.post(SvcQuestions.Ok, Api.fresh("res-liveB")))
    Thread.sleep(500)
    // control: the pool really is full, a query is refused
    val full = rig.post(SvcQuestions.Ok, Api.fresh("res-liveC"))
    val live = Api.get(rig.base, "/healthz")
    gate.countDown()
    Await.result(a, 30.seconds)
    Await.result(b, 30.seconds)
    assert(full.status == 503, "the pool was not full, so the test would prove nothing")
    // liveness "touches no port, no store and no model": a busy process is alive, and a liveness
    // probe that fails under load makes the orchestrator restart a healthy, busy task
    assert(live.status == 200, s"/healthz while the pool is full: ${live.status} ${live.body}")
  }

  // ---------------------------------------------------------------- full job queue

  test(
    "a full job queue answers 503 with Retry-After, leaves no session behind, and the same key works later"
  ) {
    val rig =
      newRig(Map(ServicesRig.svc("ASYNC_WORKERS", 1), ServicesRig.svc("ASYNC_QUEUE_CAPACITY", 1)))
    val gate = new CountDownLatch(1)
    rig.plannerLlm.gate = Some(gate)
    val k1 = Api.fresh("res-q1")
    val k2 = Api.fresh("res-q2")
    val k3 = Api.fresh("res-q3")
    val x1 = rig.post(SvcQuestions.Ok, k1, mode = Some("async"))
    assert(x1.status == 202, x1.body)
    waitFor("the worker to pick up the first job")(rig.plannerLlm.calls.get >= 1)
    val x2 = rig.post(SvcQuestions.Ok, k2, mode = Some("async"))
    assert(x2.status == 202, x2.body)
    val x3 = rig.post(SvcQuestions.Ok, k3, mode = Some("async"))
    assert(x3.status == 503 && x3.errorCode == "OVERLOADED", s"${x3.status} ${x3.body}")
    assert(x3.header("Retry-After").exists(_.toInt >= 1))
    // a synchronous request shares the runner and is refused the same way
    val y = rig.post(SvcQuestions.Ok, Api.fresh("res-q4"))
    assert(y.status == 503 && y.errorCode == "OVERLOADED", y.body)
    // the refused job does not exist
    val id3 = scholarchain.storage.dynamodb.QuerySessions.sessionIdFor("alice", k3).toOption.get
    assert(rig.get(s"/v1/jobs/$id3").status == 404)
    gate.countDown()
    val ids = Vector(x1, x2).map(_.json("jobId").str)
    ids.foreach(id =>
      assert(Api.awaitJob(
        rig.base,
        id,
        SvcKeys.Alice,
        Set("COMPLETED", "FAILED")
      ).json("status").str == "COMPLETED")
    )
    rig.plannerLlm.gate = None
    // capacity is back: the key that was refused is accepted now
    val retry = rig.post(SvcQuestions.Ok, k3, mode = Some("async"))
    assert(retry.status == 202 && retry.json("jobId").str == id3, retry.body)
    assert(Api.awaitJob(
      rig.base,
      id3,
      SvcKeys.Alice,
      Set("COMPLETED", "FAILED")
    ).json("status").str == "COMPLETED")
    assert(rig.plannerLlm.calls.get == 3, "the refused request must not have run")
  }

  // ---------------------------------------------------------------- breaker

  private def breakerGauge(rig: ServicesRig, downstream: String): String =
    rig.get("/metrics", SvcKeys.Scrape).body.linesIterator
      .find(_.startsWith(s"""scholarchain_circuit_breaker_state{downstream="$downstream"}"""))
      .map(_.split(" ").last).getOrElse("missing")

  test(
    "the graph breaker opens, rejects without touching the graph, half-opens, re-opens on a failed trial and closes on a good one"
  ) {
    val clock = new SvcClock
    val rig = newRig(
      Map(
        ServicesRig.svc("BREAKER_FAILURE_THRESHOLD", 2),
        ServicesRig.svc("BREAKER_OPEN_MS", 1000),
        ServicesRig.svc("RETRY_MAX_ATTEMPTS", 1)
      ),
      clock
    )
    // closed and healthy
    assert(node(rig).status == 200 && breakerGauge(rig, "graph") == "0")
    assert(Api.get(rig.base, "/readyz").status == 200)
    val base = rig.faultyGraph.calls("researcher")
    rig.faultyGraph.failAll = true
    // two transient failures open it
    assertDownstream("failure 1", node(rig))
    assertDownstream("failure 2", node(rig))
    assert(rig.faultyGraph.calls("researcher") == base + 2)
    // open: rejected at once, the graph is not called
    val rejected = node(rig)
    assertDownstream("open", rejected)
    assert(
      rig.faultyGraph.calls("researcher") == base + 2,
      "an open breaker must not call the graph"
    )
    assert(breakerGauge(rig, "graph") == "1")
    // readiness is out, liveness is not; the other breakers are unaffected
    val ready = Api.get(rig.base, "/readyz")
    assert(
      ready.status == 503 && ready.json("notReadyCodes").arr.map(_.str) == Vector(
        "GRAPH_BREAKER_OPEN"
      ),
      ready.body
    )
    assert(Api.get(rig.base, "/healthz").status == 200)
    assert(
      rig.get("/v1/evidence/ev:v1:" + "0" * 32).status == 404,
      "evidence reads must not be blocked by the graph breaker"
    )
    // open period over: half-open, ready again, ONE trial is let through
    clock.advance(1100)
    assert(breakerGauge(rig, "graph") == "2")
    assert(
      Api.get(rig.base, "/readyz").status == 200,
      "half-open must report ready so a trial can run"
    )
    assertDownstream("failed trial", node(rig))
    assert(rig.faultyGraph.calls("researcher") == base + 3, "exactly one trial call")
    assert(breakerGauge(rig, "graph") == "1")
    assertDownstream("after failed trial", node(rig))
    assert(rig.faultyGraph.calls("researcher") == base + 3)
    // heal; after the open period the trial succeeds and the breaker closes
    rig.faultyGraph.failAll = false
    clock.advance(1100)
    assert(node(rig).status == 200)
    assert(breakerGauge(rig, "graph") == "0")
    assert(Api.get(rig.base, "/readyz").status == 200)
    assert((1 to 5).forall(_ => node(rig).status == 200))
    assert(rig.get(
      "/metrics",
      SvcKeys.Scrape
    ).body.contains("""scholarchain_circuit_breaker_opened_total{downstream="graph"} 2"""))
  }

  test("a single transient fault on a read is retried and the caller sees success") {
    val rig = newRig()
    val base = rig.faultyGraph.calls("researcher")
    rig.faultyGraph.failNext = 1
    val r = node(rig)
    assert(r.status == 200, r.body)
    assert(rig.faultyGraph.calls("researcher") == base + 2, "one failed attempt and one retry")
    assert(rig.faultyGraph.injected == 1)
  }

  test(
    "a transient fault on a session write is not retried: the write is attempted once, the work runs once, and the terminal state is visible"
  ) {
    // control: no fault. The plan is written exactly once and the query is answered.
    val control = newRig()
    val c = control.post(SvcQuestions.Ok, Api.fresh("res-write-ok"))
    assert(c.status == 200, s"${c.status} ${c.body}")
    assert(control.faultyDynamo.calls("update:plan") == 1)
    assert(control.faultyDynamo.injected == 0)

    // one transient fault on the PLAN write only (an `update`; reads and the other writes are
    // untouched). Reads are retried below the API, a write must not be.
    val rig = newRig()
    rig.faultyDynamo.failOnly = Some(Set("update:plan"))
    rig.faultyDynamo.failNext = 1
    val key = Api.fresh("res-write")
    val q = rig.post(SvcQuestions.Ok, key)
    assert(
      rig.faultyDynamo.failNext == 0 && rig.faultyDynamo.injected == 1,
      "the fault was not hit"
    )
    assert(q.status == 503 && q.errorCode == "DOWNSTREAM_UNAVAILABLE", s"${q.status} ${q.body}")
    assert(!q.body.contains(SvcFaults.Marker), q.body)
    assert(
      rig.faultyDynamo.calls("update:plan") == 1,
      s"the plan write was attempted ${rig.faultyDynamo.calls("update:plan")} times, not once"
    )
    // the query ran once: the planner was called once, nothing was synthesised
    assert(rig.plannerLlm.calls.get == 1 && rig.synthLlm.calls.get == 0)
    // the terminal state is visible: the session ended FAILED with the store reason
    val id = scholarchain.storage.dynamodb.QuerySessions.sessionIdFor("alice", key).toOption.get
    val job = rig.get(s"/v1/jobs/$id")
    assert(job.status == 200 && job.json("status").str == "FAILED", job.body)
    assert(
      job.json("error")("code").str == "DOWNSTREAM_UNAVAILABLE" &&
        job.json("error")("reasonCode").str == "STORE_UNAVAILABLE",
      job.body
    )
  }

  test(
    "regression D-1 (rag-engineer, fixed in R-1): a graph outage during a query is a 503, and no downstream error text reaches the reply"
  ) {
    val rig = newRig(Map(ServicesRig.svc("RETRY_MAX_ATTEMPTS", 1)))
    rig.faultyGraph.failAll = true
    val key = Api.fresh("res-gout")
    val q = rig.post(SvcQuestions.Ok, key)
    rig.faultyGraph.failAll = false
    // the text of the failure that the resolver's abstention carries must never be shown
    assert(!q.body.contains(SvcFaults.Marker), s"downstream error text in the reply: ${q.body}")
    assert(
      !q.body.contains("services-circuit-open"),
      s"internal fault token in the reply: ${q.body}"
    )
    // an outage of the graph is a dependency failure, not an answer about the data
    assert(q.status == 503 && q.errorCode == "DOWNSTREAM_UNAVAILABLE", s"${q.status} ${q.body}")
  }

  test(
    "regression D-2 (rag-engineer, fixed in R-1): a graph outage is not stored as a 200 abstention under the idempotency key"
  ) {
    val rig = newRig(Map(ServicesRig.svc("RETRY_MAX_ATTEMPTS", 1)))
    rig.faultyGraph.failAll = true
    val key = Api.fresh("res-gout2")
    rig.post(SvcQuestions.Ok, key)
    rig.faultyGraph.failAll = false
    // after the outage the same key must not keep answering "needs a researcher to be chosen"
    val replay = rig.post(SvcQuestions.Ok, key)
    assert(!(replay.status == 200 && replay.json("status").str == "ABSTAINED"), replay.body)
  }

  test("a downstream that never answers is cut at the call timeout and reported as unavailable") {
    val rig = newRig(
      Map(
        "SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS" -> "400",
        ServicesRig.svc("RETRY_MAX_ATTEMPTS", 1),
        ServicesRig.svc("BREAKER_FAILURE_THRESHOLD", 100)
      )
    )
    val hang = new CountDownLatch(1)
    try
      rig.faultyGraph.hang = Some(hang)
      val t0 = System.nanoTime()
      val r = node(rig)
      val ms = (System.nanoTime() - t0) / 1_000_000L
      assertDownstream("graph hang", r)
      assert(ms < 5000, s"the request waited ${ms} ms for a hung graph")
      assert(ms >= 300, s"the timeout fired early (${ms} ms)")
      rig.faultyGraph.hang = None
      rig.faultyDynamo.hang = Some(hang)
      val t1 = System.nanoTime()
      val j = rig.get("/v1/jobs/" + scholarchain.storage.dynamodb.QuerySessions.sessionIdFor(
        "alice",
        "res-hang-key"
      ).toOption.get)
      assertDownstream("dynamo hang", j)
      assert((System.nanoTime() - t1) / 1_000_000L < 5000)
    finally
      hang.countDown()
      rig.faultyDynamo.hang = None
    waitFor("the pool to recover")(node(rig).status == 200)
    val metrics = rig.get("/metrics", SvcKeys.Scrape).body
    assert(
      metrics.contains("""scholarchain_downstream_timeouts_total{downstream="graph"} 1"""),
      metrics
    )
  }

  test(
    "a store outage on the query path is 503 with Retry-After and the same key works after recovery"
  ) {
    val rig = newRig()
    val key = Api.fresh("res-store")
    rig.faultyDynamo.failAll = true
    val r = rig.post(SvcQuestions.Ok, key)
    rig.faultyDynamo.failAll = false
    assertDownstream("dynamo outage", r)
    assert(Api.get(rig.base, "/healthz").status == 200)
    val again = rig.post(SvcQuestions.Ok, key)
    assert(again.status == 200, s"${again.status} ${again.body}")
  }

  // ---------------------------------------------------------------- readiness

  test("readiness flips on an embedding model mismatch and back, while liveness stays 200") {
    val rig = newRig()
    assert(Api.get(rig.base, "/readyz").status == 200)
    rig.serve(ServicesRig.OtherEmbedModel)
    rig.reopen()
    val r = Api.get(rig.base, "/readyz")
    assert(r.status == 503 && r.json("status").str == "not_ready", r.body)
    assert(r.json("notReadyCodes").arr.map(_.str) == Vector("EMBEDDING_MODEL_MISMATCH"), r.body)
    assert(Api.get(rig.base, "/healthz").status == 200)
    assert(
      !r.body.contains(ServicesRig.EmbedModelId),
      "the model identity must not be in the probe body"
    )
    rig.serve(Phase9Vectors.model)
    rig.reopen()
    assert(Api.get(rig.base, "/readyz").status == 200)
  }

  test("a service that starts with the wrong embedding model is alive and not ready") {
    val rig = newRig()
    val bad = new ServicesRig(vectorModel = Some(ServicesRig.OtherEmbedModel))
    rigs += bad
    assert(Api.get(bad.base, "/healthz").status == 200)
    assert(Api.get(bad.base, "/readyz").status == 503)
    assert(Api.get(rig.base, "/readyz").status == 200) // control: same code, the right model
  }

  test("a failed port refresh keeps the old port serving and does not flip liveness") {
    val rig = newRig()
    assert(node(rig).status == 200)
    rig.graphUp = false
    rig.reopen()
    assert(Api.get(rig.base, "/healthz").status == 200)
    assert(node(rig).status == 200, "the previously opened port must keep serving")
    rig.graphUp = true
    rig.reopen()
    assert(node(rig).status == 200)
  }
