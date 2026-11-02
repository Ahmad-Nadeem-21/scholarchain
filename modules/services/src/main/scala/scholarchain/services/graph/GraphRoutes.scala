package scholarchain.services.graph

import scholarchain.core.ids.ResearcherId
import scholarchain.core.model.YearWindow
import scholarchain.rag.graph.GraphSession
import scholarchain.rag.runtime.PortRefresher
import scholarchain.services.auth.Permission
import scholarchain.services.http.*
import scholarchain.services.query.QueryErrors
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.read.{
  CoauthorPage,
  CoauthorView,
  CoauthorsPageQuery,
  GraphQueryLimits,
  ResearcherLookup,
  ResearcherView,
  WindowMetricsView
}

/** The bounds of the graph exploration API, all from configuration.
  *
  * @param pageDefault
  *   `services.graph_page_default`
  * @param pageMax
  *   `services.graph_page_max` (at most storage's `GraphQueryLimits.MaxResults`)
  * @param callTimeoutMs
  *   the time one graph call may take, also sent to the graph as the query timeout
  */
final case class GraphApiBounds(pageDefault: Int, pageMax: Int, callTimeoutMs: Long):
  /** The query timeout the graph is given: the call timeout, inside storage's own range. */
  def queryTimeoutMs: Long =
    math.max(
      GraphQueryLimits.MinTimeoutMillis,
      math.min(callTimeoutMs, GraphQueryLimits.MaxTimeoutMillis)
    )

/** Parsing and validation shared by the graph routes. Every value is checked here, before a port is
  * called; a route never builds query text (the port binds parameters to fixed templates).
  */
object GraphParams:
  /** The only relationship the graph has. A closed set: anything else is refused. */
  val EdgeTypes: Set[String] = Set("COAUTHORED_WITH")

  /** Longest cursor accepted. A cursor is opaque and is passed to the port unchanged; this is a
    * protocol bound that keeps an absurd value away from the port, not the cursor's format.
    */
  val MaxCursorChars = 1024

  private val WindowKey = "^([0-9]{4})-([0-9]{4})$".r

  def nodeId(raw: String): Either[ApiFailure, String] =
    Either.cond(
      ResearcherId.isAnchored(raw),
      raw,
      ApiFailure.invalid("The ID is not a researcher ID.")
    )

  def window(raw: String): Either[ApiFailure, YearWindow] = raw match
    case WindowKey(s, e) if s.toInt <= e.toInt => Right(YearWindow(s.toInt, e.toInt))
    case _ => Left(ApiFailure.invalid("window must be YYYY-YYYY with the start year first."))

  /** Absent: the default. A number above the maximum is capped at the maximum. Not a whole number,
    * zero or negative: refused.
    */
  def limit(raw: Option[String], b: GraphApiBounds): Either[ApiFailure, Int] = raw match
    case None => Right(b.pageDefault)
    case Some(text) =>
      text.toIntOption.filter(_ >= 1) match
        case Some(n) => Right(math.min(n, b.pageMax))
        case None =>
          Left(ApiFailure.invalid(s"limit must be a whole number from 1 to ${b.pageMax}."))

  def edgeType(raw: Option[String]): Either[ApiFailure, String] = raw match
    case None => Right(EdgeTypes.head)
    case Some(t) if EdgeTypes.contains(t) => Right(t)
    case Some(_) =>
      Left(
        ApiFailure.invalid(s"edgeType must be one of ${EdgeTypes.toVector.sorted.mkString(", ")}.")
      )

  def cursor(raw: Option[String]): Either[ApiFailure, Option[String]] = raw match
    case None => Right(None)
    case Some(c)
        if c.nonEmpty && c.length <= MaxCursorChars && c.forall(ch => ch > ' ' && ch < 0x7f) =>
      Right(Some(c))
    case Some(_) => Left(ApiFailure.invalid("cursor is not valid."))

/** The graph session the routes read from, with the errors mapped. */
final class GraphReader(refresher: PortRefresher):
  def session(): Either[ApiFailure, GraphSession] =
    refresher.current().left.map(QueryErrors.fromStorage(_, None))

  def windowServed(s: GraphSession, w: YearWindow): Either[ApiFailure, YearWindow] =
    Either.cond(s.serves(w), w, ApiFailure.of(ApiError.WindowNotServed))

