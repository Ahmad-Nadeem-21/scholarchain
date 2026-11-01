package scholarchain.rag.verify

import scala.util.matching.Regex

import scholarchain.rag.evidence.EvidenceChecks
import scholarchain.core.model.{
  AnswerClaim,
  CollaborationMetric,
  EvidenceBundle,
  EvidenceItem,
  EvidenceType,
  VerificationStatus
}

/** The metric guard (Phase 8, D-04 Q2; CLAUDE.md "the LLM never computes or guesses deterministic
  * collaboration metrics").
  *
  * Rule: a claim about a collaboration metric (a count, a shortest path, a component, a community,
  * a bridge score, k-core coreness, P/C/T/A/M/W) is accepted only if it cites deterministic graph
  * or metric evidence for every metric it states. Semantic-context items (vector hits, profiles,
  * text chunks) never support such a claim, even when their text contains the very same number:
  * Spark summaries do print coreness, component sizes and bridge scores, but that text is
  * descriptive context, not the metric store. The guard never reads evidence text. It decides from
  * the class of the evidence alone.
  *
  * Deterministic evidence is an item that (1) sits in `bundle.graphEvidence` and not in
  * `bundle.semanticContext`, (2) has an evidence type that is not semantic, (3) has a type that
  * fits the metric ([[MetricGuard.acceptedTypes]]), (4) carries a run ID in its provenance, and (5)
  * for a METRIC item also carries a `metricVersion` attribute
  * ([[MetricGuard.MetricVersionAttribute]]), for a GRAPH_PATH item a non-empty `graphPath`. An
  * evidence ID that is not in the bundle supports nothing (a fabricated ID).
  *
  * This is the first rule of the Phase 9 claim verifier, which builds on it; it does not decide
  * VERIFIED or PARTIALLY_SUPPORTED, only whether a metric claim may stand on its evidence.
  */
