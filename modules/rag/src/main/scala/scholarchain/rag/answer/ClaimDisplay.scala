package scholarchain.rag.answer

import scholarchain.core.model.CollaborationMetric as CM
import scholarchain.rag.verify.ClaimVerdict

/** ClaimDisplay: the sentences of the displayed answer, composed by code (decision D-05).
  *
  * Every sentence is a fixed template filled with typed values only: the claim's verified slots
  * (metric, window, rank positions, hop and joint counts, researcher IDs), the STORED value of the
  * verdict (`ShownValue`), the stored display names of the bundle ([[BundleFacts]]), and the
  * evidence IDs the bundle holds. No word the model wrote reaches a sentence, because a claim
  * carries no word (the output schema has no sentence field and every string is identifier-shaped).
  * The one place that shows retrieved text is a CONTEXT line, which shows the sanitized stored
  * summary of the cited semantic item ([[BundleFacts.cleanSummary]]), labelled as descriptive data
  * and not as a fact.
  *
  * Numbers (decision D-06). The number on a line is the stored value, formatted by code at a fixed
  * precision per metric (`scholarchain.rag.verify.ValueCompare`); the number the model declared is
  * used only to check agreement and its spelling never reaches a line:
  *
  * | metric                                                     | shown as                                                 |
  * |:-----------------------------------------------------------|:---------------------------------------------------------|
  * | P, C, T, M, coreness, hop and joint counts, rank positions | the stored whole number                                  |
  * | component ID or size, community ID or size                 | the stored token or whole number                         |
  * | A (average coauthors per paper)                            | 2 decimal places, half-up                                |
  * | W (weighted degree)                                        | 3 decimal places, half-up                                |
  * | bridge score                                               | 4 decimal places, half-up                                |
  * | TEMPORAL difference                                        | the places of its metric (a whole number for P, C, T, M) |
  * | RANKING first value                                        | the places of the ranked metric                          |
  *
  * A nonzero stored value that would round to zero is shown with 3 significant digits, so it never
  * displays as zero.
  *
  * COMPONENT and COMMUNITY lines say which stored value they state, by the stored key that matched:
  * an ID ("in connected component X") or a size ("in a connected component of size N").
  *
  * Only VERIFIED and PARTIALLY_SUPPORTED claims are rendered here; the assembler lists the others
  * as withheld, by claim type and rule codes.
  */
