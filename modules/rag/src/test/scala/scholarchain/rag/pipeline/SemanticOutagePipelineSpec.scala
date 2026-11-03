package scholarchain.rag.pipeline

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{QueryOperation as Op, VerificationStatus as VS}
import scholarchain.rag.answer.{Abstentions, AnswerFx}
import scholarchain.rag.answer.AnswerFx.*
import scholarchain.rag.embedding.{HashingTextEmbedder, PinnedQueryEmbedder}
import scholarchain.rag.evidence.{EvidenceFx, EvidenceInput}
import scholarchain.rag.plan.PlannerTestSupport.{reply as planReply, target as planTarget}
import scholarchain.rag.pipeline.PromptReading.*
import scholarchain.rag.retrieval.{RetrievalError, SemanticRetriever}
import scholarchain.rag.semantic.{CallOutcome, SemanticContextAgent, SemanticReport}
import scholarchain.rag.evidence.EvidenceFx.{Alda, Sered}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.SessionStatus
import scholarchain.storage.vectors.{
  DroppedHits,
  ObjectStoreEmbeddingTextSource,
  VectorQuery,
  VectorQueryPort,
  VectorQueryResult
}

/** Phase 11 D-C1 (R-R2): a semantic stage that fails (transient errors outlasting the port's
  * retries, or a permanent error) is stated as a typed limitation, recorded in the build and the
  * audit, and never confused with "no context found". The graph answer stays VERIFIED.
  */
