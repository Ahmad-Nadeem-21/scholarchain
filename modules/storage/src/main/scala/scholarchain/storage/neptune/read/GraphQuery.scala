package scholarchain.storage.neptune.read

import scala.collection.immutable.SortedMap

import scholarchain.core.ids.{CanonicalOrder, ResearcherId}
import scholarchain.core.model.{CollaborationMetric, YearWindow}
import scholarchain.core.validation.Checks
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.RunPointer
import scholarchain.storage.s3.ObjectStoreRules

/** One query parameter value. Every value that comes from a caller travels only as a `QueryParam`
  * in the parameter map of a [[RenderedQuery]]; it is never written into query text.
  */
enum QueryParam:
  case Text(value: String)
  case Whole(value: Long)

  def toJson: ujson.Value = this match
    case Text(v) => ujson.Str(v)
    case Whole(v) => ujson.Num(v.toDouble)

  /** Characters in the value (a number counts as its decimal text). */
  def size: Int = this match
    case Text(v) => v.length
    case Whole(v) => v.toString.length

/** Bounds of the runtime query layer. They are ScholarChain code constants (D-12 item 4), not
  * request-derived: a request above a cap is refused, never silently clamped.
  */
object GraphQueryLimits:
  /** Most rows any template returns. */
  val MaxResults: Int = 100
  val DefaultResults: Int = 25

  /** Deepest coauthor hop count. The variable-length bound in the neighbourhood template is the
    * literal `*1..2`, because openCypher cannot take a path bound as a parameter; a test ties that
    * literal to this constant.
    */
  val MaxDepth: Int = 2

  /** Most parameters in one query. */
  val MaxParameters: Int = 8

  /** Longest text parameter, in characters. */
  val MaxParameterChars: Int = 256

  /** Longest already-normalized researcher name a name lookup accepts, in characters (below
    * [[MaxParameterChars]]). A longer string is not a personal name; it is refused, not cut.
    */
  val MaxNormalizedNameChars: Int = 200

  /** Most values kept of one per-candidate list (source author IDs, ORCIDs, affiliation IDs) in a
    * name-lookup result. The decoder keeps the first values in sorted order and reports the total,
    * so a cut list is visible (`BoundedIds.truncated`).
    */
  val MaxListedIds: Int = 20

  /** Client-side time budget for one query. Neptune's own `ExecuteOpenCypherQuery` request has no
    * per-request timeout field (the server-side limit is a cluster parameter), so the adapter
    * enforces this on its HTTP call.
    */
  val MinTimeoutMillis: Long = 100L
  val MaxTimeoutMillis: Long = 30000L
  val DefaultTimeoutMillis: Long = 5000L

/** The query text of each template: one string literal per template, so each is a compile-time
  * constant. Nothing here is built from a value. Labels, relationship types and property names are
  * the ones the loader writes (`GraphModel`, `GraphRunDecoder`); every runtime value is a `$name`
  * placeholder. No template contains a string or number literal for a value, and none can write
  * (each is `MATCH ... RETURN`).
  *
  * Per-window Researcher metrics are properties whose names hold the window (`m_2010_2014_...`).
  * Because a property name must be constant, the researcher template returns the node and the
  * decoder picks the window's properties from it.
  */
