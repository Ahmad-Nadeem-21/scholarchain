package scholarchain.rag.graph

import scholarchain.core.model.{CollaborationMetric, EvidenceItem, QueryOperation, YearWindow}
import scholarchain.storage.neptune.read.{EvidencePointer, RankedResearcher, WindowMetricsView}

/** A group of stored measures of one researcher in one window. Each group becomes one evidence item
  * per researcher and window; the groups keep the evidence types apart:
  *   - COMMUNITY evidence holds only community facts ([[Community]]);
  *   - bridge score and coreness are METRIC evidence ([[Structure]]), so a verifier can refuse
  *     COMMUNITY evidence for a k-core or bridge claim.
  */
enum MeasureGroup(val wire: String):
  /** P, C, T, A, M, W (METRIC). */
  case Collaboration extends MeasureGroup("collaboration")

  /** M, the work count at M, the oversize work count and the maximum-team work IDs (METRIC). */
  case MaximumTeam extends MeasureGroup("maximum-team")

  /** Component ID, size, in-largest flag (METRIC). */
  case Component extends MeasureGroup("component")

  /** Community ID and size, cross-community degree and weight, other communities connected
    * (COMMUNITY). Never the bridge score or coreness.
    */
  case Community extends MeasureGroup("community")

  /** Bridge score with its method, and coreness (METRIC). */
  case Structure extends MeasureGroup("structure")

/** What one deterministic agent produced for one operation. */
sealed trait OperationResult:
  def operation: QueryOperation

  /** The graph evidence items the result cites, in a deterministic order. */
  def evidence: Vector[EvidenceItem]

object OperationResult:
  /** The operation is not for this agent (semantic operations are handled by the semantic stage).
    */
  final case class NotHandled(operation: QueryOperation, reason: String) extends OperationResult:
    def evidence: Vector[EvidenceItem] = Vector.empty

// ------------------------------------------------------------------ windows

/** The windows a query without a time window was answered over (decision D-03 item 6, Q-W1).
  *
  * The plan contract allows at most one window except for TEMPORAL_COMPARISON, so the expansion is
  * not in the plan: the plan stays windowless and retrieval reads each served window itself (side
  * by side: a TEMPORAL_COMPARISON reads them as its window list, every other operation as one
  * [[PerWindowResult]] cell per window).
  *
  * @param servedWindows
  *   every window key the graph run serves, sorted by start year then end year
  * @param cap
  *   `runtime.no_window_max_windows`
  * @param windows
  *   the windows used: the first `cap` served windows, sorted
  * @param notCovered
  *   the served windows left out because of the cap (or because a key is not a `start-end` pair),
  *   listed in the answer, never dropped silently
  * @param operations
  *   the Ready operations that were expanded
  * @param budgetLimited
  *   keys of used windows whose evidence is incomplete or was not read because the evidence bound
  *   (`runtime.max_graph_evidence_items`) was reached; filled in after retrieval
  */
final case class WindowExpansion(
    servedWindows: Vector[String],
    cap: Int,
    windows: Vector[YearWindow],
    notCovered: Vector[String],
    operations: Vector[QueryOperation],
    budgetLimited: Vector[String] = Vector.empty
)

object WindowExpansion:
  /** The `start-end` key of a window as a [[YearWindow]], or None. */
  def parse(key: String): Option[YearWindow] =
    key.split("-", -1) match
      case Array(a, b) if a.matches("[0-9]{1,4}") && b.matches("[0-9]{1,4}") =>
        Some(YearWindow(a.toInt, b.toInt))
      case _ => None

  /** The expansion of `served` under `cap`: windows sorted by (start, end), the first `cap` used.
    */
  def of(served: Vector[String], cap: Int, operations: Vector[QueryOperation]): WindowExpansion =
    val keys = served.distinct
    val parsed = keys.flatMap(k => parse(k).map(k -> _)).sortBy((_, w) => (w.startYear, w.endYear))
    val unreadable = keys.filter(parse(_).isEmpty).sorted
    val used = parsed.take(math.max(0, cap))
    WindowExpansion(
      parsed.map(_._1) ++ unreadable,
      cap,
      used.map(_._2),
      parsed.drop(math.max(0, cap)).map(_._1) ++ unreadable,
      operations
    )