object MetricGuard:
  /** Attribute key an evidence builder sets on METRIC evidence (the run's metric version). The
    * Phase 9 evidence builder (rag) sets it; core carries no dedicated field (decision D-05 item
    * 4), so a METRIC item without this attribute supports no metric claim.
    */
  val MetricVersionAttribute: String = "metricVersion"

  /** The evidence types that can support `metric`. */
  def acceptedTypes(metric: CollaborationMetric): Set[EvidenceType] = metric match
    case CollaborationMetric.PublicationCount | CollaborationMetric.DistinctCoauthorCount |
        CollaborationMetric.TotalCoauthorOccurrences |
        CollaborationMetric.AverageCoauthorsPerPaper |
        CollaborationMetric.MaximumCoauthorsOnOnePaper | CollaborationMetric.WeightedDegree =>
      Set(
        EvidenceType.Metric,
        EvidenceType.CoauthorEdge,
        EvidenceType.Publication,
        EvidenceType.Authorship
      )
    case CollaborationMetric.ConnectedComponent | CollaborationMetric.Community =>
      Set(EvidenceType.Metric, EvidenceType.Community)
    // Phase 8 n2: COMMUNITY evidence holds community facts only; the bridge score and coreness are
    // METRIC evidence (9b), so COMMUNITY evidence never supports a bridge or k-core claim
    case CollaborationMetric.Bridge | CollaborationMetric.KCore =>
      Set(EvidenceType.Metric)
    case CollaborationMetric.ShortestPath => Set(EvidenceType.GraphPath)

  /** How each evidence ID cited by a claim is classed. */
  enum EvidenceClass:
    case Deterministic, Semantic, Unknown, Unfit

  /** Problems with the separation of a bundle (law 4): an ID in both lists, a semantic item among
    * the graph evidence, or a deterministic item among the semantic context.
    */
  def separationViolations(bundle: EvidenceBundle): Vector[String] =
    val both = bundle.graphEvidence.map(_.evidenceId).toSet
      .intersect(bundle.semanticContext.map(_.evidenceId).toSet)
    both.toVector.sorted.map(id => s"evidence $id is in both the graph and the semantic lists") ++
      bundle.graphEvidence.filter(_.evidenceType.isSemantic).map(e =>
        s"semantic evidence ${e.evidenceId} is in the graph evidence list"
      ) ++
      bundle.semanticContext.filterNot(_.evidenceType.isSemantic).map(e =>
        s"deterministic evidence ${e.evidenceId} is in the semantic context list"
      )

  private def lookup(bundle: EvidenceBundle, id: String): (Option[EvidenceItem], Boolean) =
    val g = bundle.graphEvidence.find(_.evidenceId == id)
    val s = bundle.semanticContext.find(_.evidenceId == id)
    // An ID found in both lists is treated as semantic: the safe class.
    if s.isDefined then (s, true) else (g, false)

  /** The evidence kind of the "no publications in the window" item, which has no metric version
    * (decision D-03 item 4).
    */
  val ZeroPublicationsKind: String = "ZERO_PUBLICATIONS"

  /** True for the P = 0 item: a METRIC item of kind ZERO_PUBLICATIONS that states publicationCount
    * 0, a window, and the graph run ID of its provenance. It is the only METRIC item that needs no
    * `metricVersion`, and it supports only the publication count.
    */
  private def isZeroPublications(item: EvidenceItem): Boolean =
    EvidenceChecks.isZeroPublicationsItem(item)

  private def fits(item: EvidenceItem, metric: CollaborationMetric): Boolean =
    acceptedTypes(metric).contains(item.evidenceType) &&
      item.provenance.runId.trim.nonEmpty &&
      (item.evidenceType != EvidenceType.Metric ||
        item.attributes.get(MetricVersionAttribute).exists(_.trim.nonEmpty) ||
        (metric == CollaborationMetric.PublicationCount && isZeroPublications(item))) &&
      (item.evidenceType != EvidenceType.GraphPath || item.graphPath.exists(_.nonEmpty))

  /** The class of `id` as support for `metric`. */
  def classify(
      bundle: EvidenceBundle,
      id: String,
      metric: CollaborationMetric
  ): EvidenceClass =
    lookup(bundle, id) match
      case (None, _) => EvidenceClass.Unknown
      case (Some(item), inSemanticList) =>
        if inSemanticList || item.evidenceType.isSemantic then EvidenceClass.Semantic
        else if fits(item, metric) then EvidenceClass.Deterministic
        else EvidenceClass.Unfit

  /** The outcome of the guard for one claim. */
  enum Outcome:
    /** The claim states no metric (by declaration or by detection): the guard has no objection. */
    case NotAMetricClaim

    /** Every stated metric has deterministic support. `supporting` lists, per metric, the IDs. */
    case Accepted(supporting: Map[CollaborationMetric, Vector[String]])

    /** At least one stated metric has no deterministic support. */
    case Rejected(
        unsupported: Vector[CollaborationMetric],
        semanticOnly: Vector[String],
        unknownIds: Vector[String],
        reason: String
    )

  /** Checks a claim against the bundle.
    *
    * @param declared
    *   the metrics the claim is declared to state (from the validated synthesis output). The guard
    *   adds the metrics [[MetricClaimDetector]] finds in the claim text, so a claim cannot avoid
    *   the rule by leaving its metric undeclared.
    */
  def check(
      claim: AnswerClaim,
      declared: Set[CollaborationMetric],
      bundle: EvidenceBundle
  ): Outcome =
    val metrics = (declared ++ MetricClaimDetector.detect(claim.text)).toVector.sortBy(_.wire)
    if metrics.isEmpty then Outcome.NotAMetricClaim
    else
      val ids = claim.evidenceIds.distinct
      val perMetric = metrics.map { m =>
        m -> ids.filter(id => classify(bundle, id, m) == EvidenceClass.Deterministic)
      }
      val uncovered = perMetric.collect { case (m, s) if s.isEmpty => m }
      if uncovered.isEmpty then Outcome.Accepted(perMetric.toMap)
      else
        val semantic = ids.filter(id =>
          uncovered.exists(m => classify(bundle, id, m) == EvidenceClass.Semantic)
        )
        val unknown = ids.filter(id => lookup(bundle, id)._1.isEmpty)
        Outcome.Rejected(
          uncovered,
          semantic,
          unknown,
          s"metric claim (${uncovered.map(_.wire).mkString(", ")}) has no graph or metric " +
            "evidence; semantic context is never evidence for an exact metric"
        )

  /** Applies the guard: a rejected claim becomes UNSUPPORTED with its uncertainty stated (law 5:
    * labelled, not silently kept). Any other outcome returns the claim unchanged; the guard never
    * upgrades a status.
    */
  def enforce(
      claim: AnswerClaim,
      declared: Set[CollaborationMetric],
      bundle: EvidenceBundle
  ): AnswerClaim =
    check(claim, declared, bundle) match
      case Outcome.Rejected(_, _, _, reason) =>
        claim.copy(verificationStatus = VerificationStatus.Unsupported, uncertainty = Some(reason))
      case _ => claim
