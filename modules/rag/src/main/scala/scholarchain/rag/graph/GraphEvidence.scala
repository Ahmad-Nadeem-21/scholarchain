package scholarchain.rag.graph

import scholarchain.core.ids.{CanonicalOrder, ContentHash, EvidenceId, IdSyntax}
import scholarchain.core.model.{
  EvidenceItem,
  EvidenceType,
  Provenance,
  RecordKind,
  SourceType,
  YearWindow
}
import scholarchain.rag.pipeline.RunContext
import scholarchain.storage.dynamodb.EvidenceBundles
import scholarchain.storage.neptune.read.{CoauthorLink, RankedResearcher, WindowMetricsView}

/** Builds the deterministic graph evidence items of the retrieval agents.
  *
  * Every item has a deterministic ID (`EvidenceId.of(type, basis, graphRunId, textHash)`), a
  * deterministic JSON text with a fixed key order, a content hash, `score = None` (graph evidence
  * has no retrieval score), the graph run ID in its provenance, and an `evidenceKind` attribute.
  * The stored values are repeated as string attributes under their stored field names, so a
  * verifier compares a claim with the attribute without parsing the text.
  *
  * Basis strings (the part of the ID that names the subject):
  *   - metric group: `metric:<researcherId>:<window>:<group>`
  *   - zero publications: `metric:<researcherId>:<window>:zero-publications`
  *   - ranking: `ranking:<metric wire>:<window>:<limit>`
  *   - coauthor edge: `edge:<edgeId>:<window>`
  *   - found path: `path:<source>:<target>:<window>`
  *   - path search without a path: `path-search:<source>:<target>:<window>`
  */
