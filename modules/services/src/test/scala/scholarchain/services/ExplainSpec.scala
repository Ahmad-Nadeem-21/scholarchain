package scholarchain.services

import java.util.concurrent.CountDownLatch

import org.scalatest.funsuite.AnyFunSuite

/** `GET /v1/explain/{queryId}` over fakes. */
class ExplainSpec extends AnyFunSuite with SpecSupport:
  import TestKit.*
  import Calls.*

  private def explain(rig: Rig, id: String, auth: String = QueryKey): Reply =
    get(rig, s"/v1/explain/$id", auth)

  test("explain shows plan, stages, versions, evidence, scores, counters and verification") {
    withRig(new Rig()) { rig =>
      val a = answered(rig, "explain-key-0001")
      val id = a("queryId").str
      val r = explain(rig, id)
      assert(r.status == 200, r.body)
      val j = r.json
      assert(j("queryId").str == id && j("status").str == "COMPLETED")
      assert(j("createdAt").str.endsWith("Z") && j("updatedAt").str.endsWith("Z"))
      assert(j("expiresAt").str.endsWith("Z"))

      val plan = j("plan")
      assert(plan("operations").arr.map(_.str).toVector == Vector("COMMUNITY_COMPARISON"))
      assert(plan("windows").arr.map(_.str).toVector == Vector("2015-2019"))
      assert(plan("planHash").str.startsWith("sha256:") && plan("planVersion").str.nonEmpty)
      assert(plan("limits").obj.keySet == Set("graphLimit", "vectorLimit", "maxPathDepth"))
      assert(plan("runId").str == RunId && plan("snapshot").str == Snapshot)

      val audit = j("audit")
      val stages = audit("stages").arr.map(_("stage").str).toVector
      assert(stages.nonEmpty && stages.contains("PLAN"))
      assert(audit("stages").arr.forall(s =>
        s.obj.keySet == Set(
          "stage",
          "latencyMs",
          "retryCount",
          "inputTokens",
          "outputTokens",
          "modelId",
          "modelVersion",
          "promptVersion",
          "outputSchemaVersion"
        )
      ))
      val planStage = audit("stages").arr.find(_("stage").str == "PLAN").get
      assert(planStage("promptVersion").str.nonEmpty && planStage("modelId").str == "test-planner")
      val v = audit("versions")
      assert(v("promptVersion").str.nonEmpty && v("modelVersion").str.nonEmpty)
      assert(v("graphRunId").str == RunId && v("metricVersions").arr.nonEmpty)

      val evidenceIds = audit("evidence")("evidenceIds").arr.map(_.str).toVector
      assert(audit("evidence")("bundleId").str == a("evidenceBundleId").str)
      assert(a("evidenceIds").arr.map(_.str).forall(evidenceIds.contains))
      val scores = audit("evidence")("scores").arr
      assert(scores.map(_("evidenceId").str).toSet == evidenceIds.toSet)
      assert(scores.forall(_.obj.keySet == Set("evidenceId", "evidenceType", "score")))

      assert(audit("verification")("status").str == "VERIFIED")
      assert(audit("verification")("counts")("verified").num >= 1)
      val c = audit("counters")
      assert(c("evidenceCount").num == evidenceIds.size && c("stageCount").num == stages.size)
      assert(c.obj.contains("totalLatencyMs") && c.obj.contains("retryCount"))
      assert(audit("researcherIds").arr.map(_.str).toSet == Set(rid(1), rid(2)))
      assert(audit("answerHash").str.startsWith("sha256:"))
    }
  }

  test("explain carries no question text, no prompt, no model output and no reasoning") {
    withRig(new Rig()) { rig =>
      val id = answered(rig, "explain-key-0002")("queryId").str
      val r = explain(rig, id)
      val body = r.body
      Vector(
        "Compare the communities",
        "Quorvane",
        "Sered Vask",
        "between 2015 and 2019",
        "GRAPH_EVIDENCE_BEGIN"
      ).foreach(w => assert(!body.contains(w), s"the explanation holds '$w'"))
      val keys = allKeys(r.json).map(_.toLowerCase)
      Vector(
        "question",
        "prompt",
        "reasoning",
        "thought",
        "chainofthought",
        "rawoutput",
        "completion",
        "text"
      )
        .foreach(k => assert(!keys.contains(k), s"the explanation has a '$k' field"))
    }
  }

  test("a query still running explains what exists, with the audit still null") {
    withRig(new Rig()) { rig =>
      val gate = new CountDownLatch(1)
      rig.plannerLlm.gate = Some(gate)
      val id = postAsync(rig, CommunityQuestion, "explain-key-0003").json("jobId").str
      awaitJob(rig, id, Set("RUNNING"))
      try
        val r = explain(rig, id)
        assert(r.status == 200, r.body)
        assert(r.json("status").str == "RUNNING" && r.json("audit") == ujson.Null)
      finally gate.countDown()
      awaitJob(rig, id, Set("COMPLETED"))
      assert(explain(rig, id).json("audit") != ujson.Null)
    }
  }

  test("a query that ended without an answer still explains how far it got") {
    withRig(new Rig()) { rig =>
      val id = postAsync(rig, UnknownNamesQuestion, "explain-key-0004").json("jobId").str
      awaitJob(rig, id, Set("FAILED"))
      val r = explain(rig, id)
      assert(r.status == 200, r.body)
      val j = r.json
      assert(j("status").str == "FAILED", r.body)
      if j("audit") != ujson.Null then
        assert(j("audit")("abstentionReason").str.nonEmpty, r.body)
        assert(j("audit")("answerHash") == ujson.Null, "a failed session holds no answer")
    }
  }

  test(
    "another principal's query is 404, an unknown one is 404, and the audit is not read for them"
  ) {
    withRig(new Rig()) { rig =>
      val id = answered(rig, "explain-key-0005")("queryId").str
      val mine = rig.faultyDynamo.totalCalls
      // carol may use `audit` and is another principal: it sees nothing of alice's query
      val other = explain(rig, id, CarolKey)
      assertTypedError(other, 404, "NOT_FOUND")
      assert(rig.faultyDynamo.totalCalls - mine == 1, "only the session was read, not the audit")
      val ghost = explain(rig, queryIdOf("alice", "explain-ghost-0001"))
      assert(ghost.json("error")("message") == other.json("error")("message"))
      assertTypedError(ghost, 404, "NOT_FOUND")
      // permission checks come first: `query` alone is not enough, no key is 401
      assertTypedError(explain(rig, id, OtherKey), 403, "FORBIDDEN")
      assertTypedError(explain(rig, id, ReadOnlyKey), 403, "FORBIDDEN")
      assertTypedError(Http.send(rig.base, "GET", s"/v1/explain/$id"), 401, "UNAUTHORIZED")
      assertTypedError(explain(rig, "nope"), 400, "VALIDATION_FAILED")
    }
  }

  test("an expired query is 410 for its owner and 404 for others") {
    val clock = new ManualClock()
    withRig(new Rig(clock = clock)) { rig =>
      val id = answered(rig, "explain-key-0006")("queryId").str
      clock.advance(25 * HoursInMs)
      assertTypedError(explain(rig, id), 410, "EXPIRED")
      assertTypedError(explain(rig, id, CarolKey), 404, "NOT_FOUND")
    }
  }

  test(
    "a tampered bundle is 500 INTEGRITY_FAILURE, a down store is 503, a hanging store times out"
  ) {
    withRig(new Rig()) { rig =>
      val id = answered(rig, "explain-key-0007")("queryId").str
      rig.faultyObjects.tamperBundles = true
      assertTypedError(explain(rig, id), 500, "INTEGRITY_FAILURE")
      rig.faultyObjects.tamperBundles = false
      rig.faultyDynamo.failAll = true
      val r = explain(rig, id)
      assertTypedError(r, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(r.header("retry-after").nonEmpty && !r.body.contains("secret-downstream-detail"))
    }
    val env = ShortTimeouts
    withRig(new Rig(env)) { rig =>
      val id = answered(rig, "explain-key-0008")("queryId").str
      val hang = new CountDownLatch(1)
      rig.faultyDynamo.hang = Some(hang)
      try assertTypedError(explain(rig, id), 503, "DOWNSTREAM_UNAVAILABLE")
      finally hang.countDown()
    }
  }