object GraphQueryText:
  /** The scope the graph records about itself (D-05): one `ScopeClaim` node, written by the loader
    * path only. It takes no parameter; the port reads it once, when it opens. `LIMIT 2` lets the
    * decoder see (and refuse) a graph that holds more than one claim.
    */
  final val RecordedScope: String =
    "MATCH (s:ScopeClaim) RETURN s.environment AS environment, s.runScope AS runScope LIMIT 2"

  /** The current-run pointer (D-32): the one `RunPointer` node the loader moves as its last step,
    * with the run ID and the window keys of that run as a JSON array, plus the pointer's monotonic
    * `generation` and per-load `loadToken` (D-34 item 2). It takes no parameter; the port reads it
    * once, right after the scope check, when it opens. `LIMIT 2` lets the decoder see (and refuse)
    * a graph that holds more than one pointer.
    */
  final val CurrentRun: String =
    "MATCH (p:RunPointer) RETURN p.runId AS runId, p.windowsJson AS windowsJson, " +
      "p.generation AS generation, p.loadToken AS loadToken LIMIT 2"

  /** Every data template serves only what the current run produced: Researcher nodes and
    * COAUTHORED_WITH relationships whose `prov_runId` is `$runId` (the pointer's run), so nothing a
    * different run left behind is returned. The run ID is a parameter like every other value.
    */
  final val ResearcherById: String =
    "MATCH (r:Researcher) WHERE id(r) = $researcherId AND r.prov_runId = $runId RETURN r LIMIT 1"

  final val CoauthorsInWindow: String =
    "MATCH (r:Researcher)-[e:COAUTHORED_WITH]-(c:Researcher) " +
      "WHERE id(r) = $researcherId AND e.window = $window AND r.prov_runId = $runId " +
      "AND c.prov_runId = $runId AND e.prov_runId = $runId " +
      "RETURN id(e) AS edgeId, id(c) AS coauthorId, c.displayName AS coauthorName, " +
      "e.window AS window, e.jointPublicationCount AS jointPublicationCount, " +
      "e.firstCollaborationYear AS firstCollaborationYear, " +
      "e.lastCollaborationYear AS lastCollaborationYear, e.policyVersion AS policyVersion, " +
      "e.representativeWorkIdsJson AS representativeWorkIdsJson, " +
      "e.evidenceTable AS evidenceTable, e.evidenceKey AS evidenceKey " +
      "ORDER BY e.jointPublicationCount DESC, id(c) ASC LIMIT $limit"

  /** The keyset-paged coauthors of one researcher in one window (P-5, `coauthors-page-v1`). Same
    * run-pinned filters and columns as [[CoauthorsInWindow]], but a stable TOTAL order by the
    * coauthor researcher ID (unique per researcher and window, so no tie-break is needed) and a
    * keyset bound: `id(c) > $after`. `$after` is always bound; the first page binds the empty
    * string, which sorts before every researcher ID, so the text is one constant (openCypher fails
    * on a parameter that is not supplied). `$fetchLimit` is the page limit plus one: the extra row
    * only tells the port that a next page exists.
    */
  final val CoauthorsPage: String =
    "MATCH (r:Researcher)-[e:COAUTHORED_WITH]-(c:Researcher) " +
      "WHERE id(r) = $researcherId AND e.window = $window AND r.prov_runId = $runId " +
      "AND c.prov_runId = $runId AND e.prov_runId = $runId AND id(c) > $after " +
      "RETURN id(e) AS edgeId, id(c) AS coauthorId, c.displayName AS coauthorName, " +
      "e.window AS window, e.jointPublicationCount AS jointPublicationCount, " +
      "e.firstCollaborationYear AS firstCollaborationYear, " +
      "e.lastCollaborationYear AS lastCollaborationYear, e.policyVersion AS policyVersion, " +
      "e.representativeWorkIdsJson AS representativeWorkIdsJson, " +
      "e.evidenceTable AS evidenceTable, e.evidenceKey AS evidenceKey " +
      "ORDER BY id(c) ASC LIMIT $fetchLimit"

  final val CoauthorEdgeBetween: String =
    "MATCH (a:Researcher)-[e:COAUTHORED_WITH]->(b:Researcher) " +
      "WHERE id(a) = $researcherA AND id(b) = $researcherB AND e.window = $window " +
      "AND a.prov_runId = $runId AND b.prov_runId = $runId AND e.prov_runId = $runId " +
      "RETURN id(e) AS edgeId, id(a) AS researcherA, id(b) AS researcherB, " +
      "e.window AS window, e.jointPublicationCount AS jointPublicationCount, " +
      "e.firstCollaborationYear AS firstCollaborationYear, " +
      "e.lastCollaborationYear AS lastCollaborationYear, e.policyVersion AS policyVersion, " +
      "e.representativeWorkIdsJson AS representativeWorkIdsJson, " +
      "e.evidenceTable AS evidenceTable, e.evidenceKey AS evidenceKey LIMIT 1"

  final val CoauthorNeighbourhood: String =
    "MATCH p = (r:Researcher)-[:COAUTHORED_WITH*1..2]-(n:Researcher) " +
      "WHERE id(r) = $researcherId AND id(n) <> $researcherId AND length(p) <= $maxDepth " +
      "AND all(x IN relationships(p) WHERE x.window = $window AND x.prov_runId = $runId) " +
      "AND all(y IN nodes(p) WHERE y.prov_runId = $runId) " +
      "RETURN id(n) AS neighbourId, n.displayName AS displayName, min(length(p)) AS hops " +
      "ORDER BY hops ASC, neighbourId ASC LIMIT $limit"

  /** The researchers a normalized name resolves to in the current run (D-02 Q1). The AuthorMention
    * nodes are immutable and survive from run to run, so the run is pinned on the RESOLVES_TO
    * relationship (`t`) and on the Researcher (`r`), not on the mention. Nothing is filtered by
    * identity status, outcome or confidence: a conflict, unresolved or rejected-only resolution is
    * a row like any other, carrying its status, outcomes and confidence range.
    *
    * The affiliation IDs are the researcher's own AFFILIATED_WITH relationships of this run (the
    * graph stores affiliation on the researcher, not on the mention). `$fetchLimit` is the
    * requested limit plus one, so the caller can tell a cut result from a complete one.
    */
  final val MentionsByNormalizedName: String =
    "MATCH (m:AuthorMention)-[t:RESOLVES_TO]->(r:Researcher) " +
      "WHERE m.normalizedName = $normalizedName AND t.prov_runId = $runId " +
      "AND r.prov_runId = $runId " +
      "OPTIONAL MATCH (r)-[a:AFFILIATED_WITH]->(i:Institution) WHERE a.prov_runId = $runId " +
      "RETURN id(r) AS researcherId, r.displayName AS displayName, " +
      "r.identityStatus AS identityStatus, r.identityPolicyVersion AS identityPolicyVersion, " +
      "r.mentionCount AS researcherMentionCount, count(DISTINCT m) AS nameMentionCount, " +
      "collect(DISTINCT m.sourceAuthorId) AS sourceAuthorIds, collect(DISTINCT m.orcid) AS orcids, " +
      "collect(DISTINCT t.resolutionStatus) AS resolutionStatuses, " +
      "collect(DISTINCT t.matchOutcome) AS matchOutcomes, " +
      "collect(DISTINCT t.policyVersion) AS resolutionPolicyVersions, " +
      "min(t.confidence) AS minConfidence, max(t.confidence) AS maxConfidence, " +
      "collect(DISTINCT id(i)) AS affiliationIds " +
      "ORDER BY nameMentionCount DESC, researcherId ASC LIMIT $fetchLimit"

  // ---- rank-by-metric-v1: one fixed text per rankable metric (D-02 Q3)
  //
  // A per-window metric is a property whose NAME holds the window (`m_2010_2014_...`), and Neptune
  // openCypher cannot compute a property key (`n[$key]` is not supported). So each text carries
  // the window as the fixed slot `@window@` (WindowSlot). The only way a slot is filled is
  // RankTexts: it copies the text once per (metric, window of the current run) when the port
  // opens, with digits taken from the pointer's validated window keys. A caller's window only
  // selects among those copies; no caller value is ever written into text.

  /** The fixed slot a window's `2010_2014` digits take in a rank text. */
  final val WindowSlot: String = "@window@"

  private final val RankHead: String =
    "MATCH (r:Researcher) WHERE r.prov_runId = $runId AND r.m_" + WindowSlot + "_runId = $runId "
  private final val RankTail: String =
    "ORDER BY metricValue DESC, researcherId ASC LIMIT $fetchLimit"
  private final val RankRequired: String =
    "RETURN id(r) AS researcherId, r.displayName AS displayName, r.m_" + WindowSlot + "_"
  private final val RankVersion: String =
    "r.m_" + WindowSlot + "_metricVersion AS metricVersion "

  private final val RankOptionalHead: String =
    RankHead + "AND r.m_" + WindowSlot + "_presentOptionalJson CONTAINS $presentNeedle AND r.m_" +
      WindowSlot + "_"

  final val RankPublicationCount: String =
    RankHead + RankRequired + "publicationCount AS metricValue, " + RankVersion + RankTail
  final val RankDistinctCoauthorCount: String =
    RankHead + RankRequired + "distinctCoauthorCount AS metricValue, " + RankVersion + RankTail
  final val RankTotalCoauthorOccurrences: String =
    RankHead + RankRequired + "totalCoauthorOccurrences AS metricValue, " + RankVersion + RankTail
  final val RankAverageCoauthorsPerPaper: String =
    RankHead + RankRequired + "averageCoauthorsPerPaper AS metricValue, " + RankVersion + RankTail
  final val RankMaximumCoauthorsOnOnePaper: String =
    RankHead + RankRequired + "maximumCoauthorsOnOnePaper AS metricValue, " + RankVersion +
      RankTail
  final val RankWeightedDegree: String =
    RankHead + RankRequired + "weightedDegree AS metricValue, " + RankVersion + RankTail

  /** Optional metrics: a researcher is a row only when the run produced the metric for it in this
    * window. The window's own `presentOptionalJson` list says which optional metrics the run
    * produced (D-32), so a value an older run left behind is not ranked. A missing metric is
    * excluded, never counted as 0.
    */
  final val RankBridge: String =
    RankOptionalHead + "bridgeScore IS NOT NULL " +
      "RETURN id(r) AS researcherId, r.displayName AS displayName, r.m_" + WindowSlot +
      "_bridgeScore AS metricValue, CASE WHEN r.m_" + WindowSlot +
      "_presentOptionalJson CONTAINS $methodNeedle THEN r.m_" + WindowSlot +
      "_bridgeMethod ELSE NULL END AS bridgeMethod, " + RankVersion + RankTail
  final val RankCoreness: String =
    RankOptionalHead + "coreness IS NOT NULL " + RankRequired + "coreness AS metricValue, " +
      RankVersion + RankTail

