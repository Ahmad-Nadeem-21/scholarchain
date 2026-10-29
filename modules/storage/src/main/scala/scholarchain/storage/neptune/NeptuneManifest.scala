package scholarchain.storage.neptune

import scala.collection.mutable.ArrayBuffer

import scholarchain.core.model.{EdgeType, NodeType}
import scholarchain.storage.StorageError
import scholarchain.storage.manifest.{
  JsonFields,
  LoadManifestHeader,
  LoadManifestReader,
  LoadManifests,
  ManifestTable
}
import scholarchain.storage.s3.ObjectStoreRules

/** What the Neptune loader expects of one Spark table. Spark exports a fixed set of tables for the
  * `neptune` target (`SparkAnalytics.scala`, `ex.write(...)` calls with the `N` target list); the
  * loader pins that set, so a renamed, retyped, relabelled or missing table is refused and nothing
  * is guessed.
  *
  * @param role
  *   the manifest `role`: `node`, `edge`, `node-properties` or `evidence`
  * @param label
  *   the manifest `label`: a core [[NodeType]] wire name for nodes and node properties, a core
  *   [[EdgeType]] wire name for edges, none (JSON null) for the evidence table
  * @param loaded
  *   false for a table that Spark lists but this loader deliberately does not load (see
  *   [[NeptuneTables.NotLoadedReason]] and [[NeptuneTables.EvidenceReason]])
  */
final case class NeptuneTableSpec(
    name: String,
    role: String,
    label: Option[String],
    idColumn: String,
    fromColumn: Option[String],
    toColumn: Option[String],
    loaded: Boolean
):
  def isNode: Boolean = role == NeptuneTables.NodeRole
  def isEdge: Boolean = role == NeptuneTables.EdgeRole
  def isNodeProperties: Boolean = role == NeptuneTables.NodePropertiesRole
  def isEvidence: Boolean = role == NeptuneTables.EvidenceRole

object NeptuneTables:
  val NodeRole = "node"
  val EdgeRole = "edge"
  val NodePropertiesRole = "node-properties"

  /** The role of Spark's `edges/coauthor_support` (it is the only table with this role in
    * `neptune.json`). It is the evidence a COAUTHORED_WITH edge points to; it is never loaded as
    * nodes or relationships.
    */
  val EvidenceRole = "evidence"

  val NotLoadedReason: String =
    "componentId and communityId are already columns of metrics/researcher (loaded as per-window " +
      "node properties), so the member tables add nothing a bounded lookup needs"

  /** Why the evidence table is listed but not loaded (it is a pointer target, not graph data). */
  val EvidenceReason: String =
    "edges/coauthor_support is the evidence a COAUTHORED_WITH edge points to; it stays in the " +
      "Spark output and is not loaded as nodes or relationships"

  private def node(name: String, label: NodeType, id: String) =
    NeptuneTableSpec(name, NodeRole, Some(label.wire), id, None, None, loaded = true)
  private def edge(name: String, label: EdgeType, from: String = "fromId", to: String = "toId") =
    NeptuneTableSpec(
      name,
      EdgeRole,
      Some(label.wire),
      "edgeId",
      Some(from),
      Some(to),
      loaded = true
    )
  private def props(name: String, loaded: Boolean) =
    NeptuneTableSpec(
      name,
      NodePropertiesRole,
      Some(NodeType.Researcher.wire),
      "researcherId",
      None,
      None,
      loaded
    )

  val Researchers: NeptuneTableSpec = node("nodes/researchers", NodeType.Researcher, "researcherId")
  val Works: NeptuneTableSpec = node("nodes/works", NodeType.Work, "canonicalWorkId")
  val AuthorMentions: NeptuneTableSpec =
    node("nodes/author_mentions", NodeType.AuthorMention, "mentionId")
  val Venues: NeptuneTableSpec = node("nodes/venues", NodeType.Venue, "venueId")
  val Institutions: NeptuneTableSpec =
    node("nodes/institutions", NodeType.Institution, "institutionId")
  val Topics: NeptuneTableSpec = node("nodes/topics", NodeType.Topic, "topicId")

  val Authored: NeptuneTableSpec = edge("edges/authored", EdgeType.Authored)
  val ResolvesTo: NeptuneTableSpec = edge("edges/resolves_to", EdgeType.ResolvesTo)
  val PublishedIn: NeptuneTableSpec = edge("edges/published_in", EdgeType.PublishedIn)
  val HasTopic: NeptuneTableSpec = edge("edges/has_topic", EdgeType.HasTopic)
  val AffiliatedWith: NeptuneTableSpec = edge("edges/affiliated_with", EdgeType.AffiliatedWith)
  val Coauthor: NeptuneTableSpec =
    edge("edges/coauthor", EdgeType.CoauthoredWith, "researcherA", "researcherB")

  /** Spark writes the full per-window support list of every COAUTHORED_WITH edge to this table
    * (`edges/coauthor_support`, keyed by `edgeId` and `windowKey`). Since `spark-load-manifest-v3`
    * `neptune.json` lists it (role `evidence`, `idColumn` `edgeId`, null label and endpoints), and
    * the evidence pointer of a coauthor edge is taken from this manifest entry.
    */
  val CoauthorSupport: NeptuneTableSpec =
    NeptuneTableSpec(
      "edges/coauthor_support",
      EvidenceRole,
      None,
      "edgeId",
      None,
      None,
      loaded = false
    )

  val ResearcherMetrics: NeptuneTableSpec = props("metrics/researcher", loaded = true)
  val ComponentMembers: NeptuneTableSpec = props("components/members", loaded = false)
  val CommunityMembers: NeptuneTableSpec = props("communities/members", loaded = false)

  /** Every table the Spark `neptune` manifest must list, exactly once. */
  val All: Vector[NeptuneTableSpec] = Vector(
    Researchers,
    Works,
    AuthorMentions,
    Venues,
    Institutions,
    Topics,
    Authored,
    ResolvesTo,
    PublishedIn,
    HasTopic,
    AffiliatedWith,
    Coauthor,
    CoauthorSupport,
    ResearcherMetrics,
    ComponentMembers,
    CommunityMembers
  )

  def byName(name: String): Option[NeptuneTableSpec] = All.find(_.name == name)

