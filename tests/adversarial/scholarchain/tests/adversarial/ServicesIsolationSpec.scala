package scholarchain.tests.adversarial

import java.util.concurrent.CountDownLatch

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.dynamodb.QuerySessions
import scholarchain.tests.support.*

/** T1, item 4 (principal isolation). For jobs, results, evidence and explain, a principal that does
  * not own a record gets the answer a missing record gets, byte for byte, so the existence of
  * another principal's work does not leak. The owner of an expired record is told so (410) and
  * everybody else still gets the 404. The tests run in order: the expiry test is last because it
  * moves the clock.
  */
class ServicesIsolationSpec extends AnyFunSuite with BeforeAndAfterAll:
  private val clock = new SvcClock
  private val rig = new ServicesRig(clock = clock)

  override def afterAll(): Unit =
    rig.close()
    LogCapture.assertClean()

  private val Fixed = Map(
    "X-Request-Id" -> "iso-req-0001",
    "traceparent" -> "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
  )

  private val keyA = Api.fresh("iso-alice")
  private lazy val answer: Reply = rig.post(SvcQuestions.Ok, keyA)
  private lazy val jobId: String = QuerySessions.sessionIdFor("alice", keyA).toOption.get
  // D-C5 option A: jobs are addressed by the session ID, explain by the incarnation's `qi:` ID
  private lazy val queryId: String = answer.json("queryId").str
  private lazy val evidenceIds: Vector[String] =
    answer.json("evidenceIds").arr.map(_.str).toVector

  private def read(path: String, token: String): Reply =
    Api.get(rig.base, path, Some(token), Fixed)

  /** The parts of a reply that must not differ between "not yours" and "not there". */
  private def fingerprint(r: Reply): (Int, String, Option[String], Option[String], Option[String]) =
    (
      r.status,
      r.body,
      r.header("Content-Type"),
      r.header("Content-Length"),
      r.header("Cache-Control")
    )

  private def missingJob =
    s"/v1/jobs/${QuerySessions.sessionIdFor("carol", Api.fresh("iso-none")).toOption.get}"
  private val missingExplain = "/v1/explain/qi:v1:" + "0" * 32
  private val missingEvidence = "/v1/evidence/ev:v1:" + "0" * 32

  test("control: the owner reads its job, result, evidence and explanation") {
    assert(answer.status == 200 && answer.json("status").str == "ANSWERED", answer.body)
    assert(evidenceIds.nonEmpty)
    assert(read(s"/v1/jobs/$jobId", SvcKeys.Alice).status == 200)
    assert(read(s"/v1/jobs/$jobId/result", SvcKeys.Alice).status == 200)
    assert(queryId.startsWith("qi:v1:") && queryId != jobId, queryId)
    assert(read(s"/v1/explain/$queryId", SvcKeys.Alice).status == 200)
    evidenceIds.foreach(e => assert(read(s"/v1/evidence/$e", SvcKeys.Alice).status == 200, e))
  }

  test("another principal gets the missing-record answer, byte for byte, for jobs and results") {
    val missing = read(missingJob, SvcKeys.Carol)
    assert(missing.status == 404)
    Vector(SvcKeys.Carol, SvcKeys.Bob).foreach { who =>
      val theirs = read(s"/v1/jobs/$jobId", who)
      assert(theirs.status == 404, theirs.body)
      assert(fingerprint(theirs) == fingerprint(missing), s"${theirs.body} vs ${missing.body}")
      val res = read(s"/v1/jobs/$jobId/result", who)
      assert(
        fingerprint(res) == fingerprint(read(missingJob + "/result", who)),
        s"${res.body}"
      )
    }
  }

  test("another principal gets the missing-record answer for explain and for evidence") {
    val absentExplain = read(missingExplain, SvcKeys.Carol)
    assert(absentExplain.status == 404)
    val theirs = read(s"/v1/explain/$queryId", SvcKeys.Carol)
    assert(fingerprint(theirs) == fingerprint(absentExplain), theirs.body)
    // the session ID (the job ID) is not an explain ID: the owner gets the same 404 (documented)
    val bySession = read(s"/v1/explain/$jobId", SvcKeys.Alice)
    assert(
      fingerprint(bySession) == fingerprint(read(missingExplain, SvcKeys.Alice)),
      bySession.body
    )
    Vector(SvcKeys.Carol, SvcKeys.Reader).foreach { who =>
      val missing = read(missingEvidence, who)
      assert(missing.status == 404)
      evidenceIds.foreach { e =>
        val r = read(s"/v1/evidence/$e", who)
        assert(fingerprint(r) == fingerprint(missing), s"$e: ${r.status} ${r.body}")
        assert(!r.body.contains(e), "the answer must not repeat a real evidence ID differently")
      }
    }
  }

  test(
    "evidence is visible only through the caller's own bundle: after carol asks, carol reads it"
  ) {
    val carolKey = Api.fresh("iso-carol")
    val before = read(s"/v1/evidence/${evidenceIds.head}", SvcKeys.Carol)
    assert(before.status == 404)
    val own = rig.post(SvcQuestions.Ok, carolKey, SvcKeys.Carol)
    assert(own.status == 200)
    // evidence IDs are content addressed, so the same question cites the same items
    assert(own.json("evidenceIds") == answer.json("evidenceIds"))
    val after = read(s"/v1/evidence/${evidenceIds.head}", SvcKeys.Carol)
    assert(after.status == 200, after.body)
    assert(after.json("queryId") == own.json("queryId"), after.body)
    assert(after.json("queryId") != answer.json("queryId"))
    // alice's own view still names alice's query, not carol's
    val mine = read(s"/v1/evidence/${evidenceIds.head}", SvcKeys.Alice)
    assert(mine.json("queryId").str == queryId)
  }

  test("a job that is accepted and not yet begun is not visible to another principal either") {
    val gate = new CountDownLatch(1)
    rig.plannerLlm.gate = Some(gate)
    val key = Api.fresh("iso-inflight")
    val id = QuerySessions.sessionIdFor("alice", key).toOption.get
    try
      val accepted = rig.post(SvcQuestions.Ok, key, mode = Some("async"))
      assert(accepted.status == 202, accepted.body)
      val mine = read(s"/v1/jobs/$id", SvcKeys.Alice)
      assert(mine.status == 200 && Set("QUEUED", "RUNNING")(mine.json("status").str), mine.body)
      val theirs = read(s"/v1/jobs/$id", SvcKeys.Carol)
      assert(fingerprint(theirs) == fingerprint(read(missingJob, SvcKeys.Carol)), theirs.body)
      val res = read(s"/v1/jobs/$id/result", SvcKeys.Carol)
      assert(res.status == 404, res.body)
    finally gate.countDown()
    val done = Api.awaitJob(rig.base, id, SvcKeys.Alice, Set("COMPLETED", "FAILED"))
    assert(done.json("status").str == "COMPLETED", done.body)
    rig.plannerLlm.gate = None
  }

  test(
    "an expired record is 410 for its owner and still the missing-record 404 for everybody else"
  ) {
    // control: nothing is expired yet
    assert(read(s"/v1/jobs/$jobId", SvcKeys.Alice).status == 200)
    clock.advance((86400L + 120L) * 1000L)
    val ownerPaths = Vector(
      s"/v1/jobs/$jobId",
      s"/v1/jobs/$jobId/result",
      s"/v1/evidence/${evidenceIds.head}"
    )
    ownerPaths.foreach { p =>
      val r = read(p, SvcKeys.Alice)
      assert(r.status == 410 && r.errorCode == "EXPIRED", s"$p: ${r.status} ${r.body}")
    }
    // CHANGED by repair-14 (S-7, pending human decision): explain by an expired incarnation is the
    // missing-record 404 for the owner too, because the expired lookup carries no principal
    val ownerExplain = read(s"/v1/explain/$queryId", SvcKeys.Alice)
    assert(ownerExplain.status == 404, s"${ownerExplain.status} ${ownerExplain.body}")
    assert(fingerprint(ownerExplain) == fingerprint(read(missingExplain, SvcKeys.Alice)))
    // the owner can tell "expired" from "absent", so the identical 404 of the others is a decision
    assert(
      fingerprint(read(s"/v1/jobs/$jobId", SvcKeys.Alice)) !=
        fingerprint(read(missingJob, SvcKeys.Alice))
    )
    Vector(
      (s"/v1/jobs/$jobId", missingJob, SvcKeys.Carol),
      (s"/v1/jobs/$jobId", missingJob, SvcKeys.Bob),
      (s"/v1/jobs/$jobId/result", missingJob + "/result", SvcKeys.Carol),
      (s"/v1/explain/$queryId", missingExplain, SvcKeys.Carol),
      (s"/v1/evidence/${evidenceIds.head}", missingEvidence, SvcKeys.Reader)
    ).foreach { (real, absent, who) =>
      val theirs = read(real, who)
      assert(theirs.status == 404, s"$real as $who: ${theirs.status} ${theirs.body}")
      assert(fingerprint(theirs) == fingerprint(read(absent, who)), real)
    }
  }