object ClaimDisplay:

  /** Fixed label of a descriptive (semantic) line. */
  val ContextLabel: String =
    "Descriptive context (retrieved text, not a stored fact and not evidence for any number, edge, path or metric)"

  def metricLabel(m: CM): String = m match
    case CM.PublicationCount => "publication count (P)"
    case CM.DistinctCoauthorCount => "distinct coauthor count (C, collaboration breadth)"
    case CM.TotalCoauthorOccurrences => "total coauthor occurrences (T, collaboration intensity)"
    case CM.AverageCoauthorsPerPaper => "average coauthors per paper (A, team size)"
    case CM.MaximumCoauthorsOnOnePaper => "maximum coauthors on one paper (M, team size)"
    case CM.WeightedDegree => "weighted degree (W, collaboration intensity)"
    case CM.ConnectedComponent => "connected component"
    case CM.ShortestPath => "shortest path"
    case CM.Community => "community"
    case CM.Bridge => "bridge score"
    case CM.KCore => "k-core coreness"

  /** The measure groups the distinction notes are about. */
  enum Group:
    case Breadth, Intensity, TeamSize, Connectivity, Bridge

  private val GroupOfMetric: Map[CM, Group] = Map(
    CM.DistinctCoauthorCount -> Group.Breadth,
    CM.WeightedDegree -> Group.Intensity,
    CM.TotalCoauthorOccurrences -> Group.Intensity,
    CM.AverageCoauthorsPerPaper -> Group.TeamSize,
    CM.MaximumCoauthorsOnOnePaper -> Group.TeamSize,
    CM.ConnectedComponent -> Group.Connectivity,
    CM.ShortestPath -> Group.Connectivity,
    CM.Bridge -> Group.Bridge
  )

  /** The groups a claim is about: by its claim type, then its declared metric. */
  def groupsOf(c: SynthClaim): Set[Group] =
    val byType: Set[Group] = c.claimType match
      case ClaimType.Path | ClaimType.NoPathWithinBounds | ClaimType.NoPathExists |
          ClaimType.Component => Set(Group.Connectivity)
      case ClaimType.Bridge => Set(Group.Bridge)
      case ClaimType.TeamSize => Set(Group.TeamSize)
      case _ => Set.empty
    byType ++ c.metric.flatMap(GroupOfMetric.get)

  /** The note that keeps one group apart from the others. */
  def note(g: Group): String = g match
    case Group.Breadth =>
      "Note: collaboration breadth (C) counts distinct coauthors; it does not say how often they work together (intensity: W, T) or how large the teams are (team size: A, M)."
    case Group.Intensity =>
      "Note: collaboration intensity (W, T) reflects repeated joint work; it is not the number of distinct coauthors (breadth: C)."
    case Group.TeamSize =>
      "Note: team size (A, M) describes authors per paper; it says nothing about how many people a researcher works with overall (breadth: C)."
    case Group.Connectivity =>
      "Note: connectivity (component, path) shows whether researchers are linked, not how strongly they collaborate (intensity: W, T)."
    case Group.Bridge =>
      "Note: a bridge score is a stored measure of a researcher's role between communities; a high direct degree does not mean a high bridge score."

  /** The fixed phrase of a limitation code. */
  def limitationPhrase(c: SynthClaim): Option[String] =
    c.limitationCode.flatMap {
      case LimitationCode.WindowCoverage =>
        c.window.map(w => s"the evidence covers the window ${w.key}.")
      case LimitationCode.WindowNotServed =>
        Some("the time window asked about is not covered by the stored evidence.")
      case LimitationCode.ValueNotComputed =>
        Some("a requested value was not computed for this run.")
      case LimitationCode.SearchHitBound =>
        Some("a path search stopped at its bounds, so it does not show that no path exists.")
      case LimitationCode.EvidenceIncomplete =>
        Some("the evidence does not cover everything the question asks.")
      case LimitationCode.ContextNotFact =>
        Some("descriptive context is retrieved text, not a stored fact.")
    }

  private def cited(ids: Vector[String]): String =
    val shown = ids.distinct.flatMap(BundleFacts.safe)
    if shown.isEmpty then "" else s" [evidence: ${shown.mkString(", ")}]"

  private def in(c: SynthClaim): String = c.window.fold("")(w => s" in window ${w.key}")

  /** The lines of one claim that stands (VERIFIED or PARTIALLY_SUPPORTED). A claim whose typed
    * fields cannot fill its template produces no line (the assembler then lists it as withheld).
    */
  def lines(v: ClaimVerdict, facts: BundleFacts): Vector[String] =
    val c = v.claim
    val ev = cited(v.citedKnown)
    def one(id: Int): String = facts.who(c.researcherIds(id))
    def value = v.shown.flatMap(s => BundleFacts.safe(s.text))
    def isSize = v.shown.flatMap(s => s.key).exists(k => k.endsWith("Size"))
    def version = c.metricVersion.flatMap(BundleFacts.safe).fold("")(m => s" (metric version $m)")
    val line: Option[String] = c.claimType match
      case ClaimType.Metric | ClaimType.TeamSize =>
        for
          m <- c.metric
          x <- value
          if c.researcherIds.nonEmpty
        yield s"${one(0)}: ${metricLabel(m)} is $x${in(c)}$version.$ev"
      case ClaimType.Ranking =>
        for
          m <- c.metric
          if c.researcherIds.nonEmpty
        yield
          val pos =
            if c.rankPositions.isEmpty then c.researcherIds.indices.map(_ + 1) else c.rankPositions
          val rows = c.researcherIds.indices.map(i => s"#${pos(i)} ${one(i)}").mkString(", ")
          val first = value.fold("")(x => s"; the first value is $x")
          s"Ranking by ${metricLabel(m)}${in(c)}: $rows$first$version.$ev"
      case ClaimType.Component =>
        value.map(x =>
          if isSize then s"${one(0)}: in a connected component of size $x${in(c)}.$ev"
          else s"${one(0)}: in connected component $x${in(c)}.$ev"
        )
      case ClaimType.Community =>
        value.map(x =>
          if isSize then s"${one(0)}: in a community of size $x${in(c)}.$ev"
          else s"${one(0)}: in community $x${in(c)}.$ev"
        )
      case ClaimType.Bridge =>
        value.map(x => s"${one(0)}: bridge score $x${in(c)}$version.$ev")
      case ClaimType.KCore =>
        value.map(x => s"${one(0)}: k-core coreness $x${in(c)}$version.$ev")
      case ClaimType.Coauthor =>
        c.jointCount.filter(_ => c.researcherIds.size == 2).map(n =>
          s"${one(0)} and ${one(1)} have $n joint publication(s)${in(c)}.$ev"
        )
      case ClaimType.Temporal =>
        for
          m <- c.metric
          x <- value
          b <- c.baseWindow
          w <- c.window
          if c.researcherIds.nonEmpty
        yield s"${one(0)}: ${metricLabel(m)} changed by $x from window ${b.key} to window ${w.key} (later minus earlier; derived from two stored values).$ev"
      case ClaimType.Path =>
        c.hopCount.filter(_ => c.pathNodes.size >= 2).map { n =>
          val shortest =
            if c.shortest.contains(true) && !v.codes.contains("SHORTEST_NOT_GUARANTEED") then
              "Shortest path"
            else "Path"
          s"$shortest${in(c)}: ${c.pathNodes.map(facts.who).mkString(" > ")} ($n hop(s)).$ev"
        }
      case ClaimType.NoPathWithinBounds =>
        Option.when(c.pathNodes.size == 2)(
          s"No path between ${facts.who(c.pathNodes(0))} and ${facts.who(c.pathNodes(1))} was found within the search bounds${in(c)}; this does not show that no path exists.$ev"
        )
      case ClaimType.NoPathExists =>
        Option.when(c.pathNodes.size == 2)(
          s"No path exists between ${facts.who(c.pathNodes(0))} and ${facts.who(c.pathNodes(1))}${in(c)}: the search exhausted the connected component of one endpoint without reaching the other.$ev"
        )
      case ClaimType.Identity =>
        Option.when(c.researcherIds.nonEmpty) {
          val low = c.researcherIds.filter(facts.lowConfidence.contains)
          val conf =
            if low.isEmpty then ""
            else
              s"; low confidence for ${low.map(facts.who).mkString(", ")} (a single uncorroborated mention)"
          s"Identity: ${c.researcherIds.map(facts.who).mkString(", ")} resolved to a stored researcher record$conf.$ev"
        }
      case ClaimType.Limitation =>
        limitationPhrase(c).map(p => s"Limitation: $p$ev")
      case ClaimType.Context => None
    c.claimType match
      case ClaimType.Context =>
        v.citedKnown.distinct.flatMap { id =>
          facts.summaryOf(id).map(t => s"""$ContextLabel [evidence: $id]: "$t"""")
        }
      case _ => line.toVector
end ClaimDisplay
