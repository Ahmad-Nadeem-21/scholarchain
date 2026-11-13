package scholarchain.storage.neptune

import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer
import scala.util.control.NonFatal

import upickle.default.Reader

import scholarchain.core.ids.{CoauthorEdgeId, GraphEdgeId, MentionId, ResearcherId, RunId, WorkId}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{
  CanonicalResearcher,
  CoauthorEdge,
  EdgeType,
  Institution,
  MatchOutcome,
  NodeType,
  Provenance,
  ResearcherMetrics,
  RecordKind,
  SourceType,
  Topic,
  Venue
}
import scholarchain.core.validation.{Checks, ValidationError, Validator}
import scholarchain.core.validation.Validators.given
import scholarchain.storage.StorageError
import scholarchain.storage.manifest.JsonFields
import scholarchain.storage.neptune.PropValue.*
import scholarchain.storage.s3.{ObjectStoreRules, S3Location}

/** The decoded and cross-checked content of one run, ready to compare with a target.
  *
  * @param windows
  *   the distinct window keys of the loaded researcher metrics, sorted
  * @param rowCounts
  *   rows read per loaded table, in manifest order
  */
final case class DecodedGraph(
    nodes: Vector[GraphNodeRecord],
    edges: Vector[GraphEdgeRecord],
    windows: Vector[String],
    rowCounts: Vector[(String, Long)]
):
  /** The window set the run's current-run pointer holds ([[RunPointer]]): the windows of the
    * researcher metrics and of the COAUTHORED_WITH edges, sorted and distinct.
    */
  def pointerWindows: Vector[String] =
    (windows ++ edges.filter(_.edgeType == EdgeType.CoauthoredWith).flatMap(
      _.properties.get("window").collect { case Text(w) => w }
    )).distinct.sorted

/** Bounds of the decoder (code constants, D-12 item 4: revisit in Phase 12). */
object GraphDecodeLimits:
  /** Researcher metrics become per-window node properties (up to 23 per window: 18 always present,
    * counting the present list and the window's run ID, and 5 optional, see
    * [[GraphColumnContract.ResearcherMetrics]]). More windows than this make a Researcher node too
    * wide for a bounded runtime lookup and are refused. The same number bounds the window set of
    * the current-run pointer, which is what the read side counts (windows of older runs are not
    * served and not counted).
    */
  val MaxMetricWindows: Int = 32

  /** A relationship property holds at most this many evidence IDs inline. The complete list stays
    * in the Spark table that `evidenceTable` and `evidenceKey` point to.
    */
  val MaxInlineEvidenceIds: Int = 20

  /** At most this many problems are reported; the rest are counted. */
  val MaxProblems: Int = 100

  /** Longest string property the loader accepts. */
  val MaxTextChars: Int = 8192

private[neptune] final class Problems(max: Int):
  private val buf = ArrayBuffer.empty[String]
  private var dropped = 0L
  def add(p: String): Unit = if buf.size < max then buf += p else dropped += 1
  def addAll(ps: Iterable[String]): Unit = ps.foreach(add)
  def isEmpty: Boolean = buf.isEmpty
  def result: Vector[String] =
    buf.toVector ++ (if dropped > 0 then Vector(s"... and $dropped more problem(s)")
                     else Vector.empty)

/** Turns the rows of a Spark `neptune` manifest into typed node and relationship records and checks
  * them against each other. Every rule here refuses the whole run (`StorageError.Invalid`) and
  * reports every problem found (up to [[GraphDecodeLimits.MaxProblems]]); nothing is defaulted,
  * repaired or dropped.
  *
  * Per row, first the column gate ([[GraphColumnContract.gate]]): a column the contract does not
  * list, a missing column and a null in a non-nullable column refuse the row before it is decoded.
  * Then:
  *   - core records (researchers, venues, institutions, topics, coauthor edges, researcher metrics)
  *     go through the core wire codec and its validator, so their ID, ordering, window, count and
  *     provenance rules are core's, not restated; columns the core record does not have are taken
  *     out first ([[GraphColumnContract.coreRow]]) and read here with strict field readers;
  *   - Spark-local rows (canonical works, author mentions, the non-coauthor relationships) are
  *     decoded field by field with the same strictness;
  *   - rows Spark derives (researchers, works, the five relationship tables, coauthor edges,
  *     metrics) must carry this run's provenance: `scholarchain` as source, the manifest's run ID,
  *     and the run's snapshot label. Pass-through rows (author mentions, venues, institutions,
  *     topics) keep their upstream provenance. The read side serves Researcher nodes and
  *     COAUTHORED_WITH edges only when their `prov_runId` is the current run (D-32), which is why a
  *     derived record that a run produces is always written with that run's `prov_runId`, even when
  *     nothing else about it changed.
  *
  * Across rows: node IDs are unique among all node tables, relationship IDs among all relationship
  * tables; every relationship endpoint is a loaded node of the right type; every COAUTHORED_WITH
  * edge joins two loaded Researcher nodes and cites only loaded Work nodes; every metrics row names
  * a loaded Researcher and its (researcher, window) is unique and cites only loaded Work nodes as
  * the works behind its maximum team size; a table's row count equals the manifest's `rowCount`.
  * The columns that are read but not stored are cross-checked against the stored data (D-31):
  *   - C1: a mention's `researcherId` is the end of its one RESOLVES_TO relationship;
  *   - C2: a researcher's `mentionCount` equals each of its mentions' `clusterSize` and the number
  *     of mentions that resolve to it; its `mentionIds` are distinct valid mention IDs, as many as
  *     `mentionCount`, and exactly the mentions whose RESOLVES_TO ends at the researcher;
  *   - C4: a mention's `matchOutcome`, `resolutionStatus` and `confidence` equal those on its
  *     RESOLVES_TO relationship;
  *   - C5: a mention's `mentionSource` equals its provenance source dataset;
  *   - C6: `identityStatus`, `mentionCount`, `clusterSize` and `resolutionStatus` follow Spark's
  *     documented rule (LINKED exactly when more than one mention shares the researcher);
  *   - C7: the range rules of the per-window metrics (see [[metricsRow]]).
  *
  * The IDs are the Spark/core IDs, used verbatim: nothing here derives or recomputes an ID.
  */
