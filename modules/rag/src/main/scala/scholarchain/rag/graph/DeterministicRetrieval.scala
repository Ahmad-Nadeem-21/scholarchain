package scholarchain.rag.graph

import scholarchain.core.model.{EvidenceItem, QueryOperation, QueryPlan, StageAudit, YearWindow}
import scholarchain.rag.pipeline.{FrontEndResult, RunContext, RuntimeLimits}
import scholarchain.rag.resolve.OperationReadiness

/** What the deterministic retrieval stage returned for one query.
  *
  * @param runId
  *   the graph run every item of `evidence` comes from (one port, one run)
  * @param results
  *   one result per Ready operation, in plan order
  * @param evidence
  *   the graph evidence of all results, distinct by evidence ID, in result order
  * @param stats
  *   read-port calls, wall-clock time and store retries of the stage
  * @param windowExpansion
  *   set when the plan gave no window and the served windows were used (Q-W1)
  */
final case class RetrievalReport(
    runId: String,
    results: Vector[OperationResult],
    evidence: Vector[EvidenceItem],
    stats: RetrievalStats,
    windowExpansion: Option[WindowExpansion] = None
):
  /** The `StageAudit(Retrieve)` record. */
  def audit: StageAudit = stats.audit

  /** True when any read of any operation failed because the store or graph failed (see
    * [[RetrievalError.infrastructure]]). The pipeline then ends the query FAILED with
    * `GRAPH_UNAVAILABLE` instead of storing a partial answer or an abstention.
    */
  def infrastructureFailure: Boolean = results.exists(RetrievalReport.failed)

object RetrievalReport:
  private def bad(e: RetrievalError): Boolean = e.infrastructure

  private def badOutcome(o: ResearcherOutcome): Boolean = o match
    case f: ResearcherOutcome.Found =>
      f.cells.exists {
        case c: WindowCell.Failed => bad(c.error)
        case _ => false
      }
    case _ => false

  private[graph] def failed(r: OperationResult): Boolean = r match
    case k: RankingResult =>
      k.outcome match
        case RankingOutcome.Failed(e) => bad(e)
        case _ => false
    case s: ShortestPathResult =>
      s.outcome match
        case PathOutcome.Failed(e, _) => bad(e)
        case _ => false
    case d: DirectCoauthorsResult =>
      d.researchers.exists(_.outcome match
        case DirectOutcome.Failed(e) => bad(e)
        case _ => false)
    case m: ResearcherMetricsResult => m.researchers.exists(badOutcome)
    case c: CommunityResult => c.researchers.exists(badOutcome)
    case p: PerWindowResult => p.perWindow.exists(x => failed(x._2))
    case _ => false

/** The RETRIEVE stage: runs the deterministic agents for the Ready operations of a planned query.
  * It takes one [[GraphSession]] from the provider and uses it for everything, so a refresh of the
  * provider during the query cannot mix two runs; a resolver result from another run than the
  * session serves is refused.
  *
  * Dispatch: ranking, maximum team size and temporal comparison go to
  * [[CollaborationMetricsAgent]]; direct coauthors and shortest path to [[PathFinderAgent]];
  * component lookup and community comparison to [[CommunityAnalystAgent]]. Topic filter and
  * semantic explanation are semantic operations (step 9c): they get a `NotHandled` result here.
  *
  * No window (decision D-03 item 6, Q-W1). When the plan has no window and a Ready operation needs
  * one, the run's served windows are used instead (the pointer's window set, sorted by start then
  * end year), at most `runtime.no_window_max_windows` of them; the others are listed as not covered
  * ([[WindowExpansion]]). The plan contract allows one window except for TEMPORAL_COMPARISON, so
  * the expansion lives here and not in the plan: a TEMPORAL_COMPARISON reads the windows as its
  * window list, every other operation is read once per window and returned as a
  * [[PerWindowResult]]. A window is read only while the evidence bound
  * (`runtime.max_graph_evidence_items`) has room: windows that no longer fit are not read and, with
  * windows whose evidence is cut by the bound, are listed in `budgetLimited` (cover fewer windows
  * and say so; the operation is not abstained as a whole). A window the user NAMED but the run does
  * not serve is unchanged: a typed `NotServed` outcome.
  */