class SemanticOutagePipelineSpec extends AnyFunSuite:

  private val QComm =
    "Compare the communities of Alda Quorvane and Sered Vask between 2015 and 2019."
  private val Both = Seq("Alda Quorvane", "Sered Vask")
  private val C = "DISTINCT_COAUTHOR_COUNT"
  private val W = Some((2015, 2019))
  private val Code = Abstentions.SemanticContextUnavailable
  private val Down = "throttled-secret-text"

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

  private def agentOver(port: VectorQueryPort)(lim: RuntimeLimits): SemanticContextAgent =
    val v = AnswerFx.vectors
    val pinned =
      PinnedQueryEmbedder.of(new HashingTextEmbedder(v.d.model), v.d.model).toOption.get
    new SemanticContextAgent(
      new SemanticRetriever(
        pinned,
        port,
        new ObjectStoreEmbeddingTextSource(v.d.textStore),
        v.bounds
      ),
      lim
    )

  private def failing(e: StorageError): VectorQueryPort = new VectorQueryPort:
    def query(q: VectorQuery): Either[StorageError, VectorQueryResult] = Left(e)

  private val empty: VectorQueryPort = new VectorQueryPort:
    def query(q: VectorQuery): Either[StorageError, VectorQueryResult] =
      Right(VectorQueryResult("run-x", Vector.empty, DroppedHits(0, 0, 0, 0)))

  private def answered(r: PipelineResult): PipelineResult.Answered = r match
    case a: PipelineResult.Answered => a
    case other => fail(other.toString)

  private def limitationLine(a: PipelineResult.Answered): Option[String] =
    a.answer.summary.linesIterator.find(_.contains(Code))

  private def check(port: VectorQueryPort): Unit =
    val healthyRig = new Rig(QComm, commPlan, honest)
    val healthy = answered(healthyRig.pipeline.run(healthyRig.request()))
    val rig = new Rig(QComm, commPlan, honest, semanticAgent = Some(agentOver(port)))
    val a = answered(rig.pipeline.run(rig.request()))
    // the displayed answer carries the code-composed limitation line
    val line = limitationLine(a).getOrElse(fail("no limitation line: " + a.answer.summary))
    assert(line.startsWith("Limitation:") && line.contains("not a finding that no context exists"))
    assert(!a.answer.summary.contains(Down), "downstream error text reached the answer")
    // the graph answer is unchanged and VERIFIED
    assert(a.answer.verificationStatus == VS.Verified)
    assert(a.answer.claims.map(c => c.text -> c.verificationStatus) ==
      healthy.answer.claims.map(c => c.text -> c.verificationStatus))
    assert(a.answer.summary.linesIterator.filterNot(_ == line).mkString("\n") ==
      healthy.answer.summary)
    // the limitation is backed by the bundle build (a recorded failed call); nothing invented
    assert(a.build.semanticFailures.nonEmpty)
    assert(a.build.semanticFailures.forall(f => f.stage == "query" && f.operations.nonEmpty))
    assert(a.build.bundle.semanticContext.isEmpty && a.build.bundle.graphEvidence.nonEmpty)
    // the audit records the code; stored equals returned
    assert(a.audit.abstentionReason.exists(_.contains(Code)))
    assert(rig.storedAudit(a.sessionId).contains(a.audit))
    assert(rig.session(a.sessionId).status == SessionStatus.Answered)
    // a healthy run has none of this
    assert(limitationLine(healthy).isEmpty && healthy.build.semanticFailures.isEmpty)
    assert(healthy.audit.abstentionReason.isEmpty)

  test("D-C1: a vector store throttled on every attempt is stated as a limitation") {
    check(failing(StorageError.Transient(Down)))
  }

  test("D-C1: a permanent vector error (index missing) is stated as a limitation") {
    check(failing(StorageError.IndexMissing("profiles-" + Down)))
  }

  test("D-C1 control: a true empty vector result states no outage and records no failure") {
    val rig = new Rig(QComm, commPlan, honest, semanticAgent = Some(agentOver(empty)))
    val a = answered(rig.pipeline.run(rig.request()))
    assert(limitationLine(a).isEmpty && !a.answer.summary.contains("Limitation:"))
    assert(a.build.semanticFailures.isEmpty)
    assert(a.audit.abstentionReason.isEmpty)
    assert(a.answer.verificationStatus == VS.Verified)
  }

  // ---------------------------------------------------------------- unit level

  private def failedReport(e: RetrievalError): SemanticReport =
    val call = scholarchain.rag.semantic.SemanticCall(
      scholarchain.rag.semantic.SemanticIndexKind.values.head,
      None,
      None,
      false,
      Vector(Op.SemanticExplanation)
    )
    SemanticReport.Empty.copy(
      calls = Vector(CallOutcome.Failed(call, e)),
      contextOnly = Vector(Op.SemanticExplanation)
    )

  private def buildOver(s: Scn, report: SemanticReport) =
    EvidenceFx.builder(s.lim, s.rag).build(EvidenceInput(s.planned, Some(s.rep), report, s.run))
      .fold(e => fail(e.message), identity)

  test(
    "D-C1 unit: a context-only operation whose call failed is UNAVAILABLE, not NO_CONTEXT_FOUND"
  ) {
    val s = new Scn(Vector(Op.SemanticExplanation), Vector(target(Op.SemanticExplanation)))
    val failed = buildOver(s, failedReport(RetrievalError("query", "x")))
    val st = Abstentions.statements(failed)
    assert(st.map(_.code) == Vector(Code) && st.head.abstains)
    assert(st.head.text.contains("not a finding that no context exists"))
    assert(Abstentions.semanticOutageLimitation(failed).isEmpty, "no duplicate line")
    // the control: a call that was served with nothing stays NO_CONTEXT_FOUND
    val none = Abstentions.statements(s.build)
    assert(none.map(_.code) == Vector(Abstentions.NoContext))
    assert(s.build.semanticFailures.isEmpty)
  }

  test("D-C1 unit: a mismatch failure is not an outage failure; an embed failure is recorded") {
    val s = new Scn(Vector(Op.SemanticExplanation), Vector(target(Op.SemanticExplanation)))
    val embed = buildOver(s, failedReport(RetrievalError("embed", "x")))
    assert(embed.semanticFailures.map(_.stage) == Vector("embed"))
    val mm = scholarchain.rag.embedding.ModelMismatch("a", "b")
    val mismatch = buildOver(s, failedReport(RetrievalError("query", "x", Some(mm))))
    assert(mismatch.semanticFailures.isEmpty)
    assert(Abstentions.statements(mismatch).map(_.code) == Vector(Abstentions.NoContext))
  }

  test("D-C1 unit: the limitation exists only when the build records a failure") {
    val s = new Scn(Vector(Op.SemanticExplanation), Vector(target(Op.SemanticExplanation)))
    assert(Abstentions.semanticOutageLimitation(s.build).isEmpty)
    assert(Abstentions.SemanticContextUnavailable != Abstentions.NoContext)
    assert(Abstentions.SemanticContextUnavailable != Abstentions.SemanticUnavailable)
  }
end SemanticOutagePipelineSpec
