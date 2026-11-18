package scholarchain.services.http

/** The closed set of errors the API returns. Each has a stable code, one HTTP status and one fixed
  * message. A message never carries request content, a secret, a stack trace or a downstream error
  * text: the only text that varies is composed by code from field names and configured numbers (see
  * [[ApiFailure.detail]]).
  *
  * The set is closed on purpose: a new failure mode is a new case here, with a status mapping and a
  * test, never a free-form string.
  */
enum ApiError(val code: String, val status: Int, val message: String):
  case InvalidJson extends ApiError("INVALID_JSON", 400, "The request body is not valid JSON.")
  case ValidationFailed
      extends ApiError("VALIDATION_FAILED", 400, "The request failed validation.")
  case Unauthorized
      extends ApiError("UNAUTHORIZED", 401, "A valid bearer API key is required.")
  case Forbidden
      extends ApiError("FORBIDDEN", 403, "This key is not allowed to use this operation.")
  case NotFound extends ApiError("NOT_FOUND", 404, "No such resource.")
  case Gone
      extends ApiError("EXPIRED", 410, "The resource existed and its retention period has passed.")
  case MethodNotAllowed
      extends ApiError("METHOD_NOT_ALLOWED", 405, "This method is not allowed on this path.")
  case IdempotencyConflict
      extends ApiError(
        "IDEMPOTENCY_CONFLICT",
        409,
        "This Idempotency-Key was already used with a different request."
      )
  case PayloadTooLarge
      extends ApiError("PAYLOAD_TOO_LARGE", 413, "The request body is too large.")
  case UnsupportedMediaType
      extends ApiError("UNSUPPORTED_MEDIA_TYPE", 415, "The request must be application/json.")
  case UnsupportedConstraint
      extends ApiError(
        "UNSUPPORTED_CONSTRAINT",
        422,
        "The question uses a constraint this release does not support."
      )
  case WindowNotServed
      extends ApiError(
        "WINDOW_NOT_SERVED",
        422,
        "The served graph run does not cover the requested window."
      )
  case Overloaded
      extends ApiError("OVERLOADED", 503, "The service is at capacity. Retry later.")
  case DownstreamUnavailable
      extends ApiError(
        "DOWNSTREAM_UNAVAILABLE",
        503,
        "A dependency of the service is unavailable. Retry later."
      )
  case IntegrityFailure
      extends ApiError(
        "INTEGRITY_FAILURE",
        500,
        "Stored data failed its integrity check and was not served."
      )
  case Internal extends ApiError("INTERNAL", 500, "The service failed to handle the request.")
  case Timeout
      extends ApiError("TIMEOUT", 504, "The request did not finish within its time limit.")

  /** A model or evidence-building step the request depends on failed (retrieval evaluation only).
    */
  case UpstreamFailed
      extends ApiError("UPSTREAM_FAILED", 502, "A processing step of the service failed.")

/** One failed request, ready to be written.
  *
  * @param detail
  *   optional extra text, composed by code from field names and configured numbers; never request
  *   content. It is appended to the fixed message.
  * @param queryId
  *   the query's ID when one exists (a timed-out query can be fetched again with the same key)
  * @param challenge
  *   true for a 401: the response carries `WWW-Authenticate: Bearer`
  * @param allow
  *   the `Allow` header of a 405
  * @param retryAfterSeconds
  *   the `Retry-After` header of a 503 (an open breaker says exactly how long); when absent the
  *   shell sets one for every 503
  */
final case class ApiFailure(
    error: ApiError,
    detail: Option[String] = None,
    queryId: Option[String] = None,
    challenge: Boolean = false,
    allow: Option[String] = None,
    retryAfterSeconds: Option[Int] = None
):
  def message: String = error.message + detail.fold("")(" " + _)

object ApiFailure:
  def of(error: ApiError): ApiFailure = ApiFailure(error)
  def invalid(detail: String): ApiFailure =
    ApiFailure(ApiError.ValidationFailed, Some(detail))
  def unauthorized: ApiFailure = ApiFailure(ApiError.Unauthorized, challenge = true)