/** One operation read once per window, side by side (a query without a window, Q-W1). `skipped` are
  * windows not read because the evidence bound was already reached.
  */
final case class PerWindowResult(
    operation: QueryOperation,
    perWindow: Vector[(YearWindow, OperationResult)],
    skipped: Vector[YearWindow]
) extends OperationResult:
  def evidence: Vector[EvidenceItem] =
    perWindow.flatMap(_._2.evidence).foldLeft(Vector.empty[EvidenceItem]) { (acc, e) =>
      if acc.exists(_.evidenceId == e.evidenceId) then acc else acc :+ e
    }

// ------------------------------------------------------------------ metrics

/** What was read for one researcher in one window. Every case says what the store said; none is a
  * default.
  */
sealed trait WindowCell:
  def window: YearWindow

object WindowCell:
  /** The stored metrics of the window. `evidenceIds` has one entry per requested group. */
  final case class Measured(
      window: YearWindow,
      metrics: WindowMetricsView,
      evidenceIds: Map[MeasureGroup, String]
  ) extends WindowCell

  /** The window is served and the researcher has no metrics row in it, which the port documents as
    * P = 0 in the current run (Spark writes a row only when P > 0). `evidenceId` is the METRIC item
    * that states this.
    */
  final case class NoPublications(window: YearWindow, evidenceId: String) extends WindowCell

  /** The run does not serve the window: the store has no data, which is not zero. */
  final case class NotServed(window: YearWindow, servedWindows: Vector[String]) extends WindowCell

  /** The evidence budget (`runtime.max_graph_evidence_items`) ended before this cell. */
  final case class BudgetExhausted(window: YearWindow) extends WindowCell

  final case class Failed(window: YearWindow, error: RetrievalError) extends WindowCell

/** The cells of one researcher. */
sealed trait ResearcherOutcome:
  def researcherId: String

object ResearcherOutcome:
  /** `displayName` and `identityStatus` are those the first successful read returned (None when no
    * cell was read).
    */
  final case class Found(
      researcherId: String,
      displayName: Option[String],
      identityStatus: Option[String],
      cells: Vector[WindowCell]
  ) extends ResearcherOutcome

  /** The graph has no such researcher in the current run. */
  final case class NotInGraph(researcherId: String) extends ResearcherOutcome

  /** The plan gave no time window: no read was made, no window is assumed. */
  final case class WindowNotGiven(researcherId: String) extends ResearcherOutcome

/** The arithmetic difference of one stored measure of one researcher between two windows. It is
  * DERIVED from two stored values and cited with both evidence IDs; it is not a stored metric and
  * is labelled as such.
  */
final case class DerivedDifference(
    researcherId: String,
    measure: String,
    fromWindow: YearWindow,
    toWindow: YearWindow,
    fromValue: Double,
    toValue: Double,
    difference: Double,
    fromEvidenceId: String,
    toEvidenceId: String
):
  def label: String = DerivedDifference.Label

object DerivedDifference:
  val Label: String =
    "derived arithmetic on two cited stored values (toValue minus fromValue); not a stored metric"

/** The result of a researcher-level metrics operation (MAXIMUM_TEAM_SIZE, TEMPORAL_COMPARISON) or
  * of the community and component lookups (see [[CommunityResult]]). `windows` are the plan's
  * windows in the order asked; each researcher has one cell per window.
  */
final case class ResearcherMetricsResult(
    operation: QueryOperation,
    groups: Vector[MeasureGroup],
    windows: Vector[YearWindow],
    researchers: Vector[ResearcherOutcome],
    differences: Vector[DerivedDifference],
    notes: Vector[String],
    evidence: Vector[EvidenceItem]
) extends OperationResult

sealed trait RankingOutcome

object RankingOutcome:
  /** The top of one metric in one window as stored. `truncated` says more researchers than `limit`
    * have the metric; `rows` are in stored order (value descending, ties by researcher ID, each
    * with its own position).
    */
  final case class Ranked(
      metric: CollaborationMetric,
      window: YearWindow,
      limit: Int,
      rows: Vector[RankedResearcher],
      truncated: Boolean,
      evidenceId: String
  ) extends RankingOutcome

  case object WindowNotGiven extends RankingOutcome
  final case class NoMetric(reason: String) extends RankingOutcome
  final case class NotServed(window: YearWindow, servedWindows: Vector[String])
      extends RankingOutcome
  case object BudgetExhausted extends RankingOutcome
  final case class Failed(error: RetrievalError) extends RankingOutcome

