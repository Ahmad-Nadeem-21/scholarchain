package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.*
import scholarchain.core.validation.*
import scholarchain.core.validation.Validators.given

/** Phase 9 step 9-0 (decision D-02 Q4): the `query-audit-v1` record. */
class QueryAuditSpec extends AnyFunSuite:
  import Fixtures.*

  private def errs(a: QueryAudit): Vector[ValidationError] =
    Validation.validate(a).left.toOption.toVector.flatten

  private def rejects(a: QueryAudit, code: ErrorCode, path: String): Unit =
    val es = errs(a)
    assert(es.exists(e => e.code == code && e.path == path), s"expected $code at $path, got $es")

  private val plan = queryAudit.stages(1)
  private val synth = queryAudit.stages(3)

  test("the fixture validates and carries the audit's schema version") {
    assert(errs(queryAudit).isEmpty)
    assert(queryAudit.provenance.schemaVersion == "query-audit-v1")
    assert(RecordKind.QueryAudit.current == "query-audit-v1")
  }

  test("an abstention audit: no bundle, no graph run, no verification, a reason and a hash") {
    val a = queryAudit.copy(
      researcherIds = Vector.empty,
      evidenceBundleId = None,
      evidenceIds = Vector.empty,
      graphRunId = None,
      stages = queryAudit.stages.take(2),
      totalLatencyMs = 900,
      verificationStatus = None,
      verificationCounts = VerificationCounts(0, 0, 0, 0),
      abstentionReason = Some("no researcher matched the name")
    )
    assert(errs(a).isEmpty)
    assert(WireCodec.decode[QueryAudit](WireCodec.encode(a)) == Right(a))
  }

  test("an audit records an outcome: an answer hash or an abstention reason") {
    rejects(
      queryAudit.copy(
        answerHash = None,
        verificationStatus = None,
        verificationCounts = VerificationCounts(0, 0, 0, 0)
      ),
      ErrorCode.Inconsistent,
      "$"
    )
  }

  test("identifiers are checked: session, plan hash, researchers, bundle, evidence, run") {
    rejects(queryAudit.copy(sessionId = Some("qs:v1:XYZ")), ErrorCode.MalformedId, "$.sessionId")
    rejects(queryAudit.copy(planHash = "sha256:abc"), ErrorCode.MalformedId, "$.planHash")
    rejects(
      queryAudit.copy(researcherIds = Vector("nobody")),
      ErrorCode.MalformedId,
      "$.researcherIds[0]"
    )
    rejects(
      queryAudit.copy(researcherIds = Vector(r1, r1)),
      ErrorCode.DuplicateId,
      "$.researcherIds"
    )
    rejects(
      queryAudit.copy(evidenceBundleId = Some("bundle")),
      ErrorCode.MalformedId,
      "$.evidenceBundleId"
    )
    rejects(queryAudit.copy(evidenceIds = Vector("ev")), ErrorCode.MalformedId, "$.evidenceIds[0]")
    rejects(
      queryAudit.copy(evidenceIds = Vector(metricEvidence.evidenceId, metricEvidence.evidenceId)),
      ErrorCode.DuplicateId,
      "$.evidenceIds"
    )
    rejects(queryAudit.copy(graphRunId = Some("run")), ErrorCode.MalformedId, "$.graphRunId")
    rejects(
      queryAudit.copy(metricVersions = Vector("bad version")),
      ErrorCode.MalformedId,
      "$.metricVersions[0]"
    )
    rejects(
      queryAudit.copy(metricVersions = Vector("m-v1", "m-v1")),
      ErrorCode.DuplicateId,
      "$.metricVersions"
    )
  }

  test("evidence IDs need the bundle ID") {
    rejects(queryAudit.copy(evidenceBundleId = None), ErrorCode.Inconsistent, "$.evidenceIds")
    assert(errs(queryAudit.copy(evidenceBundleId = None, evidenceIds = Vector.empty)).isEmpty)
  }

  test("provenance is required and must name the audit's schema version") {
    rejects(queryAudit.copy(provenance = null), ErrorCode.MissingProvenance, "$.provenance")
    val old = queryAudit.provenance.copy(schemaVersion = "query-audit-v0")
    rejects(
      queryAudit.copy(provenance = old),
      ErrorCode.UnsupportedSchemaVersion,
      "$.provenance.schemaVersion"
    )
  }

  // ---------------------------------------------------------------- stages

  test("stages: at least one, each at most once, in execution order") {
    rejects(queryAudit.copy(stages = Vector.empty), ErrorCode.BlankField, "$.stages")
    rejects(
      queryAudit.copy(stages = queryAudit.stages :+ plan),
      ErrorCode.DuplicateId,
      "$.stages"
    )
    rejects(
      queryAudit.copy(stages = queryAudit.stages.reverse),
      ErrorCode.Inconsistent,
      "$.stages"
    )
  }

  test("latency and retries are non-negative; total is at least the longest stage") {
    rejects(
      queryAudit.copy(stages = queryAudit.stages.updated(1, plan.copy(latencyMs = -1))),
      ErrorCode.NegativeValue,
      "$.stages[1].latencyMs"
    )
    rejects(
      queryAudit.copy(stages = queryAudit.stages.updated(1, plan.copy(retryCount = -1))),
      ErrorCode.NegativeValue,
      "$.stages[1].retryCount"
    )
    rejects(queryAudit.copy(totalLatencyMs = -5), ErrorCode.NegativeValue, "$.totalLatencyMs")
    rejects(
      queryAudit.copy(totalLatencyMs = synth.latencyMs - 1),
      ErrorCode.Inconsistent,
      "$.totalLatencyMs"
    )
    assert(errs(queryAudit.copy(totalLatencyMs = synth.latencyMs)).isEmpty)
  }

  test("token counts are optional per count, non-negative, and need the model identity") {
    // synth reports input tokens only: output tokens absent is legal ("not reported").
    assert(synth.inputTokens.isDefined && synth.outputTokens.isEmpty)
    rejects(
      queryAudit.copy(stages = queryAudit.stages.updated(1, plan.copy(inputTokens = Some(-1)))),
      ErrorCode.NegativeValue,
      "$.stages[1].inputTokens"
    )
    rejects(
      queryAudit.copy(stages = queryAudit.stages.updated(1, plan.copy(modelId = None))),
      ErrorCode.Inconsistent,
      "$.stages[1].modelId"
    )
    assert(errs(queryAudit.copy(stages =
      queryAudit.stages.updated(1, plan.copy(outputTokens = Some(0)))
    )).isEmpty)
  }

  test("stages that call no model cannot carry tokens, model, prompt or schema version") {
    val resolve = queryAudit.stages(0)
    rejects(
      queryAudit.copy(stages = queryAudit.stages.updated(0, resolve.copy(modelId = Some("m")))),
      ErrorCode.Inconsistent,
      "$.stages[0]"
    )
    rejects(
      queryAudit.copy(stages =
        queryAudit.stages.updated(0, resolve.copy(promptVersion = Some("p-v1")))
      ),
      ErrorCode.Inconsistent,
      "$.stages[0]"
    )
  }

  test("model identity and versions are tokens") {
    rejects(
      queryAudit.copy(stages = queryAudit.stages.updated(1, plan.copy(modelId = Some("a b")))),
      ErrorCode.MalformedId,
      "$.stages[1].modelId"
    )
    rejects(
      queryAudit.copy(stages =
        queryAudit.stages.updated(1, plan.copy(promptVersion = Some("a b")))
      ),
      ErrorCode.MalformedId,
      "$.stages[1].promptVersion"
    )
    rejects(
      queryAudit.copy(stages =
        queryAudit.stages.updated(1, plan.copy(outputSchemaVersion = Some("")))
      ),
      ErrorCode.MalformedId,
      "$.stages[1].outputSchemaVersion"
    )
    assert(
      errs(queryAudit.copy(stages =
        queryAudit.stages.updated(1, plan.copy(modelId = Some("amazon.titan-embed-text-v2:0")))
      )).isEmpty
    )
  }

  // ---------------------------------------------------------------- verification

  test("verification counts are non-negative and zero when verification did not run") {
    rejects(
      queryAudit.copy(verificationCounts = VerificationCounts(2, -1, 0, 0)),
      ErrorCode.NegativeValue,
      "$.verificationCounts.partiallySupported"
    )
    rejects(
      queryAudit.copy(verificationStatus = None),
      ErrorCode.Inconsistent,
      "$.verificationCounts"
    )
  }

  test("a VERIFIED audit has verified claims only; other statuses may mix") {
    rejects(
      queryAudit.copy(verificationCounts = VerificationCounts(1, 0, 1, 0)),
      ErrorCode.Inconsistent,
      "$.verificationCounts"
    )
    rejects(
      queryAudit.copy(verificationCounts = VerificationCounts(0, 0, 0, 0)),
      ErrorCode.Inconsistent,
      "$.verificationCounts"
    )
    val mixed = queryAudit.copy(
      verificationStatus = Some(VerificationStatus.PartiallySupported),
      verificationCounts = VerificationCounts(2, 1, 1, 0)
    )
    assert(errs(mixed).isEmpty)
    assert(VerificationCounts(2, 1, 1, 0).total == 4)
  }

  test("a verification status needs the answer hash") {
    rejects(
      queryAudit.copy(answerHash = None, abstentionReason = Some("abstained")),
      ErrorCode.Inconsistent,
      "$.answerHash"
    )
    rejects(queryAudit.copy(answerHash = Some("sha256:zz")), ErrorCode.MalformedId, "$.answerHash")
  }

  test("an abstention reason is non-blank and trimmed") {
    rejects(
      queryAudit.copy(abstentionReason = Some(" ")),
      ErrorCode.BlankField,
      "$.abstentionReason"
    )
    rejects(
      queryAudit.copy(abstentionReason = Some(" x")),
      ErrorCode.MalformedId,
      "$.abstentionReason"
    )
  }

  // ---------------------------------------------------------------- wire

  test("every field is required on the wire; a missing key is a decode error") {
    val keys = WireCodec.toJson(queryAudit).obj.keys.toVector.filter(_ != "provenance")
    assert(keys.size == 14)
    for key <- keys do
      val js = ujson.Obj.from(WireCodec.toJson(queryAudit).obj.filterNot(_._1 == key))
      val r = WireCodec.decode[QueryAudit](ujson.write(js))
      assert(r.left.exists(_.exists(_.code == ErrorCode.DecodeError)), s"$key: $r")
  }

  test("an unknown key inside a stage or in the counts is a decode error") {
    for path <- Seq(Vector("stages", "0"), Vector("verificationCounts")) do
      val js = WireCodec.toJson(queryAudit)
      val target = path.foldLeft(js)((v, k) => if k.forall(_.isDigit) then v(k.toInt) else v(k))
      target("surprise") = ujson.Num(1)
      val r = WireCodec.decode[QueryAudit](ujson.write(js))
      assert(r.left.exists(_.exists(_.code == ErrorCode.DecodeError)), s"$path: $r")
  }

  test("the audit holds hashes and identifiers, never answer or prompt text") {
    val json = WireCodec.encode(queryAudit)
    assert(!json.contains(answer.summary) && !json.contains(queryPlan.question))
    assert(json.contains(queryAudit.answerHash.get))
  }