object GraphJson:
  /** A whole number as a JSON number. (`ujson` writes a `Long` as a string, which no client expects
    * for a count.)
    */
  private def n(v: Long): ujson.Value = ujson.Num(v.toDouble)

  private def opt[A](v: Option[A])(f: A => ujson.Value): ujson.Value =
    v.fold[ujson.Value](ujson.Null)(f)

  /** Every metric stays a field of its own; none is combined with another. */
  def metrics(m: WindowMetricsView): ujson.Value =
    ujson.Obj(
      "window" -> m.window.key,
      "publicationCount" -> n(m.publicationCount),
      "distinctCoauthorCount" -> n(m.distinctCoauthorCount),
      "totalCoauthorOccurrences" -> n(m.totalCoauthorOccurrences),
      "averageCoauthorsPerPaper" -> m.averageCoauthorsPerPaper,
      "maximumCoauthorsOnOnePaper" -> n(m.maximumCoauthorsOnOnePaper),
      "weightedDegree" -> m.weightedDegree,
      "componentId" -> m.componentId,
      "componentSize" -> n(m.componentSize),
      "inLargestComponent" -> m.inLargestComponent,
      "metricVersion" -> m.metricVersion,
      "communityId" -> opt(m.communityId)(ujson.Str(_)),
      "communitySize" -> opt(m.communitySize)(n),
      "bridgeScore" -> opt(m.bridgeScore)(ujson.Num(_)),
      "bridgeMethod" -> opt(m.bridgeMethod)(ujson.Str(_)),
      "coreness" -> opt(m.coreness)(n),
      "crossCommunityDegree" -> n(m.crossCommunityDegree),
      "crossCommunityWeight" -> n(m.crossCommunityWeight),
      "otherCommunitiesConnected" -> n(m.otherCommunitiesConnected),
      "maximumTeamWorkCount" -> n(m.maximumTeamWorkCount),
      "oversizeWorkCount" -> n(m.oversizeWorkCount),
      "maximumTeamWorkIds" -> ujson.Arr.from(m.maximumTeamWorkIds.map(ujson.Str(_)))
    )

  def node(v: ResearcherView, runId: String): ujson.Value =
    ujson.Obj(
      "nodeId" -> v.researcherId,
      "displayName" -> v.displayName,
      "identity" -> ujson.Obj(
        "status" -> v.identityStatus,
        "policyVersion" -> v.identityPolicyVersion,
        "mentionCount" -> n(v.mentionCount)
      ),
      "sourceDatasets" -> ujson.Arr.from(v.sourceDatasets.map(ujson.Str(_))),
      "metrics" -> ujson.Arr.from(v.metrics.map(metrics)),
      "runId" -> runId,
      "links" -> ujson.Obj("neighbors" -> s"/v1/graph/nodes/${v.researcherId}/neighbors")
    )

  def neighbor(c: CoauthorView): ujson.Value =
    ujson.Obj(
      "nodeId" -> c.coauthorId,
      "displayName" -> c.coauthorName,
      "edge" -> ujson.Obj(
        "edgeId" -> c.link.edgeId,
        "type" -> GraphParams.EdgeTypes.head,
        "window" -> c.link.window.key,
        "jointPublicationCount" -> n(c.link.jointPublicationCount),
        "firstCollaborationYear" -> c.link.firstCollaborationYear,
        "lastCollaborationYear" -> c.link.lastCollaborationYear,
        "policyVersion" -> c.link.policyVersion,
        "representativeWorkIds" -> ujson.Arr.from(c.link.representativeWorkIds.map(ujson.Str(_))),
        "evidence" -> ujson.Obj("table" -> c.link.evidence.table, "key" -> c.link.evidence.key)
      )
    )

  def page(
      nodeId: String,
      window: YearWindow,
      limit: Int,
      result: CoauthorPage,
      runId: String
  ): ujson.Value =
    val out = ujson.Obj(
      "nodeId" -> nodeId,
      "edgeType" -> GraphParams.EdgeTypes.head,
      "window" -> window.key,
      "depth" -> 1,
      "limit" -> limit,
      "runId" -> runId,
      "neighbors" -> ujson.Arr.from(result.rows.map(neighbor))
    )
    result.next.foreach(c => out("next") = c)
    out