final case class RankingResult(
    operation: QueryOperation,
    outcome: RankingOutcome,
    evidence: Vector[EvidenceItem]
) extends OperationResult

// ------------------------------------------------------------------ paths

/** The caps a path search can hit. */
enum CapHit(val wire: String):
  /** A hop's neighbour list was cut at `runtime.path_per_hop_limit`: neighbours may be missing. */
  case PerHopTruncation extends CapHit("PER_HOP_TRUNCATION")

  /** The read-call budget `runtime.path_call_budget` was used up. */
  case CallBudget extends CapHit("CALL_BUDGET")

  /** The depth `runtime.path_search_max_depth` (capped by the plan) was reached. */
  case DepthLimit extends CapHit("DEPTH_LIMIT")

  /** The stage timeout `runtime.stage_timeout_ms` was reached. */
  case StageTimeout extends CapHit("STAGE_TIMEOUT")

/** The bounds a path search ran under and what it did, recorded as evidence. */
final case class SearchBounds(
    window: YearWindow,
    maxDepth: Int,
    perHopLimit: Int,
    callBudget: Int,
    searchCallLimit: Int,
    stageTimeoutMs: Long,
    searchCalls: Int,
    verificationCalls: Int,
    depthFromSource: Int,
    depthFromTarget: Int,
    visitedFromSource: Int,
    visitedFromTarget: Int,
    truncatedExpansions: Int,
    capsHit: Vector[CapHit],
    elapsedMs: Long
)

/** One verified hop of a path: a stored COAUTHORED_WITH edge in the window. `fromId` and `toId`
  * follow the path direction; `researcherA` sorts before `researcherB` (the stored direction).
  * `evidenceId` is the COAUTHOR_EDGE item of the hop.
  */
final case class PathHop(
    fromId: String,
    toId: String,
    researcherA: String,
    researcherB: String,
    edgeId: String,
    window: YearWindow,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    representativeWorkIds: Vector[String],
    evidence: EvidencePointer,
    policyVersion: String,
    graphRunId: String,
    evidenceId: String
)

sealed trait PathOutcome

object PathOutcome:
  /** A path whose every hop was verified against `coauthorEdge`. `shortestGuaranteed` is true only
    * when no neighbour list was cut and the search finished its level; otherwise the path is "a
    * path within these bounds" and a shorter one may exist. `evidenceId` is the GRAPH_PATH item.
    */
  final case class Found(
      nodes: Vector[String],
      hops: Vector[PathHop],
      shortestGuaranteed: Boolean,
      bounds: SearchBounds,
      evidenceId: String
  ) extends PathOutcome

  /** No path was found within the bounds used. This is NOT "no path exists": `bounds.capsHit` says
    * which caps were hit.
    */
  final case class NoPathWithinBounds(bounds: SearchBounds, evidenceId: String) extends PathOutcome

  /** The reachable component of `exhaustedEndpoint` was explored completely in the window, with no
    * neighbour list cut on that side, and the other endpoint is not in it: there is no path in this
    * window.
    */
  final case class NoPathExists(
      exhaustedEndpoint: String,
      bounds: SearchBounds,
      evidenceId: String
  ) extends PathOutcome

  final case class SameResearcher(researcherId: String) extends PathOutcome
  case object WindowNotGiven extends PathOutcome
  final case class NotServed(window: YearWindow, servedWindows: Vector[String]) extends PathOutcome

  /** A hop found by the search was not confirmed by `coauthorEdge`; the path is not shown. */
  final case class HopNotVerified(hopIndex: Int, reason: String, bounds: SearchBounds)
      extends PathOutcome

  /** Fewer evidence items remain than the path needs; the path is not shown without evidence. */
  case object BudgetExhausted extends PathOutcome
  final case class Failed(error: RetrievalError, bounds: Option[SearchBounds]) extends PathOutcome

final case class ShortestPathResult(
    sourceId: String,
    targetId: String,
    outcome: PathOutcome,
    evidence: Vector[EvidenceItem]
) extends OperationResult:
  def operation: QueryOperation = QueryOperation.ShortestPath