/** The closed set of runtime graph queries. There is no way to add a template at run time, and
  * [[GraphTemplate.parameterNames]] is exactly the set of `$placeholders` in its text.
  *
  * COAUTHORED_WITH edges are stored once, from the canonically smaller researcher ID to the larger
  * one (core `CanonicalOrder`): the edge-between template therefore needs the canonical order,
  * which [[GraphQueries.render]] applies.
  */
enum GraphTemplate(
    val id: String,
    val text: String,
    val parameterNames: Set[String],
    val rank: Option[RankSpec] = None
):
  /** Read once when a read port opens, to check the graph's recorded scope; not a caller query. */
  case RecordedScope
      extends GraphTemplate("recorded-scope-v1", GraphQueryText.RecordedScope, Set.empty)

  /** Read once when a read port opens, after the scope check, to learn the current run. */
  case CurrentRun
      extends GraphTemplate("current-run-v2", GraphQueryText.CurrentRun, Set.empty)
  case ResearcherById
      extends GraphTemplate(
        "researcher-by-id-v2",
        GraphQueryText.ResearcherById,
        Set("researcherId", "runId")
      )
  case CoauthorsInWindow
      extends GraphTemplate(
        "coauthors-in-window-v2",
        GraphQueryText.CoauthorsInWindow,
        Set("researcherId", "window", "limit", "runId")
      )
  case CoauthorEdgeBetween
      extends GraphTemplate(
        "coauthor-edge-between-v2",
        GraphQueryText.CoauthorEdgeBetween,
        Set("researcherA", "researcherB", "window", "runId")
      )
  case CoauthorNeighbourhood
      extends GraphTemplate(
        "coauthor-neighbourhood-v2",
        GraphQueryText.CoauthorNeighbourhood,
        Set("researcherId", "window", "maxDepth", "limit", "runId")
      )

  /** D-02 Q1: the candidate researchers of an already-normalized name, from the current run. */
  case MentionsByNormalizedName
      extends GraphTemplate(
        "mentions-by-normalized-name-v1",
        GraphQueryText.MentionsByNormalizedName,
        Set("normalizedName", "fetchLimit", "runId")
      )

  // D-02 Q3: rank-by-metric-v1, one fixed template per rankable metric. See RankSpec.
  case RankPublicationCount
      extends GraphTemplate(
        "rank-by-metric-v1:PUBLICATION_COUNT",
        GraphQueryText.RankPublicationCount,
        Set("fetchLimit", "runId"),
        Some(RankSpec(CollaborationMetric.PublicationCount, "publicationCount", RankValue.Count))
      )
  case RankDistinctCoauthorCount
      extends GraphTemplate(
        "rank-by-metric-v1:DISTINCT_COAUTHOR_COUNT",
        GraphQueryText.RankDistinctCoauthorCount,
        Set("fetchLimit", "runId"),
        Some(
          RankSpec(
            CollaborationMetric.DistinctCoauthorCount,
            "distinctCoauthorCount",
            RankValue.Count
          )
        )
      )
  case RankTotalCoauthorOccurrences
      extends GraphTemplate(
        "rank-by-metric-v1:TOTAL_COAUTHOR_OCCURRENCES",
        GraphQueryText.RankTotalCoauthorOccurrences,
        Set("fetchLimit", "runId"),
        Some(
          RankSpec(
            CollaborationMetric.TotalCoauthorOccurrences,
            "totalCoauthorOccurrences",
            RankValue.Count
          )
        )
      )
  case RankAverageCoauthorsPerPaper
      extends GraphTemplate(
        "rank-by-metric-v1:AVERAGE_COAUTHORS_PER_PAPER",
        GraphQueryText.RankAverageCoauthorsPerPaper,
        Set("fetchLimit", "runId"),
        Some(
          RankSpec(
            CollaborationMetric.AverageCoauthorsPerPaper,
            "averageCoauthorsPerPaper",
            RankValue.Ratio
          )
        )
      )
  case RankMaximumCoauthorsOnOnePaper
      extends GraphTemplate(
        "rank-by-metric-v1:MAXIMUM_COAUTHORS_ON_ONE_PAPER",
        GraphQueryText.RankMaximumCoauthorsOnOnePaper,
        Set("fetchLimit", "runId"),
        Some(
          RankSpec(
            CollaborationMetric.MaximumCoauthorsOnOnePaper,
            "maximumCoauthorsOnOnePaper",
            RankValue.Count
          )
        )
      )
  case RankWeightedDegree
      extends GraphTemplate(
        "rank-by-metric-v1:WEIGHTED_DEGREE",
        GraphQueryText.RankWeightedDegree,
        Set("fetchLimit", "runId"),
        Some(RankSpec(CollaborationMetric.WeightedDegree, "weightedDegree", RankValue.Ratio))
      )
  case RankBridge
      extends GraphTemplate(
        "rank-by-metric-v1:BRIDGE",
        GraphQueryText.RankBridge,
        Set("fetchLimit", "runId", "presentNeedle", "methodNeedle"),
        Some(
          RankSpec(
            CollaborationMetric.Bridge,
            "bridgeScore",
            RankValue.Ratio,
            optional = true,
            companion = Some("bridgeMethod")
          )
        )
      )
  case RankCoreness
      extends GraphTemplate(
        "rank-by-metric-v1:K_CORE",
        GraphQueryText.RankCoreness,
        Set("fetchLimit", "runId", "presentNeedle"),
        Some(RankSpec(CollaborationMetric.KCore, "coreness", RankValue.Count, optional = true))
      )

  /** P-5: keyset-paged coauthors, `coauthors-page-v1`. Declared last so the order of the earlier
    * templates is unchanged.
    */
  case CoauthorsPage
      extends GraphTemplate(
        "coauthors-page-v1",
        GraphQueryText.CoauthorsPage,
        Set("researcherId", "window", "after", "fetchLimit", "runId")
      )

  /** True when the text carries the window slot (a rank template). */
  def windowed: Boolean = rank.isDefined

