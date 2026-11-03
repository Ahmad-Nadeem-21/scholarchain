package scholarchain.tests.adversarial

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}

import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.dynamodb.QuerySessions
import scholarchain.tests.support.*

/** T1, item 3 (idempotency). One service per test, so the model call counters are exact: they count
  * executions, which is what idempotency is about. Each "executes once" test has a control that
  * shows the counter does move when the work really is distinct.
  */
class ServicesIdempotencySpec extends AnyFunSuite with BeforeAndAfterAll:
  private val rigs = scala.collection.mutable.ArrayBuffer.empty[ServicesRig]

  private def newRig(env: Map[String, String] = Map.empty): ServicesRig =
    val r = new ServicesRig(env)
    rigs += r
    r

  override def afterAll(): Unit =
    rigs.foreach(_.close())
    LogCapture.assertClean()

  private def executions(r: ServicesRig): (Int, Int) =
    (r.plannerLlm.calls.get, r.synthLlm.calls.get)

  private def sessionId(principal: String, key: String): String =
    QuerySessions.sessionIdFor(principal, key).fold(e => fail(e.message), identity)

  private def parallel[A](n: Int)(f: Int => A): Vector[A] =
    val pool = Executors.newFixedThreadPool(n)
    try
      given ExecutionContext = ExecutionContext.fromExecutor(pool)
      val start = new CountDownLatch(1)
      val fs = (0 until n).toVector.map { i =>
        Future {
          start.await()
          f(i)
        }
      }
      start.countDown()
      Await.result(Future.sequence(fs), 60.seconds)
    finally pool.shutdownNow()

  test("control: distinct keys from N threads execute N times") {
    val rig = newRig()
    val replies = parallel(6)(i => rig.post(SvcQuestions.Ok, Api.fresh(s"idem-ctl$i")))
    assert(replies.forall(_.status == 200), replies.map(_.body).mkString("\n"))
    assert(executions(rig) == (6, 6), executions(rig).toString)
    assert(replies.map(_.json("queryId").str).distinct.size == 6)
  }

  test("the same key and body from N threads at once executes exactly once") {
    val rig = newRig()
    val key = Api.fresh("idem-same")
    val replies = parallel(8)(_ => rig.post(SvcQuestions.Ok, key))
    replies.foreach(r => assert(r.status == 200 || r.status == 202, s"${r.status} ${r.body}"))
    val id = sessionId("alice", key)
    // D-C5 option A: the job is the session; the query ID is the incarnation's `qi:` ID, and it
    // is null in a 202 given before the session begins
    val qids = replies.map(_.json("queryId")).collect { case ujson.Str(q) => q }.distinct
    assert(qids.size == 1 && qids.head.startsWith("qi:v1:") && qids.head != id, qids.toString)
    replies.filter(_.status == 202).foreach(r => assert(r.json("jobId").str == id, r.body))
    // whoever got 202 can read the same answer from the job
    val done = Api.awaitJob(rig.base, id, SvcKeys.Alice, Set("COMPLETED", "FAILED"))
    assert(done.json("status").str == "COMPLETED", done.body)
    assert(executions(rig) == (1, 1), s"planner/synthesis executions: ${executions(rig)}")
    val answers = replies.filter(_.status == 200).map(_.json)
    assert(answers.nonEmpty)
    assert(answers.map(a => ujson.write(a("claims"))).distinct.size == 1)
    // replays are marked; at most one reply is the original
    assert(replies.count(r => r.status == 200 && r.header("Idempotent-Replay").isEmpty) <= 1)
  }

  test("a sequential repeat replays the stored answer and executes nothing") {
    val rig = newRig()
    val key = Api.fresh("idem-seq")
    val first = rig.post(SvcQuestions.Ok, key)
    assert(first.status == 200 && first.header("Idempotent-Replay").isEmpty)
    val before = executions(rig)
    val again = rig.post(SvcQuestions.Ok, key)
    assert(again.status == 200 && again.header("Idempotent-Replay").contains("true"))
    assert(again.json == first.json)
    assert(executions(rig) == before)
  }

  test("an omitted mode, an explicit sync mode and reordered fields are the same request") {
    val rig = newRig()
    val key = Api.fresh("idem-canon")
    val q = SvcQuestions.Ok
    assert(Api.postBytes(
      rig.base,
      ujson.write(ujson.Obj("question" -> q)).getBytes(UTF_8),
      Some(key),
      SvcKeys.Alice
    ).status == 200)
    val before = executions(rig)
    val explicit = Api.postBytes(
      rig.base,
      ujson.write(ujson.Obj("question" -> q, "mode" -> "sync")).getBytes(UTF_8),
      Some(key),
      SvcKeys.Alice
    )
    val reordered = Api.postBytes(
      rig.base,
      ujson.write(ujson.Obj("mode" -> "sync", "question" -> q)).getBytes(UTF_8),
      Some(key),
      SvcKeys.Alice
    )
    val spaced = Api.postBytes(
      rig.base,
      s"""  { "mode" : "sync" ,\n "question" : ${ujson.write(q)} }  """.getBytes(UTF_8),
      Some(key),
      SvcKeys.Alice
    )
    Vector(explicit, reordered, spaced).foreach { r =>
      assert(r.status == 200 && r.header("Idempotent-Replay").contains("true"), r.body)
    }
    assert(executions(rig) == before)
  }

  test(
    "the same key with a different body is 409, executes nothing, and leaves the original intact"
  ) {
    val rig = newRig()
    val key = Api.fresh("idem-409")
    val first = rig.post(SvcQuestions.Ok, key)
    assert(first.status == 200)
    val before = executions(rig)
    val variants = Vector(
      SvcQuestions.Variant,
      SvcQuestions.Ok + " ",
      SvcQuestions.Ok.toUpperCase,
      SvcQuestions.Unsupported
    )
    variants.foreach { q =>
      val r = rig.post(q, key)
      assert(r.status == 409 && r.errorCode == "IDEMPOTENCY_CONFLICT", s"$q: ${r.body}")
    }
    // the mode is part of the request too
    val asAsync = rig.post(SvcQuestions.Ok, key, mode = Some("async"))
    assert(asAsync.status == 409, asAsync.body)
    assert(executions(rig) == before)
    val again = rig.post(SvcQuestions.Ok, key)
    assert(again.status == 200 && again.json == first.json, "the original request is unaffected")
  }

  test("a conflicting key is also 409 while the first run is still in progress") {
    val rig = newRig()
    val gate = new CountDownLatch(1)
    rig.plannerLlm.gate = Some(gate)
    val key = Api.fresh("idem-409b")
    try
      val first = rig.post(SvcQuestions.Ok, key, mode = Some("async"))
      assert(first.status == 202, first.body)
      val clash = rig.post(SvcQuestions.Variant, key, mode = Some("async"))
      assert(clash.status == 409 && clash.errorCode == "IDEMPOTENCY_CONFLICT", clash.body)
      val same = rig.post(SvcQuestions.Ok, key, mode = Some("async"))
      assert(same.status == 202 && same.json("jobId") == first.json("jobId"))
      assert(same.header("Idempotent-Replay").contains("true"))
    finally gate.countDown()
    val done =
      Api.awaitJob(rig.base, sessionId("alice", key), SvcKeys.Alice, Set("COMPLETED", "FAILED"))
    assert(done.json("status").str == "COMPLETED", done.body)
    assert(executions(rig) == (1, 1), executions(rig).toString)
  }

  test("the same key from another principal is an independent session") {
    val rig = newRig()
    val key = Api.fresh("idem-two")
    val a = rig.post(SvcQuestions.Ok, key, SvcKeys.Alice)
    val c = rig.post(SvcQuestions.Ok, key, SvcKeys.Carol)
    assert(a.status == 200 && c.status == 200)
    assert(a.header("Idempotent-Replay").isEmpty && c.header("Idempotent-Replay").isEmpty)
    assert(a.json("queryId").str.startsWith("qi:v1:") && c.json("queryId").str.startsWith("qi:v1:"))
    assert(a.json("queryId").str != sessionId("alice", key))
    assert(c.json("queryId").str != sessionId("carol", key))
    assert(sessionId("alice", key) != sessionId("carol", key))
    assert(a.json("queryId") != c.json("queryId"))
    assert(executions(rig) == (2, 2))
    // carol may even use a different body with the key alice used
    val other = rig.post(SvcQuestions.Variant, key, SvcKeys.Bob)
    assert(other.status == 200, other.body)
    // and neither sees the other's session
    assert(rig.get(s"/v1/jobs/${sessionId("alice", key)}", SvcKeys.Carol).status == 404)
    assert(rig.get(s"/v1/jobs/${sessionId("carol", key)}", SvcKeys.Alice).status == 404)
  }

  test("a client-chosen X-Request-Id never causes a re-execution (10a security finding)") {
    val rig = newRig(Map(ServicesRig.svc("SYNC_WAIT_MS", 300)))
    val gate = new CountDownLatch(1)
    rig.plannerLlm.gate = Some(gate)
    val key = Api.fresh("idem-rid")
    val rid = Map("X-Request-Id" -> "client-chosen-rid-0001")
    try
      // run 1 is held inside the planner: its session is still RECEIVED
      val first = Api.post(rig.base, SvcQuestions.Ok, key, SvcKeys.Alice, None, rid)
      assert(first.status == 202, first.body)
      assert(first.header("X-Request-Id").contains("client-chosen-rid-0001"))
      val deadline = System.nanoTime() + 10_000_000_000L
      while rig.plannerLlm.calls.get < 1 && System.nanoTime() < deadline do Thread.sleep(10)
      assert(rig.plannerLlm.calls.get == 1)
      // the same key, body and X-Request-Id again, in both modes, and with other request IDs
      val repeats = Vector(
        Api.post(rig.base, SvcQuestions.Ok, key, SvcKeys.Alice, None, rid),
        Api.post(
          rig.base,
          SvcQuestions.Ok,
          key,
          SvcKeys.Alice,
          None,
          Map("X-Request-Id" -> "another-rid-0002")
        ),
        Api.post(rig.base, SvcQuestions.Ok, key, SvcKeys.Alice, None)
      )
      repeats.foreach(r => assert(r.status == 202, s"${r.status} ${r.body}"))
      assert(repeats.map(_.json("jobId")).distinct.size == 1)
      assert(rig.plannerLlm.calls.get == 1, "a repeated request ID restarted the run")
    finally gate.countDown()
    val id = sessionId("alice", key)
    val done = Api.awaitJob(rig.base, id, SvcKeys.Alice, Set("COMPLETED", "FAILED"))
    assert(done.json("status").str == "COMPLETED", done.body)
    assert(executions(rig) == (1, 1), executions(rig).toString)
    // control: a different key with the very same X-Request-Id is a different run
    val other =
      Api.post(rig.base, SvcQuestions.Ok, Api.fresh("idem-rid2"), SvcKeys.Alice, None, rid)
    assert(other.status == 200, other.body)
    assert(executions(rig) == (2, 2))
  }

  test("a failed run replays its failure and does not run again; a new key runs fresh") {
    val rig = newRig()
    rig.plannerLlm.fail = true
    val key = Api.fresh("idem-fail")
    val first = rig.post(SvcQuestions.Ok, key)
    assert(first.status == 503 && first.errorCode == "DOWNSTREAM_UNAVAILABLE", first.body)
    val ran = rig.plannerLlm.calls.get
    assert(ran >= 1)
    rig.plannerLlm.fail = false // the model is healthy again
    val replay = rig.post(SvcQuestions.Ok, key)
    assert(replay.status == 503 && replay.errorCode == "DOWNSTREAM_UNAVAILABLE", replay.body)
    assert(rig.plannerLlm.calls.get == ran, "the failed run was executed again")
    // the job and its result tell the same story
    val id = sessionId("alice", key)
    val job = rig.get(s"/v1/jobs/$id")
    assert(job.status == 200 && job.json("status").str == "FAILED", job.body)
    assert(job.json("error")("code").str == "DOWNSTREAM_UNAVAILABLE")
    assert(rig.get(s"/v1/jobs/$id/result").status == 503)
    // control: the model is healthy, so a new key answers
    val fresh = rig.post(SvcQuestions.Ok, Api.fresh("idem-fail2"))
    assert(fresh.status == 200, fresh.body)
  }

  test(
    "an Idempotency-Key that is missing, empty, too long or has forbidden characters is 400 and creates nothing"
  ) {
    val rig = newRig()
    val before = rig.faultyDynamo.calls("put") + rig.faultyDynamo.calls("update")
    val bad = Vector[Option[String]](
      None,
      Some(""),
      Some(" "),
      Some("has space inside"),
      Some("slash/inside"),
      Some("quote\"inside"),
      Some("semi;colon"),
      Some("a" * 300),
      Some("café-key-01"),
      Some("key,with,commas")
    )
    bad.foreach { k =>
      val r = Api.postBytes(
        rig.base,
        ujson.write(ujson.Obj("question" -> SvcQuestions.Ok)).getBytes(UTF_8),
        k,
        SvcKeys.Alice
      )
      assert(r.status == 400 && r.errorCode == "VALIDATION_FAILED", s"$k: ${r.status} ${r.body}")
    }
    // two Idempotency-Key headers are not read as one key
    val two = Api.send(
      rig.base,
      "POST",
      "/v1/query",
      Map(
        "Authorization" -> s"Bearer ${SvcKeys.Alice}",
        "Content-Type" -> "application/json",
        "Idempotency-Key" -> "dup-key-aaaa"
      ),
      Some(ujson.write(ujson.Obj("question" -> SvcQuestions.Ok)).getBytes(UTF_8)),
      extraHeaders = Seq("Idempotency-Key" -> "dup-key-bbbb")
    )
    assert(two.status == 400, two.body)
    assert(rig.faultyDynamo.calls("put") + rig.faultyDynamo.calls("update") == before)
    assert(executions(rig) == (0, 0))
    // control: a plain key of the same shape works
    assert(rig.post(SvcQuestions.Ok, Api.fresh("idem-ok")).status == 200)
  }
