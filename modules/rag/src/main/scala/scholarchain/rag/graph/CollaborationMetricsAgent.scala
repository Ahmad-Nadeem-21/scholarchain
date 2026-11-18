package scholarchain.rag.graph

import scholarchain.core.model.{
  CollaborationMetric,
  EvidenceItem,
  QueryOperation,
  QueryPlan,
  YearWindow
}
import scholarchain.rag.resolve.OperationReadiness
import scholarchain.storage.neptune.read.{RankByMetricQuery, WindowMetricsView}

/** CollaborationMetricsAgent: exact stored collaboration measures, read through `GraphReadPort`
  * only (no model, no new query text).
  *
  * Operations:
  *   - RESEARCHER_RANKING and BRIDGE_RANKING: one `rankByMetric` call with the target's metric (a
  *     bridge ranking without a metric uses BRIDGE) and the target's result limit (the plan's graph
  *     limit when the target gives none). One METRIC evidence item holds the rows.
  *   - MAXIMUM_TEAM_SIZE: M with the maximum-team work IDs, the work count at M and the oversize
  *     work count, per resolved researcher, in the plan's window.
  *   - TEMPORAL_COMPARISON: the collaboration, component, community and structure groups for each
  *     plan window side by side, one cell per researcher and window. Differences between
  *     consecutive windows are shown only as [[DerivedDifference]] values (both evidence IDs).
  *
  * A plan without a window never gets a default one ([[ResearcherOutcome.WindowNotGiven]],
  * [[RankingOutcome.WindowNotGiven]]). A window the run does not serve is a typed outcome, and an
  * empty row for a served window is P = 0 stated as evidence. Optional measures the run did not
  * produce are "not computed" in the evidence, never 0.
  */
final class CollaborationMetricsAgent:
  import CollaborationMetricsAgent.*

  def retrieve(
      plan: QueryPlan,
      ready: OperationReadiness.Ready,
      ctx: RetrievalContext
  ): OperationResult = ready.operation match
    case QueryOperation.ResearcherRanking | QueryOperation.BridgeRanking =>
      ranking(plan, ready.operation, ctx)
    case QueryOperation.MaximumTeamSize =>
      researcherMetrics(
        ready.operation,
        ready.researcherIds,
        plan.windows.headOption.toVector,
        Vector(MeasureGroup.MaximumTeam),
        ctx
      )
    case QueryOperation.TemporalComparison =>
      researcherMetrics(
        ready.operation,
        ready.researcherIds,
        plan.windows,
        TemporalGroups,
        ctx
      )
    case other =>
      OperationResult.NotHandled(other, "not a collaboration-metrics operation")

  private def ranking(plan: QueryPlan, op: QueryOperation, ctx: RetrievalContext): RankingResult =
    val target = plan.targets.find(_.operation == op)
    val metric = target.flatMap(_.rankingMetric).orElse(
      Option.when(op == QueryOperation.BridgeRanking)(CollaborationMetric.Bridge)
    )
    def done(o: RankingOutcome, ev: Vector[EvidenceItem] = Vector.empty) = RankingResult(op, o, ev)
    (metric, plan.windows.headOption) match
      case (None, _) => done(RankingOutcome.NoMetric("the plan names no ranking metric"))
      case (_, None) => done(RankingOutcome.WindowNotGiven)
      case (Some(m), Some(w)) =>
        val limit = target.flatMap(_.resultLimit).getOrElse(plan.limits.graphLimit)
        if ctx.budget.remaining < 1 then done(RankingOutcome.BudgetExhausted)
        else
          ctx.call(_.rankByMetric(RankByMetricQuery(m, w, limit, ctx.callTimeoutMs))) match
            case Left(RetrievalError.WindowNotServed(_, served)) =>
              done(RankingOutcome.NotServed(w, served))
            case Left(e) => done(RankingOutcome.Failed(e))
            case Right(r) if r.metric != m || r.window != w || r.rows.size > limit =>
              done(
                RankingOutcome.Failed(
                  RetrievalError.Invalid("the ranking does not answer the request")
                )
              )
            case Right(r) =>
              val item = GraphEvidence.ranking(
                ctx.run,
                m.wire,
                m.symbol,
                w,
                limit,
                r.rows,
                r.truncated
              )
              ctx.budget.take(1)
              done(
                RankingOutcome.Ranked(m, w, limit, r.rows, r.truncated, item.evidenceId),
                Vector(item)
              )

  /** The stored measures of researchers a ranking returned (their IDs come from its rows), one
    * MAXIMUM_TEAM_SIZE result: one cell per researcher in `window`, evidence from the store only.
    */
  def forRanked(
      ids: Vector[String],
      window: Option[YearWindow],
      groups: Vector[MeasureGroup],
      ctx: RetrievalContext
  ): ResearcherMetricsResult =
    researcherMetrics(QueryOperation.MaximumTeamSize, ids, window.toVector, groups, ctx)

  private def researcherMetrics(
      op: QueryOperation,
      ids: Vector[String],
      windows: Vector[YearWindow],
      groups: Vector[MeasureGroup],
      ctx: RetrievalContext
  ): ResearcherMetricsResult =
    val read = ids.map(id => ResearcherReads.outcome(ctx, id, windows, groups))
    val notes =
      if ids.isEmpty then
        Vector("the operation names no researcher: no researcher-level measure was read")
      else Vector.empty
    ResearcherMetricsResult(
      op,
      groups,
      windows,
      read.map(_._1),
      if op == QueryOperation.TemporalComparison then differences(read.map(_._1)) else Vector.empty,
      notes,
      read.flatMap(_._2)
    )