/** One direct coauthor with the stored edge facts. */
final case class DirectCoauthor(
    coauthorId: String,
    coauthorName: String,
    edgeId: String,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    representativeWorkIds: Vector[String],
    evidence: EvidencePointer,
    policyVersion: String,
    evidenceId: String
)

sealed trait DirectOutcome

object DirectOutcome:
  /** The coauthors in stored order (joint publications descending, ties by ID), at most `limit`.
    * `moreExist` is true when the store held more than `limit` (or the read cannot tell);
    * `evidenceCapped` is true when the evidence budget cut the list further.
    */
  final case class Listed(
      window: YearWindow,
      limit: Int,
      coauthors: Vector[DirectCoauthor],
      moreExist: Boolean,
      evidenceCapped: Boolean
  ) extends DirectOutcome

  case object WindowNotGiven extends DirectOutcome
  final case class NotServed(window: YearWindow, servedWindows: Vector[String])
      extends DirectOutcome
  case object BudgetExhausted extends DirectOutcome
  final case class Failed(error: RetrievalError) extends DirectOutcome

final case class DirectCoauthorsOf(researcherId: String, outcome: DirectOutcome)

final case class DirectCoauthorsResult(
    researchers: Vector[DirectCoauthorsOf],
    evidence: Vector[EvidenceItem]
) extends OperationResult:
  def operation: QueryOperation = QueryOperation.DirectCoauthors

// ------------------------------------------------------------------ communities

/** One researcher's side of a degree-versus-bridge comparison, with the evidence of both values. */
final case class DegreeBridgeSide(
    researcherId: String,
    directDegreeC: Long,
    weightedDegreeW: Double,
    bridgeScore: Double,
    bridgeMethod: String,
    degreeEvidenceId: String,
    bridgeEvidenceId: String
)

/** The relation of two researchers' direct degree C and bridge score. Derived from the two stored
  * pairs of values and cited with all four evidence IDs; no value is blended into a score.
  */
sealed trait DegreeBridgeContrast

object DegreeBridgeContrast:
  /** One has the strictly higher direct degree and the other the strictly higher bridge score: high
    * direct degree and high structural bridge importance are different things here.
    */
  final case class Divergent(
      a: DegreeBridgeSide,
      b: DegreeBridgeSide,
      higherDegreeId: String,
      higherBridgeId: String
  ) extends DegreeBridgeContrast

  /** The same researcher has both the higher degree and the higher bridge score. */
  final case class Aligned(a: DegreeBridgeSide, b: DegreeBridgeSide, higherBothId: String)
      extends DegreeBridgeContrast

  /** At least one of the two values is equal. */
  final case class Tied(a: DegreeBridgeSide, b: DegreeBridgeSide, tiedOn: Vector[String])
      extends DegreeBridgeContrast

  /** A bridge score is not computed for one of them, the bridge methods differ, or a window cell is
    * missing.
    */
  final case class NotComparable(aId: String, bId: String, reason: String)
      extends DegreeBridgeContrast

sealed trait CommunityRelation

object CommunityRelation:
  final case class Same(communityId: String, evidenceIds: Vector[String]) extends CommunityRelation
  final case class Different(
      aCommunityId: String,
      bCommunityId: String,
      evidenceIds: Vector[String]
  ) extends CommunityRelation

  /** A community assignment is not computed for one of them, or a cell is missing. */
  final case class NotComputed(reason: String) extends CommunityRelation

final case class PairComparison(
    aId: String,
    bId: String,
    community: CommunityRelation,
    degreeVsBridge: DegreeBridgeContrast
)

/** COMMUNITY_COMPARISON and COMPONENT_LOOKUP. `comparison` is set only for the comparison. */
final case class CommunityResult(
    operation: QueryOperation,
    groups: Vector[MeasureGroup],
    window: Option[YearWindow],
    researchers: Vector[ResearcherOutcome],
    comparison: Vector[PairComparison],
    limitations: Vector[String],
    notes: Vector[String],
    evidence: Vector[EvidenceItem]
) extends OperationResult

object CommunityResult:
  /** Stated in every community result (D-02 Q3). */
  val MembershipListsOutOfScope: String =
    "community membership lists are not retrieved in this release; only the community ID, size, cross-community degree and weight, and the count of other communities connected"
