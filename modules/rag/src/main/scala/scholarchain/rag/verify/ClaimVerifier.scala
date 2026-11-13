package scholarchain.rag.verify

import scala.util.Try

import scholarchain.core.ids.ContentHash
import scholarchain.core.model.{
  AnswerClaim,
  CollaborationMetric as CM,
  EvidenceBundle,
  EvidenceItem,
  EvidenceType,
  Provenance,
  RecordKind,
  SourceType,
  VerificationStatus
}
import scholarchain.rag.answer.{Abstentions, ClaimType, IdentityStance, LimitationCode, SynthClaim}

/** One stored value read from a cited evidence item for one researcher and window. */
private final case class Obs(
    evidenceId: String,
    researcherId: String,
    window: String,
    values: Vector[String],
    version: Option[String],
    keys: Vector[String]
)

/** An evidence item with its facts read once. Graph items carry a JSON text made by rag code and
  * bound by a content hash; an item whose text does not match its hash is untrusted and its text is
  * not read ([[Ev.tampered]]).
  */
private final class Ev(val item: EvidenceItem, inSemanticList: Boolean):
  val semantic: Boolean = inSemanticList || item.evidenceType.isSemantic
  val kind: String = item.attributes.getOrElse("evidenceKind", "")
  val tampered: Boolean = item.text.exists(t => !item.textHash.contains(ContentHash.of(t)))
  val json: Option[ujson.Value] =
    if semantic || tampered then None else item.text.flatMap(t => Try(ujson.read(t)).toOption)
  def attr(k: String): Option[String] = item.attributes.get(k)
  def text: String = item.text.getOrElse("")

  private def leaves(v: ujson.Value): Vector[ujson.Value] = v match
    case ujson.Obj(o) => o.values.toVector.flatMap(leaves)
    case ujson.Arr(a) => a.toVector.flatMap(leaves)
    case other => Vector(other)

  /** Identifiers the item contains. */
  lazy val ids: Set[String] =
    (item.subjectIds ++ item.graphPath.getOrElse(Vector.empty) ++ item.workId.toVector ++
      Vector(item.evidenceId) ++ item.attributes.values.toVector.flatMap(_.split(",").toVector) ++
      json.toVector.flatMap(leaves).collect { case ujson.Str(s) if s.length <= 200 => s }).toSet
end Ev

/** ClaimVerifier: checks every typed claim of a model reply against the evidence bundle the model
  * was shown. Deterministic, no model, no store. The rules and their severities are in
  * [[VerificationRules]]; this class applies them.
  *
  * A claim has no sentence (decision D-05), so nothing here reads or scans text the model wrote.
  * Every typed slot is compared with the stored value. Per claim, in order:
  *   1. citation: a claim other than a LIMITATION cites evidence; every cited ID is in the bundle
  *      (a fabricated ID is a finding); a tampered item is not read;
  *   2. slot fit: a slot outside the claim type's set is a DECLARATION_INCONSISTENT finding;
  *   3. type fit and value, by claim type (stored values only; semantic context never supports a
  *      metric, edge or path; COMMUNITY evidence never supports k-core or bridge): the declared
  *      metric, researcher, window and value are compared with the stored values; integers exactly,
  *      decimals by [[ValueCompare]]; metric version and window must match; a RANKING's positions
  *      must be the stored rank positions of the named researchers; a PATH's hops must equal the
  *      stored hop list in order (the exact reverse is the same path read backwards) and its hop
  *      count the stored one; a COAUTHOR's joint count the stored one; NO_PATH_WITHIN_BOUNDS only
  *      from a search-bounds item; NO_PATH_EXISTS only from a proven one; a TEMPORAL's two windows
  *      the two stored windows; a LIMITATION's code only with the evidence that backs it;
  *   4. identity: a stance of certain identity for a low-confidence researcher is refused;
  *   5. [[MetricGuard]]: every declared metric needs graph or metric evidence of the right class
  *      among the cited items (a class check on the declared metric, not a text scan).
  *
  * @param bundle
  *   the bundle view the model was shown (an item the model never saw cannot be cited)
  * @param backing
  *   what the run recorded about its coverage (windows not served, cuts), for the LIMITATION codes
  *   that no single bundle item states (review m4)
  */
