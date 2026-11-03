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
import scholarchain.rag.graph.{
  DeterministicRetrieval,
  GraphPortProvider,
  RetrievalError,
  RetrievalReport
}
import scholarchain.rag.plan.QueryPlannerAgent
import scholarchain.rag.runtime.RuntimeHealth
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
  QueryRefStatus,
  QuerySessions,
  SessionLookup,
  SessionRecord,
  SessionRequest
}
import scholarchain.storage.s3.{ObjectStore, RuntimeKeys}

/** The stores one query writes to, all behind storage ports (in-memory fakes in tests). */
final case class PipelineStores(
    dynamo: DynamoStore,
    objects: ObjectStore,
    ledger: LedgerLayout,
    keys: RuntimeKeys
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

final class ObjectStoreAnswerArchive(objects: ObjectStore, keys: RuntimeKeys) extends AnswerArchive:
  def store(response: AnswerResponse): Either[StorageError, String] =
    val bytes = WireCodec.encode(response).getBytes(UTF_8)
    val name = QuerySessions.answerHash(response).replace(':', '_') + ".json"
    for
      ref <- keys.answer(name)
      _ <- objects.putIfAbsent(ref, bytes, "application/json", Map.empty)
    yield ref.uri

/** One query as the service hands it over. The caller supplies a SESSION ID (the job ID, derived
  * from (principal, Idempotency-Key); build the request with [[QueryRequest.forSession]]) and no
  * query ID. The query ID is the incarnation ID `qi:v1:...` (core `QueryId.forIncarnation`) that
  * `QuerySessions.begin` returns (`Begun.queryId`): the pipeline builds the plan, bundle, answer
  * and audit with it and never with the session ID or any other text (Phase 11 D-05 item 1). Two
  * incarnations of one session key therefore get different query IDs and bundle IDs.
  *
  * @param requestDigest
  *   `sha256:<hex>` of the canonical request, computed by the service
  * @param ttlSeconds
  *   the configured session retention
  */
final case class QueryRequest(
    sessionId: String,
    question: String,
    principal: String,
    idempotencyKey: String,
    requestId: String,
    requestDigest: String,
    ttlSeconds: Long
)

object QueryRequest:
  /** The request of an API call: `sessionId` is the session ID derived from (principal,
    * Idempotency-Key) by storage's `QuerySessions.sessionIdFor` (this method calls it; the
    * derivation is not repeated here). A principal or key storage refuses is its
    * `StorageError.Invalid`.
    */
  def forSession(
      question: String,
      principal: String,
      idempotencyKey: String,
      requestId: String,
      requestDigest: String,
      ttlSeconds: Long
  ): Either[StorageError, QueryRequest] =
    QuerySessions.sessionIdFor(principal, idempotencyKey).map(id =>
      QueryRequest(
        id,
        question,
        principal,
        idempotencyKey,
        requestId,
        requestDigest,
        ttlSeconds
      )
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
  /** The session (job) ID. The query ID is on each result that has one: `Answered`, `Abstained` and
    * `Replayed` always; `StoreFailed` only when the session began.
    */
  def sessionId: String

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
  final case class Replayed(record: SessionRecord) extends PipelineResult:
    def sessionId: String = record.sessionId
    def queryId: String = record.queryId

  /** A store call failed after the session began. The pipeline made one best-effort attempt to end
    * the session FAILED with `QueryPipeline.StoreUnavailable` (`QueryPipeline.storeFailed`). If
    * that attempt also failed, the session stays in its last state.
    */
  final case class StoreFailed(
      sessionId: String,
      queryId: Option[String],
      stage: String,
      error: StorageError
  ) extends PipelineResult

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
    clock: PipelineClock = PipelineClock.system,
    health: RuntimeHealth = new RuntimeHealth(),
    onStageWriteFailure: StageWriteFailure => Unit = _ => (),
    onQueryRefWarning: QueryRefWarning => Unit = _ => ()
):
  import QueryPipeline.*

  /** Reports a query reference that storage could not confirm (`QueryRefStatus.warning`) to
    * `onQueryRefWarning`. Observability only: the outcome, status code and audit never change. The
    * hook is called at most once per storage call; a hook that throws is contained.
    */
  private def noteRef(sessionId: String, phase: String, status: QueryRefStatus): Unit =
    status.warning.foreach { w =>
      try onQueryRefWarning(QueryRefWarning(sessionId, phase, w))
      catch case scala.util.control.NonFatal(_) => ()
    }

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
      case Left(e) => PipelineResult.StoreFailed(req.sessionId, None, "begin", e)
      case Right(b @ Begun.Replay(r)) =>
        noteRef(r.sessionId, "begin", b.queryRef)
        PipelineResult.Replayed(r)
      case Right(b @ Begun.Started(r)) =>
        noteRef(r.sessionId, "begin", b.queryRef)
        execute(req, new StageTrail(r), t0)

  // ---------------------------------------------------------------- stage reports

  /** Reports that the query entered `stage` (storage `recordStage`; metadata for the Jobs and
    * Explain views). One conditional write, never retried here. The session record it returns
    * replaces `trail.rec`, so the next transition holds the current version.
    *
    * Failure policy: the stage write is metadata and never changes the outcome by itself. Any
    * failure (transient, conflict, stale, refusal) is reported once to `onStageWriteFailure`, and
    * no further stage is written for this query (no retry storm, no write on a record whose version
    * is in doubt). A conflict is never retried: the terminal transition (ANSWERED or FAILED) is
    * version-checked against the last record this query holds, so a session that really moved under
    * it ends as `StoreFailed` there, not hidden. Stages are entered only before the terminal
    * transition, which is always the last write.
    *
    * Version recovery (Phase 10 repair R-2): a Transient outcome is unknown (the write may have
    * landed). The session is then read ONCE; if it shows exactly this write (the same record with
    * only `stage`, `updatedAt` and the next version changed) the query adopts it, so the terminal
    * transition holds the current version. Anything else is left alone and surfaces as StaleState.
    * A StaleState from the stage write itself is a real conflict signal and is never adopted.
    */
  private def enter(trail: StageTrail, stage: QueryStage): Unit =
    if trail.live then
      QuerySessions.recordStage(
        stores.dynamo,
        stores.ledger,
        trail.rec,
        stage,
        clock.nowEpochSeconds()
      ) match
        case Right(t) => trail.rec = t.sessionRecord
        case Left(e) =>
          trail.live = false
          e match
            case _: StorageError.Transient => adoptLanded(trail, stage)
            case _ => ()
          onStageWriteFailure(StageWriteFailure(trail.rec.sessionId, stage, e))

  /** One re-read after a stage write of unknown outcome. Adopts the stored record only when it is
    * the held one plus exactly this stage write.
    */
  private def adoptLanded(trail: StageTrail, stage: QueryStage): Unit =
    val held = trail.rec
    QuerySessions.get(stores.dynamo, stores.ledger, held.sessionId, clock.nowEpochSeconds()) match
      case Right(SessionLookup.Live(fresh))
          if fresh.version == held.version + 1L && fresh.stage.contains(stage) &&
            fresh.copy(version = held.version, stage = held.stage, updatedAt = held.updatedAt) ==
            held =>
        trail.rec = fresh
      case _ => ()

  /** The end of a query whose store call failed after `begin`: one best-effort attempt to end the
    * session FAILED with [[QueryPipeline.StoreUnavailable]], so that a same-key retry replays a
    * finished session and not a job that never ends.
    *   - the session is read afresh (`QuerySessions.get`), so the write holds the stored version;
    *   - a terminal, expired or missing session is never written (an ANSWERED or FAILED session is
    *     never overwritten);
    *   - one read and one write, no retry; a failure of either is ignored and the original error is
    *     returned (the session may then stay RECEIVED or PLANNED).
    */
  private def storeFailed(
      rec: SessionRecord,
      step: String,
      e: StorageError
  ): PipelineResult =
    QuerySessions.get(stores.dynamo, stores.ledger, rec.sessionId, clock.nowEpochSeconds()) match
      case Right(SessionLookup.Live(fresh)) if !fresh.status.isTerminal =>
        QuerySessions.recordFailure(
          stores.dynamo,
          stores.ledger,
          fresh,
          StoreUnavailable,
          clock.nowEpochSeconds()
        ): Unit
      case _ => ()
    PipelineResult.StoreFailed(rec.sessionId, Some(rec.queryId), step, e)

  /** The readiness signal after a query used the vector side: a model mismatch is reported (a
    * service maps it to not-ready); a served vector call clears it. A query that made no vector
    * call changes nothing.
    */
  private def observeSemantic(report: SemanticReport): Unit =
    report.modelMismatch match
      case Some(m) => health.semanticMismatch(m)
      case None => if report.anyServed then health.semanticOk()

  // ---------------------------------------------------------------- the stages

  private def earlyFailure(
      req: QueryRequest,
      trail: StageTrail,
      code: String,
      text: String
  ): PipelineResult =
    val rec = trail.rec
    QuerySessions.recordFailure(
      stores.dynamo,
      stores.ledger,
      rec,
      code,
      clock.nowEpochSeconds()
    ) match
      case Left(e) => storeFailed(rec, "recordFailure", e)
      case Right(t) =>
        noteRef(rec.sessionId, "recordFailure", t.queryRef)
        PipelineResult.Abstained(
          rec.queryId,
          AbstentionAnswer(rec.queryId, code, text, Vector.empty, None),
          None,
          rec.sessionId,
          None
        )

  private def execute(req: QueryRequest, trail: StageTrail, t0: Long): PipelineResult =
    graph.current() match
      case Left(_) =>
        earlyFailure(req, trail, GraphUnavailable, GraphUnavailableText)
      case Right(session) =>
        val run = session.context(snapshot)
        enter(trail, QueryStage.Plan)
        val planResult = planner.plan(trail.rec.queryId, req.question, run)
        planResult.outcome match
          case Left(failure) =>
            earlyFailure(
              req,
              trail,
              failure.code,
              "The question could not be turned into a supported plan."
            )
          case Right(planned) =>
            QuerySessions.recordPlan(
              stores.dynamo,
              stores.ledger,
              trail.rec,
              planned.plan,
              clock.nowEpochSeconds()
            ) match
              case Left(e) => storeFailed(trail.rec, "recordPlan", e)
              case Right(t) =>
                trail.rec = t.sessionRecord
                // resolve, graph retrieval, semantic retrieval and the builder follow the plan
                enter(trail, QueryStage.Retrieve)
                val resolver = new ResearcherResolverAgent(session.port, limits, clock.nanoTime)
                val resolution = resolver.resolve(planned.plan, run)
                val front = scholarchain.rag.pipeline.FrontEndResult.Planned(
                  planned,
                  resolution,
                  planResult.audit
                )
                // An outage of the store or graph is a failure of the run, never an answer about
                // the data: it ends FAILED with GRAPH_UNAVAILABLE (503 at the API; the key replays
                // the failure, a new Idempotency-Key retries).
                def graphDown(report: Option[RetrievalReport]): PipelineResult =
                  abstainAfterPlan(
                    req,
                    trail.rec,
                    front,
                    report,
                    SemanticReport.Empty,
                    None,
                    GraphUnavailable,
                    GraphUnavailableText,
                    Vector.empty,
                    None,
                    run,
                    t0
                  )
                if resolution.infrastructureFailure then graphDown(None)
                else
                  val retrieved: Either[RetrievalError, Option[RetrievalReport]] =
                    if resolution.ready.isEmpty then Right(None)
                    else
                      retrieval.execute(
                        session,
                        run,
                        planned.plan,
                        resolution.ready,
                        resolution.evidence.size
                      ).map(Some(_))
                  retrieved match
                    case Left(e) if e.infrastructure => graphDown(None)
                    case Right(Some(r)) if r.infrastructureFailure => graphDown(Some(r))
                    case _ =>
                      val graphReport: Option[RetrievalReport] = retrieved.toOption.flatten
                      val semanticReport: SemanticReport =
                        semantic.retrieve(SemanticInput.from(front, graphReport), run)
                      observeSemantic(semanticReport)
                      builder.build(EvidenceInput(front, graphReport, semanticReport, run)) match
                        case Left(_) =>
                          abstainAfterPlan(
                            req,
                            trail.rec,
                            front,
                            graphReport,
                            semanticReport,
                            None,
                            BuildFailed,
                            "The evidence could not be assembled.",
                            Vector.empty,
                            None,
                            run,
                            t0
                          )
                        case Right(build) =>
                          answerOrAbstain(
                            req,
                            trail,
                            front,
                            graphReport,
                            semanticReport,
                            build,
                            run,
                            t0
                          )

  private def answerOrAbstain(
      req: QueryRequest,
      trail: StageTrail,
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
          trail.rec.sessionId,
          bundle
        ).map(_ => Some(bundle.bundleId))
    recorded match
      case Left(e) => storeFailed(trail.rec, "recordBundle", e)
      case Right(bundleId) =>
        val base = Abstentions.statements(build)
        val statements = base ++ Abstentions.semanticLimitation(semanticReport) ++
          Abstentions.semanticOutageLimitation(build)
        val modelOps = Abstentions.modelOperations(build)
        def abstain(code: String, text: String, synth: Option[SynthesisResult]) =
          abstainAfterPlan(
            req,
            trail.rec,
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
          if base.exists(!_.abstains) then
            finishAnswer(
              req,
              trail.rec,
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
            val first = base.headOption
            abstain(
              first.map(_.code).getOrElse(Abstentions.NoEvidence),
              first.map(_.text).getOrElse("There is no evidence to answer from."),
              None
            )
        else
          enter(trail, QueryStage.Synthesize)
          val synthResult = synthesis.synthesize(SynthesisInput(req.question, build, modelOps))
          synthResult.outcome match
            case Left(f) =>
              // fixed wording and a closed code; the model's or provider's text is never shown
              abstain(f.code, s"The answer could not be written [${f.code}].", Some(synthResult))
            case Right(ok) =>
              enter(trail, QueryStage.Verify)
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
                trail.rec,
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
          rec.queryId,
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
          yield (location, t)
        outcome match
          case Left(e) => storeFailed(rec, "recordAnswer", e)
          case Right((location, t)) =>
            noteRef(rec.sessionId, "recordAnswer", t.queryRef)
            val abstaining = statements.filter(_.abstains)
            val degraded = statements.filter(s =>
              s.code == Abstentions.SemanticUnavailable ||
                s.code == Abstentions.SemanticContextUnavailable
            )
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
              reasonOf(abstaining ++ degraded),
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
              case Left(e) =>
                PipelineResult.StoreFailed(rec.sessionId, Some(rec.queryId), "recordAudit", e)
              case Right(_) =>
                PipelineResult.Answered(
                  rec.queryId,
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
      case Left(e) => storeFailed(rec, "recordFailure", e)
      case Right(t) =>
        noteRef(rec.sessionId, "recordFailure", t.queryRef)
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
          case Left(e) =>
            PipelineResult.StoreFailed(rec.sessionId, Some(rec.queryId), "recordAudit", e)
          case Right(_) =>
            PipelineResult.Abstained(
              rec.queryId,
              AbstentionAnswer(
                rec.queryId,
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
      queryId = rec.queryId,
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
        rec.queryId,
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

/** The session record a query holds. It moves with every successful transition, so the next one
  * carries the current version. Not shared between queries or threads.
  */
final private class StageTrail(var rec: SessionRecord):
  var live: Boolean = true

/** A query reference (the lookup behind `GET /v1/explain/{queryId}`) that storage could not
  * confirm. The query went on and its answer, status code and audit are unchanged;
  * `GET .../explain` for this query may be 404 until a later call repairs the reference.
  *
  * @param phase
  *   `begin`, `recordAnswer` or `recordFailure` (a closed set)
  * @param warning
  *   storage's `QueryRefStatus.warning` text (transient or integrity, plus the store's reason); it
  *   holds no question text
  */
final case class QueryRefWarning(sessionId: String, phase: String, warning: String)

/** A stage write that failed; the query went on (see `QueryPipeline.enter`). */
final case class StageWriteFailure(sessionId: String, stage: QueryStage, error: StorageError)

object QueryPipeline:
  /** The stages reported on the session, in order, and the work each covers. The core enum has no
    * value for the evidence builder, and its order (RESOLVE before PLAN) is the reverse of the
    * pipeline's (the resolver needs the plan), so:
    *   - PLAN: before the planner model call (session RECEIVED)
    *   - RETRIEVE: after `recordPlan`; covers resolve, graph retrieval, semantic retrieval and the
    *     evidence builder (RESOLVE is never reported: after PLAN storage would refuse it)
    *   - SYNTHESIZE: before the synthesis model call (only when a model call is needed)
    *   - VERIFY: before claim verification (only after synthesis)
    * At most four stage writes per query.
    */
  val ReportedStages: Vector[QueryStage] =
    Vector(QueryStage.Plan, QueryStage.Retrieve, QueryStage.Synthesize, QueryStage.Verify)

  /** Failure codes of the pipeline itself (session failure codes and audit reasons). */
  val GraphUnavailable: String = "GRAPH_UNAVAILABLE"

  /** The only text a store or graph outage produces. Fixed; no store, breaker or exception text. */
  val GraphUnavailableText: String = "The collaboration graph is not available."
  val BuildFailed: String = "EVIDENCE_BUILD_FAILED"

  /** The session failure code written, best effort, when a store call fails after `begin`. */
  val StoreUnavailable: String = "STORE_UNAVAILABLE"
  val NoVersions: String = "NO_PROMPT_OR_MODEL_VERSION"