end MetricGuard

/** Finds the collaboration metrics a claim text states, conservatively (it may flag a claim that
  * merely mentions a topic; it should not miss a metric statement). Count-like terms (publications,
  * coauthors, average, maximum team, weighted degree) count only when the text has a number;
  * structural terms (component, shortest path, hops, community, bridge, k-core, coreness) count on
  * their own. A claim that states a metric without any of these words must be declared by the
  * synthesis output, which the guard also honours.
  */
object MetricClaimDetector:
  private val NumberWords =
    "(?i)\\b(one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|zero)\\b".r

  private val Rules: Vector[(CollaborationMetric, Regex, Boolean)] = Vector(
    (
      CollaborationMetric.PublicationCount,
      "(?i)\\b(publications?|papers?|works|articles?)\\b|\\(P\\)".r,
      true
    ),
    (
      CollaborationMetric.DistinctCoauthorCount,
      "(?i)\\bco-?authors?\\b|\\bcollaborators?\\b|\\(C\\)".r,
      true
    ),
    (CollaborationMetric.TotalCoauthorOccurrences, "(?i)coauthor occurrences|\\(T\\)".r, true),
    (CollaborationMetric.AverageCoauthorsPerPaper, "(?i)\\b(average|mean)\\b|\\(A\\)".r, true),
    (
      CollaborationMetric.MaximumCoauthorsOnOnePaper,
      "(?i)\\b(maximum|largest|biggest)\\b.*\\b(team|co-?authors?)\\b|\\bteam size\\b|\\(M\\)".r,
      true
    ),
    (CollaborationMetric.WeightedDegree, "(?i)weighted degree|\\(W\\)".r, true),
    (CollaborationMetric.ConnectedComponent, "(?i)\\b(connected )?components?\\b".r, false),
    (
      CollaborationMetric.ShortestPath,
      "(?i)shortest path|path of length|degrees? of separation|\\bhops?\\b".r,
      false
    ),
    (CollaborationMetric.Community, "(?i)\\bcommunit(y|ies)\\b(?! detection)".r, false),
    (CollaborationMetric.Bridge, "(?i)\\bbridg(e|es|ing)\\b".r, false),
    // "the 3-core", "a two-core" (Phase 8 backlog: the detector missed them)
    (CollaborationMetric.KCore, "(?i)\\b[a-z0-9]+-cores?\\b|\\bk-?core\\b|\\bcoreness\\b".r, false)
  )

  def detect(text: String): Set[CollaborationMetric] =
    if text == null then Set.empty
    else
      val hasNumber = text.exists(_.isDigit) || NumberWords.findFirstIn(text).isDefined
      Rules.collect {
        case (m, re, needsNumber)
            if re.findFirstIn(text).isDefined && (!needsNumber || hasNumber) =>
          m
      }.toSet