final class ClaimVerifier(
    bundle: EvidenceBundle,
    backing: LimitationBacking = LimitationBacking.Empty
):
  import ClaimVerifier.*

  private val index: Map[String, Ev] =
    (bundle.graphEvidence.map(new Ev(_, false)) ++ bundle.semanticContext.map(new Ev(_, true)))
      .groupBy(_.item.evidenceId)
      // an ID in both lists is treated as semantic: the safe class
      .view.mapValues(es => es.find(_.semantic).getOrElse(es.head)).toMap

  /** The windows (keys) the graph evidence of the bundle is about. */
  private val bundleWindows: Set[String] =
    bundle.graphEvidence.flatMap(_.attributes.get("window")).toSet

  def verify(claims: Vector[SynthClaim]): VerificationReport =
    VerificationReport.of(claims.zipWithIndex.map((c, i) => verifyOne(i, c)))

  def verifyOne(index: Int, c: SynthClaim): ClaimVerdict =
    val fs = Vector.newBuilder[Finding]
    def add(code: String, detail: String = "", severity: Option[Severity] = None): Unit =
      fs += VerificationRules.finding(code, detail, severity)
    val cited = c.evidenceIds.distinct
    val known = cited.flatMap(this.index.get)
    val unknown = cited.filterNot(this.index.contains)

    if c.claimType != ClaimType.Limitation && cited.isEmpty then add("NO_EVIDENCE_CITED")
    if unknown.nonEmpty then
      add(
        "FABRICATED_EVIDENCE_ID",
        unknown.mkString(","),
        Some(if known.isEmpty then Severity.Unsupported else Severity.Partial)
      )
    known.filter(_.tampered).foreach(e => add("EVIDENCE_TEXT_TAMPERED", e.item.evidenceId))
    val usable = known.filterNot(_.tampered)
    val graph = usable.filterNot(_.semantic)
    val semantic = usable.filter(_.semantic)
    var shown: Option[ShownValue] = None
    val show: ShownValue => Unit = v => shown = Some(v)

    c.claimType match
      case ClaimType.Limitation => limitationChecks(c, graph, semantic, add)
      case ClaimType.Context => contextChecks(semantic, add)
      case _ =>
        if usable.nonEmpty && graph.isEmpty then add("SEMANTIC_ONLY_SUPPORT", c.claimType.wire)
        else if semantic.nonEmpty then add("SEMANTIC_EVIDENCE_NOT_COUNTED")
        if graph.nonEmpty then typeChecks(c, graph, add, show)
        generic(c, graph, add)
    slotChecks(c, add)
    lowConfidenceChecks(c, usable, add)
    metricGuard(c, add)
    val findings = fs.result()
    ClaimVerdict(
      index,
      c,
      VerificationRules.statusOf(findings),
      findings,
      known.map(_.item.evidenceId),
      unknown,
      shown
    )

  // ------------------------------------------------------------------ helpers

  private type Add = (String, String, Option[Severity]) => Unit

  private def requiredType(m: CM): EvidenceType =
    if m == CM.Community then EvidenceType.Community
    else if m == CM.ShortestPath then EvidenceType.GraphPath
    else EvidenceType.Metric

  private def keysOf(m: CM): Vector[String] = m match
    case CM.PublicationCount => Vector("publicationCount")
    case CM.DistinctCoauthorCount => Vector("distinctCoauthorCount")
    case CM.TotalCoauthorOccurrences => Vector("totalCoauthorOccurrences")
    case CM.AverageCoauthorsPerPaper => Vector("averageCoauthorsPerPaper")
    case CM.MaximumCoauthorsOnOnePaper => Vector("maximumCoauthorsOnOnePaper")
    case CM.WeightedDegree => Vector("weightedDegree")
    case CM.ConnectedComponent => Vector("componentId", "componentSize")
    case CM.Community => Vector("communityId", "communitySize")
    case CM.Bridge => Vector("bridgeScore")
    case CM.KCore => Vector("coreness")
    case CM.ShortestPath => Vector.empty

  /** What the item states about `m`: per researcher and window, the stored values. */
  private def observations(ev: Ev, m: CM): Vector[Obs] =
    if ev.semantic || ev.tampered || ev.item.evidenceType != requiredType(m) then Vector.empty
    else
      ev.kind match
        case "GRAPH_METRIC" | "COMMUNITY_FACTS" =>
          (for
            rid <- ev.attr("researcherId")
            w <- ev.attr("window")
            present = keysOf(m).filter(k => ev.attr(k).isDefined)
            vs = present.flatMap(ev.attr)
            if vs.nonEmpty
          yield Obs(ev.item.evidenceId, rid, w, vs, ev.attr("metricVersion"), present)).toVector
        // the P = 0 item (decision D-03 item 4): it supports only the publication count, only the
        // value 0, only the window it names, and only with its run ID (EvidenceChecks)
        case "ZERO_PUBLICATIONS"
            if m == CM.PublicationCount && ev.attr("publicationCount").contains("0") &&
              ev.attr("graphRunId").exists(_.nonEmpty) =>
          (for
            rid <- ev.attr("researcherId")
            w <- ev.attr("window")
          yield Obs(
            ev.item.evidenceId,
            rid,
            w,
            Vector("0"),
            None,
            Vector("publicationCount")
          )).toVector
        case "RANKING" if ev.attr("metric").contains(m.wire) =>
          val w = ev.attr("window").getOrElse("")
          ev.json.toVector.flatMap { j =>
            Try(j.obj("rows").arr.toVector.map { r =>
              Obs(
                ev.item.evidenceId,
                r.obj("researcherId").str,
                w,
                Vector(BigDecimal.decimal(r.obj("value").num).toString),
                Try(r.obj("metricVersion").str).toOption,
                Vector("value")
              )
            }).getOrElse(Vector.empty)
          }
        case _ => Vector.empty

  /** The shown values the declared text agrees with in one observation: one per stored key that
    * equals the declared value (an integer metric exactly, a decimal at the fixed precision of
    * [[ValueCompare]]; a non-numeric declared text must be the stored token itself, as a component
    * or community ID). The shown text is formatted by code from the STORED value.
    */
  private def matchesOf(m: CM, declared: String, obs: Obs): Vector[ShownValue] =
    obs.keys.zip(obs.values).flatMap { (k, v) =>
      val text: Option[String] = ValueCompare.parse(declared) match
        case Some(_) =>
          ValueCompare.stored(v).flatMap(n => ValueCompare.shownIfMatches(m, declared, n))
        case None => Option.when(v == declared)(v)
      text.map(ShownValue(_, Some(k)))
    }

  /** The value to show when every observation agrees with the declared text: the first stored key
    * (ID before size) that matches in all of them, with the same shown text.
    */
  private def commonMatch(m: CM, declared: String, all: Vector[Obs]): Option[ShownValue] =
    val per = all.map(matchesOf(m, declared, _))
    if per.isEmpty || per.exists(_.isEmpty) then None
    else per.head.find(v => per.forall(_.contains(v)))

  private def missing(c: SynthClaim, needs: Vector[String], add: Add): Boolean =
    val absent = needs.filter {
      case "metric" => c.metric.isEmpty
      case "value" => c.value.isEmpty
      case "window" => c.window.isEmpty
      case "researcherIds" => c.researcherIds.isEmpty
      case "pathNodes" => c.pathNodes.isEmpty
      case "baseWindow" => c.baseWindow.isEmpty
      case "hopCount" => c.hopCount.isEmpty
      case "jointCount" => c.jointCount.isEmpty
      case "limitationCode" => c.limitationCode.isEmpty
      case "identityStance" => c.identityStance.isEmpty
      case _ => false
    }
    if absent.nonEmpty then add("MISSING_DECLARATION", absent.mkString(","), None)
    absent.nonEmpty

  private def typeChecks(
      c: SynthClaim,
      graph: Vector[Ev],
      add: Add,
      show: ShownValue => Unit
  ): Unit =
    c.claimType match
      case ClaimType.Metric =>
        storedMetric(
          c,
          graph,
          Set(
            CM.PublicationCount,
            CM.DistinctCoauthorCount,
            CM.TotalCoauthorOccurrences,
            CM.AverageCoauthorsPerPaper,
            CM.MaximumCoauthorsOnOnePaper,
            CM.WeightedDegree
          ),
          add,
          show
        )
      case ClaimType.TeamSize =>
        storedMetric(
          c,
          graph,
          Set(CM.AverageCoauthorsPerPaper, CM.MaximumCoauthorsOnOnePaper),
          add,
          show
        )
      case ClaimType.Bridge => storedMetric(c, graph, Set(CM.Bridge), add, show)
      case ClaimType.KCore => storedMetric(c, graph, Set(CM.KCore), add, show)
      case ClaimType.Component => storedMetric(c, graph, Set(CM.ConnectedComponent), add, show)
      case ClaimType.Community => storedMetric(c, graph, Set(CM.Community), add, show)
      case ClaimType.Ranking => rankingCheck(c, graph, add, show)
      case ClaimType.Temporal => temporalCheck(c, graph, add, show)
      case ClaimType.Path => pathCheck(c, graph, add)
      case ClaimType.NoPathWithinBounds | ClaimType.NoPathExists => noPathCheck(c, graph, add)
      case ClaimType.Coauthor => coauthorCheck(c, graph, add)
      case ClaimType.Identity => identityCheck(c, graph, add)
      case ClaimType.Context | ClaimType.Limitation => ()

  /** A claim about one stored value of one researcher in one window. */
  private def storedMetric(
      c: SynthClaim,
      graph: Vector[Ev],
      allowed: Set[CM],
      add: Add,
      show: ShownValue => Unit
  ): Unit =
    if !missing(c, Vector("metric", "value", "window", "researcherIds"), add) then
      val m = c.metric.get
      if !allowed.contains(m) || c.researcherIds.size != 1 then
        add("DECLARATION_INCONSISTENT", s"${c.claimType.wire} with ${m.wire}", None)
      else
        val fitting = graph.filter(ev => ev.item.evidenceType == requiredType(m))
        if fitting.isEmpty then add("EVIDENCE_TYPE_MISFIT", s"${m.wire}", None)
        else
          val obs = fitting.flatMap(observations(_, m))
          if obs.isEmpty then
            val notComputed =
              fitting.exists(_.attr("notComputed").exists(_.contains(keysOf(m).head)))
            add(if notComputed then "NOT_COMPUTED" else "NO_FITTING_EVIDENCE", m.wire, None)
          else
            val rid = c.researcherIds.head
            val ofResearcher = obs.filter(_.researcherId == rid)
            if ofResearcher.isEmpty then add("RESEARCHER_NOT_IN_EVIDENCE", rid, None)
            else
              val key = c.window.get.key
              val inWindow = ofResearcher.filter(_.window == key)
              if inWindow.isEmpty then
                add(
                  "WINDOW_MISMATCH",
                  s"declared $key, evidence ${ofResearcher.map(_.window).distinct.mkString(",")}",
                  None
                )
              else
                val declared = c.value.get
                commonMatch(m, declared, inWindow) match
                  case None => add("VALUE_MISMATCH", s"${m.wire} declared $declared", None)
                  case Some(v) =>
                    show(v)
                    versionChecks(c, inWindow, add)

  private def versionChecks(c: SynthClaim, matched: Vector[Obs], add: Add): Unit =
    val versions = matched.flatMap(_.version).distinct
    val zero = matched.exists(o => o.values == Vector("0") && o.version.isEmpty)
    if versions.size > 1 then add("METRIC_VERSIONS_DISAGREE", versions.mkString(","), None)
    else if versions.isEmpty && !zero then add("METRIC_VERSION_MISSING", "", None)
    c.metricVersion.foreach { v =>
      if !versions.contains(v) then add("METRIC_VERSION_MISMATCH", s"declared $v", None)
    }

  private def rankingCheck(
      c: SynthClaim,
      graph: Vector[Ev],
      add: Add,
      show: ShownValue => Unit
  ): Unit =
    if !missing(c, Vector("metric", "window", "researcherIds"), add) then
      val m = c.metric.get
      val ranking = graph.filter(ev => ev.kind == "RANKING" && ev.attr("metric").contains(m.wire))
      if ranking.isEmpty then add("NO_FITTING_EVIDENCE", s"no ranking of ${m.wire}", None)
      else
        val key = c.window.get.key
        val inWindow = ranking.filter(_.attr("window").contains(key))
        if inWindow.isEmpty then add("WINDOW_MISMATCH", s"declared $key", None)
        else
          val rows = inWindow.flatMap(ev => observations(ev, m))
          val order = rows.map(_.researcherId)
          val positions =
            if c.rankPositions.isEmpty then c.researcherIds.indices.map(_ + 1).toVector
            else c.rankPositions
          if positions.size != c.researcherIds.size ||
            c.researcherIds.distinct.size != c.researcherIds.size
          then add("DECLARATION_INCONSISTENT", "RANKING positions and researchers differ", None)
          else if !c.researcherIds.forall(order.contains) then
            add("RESEARCHER_NOT_IN_EVIDENCE", c.researcherIds.mkString(","), None)
          else if positions.zip(positions.drop(1)).exists((a, b) => a >= b) then
            add("RANK_ORDER_MISMATCH", c.researcherIds.mkString(","), None)
          else if c.researcherIds.zip(positions).exists((rid, pos) => order.indexOf(rid) + 1 != pos)
          then
            add(
              "RANK_POSITION_MISMATCH",
              c.researcherIds.zip(positions).map((r, p) => s"$r at $p").mkString(","),
              None
            )
          else
            c.value.foreach { v =>
              commonMatch(m, v, rows.find(_.researcherId == c.researcherIds.head).toVector) match
                case Some(s) => show(s)
                case None => add("VALUE_MISMATCH", s"${m.wire} declared $v", None)
            }
            versionChecks(c, rows.filter(r => c.researcherIds.contains(r.researcherId)), add)

  private def temporalCheck(
      c: SynthClaim,
      graph: Vector[Ev],
      add: Add,
      show: ShownValue => Unit
  ): Unit =
    if !missing(c, Vector("metric", "value", "researcherIds", "window", "baseWindow"), add) then
      val m = c.metric.get
      if c.researcherIds.size != 1 || !Set(
          CM.PublicationCount,
          CM.DistinctCoauthorCount,
          CM.TotalCoauthorOccurrences,
          CM.AverageCoauthorsPerPaper,
          CM.MaximumCoauthorsOnOnePaper,
          CM.WeightedDegree,
          // stored per researcher and window in the Structure group (decision D-02)
          CM.Bridge,
          CM.KCore
        ).contains(m)
      then add("DECLARATION_INCONSISTENT", s"TEMPORAL with ${m.wire}", None)
      else
        val obs = graph.filter(_.kind == "GRAPH_METRIC").flatMap(observations(_, m))
          .filter(_.researcherId == c.researcherIds.head)
        val byWindow = obs.groupBy(_.window).view.mapValues(_.head).toMap
        if byWindow.size != 2 then
          add("TEMPORAL_NEEDS_TWO_WINDOWS", s"${byWindow.size} windows", None)
        else
          def start(w: String): (Int, Int) =
            val p = w.split("-")
            (p(0).toInt, p(1).toInt)
          val ordered = byWindow.toVector.sortBy(e => start(e._1)).map(_._2)
          val from = ordered(0)
          val to = ordered(1)
          if c.window.get.key != to.window || c.baseWindow.get.key != from.window then
            add(
              "WINDOW_MISMATCH",
              s"declared ${c.baseWindow.get.key} to ${c.window.get.key}, evidence ${from.window} to ${to.window}",
              None
            )
          else
            val a = ValueCompare.stored(from.values.head)
            val b = ValueCompare.stored(to.values.head)
            (a, b) match
              case (Some(x), Some(y)) =>
                // the difference is computed by code from the two stored values, shown and
                // compared at the fixed precision of the metric (decision D-06)
                val diff = y - x
                ValueCompare.shownIfMatches(m, c.value.get, diff) match
                  case None => add("VALUE_MISMATCH", s"difference declared ${c.value.get}", None)
                  case Some(text) =>
                    show(ShownValue(text))
                    add("DERIVED_DIFFERENCE", s"${to.window} minus ${from.window}", None)
              case _ => add("NO_FITTING_EVIDENCE", "values are not numbers", None)

  private def pathCheck(c: SynthClaim, graph: Vector[Ev], add: Add): Unit =
    if !missing(c, Vector("pathNodes", "hopCount", "window"), add) then
      val results = graph.filter(ev =>
        ev.item.evidenceType == EvidenceType.GraphPath && ev.kind == "PATH_RESULT" &&
          ev.attr("pathFound").contains("true")
      )
      val boundsOnly = graph.exists(_.kind == "PATH_SEARCH_BOUNDS")
      if c.pathNodes.size < 2 then add("MISSING_DECLARATION", "pathNodes needs two nodes", None)
      else if results.isEmpty then
        add(if boundsOnly then "PATH_CLAIM_ON_SEARCH_BOUNDS" else "NO_FITTING_EVIDENCE", "", None)
      else
        val same = results.filter(ev =>
          ev.item.graphPath.exists(p => p == c.pathNodes || p == c.pathNodes.reverse)
        )
        if same.isEmpty then
          val ends = Set(c.pathNodes.head, c.pathNodes.last)
          // the stored path is about the same researchers (same endpoints, or only stored nodes in
          // another order): a different hop list for the same people contradicts the evidence
          val related = results.exists(ev =>
            ev.item.graphPath.exists(p =>
              Set(p.head, p.last) == ends || c.pathNodes.forall(p.contains)
            )
          )
          add(if related then "PATH_MISMATCH" else "PATH_ENDPOINTS_NOT_IN_EVIDENCE", "", None)
        else
          val w = c.window.get
          val inWindow = same.filter(_.attr("window").contains(w.key))
          if inWindow.isEmpty then add("WINDOW_MISMATCH", w.key, None)
          else if !inWindow.exists(ev =>
              ev.attr("hopCount").flatMap(ValueCompare.stored)
                .exists(ValueCompare.integerMatches(c.hopCount.get.toString, _))
            )
          then add("HOP_COUNT_MISMATCH", s"declared ${c.hopCount.get}", None)
          if c.shortest.contains(true) && !same.exists(
              _.attr("shortestGuaranteed").contains("true")
            )
          then add("SHORTEST_NOT_GUARANTEED", "", None)

  private def noPathCheck(c: SynthClaim, graph: Vector[Ev], add: Add): Unit =
    if !missing(c, Vector("pathNodes", "window"), add) then
      val bounds = graph.filter(ev =>
        ev.item.evidenceType == EvidenceType.GraphPath && ev.kind == "PATH_SEARCH_BOUNDS" &&
          ev.attr("pathFound").contains("false")
      )
      if c.pathNodes.size != 2 then
        add("MISSING_DECLARATION", "pathNodes needs two endpoints", None)
      else if bounds.isEmpty then
        add(
          if graph.exists(_.kind == "PATH_RESULT") then "NO_PATH_CLAIM_ON_FOUND_PATH"
          else "NO_PATH_EVIDENCE_MISSING",
          "",
          None
        )
      else
        val ends = c.pathNodes.toSet
        val matching = bounds.filter(ev =>
          Set(ev.attr("sourceId").getOrElse(""), ev.attr("targetId").getOrElse("")) == ends
        )
        if matching.isEmpty then add("PATH_ENDPOINTS_NOT_IN_EVIDENCE", "", None)
        else
          val w = c.window.get
          val inWindow = matching.filter(_.attr("window").contains(w.key))
          if inWindow.isEmpty then add("WINDOW_MISMATCH", w.key, None)
          else if c.claimType == ClaimType.NoPathExists && !inWindow.exists(provenNoPath) then
            add("NO_PATH_NOT_PROVEN", "", None)

  private def provenNoPath(ev: Ev): Boolean =
    ev.kind == "PATH_SEARCH_BOUNDS" && ev.attr("searchOutcome").contains(NoPathExistsOutcome)

  private def coauthorCheck(c: SynthClaim, graph: Vector[Ev], add: Add): Unit =
    if !missing(c, Vector("window", "researcherIds", "jointCount"), add) then
      val edges = graph.filter(ev =>
        ev.item.evidenceType == EvidenceType.CoauthorEdge && ev.kind == "COAUTHOR_EDGE"
      )
      if c.researcherIds.size != 2 || c.researcherIds.distinct.size != 2 then
        add("DECLARATION_INCONSISTENT", "COAUTHOR needs two researchers", None)
      else if edges.isEmpty then add("NO_FITTING_EVIDENCE", "no coauthor edge", None)
      else
        val pair = c.researcherIds.toSet
        val ofPair = edges.filter(ev =>
          Set(ev.attr("researcherA").getOrElse(""), ev.attr("researcherB").getOrElse("")) == pair
        )
        val key = c.window.get.key
        if ofPair.isEmpty then
          add("RESEARCHER_NOT_IN_EVIDENCE", c.researcherIds.mkString(","), None)
        else if !ofPair.exists(_.attr("window").contains(key)) then
          add("WINDOW_MISMATCH", key, None)
        else
          val inWindow = ofPair.filter(_.attr("window").contains(key))
          if !inWindow.exists(ev =>
              ev.attr("jointPublicationCount").flatMap(ValueCompare.stored)
                .exists(ValueCompare.integerMatches(c.jointCount.get.toString, _))
            )
          then add("JOINT_COUNT_MISMATCH", s"joint publications declared ${c.jointCount.get}", None)

  private def identityCheck(c: SynthClaim, graph: Vector[Ev], add: Add): Unit =
    if !missing(c, Vector("researcherIds", "identityStance"), add) then
      val idEv = graph.filter(_.item.evidenceType == EvidenceType.IdentityMatch)
      if idEv.isEmpty then
        add("EVIDENCE_TYPE_MISFIT", "IDENTITY needs IDENTITY_MATCH evidence", None)
      else
        c.researcherIds.foreach { rid =>
          val about = idEv.filter(_.item.subjectIds.contains(rid))
          if about.isEmpty then add("RESEARCHER_NOT_IN_EVIDENCE", rid, None)
          else if !about.exists(_.attr("resolutionOutcome").contains("RESOLVED")) then
            add("IDENTITY_NOT_RESOLVED", rid, None)
        }

  /** The researchers whose identity the resolver accepted with low confidence (a lone
    * single-mention author), from the IDENTITY_MATCH items the model was shown.
    */
  private val lowConfidenceResearchers: Set[String] =
    bundle.graphEvidence.filter(Abstentions.isLowConfidenceIdentity).flatMap(_.subjectIds).toSet

  /** Decision D-03 item 3. An IDENTITY claim about a low-confidence identity (it declares the
    * researcher, or cites an item about the researcher) must not declare the stance CERTAIN
    * (refused: UNSUPPORTED), and is weakened and labelled (PARTIALLY_SUPPORTED) whatever its
    * stance. The answer states the confidence itself, in a sentence composed by code from the
    * bundle. Another claim type about a low-confidence researcher is not weakened: the answer
    * carries the confidence statement next to it.
    */
  private def lowConfidenceChecks(c: SynthClaim, usable: Vector[Ev], add: Add): Unit =
    if lowConfidenceResearchers.nonEmpty && c.claimType == ClaimType.Identity then
      val concerned = (c.researcherIds ++ usable.flatMap(_.item.subjectIds)).toSet
        .intersect(lowConfidenceResearchers)
      if concerned.nonEmpty then
        if c.identityStance.contains(IdentityStance.Certain) then
          add("IDENTITY_CERTAINTY_OVERCLAIM", concerned.toVector.sorted.mkString(","), None)
        add("IDENTITY_LOW_CONFIDENCE", concerned.toVector.sorted.mkString(","), None)

  /** The slots a claim type may use. A slot outside the set is declared in vain and refused, so a
    * typed field cannot carry a claim of another type.
    */
  private def slotChecks(c: SynthClaim, add: Add): Unit =
    val used = Vector(
      "metric" -> c.metric.isDefined,
      "metricVersion" -> c.metricVersion.isDefined,
      "value" -> c.value.isDefined,
      "window" -> c.window.isDefined,
      "baseWindow" -> c.baseWindow.isDefined,
      "researcherIds" -> c.researcherIds.nonEmpty,
      "pathNodes" -> c.pathNodes.nonEmpty,
      "rankPositions" -> c.rankPositions.nonEmpty,
      "hopCount" -> c.hopCount.isDefined,
      "jointCount" -> c.jointCount.isDefined,
      "shortest" -> c.shortest.isDefined,
      "limitationCode" -> c.limitationCode.isDefined,
      "identityStance" -> c.identityStance.isDefined
    ).collect { case (k, true) => k }
    val extra = used.filterNot(SlotsOf(c.claimType).contains)
    if extra.nonEmpty then
      add("DECLARATION_INCONSISTENT", s"${c.claimType.wire} with ${extra.mkString(",")}", None)

  /** The windows the plan asked about that no graph evidence item of the bundle is about. */
  private def uncoveredPlanWindows: Vector[String] =
    backing.planWindows.filterNot(bundleWindows.contains)

  /** True when something records a cut or an incompleteness: the bundle's own items, or the run's
    * build and retrieval report ([[LimitationBacking]]).
    */
  private lazy val recordedIncomplete: Boolean =
    backing.incomplete || LimitationBacking.bundleIncomplete(bundle)

  /** A LIMITATION is a closed code and none is accepted without backing (review m4):
    *   - WINDOW_COVERAGE needs a window the bundle is about;
    *   - WINDOW_NOT_SERVED needs a retrieval outcome that the run does not serve a window, or a
    *     plan window that no evidence item is about;
    *   - VALUE_NOT_COMPUTED needs a cited item that lists a value as not computed;
    *   - SEARCH_HIT_BOUND needs a cited search-bounds item;
    *   - EVIDENCE_INCOMPLETE needs a recorded cut or incompleteness (dropped or withheld items,
    *     budget-limited or uncovered windows, truncated lists, a search that hit a cap);
    *   - CONTEXT_NOT_FACT needs a cited semantic item.
    * The codes other than WINDOW_COVERAGE take no window. A code with no backing is
    * LIMITATION_NOT_IN_EVIDENCE (Unsupported).
    */
  private def limitationChecks(
      c: SynthClaim,
      graph: Vector[Ev],
      semantic: Vector[Ev],
      add: Add
  ): Unit =
    if !missing(c, Vector("limitationCode"), add) then
      c.limitationCode.get match
        case LimitationCode.WindowCoverage =>
          c.window match
            case None => add("MISSING_DECLARATION", "window", None)
            case Some(w) =>
              if !bundleWindows.contains(w.key) then
                add("LIMITATION_WINDOW_NOT_IN_EVIDENCE", w.key, None)
        case code =>
          if c.window.isDefined then
            add("DECLARATION_INCONSISTENT", s"${code.wire} with a window", None)
          val backed = code match
            case LimitationCode.ValueNotComputed =>
              graph.exists(_.attr("notComputed").exists(_.nonEmpty))
            case LimitationCode.SearchHitBound => graph.exists(_.kind == "PATH_SEARCH_BOUNDS")
            case LimitationCode.WindowNotServed =>
              backing.windowNotServed || uncoveredPlanWindows.nonEmpty
            case LimitationCode.EvidenceIncomplete => recordedIncomplete
            case LimitationCode.ContextNotFact => semantic.nonEmpty
            case LimitationCode.WindowCoverage => true
          if !backed then add("LIMITATION_NOT_IN_EVIDENCE", code.wire, None)

  private def contextChecks(semantic: Vector[Ev], add: Add): Unit =
    if semantic.isEmpty then add("CONTEXT_NEEDS_SEMANTIC_EVIDENCE", "", None)
    else add("CONTEXT_IS_DESCRIPTIVE", "", None)

  /** Researcher IDs and path nodes of the claim must be in the cited graph evidence. */
  private def generic(c: SynthClaim, graph: Vector[Ev], add: Add): Unit =
    val have = graph.flatMap(_.ids).toSet
    val declared = (c.researcherIds ++ c.pathNodes).distinct
    val absent = declared.filterNot(have.contains)
    if graph.nonEmpty && absent.nonEmpty then
      add("RESEARCHER_NOT_IN_EVIDENCE", absent.mkString(","), None)

  private def metricGuard(c: SynthClaim, add: Add): Unit =
    if c.claimType != ClaimType.Context && c.claimType != ClaimType.Limitation &&
      c.claimType != ClaimType.Identity
    then
      val shortest = if c.claimType == ClaimType.Path then Set(CM.ShortestPath) else Set.empty[CM]
      val probe = AnswerClaim(
        "probe",
        "probe",
        c.evidenceIds,
        VerificationStatus.Verified,
        None,
        Provenance(
          SourceType.Scholarchain,
          "probe",
          "probe",
          "run:v1:" + "0" * 32,
          RecordKind.AnswerClaim.current,
          None,
          None,
          None,
          None
        )
      )
      MetricGuard.check(probe, c.metric.toSet ++ shortest, bundle) match
        case MetricGuard.Outcome.Rejected(unsupported, _, _, _) =>
          add("METRIC_GUARD_REJECTED", unsupported.map(_.wire).mkString(","), None)
        case _ => ()
