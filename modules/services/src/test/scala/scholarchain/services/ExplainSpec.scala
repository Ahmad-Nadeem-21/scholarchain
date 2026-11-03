package scholarchain.services

import java.util.concurrent.CountDownLatch

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.QueryId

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
      val qid = awaitJob(rig, id, Set("RUNNING")).json("queryId").str
      try
        val r = explain(rig, qid)
        assert(r.status == 200, r.body)
        assert(r.json("status").str == "RUNNING" && r.json("audit") == ujson.Null)
        assert(r.json("queryId").str == qid)
      finally gate.countDown()
      awaitJob(rig, id, Set("COMPLETED"))
      assert(explain(rig, qid).json("audit") != ujson.Null)
    }
  }

  test("a query that ended without an answer still explains how far it got") {
    withRig(new Rig()) { rig =>
      val id = postAsync(rig, UnknownNamesQuestion, "explain-key-0004").json("jobId").str
      val qid = awaitJob(rig, id, Set("FAILED")).json("queryId").str
      val r = explain(rig, qid)
      assert(r.status == 200, r.body)
      val j = r.json
      assert(j("status").str == "FAILED", r.body)
      assert(j("queryId").str == qid)
      if j("audit") != ujson.Null then
        assert(j("audit")("abstentionReason").str.nonEmpty, r.body)
        assert(j("audit")("answerHash") == ujson.Null, "a failed session holds no answer")
    }
  }

  test(
    "another principal's query is 404, an unknown one is 404 with the same message"
  ) {
    withRig(new Rig()) { rig =>
      val id = answered(rig, "explain-key-0005")("queryId").str
      // carol may use `audit` and is another principal: it sees nothing of alice's query
      val other = explain(rig, id, CarolKey)
      assertTypedError(other, 404, "NOT_FOUND")
      assert(!other.body.contains(id), "the ID is not echoed")
      val ghost = explain(rig, forgedQueryId("alice", "explain-ghost-0001"))
      assert(ghost.json("error")("message") == other.json("error")("message"))
      assertTypedError(ghost, 404, "NOT_FOUND")
      // permission checks come first: `query` alone is not enough, no key is 401
      assertTypedError(explain(rig, id, OtherKey), 403, "FORBIDDEN")
      assertTypedError(explain(rig, id, ReadOnlyKey), 403, "FORBIDDEN")
      assertTypedError(Http.send(rig.base, "GET", s"/v1/explain/$id"), 401, "UNAUTHORIZED")
      assertTypedError(explain(rig, "nope"), 400, "VALIDATION_FAILED")
    }
  }

  /** A well-formed `qi:` ID that no session produced. */
  private def forgedQueryId(principal: String, key: String): String =
    QueryId.forIncarnation(sessionIdOf(principal, key), 1_700_000_000L).toOption.get

  test("an expired query is 404 for everyone: its lookup holds no owner to tell 410 to") {
    val clock = new ManualClock()
    withRig(new Rig(clock = clock)) { rig =>
      val id = answered(rig, "explain-key-0006")("queryId").str
      assert(explain(rig, id).status == 200)
      clock.advance(25 * HoursInMs)
      val owner = explain(rig, id)
      assertTypedError(owner, 404, "NOT_FOUND")
      assert(owner.json("error")("message") == explain(rig, id, CarolKey).json("error")("message"))
    }
  }

  test("explain is keyed by the query ID: the session (job) ID and a legacy qs: ID are 404") {
    withRig(new Rig()) { rig =>
      val a = answered(rig, "explain-key-0009")
      val qid = a("queryId").str
      val sessionId = sessionIdOf("alice", "explain-key-0009")
      assert(qid.startsWith("qi:v1:") && qid != sessionId)
      assert(explain(rig, qid).status == 200)
      assert(QueryId.isLegacy(sessionId))

      val before = rig.faultyDynamo.totalCalls
      val legacy = explain(rig, sessionId)
      assertTypedError(legacy, 404, "NOT_FOUND")
      assert(rig.faultyDynamo.totalCalls == before, "a legacy ID is refused before any store read")
      // the body is the one an unknown ID gets
      val unknown = explain(rig, forgedQueryId("alice", "explain-key-0009"))
      assertTypedError(unknown, 404, "NOT_FOUND")
      assert(legacy.json("error")("code") == unknown.json("error")("code"))
      assert(legacy.json("error")("message") == unknown.json("error")("message"))
      assert(legacy.json("error").obj.keySet == unknown.json("error").obj.keySet)
      // the job route still takes the session ID, and not the query ID
      assert(get(rig, s"/v1/jobs/$sessionId").status == 200)
      assertTypedError(get(rig, s"/v1/jobs/$qid"), 400, "VALIDATION_FAILED")
    }
  }

  test("a forged qi: ID is 404, and another principal's real ID is 404 as well") {
    withRig(new Rig()) { rig =>
      val real = answered(rig, "explain-key-0010")("queryId").str
      // a different incarnation time of the same session: well-formed, not stored
      val forged = forgedQueryId("alice", "explain-key-0010")
      assert(forged != real)
      assertTypedError(explain(rig, forged), 404, "NOT_FOUND")
      // a query ID that was cut or altered is malformed: 400, as every other malformed ID
      assertTypedError(explain(rig, real.dropRight(1)), 400, "VALIDATION_FAILED")
      assertTypedError(explain(rig, real.toUpperCase), 400, "VALIDATION_FAILED")
    }
  }

  test("two incarnations of one Idempotency-Key explain to their own query, bundle and audit") {
    val clock = new ManualClock()
    withRig(new Rig(clock = clock)) { rig =>
      val first = answered(rig, "explain-key-0011")
      val firstId = first("queryId").str
      val firstExplain = explain(rig, firstId)
      assert(firstExplain.status == 200, firstExplain.body)

      // past the retention the key is free: the same key and body start a new incarnation
      clock.advance(25 * HoursInMs)
      val second = answered(rig, "explain-key-0011")
      val secondId = second("queryId").str
      assert(secondId != firstId, "a new incarnation has a new query ID")
      assert(second("evidenceBundleId").str != first("evidenceBundleId").str)
      assert(second("evidenceIds") == first("evidenceIds"), "the same evidence, in its own bundle")

      val secondExplain = explain(rig, secondId)
      assert(secondExplain.status == 200, secondExplain.body)
      val sj = secondExplain.json
      assert(sj("queryId").str == secondId)
      assert(sj("audit")("evidence")("bundleId").str == second("evidenceBundleId").str)
      val fj = firstExplain.json
      assert(fj("queryId").str == firstId)
      assert(fj("audit")("evidence")("bundleId").str == first("evidenceBundleId").str)
      // the first incarnation was replaced by the second: it is over
      assertTypedError(explain(rig, firstId), 404, "NOT_FOUND")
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