/** A listed table paired with the spec it was matched to. */
final case class NeptuneTable(table: ManifestTable, spec: NeptuneTableSpec)

/** The two run files `neptune.json` names (`runFiles`), as paths relative to the run directory. */
final case class NeptuneRunFiles(runManifest: String, runMetrics: String)

/** `load-manifests/neptune.json`: the common fields, the validated table list and the run files.
  * The coauthor evidence table is always present, or the manifest was refused.
  */
final case class NeptuneLoadManifest(
    header: LoadManifestHeader,
    tables: Vector[NeptuneTable],
    runFiles: NeptuneRunFiles
):
  def loadedTables: Vector[NeptuneTable] = tables.filter(_.spec.loaded)

  /** Listed tables this loader skips, other than the evidence table (reported separately). */
  def notLoadedTables: Vector[NeptuneTable] =
    tables.filterNot(t => t.spec.loaded || t.spec.isEvidence)
  def table(spec: NeptuneTableSpec): Option[NeptuneTable] = tables.find(_.spec == spec)

  /** The manifest entry of `edges/coauthor_support`: where a COAUTHORED_WITH edge's evidence
    * pointer points. The reader guarantees it is present.
    */
  def coauthorSupport: NeptuneTable =
    table(NeptuneTables.CoauthorSupport).getOrElse(
      throw new IllegalStateException(
        "the reader admits no manifest without edges/coauthor_support"
      )
    )

/** Reader of `load-manifests/neptune.json` (`spark-load-manifest-v3`, target `neptune`). It reuses
  * the shared header reader ([[LoadManifestReader.readHeader]]) for the version, target, run ID,
  * scope, status, marker and table-field checks, then pins the table set to [[NeptuneTables.All]].
  * Every problem is reported; nothing is defaulted.
  *
  * Since v3 the manifest also carries:
  *   - `runFiles` (`runManifest`, `runMetrics`): the loader reads the run files from these paths.
  *     They are checked like every manifest path (relative, safe segments, so inside the run
  *     directory) and may not be the same file, a table (or inside a table), the completion marker
  *     or a load manifest. They are NOT pinned to Spark's current locations: the manifest is the
  *     contract (D-26 item 4, as for `s3.json`), and what is read there is authenticated by content
  *     (the derived run ID, the run ID, scope, status and snapshot checks), not by its name.
  *   - the `edges/coauthor_support` table with role `evidence`.
  * A v2 manifest, or one without `runFiles` or without the evidence table, is refused.
  *
  * The only other manifest-specific top-level field Spark adds is `note` (free text, must be a
  * string).
  */
