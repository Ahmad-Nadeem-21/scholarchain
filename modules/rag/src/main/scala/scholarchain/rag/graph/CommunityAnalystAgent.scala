package scholarchain.rag.graph

import scholarchain.core.model.{QueryOperation, QueryPlan}
import scholarchain.rag.resolve.OperationReadiness

/** CommunityAnalystAgent: per-researcher community and component facts, read through
  * `GraphReadPort.researcher` only (no model, no new query text). Scope is per researcher (D-02
  * Q3): community membership lists are not retrieved, and every result says so.
  *
  * Evidence typing:
  *   - the COMMUNITY item holds community facts only: community ID and size, cross-community degree
  *     and weight, count of other communities connected;
  *   - bridge score with its method, and coreness, are METRIC items (the structure group), so a
  *     COMMUNITY item can never be mistaken for support of a bridge or k-core claim;
  *   - direct degree C and weighted degree W are METRIC items (the collaboration group).
  *
  * High direct degree versus high structural bridge importance: for each pair of compared
  * researchers the result states, from the four stored values, whether the order by C and the order
  * by bridge score agree ([[DegreeBridgeContrast]]). There is no threshold and no blended score;
  * "high" is only ever relative to the other researcher, and every value is cited. A single
  * researcher gets both values and no verdict, because "high" needs a reference.
  */
final class CommunityAnalystAgent:
  import CommunityAnalystAgent.*

  def retrieve(
      plan: QueryPlan,
      ready: OperationReadiness.Ready,
      ctx: RetrievalContext
  ): OperationResult = ready.operation match
    case QueryOperation.ComponentLookup =>
      val window = plan.windows.headOption
      val read = ready.researcherIds.map(id =>
        ResearcherReads.outcome(ctx, id, window.toVector, Vector(MeasureGroup.Component))
      )
      CommunityResult(
        ready.operation,
        Vector(MeasureGroup.Component),
        window,
        read.map(_._1),
        Vector.empty,
        Vector.empty,
        Vector.empty,
        read.flatMap(_._2)
      )
    case QueryOperation.CommunityComparison =>
      val window = plan.windows.headOption
      val read = ready.researcherIds.map(id =>
        ResearcherReads.outcome(ctx, id, window.toVector, ComparisonGroups)
      )
      val outcomes = read.map(_._1)
      val pairs =
        for
          i <- outcomes.indices.toVector
          j <- (i + 1) until outcomes.size
        yield compare(outcomes(i), outcomes(j))
      CommunityResult(
        ready.operation,
        ComparisonGroups,
        window,
        outcomes,
        pairs,
        Vector(CommunityResult.MembershipListsOutOfScope),
        Vector.empty,
        read.flatMap(_._2)
      )
    case other => OperationResult.NotHandled(other, "not a community operation")
end CommunityAnalystAgent

object CommunityAnalystAgent:
  val ComparisonGroups: Vector[MeasureGroup] =
    Vector(MeasureGroup.Collaboration, MeasureGroup.Community, MeasureGroup.Structure)

  private def measured(o: ResearcherOutcome): Option[WindowCell.Measured] = o match
    case ResearcherOutcome.Found(_, _, _, cells) =>
      cells.collectFirst { case m: WindowCell.Measured => m }
    case _ => None

  private def unavailable(o: ResearcherOutcome): String =
    s"no stored metrics for ${o.researcherId} in the window (not found, not served, no publications, or a failed read)"

  private[graph] def compare(a: ResearcherOutcome, b: ResearcherOutcome): PairComparison =
    (measured(a), measured(b)) match
      case (Some(x), Some(y)) =>
        PairComparison(
          a.researcherId,
          b.researcherId,
          community(a.researcherId, x, b.researcherId, y),
          contrast(a.researcherId, x, b.researcherId, y)
        )
      case _ =>
        val why = Vector(a, b).filter(o => measured(o).isEmpty).map(unavailable).mkString("; ")
        PairComparison(
          a.researcherId,
          b.researcherId,
          CommunityRelation.NotComputed(why),
          DegreeBridgeContrast.NotComparable(a.researcherId, b.researcherId, why)
        )

  private def community(
      aId: String,
      a: WindowCell.Measured,
      bId: String,
      b: WindowCell.Measured
  ): CommunityRelation =
    (a.metrics.communityId, b.metrics.communityId) match
      case (Some(x), Some(y)) =>
        val ev = Vector(a, b).flatMap(_.evidenceIds.get(MeasureGroup.Community))
        if x == y then CommunityRelation.Same(x, ev) else CommunityRelation.Different(x, y, ev)
      case _ =>
        val missing = Vector(aId -> a, bId -> b).collect {
          case (id, m) if m.metrics.communityId.isEmpty => id
        }
        CommunityRelation.NotComputed(
          s"the community assignment is not computed for ${missing.mkString(", ")}"
        )

  private def side(id: String, m: WindowCell.Measured, score: Double, method: String) =
    DegreeBridgeSide(
      id,
      m.metrics.distinctCoauthorCount,
      m.metrics.weightedDegree,
      score,
      method,
      m.evidenceIds(MeasureGroup.Collaboration),
      m.evidenceIds(MeasureGroup.Structure)
    )

  private def contrast(
      aId: String,
      a: WindowCell.Measured,
      bId: String,
      b: WindowCell.Measured
  ): DegreeBridgeContrast =
    (
      a.metrics.bridgeScore,
      a.metrics.bridgeMethod,
      b.metrics.bridgeScore,
      b.metrics.bridgeMethod
    ) match
      case (Some(sa), Some(ma), Some(sb), Some(mb)) if ma == mb =>
        val x = side(aId, a, sa, ma)
        val y = side(bId, b, sb, mb)
        val byDegree = java.lang.Long.compare(x.directDegreeC, y.directDegreeC)
        val byBridge = java.lang.Double.compare(x.bridgeScore, y.bridgeScore)
        if byDegree == 0 || byBridge == 0 then
          DegreeBridgeContrast.Tied(
            x,
            y,
            Vector("directDegreeC").filter(_ => byDegree == 0) ++
              Vector("bridgeScore").filter(_ => byBridge == 0)
          )
        else if byDegree > 0 && byBridge < 0 then DegreeBridgeContrast.Divergent(x, y, aId, bId)
        else if byDegree < 0 && byBridge > 0 then DegreeBridgeContrast.Divergent(x, y, bId, aId)
        else DegreeBridgeContrast.Aligned(x, y, if byDegree > 0 then aId else bId)
      case (Some(_), Some(ma), Some(_), Some(mb)) =>
        DegreeBridgeContrast.NotComparable(
          aId,
          bId,
          s"the bridge methods differ ($ma and $mb); the scores are not comparable"
        )
      case _ =>
        val missing = Vector(aId -> a, bId -> b).collect {
          case (id, m) if m.metrics.bridgeScore.isEmpty || m.metrics.bridgeMethod.isEmpty => id
        }
        DegreeBridgeContrast.NotComparable(
          aId,
          bId,
          s"the bridge score is not computed for ${missing.mkString(", ")}"
        )
end CommunityAnalystAgent
