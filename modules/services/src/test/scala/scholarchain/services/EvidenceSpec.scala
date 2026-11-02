package scholarchain.services

import java.util.concurrent.CountDownLatch

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.EvidenceId

/** `GET /v1/evidence/{evidenceId}` over fakes. */
class EvidenceSpec extends AnyFunSuite with SpecSupport:
  import TestKit.*
  import Calls.*

  private def evidence(rig: Rig, id: String, auth: String = QueryKey): Reply =
    get(rig, s"/v1/evidence/$id", auth)

  test("every cited evidence ID resolves to its item with provenance, source and bounded content") {
    withRig(new Rig()) { rig =>
      val a = answered(rig, "evidence-key-0001")
      val cited = a("evidenceIds").arr.map(_.str).toVector
      assert(cited.nonEmpty)
      cited.foreach { id =>
        val r = evidence(rig, id)
        assert(r.status == 200, r.body)
        val j = r.json
        assert(j("evidenceId").str == id)
        assert(
          j("queryId").str == a("queryId").str && j("bundleId").str == a("evidenceBundleId").str
        )
        assert(j("sourceUri").str.nonEmpty)
        assert(j("evidenceType").str.nonEmpty)
        // the graph path or the text pointer is there for the reader to follow, null when n/a
        assert(j.obj.contains("graphPath") && j.obj.contains("textPointer"))
        val p = j("provenance")
        assert(p("runId").str == RunId && p("snapshot").str == Snapshot)
        assert(p("sourceDataset").str.nonEmpty && p("sourceRecordId").str.nonEmpty)
        assert(p("schemaVersion").str.nonEmpty)
        assert(p.obj.contains("policyVersion") && p.obj.contains("contentHash"))
        assert(r.header("x-trace-id").nonEmpty && r.header("x-request-id").nonEmpty)
      }
    }
  }

  test("the supporting text is cut at the configured length and says so") {
    withRig(new Rig(Map("SCHOLARCHAIN_RAG_SEMANTIC_MAX_ITEM_CHARS" -> "16"))) { rig =>
      val a = answered(rig, "evidence-key-0002")
      val contents = a("evidenceIds").arr.map(_.str).toVector.flatMap { id =>
        val c = evidence(rig, id).json("content")
        if c == ujson.Null then None else Some(c)
      }
      assert(contents.nonEmpty, "the fixture's evidence carries text")
      assert(contents.forall(_("text").str.length <= 16))
      assert(contents.exists(_("truncated").bool), "a long text is marked as cut")
      assert(contents.forall(_("textHash") != ujson.Null))
    }
  }

  test("missing evidence is 404, a malformed ID is 400 and the port is not called for it") {
    withRig(new Rig()) { rig =>
      answered(rig, "evidence-key-0003")
      val unknown = EvidenceId.of(
        scholarchain.core.model.EvidenceType.Metric,
        "no-such-basis",
        "v1",
        None
      ).toOption.get
      assertTypedError(evidence(rig, unknown), 404, "NOT_FOUND")
      val before = rig.faultyDynamo.totalCalls
      assertTypedError(evidence(rig, "not-an-evidence-id"), 400, "VALIDATION_FAILED")
      assert(rig.faultyDynamo.totalCalls == before)
    }
  }

  test("evidence is visible only through the principal that asked the question") {
    withRig(new Rig()) { rig =>
      val id = answered(rig, "evidence-key-0004")("evidenceIds")(0).str
      // the reader key holds `read` and is another principal: not found, exactly as for a ghost
      val other = evidence(rig, id, ReadOnlyKey)
      assertTypedError(other, 404, "NOT_FOUND")
      assertTypedError(evidence(rig, id, CarolKey), 404, "NOT_FOUND")
      // a key without `read` is 403, no key is 401
      assertTypedError(evidence(rig, id, OtherKey), 403, "FORBIDDEN")
      assertTypedError(Http.send(rig.base, "GET", s"/v1/evidence/$id"), 401, "UNAUTHORIZED")
      assert(evidence(rig, id).status == 200)
    }
  }

  test("evidence of an expired session is 410 EXPIRED for its owner and 404 for others") {
    val clock = new ManualClock()
    withRig(new Rig(clock = clock)) { rig =>
      val id = answered(rig, "evidence-key-0005")("evidenceIds")(0).str
      clock.advance(25 * HoursInMs)
      assertTypedError(evidence(rig, id), 410, "EXPIRED")
      assertTypedError(evidence(rig, id, ReadOnlyKey), 404, "NOT_FOUND")
    }
  }

  test("a stored bundle that fails its hash is 500 INTEGRITY_FAILURE with no internals") {
    withRig(new Rig()) { rig =>
      val id = answered(rig, "evidence-key-0006")("evidenceIds")(0).str
      rig.faultyObjects.tamperBundles = true
      val r = evidence(rig, id)
      assertTypedError(r, 500, "INTEGRITY_FAILURE")
      Vector("s3://", "sc-test", "sha256", "evb:v1", "hash").foreach(w =>
        assert(!r.body.toLowerCase.contains(w.toLowerCase), s"the body leaks '$w'")
      )
      rig.faultyObjects.tamperBundles = false
      assert(evidence(rig, id).status == 200)
    }
  }

  test("a down or hanging store is 503 DOWNSTREAM_UNAVAILABLE with Retry-After") {
    withRig(new Rig()) { rig =>
      val id = answered(rig, "evidence-key-0007")("evidenceIds")(0).str
      rig.faultyDynamo.failAll = true
      val r = evidence(rig, id)
      assertTypedError(r, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(r.header("retry-after").nonEmpty)
      assert(!r.body.contains("secret-downstream-detail"))
      rig.faultyDynamo.failAll = false
      rig.faultyObjects.failAll = true
      assertTypedError(evidence(rig, id), 503, "DOWNSTREAM_UNAVAILABLE")
    }
    val env = ShortTimeouts
    withRig(new Rig(env)) { rig =>
      val id = answered(rig, "evidence-key-0008")("evidenceIds")(0).str
      val hang = new CountDownLatch(1)
      rig.faultyObjects.hang = Some(hang)
      try assertTypedError(evidence(rig, id), 503, "DOWNSTREAM_UNAVAILABLE")
      finally hang.countDown()
    }
  }
