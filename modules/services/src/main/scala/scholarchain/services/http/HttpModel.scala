package scholarchain.services.http

import scholarchain.services.ServiceClock
import scholarchain.services.auth.{Permission, Principal}

/** A body the API writes. */
enum ApiBody:
  case Json(value: ujson.Value)
  case Text(text: String, contentType: String)

/** One response, before the shell adds the request ID, trace ID and the fixed security headers.
  *
  * @param replay
  *   true when the body is the stored result of an earlier request with the same Idempotency-Key;
  *   the shell adds `Idempotent-Replay: true`
  */
final case class ApiResponse(
    status: Int,
    body: ApiBody,
    replay: Boolean = false,
    extraHeaders: Vector[(String, String)] = Vector.empty
)

object ApiResponse:
  def json(status: Int, value: ujson.Value): ApiResponse = ApiResponse(status, ApiBody.Json(value))

/** What a route sees of a request. Path parameters, allowed query parameters and the body are
  * already extracted and bounded by the shell; headers are looked up case-insensitively.
  */
final case class ApiRequest(
    method: String,
    pathParams: Map[String, String],
    query: Map[String, String],
    headers: String => Option[String],
    body: Array[Byte]
)

/** The per-request facts every route and log line shares.
  *
  * @param requestId
  *   the client's `X-Request-Id` when well formed, else generated; for correlation only
  * @param attemptId
  *   always generated; unique to this received request (see `IdSource.attemptId`)
  * @param deadlineNanos
  *   `nanoTime` at which `services.request_timeout_ms` is used up
  */
final case class RequestContext(
    requestId: String,
    traceId: String,
    traceFlags: String,
    attemptId: String,
    clock: ServiceClock,
    deadlineNanos: Long,
    principal: Option[Principal] = None
):
  /** Milliseconds left of this request's time limit, never negative. */
  def remainingMs: Long = math.max(0L, (deadlineNanos - clock.nanoTime()) / 1000000L)

/** What a route needs from the caller. */
enum AuthRequirement:
  case Public
  case Needs(permission: Permission)

/** One entry of the route table. Routes are thin: they parse, validate, call an application service
  * and map its result to HTTP. A route holds no retrieval, ranking or verification logic.
  *
  * @param pattern
  *   path template with `{name}` segments, for example `/v1/jobs/{jobId}`; also the metrics label
  * @param readsBody
  *   true for a route with a JSON request body: the shell checks the content type and the size
  * @param queryParams
  *   the query parameters the route understands; any other one is a 400
  */
trait Route:
  def method: String
  def pattern: String
  def auth: AuthRequirement
  def readsBody: Boolean = false
  def queryParams: Set[String] = Set.empty

  /** True only for a route that is answered even when the request pool and its queue are full. It
    * then runs on the accepting thread, so it must be constant-time, read no body and touch no
    * port, store or model. Only liveness qualifies.
    */
  def servedWhenOverloaded: Boolean = false
  def handle(ctx: RequestContext, req: ApiRequest): Either[ApiFailure, ApiResponse]

object Route:
  private val Segment = "^\\{([a-zA-Z][a-zA-Z0-9]*)\\}$".r

  /** The values of `{name}` segments when `path` fits `pattern`; segments are matched whole. */
  def matchPath(pattern: String, path: String): Option[Map[String, String]] =
    val p = pattern.split("/", -1)
    val s = path.split("/", -1)
    if p.length != s.length then None
    else
      val bound = p.zip(s).map {
        case (Segment(name), value) =>
          if value.isEmpty then None else Some(Some(name -> value))
        case (lit, value) => if lit == value then Some(None) else None
      }
      if bound.exists(_.isEmpty) then None else Some(bound.flatten.flatten.toMap)
