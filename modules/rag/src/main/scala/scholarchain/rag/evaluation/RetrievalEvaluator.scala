package scholarchain.rag.evaluation

import scala.collection.mutable

import scholarchain.core.ids.{ContentHash, QueryId}
import scholarchain.core.model.{EvidenceItem, EvidenceType, QueryStage, StageAudit}
import scholarchain.rag.evidence.{
  EvidenceBuildResult,
  EvidenceBuilderAgent,
  OperationStatus,
  SemanticEvidence
}
import scholarchain.rag.graph.{DeterministicRetrieval, GraphPortProvider}
import scholarchain.rag.pipeline.{FrontEndResult, RetrievalFlow, RunContext, RuntimeLimits}
import scholarchain.rag.plan.{PlannedQuery, QueryPlannerAgent}
import scholarchain.rag.resolve.{NameOutcome, ResearcherResolverAgent}
import scholarchain.rag.semantic.{CallOutcome, SemanticContextAgent, SemanticReport, UpstreamCheck}
import scholarchain.storage.dynamodb.QuerySessions

/** RetrievalEvaluator: a pure, read-only view of what retrieval returns for a question, per tier,
  * for the retrieval experiment (graph-only, S3-Vectors-only, fused; Recall@K, Precision@K, MRR,
  * nDCG). It calls the SAME planner, resolver, [[DeterministicRetrieval]], [[SemanticContextAgent]]
  * and [[EvidenceBuilderAgent]] as [[scholarchain.rag.pipeline.QueryPipeline]], through the one
  * shared [[RetrievalFlow]]; FUSED is the bundle the pipeline's builder receives.
  *
  * What it does NOT do: no answer synthesis (no synthesis or verification model call), no session,
  * bundle, audit or answer write (no store write of any kind; the ports it holds are the read
  * ports), no health signal, no free-form query (a plan is the closed `query-plan-v2`; vector calls
  * come from the fixed index table). The planner LLM is called only for [[PlanSource.Planner]]; a
  * [[PlanSource.Scripted]] plan makes no model call (the question is still embedded for vector
  * tiers, which is the vector tier's own embedder call).
  *
  * Bounds: `k` (1 to `bounds.maxK`; a value outside is refused, never clamped), the plan's own
  * limits, the retrieval and semantic stage timeouts, and `bounds.deadlineMs` checked between
  * stages.
  *
  * One call plans and resolves ONCE, and runs the requested modes on that single plan and
  * resolution (so the modes of one call are comparable). The query ID is derived from the question
  * (`qi:v1:...`), so the same question has the same ID in every mode and every call; it is not a
  * stored session.
  */