final class DeterministicRetrieval(
    provider: GraphPortProvider,
    limits: RuntimeLimits,
    nanoTime: () => Long = () => System.nanoTime()
):
  import DeterministicRetrieval.*

  private val metrics = new CollaborationMetricsAgent
  private val paths = new PathFinderAgent
  private val communities = new CommunityAnalystAgent

  /** Runs the stage for a planned query. `snapshot` is the snapshot label of the run's inputs. */
  def run(
      planned: FrontEndResult.Planned,
      snapshot: String
  ): Either[RetrievalError, RetrievalReport] =
    provider.current().left.map(RetrievalError.from).flatMap { session =>
      val run = session.context(snapshot)
      planned.resolution.evidence.map(_.provenance.runId).find(_ != session.runId) match
        case Some(other) => Left(RetrievalError.RunMismatch(other, session.runId))
        case None =>
          execute(
            session,
            run,
            planned.planned.plan,
            planned.resolution.ready,
            planned.resolution.evidence.size
          )
    }

  /** The stage on an explicit session (the caller already holds it). `reservedEvidence` is the
    * number of graph evidence items already in the bundle (the identity items), which count against
    * `runtime.max_graph_evidence_items`.
    */
  def execute(
      session: GraphSession,
      run: RunContext,
      plan: QueryPlan,
      ready: Vector[OperationReadiness.Ready],
      reservedEvidence: Int
  ): Either[RetrievalError, RetrievalReport] =
    val budget = new EvidenceBudget(limits.runtime.maxGraphEvidenceItems - reservedEvidence)
    RetrievalContext.open(session, run, limits, budget, nanoTime).map { ctx =>
      val needing = ready.map(_.operation).filter(WindowOperations.contains)
      val expansion: Option[WindowExpansion] =
        if plan.windows.isEmpty && needing.nonEmpty then
          Some(WindowExpansion.of(
            session.servedWindows,
            limits.runtime.noWindowMaxWindows,
            needing
          ))
        else None
      // A MAXIMUM_TEAM_SIZE with no name next to a ranking asks for the team sizes of the RANKED
      // researchers (the spec's representative query). Their IDs exist only after the ranking, so
      // those operations run second, over the ranking's stored rows (never over a guess).
      def rankedFollowUp(r: OperationReadiness.Ready): Boolean =
        r.operation == QueryOperation.MaximumTeamSize && r.researcherIds.isEmpty &&
          ready.exists(x => RankingOperations.contains(x.operation))
      def run1(
          r: OperationReadiness.Ready,
          done: Vector[OperationResult]
      ): OperationResult =
        expansion.filter(_ => WindowOperations.contains(r.operation)) match
          case Some(x) if r.operation == QueryOperation.TemporalComparison =>
            metrics.retrieve(plan.copy(windows = x.windows), r, ctx)
          case Some(x) =>
            val skipped = Vector.newBuilder[YearWindow]
            val cells = Vector.newBuilder[(YearWindow, OperationResult)]
            x.windows.foreach { w =>
              if ctx.budget.remaining < 1 then skipped += w
              else
                val one = plan.copy(windows = Vector(w))
                cells += (w ->
                  (if rankedFollowUp(r) then
                     follow(
                       one,
                       Some(w),
                       done.collect { case p: PerWindowResult =>
                         p.perWindow.collect { case (pw, res) if pw == w => res }
                       }.flatten,
                       ctx
                     )
                   else dispatch(one, r, ctx)))
            }
            PerWindowResult(r.operation, cells.result(), skipped.result())
          case None =>
            if rankedFollowUp(r) then follow(plan, plan.windows.headOption, done, ctx)
            else dispatch(plan, r, ctx)
      val first = ready.filterNot(rankedFollowUp).map(r => r -> run1(r, Vector.empty))
      val second =
        ready.filter(rankedFollowUp).map(r => r -> run1(r, first.map(_._2)))
      val byOperation = (first ++ second).toMap
      val results = ready.map(byOperation)
      val evidence = results.flatMap(_.evidence).foldLeft(Vector.empty[EvidenceItem]) { (acc, e) =>
        if acc.exists(_.evidenceId == e.evidenceId) then acc else acc :+ e
      }
      val expanded = expansion.map(x => x.copy(budgetLimited = budgetLimitedWindows(results, x)))
      RetrievalReport(session.runId, results, evidence, ctx.stats, expanded)
    }

  /** The follow-up read of a name-less MAXIMUM_TEAM_SIZE: the maximum-team group (and the structure
    * group, the bridge score, when the plan ranks bridges) of the researchers the ranking in the
    * same window returned. The IDs are the stored rows of the RESEARCHER_RANKING (the
    * BRIDGE_RANKING when it is the only ranking).
    */
  private def follow(
      plan: QueryPlan,
      window: Option[YearWindow],
      done: Vector[OperationResult],
      ctx: RetrievalContext
  ): OperationResult =
    def rowsOf(op: QueryOperation): Vector[String] =
      done.collect { case k: RankingResult if k.operation == op => k }.flatMap(k =>
        k.outcome match
          case o: RankingOutcome.Ranked if window.forall(_ == o.window) =>
            o.rows.map(_.researcherId)
          case _ => Vector.empty
      ).distinct
    val ranked = Some(rowsOf(QueryOperation.ResearcherRanking)).filter(_.nonEmpty)
      .getOrElse(rowsOf(QueryOperation.BridgeRanking))
    val groups =
      Vector(MeasureGroup.MaximumTeam) ++
        Option.when(plan.operations.contains(QueryOperation.BridgeRanking))(MeasureGroup.Structure)
    metrics.forRanked(ranked, window, groups, ctx)

  private def dispatch(
      plan: QueryPlan,
      r: OperationReadiness.Ready,
      ctx: RetrievalContext
  ): OperationResult =
    r.operation match
      case QueryOperation.ResearcherRanking | QueryOperation.BridgeRanking |
          QueryOperation.MaximumTeamSize | QueryOperation.TemporalComparison =>
        metrics.retrieve(plan, r, ctx)
      case QueryOperation.DirectCoauthors | QueryOperation.ShortestPath =>
        paths.retrieve(plan, r, ctx)
      case QueryOperation.ComponentLookup | QueryOperation.CommunityComparison =>
        communities.retrieve(plan, r, ctx)
      case other =>
        OperationResult.NotHandled(other, "handled by the semantic stage, not the graph agents")

  /** Keys of the used windows whose evidence is cut or was not read because of the evidence bound,
    * in window order.
    */
  private def budgetLimitedWindows(
      results: Vector[OperationResult],
      x: WindowExpansion
  ): Vector[String] =
    val limited: Set[String] = results.flatMap {
      case p: PerWindowResult =>
        p.skipped.map(w => w.key) ++ p.perWindow.collect { case (w, res) if cut(res) => w.key }
      case m: ResearcherMetricsResult if m.operation == QueryOperation.TemporalComparison =>
        m.researchers.collect { case f: ResearcherOutcome.Found => f }.flatMap(f =>
          f.cells.collect { case c: WindowCell.BudgetExhausted => c.window.key }
        )
      case _ => Vector.empty[String]
    }.toSet
    x.windows.map(w => w.key).filter(limited.contains)

  /** True when the evidence bound cut the result. */
  private def cut(r: OperationResult): Boolean = r match
    case k: RankingResult => k.outcome == RankingOutcome.BudgetExhausted
    case s: ShortestPathResult => s.outcome == PathOutcome.BudgetExhausted
    case d: DirectCoauthorsResult =>
      d.researchers.exists(_.outcome match
        case DirectOutcome.BudgetExhausted => true
        case l: DirectOutcome.Listed => l.evidenceCapped
        case _ => false)
    case m: ResearcherMetricsResult => m.researchers.exists(hasExhaustedCell)
    case c: CommunityResult => c.researchers.exists(hasExhaustedCell)
    case _ => false

  private def hasExhaustedCell(o: ResearcherOutcome): Boolean = o match
    case f: ResearcherOutcome.Found => f.cells.exists(_.isInstanceOf[WindowCell.BudgetExhausted])
    case _ => false
end DeterministicRetrieval

object DeterministicRetrieval:
  /** The ranking operations whose rows name the researchers a follow-up read is about. */
  val RankingOperations: Set[QueryOperation] =
    Set(QueryOperation.ResearcherRanking, QueryOperation.BridgeRanking)

  /** The operations that need a time window. */
  val WindowOperations: Set[QueryOperation] = Set(
    QueryOperation.ResearcherRanking,
    QueryOperation.BridgeRanking,
    QueryOperation.MaximumTeamSize,
    QueryOperation.TemporalComparison,
    QueryOperation.DirectCoauthors,
    QueryOperation.ShortestPath,
    QueryOperation.ComponentLookup,
    QueryOperation.CommunityComparison
  )