object NeptuneManifestReader:
  val Target: String = "neptune"
  val Path: String = "load-manifests/neptune.json"

  private val Keys: Set[String] = Set(
    "manifestVersion",
    "target",
    "runId",
    "outputRoot",
    "tables",
    "runScope",
    "runScopeRule",
    "runStatus",
    "loadable",
    "completionMarker",
    "requiresCompletionMarker",
    "loadRule",
    "runFiles",
    "note"
  )

  private def show(s: String): String = ObjectStoreRules.show(s)

  def parse(text: String): Either[StorageError, NeptuneLoadManifest] =
    LoadManifestReader.parseObject(text, Path).flatMap { o =>
      val f = new JsonFields(o, "$")
      val header = LoadManifestReader.readHeader(f, Target)
      o.value.get("note").foreach {
        case ujson.Str(_) => ()
        case _ => f.problems += "$.note: must be a string"
      }
      val files =
        LoadManifestReader.readRunFiles(f).map((a, b) => NeptuneRunFiles(a, b))
      f.noOtherKeys(Keys)
      val matched = ArrayBuffer.empty[NeptuneTable]
      header.tables.zipWithIndex.foreach { (t, i) =>
        val where = s"$$.tables[$i]"
        NeptuneTables.byName(t.name) match
          case None =>
            if t.name.nonEmpty then f.problems += s"$where.name: unknown table ${show(t.name)}"
          case Some(spec) =>
            if matched.exists(_.spec == spec) then
              f.problems += s"$where.name: table ${show(t.name)} is listed twice"
            else
              check(where, t, spec).foreach(f.problems += _)
              matched += NeptuneTable(t, spec)
      }
      NeptuneTables.All.filterNot(s => matched.exists(_.spec == s)).foreach { s =>
        f.problems += s"$$.tables: table ${show(s.name)} is missing"
      }
      files.foreach(checkRunFiles(_, header, f))
      if f.problems.isEmpty then
        Right(
          NeptuneLoadManifest(
            header,
            matched.toVector,
            files.getOrElse(NeptuneRunFiles("", ""))
          )
        )
      else Left(StorageError.Invalid(Path, f.problems.toVector))
    }

  /** The run files must be two different files that are not anything else the run directory holds
    * under a known name.
    */
  private def checkRunFiles(
      files: NeptuneRunFiles,
      header: LoadManifestHeader,
      f: JsonFields
  ): Unit =
    val named = Vector("runManifest" -> files.runManifest, "runMetrics" -> files.runMetrics)
    if files.runManifest == files.runMetrics && files.runManifest.nonEmpty then
      f.problems += "$.runFiles: runManifest and runMetrics name the same file"
    val reserved = header.tables.map(_.path) ++ NeptuneTables.All.map(_.name)
    named.filter(_._2.nonEmpty).foreach { (field, p) =>
      if p == LoadManifests.CompletionMarker then
        f.problems += s"$$.runFiles.$field: ${show(p)} is the completion marker"
      if p.startsWith("load-manifests/") then
        f.problems += s"$$.runFiles.$field: ${show(p)} is inside the load-manifests directory"
      if reserved.exists(t => t.nonEmpty && (p == t || p.startsWith(t + "/"))) then
        f.problems += s"$$.runFiles.$field: ${show(p)} is a table or inside one"
    }

  private def check(where: String, t: ManifestTable, spec: NeptuneTableSpec): Vector[String] =
    def same(field: String, got: Option[String], want: Option[String]): Vector[String] =
      if got == want then Vector.empty
      else
        Vector(
          s"$where.$field: ${got.fold("null")(show)} is not ${want.fold("null")(show)}"
        )
    same("path", Some(t.path), Some(spec.name)) ++
      same("role", Some(t.role), Some(spec.role)) ++
      same("label", t.label, spec.label) ++
      same("idColumn", t.idColumn, Some(spec.idColumn)) ++
      same("fromColumn", t.fromColumn, spec.fromColumn) ++
      same("toColumn", t.toColumn, spec.toColumn)