object GraphTemplate:
  val All: Vector[GraphTemplate] = values.toVector

  /** The rank templates, one per rankable metric. */
  val Ranking: Vector[GraphTemplate] = All.filter(_.rank.isDefined)

  /** The rank template of a core metric; `None` for a metric that is not a per-researcher
    * per-window scalar (components, communities and shortest paths are not rankings).
    */
  def rankingOf(metric: CollaborationMetric): Option[GraphTemplate] =
    Ranking.find(_.rank.exists(_.metric == metric))

/** How a rankable metric is stored and read: the loader's property suffix (so
  * `m_<start>_<end>_<property>`), whether the run may leave it out of a window, and the companion
  * property returned with it (Bridge: its method). Which metrics are rankable is this closed list,
  * nothing else: P, C, T, A, M, W, bridge score and coreness (k-core).
  *
  * Not rankable, and so refused by name: CONNECTED_COMPONENT, COMMUNITY (identifiers, not
  * quantities; sizes are context in `researcher`), and SHORTEST_PATH (a pair property).
  */
final case class RankSpec(
    metric: CollaborationMetric,
    property: String,
    value: RankValue,
    optional: Boolean = false,
    companion: Option[String] = None
)

/** The stored kind of a ranked value: a whole count, or a real number. */
enum RankValue:
  case Count, Ratio

