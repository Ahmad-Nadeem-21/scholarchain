package scholarchain.tests.adversarial

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Try

import org.apache.logging.log4j.{Level, LogManager}
import org.apache.logging.log4j.core.{LogEvent, LoggerContext}
import org.apache.logging.log4j.core.appender.AbstractAppender
import org.apache.logging.log4j.core.config.Property
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.neptune.read.*
import scholarchain.tests.support.*

/** T-C category 20: log redaction on the FAILURE paths of categories 15, 16, 18 and 19, which
  * `ServicesLogRedactionSpec` (happy path, hostile requests, a store outage, a thrown model fault)
  * does not drive: a graph that throws with a secret in its message, graph timeouts, lost
  * acknowledgements, conflicts between instances, replays, session write failures, an open breaker.
  *
  * A second appender records, for every event of the service logger, the message AND the thrown
  * exception with its whole cause chain and stack, so a log call that passes a `Throwable` to the
  * logger (which prints a message and a stack trace) is caught as well. The checks are on the whole
  * capture of the scenario:
  *
  *   - no sentinel (question text, key, bearer secret, exception message, store message) in any
  *     line, thrown message or stack text;
  *   - every line is a JSON object of one of the three declared events with exactly its declared
  *     fields, and no event carries a Throwable.
  */
