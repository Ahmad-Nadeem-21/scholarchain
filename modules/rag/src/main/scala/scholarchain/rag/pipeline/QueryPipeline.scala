package scholarchain.rag.pipeline

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.ids.IdSyntax
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{
  AnswerResponse,
  Provenance,
  QueryAudit,
  QueryPlan,
  QueryStage,
  RecordKind,
  SourceType,
  StageAudit,
  VerificationCounts,
  VerificationStatus
}
import scholarchain.rag.answer.{
  Abstentions,
  AnswerAssembler,
  AnswerSynthesisAgent,
  Assembled,
  BundleFacts,
  SynthesisInput,
  SynthesisResult,
  SystemStatement
}
import scholarchain.rag.evidence.{EvidenceBuildResult, EvidenceBuilderAgent, EvidenceInput}
import scholarchain.rag.graph.{DeterministicRetrieval, GraphPortProvider, RetrievalReport}
import scholarchain.rag.plan.QueryPlannerAgent
import scholarchain.rag.resolve.{NameOutcome, ResearcherResolverAgent}
import scholarchain.rag.semantic.{SemanticContextAgent, SemanticInput, SemanticReport}
import scholarchain.rag.verify.{ClaimVerifier, LimitationBacking, VerificationReport}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{
  Begun,
  DynamoStore,
  EvidenceBundles,
  LedgerLayout,
  QueryAudits,
  QuerySessions,
  SessionRecord,
  SessionRequest
}
import scholarchain.storage.s3.{KeyLayout, ObjectStore, StorageZone}

/** The stores one query writes to, all behind storage ports (in-memory fakes in tests). */
final case class PipelineStores(
    dynamo: DynamoStore,
    objects: ObjectStore,
    ledger: LedgerLayout,
    keys: KeyLayout
)

/** The clocks the pipeline reads, injected so a test is deterministic. `nowEpochSeconds` is the
  * session clock (storage reads none); `nanoTime` measures latency.
  */
final case class PipelineClock(nowEpochSeconds: () => Long, nanoTime: () => Long)

object PipelineClock:
  def system: PipelineClock =
    PipelineClock(() => System.currentTimeMillis() / 1000L, () => System.nanoTime())

/** Where a finished answer's JSON is kept. The session records its location, hash and status, never
  * its text (storage). The service may supply its own archive; [[ObjectStoreAnswerArchive]] writes
  * through the storage object-store port.
  */
trait AnswerArchive:
  /** Stores exactly `WireCodec.encode(response)` and returns its `s3://bucket/key` location. */
  def store(response: AnswerResponse): Either[StorageError, String]

final class ObjectStoreAnswerArchive(objects: ObjectStore, keys: KeyLayout) extends AnswerArchive:
  def store(response: AnswerResponse): Either[StorageError, String] =
    val bytes = WireCodec.encode(response).getBytes(UTF_8)
    val name = QuerySessions.answerHash(response).replace(':', '_') + ".json"
    for
      ref <- keys.stable(StorageZone.Reports, "answers", name)
      _ <- objects.putIfAbsent(ref, bytes, "application/json", Map.empty)
    yield ref.uri

/** One query as the service hands it over. The query ID is caller-supplied and distinct for every
  * query (decision D-02 Q7).
  *
  * @param requestDigest
  *   `sha256:<hex>` of the canonical request, computed by the service
  * @param ttlSeconds
  *   the configured session retention
  */
final case class QueryRequest(
    queryId: String,
    question: String,
    principal: String,
    idempotencyKey: String,
    requestId: String,
    requestDigest: String,
    ttlSeconds: Long
)

/** An abstaining answer: the query could not be answered (or not at all), and why. There is no
  * model claim in it. `reasonCode` is a code token (it is also the session's failure code).
  */
final case class AbstentionAnswer(
    queryId: String,
    reasonCode: String,
    summary: String,
    statements: Vector[SystemStatement],
    evidenceBundleId: Option[String]
)

/** How a query ended. */
sealed trait PipelineResult:
  def queryId: String

