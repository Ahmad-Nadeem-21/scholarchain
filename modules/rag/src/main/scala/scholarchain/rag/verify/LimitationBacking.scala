package scholarchain.rag.verify

import scholarchain.core.model.EvidenceBundle
import scholarchain.rag.evidence.{EvidenceBuildResult, OperationStatus}
import scholarchain.rag.graph.{
  CommunityResult,
  DirectCoauthorsResult,
  DirectOutcome,
  OperationResult,
  PathOutcome,
  PerWindowResult,
  RankingOutcome,
  RankingResult,
  ResearcherMetricsResult,
  ResearcherOutcome,
  RetrievalReport,
  ShortestPathResult,
  WindowCell
}

/** What the run recorded about its own coverage, for the checks of LIMITATION codes (review m4: no
  * code is accepted automatically). It is built by code from the evidence build and the
  * deterministic retrieval report, never from model text. The bundle's own items are read by
  * [[LimitationBacking.bundleIncomplete]] as well, so a bundle that records a cut backs
  * EVIDENCE_INCOMPLETE even when no build is supplied.
  *
  * @param windowNotServed
  *   a retrieval outcome said the run does not serve a window that was asked about
  * @param incomplete
  *   the build or the retrieval recorded a cut or an incompleteness: semantic items dropped or
  *   withheld, windows limited by the evidence bound or beyond the cap, an operation over the
  *   evidence budget, a truncated or budget-limited result
  * @param planWindows
  *   the window keys the plan asked about; one that no graph evidence item is about is a window the
  *   evidence does not cover
  */
final case class LimitationBacking(
    windowNotServed: Boolean = false,
    incomplete: Boolean = false,
    planWindows: Vector[String] = Vector.empty
)

object LimitationBacking:
  /** Nothing recorded beyond the bundle itself. */
  val Empty: LimitationBacking = LimitationBacking()

  /** The backing a run's build and retrieval report give. */
  def of(
      build: EvidenceBuildResult,
      report: Option[RetrievalReport],
      planWindows: Vector[String]
  ): LimitationBacking =
    val results = report.fold(Vector.empty[OperationResult])(_.results)
    val buildCut =
      build.dropped.nonEmpty || build.withheld > 0 ||
        build.windowExpansion.exists(x => x.budgetLimited.nonEmpty || x.notCovered.nonEmpty) ||
        build.operations.exists(_.status.isInstanceOf[OperationStatus.EvidenceOverBudget])
    LimitationBacking(
      windowNotServed = results.exists(notServed),
      incomplete = buildCut || results.exists(cut),
      planWindows = planWindows
    )

  private def cells(o: ResearcherOutcome): Vector[WindowCell] = o match
    case f: ResearcherOutcome.Found => f.cells
    case _ => Vector.empty

  /** The windows an operation asked for that the run does not serve, as (window key, served keys),
    * distinct, in order. Used to name the window in the "not answered" reason; the data comes from
    * the typed outcomes only.
    */
  def unserved(r: OperationResult): Vector[(String, Vector[String])] =
    val found: Vector[(String, Vector[String])] = r match
      case k: RankingResult =>
        k.outcome match
          case n: RankingOutcome.NotServed => Vector(n.window.key -> n.servedWindows)
          case _ => Vector.empty
      case s: ShortestPathResult =>
        s.outcome match
          case n: PathOutcome.NotServed => Vector(n.window.key -> n.servedWindows)
          case _ => Vector.empty
      case d: DirectCoauthorsResult =>
        d.researchers.flatMap(_.outcome match
          case n: DirectOutcome.NotServed => Vector(n.window.key -> n.servedWindows)
          case _ => Vector.empty)
      case m: ResearcherMetricsResult => m.researchers.flatMap(cellsServed)
      case c: CommunityResult => c.researchers.flatMap(cellsServed)
      case p: PerWindowResult => p.perWindow.flatMap(w => unserved(w._2))
      case _ => Vector.empty
    found.distinct

  private def cellsServed(o: ResearcherOutcome): Vector[(String, Vector[String])] =
    cells(o).collect { case n: WindowCell.NotServed => n.window.key -> n.servedWindows }

  private def notServed(r: OperationResult): Boolean = r match
    case k: RankingResult => k.outcome.isInstanceOf[RankingOutcome.NotServed]
    case s: ShortestPathResult => s.outcome.isInstanceOf[PathOutcome.NotServed]
    case d: DirectCoauthorsResult =>
      d.researchers.exists(_.outcome.isInstanceOf[DirectOutcome.NotServed])
    case m: ResearcherMetricsResult =>
      m.researchers.exists(o => cells(o).exists(_.isInstanceOf[WindowCell.NotServed]))
    case c: CommunityResult =>
      c.researchers.exists(o => cells(o).exists(_.isInstanceOf[WindowCell.NotServed]))
    case p: PerWindowResult => p.perWindow.exists(w => notServed(w._2))
    case _ => false

  private def cut(r: OperationResult): Boolean = r match
    case k: RankingResult =>
      k.outcome match
        case RankingOutcome.BudgetExhausted => true
        case ranked: RankingOutcome.Ranked => ranked.truncated
        case _ => false
    case s: ShortestPathResult => s.outcome == PathOutcome.BudgetExhausted
    case d: DirectCoauthorsResult =>
      d.researchers.exists(_.outcome match
        case DirectOutcome.BudgetExhausted => true
        case l: DirectOutcome.Listed => l.moreExist || l.evidenceCapped
        case _ => false)
    case m: ResearcherMetricsResult =>
      m.researchers.exists(o => cells(o).exists(_.isInstanceOf[WindowCell.BudgetExhausted]))
    case c: CommunityResult =>
      c.researchers.exists(o => cells(o).exists(_.isInstanceOf[WindowCell.BudgetExhausted]))
    case p: PerWindowResult => p.skipped.nonEmpty || p.perWindow.exists(w => cut(w._2))
    case _ => false

  /** True when an item of the bundle records a cut: a truncated ranking or semantic item, a
    * candidate list that was cut, a path search that hit a cap or cut a neighbour list, or a value
    * the store did not compute.
    */
  def bundleIncomplete(bundle: EvidenceBundle): Boolean =
    (bundle.graphEvidence ++ bundle.semanticContext).exists { e =>
      def a(k: String) = e.attributes.get(k)
      a("truncated").contains("true") || a("listTruncated").contains("true") ||
      a("capsHit").exists(_.nonEmpty) || a("truncatedExpansions").exists(v =>
        v != "0" && v.nonEmpty
      ) ||
      a("notComputed").exists(_.nonEmpty)
    }
end LimitationBacking
