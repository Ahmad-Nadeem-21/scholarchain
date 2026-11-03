package scholarchain.rag.pipeline

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{ContentHash, QueryId}
import scholarchain.core.model.{QueryOperation as Op, VerificationStatus as VS}
import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.rag.TestSupport
import scholarchain.rag.answer.{Abstentions, AnswerFx}
import scholarchain.rag.answer.AnswerFx.*
import scholarchain.rag.embedding.{HashingTextEmbedder, ModelMismatch, PinnedQueryEmbedder}
import scholarchain.rag.evidence.EvidenceFx
import scholarchain.rag.evidence.EvidenceFx.{Alda, Sered}
import scholarchain.rag.pipeline.PromptReading.*
import scholarchain.rag.plan.PlannerTestSupport.{reply as planReply, target as planTarget}
import scholarchain.rag.retrieval.{RetrievalError, SemanticRetriever}
import scholarchain.rag.runtime.{RuntimeHealth, SemanticHealth}
import scholarchain.rag.semantic.{CallOutcome, SemanticContextAgent, SemanticInput, SemanticReport}
import scholarchain.storage.dynamodb.{QuerySessions, SessionStatus}
import scholarchain.storage.vectors.ObjectStoreEmbeddingTextSource

/** Phase 10 10-0r. P-7: an embedding model mismatch stays typed from the vector port to the answer,
  * the audit and the readiness signal. P-3: a query ID equal to the session ID is accepted.
  */