private[rag] object GraphEvidence:
  val KindAttribute: String = "evidenceKind"

  object Kind:
    val GraphMetric = "GRAPH_METRIC"
    val ZeroPublications = "ZERO_PUBLICATIONS"
    val CommunityFacts = "COMMUNITY_FACTS"
    val Ranking = "RANKING"
    val CoauthorEdge = "COAUTHOR_EDGE"
    val PathResult = "PATH_RESULT"
    val PathSearchBounds = "PATH_SEARCH_BOUNDS"

  /** One named value: its JSON form and, when it has one, its attribute text. */
  private final case class Fact(name: String, json: ujson.Value, attr: Option[String])

  private def l(name: String, v: Long) = Fact(name, ujson.Num(v.toDouble), Some(v.toString))
  private def d(name: String, v: Double) = Fact(name, ujson.Num(v), Some(v.toString))
  private def s(name: String, v: String) = Fact(name, ujson.Str(v), Some(v))
  private def b(name: String, v: Boolean) = Fact(name, ujson.Bool(v), Some(v.toString))
  private def ss(name: String, v: Vector[String]) =
    Fact(name, ujson.Arr.from(v.map(ujson.Str(_))), Some(v.mkString(",")))
  private def optL(name: String, v: Option[Long]) =
    Fact(name, v.fold[ujson.Value](ujson.Null)(x => ujson.Num(x.toDouble)), v.map(_.toString))
  private def optD(name: String, v: Option[Double]) =
    Fact(name, v.fold[ujson.Value](ujson.Null)(ujson.Num(_)), v.map(_.toString))
  private def optS(name: String, v: Option[String]) =
    Fact(name, v.fold[ujson.Value](ujson.Null)(ujson.Str(_)), v)

  private def windowJson(w: YearWindow): ujson.Value =
    ujson.Obj(
      "startYear" -> ujson.Num(w.startYear.toDouble),
      "endYear" -> ujson.Num(w.endYear.toDouble)
    )

  private def build(
      tpe: EvidenceType,
      basis: String,
      run: RunContext,
      uri: String,
      subjects: Vector[String],
      graphPath: Option[Vector[String]],
      kind: String,
      facts: Vector[Fact],
      extraJson: Vector[(String, ujson.Value)],
      extraAttributes: Vector[(String, String)],
      policyVersion: Option[String]
  ): EvidenceItem =
    val json = ujson.Obj.from(
      Vector[(String, ujson.Value)]("kind" -> kind) ++ facts.map(f => f.name -> f.json) ++
        extraJson ++ Vector[(String, ujson.Value)]("graphRunId" -> run.runId)
    )
    val text = ujson.write(json)
    val hash = ContentHash.of(text)
    val id = EvidenceId.of(tpe, basis, run.runId, Some(hash)).fold(
      m => throw new IllegalStateException(s"cannot derive an evidence ID: $m"),
      identity
    )
    EvidenceItem(
      evidenceId = id,
      evidenceType = tpe,
      workId = None,
      subjectIds = subjects,
      sourceUri = uri,
      chunkId = None,
      graphPath = graphPath,
      score = None,
      text = Some(text),
      textHash = Some(hash),
      attributes = Map(KindAttribute -> kind, "graphRunId" -> run.runId) ++
        facts.flatMap(f => f.attr.map(f.name -> _)) ++ extraAttributes,
      provenance = Provenance(
        SourceType.Scholarchain,
        basis,
        run.snapshot,
        run.runId,
        RecordKind.Evidence.current,
        policyVersion.filter(IdSyntax.isVersionToken),
        None,
        None,
        Some(hash)
      )
    )

  private def uri(run: RunContext, rest: String): String = s"graph:neptune/run/${run.runId}/$rest"

  // ---------------------------------------------------------------- researcher metrics

  def evidenceType(group: MeasureGroup): EvidenceType = group match
    case MeasureGroup.Community => EvidenceType.Community
    case _ => EvidenceType.Metric

  /** The stored values of a group for one researcher and window. Optional values that the run did
    * not produce are null in the text, absent from the attributes, and listed in `notComputed`:
    * "not computed", never 0.
    */
  def metric(
      run: RunContext,
      researcherId: String,
      m: WindowMetricsView,
      group: MeasureGroup
  ): EvidenceItem =
    val values: Vector[Fact] = group match
      case MeasureGroup.Collaboration =>
        Vector(
          l("publicationCount", m.publicationCount),
          l("distinctCoauthorCount", m.distinctCoauthorCount),
          l("totalCoauthorOccurrences", m.totalCoauthorOccurrences),
          d("averageCoauthorsPerPaper", m.averageCoauthorsPerPaper),
          l("maximumCoauthorsOnOnePaper", m.maximumCoauthorsOnOnePaper),
          d("weightedDegree", m.weightedDegree)
        )
      case MeasureGroup.MaximumTeam =>
        Vector(
          l("maximumCoauthorsOnOnePaper", m.maximumCoauthorsOnOnePaper),
          l("maximumTeamWorkCount", m.maximumTeamWorkCount),
          l("oversizeWorkCount", m.oversizeWorkCount),
          ss("maximumTeamWorkIds", m.maximumTeamWorkIds)
        )
      case MeasureGroup.Component =>
        Vector(
          s("componentId", m.componentId),
          l("componentSize", m.componentSize),
          b("inLargestComponent", m.inLargestComponent)
        )
      case MeasureGroup.Community =>
        Vector(
          optS("communityId", m.communityId),
          optL("communitySize", m.communitySize),
          l("crossCommunityDegree", m.crossCommunityDegree),
          l("crossCommunityWeight", m.crossCommunityWeight),
          l("otherCommunitiesConnected", m.otherCommunitiesConnected)
        )
      case MeasureGroup.Structure =>
        Vector(
          optD("bridgeScore", m.bridgeScore),
          optS("bridgeMethod", m.bridgeMethod),
          optL("coreness", m.coreness)
        )
    val notComputed = values.filter(f => f.json == ujson.Null).map(_.name)
    // the cross-community values are stored for every researcher; without a community assignment
    // they have no meaning, and the text says so rather than presenting them as a measure
    val communityMissing = group == MeasureGroup.Community && m.communityId.isEmpty
    val tpe = evidenceType(group)
    val kind = if group == MeasureGroup.Community then Kind.CommunityFacts else Kind.GraphMetric
    build(
      tpe,
      s"metric:$researcherId:${m.window.key}:${group.wire}",
      run,
      uri(run, s"researcher/$researcherId/window/${m.window.key}/${group.wire}"),
      Vector(researcherId),
      None,
      kind,
      Vector(s("measureGroup", group.wire), s("researcherId", researcherId)) ++
        Vector(Fact("window", windowJson(m.window), Some(m.window.key))) ++
        Vector(s("metricVersion", m.metricVersion)) ++ values,
      Vector(
        "notComputed" -> ujson.Arr.from(notComputed.map(ujson.Str(_))),
        "communityAssignmentComputed" -> ujson.Bool(!communityMissing)
      ),
      Vector("notComputed" -> notComputed.mkString(",")) ++
        (if group == MeasureGroup.Community then
           Vector("communityAssignmentComputed" -> (!communityMissing).toString)
         else Vector.empty),
      Some(m.metricVersion)
    )

  /** The statement that a served window holds no metrics row for the researcher: P = 0 in the
    * current run, as the read port documents. No metric version is stored for it, so none is set.
    */
  def zeroPublications(run: RunContext, researcherId: String, window: YearWindow): EvidenceItem =
    build(
      EvidenceType.Metric,
      s"metric:$researcherId:${window.key}:zero-publications",
      run,
      uri(run, s"researcher/$researcherId/window/${window.key}/zero-publications"),
      Vector(researcherId),
      None,
      Kind.ZeroPublications,
      Vector(
        s("measureGroup", "zero-publications"),
        s("researcherId", researcherId),
        Fact("window", windowJson(window), Some(window.key)),
        l("publicationCount", 0L),
        s(
          "basis",
          "the window is served and the researcher has no metrics row in it; Spark writes a row only for researchers with at least one publication in the window"
        )
      ),
      Vector.empty,
      Vector.empty,
      None
    )

  // ---------------------------------------------------------------- ranking

  def ranking(
      run: RunContext,
      metricWire: String,
      symbol: Option[String],
      window: YearWindow,
      limit: Int,
      rows: Vector[RankedResearcher],
      truncated: Boolean
  ): EvidenceItem =
    val versions = rows.map(_.metricVersion).distinct.sorted
    val rowJson = rows.map { r =>
      ujson.Obj(
        "position" -> ujson.Num(r.position.toDouble),
        "researcherId" -> r.researcherId,
        "displayName" -> r.displayName,
        "value" -> ujson.Num(r.value),
        "metricVersion" -> r.metricVersion,
        "bridgeMethod" -> r.bridgeMethod.fold[ujson.Value](ujson.Null)(ujson.Str(_))
      ): ujson.Value
    }
    build(
      EvidenceType.Metric,
      s"ranking:$metricWire:${window.key}:$limit",
      run,
      uri(run, s"ranking/$metricWire/window/${window.key}/limit/$limit"),
      // a stored item lists at most MaxSubjectIds subjects; every row (with its ID) is in the text
      rows.map(_.researcherId).take(EvidenceBundles.Bounds.MaxSubjectIds),
      None,
      Kind.Ranking,
      Vector(
        s("metric", metricWire),
        optS("symbol", symbol),
        Fact("window", windowJson(window), Some(window.key)),
        l("limit", limit.toLong),
        b("truncated", truncated),
        l("rowCount", rows.size.toLong),
        ss("metricVersions", versions)
      ) ++ (if versions.size == 1 then Vector(s("metricVersion", versions.head)) else Vector.empty),
      Vector("rows" -> ujson.Arr.from(rowJson)),
      Vector.empty,
      Option.when(versions.size == 1)(versions.head)
    )

  // ---------------------------------------------------------------- edges and paths

  /** The COAUTHOR_EDGE item of a stored edge. The text depends only on the edge (not on how it was
    * found), so a direct-coauthor list and a path citing the same edge share one evidence ID.
    */
  def edge(
      run: RunContext,
      aId: String,
      bId: String,
      link: CoauthorLink
  ): EvidenceItem =
    val (a, b) = CanonicalOrder.pair(aId, bId).fold(_ => (aId, bId), identity)
    build(
      EvidenceType.CoauthorEdge,
      s"edge:${link.edgeId}:${link.window.key}",
      run,
      uri(run, s"edge/${link.edgeId}"),
      Vector(a, b),
      None,
      Kind.CoauthorEdge,
      Vector(
        s("edgeId", link.edgeId),
        s("researcherA", a),
        s("researcherB", b),
        Fact("window", windowJson(link.window), Some(link.window.key)),
        l("jointPublicationCount", link.jointPublicationCount),
        l("firstCollaborationYear", link.firstCollaborationYear.toLong),
        l("lastCollaborationYear", link.lastCollaborationYear.toLong),
        s("policyVersion", link.policyVersion),
        ss("representativeWorkIds", link.representativeWorkIds),
        s("evidenceTable", link.evidence.table),
        s("evidenceKey", link.evidence.key)
      ),
      Vector.empty,
      Vector.empty,
      Some(link.policyVersion)
    )

  /** The search bounds as facts. All of them are in the item text; only the ones a verifier or an
    * answer needs to state the bounds are also attributes, because a stored evidence item carries
    * at most `EvidenceBundles.Bounds.MaxAttributes` attributes (16) and a path item has nine more
    * of its own. The rest (call counters, visited counts, elapsed time) are read from the text.
    */
  private def boundsFacts(x: SearchBounds): Vector[Fact] =
    def textOnly(f: Fact): Fact = f.copy(attr = None)
    Vector(
      Fact("window", windowJson(x.window), Some(x.window.key)),
      l("maxDepth", x.maxDepth.toLong),
      l("perHopLimit", x.perHopLimit.toLong),
      l("callBudget", x.callBudget.toLong),
      textOnly(l("searchCallLimit", x.searchCallLimit.toLong)),
      textOnly(l("stageTimeoutMs", x.stageTimeoutMs)),
      l("searchCalls", x.searchCalls.toLong),
      textOnly(l("verificationCalls", x.verificationCalls.toLong)),
      textOnly(l("depthFromSource", x.depthFromSource.toLong)),
      textOnly(l("depthFromTarget", x.depthFromTarget.toLong)),
      textOnly(l("visitedFromSource", x.visitedFromSource.toLong)),
      textOnly(l("visitedFromTarget", x.visitedFromTarget.toLong)),
      l("truncatedExpansions", x.truncatedExpansions.toLong),
      ss("capsHit", x.capsHit.map(_.wire)),
      textOnly(l("elapsedMs", x.elapsedMs))
    )

  /** The GRAPH_PATH item of a found path: `graphPath` is the node list, `pathFound = true`. The hop
    * IDs are the COAUTHOR_EDGE items (cited in `hopEvidenceIds`).
    */
  def foundPath(
      run: RunContext,
      nodes: Vector[String],
      hops: Vector[PathHop],
      shortestGuaranteed: Boolean,
      bounds: SearchBounds
  ): EvidenceItem =
    val source = nodes.head
    val target = nodes.last
    build(
      EvidenceType.GraphPath,
      s"path:$source:$target:${bounds.window.key}",
      run,
      uri(run, s"path/$source/$target/window/${bounds.window.key}"),
      Vector(source, target),
      Some(nodes),
      Kind.PathResult,
      Vector(
        b("pathFound", true),
        s("sourceId", source),
        s("targetId", target),
        l("hopCount", hops.size.toLong),
        b("shortestGuaranteed", shortestGuaranteed),
        ss("hopEvidenceIds", hops.map(_.evidenceId)),
        ss("edgeIds", hops.map(_.edgeId))
      ) ++ boundsFacts(bounds),
      Vector(
        "hops" -> ujson.Arr.from(hops.map { h =>
          ujson.Obj(
            "fromId" -> h.fromId,
            "toId" -> h.toId,
            "researcherA" -> h.researcherA,
            "researcherB" -> h.researcherB,
            "edgeId" -> h.edgeId,
            "jointPublicationCount" -> ujson.Num(h.jointPublicationCount.toDouble),
            "firstCollaborationYear" -> ujson.Num(h.firstCollaborationYear.toDouble),
            "lastCollaborationYear" -> ujson.Num(h.lastCollaborationYear.toDouble),
            "representativeWorkIds" -> ujson.Arr.from(h.representativeWorkIds.map(ujson.Str(_))),
            "evidenceTable" -> h.evidence.table,
            "evidenceKey" -> h.evidence.key,
            "policyVersion" -> h.policyVersion,
            "graphRunId" -> h.graphRunId,
            "hopEvidenceId" -> h.evidenceId
          ): ujson.Value
        })
      ),
      Vector.empty,
      None
    )

  /** The record of a path search that found no path: its bounds and the caps it hit. `graphPath` is
    * the searched pair (a GRAPH_PATH item needs two nodes), and `pathFound = false` with
    * `evidenceKind = PATH_SEARCH_BOUNDS` mark it: it supports no hop claim. `proven` is true only
    * for a complete, untruncated exploration of one endpoint's component.
    */
  def searchBounds(
      run: RunContext,
      source: String,
      target: String,
      bounds: SearchBounds,
      outcome: String,
      exhaustedEndpoint: Option[String]
  ): EvidenceItem =
    build(
      EvidenceType.GraphPath,
      s"path-search:$source:$target:${bounds.window.key}",
      run,
      uri(run, s"path-search/$source/$target/window/${bounds.window.key}"),
      Vector(source, target),
      Some(Vector(source, target)),
      Kind.PathSearchBounds,
      Vector(
        b("pathFound", false),
        s("sourceId", source),
        s("targetId", target),
        s("searchOutcome", outcome),
        optS("exhaustedEndpoint", exhaustedEndpoint)
      ) ++ boundsFacts(bounds),
      Vector.empty,
      Vector.empty,
      None
    )
end GraphEvidence