final class RetrievalEvaluator(
    planner: QueryPlannerAgent,
    graph: GraphPortProvider,
    semantic: SemanticContextAgent,
    builder: EvidenceBuilderAgent,
    limits: RuntimeLimits,
    snapshot: String,
    val bounds: EvaluationBounds,
    nanoTime: () => Long = () => System.nanoTime()
):
  import RetrievalEvaluator.*

  private val retrieval = new DeterministicRetrieval(graph, limits, nanoTime)

  /** One mode, on a planner plan or a scripted plan. */
  def evaluate(
      question: String,
      mode: RetrievalMode,
      k: Int,
      plan: PlanSource = PlanSource.Planner
  ): Either[EvaluationFailure, RetrievalEvaluation] =
    evaluate(EvaluationRequest(question, Vector(mode), k, plan)).flatMap(_.headOption.toRight(
      EvaluationFailure.InvalidRequest("no mode was requested")
    ))

  /** The requested modes, in request order, on one plan and one resolution. */
  def evaluate(req: EvaluationRequest): Either[EvaluationFailure, Vector[RetrievalEvaluation]] =
    val start = nanoTime()
    def elapsedMs: Long = math.max(0L, (nanoTime() - start) / 1000000L)
    def within(stage: String): Either[EvaluationFailure, Unit] =
      Either.cond(elapsedMs <= bounds.deadlineMs, (), EvaluationFailure.TimedOut(stage))

    for
      _ <- validate(req)
      queryId <- queryIdOf(req.question)
      session <- graph.current().left.map(_ => EvaluationFailure.GraphUnavailable)
      run = session.context(snapshot)
      planned <- planOf(req, queryId, run)
      (planAudit, query, origin) = planned
      resolution = new ResearcherResolverAgent(session.port, limits, nanoTime).resolve(
        query.plan,
        run
      )
      _ <- Either.cond(!resolution.infrastructureFailure, (), EvaluationFailure.GraphUnavailable)
      _ <- within("retrieve")
      front = FrontEndResult.Planned(query, resolution, planAudit)
      out <- req.modes.foldLeft[Either[EvaluationFailure, Vector[RetrievalEvaluation]]](
        Right(Vector.empty)
      ) { (acc, mode) =>
        for
          done <- acc
          _ <- within(mode.wire)
          one <- runMode(mode, req.k, session, run, front, origin, queryId)
        yield done :+ one
      }
    yield out

  // ---------------------------------------------------------------- request and plan

  private def validate(req: EvaluationRequest): Either[EvaluationFailure, Unit] =
    def bad(m: String) = Left(EvaluationFailure.InvalidRequest(m))
    if req.question == null || req.question.trim.isEmpty then bad("the question is blank")
    else if req.question.length > limits.runtime.promptBudgetChars then
      bad(s"the question is longer than ${limits.runtime.promptBudgetChars} characters")
    else if req.modes == null || req.modes.isEmpty then bad("no mode was requested")
    else if req.modes.distinct.size != req.modes.size then bad("a mode is listed twice")
    else if req.k < 1 || req.k > bounds.maxK then bad(s"k must be from 1 to ${bounds.maxK}")
    else if req.plan == null then bad("the plan source is missing")
    else Right(())

  private def queryIdOf(question: String): Either[EvaluationFailure, String] =
    val hex = ContentHash.of(question).stripPrefix("sha256:").take(32)
    QueryId.forIncarnation("qs:v1:" + hex, 0L).left.map(_ =>
      EvaluationFailure.InvalidRequest("a query ID could not be derived")
    )

  private def planOf(
      req: EvaluationRequest,
      queryId: String,
      run: RunContext
  ): Either[EvaluationFailure, (StageAudit, PlannedQuery, PlanOrigin)] =
    req.plan match
      case PlanSource.Planner =>
        val result = planner.plan(queryId, req.question, run)
        result.outcome match
          case Left(f) => Left(EvaluationFailure.PlanFailed(f.code))
          case Right(p) => Right((result.audit, p, PlanOrigin.Planner))
      case PlanSource.Scripted(json) =>
        planner.planFromReply(json, queryId, req.question, run) match
          case Left(rejections) =>
            Left(EvaluationFailure.PlanRejected(rejections.map(_.code.wire).distinct))
          case Right(p) =>
            Right((
              StageAudit(QueryStage.Plan, 0L, 0, None, None, None, None, None, None),
              p,
              PlanOrigin.Scripted
            ))

  // ---------------------------------------------------------------- one mode

  private def runMode(
      mode: RetrievalMode,
      k: Int,
      session: scholarchain.rag.graph.GraphSession,
      run: RunContext,
      front: FrontEndResult.Planned,
      origin: PlanOrigin,
      queryId: String
  ): Either[EvaluationFailure, RetrievalEvaluation] =
    val scope = mode match
      case RetrievalMode.GraphOnly => RetrievalFlow.Scope.GraphOnly
      case RetrievalMode.VectorOnly => RetrievalFlow.Scope.VectorOnly
      case RetrievalMode.Fused => RetrievalFlow.Scope.Both
    RetrievalFlow.run(retrieval, semantic, builder, session, run, front, scope) match
      case RetrievalFlow.Outcome.GraphDown(_) => Left(EvaluationFailure.GraphUnavailable)
      case RetrievalFlow.Outcome.Done(_, semanticReport, built) =>
        built match
          case Left(_) => Left(EvaluationFailure.BuildFailed)
          case Right(build) =>
            Right(describe(mode, k, queryId, origin, run, front, build, semanticReport))

  private def describe(
      mode: RetrievalMode,
      k: Int,
      queryId: String,
      origin: PlanOrigin,
      run: RunContext,
      front: FrontEndResult.Planned,
      build: EvidenceBuildResult,
      sem: SemanticReport
  ): RetrievalEvaluation =
    val plan = front.planned.plan
    val resolved = front.resolution.outcomes.collect { case r: NameOutcome.Resolved =>
      r.researcherId
    }.distinct
    val subjects = resolved.toSet
    val bundle = build.bundle
    val graphItems =
      if mode == RetrievalMode.VectorOnly then Vector.empty else bundle.graphEvidence
    val semanticItems =
      if mode == RetrievalMode.GraphOnly then Vector.empty else bundle.semanticContext
    val sided: Vector[(EvidenceItem, RetrievalSide)] =
      graphItems.map(_ -> RetrievalSide.Graph) ++ semanticItems.map(_ -> RetrievalSide.Semantic)

    val evidence = sided.zipWithIndex.map { case ((item, side), i) =>
      RankedEvidence(
        i + 1,
        item.evidenceId,
        item.evidenceType.wire,
        item.attributes.get("evidenceKind"),
        side,
        if item.evidenceType == EvidenceType.IdentityMatch then EvidenceRole.Identity
        else EvidenceRole.Result,
        item.score,
        item.attributes.get(SemanticEvidence.ScoreKindAttribute)
      )
    }
    val rows = sided.flatMap { (item, side) =>
      if item.evidenceType == EvidenceType.IdentityMatch then Vector.empty
      else rowsOf(item, side, subjects)
    }
    def listOf(kind: RankedIdKind): RankedList = ranked(kind, rows.filter(_.kind == kind), k)

    RetrievalEvaluation(
      mode = mode,
      k = k,
      queryId = queryId,
      planOrigin = origin,
      planHash = QuerySessions.planHash(plan),
      operations = build.operations.map(o => OperationNote(o.operation.wire, statusOf(o.status))),
      graphRunId = run.runId,
      vectorRunId = Option.when(mode != RetrievalMode.GraphOnly)(sem.vectorRunId).flatten,
      snapshot = run.snapshot,
      resolvedResearcherIds = resolved,
      abstentionReason = front.abstentionReason,
      evidence = evidence.take(k),
      evidenceTotal = evidence.size,
      researchers = listOf(RankedIdKind.ResearcherId),
      works = listOf(RankedIdKind.WorkId),
      summaries = listOf(RankedIdKind.SummaryId),
      metricVersions =
        if mode == RetrievalMode.VectorOnly then Vector.empty else build.metricVersions,
      semantic = noteOf(sem, build)
    )

  private def statusOf(s: OperationStatus): String = s match
    case OperationStatus.Evidenced => "EVIDENCED"
    case OperationStatus.ContextOnly => "CONTEXT_ONLY"
    case _: OperationStatus.NotReady => "NOT_READY"
    case _: OperationStatus.NotSupported => "NOT_SUPPORTED"
    case _: OperationStatus.EvidenceOverBudget => "EVIDENCE_OVER_BUDGET"
    case _: OperationStatus.EvidenceRefused => "EVIDENCE_REFUSED"
    case _: OperationStatus.NoGraphRetrieval => "NO_GRAPH_RETRIEVAL"
    case _: OperationStatus.NoEvidence => "NO_EVIDENCE"

  private def noteOf(sem: SemanticReport, build: EvidenceBuildResult): SemanticNote =
    SemanticNote(
      upstream = sem.upstream match
        case _: UpstreamCheck.SameRun => "SAME_RUN"
        case _: UpstreamCheck.SameSnapshot => "SAME_SNAPSHOT"
        case _: UpstreamCheck.Mismatch => "MISMATCH"
        case _: UpstreamCheck.MixedVectorRuns => "MIXED_VECTOR_RUNS"
        case _: UpstreamCheck.NotComparable => "NOT_COMPARABLE",
      servedCalls = sem.calls.count(_.isInstanceOf[CallOutcome.Served]),
      failedCalls = sem.calls.count(_.isInstanceOf[CallOutcome.Failed]),
      skippedCalls = sem.calls.count(_.isInstanceOf[CallOutcome.Skipped]),
      withheldItems = sem.withheld.size,
      droppedItems = build.dropped.size,
      modelMismatch = sem.modelMismatch.isDefined
    )