class ModelMismatchPipelineSpec extends AnyFunSuite:

  private val QComm =
    "Compare the communities of Alda Quorvane and Sered Vask between 2015 and 2019."
  private val Both = Seq("Alda Quorvane", "Sered Vask")
  private val C = "DISTINCT_COAUTHOR_COUNT"
  private val W = Some((2015, 2019))

  private def commPlan = planReply(
    Seq("COMMUNITY_COMPARISON"),
    Seq(planTarget("COMMUNITY_COMPARISON", Both)),
    Both,
    windows = Seq((2015, 2019))
  )

  private def honest(req: scholarchain.core.modelcall.LlmRequest): String =
    val l = graphLines(req.prompt)
    jreply(
      jclaim(
        "METRIC",
        Vector(metricId(l, "collaboration", Alda, 2015)),
        Some(C),
        Some("3"),
        W,
        Vector(Alda)
      ),
      jclaim(
        "METRIC",
        Vector(metricId(l, "collaboration", Sered, 2015)),
        Some(C),
        Some("9"),
        W,
        Vector(Sered)
      )
    )

  /** The run's model is TestSupport.model(); queries are embedded with this one. */
  private val OtherModel: EmbeddingModelIdentity = TestSupport.model(version = "v2")
  private val RunModel: EmbeddingModelIdentity = AnswerFx.vectors.d.model

  /** A semantic agent whose pinned query embedder is NOT the model the served run was loaded with:
    * the vector port refuses every query with the typed mismatch.
    */
  private def mismatchedAgent(lim: RuntimeLimits): SemanticContextAgent =
    val v = AnswerFx.vectors
    val pinned =
      PinnedQueryEmbedder.of(new HashingTextEmbedder(OtherModel), OtherModel).toOption.get
    new SemanticContextAgent(
      new SemanticRetriever(
        pinned,
        v.port,
        new ObjectStoreEmbeddingTextSource(v.d.textStore),
        v.bounds
      ),
      lim
    )

  private def answered(r: PipelineResult): PipelineResult.Answered = r match
    case a: PipelineResult.Answered => a
    case other => fail(other.toString)

  private val Expected = ModelMismatch(RunModel.fingerprint, OtherModel.fingerprint)

  // ---------------------------------------------------------------- P-7 (a): typed through retrieval

  test("P-7a probe: the mismatch is a typed outcome of the retriever with both identities") {
    val v = AnswerFx.vectors
    val pinned =
      PinnedQueryEmbedder.of(new HashingTextEmbedder(OtherModel), OtherModel).toOption.get
    val r = new SemanticRetriever(
      pinned,
      v.port,
      new ObjectStoreEmbeddingTextSource(v.d.textStore),
      v.bounds
    ).retrieve(scholarchain.rag.retrieval.SemanticRequest("any question", "researcher-profile", 3))
    r match
      case Left(e: RetrievalError) =>
        assert(e.stage == "query" && e.mismatch.contains(Expected))
      case other => fail(other.toString)
    // any other port failure carries no mismatch
    assert(RetrievalError.ofPort(scholarchain.storage.StorageError.Transient("x")).mismatch.isEmpty)
  }

  test(
    "P-7a probe: the semantic agent reports the mismatch in its report and in every failed call"
  ) {
    val scn = AnswerFx.community()
    val report = mismatchedAgent(scn.lim)
      .retrieve(SemanticInput.from(scn.planned, Some(scn.rep)), scn.run)
    assert(report.modelMismatch.contains(Expected))
    assert(report.calls.nonEmpty && report.entries.isEmpty && !report.anyServed)
    assert(report.calls.forall {
      case CallOutcome.Failed(_, e) => e.mismatch.contains(Expected)
      case _ => false
    })
    // the matching embedder reports none
    val healthy = scn.lim
    val ok = AnswerFx.vectors.agent(healthy)
      .retrieve(SemanticInput.from(scn.planned, Some(scn.rep)), scn.run)
    assert(ok.modelMismatch.isEmpty)
  }

  // ---------------------------------------------------------------- P-7 (b), (c), (d): the pipeline

  test("P-7b/c/d probe: the answer carries the limitation, the audit the code, readiness fails") {
    val healthyRig = new Rig(QComm, commPlan, honest)
    val healthy = answered(healthyRig.pipeline.run(healthyRig.request()))
    assert(!healthy.answer.summary.contains("semantic context is unavailable"))
    assert(healthy.audit.abstentionReason.isEmpty)
    assert(healthyRig.health.snapshot().semantic == SemanticHealth.Ok)

    val rig = new Rig(QComm, commPlan, honest, semanticAgent = Some(mismatchedAgent))
    val a = answered(rig.pipeline.run(rig.request()))

    // (c) the explicit, code-composed limitation line; the graph answer is otherwise unchanged
    val line = a.answer.summary.linesIterator.find(_.contains("semantic context is unavailable"))
      .getOrElse(fail("no limitation line: " + a.answer.summary))
    assert(line.startsWith("Limitation:") && line.contains(ModelMismatch.Code))
    assert(line.contains(RunModel.fingerprint) && line.contains(OtherModel.fingerprint))
    assert(a.answer.verificationStatus == VS.Verified)
    assert(a.answer.claims.map(c => c.text -> c.verificationStatus) ==
      healthy.answer.claims.map(c => c.text -> c.verificationStatus))
    assert(a.answer.summary.linesIterator.filterNot(_ == line).mkString("\n") ==
      healthy.answer.summary)
    assert(a.build.bundle.semanticContext.isEmpty && a.build.bundle.graphEvidence.nonEmpty)
    // the limitation names no evidence it does not have
    assert(!a.answer.claims.exists(_.text.contains("semantic context is unavailable")))

    // (b) the audit records the stable code; stored equals returned
    assert(a.audit.abstentionReason.exists(_.contains(ModelMismatch.Code)))
    assert(a.audit.answerHash.isDefined)
    assert(rig.storedAudit(a.sessionId).contains(a.audit))
    assert(rig.session(a.sessionId).status == SessionStatus.Answered)

    // (d) the readiness signal reports it with both identities, and says not ready
    val snap = rig.health.snapshot()
    assert(snap.semantic == SemanticHealth.ModelMismatchDetected(Expected))
    assert(!snap.ready && !rig.health.ready)
    assert(snap.notReadyCodes == Vector(ModelMismatch.Code))
  }

  test("P-7d probe: a later query that is served by the vector side clears the signal") {
    val health = new RuntimeHealth()
    val bad =
      new Rig(QComm, commPlan, honest, semanticAgent = Some(mismatchedAgent), health = health)
    answered(bad.pipeline.run(bad.request()))
    assert(!health.ready)
    val good = new Rig(QComm, commPlan, honest, health = health)
    answered(good.pipeline.run(good.request()))
    assert(health.ready && health.snapshot().semantic == SemanticHealth.Ok)
  }

  test("P-7c unit: the limitation exists only for a report that names a mismatch") {
    assert(Abstentions.semanticLimitation(SemanticReport.Empty).isEmpty)
    val with_ = SemanticReport.Empty.copy(
      modelMismatch = Some(Expected),
      contextOnly = Vector(Op.SemanticExplanation)
    )
    val s = Abstentions.semanticLimitation(with_)
    assert(s.size == 1 && !s.head.abstains && s.head.evidenceIds.isEmpty)
    assert(s.head.code == ModelMismatch.Code && s.head.operation == Op.SemanticExplanation)
  }

  // ---------------------------------------------------------------- D-05: query ID = incarnation ID

  test(
    "D-05 probe: the query ID is the incarnation ID, recorded everywhere; the job ID is the session ID"
  ) {
    val rig = new Rig(QComm, commPlan, honest)
    val req = QueryRequest
      .forSession(
        rig.question,
        Rig.Principal,
        "idem-key-1",
        "req-1",
        ContentHash.of(rig.question),
        3600L
      )
      .fold(e => fail(e.message), identity)
    val expectedId = QuerySessions.sessionIdFor(Rig.Principal, "idem-key-1").toOption.get
    assert(
      req.sessionId == expectedId,
      "the session ID is storage's, not a second derivation"
    )
    val a = answered(rig.pipeline.run(req))
    val qid = rig.session(expectedId).queryId
    assert(QueryId.isValid(qid) && qid != expectedId)
    assert(a.sessionId == expectedId && a.queryId == qid)
    assert(a.answer.queryId == qid && a.audit.queryId == qid)
    assert(
      a.audit.sessionId.contains(expectedId) && a.audit.provenance.sourceRecordId == qid
    )
    assert(rig.session(expectedId).status == SessionStatus.Answered)

    // the same (principal, key, digest) again: a replay, nothing executed a second time
    val again = rig.pipeline.run(req)
    assert(again.isInstanceOf[PipelineResult.Replayed] && again.sessionId == expectedId)
    assert(again.asInstanceOf[PipelineResult.Replayed].queryId == qid)
    assert(rig.synthLlm.calls == 1 && rig.plannerLlm.calls == 1)

    // another key is another session and another query ID
    val other = QueryRequest
      .forSession(
        rig.question,
        Rig.Principal,
        "idem-key-2",
        "req-2",
        ContentHash.of(rig.question),
        3600L
      )
      .toOption.get
    assert(other.sessionId != expectedId)
    // a key storage refuses is a typed refusal, not a query
    assert(
      QueryRequest.forSession(rig.question, Rig.Principal, "bad key", "r", "d", 3600L).isLeft
    )
  }
end ModelMismatchPipelineSpec
