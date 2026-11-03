package scholarchain.services.query

import scholarchain.services.ServiceLimits
import scholarchain.services.auth.Permission
import scholarchain.services.http.*

/** `POST /v1/query`.
  *
  * Thin by design: it checks the credentials' principal, the `Idempotency-Key` header and the body,
  * calls [[QueryService]], and maps the reply to HTTP. Retrieval, planning, ranking, synthesis and
  * verification are not here.
  *
  * Status codes:
  *   - 200 `ANSWERED`: an evidence-backed answer; 200 `ABSTAINED`: the system cannot answer from
  *     the evidence it has (ambiguous name, no evidence, no path), which is a result about the
  *     data, not a fault of the request;
  *   - 202 with a job reference (`queryId`, `jobId`, `status`, `links`): the run was accepted and
  *     is not finished. It is the reply to `mode: async`, to a sync run that outlasts
  *     `services.sync_wait_ms`, and to a repeat of a key whose run is still going. The `Location`
  *     header names the job. The answer is read from `GET /v1/jobs/{jobId}/result`;
  *   - 422 `UNSUPPORTED_CONSTRAINT`: the question uses a constraint this release never answers (for
  *     example an institution filter). It is an error rather than a 200 abstention because the
  *     caller can correct it by changing the question, and a client must be able to tell "rephrase"
  *     from "no data";
  *   - the typed errors of [[ApiError]] otherwise.
  *
  * 504 `TIMEOUT` only when the request's own deadline was used up before the run was accepted.
  *
  * A repeat of the same key and body returns the stored result with `Idempotent-Replay: true` and
  * runs nothing.
  */
final class QueryRoute(service: QueryService, limits: ServiceLimits) extends Route:
  val method = "POST"
  val pattern = "/v1/query"
  val auth: AuthRequirement = AuthRequirement.Needs(Permission.Query)
  override val readsBody = true

  def handle(ctx: RequestContext, req: ApiRequest): Either[ApiFailure, ApiResponse] =
    for
      principal <- ctx.principal.toRight(ApiFailure.unauthorized)
      input <- QueryInput.parse(req.body, limits)
      key <- req.headers("Idempotency-Key").toRight(
        ApiFailure.invalid("The Idempotency-Key header is required.")
      )
      reply <- service.submit(principal, key, input, ctx)
    yield respond(reply)

  private def respond(reply: QueryReply): ApiResponse = reply match
    case QueryReply.Answered(answer, replay) =>
      ApiResponse(200, ApiBody.Json(QueryJson.answered(answer)), replay)
    case QueryReply.Abstained(id, code, summary, bundle, replay) =>
      ApiResponse(200, ApiBody.Json(QueryJson.abstained(Some(id), code, summary, bundle)), replay)
    case QueryReply.Accepted(jobId, queryId, phase, replay) =>
      ApiResponse(
        202,
        ApiBody.Json(QueryJson.accepted(jobId, queryId, phase)),
        replay,
        Vector("Location" -> s"/v1/jobs/$jobId")
      )