/** The rank texts of one run: the closed map (rank template x window of the pointer) from which
  * every rank query's text is taken. Built once, when the port opens, from the pointer's window
  * keys. A window key that is not `dddd-dddd` is left out of the map (it can never be asked for),
  * though the pointer has already refused such keys. The text of a request is looked up, never
  * built: a caller's window only chooses among these texts.
  */
final class RankTexts private (
    val windows: Vector[String],
    texts: Map[(GraphTemplate, String), String]
):
  def textFor(template: GraphTemplate, windowKey: String): Option[String] =
    texts.get((template, windowKey))

  /** Every text of the map (tests compare it with the template skeletons). */
  def all: Vector[((GraphTemplate, String), String)] =
    texts.toVector.sortBy(x => (x._1._1.id, x._1._2))

object RankTexts:
  private val Key = "^([0-9]{4})-([0-9]{4})$".r

  def of(run: RunPointer): RankTexts = keyed(run.windows)

  private[storage] def keyed(windows: Vector[String]): RankTexts =
    val built =
      for
        t <- GraphTemplate.Ranking
        w <- windows
        digits <- w match
          case Key(s, e) => Some(s"${s}_$e")
          case _ => None
      yield (t, w) -> t.text.replace(GraphQueryText.WindowSlot, digits)
    new RankTexts(windows, built.toMap)

/** A validated, bound query: the template's constant text plus the typed parameter map. Only
  * [[GraphQueries]] can make one, so a value the validators did not see never reaches an executor.
  * An executor sends `text` and `parametersJson` and nothing else (Neptune takes parameters as a
  * JSON object string next to the query).
  *
  * For a rank template `text` is the template's text with the window slot filled from [[RankTexts]]
  * (the closed map), and `windowKey` names the window of that copy. A real adapter sends `text` and
  * the parameters and ignores `windowKey`; the in-memory executor, which never parses text, reads
  * it instead.
  *
  * @param maxRows
  *   the most rows the executor may return; the read port refuses more
  * @param timeoutMillis
  *   the client-side time budget for the call
  */
final class RenderedQuery private[storage] (
    val template: GraphTemplate,
    val text: String,
    val parameters: SortedMap[String, QueryParam],
    val timeoutMillis: Long,
    val maxRows: Int,
    val windowKey: Option[String] = None
):
  def parametersJson: String =
    ujson.write(ujson.Obj.from(parameters.toVector.map((k, v) => k -> v.toJson)))

  override def toString: String = s"RenderedQuery(${template.id}, ${parameters.keys.mkString(",")})"

/** A typed runtime request. Each one maps to one template. */
sealed trait GraphQuery:
  def timeoutMillis: Long

/** A researcher with its per-window metrics. `window = None` returns the windows the CURRENT run
  * wrote for that researcher (a window another run left on the node is never returned). An empty
  * `metrics` for a served window means P = 0 in the current run: Spark writes a researcher's
  * metrics for a window only when P > 0, and a window the current run no longer wrote for this
  * researcher reads the same as one it never had (see `ResearcherView`).
  */
final case class ResearcherLookup(
    researcherId: String,
    window: Option[YearWindow] = None,
    timeoutMillis: Long = GraphQueryLimits.DefaultTimeoutMillis
) extends GraphQuery

/** Coauthors of a researcher in one window, with edge properties and the evidence pointer. */
final case class CoauthorsQuery(
    researcherId: String,
    window: YearWindow,
    limit: Int = GraphQueryLimits.DefaultResults,
    timeoutMillis: Long = GraphQueryLimits.DefaultTimeoutMillis
) extends GraphQuery

/** One page of the coauthors of a researcher in one window, ordered by coauthor researcher ID
  * (`coauthors-page-v1`). `cursor` is `None` for the first page, otherwise the opaque `next` of the
  * previous page; it is checked against the run the port serves, this window and this researcher.
  * `limit` is the page size (at most [[GraphQueryLimits.MaxResults]]).
  */
final case class CoauthorsPageQuery(
    researcherId: String,
    window: YearWindow,
    limit: Int = GraphQueryLimits.DefaultResults,
    cursor: Option[String] = None,
    timeoutMillis: Long = GraphQueryLimits.DefaultTimeoutMillis
) extends GraphQuery

/** One page of coauthors. `next` is the cursor of the following page, `None` on the last page. */
final case class CoauthorPage(rows: Vector[CoauthorView], next: Option[String])