end RetrievalEvaluator

object RetrievalEvaluator:

  /** One identifier occurrence in one evidence item. */
  private final case class Row(
      id: String,
      kind: RankedIdKind,
      side: RetrievalSide,
      score: Option[Double],
      scoreKind: Option[String],
      evidenceId: String
  )

  private val MultiValueSeparator = ","

  private def listAttr(item: EvidenceItem, name: String): Vector[String] =
    item.attributes.get(name).toVector.flatMap(_.split(MultiValueSeparator).toVector)
      .map(_.trim).filter(_.nonEmpty)

  /** The identifiers one evidence item contributes, in the item's own order. The documents' kinds
    * are the fixed ones of the vector side (`researcher-profile`, `paper`).
    */
  private def rowsOf(
      item: EvidenceItem,
      side: RetrievalSide,
      subjects: Set[String]
  ): Vector[Row] =
    def row(id: String, kind: RankedIdKind, score: Option[Double], scoreKind: Option[String]) =
      Row(id, kind, side, score, scoreKind, item.evidenceId)
    side match
      case RetrievalSide.Graph =>
        item.subjectIds.filterNot(subjects.contains).map(
          row(_, RankedIdKind.ResearcherId, None, None)
        ) ++ (listAttr(item, "representativeWorkIds") ++ listAttr(item, "maximumTeamWorkIds"))
          .map(row(_, RankedIdKind.WorkId, None, None))
      case RetrievalSide.Semantic =>
        val scoreKind = item.attributes.get(SemanticEvidence.ScoreKindAttribute)
        val summary = item.chunkId.toVector.map(
          row(_, RankedIdKind.SummaryId, item.score, scoreKind)
        )
        val entity = item.attributes.get("entityId").toVector.filterNot(subjects.contains)
        val byType = item.attributes.get("documentType") match
          case Some("researcher-profile") =>
            entity.map(row(_, RankedIdKind.ResearcherId, item.score, scoreKind))
          case Some("paper") =>
            entity.map(row(_, RankedIdKind.WorkId, item.score, scoreKind))
          case _ => Vector.empty
        summary ++ byType

  /** First occurrence wins (rank, side, score); the evidence IDs of every occurrence are kept. The
    * list is cut at `k`; `total` counts the distinct identifiers before the cut.
    */
  private def ranked(kind: RankedIdKind, rows: Vector[Row], k: Int): RankedList =
    val order = mutable.LinkedHashMap.empty[String, Row]
    val evidence = mutable.Map.empty[String, Vector[String]]
    rows.foreach { r =>
      if !order.contains(r.id) then order(r.id) = r
      val seen = evidence.getOrElse(r.id, Vector.empty)
      if !seen.contains(r.evidenceId) then evidence(r.id) = seen :+ r.evidenceId
    }
    val all = order.values.toVector.zipWithIndex.map { (r, i) =>
      RankedId(i + 1, r.id, kind, r.side, r.score, r.scoreKind, evidence(r.id))
    }
    RankedList(kind, all.take(k), all.size)
end RetrievalEvaluator