class ServicesFaultLogSpec extends AnyFunSuite with BeforeAndAfterAll:
  private val rigs = scala.collection.mutable.ArrayBuffer.empty[ServicesRig]
  private given ExecutionContext = ExecutionContext.global
  private val tag = java.util.UUID.randomUUID().toString.take(8)

  private final case class Captured(line: String, thrown: Option[String])
  private val events = new java.util.concurrent.ConcurrentLinkedQueue[Captured]()

  private def newRig(
      env: Map[String, String] = Map.empty,
      clock: SvcClock = new SvcClock,
      share: Option[ServicesRig] = None
  ): ServicesRig =
    val r = new ServicesRig(env, clock, shareStoreWith = share)
    rigs += r
    r

  override def beforeAll(): Unit =
    LogCapture.install()
    val ctx = LogManager.getContext(false).asInstanceOf[LoggerContext]
    val app =
      new AbstractAppender("svc-fault-capture-" + tag, null, null, true, Property.EMPTY_ARRAY):
        def append(e: LogEvent): Unit =
          val t = Option(e.getThrown).map { th =>
            val sw = new java.io.StringWriter
            th.printStackTrace(new java.io.PrintWriter(sw))
            sw.toString
          }
          events.add(Captured(e.getMessage.getFormattedMessage, t))
          ()
    app.start()
    val cfg = ctx.getConfiguration
    cfg.addAppender(app)
    cfg.getLoggerConfig("scholarchain.services").addAppender(app, Level.INFO, null)
    ctx.updateLoggers()

  override def afterAll(): Unit =
    rigs.foreach(_.close())
    LogCapture.assertClean()

  private def captured: Vector[Captured] = events.asScala.toVector

  private val Declared: Map[String, Set[String]] = Map(
    "access" -> Set(
      "event",
      "requestId",
      "traceId",
      "method",
      "route",
      "status",
      "durationMs",
      "keyId",
      "error"
    ),
    "fault" -> Set("event", "requestId", "traceId", "where", "exception"),
    "stage-write-failure" -> Set("event", "sessionId", "stage", "errorClass"),
    "query-ref-missing" -> Set("event", "sessionId", "phase", "kind")
  )

  /** The log lines added since `from`, checked against the sentinels. */
  private def assertClean(
      from: Int,
      sentinels: Seq[String],
      what: String,
      register: Boolean = true
  ): Vector[ujson.Obj] =
    val mine = captured.drop(from)
    if register then sentinels.foreach(s => LogCapture.register(s))
    val bad =
      for c <- mine; s <- sentinels if c.line.contains(s) || c.thrown.exists(_.contains(s))
      yield (s, c.line.take(200))
    assert(bad.isEmpty, s"$what: sentinel in a log record: ${bad.headOption}")
    assert(
      mine.forall(_.thrown.isEmpty),
      s"$what: a record carries a Throwable: ${mine.find(_.thrown.nonEmpty).flatMap(_.thrown).map(_.take(200))}"
    )
    val parsed = mine.map(c => Try(ujson.read(c.line)).toOption.collect { case o: ujson.Obj => o })
    assert(
      parsed.forall(_.isDefined),
      s"$what: a record is not a JSON object: ${mine.zip(parsed).find(_._2.isEmpty).map(_._1.line.take(200))}"
    )
    val objs = parsed.flatten
    objs.foreach { o =>
      val ev = o.value.get("event").map(_.str).getOrElse("")
      assert(Declared.contains(ev), s"$what: undeclared event '$ev': ${ujson.write(o).take(200)}")
      assert(
        o.obj.keySet.subsetOf(Declared(ev)),
        s"$what: undeclared fields: ${o.obj.keySet.toSet.diff(Declared(ev))}"
      )
    }
    objs

  // a graph port that throws, with a secret in the message and in a cause
  private final class ThrowingGraph(secret: String) extends GraphReadPort:
    val calls = new AtomicInteger(0)
    private def boom(): Nothing =
      calls.incrementAndGet()
      throw new IllegalStateException(
        s"connection failed for $secret",
        new RuntimeException(secret)
      )
    def researcher(q: ResearcherLookup) = boom()
    def coauthors(q: CoauthorsQuery) = boom()
    def coauthorEdge(q: CoauthorEdgeQuery) = boom()
    def neighbourhood(q: NeighbourhoodQuery) = boom()
    def candidatesByNormalizedName(q: MentionsByNormalizedNameQuery) = boom()
    def rankByMetric(q: RankByMetricQuery) = boom()

  private def question(tagged: String): String =
    s"${SvcQuestions.Ok} Context $tagged please."

  test(
    "20. a graph that throws with a secret in its message: 500 with a fixed body, the log names the class only"
  ) {
    val rig = newRig()
    val secret = s"graph-secret-$tag-throw"
    val from = captured.size
    val thrower = new ThrowingGraph(secret)
    rig.faultyGraph.inner = thrower
    val qs = question(s"QTHROW$tag")
    val key = Api.fresh(s"LKTHROW$tag")
    val r = rig.post(qs, key)
    val node = rig.get(s"/v1/graph/nodes/${Phase9Graph.id("alice")}")
    assert(thrower.calls.get >= 1, "the throwing graph was never reached")
    assert(r.status >= 500 && node.status >= 500, s"${r.status} / ${node.status}")
    Vector(r, node).foreach { x =>
      assert(
        !x.body.contains(secret) && !x.body.contains("IllegalState") && !x.body.contains(
          "connection failed"
        ),
        x.body
      )
    }
    val objs =
      assertClean(from, Seq(secret, qs, key, SvcKeys.AliceSecret, "connection failed"), "thrown")
    val faults = objs.filter(_("event").str == "fault")
    assert(faults.nonEmpty, "an unexpected fault was not logged at all")
    faults.foreach(f => assert(f("exception").str == "java.lang.IllegalStateException", f.toString))
  }

  test(
    "20. graph timeouts, retries, an open breaker and the 503s they cause leave no downstream text in any record"
  ) {
    val rig = newRig(
      Map(
        ServicesRig.svc("BREAKER_FAILURE_THRESHOLD", 3),
        ServicesRig.svc("RETRY_MAX_ATTEMPTS", 2)
      )
    )
    val from = captured.size
    val qs = question(s"QTIMEOUT$tag")
    val keys = (1 to 4).map(i => Api.fresh(s"LKTIME$tag$i"))
    rig.faultyGraph.failAll = true
    val replies = keys.map(k => rig.post(qs, k))
    rig.faultyGraph.failAll = false
    assert(replies.forall(_.status == 503), replies.map(_.status).toString)
    assert(rig.faultyGraph.injected >= 3, "the faults were not hit")
    assert(
      rig.get("/v1/graph/nodes/" + Phase9Graph.id("alice")).status == 503,
      "the breaker should be open"
    )
    val objs = assertClean(
      from,
      Seq(SvcFaults.Marker, "services-circuit-open", "services-call-timeout", qs) ++ keys,
      "graph outage"
    )
    assert(objs.exists(o => o("event").str == "access" && o("status").num.toInt == 503))
  }

  test(
    "20. store failures at each session write: the stage-write-failure record holds an ID, a stage and a class, no store text"
  ) {
    val rig = newRig()
    val from = captured.size
    val qs = question(s"QSTORE$tag")
    val keys =
      Vector("update:plan", "update:answer", "update:stage:RETRIEVE", rig.bundleTableTag).map { t =>
        val k = Api.fresh(s"LKSTORE$tag")
        rig.faultyDynamo.clearFaults()
        rig.faultyDynamo.failOnly = Some(Set(t))
        rig.faultyDynamo.failAll = true
        rig.post(qs, k)
        k
      }
    rig.faultyDynamo.clearFaults()
    assert(rig.faultyDynamo.injected >= 3)
    val objs = assertClean(from, Seq(SvcFaults.Marker, qs) ++ keys, "store failures")
    objs.filter(_("event").str == "stage-write-failure").foreach { o =>
      assert(o("errorClass").str.matches("^[A-Za-z0-9_.$]+$"), o.toString)
      assert(o("stage").str.matches("^[A-Za-z_]+$") && o("sessionId").str.length >= 8, o.toString)
    }
  }

  test(
    "20. a query reference that cannot be written logs query-ref-missing with exactly four fields and no warning text"
  ) {
    val rig = newRig()
    val from = captured.size
    val qs = question(s"QREF$tag")
    val key = Api.fresh(s"LKREF$tag")
    rig.faultyDynamo.failOnly = Some(Set(SvcFaultyDynamo.QueryRefPutTag))
    rig.faultyDynamo.failAll = true
    val r = rig.post(qs, key)
    rig.faultyDynamo.clearFaults()
    assert(r.status == 200, r.body)
    assert(rig.faultyDynamo.injected >= 1, "the reference fault was not hit")
    val objs = assertClean(
      from,
      Seq(SvcFaults.Marker, qs, key, SvcKeys.AliceSecret, "query reference not written"),
      "query reference"
    )
    val refs = objs.filter(_("event").str == "query-ref-missing")
    assert(refs.nonEmpty, "no query-ref-missing record was logged")
    val sid = scholarchain.storage.dynamodb.QuerySessions.sessionIdFor("alice", key).toOption.get
    refs.foreach { o =>
      assert(o.obj.keySet == Set("event", "sessionId", "phase", "kind"), o.toString)
      assert(o("sessionId").str == sid, o.toString)
      assert(o("kind").str == "transient", o.toString)
      assert(Set("begin", "recordAnswer", "recordFailure").contains(o("phase").str), o.toString)
    }
    assert(refs.exists(_("phase").str == "begin"), refs.toString)
  }

  test(
    "20. lost acknowledgements, a conflict between instances and replays log only fixed fields"
  ) {
    val a = newRig()
    val b = newRig(share = Some(a))
    val from = captured.size
    val qs = question(s"QCONFLICT$tag")
    val k1 = Api.fresh(s"LKCONF$tag")
    val k2 = Api.fresh(s"LKCONF$tag")
    a.faultyDynamo.failOnly = Some(Set(a.bundleTableTag))
    a.faultyDynamo.failNext = 1
    a.faultyDynamo.applyThenReport = true
    a.post(qs, k1)
    a.faultyDynamo.clearFaults()
    assert(a.post(qs, k2).status == 200)
    assert(b.post(qs, k2).header("Idempotent-Replay").contains("true"))
    assert(b.post(qs + " changed", k2).status == 409)
    assert(a.post(qs, k1).status == 503, "the failed key replays its failure")
    assertClean(from, Seq(SvcFaults.Marker, qs, qs + " changed", k1, k2), "conflicts and replays")
  }

  test(
    "20. rejected and unauthorized traffic during a failure leaves the bearer secret out of every record"
  ) {
    val rig = newRig(Map(
      ServicesRig.svc("MAX_CONCURRENT_REQUESTS", 1),
      ServicesRig.svc("SYNC_WAIT_MS", 3000)
    ))
    val from = captured.size
    val badSecret = s"w$tag".padTo(40, 'w')
    val gate = new CountDownLatch(1)
    rig.plannerLlm.gate = Some(gate)
    val held = Future(rig.post(question(s"QHELD$tag"), Api.fresh(s"LKHELD$tag")))
    val deadline = System.nanoTime() + 10_000_000_000L
    while rig.plannerLlm.calls.get < 1 && System.nanoTime() < deadline do Thread.sleep(10)
    rig.keyStore.fail = true
    val unavailable = Api.get(rig.base, "/v1/jobs/x", Some(s"alice~$badSecret"))
    rig.keyStore.fail = false
    val wrong = Api.get(rig.base, "/v1/jobs/x", Some(s"alice~$badSecret"))
    gate.countDown()
    Await.result(held, 60.seconds)
    assert(
      unavailable.status == 503 && wrong.status == 401,
      s"${unavailable.status} / ${wrong.status}"
    )
    assertClean(
      from,
      Seq(badSecret, "the secret store is down", question(s"QHELD$tag")),
      "auth under failure"
    )
  }

  test(
    "20. the scan is not vacuous: a record planted with a Throwable is caught by the same check"
  ) {
    val from = captured.size
    val planted = s"PLANTED$tag-secret"
    org.slf4j.LoggerFactory.getLogger("scholarchain.services").error(
      s"""{"event":"fault","requestId":"r","traceId":"t","where":"w","exception":"x"}""",
      new RuntimeException(planted)
    )
    val e = intercept[org.scalatest.exceptions.TestFailedException](assertClean(
      from,
      Seq(planted),
      "planted",
      register = false
    ))
    assert(e.getMessage.contains("planted"), e.getMessage)
  }
