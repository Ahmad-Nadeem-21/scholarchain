package scholarchain.storage.neptune

import scholarchain.core.model.SourceType
import scholarchain.storage.s3.ObjectStoreRules

/** The Neptune Parquet type a stored column becomes (the property type in the bulk-load CSV). */
enum PropKind:
  case Text, Whole, Real, Flag

/** What the loader does with one column of a Spark table. A reason is required wherever a column is
  * not stored: nothing is dropped or checked without saying why.
  */
sealed trait ColumnDisposition

object ColumnDisposition:
  /** The table's ID column: the node ID or relationship ID, used verbatim. */
  case object Id extends ColumnDisposition

  /** A relationship's start or end node ID column. */
  case object Endpoint extends ColumnDisposition

  /** Stored as the property `property` (for a windowed table, the suffix of `m_<start>_<end>_`).
    * `also` names the further properties the loader derives from the same column (for example the
    * `prov_*` set from `provenance`, or `evidenceCount`, `evidenceIdsJson` and `evidenceTruncated`
    * from `evidenceIds`).
    */
  final case class Store(property: String, kind: PropKind, also: Vector[String] = Vector.empty)
      extends ColumnDisposition:
    require(GraphProps.isValidName(property), s"malformed property name $property")
    require(also.forall(GraphProps.isValidName), s"malformed property name in $also")
    def properties: Vector[String] = property +: also

  /** Read and checked (by a core record or by a decoder rule) but not stored as its own property.
    */
  final case class Validated(reason: String) extends ColumnDisposition:
    require(reason != null && reason.trim.nonEmpty, "a Validated column needs a reason")

  /** Not stored and not needed by a runtime lookup. It may still be read to cross-check other rows.
    */
  final case class Ignore(reason: String) extends ColumnDisposition:
    require(reason != null && reason.trim.nonEmpty, "an Ignore column needs a reason")

/** One column of a Spark table.
  *
  * @param nullable
  *   whether a JSON null is accepted. A missing key is refused whether or not the column is
  *   nullable (core wire rule: a missing key is a decode error, and Parquet always has the key).
  * @param inCoreRecord
  *   true when the table's core wire record has this field, so the core decoder receives it.
  *   Columns that are not in the record are dropped before the core decode (the record refuses
  *   unknown keys).
  */
final case class ColumnRule(
    column: String,
    disposition: ColumnDisposition,
    nullable: Boolean,
    inCoreRecord: Boolean = false
):
  def stored: Option[ColumnDisposition.Store] = disposition match
    case s: ColumnDisposition.Store => Some(s)
    case _ => None

/** Every column of one loaded Spark table, in Spark's order.
  *
  * @param windowed
  *   true for `metrics/researcher`: stored property names are suffixes of `m_<start>_<end>_`
  * @param loaderProperties
  *   properties the loader adds that come from no column (for example `evidenceTable`)
  * @param coreDecoded
  *   true when the table goes through a core wire record (then [[coreColumns]] is what it receives)
  */
final case class TableColumns(
    spec: NeptuneTableSpec,
    rules: Vector[ColumnRule],
    windowed: Boolean = false,
    loaderProperties: Vector[String] = Vector.empty,
    coreDecoded: Boolean = false
):
  def name: String = spec.name

  /** The Spark column names, in order: what the real DataFrame must have, exactly. */
  def columns: Vector[String] = rules.map(_.column)
  def columnSet: Set[String] = columns.toSet
  def rule(column: String): Option[ColumnRule] = rules.find(_.column == column)

  /** The columns the core decoder receives. */
  def coreColumns: Set[String] = rules.filter(_.inCoreRecord).map(_.column).toSet

  /** Every property name this table's loader may write (windowed: suffixes). */
  def storedProperties: Vector[String] =
    rules.flatMap(_.stored.toVector.flatMap(_.properties)) ++ loaderProperties

/** The explicit contract between Spark's `neptune` tables and the graph (human decision D-31,
  * proposal-01). Every column of each of the 13 loaded tables is listed with what the loader does
  * with it. A column that is not listed is refused, so a Spark column added later cannot be loaded
  * (or silently dropped) until someone classifies it here.
  *
  * The contract is the single list the decoder follows ([[gate]] before decoding) and the list the
  * test-engineer's pin compares with Spark's real DataFrame schema ([[columns]]).
  *
  * Closed value sets used by the decoder and the read side are here too, so both sides agree.
  */