end CollaborationMetricsAgent

object CollaborationMetricsAgent:
  /** The groups a temporal comparison reads for each window. */
  val TemporalGroups: Vector[MeasureGroup] = Vector(
    MeasureGroup.Collaboration,
    MeasureGroup.Component,
    MeasureGroup.Community,
    MeasureGroup.Structure
  )

  private val Differenced: Vector[(String, WindowMetricsView => Double)] = Vector(
    "publicationCount" -> (_.publicationCount.toDouble),
    "distinctCoauthorCount" -> (_.distinctCoauthorCount.toDouble),
    "totalCoauthorOccurrences" -> (_.totalCoauthorOccurrences.toDouble),
    "averageCoauthorsPerPaper" -> (_.averageCoauthorsPerPaper),
    "maximumCoauthorsOnOnePaper" -> (_.maximumCoauthorsOnOnePaper.toDouble),
    "weightedDegree" -> (_.weightedDegree)
  )

  /** The difference of each collaboration measure between consecutive plan windows of a researcher,
    * for the pairs where both windows were measured. A window with no metrics row (P = 0) takes
    * part for `publicationCount` only. Derived arithmetic, labelled as such.
    */
  private[graph] def differences(researchers: Vector[ResearcherOutcome])
      : Vector[DerivedDifference] =
    researchers.collect { case f: ResearcherOutcome.Found => f }.flatMap { f =>
      f.cells.zip(f.cells.drop(1)).flatMap { (from, to) =>
        (from, to) match
          case (a: WindowCell.Measured, b: WindowCell.Measured) =>
            Differenced.flatMap { (name, get) =>
              for
                ea <- a.evidenceIds.get(MeasureGroup.Collaboration)
                eb <- b.evidenceIds.get(MeasureGroup.Collaboration)
              yield diff(
                f.researcherId,
                name,
                a.window,
                b.window,
                get(a.metrics),
                get(b.metrics),
                ea,
                eb
              )
            } ++ structureDifferences(f.researcherId, a, b)
          case (a: WindowCell.NoPublications, b: WindowCell.Measured) =>
            b.evidenceIds.get(MeasureGroup.Collaboration).toVector.map(eb =>
              diff(
                f.researcherId,
                "publicationCount",
                a.window,
                b.window,
                0.0,
                b.metrics.publicationCount.toDouble,
                a.evidenceId,
                eb
              )
            )
          case (a: WindowCell.Measured, b: WindowCell.NoPublications) =>
            a.evidenceIds.get(MeasureGroup.Collaboration).toVector.map(ea =>
              diff(
                f.researcherId,
                "publicationCount",
                a.window,
                b.window,
                a.metrics.publicationCount.toDouble,
                0.0,
                ea,
                b.evidenceId
              )
            )
          case _ => Vector.empty
      }
    }

  /** The bridge score and the coreness are stored per researcher and window (Structure group). Each
    * is differenced only when both windows hold a stored value (a NULL one is "not computed", never
    * 0) and both Structure evidence items were read. The verifier recomputes the same difference
    * from the two cited items; the model never computes it.
    */
  private def structureDifferences(
      id: String,
      a: WindowCell.Measured,
      b: WindowCell.Measured
  ): Vector[DerivedDifference] =
    (for
      ea <- a.evidenceIds.get(MeasureGroup.Structure)
      eb <- b.evidenceIds.get(MeasureGroup.Structure)
    yield
      val bridge =
        for
          x <- a.metrics.bridgeScore
          y <- b.metrics.bridgeScore
        yield diff(id, "bridgeScore", a.window, b.window, x, y, ea, eb)
      val core =
        for
          x <- a.metrics.coreness
          y <- b.metrics.coreness
        yield diff(id, "coreness", a.window, b.window, x.toDouble, y.toDouble, ea, eb)
      bridge.toVector ++ core.toVector
    ).getOrElse(Vector.empty)

  private def diff(
      id: String,
      measure: String,
      fromW: YearWindow,
      toW: YearWindow,
      from: Double,
      to: Double,
      fromEv: String,
      toEv: String
  ): DerivedDifference =
    DerivedDifference(id, measure, fromW, toW, from, to, to - from, fromEv, toEv)
end CollaborationMetricsAgent