final class GraphRunDecoder(runId: String, snapshot: String):
  import GraphDecodeLimits.*

  private val DerivedSource = SourceType.Scholarchain

  def decode(
      manifest: NeptuneLoadManifest,
      root: S3Location,
      source: GraphRowSource
  ): Either[StorageError, DecodedGraph] =
    val problems = new Problems(MaxProblems)
    val rowCounts = ArrayBuffer.empty[(String, Long)]
    val read = mutable.LinkedHashMap.empty[NeptuneTableSpec, Vector[ujson.Obj]]
    var failure: Option[StorageError] = None
    manifest.loadedTables.foreach { nt =>
      if failure.isEmpty then
        source.rows(root, nt.table) match
          case Left(e) => failure = Some(e)
          case Right(rows) =>
            if rows.size.toLong != nt.table.rowCount then
              problems.add(
                s"${nt.spec.name}: read ${rows.size} row(s) but the manifest says ${nt.table.rowCount}"
              )
            rowCounts += (nt.spec.name -> rows.size.toLong)
            read(nt.spec) = rows
    }
    failure match
      case Some(e) => Left(e)
      case None =>
        val result = build(root, manifest.coauthorSupport.table.path, read.toMap, problems)
        if problems.isEmpty then Right(result.copy(rowCounts = rowCounts.toVector))
        else Left(StorageError.Invalid("load-manifests/neptune.json tables", problems.result))

  // ------------------------------------------------------------------ building

  private def build(
      root: S3Location,
      supportPath: String,
      read: Map[NeptuneTableSpec, Vector[ujson.Obj]],
      p: Problems
  ): DecodedGraph =
    def rows(spec: NeptuneTableSpec) = read.getOrElse(spec, Vector.empty)

    val decodedResearchers =
      decodeAll(NeptuneTables.Researchers, rows(NeptuneTables.Researchers), p)(researcherNode)
    val researchers = decodedResearchers.map(_.node)
    val works = decodeAll(NeptuneTables.Works, rows(NeptuneTables.Works), p)(workNode)
    val decodedMentions =
      decodeAll(NeptuneTables.AuthorMentions, rows(NeptuneTables.AuthorMentions), p)(mentionNode)
    val mentions = decodedMentions.map(_.node)
    val venues = decodeAll(NeptuneTables.Venues, rows(NeptuneTables.Venues), p)(venueNode)
    val institutions =
      decodeAll(NeptuneTables.Institutions, rows(NeptuneTables.Institutions), p)(institutionNode)
    val topics = decodeAll(NeptuneTables.Topics, rows(NeptuneTables.Topics), p)(topicNode)

    def edgesOf(spec: NeptuneTableSpec, type_ : EdgeType) =
      val uri = root.child(spec.name).map(_.uri).getOrElse(s"${root.uri}/${spec.name}")
      decodeAll(spec, rows(spec), p)((row, path, q) => relationship(type_, uri)(row, path, q))
    val authored = edgesOf(NeptuneTables.Authored, EdgeType.Authored)
    val resolves = edgesOf(NeptuneTables.ResolvesTo, EdgeType.ResolvesTo)
    val published = edgesOf(NeptuneTables.PublishedIn, EdgeType.PublishedIn)
    val hasTopic = edgesOf(NeptuneTables.HasTopic, EdgeType.HasTopic)
    val affiliated = edgesOf(NeptuneTables.AffiliatedWith, EdgeType.AffiliatedWith)

    // the evidence pointer comes from the manifest's own entry for the support table
    val supportUri = root.child(supportPath).map(_.uri).getOrElse(s"${root.uri}/$supportPath")
    val coauthor = decodeAll(NeptuneTables.Coauthor, rows(NeptuneTables.Coauthor), p)(
      (row, path, q) => coauthorEdge(supportUri)(row, path, q)
    )
    val metrics =
      decodeAll(NeptuneTables.ResearcherMetrics, rows(NeptuneTables.ResearcherMetrics), p)(
        metricsRow
      )

    // ---- node IDs unique across every node table
    val baseNodes = researchers ++ works ++ mentions ++ venues ++ institutions ++ topics
    duplicates(baseNodes.map(_.id)).foreach(d =>
      p.add(s"node ID ${ObjectStoreRules.show(d)} appears more than once")
    )
    val idsOf: Map[NodeType, Set[String]] =
      baseNodes.groupBy(_.nodeType).map((k, v) => k -> v.map(_.id).toSet)
    def ids(t: NodeType): Set[String] = idsOf.getOrElse(t, Set.empty)

    // ---- relationships: unique IDs, endpoints of the right type
    val allEdges = authored ++ resolves ++ published ++ hasTopic ++ affiliated ++ coauthor
    duplicates(allEdges.map(_.id)).foreach(d =>
      p.add(s"relationship ID ${ObjectStoreRules.show(d)} appears more than once")
    )
    allEdges.foreach { e =>
      val (fromT, toT) = EndpointTypes(e.edgeType)
      if !ids(fromT).contains(e.fromId) then
        p.add(
          s"${e.edgeType.wire} ${ObjectStoreRules.show(e.id)}: start ${ObjectStoreRules.show(e.fromId)} is not a loaded ${fromT.wire} node"
        )
      if !ids(toT).contains(e.toId) then
        p.add(
          s"${e.edgeType.wire} ${ObjectStoreRules.show(e.id)}: end ${ObjectStoreRules.show(e.toId)} is not a loaded ${toT.wire} node"
        )
    }
    // ---- coauthor evidence must be traceable to loaded works
    coauthor.foreach { e =>
      e.properties.get("representativeWorkIdsJson").foreach {
        case Text(js) =>
          val missing =
            scala.util.Try(ujson.read(js).arr.map(_.str).toVector).getOrElse(Vector.empty)
              .filterNot(ids(NodeType.Work).contains)
          if missing.nonEmpty then
            p.add(
              s"COAUTHORED_WITH ${ObjectStoreRules.show(e.id)}: evidence work(s) " +
                s"${missing.take(3).map(ObjectStoreRules.show).mkString(", ")} are not loaded Work nodes"
            )
        case _ => ()
      }
    }

    // ---- columns that are read but not stored must agree with what is stored (C1, C2, C4, C6)
    mentionChecks(decodedMentions.map(_.facts), decodedResearchers, resolves, p)

    // ---- metrics merge into Researcher nodes
    val windows = metrics.map(_.window).distinct.sorted
    // the works behind a researcher's maximum team size must be loaded Work nodes (D3)
    metrics.foreach { m =>
      val missing = m.workIds.filterNot(ids(NodeType.Work).contains)
      if missing.nonEmpty then
        p.add(
          s"researcher metrics ${ObjectStoreRules.show(m.researcherId)} window ${m.window}: " +
            s"maximum-team work(s) ${missing.take(3).map(ObjectStoreRules.show).mkString(", ")} " +
            "are not loaded Work nodes"
        )
    }
    if windows.size > MaxMetricWindows then
      p.add(s"researcher metrics span ${windows.size} windows, over the limit of $MaxMetricWindows")
    else
      // the current-run pointer holds the windows of the metrics and of the coauthor edges
      val served = (windows ++ coauthor.flatMap(_.properties.get("window").collect {
        case Text(w) => w
      })).distinct
      if served.size > MaxMetricWindows then
        p.add(
          s"researcher metrics and coauthor edges span ${served.size} windows, over the limit of $MaxMetricWindows"
        )
    duplicates(metrics.map(m => s"${m.researcherId}|${m.window}")).foreach(d =>
      p.add(s"researcher metrics repeat (researcher|window) ${ObjectStoreRules.show(d)}")
    )
    val byResearcher = metrics.groupBy(_.researcherId)
    byResearcher.keys.toVector.sorted.foreach { rid =>
      if !ids(NodeType.Researcher).contains(rid) then
        p.add(
          s"researcher metrics name ${ObjectStoreRules.show(rid)}, which is not a loaded Researcher node"
        )
    }
    val researchersWithMetrics = researchers.map { n =>
      val extra = byResearcher.getOrElse(n.id, Vector.empty).flatMap(_.props)
      val names = extra.map(_._1)
      if names.distinct.size != names.size then n // duplicate window already reported
      else n.copy(properties = n.properties ++ extra)
    }

    DecodedGraph(
      nodes = researchersWithMetrics ++ works ++ mentions ++ venues ++ institutions ++ topics,
      edges = allEdges,
      windows = windows,
      rowCounts = Vector.empty
    )

  private val EndpointTypes: Map[EdgeType, (NodeType, NodeType)] = Map(
    EdgeType.Authored -> (NodeType.Researcher -> NodeType.Work),
    EdgeType.ResolvesTo -> (NodeType.AuthorMention -> NodeType.Researcher),
    EdgeType.PublishedIn -> (NodeType.Work -> NodeType.Venue),
    EdgeType.HasTopic -> (NodeType.Work -> NodeType.Topic),
    EdgeType.AffiliatedWith -> (NodeType.Researcher -> NodeType.Institution),
    EdgeType.CoauthoredWith -> (NodeType.Researcher -> NodeType.Researcher)
  )

  private def duplicates(xs: Vector[String]): Vector[String] =
    xs.groupBy(identity).collect { case (k, v) if v.size > 1 => k }.toVector.sorted

  /** Decodes every row of a table; a row that fails adds its problems and is skipped. Each row
    * passes the column gate first: a row the gate refuses is not decoded, so its problems are only
    * the contract ones.
    */
  private[neptune] def decodeAll[A](
      spec: NeptuneTableSpec,
      rows: Vector[ujson.Obj],
      p: Problems,
      offset: Long = 0L
  )(
      one: (ujson.Obj, String, Problems) => Option[A]
  ): Vector[A] =
    val table = GraphColumnContract.of(spec)
    rows.zipWithIndex.flatMap { (row, i0) =>
      val i = offset + i0
      val local = new Problems(MaxProblems)
      val path = s"${spec.name}[$i]"
      GraphColumnContract.gate(table, row, path) match
        case gated if gated.nonEmpty =>
          gated.foreach(local.add)
          p.addAll(local.result)
          None
        case _ =>
          val got = one(row, path, local)
          p.addAll(local.result)
          if local.isEmpty then got else None
    }

  // ------------------------------------------------------------------ provenance

  private def provProps(pv: Provenance): Vector[(String, PropValue)] =
    Vector(
      "prov_sourceDataset" -> Text(pv.sourceDataset.wire),
      "prov_sourceRecordId" -> Text(pv.sourceRecordId),
      "prov_snapshot" -> Text(pv.snapshot),
      "prov_runId" -> Text(pv.runId),
      "prov_schemaVersion" -> Text(pv.schemaVersion)
    ) ++ pv.policyVersion.map("prov_policyVersion" -> Text(_)) ++
      pv.promptVersion.map("prov_promptVersion" -> Text(_)) ++
      pv.modelVersion.map("prov_modelVersion" -> Text(_)) ++
      pv.contentHash.map("prov_contentHash" -> Text(_))

  /** Spark derived this row in this run: its provenance must say so. `schema` pins the row's own
    * schema version when it is a Spark-local one.
    */
  private def derivedProblems(
      path: String,
      pv: Provenance,
      schema: Option[String]
  ): Vector[String] =
    (if pv.sourceDataset != DerivedSource then
       Vector(s"$path.provenance.sourceDataset: must be ${DerivedSource.wire} for a derived row")
     else Vector.empty) ++
      (if pv.runId != runId then
         Vector(s"$path.provenance.runId: ${ObjectStoreRules.show(pv.runId)} is not this run")
       else Vector.empty) ++
      (if pv.snapshot != snapshot then
         Vector(
           s"$path.provenance.snapshot: ${ObjectStoreRules.show(pv.snapshot)} is not the run snapshot"
         )
       else Vector.empty) ++
      schema.filter(_ != pv.schemaVersion).map(s =>
        s"$path.provenance.schemaVersion: ${ObjectStoreRules.show(pv.schemaVersion)} is not $s"
      )

  /** Structure of a Spark-local provenance struct (core's per-kind check does not know it). */
  private def readProvenance(f: JsonFields, path: String, name: String): Option[Provenance] =
    f.obj(name).flatMap { o =>
      try
        val pv = upickle.default.read[Provenance](o)
        val errs =
          Checks.nonBlank(s"$path.$name.sourceRecordId", pv.sourceRecordId) ++
            Checks.nonBlank(s"$path.$name.snapshot", pv.snapshot) ++
            Checks.id(s"$path.$name.runId", pv.runId, RunId.isValid, "run ID") ++
            Checks.nonBlank(s"$path.$name.schemaVersion", pv.schemaVersion) ++
            pv.contentHash.toVector.flatMap(Checks.contentHash(s"$path.$name.contentHash", _))
        f.problems ++= errs.map(_.toString)
        if errs.isEmpty then Some(pv) else None
      catch
        case NonFatal(e) =>
          f.problems += s"$path.$name: ${ObjectStoreRules.show(Option(e.getMessage).getOrElse("malformed provenance"))}"
          None
    }

  private def props(entries: Seq[(String, PropValue)], path: String, q: Problems) =
    val long = entries.collect { case (k, Text(v)) if v.length > MaxTextChars => k }
    val ctrl = entries.collect { case (k, Text(v)) if v.exists(badChar) => k }
    long.foreach(k => q.add(s"$path.$k: text is longer than $MaxTextChars characters"))
    ctrl.foreach(k => q.add(s"$path.$k: text holds a control character"))
    GraphProps.of(entries) match
      case Right(m) => if long.isEmpty && ctrl.isEmpty then Some(m) else None
      case Left(e) => q.add(s"$path: ${e.message}"); None

  /** A control character other than tab, line feed and carriage return cannot be loaded as CSV. */
  private def badChar(c: Char): Boolean =
    (c < ' ' && c != '\t' && c != '\n' && c != '\r') || c == '\u007f'

  private def coreProblems[A](errs: Vector[ValidationError], path: String, q: Problems): Option[A] =
    errs.foreach(e => q.add(s"$path${e.toString.stripPrefix("$")}"))
    None

  /** Core decode of one row. Only the columns of the core record go in; the contract names the
    * others, and the caller reads them itself.
    */
  private def core[A: Reader: Validator](
      row: ujson.Obj,
      path: String,
      q: Problems,
      table: TableColumns
  ): Option[A] =
    val cleaned = GraphColumnContract.coreRow(table, row)
    WireCodec.decodeValue[A](cleaned) match
      case Right(a) => Some(a)
      case Left(errs) => coreProblems(errs, path, q)

  private def anchored(path: String, field: String, id: String, q: Problems): Unit =
    if !ResearcherId.isAnchored(id) then
      q.add(s"$path.$field: ${ObjectStoreRules.show(id)} is not a scr:v2 researcher ID")

  // ------------------------------------------------------------------ nodes

  /** A researcher node and the `mentionIds` column, which is read and checked but not stored. */
  private[neptune] final case class DecodedResearcher(
      node: GraphNodeRecord,
      mentionIds: Vector[String]
  )

  private[neptune] def researcherNode(
      row: ujson.Obj,
      path: String,
      q: Problems
  ): Option[DecodedResearcher] =
    val f = new JsonFields(row, path)
    val status = f.str("identityStatus")
    val count = f.nonNegativeLong("mentionCount")
    val sources = f.strings("sourceDatasets")
    val mentionIds = f.strings("mentionIds")
    val clean = f.problems.isEmpty
    q.addAll(f.problems)
    if clean && count < 1 then q.add(s"$path.mentionCount: must be at least 1")
    // m1: a strict list of distinct valid mention IDs, as many as mentionCount (the set is
    // compared with the resolving mentions once all tables are read)
    if clean then
      mentionIds.filterNot(MentionId.isValid).take(3).foreach(m =>
        q.add(s"$path.mentionIds: malformed mention ID ${ObjectStoreRules.show(m)}")
      )
      if mentionIds.distinct.size != mentionIds.size then
        q.add(s"$path.mentionIds: duplicate mention IDs")
      if mentionIds.size.toLong != count then
        q.add(s"$path.mentionIds: ${mentionIds.size} mention ID(s) but mentionCount is $count")
    if status.nonEmpty && !GraphColumnContract.IdentityStatuses.contains(status) then
      q.add(s"$path.identityStatus: unknown status ${ObjectStoreRules.show(status)}")
    if clean then
      GraphColumnContract.checkSourceDatasets(sources).foreach(m =>
        q.add(s"$path.sourceDatasets: $m")
      )
    core[CanonicalResearcher](row, path, q, GraphColumnContract.Researchers).flatMap { r =>
      anchored(path, "researcherId", r.researcherId, q)
      derivedProblems(path, r.provenance, None).foreach(q.add)
      val ext =
        if r.externalIds.isEmpty then Vector.empty
        else
          Vector(
            "externalIdsJson" -> Text(
              ujson.write(ujson.Obj.from(r.externalIds.toVector.sortBy(_._1).map((k, v) =>
                k -> ujson.Str(v)
              )))
            )
          )
      props(
        Vector[(String, PropValue)](
          "displayName" -> Text(r.displayName),
          "identityPolicyVersion" -> Text(r.identityPolicyVersion),
          "mentionCount" -> Whole(count),
          "identityStatus" -> Text(status),
          "sourceDatasetsJson" -> Text(GraphColumnContract.sourceDatasetsJson(sources))
        ) ++ ext ++ provProps(r.provenance),
        path,
        q
      ).map(p =>
        DecodedResearcher(GraphNodeRecord(NodeType.Researcher, r.researcherId, p), mentionIds)
      )
    }

  private[neptune] def workNode(
      row: ujson.Obj,
      path: String,
      q: Problems
  ): Option[GraphNodeRecord] =
    val f = new JsonFields(row, path)
    val id = f.str("canonicalWorkId")
    val title = f.str("title")
    val normalized = f.str("normalizedTitle")
    val year = f.optWholeInt("year")
    val fromOther = f.bool("yearFromOtherMember")
    val recordType = f.optStr("recordType")
    f.optStr("venueId") // carried by PUBLISHED_IN, not duplicated as a property
    val venueName = f.optStr("venueName")
    val doi = f.optStr("doi")
    val arxiv = f.optStr("arxivId")
    val members = f.strings("memberWorkIds")
    val memberCount = f.nonNegativeLong("memberCount")
    val sources = f.strings("sourceDatasets")
    f.strings("topicIds")
    val primaryMentions = f.nonNegativeLong("primaryMentionCount")
    f.obj("primaryProvenance")
    val pv = readProvenance(f, path, "provenance")
    val clean = f.problems.isEmpty
    q.addAll(f.problems)
    if clean then
      GraphColumnContract.checkSourceDatasets(sources).foreach(m =>
        q.add(s"$path.sourceDatasets: $m")
      )
    if id.nonEmpty && !WorkId.isValid(id) then
      q.add(s"$path.canonicalWorkId: malformed work ID ${ObjectStoreRules.show(id)}")
    year.filterNot(y => y >= 1000 && y <= 9999).foreach(y =>
      q.add(s"$path.year: $y is not a four-digit year")
    )
    if memberCount < 1 || memberCount != members.size.toLong then
      q.add(s"$path.memberCount: $memberCount does not match memberWorkIds (${members.size})")
    pv.foreach(derivedProblems(path, _, Some("spark-canonical-work-v1")).foreach(q.add))
    if !q.isEmpty then None
    else
      props(
        Vector[(String, PropValue)](
          "title" -> Text(title),
          "normalizedTitle" -> Text(normalized),
          "yearFromOtherMember" -> Flag(fromOther),
          "memberCount" -> Whole(memberCount),
          "sourceDatasetsJson" -> Text(GraphColumnContract.sourceDatasetsJson(sources)),
          "primaryMentionCount" -> Whole(primaryMentions)
        ) ++ year.map(y => "year" -> Whole(y.toLong)) ++ recordType.map("recordType" -> Text(_)) ++
          venueName.map("venueName" -> Text(_)) ++ doi.map("doi" -> Text(_)) ++
          arxiv.map("arxivId" -> Text(_)) ++ pv.toVector.flatMap(provProps),
        path,
        q
      ).map(GraphNodeRecord(NodeType.Work, id, _))

  /** The mention columns that are read but not stored (the contract marks them Ignore). They are
    * kept for the cross-checks (C1, C2, C4, C5, C6), then dropped.
    */
  private[neptune] final case class MentionFacts(
      mentionId: String,
      researcherId: String,
      clusterSize: Long,
      resolutionStatus: String,
      matchOutcome: String,
      confidence: Double
  )

  private[neptune] final case class DecodedMention(node: GraphNodeRecord, facts: MentionFacts)

  private[neptune] def mentionNode(
      row: ujson.Obj,
      path: String,
      q: Problems
  ): Option[DecodedMention] =
    val f = new JsonFields(row, path)
    val id = f.str("mentionId")
    val workId = f.str("workId")
    val position = f.wholeInt("position")
    val raw = f.str("rawName")
    val normalized = f.str("normalizedName")
    val sourceAuthor = f.optStr("sourceAuthorId")
    val orcid = f.optStr("orcid")
    f.strings("affiliationIds")
    val mentionSource = f.str("mentionSource")
    val workSource = f.str("workSource")
    val researcherId = f.str("researcherId")
    val clusterSize = f.nonNegativeLong("clusterSize")
    val status = f.str("resolutionStatus")
    val outcome = f.str("matchOutcome")
    val confidence = f.finiteDouble("confidence")
    val pv = readProvenance(f, path, "provenance")
    val clean = f.problems.isEmpty
    q.addAll(f.problems)
    if id.nonEmpty && !MentionId.isValid(id) then
      q.add(s"$path.mentionId: malformed mention ID ${ObjectStoreRules.show(id)}")
    if workId.nonEmpty && !WorkId.isValid(workId) then
      q.add(s"$path.workId: malformed work ID ${ObjectStoreRules.show(workId)}")
    if position < 1 then q.add(s"$path.position: must be at least 1")
    pv.foreach { v =>
      if !RecordKind.AuthorMention.supported.contains(v.schemaVersion) then
        q.add(
          s"$path.provenance.schemaVersion: ${ObjectStoreRules.show(v.schemaVersion)} is not an author-mention version"
        )
      // C5: mentionSource duplicates the provenance source dataset
      if mentionSource.nonEmpty && mentionSource != v.sourceDataset.wire then
        q.add(
          s"$path.mentionSource: ${ObjectStoreRules.show(mentionSource)} is not the provenance source dataset ${v.sourceDataset.wire}"
        )
    }
    if workSource.nonEmpty && SourceType.parse(workSource).isLeft then
      q.add(s"$path.workSource: unknown source dataset ${ObjectStoreRules.show(workSource)}")
    if researcherId.nonEmpty then anchored(path, "researcherId", researcherId, q)
    if clean && clusterSize < 1 then q.add(s"$path.clusterSize: must be at least 1")
    if status.nonEmpty && !GraphColumnContract.ResolutionStatuses.contains(status) then
      q.add(s"$path.resolutionStatus: unknown status ${ObjectStoreRules.show(status)}")
    if outcome.nonEmpty && !MatchOutcome.values.exists(_.wire == outcome) then
      q.add(s"$path.matchOutcome: unknown outcome ${ObjectStoreRules.show(outcome)}")
    if clean && (confidence < 0.0 || confidence > 1.0) then
      q.add(s"$path.confidence: $confidence is outside [0, 1]")
    if !q.isEmpty then None
    else
      props(
        Vector[(String, PropValue)](
          "workId" -> Text(workId),
          "position" -> Whole(position.toLong),
          "rawName" -> Text(raw),
          "normalizedName" -> Text(normalized),
          "workSource" -> Text(workSource)
        ) ++ sourceAuthor.map("sourceAuthorId" -> Text(_)) ++ orcid.map("orcid" -> Text(_)) ++
          pv.toVector.flatMap(provProps),
        path,
        q
      ).map(n =>
        DecodedMention(
          GraphNodeRecord(NodeType.AuthorMention, id, n),
          MentionFacts(id, researcherId, clusterSize, status, outcome, confidence)
        )
      )

  private[neptune] def venueNode(
      row: ujson.Obj,
      path: String,
      q: Problems
  ): Option[GraphNodeRecord] =
    core[Venue](row, path, q, GraphColumnContract.Venues).flatMap { v =>
      props(
        Vector[(String, PropValue)]("name" -> Text(v.name)) ++
          v.venueType.map("venueType" -> Text(_)) ++ provProps(v.provenance),
        path,
        q
      ).map(GraphNodeRecord(NodeType.Venue, v.venueId, _))
    }

  private[neptune] def institutionNode(
      row: ujson.Obj,
      path: String,
      q: Problems
  ): Option[GraphNodeRecord] =
    core[Institution](row, path, q, GraphColumnContract.Institutions).flatMap { i =>
      props(
        Vector[(String, PropValue)]("name" -> Text(i.name)) ++ i.rorId.map("rorId" -> Text(_)) ++
          i.countryCode.map("countryCode" -> Text(_)) ++ provProps(i.provenance),
        path,
        q
      ).map(GraphNodeRecord(NodeType.Institution, i.institutionId, _))
    }

  private[neptune] def topicNode(
      row: ujson.Obj,
      path: String,
      q: Problems
  ): Option[GraphNodeRecord] =
    core[Topic](row, path, q, GraphColumnContract.Topics).flatMap { t =>
      props(
        Vector[(String, PropValue)]("name" -> Text(t.name)) ++ provProps(t.provenance),
        path,
        q
      ).map(GraphNodeRecord(NodeType.Topic, t.topicId, _))
    }

  // ------------------------------------------------------------------ relationships

  private[neptune] def relationship(type_ : EdgeType, tableUri: String)(
      row: ujson.Obj,
      path: String,
      q: Problems
  ): Option[GraphEdgeRecord] =
    val f = new JsonFields(row, path)
    val id = f.str("edgeId")
    val from = f.str("fromId")
    val to = f.str("toId")
    val evidence = f.strings("evidenceIds")
    val declared = f.str("edgeType")
    val pv = readProvenance(f, path, "provenance")
    val extra: Vector[(String, PropValue)] = type_ match
      case EdgeType.Authored =>
        val outcomes = f.strings("matchOutcomes")
        val max = f.finiteDouble("maxConfidence")
        outcomes.filterNot(o => MatchOutcome.values.exists(_.wire == o)).foreach(o =>
          f.problems += s"$path.matchOutcomes: unknown outcome ${ObjectStoreRules.show(o)}"
        )
        if max < 0.0 || max > 1.0 then f.problems += s"$path.maxConfidence: $max is outside [0, 1]"
        Vector("matchOutcomes" -> Text(outcomes.sorted.mkString(",")), "maxConfidence" -> Real(max))
      case EdgeType.ResolvesTo =>
        val outcome = f.str("matchOutcome")
        val status = f.str("resolutionStatus")
        val conf = f.finiteDouble("confidence")
        if outcome.nonEmpty && !MatchOutcome.values.exists(_.wire == outcome) then
          f.problems += s"$path.matchOutcome: unknown outcome ${ObjectStoreRules.show(outcome)}"
        if status.nonEmpty && !GraphColumnContract.ResolutionStatuses.contains(status) then
          f.problems += s"$path.resolutionStatus: unknown status ${ObjectStoreRules.show(status)}"
        if conf < 0.0 || conf > 1.0 then f.problems += s"$path.confidence: $conf is outside [0, 1]"
        Vector(
          "matchOutcome" -> Text(outcome),
          "resolutionStatus" -> Text(status),
          "confidence" -> Real(conf)
        )
      case _ => Vector.empty
    q.addAll(f.problems)
    if id.nonEmpty && !GraphEdgeId.isValid(id) then
      q.add(s"$path.edgeId: malformed graph edge ID ${ObjectStoreRules.show(id)}")
    if declared.nonEmpty && declared != type_.wire then
      q.add(s"$path.edgeType: ${ObjectStoreRules.show(declared)} is not ${type_.wire}")
    if from.nonEmpty && from == to then
      q.add(s"$path: a ${type_.wire} edge may not start and end at the same node")
    if evidence.isEmpty && f.problems.isEmpty then
      q.add(s"$path.evidenceIds: at least one evidence ID is required")
    if evidence.distinct.size != evidence.size then
      q.add(s"$path.evidenceIds: duplicate evidence IDs")
    pv.foreach(derivedProblems(path, _, Some("spark-graph-edge-v1")).foreach(q.add))
    if !q.isEmpty then None
    else
      val inline = evidence.take(MaxInlineEvidenceIds)
      props(
        Vector[(String, PropValue)](
          "evidenceCount" -> Whole(evidence.size.toLong),
          "evidenceIdsJson" -> Text(ujson.write(ujson.Arr.from(inline.map(ujson.Str(_))))),
          "evidenceTruncated" -> Flag(evidence.size > inline.size),
          "evidenceTable" -> Text(tableUri),
          "evidenceKey" -> Text(id)
        ) ++ pv.flatMap(_.policyVersion).map("policyVersion" -> Text(_)) ++ extra ++
          pv.toVector.flatMap(provProps),
        path,
        q
      ).map(GraphEdgeRecord(type_, id, from, to, _))

  /** COAUTHORED_WITH. The evidence pointer is the Spark support table (`evidenceTable`, key =
    * `evidenceKey` = the edge ID, partition `windowKey`) plus the representative work IDs inline.
    */
  private[neptune] def coauthorEdge(supportUri: String)(
      row: ujson.Obj,
      path: String,
      q: Problems
  ): Option[GraphEdgeRecord] =
    val windowKey = row.value.get("windowKey") match
      case Some(ujson.Str(s)) if s.trim.nonEmpty => Some(s)
      case _ => q.add(s"$path.windowKey: is missing or not a string"); None
    core[CoauthorEdge](row, path, q, GraphColumnContract.Coauthor).flatMap { e =>
      windowKey.filter(_ != e.window.key).foreach(k =>
        q.add(
          s"$path.windowKey: ${ObjectStoreRules.show(k)} is not the edge window ${e.window.key}"
        )
      )
      anchored(path, "researcherA", e.researcherA, q)
      anchored(path, "researcherB", e.researcherB, q)
      derivedProblems(path, e.provenance, None).foreach(q.add)
      if !CoauthorEdgeId.isValid(e.edgeId) then
        q.add(s"$path.edgeId: malformed coauthor edge ID ${ObjectStoreRules.show(e.edgeId)}")
      if q.isEmpty then
        props(
          Vector[(String, PropValue)](
            "jointPublicationCount" -> Whole(e.jointPublicationCount),
            "firstCollaborationYear" -> Whole(e.firstCollaborationYear.toLong),
            "lastCollaborationYear" -> Whole(e.lastCollaborationYear.toLong),
            "windowStart" -> Whole(e.window.startYear.toLong),
            "windowEnd" -> Whole(e.window.endYear.toLong),
            "window" -> Text(e.window.key),
            "policyVersion" -> Text(e.policyVersion),
            "representativeWorkIdsJson" -> Text(
              ujson.write(ujson.Arr.from(e.representativeWorkIds.map(ujson.Str(_))))
            ),
            "evidenceTable" -> Text(supportUri),
            "evidenceKey" -> Text(e.edgeId)
          ) ++ provProps(e.provenance),
          path,
          q
        ).map(GraphEdgeRecord(EdgeType.CoauthoredWith, e.edgeId, e.researcherA, e.researcherB, _))
      else None
    }

  // ------------------------------------------------------------------ researcher metrics

  private[neptune] final case class MetricsRow(
      researcherId: String,
      window: String,
      props: Vector[(String, PropValue)],
      workIds: Vector[String]
  )

  /** One researcher-window row. Besides the core record's own rules, the eight Spark columns the
    * core record does not have are read strictly and range-checked (C7):
    *   - `componentSize` and `maximumTeamWorkCount` are at least 1;
    *   - `communitySize` is present exactly when `communityId` is, and then at least 1;
    *   - `crossCommunityDegree` is at most C (`distinctCoauthorCount`);
    *   - `crossCommunityWeight` is at most W (`weightedDegree`);
    *   - `otherCommunitiesConnected` is at most `crossCommunityDegree`;
    *   - `oversizeWorkCount` is at most P (`publicationCount`).
    * The works behind M are stored as a JSON array of at most [[GraphDecodeLimits.MaxTextChars]]
    * characters; that each is a loaded Work node is checked across tables.
    */
  private[neptune] def metricsRow(row: ujson.Obj, path: String, q: Problems): Option[MetricsRow] =
    val windowKey = row.value.get("windowKey") match
      case Some(ujson.Str(s)) if s.trim.nonEmpty => Some(s)
      case _ => q.add(s"$path.windowKey: is missing or not a string"); None
    val f = new JsonFields(row, path)
    val componentSize = f.nonNegativeLong("componentSize")
    val inLargest = f.bool("inLargestComponent")
    val communitySize = f.optNonNegativeLong("communitySize")
    val crossDegree = f.nonNegativeLong("crossCommunityDegree")
    val crossWeight = f.nonNegativeLong("crossCommunityWeight")
    val others = f.nonNegativeLong("otherCommunitiesConnected")
    val maxCount = f.nonNegativeLong("maximumTeamWorkCount")
    val oversize = f.nonNegativeLong("oversizeWorkCount")
    val clean = f.problems.isEmpty
    q.addAll(f.problems)
    core[ResearcherMetrics](row, path, q, GraphColumnContract.ResearcherMetrics).flatMap { m =>
      windowKey.filter(_ != m.window.key).foreach(k =>
        q.add(
          s"$path.windowKey: ${ObjectStoreRules.show(k)} is not the metrics window ${m.window.key}"
        )
      )
      anchored(path, "researcherId", m.researcherId, q)
      derivedProblems(path, m.provenance, None).foreach(q.add)
      val workIdsJson = ujson.write(ujson.Arr.from(m.maximumTeamWorkIds.map(ujson.Str(_))))
      if workIdsJson.length > MaxTextChars then
        q.add(s"$path.maximumTeamWorkIds: text is longer than $MaxTextChars characters")
      if clean then
        if componentSize < 1 then q.add(s"$path.componentSize: must be at least 1")
        if m.communityId.isDefined != communitySize.isDefined then
          q.add(s"$path.communitySize: must be present exactly when communityId is present")
        communitySize.filter(_ < 1).foreach(_ => q.add(s"$path.communitySize: must be at least 1"))
        if crossDegree > m.distinctCoauthorCount then
          q.add(
            s"$path.crossCommunityDegree: $crossDegree is over distinctCoauthorCount ${m.distinctCoauthorCount}"
          )
        if crossWeight.toDouble > m.weightedDegree then
          q.add(
            s"$path.crossCommunityWeight: $crossWeight is over weightedDegree ${m.weightedDegree}"
          )
        if others > crossDegree then
          q.add(
            s"$path.otherCommunitiesConnected: $others is over crossCommunityDegree $crossDegree"
          )
        if maxCount < 1 then q.add(s"$path.maximumTeamWorkCount: must be at least 1")
        if oversize > m.publicationCount then
          q.add(
            s"$path.oversizeWorkCount: $oversize is over publicationCount ${m.publicationCount}"
          )
      if !q.isEmpty then None
      else
        val w = s"m_${m.window.startYear}_${m.window.endYear}_"
        // the optional metrics this window holds, sorted: a reader serves no optional key that is
        // not on the list (D-32 item 1), so a value left by an older run is never served
        val present = GraphColumnContract.OptionalWindowMetrics.filter {
          case "bridgeMethod" => m.bridgeMethod.isDefined
          case "bridgeScore" => m.bridgeScore.isDefined
          case "communityId" => m.communityId.isDefined
          case "communitySize" => communitySize.isDefined
          case "coreness" => m.coreness.isDefined
          case _ => false
        }
        Some(
          MetricsRow(
            m.researcherId,
            m.window.key,
            Vector[(String, PropValue)](
              w + "publicationCount" -> Whole(m.publicationCount),
              w + "distinctCoauthorCount" -> Whole(m.distinctCoauthorCount),
              w + "totalCoauthorOccurrences" -> Whole(m.totalCoauthorOccurrences),
              w + "averageCoauthorsPerPaper" -> Real(m.averageCoauthorsPerPaper),
              w + "maximumCoauthorsOnOnePaper" -> Whole(m.maximumCoauthorsOnOnePaper),
              w + "maximumTeamWorkIdsJson" -> Text(workIdsJson),
              w + "weightedDegree" -> Real(m.weightedDegree),
              w + "componentId" -> Text(m.componentId),
              w + "metricVersion" -> Text(m.metricVersion),
              w + "componentSize" -> Whole(componentSize),
              w + "inLargestComponent" -> Flag(inLargest),
              w + "crossCommunityDegree" -> Whole(crossDegree),
              w + "crossCommunityWeight" -> Whole(crossWeight),
              w + "otherCommunitiesConnected" -> Whole(others),
              w + "maximumTeamWorkCount" -> Whole(maxCount),
              w + "oversizeWorkCount" -> Whole(oversize),
              w + GraphColumnContract.PresentOptionalProperty ->
                Text(ujson.write(ujson.Arr.from(present.map(ujson.Str(_))))),
              // the run that wrote this window of this researcher (D-34 item 1): written in every
              // load, so a reader can tell this run's window from one an older run left behind
              w + GraphColumnContract.RunIdProperty -> Text(runId)
            ) ++ m.communityId.map(w + "communityId" -> Text(_)) ++
              communitySize.map(c => (w + "communitySize") -> Whole(c)) ++
              m.bridgeScore.map(w + "bridgeScore" -> Real(_)) ++
              m.bridgeMethod.map(w + "bridgeMethod" -> Text(_)) ++
              m.coreness.map(c => (w + "coreness") -> Whole(c.toLong)),
            m.maximumTeamWorkIds
          )
        )
    }

  // ------------------------------------------------------------------ cross-checks (C1, C2, C4, C6)

  private def wholeOf(n: GraphNodeRecord, name: String): Option[Long] =
    n.properties.get(name).collect { case Whole(v) => v }

  private def textOf(n: GraphNodeRecord, name: String): Option[String] =
    n.properties.get(name).collect { case Text(v) => v }

  /** The mention columns that are not stored must agree with what is: the mention's RESOLVES_TO
    * relationship (C1, C4), the researcher's `mentionCount` (C2), and Spark's status rule (C6): a
    * researcher with more than one mention is LINKED or LINKED_WITH_INTERNAL_DISAGREEMENT, and
    * every one of its mentions is LINKED; a researcher with one mention has that mention's status.
    */
  private def mentionChecks(
      mentions: Vector[MentionFacts],
      decoded: Vector[DecodedResearcher],
      resolves: Vector[GraphEdgeRecord],
      p: Problems
  ): Unit =
    import ObjectStoreRules.show
    val byMention = resolves.groupBy(_.fromId)
    val linked = GraphColumnContract.MultiMentionStatuses
    mentions.foreach { m =>
      val label = s"AuthorMention ${show(m.mentionId)}"
      byMention.getOrElse(m.mentionId, Vector.empty) match
        case Vector() => p.add(s"$label: has no RESOLVES_TO relationship")
        case Vector(e) =>
          if e.toId != m.researcherId then
            p.add(
              s"$label: researcherId ${show(m.researcherId)} is not the end of its RESOLVES_TO relationship ${show(e.toId)}"
            )
          def edgeText(k: String) = e.properties.get(k).collect { case Text(v) => v }
          if !edgeText("matchOutcome").contains(m.matchOutcome) then
            p.add(s"$label: matchOutcome differs from its RESOLVES_TO relationship")
          if !edgeText("resolutionStatus").contains(m.resolutionStatus) then
            p.add(s"$label: resolutionStatus differs from its RESOLVES_TO relationship")
          if !e.properties.get("confidence").contains(Real(m.confidence)) then
            p.add(s"$label: confidence differs from its RESOLVES_TO relationship")
        case more =>
          p.add(s"$label: ${more.size} RESOLVES_TO relationships, one is expected")
      if (m.clusterSize > 1) != (m.resolutionStatus == "LINKED") then
        p.add(
          s"$label: resolutionStatus ${show(m.resolutionStatus)} does not fit clusterSize ${m.clusterSize}"
        )
    }
    val byResearcher = mentions.groupBy(_.researcherId)
    // C2 (m1): the researcher's mentionIds are exactly the mentions whose RESOLVES_TO ends at it
    val resolving = resolves.groupMap(_.toId)(_.fromId)
    decoded.foreach { d =>
      val label = s"Researcher ${show(d.node.id)}"
      val listed = d.mentionIds.toSet
      val actual = resolving.getOrElse(d.node.id, Vector.empty).toSet
      val missing = (actual -- listed).toVector.sorted
      val extra = (listed -- actual).toVector.sorted
      if missing.nonEmpty then
        p.add(
          s"$label: mentionIds lacks ${missing.size} mention(s) that resolve to it, for example ${show(missing.head)}"
        )
      if extra.nonEmpty then
        p.add(
          s"$label: mentionIds names ${extra.size} mention(s) that do not resolve to it, for example ${show(extra.head)}"
        )
    }
    decoded.map(_.node).foreach { r =>
      val label = s"Researcher ${show(r.id)}"
      val ms = byResearcher.getOrElse(r.id, Vector.empty)
      (wholeOf(r, "mentionCount"), textOf(r, "identityStatus")) match
        case (Some(count), Some(status)) =>
          if ms.size.toLong != count then
            p.add(s"$label: mentionCount $count but ${ms.size} mention(s) resolve to it")
          val off = ms.filter(_.clusterSize != count)
          if off.nonEmpty then
            p.add(
              s"$label: mentionCount $count differs from the clusterSize of ${off.size} mention(s), " +
                s"for example ${show(off.head.mentionId)}"
            )
          if count > 1 then
            if !linked.contains(status) then
              p.add(s"$label: identityStatus ${show(status)} does not fit $count mentions")
          else
            if linked.contains(status) then
              p.add(s"$label: identityStatus ${show(status)} needs more than one mention")
            ms.filter(_.resolutionStatus != status).headOption.foreach(m =>
              p.add(
                s"$label: identityStatus ${show(status)} is not the status of its only mention ${show(m.mentionId)}"
              )
            )
        case _ => () // the row failed its own decoding and is already reported
    }
