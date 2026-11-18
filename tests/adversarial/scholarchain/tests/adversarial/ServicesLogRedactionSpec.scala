package scholarchain.tests.adversarial

import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

import scala.util.Try

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import org.slf4j.LoggerFactory

import scholarchain.tests.support.*

/** T1, item 8 (log redaction). The service logs of the whole suite are captured through the real
  * logger (`scholarchain.services`, via the SLF4J binding on the test classpath). Every API key
  * secret, Idempotency-Key and question text any T1 spec sends is registered by the HTTP helper;
  * this spec adds hostile traffic of its own and then checks that no registered value, no
  * credential-shaped token and no downstream error text is in any captured line.
  *
  * Non-vacuity: the capture is shown to see real access lines, the check is shown to fire on a line
  * planted through the same logger, and the number of access lines equals the number of requests.
  */
class ServicesLogRedactionSpec extends AnyFunSuite with BeforeAndAfterAll:
  private val rig = new ServicesRig()
  private val tag = UUID.randomUUID().toString.take(8)

  override def afterAll(): Unit =
    rig.close()
    LogCapture.assertClean()

  /** This test's access lines only: filtered by its own unique request IDs, so lines other suites
    * write to the same logger in parallel can never enter the count; and waited for (bounded),
    * because the server logs the access line after it has written the response.
    */
  private def accessLines(ids: Set[String], expected: Int): Vector[ujson.Value] =
    LogCapture.awaitEvent(ids, "access", expected)

  test("the capture sees the real access log: one JSON line per request, in the fixed field set") {
    val ids = (1 to 10).map(i => f"log-cnt-$tag-$i%02d").toSet
    ids.foreach { id =>
      val r = Api.get(rig.base, "/healthz", None, Map("X-Request-Id" -> id))
      assert(r.status == 200)
    }
    val lines = accessLines(ids, ids.size)
    assert(lines.size == ids.size, s"${lines.size} access lines for ${ids.size} requests")
    assert(lines.map(_("requestId").str).toSet == ids)
    val allowed = Set(
      "event",
      "requestId",
      "traceId",
      "method",
      "route",
      "status",
      "durationMs",
      "keyId",
      "error"
    )
    lines.foreach(l => assert(l.obj.keySet.subsetOf(allowed), l.toString))
  }

  test(
    "regression D-4 (service-engineer, fixed in S-1): the access log writes durationMs as a JSON number, not a string"
  ) {
    val id = s"log-num-$tag"
    Api.get(rig.base, "/healthz", None, Map("X-Request-Id" -> id))
    val line = accessLines(Set(id), 1).head
    assert(line("durationMs").isInstanceOf[ujson.Num], s"durationMs is ${line("durationMs")}")
    assert(line("status").isInstanceOf[ujson.Num])
  }

  test("hostile traffic leaves no question, key, secret or downstream text in any log line") {
    val qSecret = s"SENTINELQ$tag" + "alpha"
    val boom = s"boom-secret-$tag"
    val badSecret = ("w" + tag).padTo(40, 'w')
    val ids = collection.mutable.Set.empty[String]
    def rid(): Map[String, String] =
      val id = s"log-mix-$tag-${ids.size}"
      ids += id
      Map("X-Request-Id" -> id)

    // success, replay, conflict
    val key = Api.fresh(s"LOGKEY$tag")
    assert(Api.post(
      rig.base,
      s"Compare the communities of Alice Arden and Bruno Brandt between 2020 and 2021. $qSecret",
      key,
      SvcKeys.Alice,
      None,
      rid()
    ).status < 500)
    Api.post(
      rig.base,
      s"Compare the communities of Alice Arden and Bruno Brandt between 2020 and 2021. $qSecret",
      key,
      SvcKeys.Alice,
      None,
      rid()
    )
    Api.post(rig.base, s"Another question $qSecret differs", key, SvcKeys.Alice, None, rid())
    // authentication failures, with the secret and the whole header in several shapes
    Api.postBytes(
      rig.base,
      "{}".getBytes(UTF_8),
      Some(Api.fresh(s"LOGKEY$tag")),
      s"alice~$badSecret",
      rid()
    )
    Api.postBytes(
      rig.base,
      "{}".getBytes(UTF_8),
      Some(Api.fresh(s"LOGKEY$tag")),
      s"nobody~$badSecret",
      rid()
    )
    Api.send(rig.base, "GET", "/v1/jobs/x", Map("Authorization" -> s"Basic $badSecret") ++ rid())
    Api.send(
      rig.base,
      "GET",
      "/v1/jobs/x",
      Map("Authorization" -> s"Bearer $badSecret${"z" * 300}") ++ rid()
    )
    Api.postBytes(
      rig.base,
      "{}".getBytes(UTF_8),
      Some(Api.fresh(s"LOGKEY$tag")),
      SvcKeys.Reader,
      rid()
    )
    // malformed bodies that quote the question and the key
    Api.postBytes(
      rig.base,
      s"""{"question":"$qSecret""".getBytes(UTF_8),
      Some(Api.fresh(s"LOGKEY$tag")),
      SvcKeys.Alice,
      rid()
    )
    Api.postBytes(
      rig.base,
      s"""{"question":"$qSecret","other":1}""".getBytes(UTF_8),
      Some(s"bad key LOGKEY$tag"),
      SvcKeys.Alice,
      rid()
    )
    Api.postBytes(
      rig.base,
      s"""{"question":"$qSecret\u0007"}""".getBytes(UTF_8),
      Some(Api.fresh(s"LOGKEY$tag")),
      SvcKeys.Alice,
      rid()
    )
    Api.postBytes(
      rig.base,
      ("x" * 40000).getBytes(UTF_8),
      Some(Api.fresh(s"LOGKEY$tag")),
      SvcKeys.Alice,
      rid()
    )
    // path and query-string secrets
    Api.get(rig.base, s"/v1/jobs/SENTINELP$tag", Some(SvcKeys.Alice), rid())
    Api.get(
      rig.base,
      s"/v1/graph/nodes/${Phase9Graph.id("alice")}?apiKey=SENTINELK$tag",
      Some(SvcKeys.Alice),
      rid()
    )
    LogCapture.register(s"SENTINELP$tag")
    LogCapture.register(s"SENTINELK$tag")
    // downstream and untyped faults whose text must not be logged
    rig.faultyDynamo.failAll = true
    Api.post(
      rig.base,
      s"Compare the communities of Alice Arden and Bruno Brandt between 2020 and 2021. $qSecret",
      Api.fresh(s"LOGKEY$tag"),
      SvcKeys.Alice,
      None,
      rid()
    )
    rig.faultyDynamo.failAll = false
    rig.plannerLlm.boom = Some(boom)
    val r500 = Api.post(
      rig.base,
      s"Compare the communities of Alice Arden and Bruno Brandt between 2020 and 2021. $qSecret two",
      Api.fresh(s"LOGKEY$tag"),
      SvcKeys.Alice,
      None,
      rid()
    )
    rig.plannerLlm.boom = None
    assert(!r500.body.contains(boom) && !r500.body.contains("IllegalState"), r500.body)
    LogCapture.register(boom)

    val mine = accessLines(ids.toSet, ids.size)
    assert(mine.size == ids.size, s"${mine.size} access lines for ${ids.size} requests")
    val secrets = LogCapture.registered
    assert(
      secrets.exists(_.contains(qSecret)) && secrets.contains(badSecret) && secrets.contains(boom)
    )
    val text = LogCapture.captured
    assert(text.nonEmpty)
    assert(
      LogCapture.leaks(text, secrets).isEmpty,
      LogCapture.leaks(text, secrets).headOption.toString
    )
    // credential-shaped content, whatever the value
    val shapes = Vector(
      "Bearer",
      "Authorization",
      "Idempotency",
      "arn:aws",
      "secretsmanager",
      "AKIA",
      "BEGIN PRIVATE",
      "password",
      SvcFaults.Marker,
      "sc-test-",
      SvcKeys.AliceSecret,
      SvcKeys.BobSecret,
      SvcKeys.ScrapeSecret,
      SvcKeys.ReaderSecret,
      SvcKeys.CarolSecret
    )
    shapes.foreach(sh => assert(!text.exists(_.contains(sh)), s"'$sh' appears in a log line"))
    // an unexpected fault is logged by class and place, nothing else
    val faults = text.flatMap(l => Try(ujson.read(l)).toOption).filter(_.obj.get(
      "event"
    ).exists(_.str == "fault"))
    faults.foreach { f =>
      assert(f.obj.keySet == Set("event", "requestId", "traceId", "where", "exception"), f.toString)
    }
  }

  test(
    "the leak check is not vacuous: a line planted through the same logger is captured and flagged"
  ) {
    val planted = s"PLANTED$tag-token"
    LoggerFactory.getLogger("scholarchain.services").info(s"Authorization: Bearer $planted")
    val hit = LogCapture.leaks(LogCapture.captured, Vector(planted))
    assert(hit.size == 1 && hit.head._1.contains(s"Bearer $planted"), hit.toString)
    // and the pure check does not fire on clean text
    assert(LogCapture.leaks(Vector("""{"event":"access"}"""), Vector(planted)).isEmpty)
  }

  test(
    "D-03 item 10: lines written by other suites through the same logger never enter this test's view"
  ) {
    val mineId = s"log-own-$tag"
    val foreignId = s"log-foreign-$tag"
    val logger = LoggerFactory.getLogger("scholarchain.services")
    // a foreign suite's access line, planted through the real logger with another request ID
    logger.info(
      ujson.write(ujson.Obj(
        "event" -> "access",
        "requestId" -> foreignId,
        "status" -> ujson.Num(200)
      ))
    )
    assert(Api.get(rig.base, "/healthz", None, Map("X-Request-Id" -> mineId)).status == 200)
    assert(
      LogCapture.captured.exists(_.contains(foreignId)),
      "the planted line is captured globally"
    )
    val mine = accessLines(Set(mineId), 1)
    assert(mine.size == 1 && mine.head("requestId").str == mineId, mine.toString)
    assert(accessLines(Set(mineId), 1).forall(_("requestId").str != foreignId))
    assert(LogCapture.forRequests(Set(foreignId)).size == 1)
    assert(LogCapture.forRequests(Set(mineId)).forall(!_.toString.contains(foreignId)))
  }

  test("D-03 item 10: install() returns only once the appender is attached, from any thread") {
    val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
    val results =
      try
        val futures = (1 to 8).map { i =>
          pool.submit(new java.util.concurrent.Callable[Boolean]:
            def call(): Boolean =
              LogCapture.install()
              val marker = s"install-race-$tag-$i"
              LoggerFactory.getLogger("scholarchain.services").info(marker)
              LogCapture.captured.contains(marker))
        }
        futures.map(_.get(30, java.util.concurrent.TimeUnit.SECONDS).booleanValue)
      finally pool.shutdownNow()
    assert(results.forall(identity), results.toString)
  }

  test(
    "D-03 item 10: a line logged AFTER the reply (as the server does) is waited for; a line that never comes is reported as missing, not invented"
  ) {
    val id = s"log-late-$tag"
    val late = new Thread(() =>
      Thread.sleep(300)
      LoggerFactory.getLogger("scholarchain.services").info(
        ujson.write(ujson.Obj("event" -> "access", "requestId" -> id, "status" -> ujson.Num(200)))
      )
    )
    late.start()
    // nothing yet: the reply has "been seen" but the line is not logged
    assert(LogCapture.forRequests(Set(id)).isEmpty)
    val got = LogCapture.awaitEvent(Set(id), "access", 1)
    late.join()
    assert(got.size == 1 && got.head("requestId").str == id, got.toString)
    // a line that is never logged: the wait ends at the timeout and reports 0, so a lost line is
    // still a test failure
    val never = LogCapture.awaitEvent(Set(s"log-never-$tag"), "access", 1, timeoutMs = 200L)
    assert(never.isEmpty)
  }
