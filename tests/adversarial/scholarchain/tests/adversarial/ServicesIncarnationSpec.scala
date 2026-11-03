package scholarchain.tests.adversarial

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.dynamodb.QuerySessions
import scholarchain.tests.support.*

/** D-C5 option A, closed at the HTTP level: a session key reused after the retention window starts
  * a new incarnation with its own query ID, so its evidence bundle is a different object. This
  * replaces the T-D5 diagnostic (`ServicesRetentionDiagnosticSpec`, which pinned the old 409 and
  * `ConflictingContent`) and covers the three-way property across storage, rag and services.
  */
class ServicesIncarnationSpec extends AnyFunSuite with BeforeAndAfterAll:
  private val rigs = scala.collection.mutable.ArrayBuffer.empty[ServicesRig]

  override def afterAll(): Unit = rigs.foreach(_.close())

  private def newRig(env: Map[String, String], clock: SvcClock): ServicesRig =
    val r = new ServicesRig(env, clock)
    rigs += r
    r

  private val Retention = Map(ServicesRig.svc("SESSION_RETENTION_SECONDS", 60))

  private def bundleKeys(rig: ServicesRig): Set[String] =
    rig.objects.keys("sc-test-artifacts").filter(_.contains("evidence-bundles/")).toSet

  private def refusals(rig: ServicesRig): Vector[SvcRefusal] =
    import scala.jdk.CollectionConverters.*
    rig.faultyObjects.refusals.asScala.toVector

  test(
    "D-C5 regression: a different body on a reused key after retention is a new incarnation, 200"
  ) {
    val clock = new SvcClock
    val rig = newRig(Retention, clock)
    val key = Api.fresh("inc-reg")
    val first = rig.post(SvcQuestions.Ok, key)
    assert(first.status == 200, first.body)
    clock.advance(61_000L)
    val second = rig.post(SvcQuestions.Variant, key)
    assert(second.status == 200 && second.json("status").str == "ANSWERED", second.body)
    assert(second.header("Idempotent-Replay").isEmpty, "the new incarnation is not a replay")
    // the two bodies cite the same evidence (the bug's trigger) ...
    assert(second.json("evidenceIds") == first.json("evidenceIds"))
    // ... yet nothing in the object store was refused for content, and the bundles differ
    assert(
      !refusals(rig).exists(_.outcome.startsWith("ConflictingContent")),
      refusals(rig).map(_.outcome).toString
    )
    assert(second.json("queryId") != first.json("queryId"))
    assert(second.json("evidenceBundleId") != first.json("evidenceBundleId"))
  }

  test(
    "two incarnations of one session key with identical evidence: distinct bundle keys, query IDs, both answer, explain per incarnation"
  ) {
    val clock = new SvcClock
    val rig = newRig(Retention, clock)
    val key = Api.fresh("inc-two")
    val first = rig.post(SvcQuestions.Ok, key)
    assert(first.status == 200 && first.json("status").str == "ANSWERED", first.body)
    val q1 = first.json("queryId").str
    val keys1 = bundleKeys(rig)
    assert(keys1.size == 1, keys1.toString)
    // while the first incarnation is live, explain resolves it to its own audit
    val ex1 = rig.get(s"/v1/explain/$q1")
    assert(ex1.status == 200 && ex1.json("queryId").str == q1, ex1.body)
    clock.advance(61_000L)
    val second = rig.post(SvcQuestions.Ok, key)
    assert(second.status == 200 && second.json("status").str == "ANSWERED", second.body)
    val q2 = second.json("queryId").str
    assert(q1.startsWith("qi:v1:") && q2.startsWith("qi:v1:") && q1 != q2, s"$q1 $q2")
    assert(second.json("evidenceIds") == first.json("evidenceIds"), "identical evidence")
    assert(second.json("claims") == first.json("claims"), "identical answer content")
    val keys2 = bundleKeys(rig)
    assert(keys2.size == 2 && keys1.subsetOf(keys2), s"S3 bundle keys: $keys2")
    assert(second.json("evidenceBundleId") != first.json("evidenceBundleId"))
    // the live incarnation explains to its own audit
    val ex2 = rig.get(s"/v1/explain/$q2")
    assert(ex2.status == 200 && ex2.json("queryId").str == q2, ex2.body)
    assert(
      ex2.json("audit")("evidence")("bundleId") == second.json("evidenceBundleId"),
      "explain names the second incarnation's bundle"
    )
    assert(ex1.json("audit")("evidence")("bundleId") == first.json("evidenceBundleId"))
    // the retired incarnation is no longer explainable and is not served as the new one
    val old = rig.get(s"/v1/explain/$q1")
    assert(old.status == 404, s"${old.status} ${old.body}")
    assert(!old.body.contains(q2))
    // both share the one session (job) ID, which is neither query ID; the job reads the latest
    val sid = QuerySessions.sessionIdFor("alice", key).toOption.get
    assert(sid != q1 && sid != q2)
    val job = rig.get(s"/v1/jobs/$sid")
    assert(job.status == 200 && job.json("status").str == "COMPLETED", job.body)
    assert(rig.get(s"/v1/jobs/$sid/result").json("queryId").str == q2)
  }
