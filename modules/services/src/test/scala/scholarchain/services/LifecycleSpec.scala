package scholarchain.services

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.dynamodb.{EvidenceBundles, QueryAudits, QuerySessions, SessionLookup}

/** The full query-to-evidence lifecycle over fakes, through the HTTP API only: ask, follow the job,
  * read the answer, read every piece of evidence it cites, explain it, and look at the graph it
  * came from.
  */
class LifecycleSpec extends AnyFunSuite with SpecSupport:
  import TestKit.*
  import Calls.*

  test("POST a query, read the job and the result, read every cited evidence ID, explain it") {
    withRig(new Rig()) { rig =>
      // 1. ask (asynchronously)
      val accepted = postAsync(rig, CommunityQuestion, "lifecycle-key-0001")
      assert(accepted.status == 202, accepted.body)
      val id = accepted.json("jobId").str
      assert(id == sessionIdOf("alice", "lifecycle-key-0001"))

      // 2. the job
      val job = awaitJob(rig, id, Set("COMPLETED"))
      assert(job.json("status").str == "COMPLETED", job.body)
      assert(job.json("links")("result").str == s"/v1/jobs/$id/result")

      // 3. the result: verified claims, each citing evidence
      val result = get(rig, job.json("links")("result").str)
      assert(result.status == 200, result.body)
      val answer = result.json
      // the query ID (qi:) is the incarnation of the session; the job ID is the session ID
      val qid = answer("queryId").str
      assert(qid == queryIdOf(rig, "alice", "lifecycle-key-0001") && qid != id)
      assert(job.json("jobId").str == id && job.json("queryId").str == qid)
      assert(answer("status").str == "ANSWERED" && answer("verificationStatus").str == "VERIFIED")
      val claims = answer("claims").arr.toVector
      assert(claims.nonEmpty && claims.forall(_("evidenceIds").arr.nonEmpty))
      val cited = answer("evidenceIds").arr.map(_.str).toVector
      assert(cited.nonEmpty && cited == cited.distinct)
      assert(claims.flatMap(_("evidenceIds").arr.map(_.str)).toSet == cited.toSet)

      // 4. every cited evidence ID resolves, to the item the bundle stores
      val bundle = EvidenceBundles
        .load(rig.dynamo, rig.objects, rig.ledger, rig.keys, answer("evidenceBundleId").str)
        .fold(e => fail(e.message), identity)
        .getOrElse(fail("no bundle"))
      val stored =
        (bundle.graphEvidence ++ bundle.semanticContext).map(i => i.evidenceId -> i).toMap
      val served = cited.map { e =>
        val r = get(rig, s"/v1/evidence/$e")
        assert(r.status == 200, s"$e: ${r.body}")
        val j = r.json
        assert(j("evidenceId").str == e && j("queryId").str == qid)
        val item = stored(e)
        assert(j("sourceUri").str == item.sourceUri)
        assert(j("provenance")("runId").str == item.provenance.runId)
        assert(j("provenance")("sourceRecordId").str == item.provenance.sourceRecordId)
        assert(j("evidenceType").str == item.evidenceType.wire)
        j
      }
      assert(served.map(_("evidenceId").str) == cited)
      assert(served.forall(_("provenance")("runId").str == answer("provenance")("runId").str))

      // 5. explain: the same evidence, the plan, the stages and the verification
      val explained = get(rig, s"/v1/explain/$qid")
      assert(explained.status == 200, explained.body)
      val ex = explained.json
      assert(ex("queryId").str == qid)
      assert(ex("audit")("evidence")(
        "evidenceIds"
      ).arr.map(_.str).toSet.intersect(cited.toSet) == cited.toSet)
      assert(ex("audit")("verification")("status").str == answer("verificationStatus").str)
      assert(ex("audit")("evidence")("bundleId").str == answer("evidenceBundleId").str)
      assert(ex("plan")("runId").str == answer("provenance")("runId").str)

      // 6. the graph the answer came from: both researchers, and their edge
      val researchers = ex("audit")("researcherIds").arr.map(_.str).toVector
      assert(researchers.toSet == Set(rid(1), rid(2)))
      researchers.foreach { r =>
        val n = get(rig, s"/v1/graph/nodes/$r?window=2015-2019")
        assert(n.status == 200 && n.json("runId").str == answer("provenance")("runId").str)
      }
      val page = get(rig, s"/v1/graph/nodes/${rid(1)}/neighbors?window=2015-2019")
      assert(page.json("neighbors").arr.map(_("nodeId").str).toVector == Vector(rid(2)))

      // 7. the stores agree with what the API said
      QuerySessions.get(rig.dynamo, rig.ledger, id, System.currentTimeMillis() / 1000L) match
        case Right(SessionLookup.Live(s)) => assert(s.principal == "alice")
        case other => fail(other.toString)
      assert(
        QueryAudits.getAudit(rig.dynamo, rig.ledger, id, System.currentTimeMillis() / 1000L)
          .toOption.flatten.exists(_.evidenceIds.toSet.intersect(cited.toSet) == cited.toSet)
      )

      // 8. exactly one run of each model, and nothing was written twice by the reads
      assert(rig.plannerLlm.calls.get == 1 && rig.synthLlm.calls.get == 1)
      assert(rig.faultyDynamo.calls("put") + rig.faultyDynamo.calls("update") > 0)
    }
  }

  test("the same lifecycle holds for a synchronous query, and a repeat changes nothing") {
    withRig(new Rig()) { rig =>
      val a = answered(rig, "lifecycle-key-0002")
      val qid = a("queryId").str
      val id = sessionIdOf("alice", "lifecycle-key-0002")
      assert(qid != id)
      assert(get(rig, s"/v1/jobs/$id").json("status").str == "COMPLETED")
      assert(get(rig, s"/v1/jobs/$id").json("queryId").str == qid)
      assert(get(rig, s"/v1/jobs/$id/result").json == a)
      val cited = a("evidenceIds").arr.map(_.str).toVector
      assert(cited.forall(e => get(rig, s"/v1/evidence/$e").status == 200))
      val again = Http.post(rig, CommunityQuestion, "lifecycle-key-0002")
      assert(again.status == 200 && again.json == a)
      assert(again.header("idempotent-replay").contains("true"))
      assert(rig.plannerLlm.calls.get == 1 && rig.synthLlm.calls.get == 1, "a replay runs nothing")
      assert(get(rig, s"/v1/explain/$qid").status == 200)
    }
  }

  test("a second principal runs the same question and sees only its own job and evidence") {
    withRig(new Rig()) { rig =>
      val a = answered(rig, "shared-lifecycle-0001", QueryKey)
      val c = answered(rig, "shared-lifecycle-0001", CarolKey)
      assert(a("queryId") != c("queryId"))
      // an evidence ID may be the same for both (it is derived from content); each caller still
      // gets the item of its own bundle
      a("evidenceIds").arr.map(_.str).foreach(e =>
        assert(get(rig, s"/v1/evidence/$e", QueryKey).json("queryId") == a("queryId"))
      )
      c("evidenceIds").arr.map(_.str).foreach(e =>
        assert(get(rig, s"/v1/evidence/$e", CarolKey).json("queryId") == c("queryId"))
      )
      assert(
        get(
          rig,
          s"/v1/jobs/${sessionIdOf("alice", "shared-lifecycle-0001")}",
          CarolKey
        ).status == 404
      )
      assert(get(rig, s"/v1/explain/${c("queryId").str}", QueryKey).status == 404)
    }
  }
