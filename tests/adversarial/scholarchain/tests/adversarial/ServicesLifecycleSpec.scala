package scholarchain.tests.adversarial

import java.util.concurrent.CountDownLatch

import scala.util.Try

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.ContentHash
import scholarchain.core.model.{EvidenceBundle, EvidenceItem, QueryStage}
import scholarchain.storage.dynamodb.{EvidenceBundles, QueryAudits, QuerySessions}
import scholarchain.tests.support.*

/** T1, item 9 (end to end). One question travels through HTTP only, over the Phase 9 fixtures (the
  * real Spark-built graph behind the real read port, the real vector port, in-memory stores) and
  * reaches an evidence-backed answer. Every cited evidence ID is read back through `/v1/evidence`
  * and compared with the stored bundle; `/v1/explain` is compared with the stored audit; the
  * numbers the answer states are checked against the graph API, which is an oracle the answer path
  * does not use. No question text may appear in an explanation, an evidence item or a job.
  *
  * The `stage` field is concrete (10-2r): a finished session reports `VERIFY`, the last stage the
  * pipeline reports; a running one is `null` or a reported stage, and the stage never goes back.
  */
class ServicesLifecycleSpec extends AnyFunSuite with BeforeAndAfterAll:
  private val rig = new ServicesRig()

  override def afterAll(): Unit =
    rig.close()
    LogCapture.assertClean()

  extension (v: ujson.Value)
    private def strOpt: Option[String] = v match
      case ujson.Str(x) => Some(x)
      case _ => None

  private val Known: Set[String] = QueryStage.values.map(_.wire).toSet
  private val Forbidden =
    Set(
      "question",
      "prompt",
      "reasoning",
      "chainOfThought",
      "thought",
      "rawOutput",
      "completion",
      "rawModelOutput"
    )

  private def keysOf(v: ujson.Value): Set[String] = v match
    case o: ujson.Obj => o.value.keySet.toSet ++ o.value.values.flatMap(keysOf)
    case a: ujson.Arr => a.value.flatMap(keysOf).toSet
    case _ => Set.empty

  /** The stages the pipeline reports, in order (RESOLVE is never reported); null comes first. */
  private val Reported: Vector[Option[String]] =
    Vector(None, Some("PLAN"), Some("RETRIEVE"), Some("SYNTHESIZE"), Some("VERIFY"))

  private def stageOf(v: ujson.Value): Option[String] = v match
    case ujson.Null => None
    case ujson.Str(s) => Some(s)
    case other => fail(s"stage is neither null nor a string: $other")

  private def stageRank(v: ujson.Value): Int =
    val st = stageOf(v)
    assert(st.forall(Known), s"unknown stage $st")
    val i = Reported.indexOf(st)
    assert(i >= 0, s"stage $st is not one the pipeline reports")
    i

  private val question = SvcQuestions.Ok
  private val key = Api.fresh("e2e-sync")
  private lazy val posted: Reply = rig.post(question, key)
  // D-C5 option A: the job ID is the session ID; the query ID is the incarnation's `qi:` ID
  private lazy val sessionId: String = QuerySessions.sessionIdFor("alice", key).toOption.get
  private lazy val queryId: String = posted.json("queryId").str
  private lazy val bundle: EvidenceBundle =
    EvidenceBundles
      .load(rig.dynamo, rig.objects, rig.ledger, rig.keys, posted.json("evidenceBundleId").str)
      .fold(e => fail(e.message), identity)
      .getOrElse(fail("no stored bundle"))
  private lazy val stored: Map[String, EvidenceItem] =
    (bundle.graphEvidence ++ bundle.semanticContext).map(i => i.evidenceId -> i).toMap

  test("a synchronous question over HTTP reaches a verified, evidence-backed answer") {
    assert(posted.status == 200, posted.body)
    val a = posted.json
    assert(a("status").str == "ANSWERED" && a("verificationStatus").str == "VERIFIED", posted.body)
    assert(queryId.startsWith("qi:v1:") && queryId != sessionId, queryId)
    val claims = a("claims").arr
    assert(claims.size >= 2, "the question compares two researchers")
    val cited = a("evidenceIds").arr.map(_.str).toVector
    assert(cited.nonEmpty && cited.distinct == cited)
    claims.foreach { c =>
      assert(c("evidenceIds").arr.nonEmpty, s"claim without evidence: $c")
      assert(c("evidenceIds").arr.forall(e => cited.contains(e.str)))
      assert(c("verificationStatus").str == "VERIFIED")
    }
    assert(cited.toSet == claims.flatMap(_("evidenceIds").arr.map(_.str)).toSet)
    assert(rig.plannerLlm.calls.get == 1 && rig.synthLlm.calls.get == 1)
    // the answer's provenance names the run the graph API reports
    val node = rig.get(s"/v1/graph/nodes/${Phase9Graph.id("alice")}")
    assert(node.json("runId") == a("provenance")("runId"))
    assert(a("provenance")("snapshot").str == Phase9Graph.runContext.snapshot)
  }

  test(
    "every cited evidence ID is readable through /v1/evidence and equals the stored bundle item"
  ) {
    val cited = posted.json("evidenceIds").arr.map(_.str).toVector
    assert(
      cited.forall(stored.contains),
      s"cited but not stored: ${cited.filterNot(stored.contains)}"
    )
    cited.foreach { id =>
      val r = rig.get(s"/v1/evidence/$id")
      assert(r.status == 200, s"$id: ${r.body}")
      val e = r.json
      val item = stored(id)
      assert(e("evidenceId").str == id)
      assert(e("queryId").str == queryId && e("bundleId").str == bundle.bundleId)
      assert(e("evidenceType").str == item.evidenceType.wire)
      assert(e("sourceUri").str == item.sourceUri)
      assert(e("subjectIds").arr.map(_.str).toVector == item.subjectIds)
      assert(e("provenance")("runId").str == item.provenance.runId)
      assert(e("provenance")("snapshot").str == item.provenance.snapshot)
      assert(e("provenance")("sourceRecordId").str == item.provenance.sourceRecordId)
      assert(e("provenance")("contentHash").strOpt == item.provenance.contentHash)
      assert(e("list").str == "graph", "metric evidence comes from the graph list")
      val text = e("content")("text").str
      assert(!e("content")("truncated").bool)
      assert(Some(text) == item.text)
      assert(e("content")("textHash").strOpt == item.textHash)
      assert(
        item.textHash.contains(ContentHash.of(text)),
        "the stored hash is not the hash of the text"
      )
      assert(e("position").num.toInt == bundle.graphEvidence.indexWhere(_.evidenceId == id))
      assert(keysOf(e).intersect(Forbidden).isEmpty)
      assert(
        !r.body.contains("Compare the communities"),
        "the question text is in an evidence item"
      )
    }
  }

  test("the numbers the answer states match the graph API, which the answer path did not use") {
    val items = posted.json("evidenceIds").arr.map(i => stored(i.str)).toVector
    val metricItems = items.filter(_.text.exists(t =>
      Try(ujson.read(t)("measureGroup").str).toOption.contains("collaboration")
    ))
    assert(metricItems.size >= 2, "expected one collaboration item per researcher")
    metricItems.foreach { item =>
      val t = ujson.read(item.text.get)
      val who = t("researcherId").str
      val window = s"${t("window")("startYear").num.toInt}-${t("window")("endYear").num.toInt}"
      val node = rig.get(s"/v1/graph/nodes/$who?window=$window")
      assert(node.status == 200, node.body)
      val m = node.json("metrics").arr.find(_("window").str == window).get
      assert(m("distinctCoauthorCount").num == t("distinctCoauthorCount").num, s"$who $window")
      assert(m("publicationCount").num == t("publicationCount").num)
      // the same figure, counted from the coauthor pages
      val pages = Iterator
        .unfold(Option("")) {
          case None => None
          case Some(c) =>
            val q = s"window=$window&limit=1" + (if c.isEmpty then "" else s"&cursor=$c")
            val p = rig.get(s"/v1/graph/nodes/$who/neighbors?$q")
            assert(p.status == 200, p.body)
            Some((p.json("neighbors").arr.size, p.json.obj.get("next").map(_.str)))
        }
        .sum
      assert(
        pages == t("distinctCoauthorCount").num.toInt,
        s"$who $window: $pages coauthors listed"
      )
    }
    // the claims state exactly those numbers (an honest model), so the verifier had something to check
    posted.json("claims").arr.foreach { c =>
      val id = c("evidenceIds")(0).str
      val n = ujson.read(stored(id).text.get)("distinctCoauthorCount").num.toLong.toString
      assert(c("text").str.contains(n), s"claim does not state $n: ${c("text").str}")
    }
  }

  test(
    "explain equals the stored audit: evidence IDs, stage versions, models, verification; no question"
  ) {
    val r = rig.get(s"/v1/explain/$queryId")
    assert(r.status == 200, r.body)
    val ex = r.json
    val audit = QueryAudits
      .getAudit(rig.dynamo, rig.ledger, sessionId, System.currentTimeMillis() / 1000L)
      .fold(e => fail(e.message), identity)
      .getOrElse(fail("no stored audit"))
    val a = ex("audit")
    assert(ex("queryId").str == queryId && ex("status").str == "COMPLETED")
    assert(ex("stage") == ujson.Str("VERIFY"), s"explain stage: ${ex("stage")}")
    assert(a("evidence")("evidenceIds").arr.map(_.str).toVector == audit.evidenceIds)
    assert(a("evidence")("bundleId").strOpt == audit.evidenceBundleId)
    assert(audit.evidenceBundleId.contains(bundle.bundleId))
    // every cited ID is in the audit, and every audited ID is in the stored bundle
    val cited = posted.json("evidenceIds").arr.map(_.str).toVector
    assert(cited.forall(audit.evidenceIds.contains))
    assert(audit.evidenceIds.forall(stored.contains))
    assert(a("evidence")(
      "scores"
    ).arr.map(_("evidenceId").str).toVector.sorted == audit.evidenceIds.sorted)
    // stages
    val stages = a("stages").arr
    assert(stages.map(_("stage").str).toVector == audit.stages.map(_.stage.wire))
    stages.zip(audit.stages).foreach { (j, s) =>
      assert(j("modelId").strOpt == s.modelId, s.stage.wire)
      assert(j("modelVersion").strOpt == s.modelVersion, s.stage.wire)
      assert(j("promptVersion").strOpt == s.promptVersion, s.stage.wire)
      assert(j("outputSchemaVersion").strOpt == s.outputSchemaVersion, s.stage.wire)
      assert(j("retryCount").num.toInt == s.retryCount)
    }
    val synth = audit.stages.find(_.stage == QueryStage.Synthesize).get
    assert(synth.modelId.contains("t1-synth") && synth.promptVersion.isDefined)
    val plan = audit.stages.find(_.stage == QueryStage.Plan).get
    assert(plan.modelId.contains("t1-planner"))
    // versions agree with what the answer itself reported
    val prov = posted.json("provenance")
    assert(a("versions")("promptVersion") == prov("promptVersion"))
    assert(a("versions")("modelVersion") == prov("modelVersion"))
    assert(a("versions")("promptVersion").strOpt == synth.promptVersion)
    assert(a("versions")("graphRunId").strOpt == Some(prov("runId").str))
    assert(a("verification")("status") == posted.json("verificationStatus"))
    assert(a("verification")("counts")("verified").num.toInt == posted.json("claims").arr.size)
    assert(a("answerHash").strOpt == audit.answerHash)
    // no question text, no prompt, no reasoning
    assert(!r.body.contains("Compare the communities") && !r.body.contains(question))
    val prompt = rig.synthLlm.prompts.peek()
    assert(prompt != null && prompt.length > 200)
    assert(!r.body.contains(prompt.take(120).trim))
    assert(keysOf(ex).intersect(Forbidden).isEmpty, keysOf(ex).intersect(Forbidden).toString)
  }

  test("the job and its result agree with the synchronous answer and carry no question") {
    val job = rig.get(s"/v1/jobs/$sessionId")
    assert(job.status == 200 && job.json("status").str == "COMPLETED", job.body)
    assert(job.json("stage") == ujson.Str("VERIFY"), s"job stage: ${job.json("stage")}")
    assert(!job.body.contains("Compare the communities"))
    val result = rig.get(s"/v1/jobs/$sessionId/result")
    assert(result.status == 200)
    assert(result.json == posted.json, "the stored result differs from the synchronous reply")
  }

  test("the asynchronous path gives the same evidence-backed answer, with a monotone job state") {
    val gate = new CountDownLatch(1)
    rig.plannerLlm.gate = Some(gate)
    val k = Api.fresh("e2e-async")
    val id = QuerySessions.sessionIdFor("alice", k).toOption.get
    val seen = collection.mutable.ArrayBuffer.empty[String]
    try
      val accepted = rig.post(question, k, mode = Some("async"))
      assert(accepted.status == 202 && accepted.json("jobId").str == id, accepted.body)
      assert(accepted.header("Location").contains(s"/v1/jobs/$id"))
      assert(accepted.json("links")("result").str == s"/v1/jobs/$id/result")
      val s0 = rig.get(s"/v1/jobs/$id")
      assert(s0.status == 200 && Set("QUEUED", "RUNNING")(s0.json("status").str), s0.body)
      seen += s0.json("status").str
      // the planner is held, so the session can be at most in the PLAN stage
      assert(stageRank(s0.json("stage")) <= 1, s0.body)
      // not finished: the result is 202 with a poll hint, never an error or a partial answer
      val early = rig.get(s"/v1/jobs/$id/result")
      assert(early.status == 202 && early.header("Retry-After").isDefined, early.body)
      assert(early.json.obj.get("claims").isEmpty)
    finally gate.countDown()
    var last = ""
    var lastRank = 0
    val deadline = System.nanoTime() + 30_000_000_000L
    while last != "COMPLETED" && last != "FAILED" && System.nanoTime() < deadline do
      val s = rig.get(s"/v1/jobs/$id")
      last = s.json("status").str
      val rank = stageRank(s.json("stage"))
      assert(rank >= lastRank, s"the stage went backwards: ${s.body}")
      lastRank = rank
      seen += last
      Thread.sleep(20)
    assert(last == "COMPLETED", seen.toString)
    assert(Reported(lastRank) == Some("VERIFY"), s"the finished job's stage rank is $lastRank")
    val order = Vector("QUEUED", "RUNNING", "COMPLETED")
    val idx = seen.toVector.map(order.indexOf)
    assert(!idx.contains(-1) && idx == idx.sorted, s"the job state went backwards: $seen")
    rig.plannerLlm.gate = None
    val res = rig.get(s"/v1/jobs/$id/result")
    assert(res.status == 200 && res.json("status").str == "ANSWERED", res.body)
    // same question, same stores: same claims and the same content-addressed evidence IDs
    assert(res.json("evidenceIds") == posted.json("evidenceIds"))
    assert(res.json("claims").arr.map(_("text")) == posted.json("claims").arr.map(_("text")))
    assert(res.json("queryId").str.startsWith("qi:v1:") && res.json("queryId").str != id)
    assert(id != sessionId && res.json("queryId").str != queryId, "two sessions, two query IDs")
  }

  test(
    "an abstention travels the same way: 200 ABSTAINED, a job result and an explanation with the reason"
  ) {
    val k = Api.fresh("e2e-abstain")
    val r = rig.post(SvcQuestions.UnknownName, k)
    assert(r.status == 200 && r.json("status").str == "ABSTAINED", r.body)
    val reason = r.json("abstention")("reasonCode").str
    assert(reason.nonEmpty && r.json.obj.get("claims").isEmpty)
    val id = r.json("queryId").str
    val jobId = QuerySessions.sessionIdFor("alice", k).toOption.get
    assert(id.startsWith("qi:v1:") && id != jobId, id)
    val res = rig.get(s"/v1/jobs/$jobId/result")
    assert(
      res.status == 200 && res.json("status").str == "ABSTAINED" && res.json("abstention")(
        "reasonCode"
      ).str == reason,
      res.body
    )
    val ex = rig.get(s"/v1/explain/$id")
    assert(ex.status == 200, ex.body)
    assert(ex.json("audit")("abstentionReason").str.startsWith(reason), ex.body)
    assert(!ex.body.contains("Nobody Known"), "the question text is in the explanation")
  }

  test(
    "a tampered stored bundle is never served: evidence and explain both fail closed with a fixed error"
  ) {
    val id = posted.json("evidenceIds")(0).str
    rig.faultyObjects.tamperBundles = true
    try
      val e = rig.get(s"/v1/evidence/$id")
      val x = rig.get(s"/v1/explain/$queryId")
      Vector(e, x).foreach { r =>
        assert(r.status == 500 && r.errorCode == "INTEGRITY_FAILURE", r.body)
        assert(!r.body.contains(id) && !r.body.contains("distinctCoauthorCount"))
      }
    finally rig.faultyObjects.tamperBundles = false
    assert(rig.get(s"/v1/evidence/$id").status == 200) // control: the untampered store serves it
  }