/** `GET /v1/graph/nodes/{nodeId}`: one researcher with the identity facts and the metrics of the
  * served windows (all of them, or the one named by `window`). 404 when the graph holds no such
  * researcher; 422 `WINDOW_NOT_SERVED` for a window the served run does not cover.
  */
final class GraphNodeRoute(reader: GraphReader, bounds: GraphApiBounds) extends Route:
  val method = "GET"
  val pattern = "/v1/graph/nodes/{nodeId}"
  val auth: AuthRequirement = AuthRequirement.Needs(Permission.Read)
  override val queryParams: Set[String] = Set("window")

  def handle(ctx: RequestContext, req: ApiRequest): Either[ApiFailure, ApiResponse] =
    for
      _ <- ctx.principal.toRight(ApiFailure.unauthorized)
      id <- GraphParams.nodeId(req.pathParams("nodeId"))
      window <- req.query.get("window") match
        case None => Right(None)
        case Some(w) => GraphParams.window(w).map(Some(_))
      session <- reader.session()
      _ <- window.fold[Either[ApiFailure, Unit]](Right(()))(w =>
        reader.windowServed(session, w).map(_ => ())
      )
      found <- session.port
        .researcher(ResearcherLookup(id, window, bounds.queryTimeoutMs))
        .left
        .map(QueryErrors.fromStorage(_, None))
      view <- found.toRight(ApiFailure.of(ApiError.NotFound))
    yield ApiResponse.json(200, GraphJson.node(view, session.runId))

/** `GET /v1/graph/nodes/{nodeId}/neighbors?window=&limit=&cursor=&edgeType=`.
  *
  * One page of the coauthors of a researcher in one window, over `coauthorsPage`. Bounded in every
  * way the work order names:
  *   - depth: fixed at 1 (the response says `"depth": 1`; there is no depth parameter, and an
  *     unknown parameter is a 400);
  *   - result count: `limit` defaults to `services.graph_page_default` and is capped at
  *     `services.graph_page_max`; zero, negative and non-numeric values are 400;
  *   - edge types: a closed set with one member, `COAUTHORED_WITH`; any other value is a 400;
  *   - time: the call has the call timeout, and the same value is the graph query timeout.
  *
  * `window` is required. The `cursor` is opaque: it is passed to the port untouched, and a cursor
  * that is not this node's, this window's, this run's, or that was altered, is refused by the port
  * and answers 400. `next` is present exactly when another page exists.
  */
final class GraphNeighborsRoute(reader: GraphReader, bounds: GraphApiBounds) extends Route:
  val method = "GET"
  val pattern = "/v1/graph/nodes/{nodeId}/neighbors"
  val auth: AuthRequirement = AuthRequirement.Needs(Permission.Read)
  override val queryParams: Set[String] = Set("window", "limit", "cursor", "edgeType")

  def handle(ctx: RequestContext, req: ApiRequest): Either[ApiFailure, ApiResponse] =
    for
      _ <- ctx.principal.toRight(ApiFailure.unauthorized)
      id <- GraphParams.nodeId(req.pathParams("nodeId"))
      window <- req.query
        .get("window")
        .toRight(ApiFailure.invalid("window is required."))
        .flatMap(GraphParams.window)
      limit <- GraphParams.limit(req.query.get("limit"), bounds)
      _ <- GraphParams.edgeType(req.query.get("edgeType"))
      cursor <- GraphParams.cursor(req.query.get("cursor"))
      session <- reader.session()
      _ <- reader.windowServed(session, window)
      page <- session.port
        .coauthorsPage(CoauthorsPageQuery(id, window, limit, cursor, bounds.queryTimeoutMs))
        .left
        .map(failure)
    yield ApiResponse.json(200, GraphJson.page(id, window, limit, page, session.runId))

  /** A refused page request is the caller's cursor (the other inputs were checked above). */
  private def failure(e: StorageError): ApiFailure = e match
    case _: StorageError.InvalidArgument =>
      ApiFailure.invalid("cursor is not valid for this node, window and run.")
    case _: StorageError.WindowNotServed => ApiFailure.of(ApiError.WindowNotServed)
    case other => QueryErrors.fromStorage(other, None)