object PipelineResult:
  /** A synthesized (or deterministic) answer, verified, stored and audited.
    *
    * @param verification
    *   the claim verdicts; None when no model claim exists (a deterministic answer)
    */
  final case class Answered(
      queryId: String,
      answer: AnswerResponse,
      assembled: Assembled,
      verification: Option[VerificationReport],
      statements: Vector[SystemStatement],
      build: EvidenceBuildResult,
      synthesis: Option[SynthesisResult],
      audit: QueryAudit,
      sessionId: String,
      answerLocation: String
  ) extends PipelineResult

  /** No answer: the session ended FAILED with `failureCode`. `audit` is present when the query got
    * as far as a stored plan (an audit needs one).
    */
  final case class Abstained(
      queryId: String,
      abstention: AbstentionAnswer,
      audit: Option[QueryAudit],
      sessionId: String,
      build: Option[EvidenceBuildResult]
  ) extends PipelineResult

  /** The idempotency key was seen before: nothing was executed (storage `Begun.Replay`). */
  final case class Replayed(queryId: String, record: SessionRecord) extends PipelineResult

  /** A store call failed; the session stays in its last state. */
  final case class StoreFailed(queryId: String, stage: String, error: StorageError)
      extends PipelineResult

/** QueryPipeline: one question, end to end, over storage ports and the stage agents (Phase 9, step
  * 9d). Order:
  *
  * `QuerySessions.begin` -> graph session (once) -> plan -> `recordPlan` -> resolve -> graph
  * retrieval -> semantic retrieval -> evidence builder -> `EvidenceBundles.record` -> synthesis (or
  * abstention) -> verification -> core `AnswerResponse` -> `recordAnswer` (or `recordFailure` for a
  * full abstention) -> `QueryAudits.recordAudit`.
  *
  * Guarantees:
  *   - the graph port comes from the provider ONCE per query; the resolver and the retrieval share
  *     that session, so all graph evidence is of one run;
  *   - the audit holds identifiers, hashes, versions, counts and latencies, never question, answer,
  *     claim, evidence or prompt text, and its abstention reason is ASCII codes (at most 1024
  *     bytes);
  *   - a full abstention ends the session FAILED with a code token; an answer (even one whose
  *     claims were all withheld) ends it ANSWERED with the verification status;
  *   - nothing here writes to a graph or builds query text.
  *
  * The audit can only be written after `recordPlan` (storage requires the plan reference), so a
  * query that fails before a plan exists ends FAILED without an audit.
  */