object GraphColumnContract:
  import ColumnDisposition.*

  /** The `prov_*` properties a `provenance` column becomes. */
  val ProvenanceProperties: Vector[String] = Vector(
    "prov_sourceDataset",
    "prov_sourceRecordId",
    "prov_snapshot",
    "prov_runId",
    "prov_schemaVersion",
    "prov_policyVersion",
    "prov_promptVersion",
    "prov_modelVersion",
    "prov_contentHash"
  )

  /** Researcher `identityStatus` values (Spark `Identity`): a closed set local to storage (D5). A
    * status Spark adds later refuses the run until it is classified here.
    */
  val IdentityStatuses: Vector[String] = Vector(
    "LINKED",
    "LINKED_WITH_INTERNAL_DISAGREEMENT",
    "CONFLICT_CANDIDATE",
    "UNRESOLVED_CANDIDATE",
    "REJECTED_ONLY",
    "NO_CANDIDATE"
  )

  /** The statuses of a researcher that has more than one mention. */
  val MultiMentionStatuses: Set[String] = Set("LINKED", "LINKED_WITH_INTERNAL_DISAGREEMENT")

  /** Mention `resolutionStatus` values (carried by RESOLVES_TO): `LINKED` or one of the four
    * single-mention statuses.
    */
  val ResolutionStatuses: Set[String] =
    Set("LINKED", "CONFLICT_CANDIDATE", "UNRESOLVED_CANDIDATE", "REJECTED_ONLY", "NO_CANDIDATE")

  /** Most dataset names a `sourceDatasets` list may hold: one of each core `SourceType` (D-32 item
    * 2), so the cap follows the enum and no literal can fall behind it. Sorted and distinct
    * (checked below), so a longer list could only repeat a name.
    */
  val MaxSourceDatasets: Int = SourceType.values.length

  /** The optional per-window metrics (a Spark `null` is an absent property). Each window stores the
    * sorted list of those it holds in `m_<start>_<end>_presentOptionalJson` (D-32 item 1), so a
    * reader ignores an optional key that is not on the list (a stale value of an older run).
    */
  val OptionalWindowMetrics: Vector[String] =
    Vector("bridgeMethod", "bridgeScore", "communityId", "communitySize", "coreness")

  /** The property that lists the optional metrics present in a window. */
  val PresentOptionalProperty: String = "presentOptionalJson"

  /** The property that names the run that wrote a window of a researcher: `m_<start>_<end>_runId`
    * (D-34 item 1). The loader writes it for every window the run produces for that researcher, in
    * every load, even when the window is otherwise unchanged. A reader serves a window only when it
    * equals the current pointer's run ID, so a window an older run left on a researcher who lost it
    * is never served. It is a loader property, not a Spark column.
    */
  val RunIdProperty: String = "runId"

  /** Parses a `sourceDatasets` array: one to [[MaxSourceDatasets]] core `SourceType` wire values,
    * sorted and without duplicates. The error text names the rule that failed.
    */
  def checkSourceDatasets(xs: Vector[String]): Option[String] =
    val unknown = xs.filter(x => SourceType.parse(x).isLeft)
    if xs.isEmpty then Some("must name at least one source dataset")
    else if xs.size > MaxSourceDatasets then
      Some(s"names ${xs.size} source datasets, over the limit of $MaxSourceDatasets")
    else if unknown.nonEmpty then
      Some(s"unknown source dataset ${ObjectStoreRules.show(unknown.head)}")
    else if xs != xs.distinct.sorted then Some("must be sorted and without duplicates")
    else None

  /** The JSON text stored for a `sourceDatasets` list. */
  def sourceDatasetsJson(xs: Vector[String]): String =
    ujson.write(ujson.Arr.from(xs.map(ujson.Str(_))))

  // ------------------------------------------------------------------ rule helpers

  private def r(
      column: String,
      d: ColumnDisposition,
      nullable: Boolean = false,
      core: Boolean = false
  ) = ColumnRule(column, d, nullable, core)

  private def store(
      column: String,
      kind: PropKind,
      nullable: Boolean = false,
      core: Boolean = false,
      property: Option[String] = None,
      also: Vector[String] = Vector.empty
  ) = ColumnRule(column, Store(property.getOrElse(column), kind, also), nullable, core)

  private val provenanceStore: ColumnDisposition =
    Store(ProvenanceProperties.head, PropKind.Text, ProvenanceProperties.tail)

  private val edgeProvenanceStore: ColumnDisposition =
    Store(ProvenanceProperties.head, PropKind.Text, ProvenanceProperties.tail :+ "policyVersion")

  // ------------------------------------------------------------------ node tables

  val Researchers: TableColumns = TableColumns(
    NeptuneTables.Researchers,
    Vector(
      r("researcherId", Id, core = true),
      store("displayName", PropKind.Text, core = true),
      r(
        "nameVariants",
        Ignore(
          "a list of personal names; each mention node already holds its rawName, and the list is unbounded"
        ),
        core = true
      ),
      store("externalIds", PropKind.Text, core = true, property = Some("externalIdsJson")),
      store("identityPolicyVersion", PropKind.Text, core = true),
      r("provenance", provenanceStore, core = true),
      r(
        "mentionIds",
        Ignore(
          "derivable from the RESOLVES_TO relationships and unbounded; read strictly: distinct valid mention IDs, as many as mentionCount, exactly the mentions whose RESOLVES_TO ends at the researcher (C2)"
        )
      ),
      store("mentionCount", PropKind.Whole),
      store("identityStatus", PropKind.Text),
      store("sourceDatasets", PropKind.Text, property = Some("sourceDatasetsJson")),
      r(
        "anchorKind",
        Ignore("pipeline-internal input of the researcher ID formula"),
        nullable = true
      ),
      r(
        "anchorKey",
        Ignore("pipeline-internal and name-derived, so extra personal data with no runtime use"),
        nullable = true
      )
    ),
    coreDecoded = true
  )

  val Works: TableColumns = TableColumns(
    NeptuneTables.Works,
    Vector(
      r("canonicalWorkId", Id),
      store("title", PropKind.Text),
      store("normalizedTitle", PropKind.Text),
      store("year", PropKind.Whole, nullable = true),
      store("yearFromOtherMember", PropKind.Flag),
      store("recordType", PropKind.Text, nullable = true),
      r("venueId", Ignore("carried by the PUBLISHED_IN relationship"), nullable = true),
      store("venueName", PropKind.Text, nullable = true),
      store("doi", PropKind.Text, nullable = true),
      store("arxivId", PropKind.Text, nullable = true),
      r(
        "memberWorkIds",
        Ignore(
          "the list lives in S3 nodes/source_works; memberCount is stored and checked against it"
        )
      ),
      store("memberCount", PropKind.Whole),
      store("sourceDatasets", PropKind.Text, property = Some("sourceDatasetsJson")),
      r("topicIds", Ignore("carried by the HAS_TOPIC relationships")),
      store("primaryMentionCount", PropKind.Whole),
      r(
        "primaryProvenance",
        Ignore(
          "the primary record is the canonicalWorkId itself; its provenance lives in S3 source_works"
        )
      ),
      r("provenance", provenanceStore)
    )
  )

  val AuthorMentions: TableColumns = TableColumns(
    NeptuneTables.AuthorMentions,
    Vector(
      r("mentionId", Id),
      store("workId", PropKind.Text),
      store("position", PropKind.Whole),
      store("rawName", PropKind.Text),
      store("normalizedName", PropKind.Text),
      store("sourceAuthorId", PropKind.Text, nullable = true),
      store("orcid", PropKind.Text, nullable = true),
      r("affiliationIds", Ignore("carried by the AFFILIATED_WITH relationships, and also in S3")),
      r("mentionSource", Ignore("duplicates prov_sourceDataset; checked equal to it (C5)")),
      store("workSource", PropKind.Text),
      r(
        "researcherId",
        Ignore("the end of the RESOLVES_TO relationship; checked equal to it (C1)")
      ),
      r(
        "clusterSize",
        Ignore("duplicates the researcher's mentionCount; checked equal to it (C2)")
      ),
      r(
        "resolutionStatus",
        Ignore("stored on the RESOLVES_TO relationship; checked equal to it (C4)")
      ),
      r("matchOutcome", Ignore("stored on the RESOLVES_TO relationship; checked equal to it (C4)")),
      r("confidence", Ignore("stored on the RESOLVES_TO relationship; checked equal to it (C4)")),
      r("provenance", provenanceStore)
    )
  )

  val Venues: TableColumns = TableColumns(
    NeptuneTables.Venues,
    Vector(
      r("venueId", Id, core = true),
      store("name", PropKind.Text, core = true),
      store("venueType", PropKind.Text, nullable = true, core = true),
      r("provenance", provenanceStore, core = true)
    ),
    coreDecoded = true
  )

  val Institutions: TableColumns = TableColumns(
    NeptuneTables.Institutions,
    Vector(
      r("institutionId", Id, core = true),
      store("name", PropKind.Text, core = true),
      store("rorId", PropKind.Text, nullable = true, core = true),
      store("countryCode", PropKind.Text, nullable = true, core = true),
      r("provenance", provenanceStore, core = true)
    ),
    coreDecoded = true
  )

  val Topics: TableColumns = TableColumns(
    NeptuneTables.Topics,
    Vector(
      r("topicId", Id, core = true),
      store("name", PropKind.Text, core = true),
      r("provenance", provenanceStore, core = true)
    ),
    coreDecoded = true
  )

  // ------------------------------------------------------------------ relationship tables

  private val EvidenceLoaderProperties = Vector("evidenceTable", "evidenceKey")

  private def edgeBase: Vector[ColumnRule] = Vector(
    r("edgeId", Id),
    r("fromId", Endpoint),
    r("toId", Endpoint),
    store(
      "evidenceIds",
      PropKind.Whole,
      property = Some("evidenceCount"),
      also = Vector("evidenceIdsJson", "evidenceTruncated")
    ),
    r("edgeType", Validated("must equal the label of the table")),
    r("provenance", edgeProvenanceStore)
  )

  private def edgeTable(
      spec: NeptuneTableSpec,
      extra: Vector[ColumnRule] = Vector.empty
  ): TableColumns =
    TableColumns(spec, edgeBase ++ extra, loaderProperties = EvidenceLoaderProperties)

  val Authored: TableColumns = edgeTable(
    NeptuneTables.Authored,
    Vector(store("matchOutcomes", PropKind.Text), store("maxConfidence", PropKind.Real))
  )
  val ResolvesTo: TableColumns = edgeTable(
    NeptuneTables.ResolvesTo,
    Vector(
      store("matchOutcome", PropKind.Text),
      store("resolutionStatus", PropKind.Text),
      store("confidence", PropKind.Real)
    )
  )
  val PublishedIn: TableColumns = edgeTable(NeptuneTables.PublishedIn)
  val HasTopic: TableColumns = edgeTable(NeptuneTables.HasTopic)
  val AffiliatedWith: TableColumns = edgeTable(NeptuneTables.AffiliatedWith)

  val Coauthor: TableColumns = TableColumns(
    NeptuneTables.Coauthor,
    Vector(
      r("edgeId", Id, core = true),
      r("researcherA", Endpoint, core = true),
      r("researcherB", Endpoint, core = true),
      store(
        "window",
        PropKind.Text,
        core = true,
        also = Vector("windowStart", "windowEnd")
      ),
      store("jointPublicationCount", PropKind.Whole, core = true),
      store("firstCollaborationYear", PropKind.Whole, core = true),
      store("lastCollaborationYear", PropKind.Whole, core = true),
      store(
        "representativeWorkIds",
        PropKind.Text,
        core = true,
        property = Some("representativeWorkIdsJson")
      ),
      store("policyVersion", PropKind.Text, core = true),
      r("provenance", provenanceStore, core = true),
      r("windowKey", Validated("restored from the partition directory; must equal the edge window"))
    ),
    loaderProperties = EvidenceLoaderProperties,
    coreDecoded = true
  )

  // ------------------------------------------------------------------ researcher metrics

  val ResearcherMetrics: TableColumns = TableColumns(
    NeptuneTables.ResearcherMetrics,
    Vector(
      r("researcherId", Id, core = true),
      r(
        "window",
        Validated("its start and end years are the m_<start>_<end>_ prefix of every property"),
        core = true
      ),
      store("publicationCount", PropKind.Whole, core = true),
      store("distinctCoauthorCount", PropKind.Whole, core = true),
      store("totalCoauthorOccurrences", PropKind.Whole, core = true),
      store("averageCoauthorsPerPaper", PropKind.Real, core = true),
      store("maximumCoauthorsOnOnePaper", PropKind.Whole, core = true),
      store(
        "maximumTeamWorkIds",
        PropKind.Text,
        core = true,
        property = Some("maximumTeamWorkIdsJson")
      ),
      store("weightedDegree", PropKind.Real, core = true),
      store("componentId", PropKind.Text, core = true),
      store("communityId", PropKind.Text, nullable = true, core = true),
      store("bridgeScore", PropKind.Real, nullable = true, core = true),
      store("bridgeMethod", PropKind.Text, nullable = true, core = true),
      store("coreness", PropKind.Whole, nullable = true, core = true),
      store("metricVersion", PropKind.Text, core = true),
      r(
        "provenance",
        Validated("checked against this run; the researcher node's own prov_* describe the node"),
        core = true
      ),
      r("windowKey", Validated("restored from the partition directory; must equal the window")),
      store("componentSize", PropKind.Whole),
      store("inLargestComponent", PropKind.Flag),
      store("communitySize", PropKind.Whole, nullable = true),
      store("crossCommunityDegree", PropKind.Whole),
      store("crossCommunityWeight", PropKind.Whole),
      store("otherCommunitiesConnected", PropKind.Whole),
      store("maximumTeamWorkCount", PropKind.Whole),
      store("oversizeWorkCount", PropKind.Whole)
    ),
    windowed = true,
    loaderProperties = Vector(PresentOptionalProperty, RunIdProperty),
    coreDecoded = true
  )

  // ------------------------------------------------------------------ lookup

  /** The 13 loaded tables, in manifest order. */
  val All: Vector[TableColumns] = Vector(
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
    ResearcherMetrics
  )

  private val byName: Map[String, TableColumns] = All.map(t => t.name -> t).toMap

  def get(table: String): Option[TableColumns] = byName.get(table)

  def of(spec: NeptuneTableSpec): TableColumns =
    byName.getOrElse(
      spec.name,
      throw new IllegalArgumentException(s"no column contract for table ${spec.name}")
    )

  /** The Spark column names of a loaded table, in order. Throws for a table the contract does not
    * list (only the 13 loaded tables have a contract).
    */
  def columns(table: String): Vector[String] =
    byName
      .getOrElse(table, throw new IllegalArgumentException(s"no column contract for table $table"))
      .columns

  // ------------------------------------------------------------------ the gate

  /** The gate every row passes before any decoding: an unlisted column, a missing column and a null
    * in a non-nullable column are each a problem. Nothing is repaired or defaulted.
    */
  def gate(table: TableColumns, row: ujson.Obj, path: String): Vector[String] =
    val unknown = row.value.keys.toVector.filterNot(table.columnSet.contains).sorted.map(k =>
      s"$path.${ObjectStoreRules.show(k)}: unknown column, not in the column contract for ${table.name}"
    )
    val absent = table.rules.flatMap { rule =>
      row.value.get(rule.column) match
        case None => Some(s"$path.${rule.column}: is missing")
        case Some(ujson.Null) if !rule.nullable => Some(s"$path.${rule.column}: must not be null")
        case _ => None
    }
    unknown ++ absent

  /** The row as the core decoder takes it: only the columns of the core record. */
  def coreRow(table: TableColumns, row: ujson.Obj): ujson.Obj =
    val keep = table.coreColumns
    ujson.Obj.from(row.value.toVector.filter(kv => keep.contains(kv._1)))