end ClaimVerifier

object ClaimVerifier:
  private val MetricSlots = Set("metric", "metricVersion", "value", "window", "researcherIds")

  /** The typed slots each claim type may use (evidence IDs are always allowed). */
  val SlotsOf: Map[ClaimType, Set[String]] = Map(
    ClaimType.Metric -> MetricSlots,
    ClaimType.TeamSize -> MetricSlots,
    ClaimType.Component -> MetricSlots,
    ClaimType.Community -> MetricSlots,
    ClaimType.Bridge -> MetricSlots,
    ClaimType.KCore -> MetricSlots,
    ClaimType.Ranking -> (MetricSlots + "rankPositions"),
    ClaimType.Temporal -> Set("metric", "value", "window", "baseWindow", "researcherIds"),
    ClaimType.Path -> Set("pathNodes", "hopCount", "window", "shortest"),
    ClaimType.NoPathWithinBounds -> Set("pathNodes", "window"),
    ClaimType.NoPathExists -> Set("pathNodes", "window"),
    ClaimType.Identity -> Set("researcherIds", "identityStance"),
    ClaimType.Coauthor -> Set("researcherIds", "window", "jointCount"),
    ClaimType.Context -> Set.empty,
    ClaimType.Limitation -> Set("window", "limitationCode")
  )

  /** The stored `searchOutcome` that proves no path exists (a complete, untruncated exploration of
    * one endpoint's component). The same text as the path finder's constant, repeated here because
    * that one is private to the graph package; a test pins them equal.
    */
  val NoPathExistsOutcome: String = scholarchain.rag.graph.PathFinderAgent.NoPathExistsCode