final class QueryPipeline(
    planner: QueryPlannerAgent,
    synthesis: AnswerSynthesisAgent,
    graph: GraphPortProvider,
    semantic: SemanticContextAgent,
    builder: EvidenceBuilderAgent,
    limits: RuntimeLimits,
    stores: PipelineStores,
    archive: AnswerArchive,
    snapshot: String,
    clock: PipelineClock = PipelineClock.system
):
  import QueryPipeline.*

  private def ms(fromNanos: Long): Long = math.max(0L, (clock.nanoTime() - fromNanos) / 1000000L)

  private val retrieval = new DeterministicRetrieval(graph, limits, clock.nanoTime)

  /** The named budgets recorded on the session (storage `SessionRequest.budgets`). */
  def budgets: Map[String, Long] = Map(
    "planner_max_output_tokens" -> limits.runtime.plannerMaxOutputTokens.toLong,
    "synthesis_max_output_tokens" -> limits.runtime.synthesisMaxOutputTokens.toLong,
    "prompt_budget_chars" -> limits.runtime.promptBudgetChars.toLong,
    "synthesis_prompt_budget_chars" -> limits.runtime.synthesisPromptBudgetChars.toLong,
    "semantic_max_calls" -> limits.runtime.semanticMaxCalls.toLong,
    "structured_output_max_attempts" -> limits.runtime.structuredOutputMaxAttempts.toLong,
    "stage_timeout_ms" -> limits.runtime.stageTimeoutMs.toLong,
    "max_graph_evidence_items" -> limits.runtime.maxGraphEvidenceItems.toLong,
    "max_semantic_evidence_items" -> limits.runtime.maxSemanticEvidenceItems.toLong
  )

  def run(req: QueryRequest): PipelineResult =
    val t0 = clock.nanoTime()
    val sessionRequest = SessionRequest(
      req.principal,
      req.idempotencyKey,
      req.requestId,
      req.requestDigest,
      limits.query,
      budgets,
      req.ttlSeconds
    )
    QuerySessions.begin(stores.dynamo, stores.ledger, sessionRequest, clock.nowEpochSeconds()) match
      case Left(e) => PipelineResult.StoreFailed(req.queryId, "begin", e)
      case Right(Begun.Replay(r)) => PipelineResult.Replayed(req.queryId, r)
      case Right(Begun.Started(r)) => execute(req, r, t0)

  // ---------------------------------------------------------------- the stages

  private def earlyFailure(
      req: QueryRequest,
      rec: SessionRecord,
      code: String,
      text: String
  ): PipelineResult =
    QuerySessions.recordFailure(
      stores.dynamo,
      stores.ledger,
      rec,
      code,
      clock.nowEpochSeconds()
    ) match
      case Left(e) => PipelineResult.StoreFailed(req.queryId, "recordFailure", e)
      case Right(_) =>
        PipelineResult.Abstained(
          req.queryId,
          AbstentionAnswer(req.queryId, code, text, Vector.empty, None),
          None,
          rec.sessionId,
          None
        )

  private def execute(req: QueryRequest, rec: SessionRecord, t0: Long): PipelineResult =
    graph.current() match
      case Left(_) =>
        earlyFailure(req, rec, GraphUnavailable, "The collaboration graph is not available.")
      case Right(session) =>
        val run = session.context(snapshot)
        val planResult = planner.plan(req.queryId, req.question, run)
        planResult.outcome match
          case Left(failure) =>
            earlyFailure(
              req,
              rec,
              failure.code,
              "The question could not be turned into a supported plan."
            )
          case Right(planned) =>
            QuerySessions.recordPlan(
              stores.dynamo,
              stores.ledger,
              rec,
              planned.plan,
              clock.nowEpochSeconds()
            ) match
              case Left(e) => PipelineResult.StoreFailed(req.queryId, "recordPlan", e)
              case Right(t) =>
                val resolver = new ResearcherResolverAgent(session.port, limits, clock.nanoTime)
                val resolution = resolver.resolve(planned.plan, run)
                val front = scholarchain.rag.pipeline.FrontEndResult.Planned(
                  planned,
                  resolution,
                  planResult.audit
                )
                val graphReport: Option[RetrievalReport] =
                  if resolution.ready.isEmpty then None
                  else
                    retrieval.execute(
                      session,
                      run,
                      planned.plan,
                      resolution.ready,
                      resolution.evidence.size
                    ).toOption
                val semanticReport: SemanticReport =
                  semantic.retrieve(SemanticInput.from(front, graphReport), run)
                builder.build(EvidenceInput(front, graphReport, semanticReport, run)) match
                  case Left(err) =>
                    abstainAfterPlan(
                      req,
                      t.sessionRecord,
                      front,
                      graphReport,
                      semanticReport,
                      None,
                      BuildFailed,
                      s"The evidence could not be assembled: ${err.message}",
                      Vector.empty,
                      None,
                      run,
                      t0
                    )
                  case Right(build) =>
                    answerOrAbstain(
                      req,
                      t.sessionRecord,
                      front,
                      graphReport,
                      semanticReport,
                      build,
                      run,
                      t0
                    )

  private def answerOrAbstain(
      req: QueryRequest,
      rec: SessionRecord,
      front: scholarchain.rag.pipeline.FrontEndResult.Planned,
      graphReport: Option[RetrievalReport],
      semanticReport: SemanticReport,
      build: EvidenceBuildResult,
      run: RunContext,
      t0: Long
  ): PipelineResult =
    val bundle = build.bundle
    val recorded: Either[StorageError, Option[String]] =
      if bundle.graphEvidence.isEmpty && bundle.semanticContext.isEmpty then Right(None)
      else
        EvidenceBundles.record(
          stores.dynamo,
          stores.objects,
          stores.ledger,
          stores.keys,
          rec.sessionId,
          bundle
        ).map(_ => Some(bundle.bundleId))
    recorded match
      case Left(e) => PipelineResult.StoreFailed(req.queryId, "recordBundle", e)
      case Right(bundleId) =>
        val statements = Abstentions.statements(build)
        val modelOps = Abstentions.modelOperations(build)
        def abstain(code: String, text: String, synth: Option[SynthesisResult]) =
          abstainAfterPlan(
            req,
            rec,
            front,
            graphReport,
            semanticReport,
            Some(build),
            code,
            text,
            statements,
            synth,
            run,
            t0
          )
        if modelOps.isEmpty then
          if statements.exists(!_.abstains) then
            finishAnswer(
              req,
              rec,
              front,
              graphReport,
              semanticReport,
              build,
              bundleId.get,
              None,
              None,
              statements,
              run,
              t0
            )
          else
            val first = statements.headOption
            abstain(
              first.map(_.code).getOrElse(Abstentions.NoEvidence),
              first.map(_.text).getOrElse("There is no evidence to answer from."),
              None
            )
        else
          val synthResult = synthesis.synthesize(SynthesisInput(req.question, build, modelOps))
          synthResult.outcome match
            case Left(f) =>
              abstain(f.code, s"The answer could not be written: ${f.message}", Some(synthResult))
            case Right(ok) =>
              val tv = clock.nanoTime()
              // LIMITATION codes are checked against what the run recorded (review m4)
              val backing = LimitationBacking.of(
                build,
                graphReport,
                front.planned.plan.windows.map(_.key)
              )
              val report = new ClaimVerifier(ok.shown, backing).verify(ok.output.claims)
              finishAnswer(
                req,
                rec,
                front,
                graphReport,
                semanticReport,
                build,
                bundleId.get,
                Some(synthResult),
                Some((report, ms(tv))),
                statements,
                run,
                t0
              )

  // ---------------------------------------------------------------- endings

  private def finishAnswer(
      req: QueryRequest,
      rec: SessionRecord,
      front: scholarchain.rag.pipeline.FrontEndResult.Planned,
      graphReport: Option[RetrievalReport],
      semanticReport: SemanticReport,
      build: EvidenceBuildResult,
      bundleId: String,
      synth: Option[SynthesisResult],
      verified: Option[(VerificationReport, Long)],
      statements: Vector[SystemStatement],
      run: RunContext,
      t0: Long
  ): PipelineResult =
    val plan = front.planned.plan
    val promptVersion = synth.flatMap(_.audit.promptVersion).orElse(plan.provenance.promptVersion)
    val modelVersion = synth.flatMap(_.audit.modelVersion).orElse(plan.provenance.modelVersion)
    (promptVersion, modelVersion) match
      case (Some(p), Some(m)) =>
        val assembled = AnswerAssembler.assemble(
          req.queryId,
          bundleId,
          run.snapshot,
          run.runId,
          p,
          m,
          verified.map(_._1),
          statements,
          new BundleFacts(
            synth.flatMap(_.outcome.toOption).map(_.shown).getOrElse(build.bundle)
          )
        )
        val response = assembled.response
        val outcome =
          for
            location <- archive.store(response)
            t <- QuerySessions.recordAnswer(
              stores.dynamo,
              stores.ledger,
              rec,
              response,
              location,
              clock.nowEpochSeconds()
            )
          yield (location, t.sessionRecord)
        outcome match
          case Left(e) => PipelineResult.StoreFailed(req.queryId, "recordAnswer", e)
          case Right((location, _)) =>
            val abstaining = statements.filter(_.abstains)
            val verifyStage = verified.map { (_, millis) =>
              StageAudit(QueryStage.Verify, millis, 0, None, None, None, None, None, None)
            }
            val audit = auditOf(
              req,
              rec,
              plan,
              run,
              front,
              graphReport,
              semanticReport,
              Some(build),
              synth.map(_.audit),
              verifyStage,
              Some(response.verificationStatus),
              assembled.counts,
              Some(QuerySessions.answerHash(response)),
              reasonOf(abstaining),
              Some(p),
              Some(m),
              t0
            )
            QueryAudits.recordAudit(
              stores.dynamo,
              stores.ledger,
              rec.sessionId,
              audit,
              clock.nowEpochSeconds()
            ) match
              case Left(e) => PipelineResult.StoreFailed(req.queryId, "recordAudit", e)
              case Right(_) =>
                PipelineResult.Answered(
                  req.queryId,
                  response,
                  assembled,
                  verified.map(_._1),
                  statements,
                  build,
                  synth,
                  audit,
                  rec.sessionId,
                  location
                )
      case _ =>
        abstainAfterPlan(
          req,
          rec,
          front,
          graphReport,
          semanticReport,
          Some(build),
          NoVersions,
          "The answer cannot be attributed to a prompt and model version.",
          statements,
          synth,
          run,
          t0
        )

  private def abstainAfterPlan(
      req: QueryRequest,
      rec: SessionRecord,
      front: scholarchain.rag.pipeline.FrontEndResult.Planned,
      graphReport: Option[RetrievalReport],
      semanticReport: SemanticReport,
      build: Option[EvidenceBuildResult],
      code: String,
      text: String,
      statements: Vector[SystemStatement],
      synth: Option[SynthesisResult],
      run: RunContext,
      t0: Long
  ): PipelineResult =
    val plan = front.planned.plan
    QuerySessions.recordFailure(
      stores.dynamo,
      stores.ledger,
      rec,
      code,
      clock.nowEpochSeconds()
    ) match
      case Left(e) => PipelineResult.StoreFailed(req.queryId, "recordFailure", e)
      case Right(_) =>
        val recorded =
          build.exists(b => b.bundle.graphEvidence.nonEmpty || b.bundle.semanticContext.nonEmpty)
        val summary =
          if statements.isEmpty then text
          else (text +: statements.map(s => s.text)).distinct.mkString("\n")
        val audit = auditOf(
          req,
          rec,
          plan,
          run,
          front,
          graphReport,
          semanticReport,
          build.filter(_ => recorded),
          synth.map(_.audit),
          None,
          None,
          VerificationCounts(0, 0, 0, 0),
          None,
          Some(reasonCodes(code, statements)),
          synth.flatMap(_.audit.promptVersion),
          synth.flatMap(_.audit.modelVersion),
          t0
        )
        QueryAudits.recordAudit(
          stores.dynamo,
          stores.ledger,
          rec.sessionId,
          audit,
          clock.nowEpochSeconds()
        ) match
          case Left(e) => PipelineResult.StoreFailed(req.queryId, "recordAudit", e)
          case Right(_) =>
            PipelineResult.Abstained(
              req.queryId,
              AbstentionAnswer(
                req.queryId,
                code,
                summary,
                statements,
                build.filter(_ => recorded).map(_.bundle.bundleId)
              ),
              Some(audit),
              rec.sessionId,
              build
            )

  // ---------------------------------------------------------------- the audit

  private def reasonOf(abstaining: Vector[SystemStatement]): Option[String] =
    if abstaining.isEmpty then None
    else Some(reasonCodes(abstaining.head.code, abstaining))

  /** ASCII only (codes and operation names), cut to storage's byte bound. */
  private def reasonCodes(code: String, statements: Vector[SystemStatement]): String =
    val parts = statements.map(s => s"${s.operation.wire}:${s.code}").distinct
    val full = (code +: parts).mkString(";")
    if full.length > QueryAudits.Bounds.MaxReasonBytes then
      full.take(QueryAudits.Bounds.MaxReasonBytes)
    else full

  private def auditOf(
      req: QueryRequest,
      rec: SessionRecord,
      plan: QueryPlan,
      run: RunContext,
      front: scholarchain.rag.pipeline.FrontEndResult.Planned,
      graphReport: Option[RetrievalReport],
      semanticReport: SemanticReport,
      build: Option[EvidenceBuildResult],
      synthAudit: Option[StageAudit],
      verifyAudit: Option[StageAudit],
      status: Option[VerificationStatus],
      counts: VerificationCounts,
      answerHash: Option[String],
      abstentionReason: Option[String],
      promptVersion: Option[String],
      modelVersion: Option[String],
      t0: Long
  ): QueryAudit =
    val retrieveStats =
      (graphReport.map(_.stats).toVector :+ semanticReport.stats)
    val retrieveStage =
      if retrieveStats.forall(_.calls == 0) && graphReport.isEmpty then None
      else
        Some(
          StageAudit(
            QueryStage.Retrieve,
            retrieveStats.map(_.latencyMs).sum,
            retrieveStats.map(_.retries).sum,
            None,
            None,
            None,
            None,
            None,
            None
          )
        )
    val stages = (Vector(front.resolution.audit, front.planAudit) ++ retrieveStage.toVector ++
      synthAudit.toVector ++ verifyAudit.toVector).sortBy(_.stage.ordinal)
    val resolved = front.resolution.outcomes.collect { case r: NameOutcome.Resolved =>
      r.researcherId
    }.distinct
    val researcherIds = build.fold(resolved)(b => b.bundle.researcherIds.distinct)
    val total = math.max(ms(t0), stages.map(_.latencyMs).max)
    QueryAudit(
      queryId = req.queryId,
      sessionId = Some(rec.sessionId),
      planHash = QuerySessions.planHash(plan),
      researcherIds = researcherIds,
      evidenceBundleId = build.map(_.bundle.bundleId),
      evidenceIds =
        build.fold(Vector.empty[String])(b =>
          (b.bundle.graphEvidence ++ b.bundle.semanticContext).map(_.evidenceId)
        ),
      metricVersions = build.fold(Vector.empty[String])(_.metricVersions.filter(
        IdSyntax.isVersionToken
      )),
      graphRunId = Some(run.runId),
      stages = stages,
      totalLatencyMs = total,
      verificationStatus = status,
      verificationCounts = counts,
      answerHash = answerHash,
      abstentionReason = abstentionReason,
      provenance = Provenance(
        SourceType.Scholarchain,
        req.queryId,
        run.snapshot,
        run.runId,
        RecordKind.QueryAudit.current,
        None,
        promptVersion.filter(IdSyntax.isVersionToken),
        modelVersion.filter(IdSyntax.isVersionToken),
        None
      )
    )
end QueryPipeline

object QueryPipeline:
  /** Failure codes of the pipeline itself (session failure codes and audit reasons). */
  val GraphUnavailable: String = "GRAPH_UNAVAILABLE"
  val BuildFailed: String = "EVIDENCE_BUILD_FAILED"
  val NoVersions: String = "NO_PROMPT_OR_MODEL_VERSION"