/** The coauthor edge between two researchers in one window (either order). */
final case class CoauthorEdgeQuery(
    researcherA: String,
    researcherB: String,
    window: YearWindow,
    timeoutMillis: Long = GraphQueryLimits.DefaultTimeoutMillis
) extends GraphQuery

/** Researchers reachable over at most `maxDepth` COAUTHORED_WITH hops inside one window. */
final case class NeighbourhoodQuery(
    researcherId: String,
    window: YearWindow,
    maxDepth: Int = GraphQueryLimits.MaxDepth,
    limit: Int = GraphQueryLimits.DefaultResults,
    timeoutMillis: Long = GraphQueryLimits.DefaultTimeoutMillis
) extends GraphQuery

/** The candidate researchers of an ALREADY-NORMALIZED name (rag normalizes with the core text
  * normalization; this layer takes the result as given). The text must be non-blank, trimmed, at
  * most [[GraphQueryLimits.MaxNormalizedNameChars]] characters, without control characters. It is
  * bound as a parameter only. There is no window: identity facts are run-level, not windowed, and
  * coauthor context is the existing `coauthors` call.
  */
final case class MentionsByNormalizedNameQuery(
    normalizedName: String,
    limit: Int = GraphQueryLimits.DefaultResults,
    timeoutMillis: Long = GraphQueryLimits.DefaultTimeoutMillis
) extends GraphQuery

/** Researchers of one served window ordered by one metric, highest first (ties by researcher ID).
  * `metric` must be one of the rankable ones ([[GraphTemplate.rankingOf]]).
  */
final case class RankByMetricQuery(
    metric: CollaborationMetric,
    window: YearWindow,
    limit: Int = GraphQueryLimits.DefaultResults,
    timeoutMillis: Long = GraphQueryLimits.DefaultTimeoutMillis
) extends GraphQuery

object GraphQueries:
  import GraphQueryLimits.*

  private def shown(s: String): String = ObjectStoreRules.show(Option(s).getOrElse("null").take(64))

  private def researcher(name: String, id: String): Either[StorageError, String] =
    if id == null || !ResearcherId.isAnchored(id) then
      Left(StorageError.InvalidArgument(s"$name is not a scr:v2 researcher ID: ${shown(id)}"))
    else Right(id)

  private def window(name: String, w: YearWindow): Either[StorageError, YearWindow] =
    if w == null then Left(StorageError.InvalidArgument(s"$name is missing"))
    else
      val errs = Checks.window(name, w)
      if errs.isEmpty then Right(w)
      else Left(StorageError.InvalidArgument(errs.map(_.toString).mkString("; ")))

  private def limit(n: Int): Either[StorageError, Int] =
    if n < 1 then Left(StorageError.InvalidArgument(s"limit must be at least 1, got $n"))
    else if n > MaxResults then Left(StorageError.TooLarge("limit", n.toLong, MaxResults.toLong))
    else Right(n)

  private def depth(n: Int): Either[StorageError, Int] =
    if n < 1 then Left(StorageError.InvalidArgument(s"maxDepth must be at least 1, got $n"))
    else if n > MaxDepth then
      Left(StorageError.TooLarge("neighbourhood depth", n.toLong, MaxDepth.toLong))
    else Right(n)

  private def timeout(ms: Long): Either[StorageError, Long] =
    if ms < MinTimeoutMillis then
      Left(StorageError.InvalidArgument(s"timeoutMillis must be at least $MinTimeoutMillis"))
    else if ms > MaxTimeoutMillis then
      Left(StorageError.TooLarge("timeoutMillis", ms, MaxTimeoutMillis))
    else Right(ms)

  /** The scope read a port issues when it opens. It has no caller-supplied value. */
  private[storage] def renderRecordedScope(): Either[StorageError, RenderedQuery] =
    bind(GraphTemplate.RecordedScope, Map.empty, DefaultTimeoutMillis, 2)

  /** The current-run read a port issues right after the scope check. It has no value either. */
  private[storage] def renderCurrentRun(): Either[StorageError, RenderedQuery] =
    bind(GraphTemplate.CurrentRun, Map.empty, DefaultTimeoutMillis, 2)

  /** A window the current run does not serve is refused, not answered with nothing: an empty answer
    * for a window outside the run would read as "no collaboration", when the truth is "this graph
    * holds no data for that window".
    */
  private def served(
      w: YearWindow,
      run: RunPointer
  ): Either[StorageError, YearWindow] =
    if run.serves(w) then Right(w)
    else Left(StorageError.WindowNotServed(w.key, run.runId, run.windows))

  private def runParam(run: RunPointer): (String, QueryParam) =
    "runId" -> QueryParam.Text(run.runId)

  /** Validates a request and binds it to its template, for the graph's current run `run` (the
    * pointer the port read when it opened). A window outside the run's window set is refused. The
    * run ID travels as the `runId` parameter. Any failure returns before an executor is involved.
    */
  def render(q: GraphQuery, run: RunPointer): Either[StorageError, RenderedQuery] =
    if run == null then Left(StorageError.InvalidArgument("a query needs the current run"))
    else render(q, run, RankTexts.of(run))

  /** The keyset bound of a page: the empty string for the first page, otherwise the `after` of a
    * cursor that was issued for exactly this run, window and researcher. Anything else is refused.
    */
  private def cursorAfter(
      cursor: Option[String],
      run: RunPointer,
      win: YearWindow,
      researcherId: String
  ): Either[StorageError, String] =
    cursor match
      case None => Right("")
      case Some(c) =>
        CoauthorCursor.decode(c).flatMap { f =>
          if f.runId != run.runId then
            Left(StorageError.InvalidArgument("cursor was issued for another run"))
          else if f.window != win.key then
            Left(StorageError.InvalidArgument("cursor was issued for another window"))
          else if f.researcherId != researcherId then
            Left(StorageError.InvalidArgument("cursor was issued for another researcher"))
          else Right(f.after)
        }

  /** The name must be an already-normalized one: non-blank, trimmed, within
    * [[MaxNormalizedNameChars]], and free of control characters (ISO control, line and paragraph
    * separators, unpaired surrogates). It is refused, never repaired, so a name that was not
    * normalized by the caller shows up as an error and not as a silent empty result.
    */
  private def normalizedName(name: String): Either[StorageError, String] =
    def bad(why: String) = Left(StorageError.InvalidArgument(s"normalizedName $why"))
    if name == null then bad("is missing")
    else if name.trim.isEmpty then bad("is blank")
    else if name != name.trim then bad("has leading or trailing whitespace: it is not normalized")
    else if name.length > MaxNormalizedNameChars then
      Left(StorageError.TooLarge(
        "normalizedName",
        name.length.toLong,
        MaxNormalizedNameChars.toLong
      ))
    else if name.exists(c => Character.isISOControl(c) || c.toInt == 0x2028 || c.toInt == 0x2029)
    then
      bad("holds a control character")
    else if name.zipWithIndex.exists((c, i) => isLoneSurrogate(name, c, i)) then
      bad("holds an unpaired surrogate")
    else Right(name)

  private def isLoneSurrogate(s: String, c: Char, i: Int): Boolean =
    if Character.isHighSurrogate(c) then
      i + 1 >= s.length || !Character.isLowSurrogate(s.charAt(i + 1))
    else if Character.isLowSurrogate(c) then i == 0 || !Character.isHighSurrogate(s.charAt(i - 1))
    else false

  /** As [[render]], with the rank texts the port built when it opened. */
  def render(
      q: GraphQuery,
      run: RunPointer,
      ranks: RankTexts
  ): Either[StorageError, RenderedQuery] = q match
    case _ if run == null => Left(StorageError.InvalidArgument("a query needs the current run"))
    case _ if ranks == null || ranks.windows != run.windows =>
      Left(StorageError.InvalidArgument("the rank texts are not those of the current run"))
    case MentionsByNormalizedNameQuery(name, n, t) =>
      for
        nm <- normalizedName(name)
        l <- limit(n)
        _ <- timeout(t)
        // one more row than asked for: the extra row only tells the caller that the list was cut
        b <- bind(
          GraphTemplate.MentionsByNormalizedName,
          Map(
            "normalizedName" -> QueryParam.Text(nm),
            "fetchLimit" -> QueryParam.Whole(l.toLong + 1),
            runParam(run)
          ),
          t,
          l + 1
        )
      yield b
    case RankByMetricQuery(metric, w, n, t) =>
      for
        template <- rankTemplate(metric)
        win <- window("window", w).flatMap(served(_, run))
        l <- limit(n)
        _ <- timeout(t)
        text <- ranks.textFor(template, win.key).toRight(
          StorageError.InvalidArgument(s"no rank text for window ${win.key}")
        )
        b <- bindText(
          template,
          text,
          Some(win.key),
          rankParams(template, l, run),
          t,
          l + 1
        )
      yield b
    case ResearcherLookup(id, w, t) =>
      for
        r <- researcher("researcherId", id)
        _ <- w.fold[Either[StorageError, Unit]](Right(()))(x =>
          window("window", x).flatMap(served(_, run)).map(_ => ())
        )
        _ <- timeout(t)
        b <- bind(
          GraphTemplate.ResearcherById,
          Map("researcherId" -> QueryParam.Text(r), runParam(run)),
          t,
          1
        )
      yield b
    case CoauthorsQuery(id, w, n, t) =>
      for
        r <- researcher("researcherId", id)
        win <- window("window", w).flatMap(served(_, run))
        l <- limit(n)
        _ <- timeout(t)
        b <- bind(
          GraphTemplate.CoauthorsInWindow,
          Map(
            "researcherId" -> QueryParam.Text(r),
            "window" -> QueryParam.Text(win.key),
            "limit" -> QueryParam.Whole(l.toLong),
            runParam(run)
          ),
          t,
          l
        )
      yield b
    case CoauthorsPageQuery(id, w, n, cur, t) =>
      for
        r <- researcher("researcherId", id)
        win <- window("window", w).flatMap(served(_, run))
        l <- limit(n)
        _ <- timeout(t)
        after <- cursorAfter(cur, run, win, r)
        b <- bind(
          GraphTemplate.CoauthorsPage,
          Map(
            "researcherId" -> QueryParam.Text(r),
            "window" -> QueryParam.Text(win.key),
            "after" -> QueryParam.Text(after),
            // one more row than asked for: the extra row only says that a next page exists
            "fetchLimit" -> QueryParam.Whole(l.toLong + 1),
            runParam(run)
          ),
          t,
          l + 1
        )
      yield b
    case CoauthorEdgeQuery(a, b0, w, t) =>
      for
        ra <- researcher("researcherA", a)
        rb <- researcher("researcherB", b0)
        pair <- CanonicalOrder.pair(ra, rb).left.map(_ =>
          StorageError.InvalidArgument("a coauthor edge needs two different researchers")
        )
        win <- window("window", w).flatMap(served(_, run))
        _ <- timeout(t)
        b <- bind(
          GraphTemplate.CoauthorEdgeBetween,
          Map(
            "researcherA" -> QueryParam.Text(pair._1),
            "researcherB" -> QueryParam.Text(pair._2),
            "window" -> QueryParam.Text(win.key),
            runParam(run)
          ),
          t,
          1
        )
      yield b
    case NeighbourhoodQuery(id, w, d, n, t) =>
      for
        r <- researcher("researcherId", id)
        win <- window("window", w).flatMap(served(_, run))
        dd <- depth(d)
        l <- limit(n)
        _ <- timeout(t)
        b <- bind(
          GraphTemplate.CoauthorNeighbourhood,
          Map(
            "researcherId" -> QueryParam.Text(r),
            "window" -> QueryParam.Text(win.key),
            "maxDepth" -> QueryParam.Whole(dd.toLong),
            "limit" -> QueryParam.Whole(l.toLong),
            runParam(run)
          ),
          t,
          l
        )
      yield b

  /** The one place query text and parameters meet. The text is always the template's constant; the
    * parameters are checked for name, count, size and control characters but never inspected for
    * "dangerous" content, because they are data and never become query text. (Package-private so
    * tests can bind values that the domain validators would already have refused.)
    */
  private[storage] def bind(
      template: GraphTemplate,
      params: Map[String, QueryParam],
      timeoutMillis: Long,
      maxRows: Int
  ): Either[StorageError, RenderedQuery] =
    if template.windowed then
      Left(
        StorageError.InvalidArgument(
          s"template ${template.id} needs a window text from the rank texts of the run"
        )
      )
    else bindText(template, template.text, None, params, timeoutMillis, maxRows)

  /** The rank template of a metric, or a refusal naming the metric. */
  private def rankTemplate(metric: CollaborationMetric): Either[StorageError, GraphTemplate] =
    if metric == null then Left(StorageError.InvalidArgument("metric is missing"))
    else
      GraphTemplate.rankingOf(metric).toRight(
        StorageError.InvalidArgument(
          s"metric ${metric.wire} is not a per-researcher scalar and cannot be ranked; " +
            s"rankable: ${GraphTemplate.Ranking.flatMap(_.rank).map(_.metric.wire).mkString(", ")}"
        )
      )

  /** The parameters of a rank query. The two needles are code constants (a quoted metric name,
    * matched against the window's stored `presentOptionalJson` list); they are parameters so that
    * no text literal is needed in the query.
    */
  private def rankParams(
      template: GraphTemplate,
      limit: Int,
      run: RunPointer
  ): Map[String, QueryParam] =
    val base = Map[String, QueryParam](
      "fetchLimit" -> QueryParam.Whole(limit.toLong + 1),
      runParam(run)
    )
    template.rank.fold(base) { spec =>
      val needles =
        if spec.optional then
          Map[String, QueryParam]("presentNeedle" -> QueryParam.Text(quoted(spec.property))) ++
            spec.companion.map(c => "methodNeedle" -> QueryParam.Text(quoted(c)))
        else Map.empty[String, QueryParam]
      base ++ needles
    }

  /** The element of a stored JSON name list, as it appears in the list's text. */
  private[storage] def quoted(name: String): String = "\"" + name + "\""

  /** [[bind]] with the text given: the template's own for an ordinary template, or its copy for one
    * window from [[RankTexts]] (`windowKey` is then that window).
    */
  private[storage] def bindText(
      template: GraphTemplate,
      text: String,
      windowKey: Option[String],
      params: Map[String, QueryParam],
      timeoutMillis: Long,
      maxRows: Int
  ): Either[StorageError, RenderedQuery] =
    val sorted = SortedMap.from(params)
    if sorted.keySet != template.parameterNames then
      Left(
        StorageError.InvalidArgument(
          s"template ${template.id} takes parameters ${template.parameterNames.toVector.sorted.mkString(",")}"
        )
      )
    else if sorted.size > MaxParameters then
      Left(StorageError.TooLarge("query parameters", sorted.size.toLong, MaxParameters.toLong))
    else
      sorted.collectFirst {
        case (k, v) if v.size > MaxParameterChars => k -> v.size
      } match
        case Some((k, n)) =>
          Left(StorageError.TooLarge(s"parameter $k", n.toLong, MaxParameterChars.toLong))
        case None =>
          val ctrl = sorted.collectFirst {
            case (k, QueryParam.Text(v)) if v.exists(c => c < ' ' || c == '\u007f') => k
          }
          ctrl match
            case Some(k) =>
              Left(StorageError.InvalidArgument(s"parameter $k holds a control character"))
            case None =>
              Right(new RenderedQuery(template, text, sorted, timeoutMillis, maxRows, windowKey))
