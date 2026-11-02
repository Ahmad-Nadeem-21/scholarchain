package scholarchain.services.ops

import scholarchain.rag.prompt.PromptLibrary
import scholarchain.rag.runtime.RuntimeHealth
import scholarchain.services.auth.Permission
import scholarchain.services.http.*
import scholarchain.services.resilience.{BreakerState, Downstream, Resilience}

/** Readiness: can this instance take traffic now? It is separate from liveness on purpose. A
  * process that is alive but cannot serve (a port never opened, an embedding model that is not the
  * served run's, prompts missing) is NOT ready, and the load balancer stops sending it requests
  * without the orchestrator killing it.
  *
  * Each check returns the codes of what is wrong, empty when fine. The codes are fixed tokens; a
  * check never returns a message, a path, an ARN, a run ID or an error text.
  */
final class Readiness(checks: Vector[() => Vector[String]]):
  /** Every code of every check, in check order, without repeats. */
  def notReadyCodes(): Vector[String] =
    checks.flatMap { check =>
      try check()
      catch case scala.util.control.NonFatal(_) => Vector(Readiness.CheckFailed)
    }.distinct

object Readiness:
  val GraphPortNotOpen = "GRAPH_PORT_NOT_OPEN"
  val VectorPortNotOpen = "VECTOR_PORT_NOT_OPEN"
  val PromptsNotLoaded = "PROMPTS_NOT_LOADED"
  val CheckFailed = "READINESS_CHECK_FAILED"
  val GraphBreakerOpen = "GRAPH_BREAKER_OPEN"

  /** Both read ports have been opened and are held, and the runtime health signal reports ready
    * (today: no embedding model mismatch). The codes of the signal pass through unchanged, for
    * example `EMBEDDING_MODEL_MISMATCH`.
    */
  def ports(health: RuntimeHealth): () => Vector[String] = () =>
    val snap = health.snapshot()
    Vector(
      Option.when(snap.graph.runId.isEmpty)(GraphPortNotOpen),
      Option.when(snap.vector.runId.isEmpty)(VectorPortNotOpen)
    ).flatten ++ snap.notReadyCodes

  /** Not ready while the graph breaker is open. Reason: the graph is the only store every analysis
    * route needs, so an instance that fails fast on it can serve little, and the load balancer
    * should prefer an instance whose breaker is closed. Liveness is unaffected (a dependency outage
    * must not restart a healthy process). The breaker reads as half-open once its open period has
    * passed, so the instance reports ready again and a trial request can close the breaker; a
    * not-ready instance that received no traffic could never recover otherwise.
    */
  def graphBreaker(resilience: Resilience): () => Vector[String] = () =>
    if resilience.breaker(Downstream.Graph).view == BreakerState.Open then Vector(GraphBreakerOpen)
    else Vector.empty

  /** The runtime prompts the query path needs are in the loaded library. */
  def prompts(library: PromptLibrary, required: Vector[String]): () => Vector[String] = () =>
    if required.forall(id => library.get(id).isDefined) then Vector.empty
    else Vector(PromptsNotLoaded)

/** `GET /healthz`: liveness. It answers 200 as long as the process can run this code. It touches no
  * port, no store and no model, so a dependency outage never makes the orchestrator restart a
  * healthy process.
  */
final class HealthzRoute extends Route:
  val method = "GET"
  val pattern = "/healthz"
  val auth: AuthRequirement = AuthRequirement.Public

  /** A failing liveness probe makes the orchestrator restart a healthy but busy task, so liveness
    * is answered when the pool is full. The accepting thread is a single thread, so these answers
    * are serialized: a flood of probes cannot start threads or occupy workers. Readiness is NOT
    * exempt: it reads port state, and a saturated instance reporting 503 there is the intended
    * signal to shed traffic.
    */
  override def servedWhenOverloaded: Boolean = true
  def handle(ctx: RequestContext, req: ApiRequest): Either[ApiFailure, ApiResponse] =
    Right(ApiResponse.json(200, ujson.Obj("status" -> "alive")))

/** `GET /readyz`: readiness. 200 `{"status":"ready"}`, or 503 with the codes that say why. The body
  * holds nothing else about the deployment: no run ID, no model name, no endpoint, no version. The
  * request and trace IDs are echoed so a failed probe can be found in the logs.
  */
final class ReadyzRoute(readiness: Readiness) extends Route:
  val method = "GET"
  val pattern = "/readyz"
  val auth: AuthRequirement = AuthRequirement.Public
  def handle(ctx: RequestContext, req: ApiRequest): Either[ApiFailure, ApiResponse] =
    val codes = readiness.notReadyCodes()
    if codes.isEmpty then Right(ApiResponse.json(200, ujson.Obj("status" -> "ready")))
    else
      Right(
        ApiResponse.json(
          503,
          ujson.Obj(
            "status" -> "not_ready",
            "notReadyCodes" -> ujson.Arr.from(codes.map(ujson.Str(_))),
            "traceId" -> ctx.traceId,
            "requestId" -> ctx.requestId
          )
        )
      )

/** `GET /metrics`: Prometheus text. It needs a bearer key with the `metrics` permission (see the
  * note on contract section 6 in `ServiceComposition`): the route is on the one API listener, so
  * the credential is what keeps it from the public.
  */
final class MetricsRoute(metrics: Metrics) extends Route:
  val method = "GET"
  val pattern = "/metrics"
  val auth: AuthRequirement = AuthRequirement.Needs(Permission.Metrics)
  def handle(ctx: RequestContext, req: ApiRequest): Either[ApiFailure, ApiResponse] =
    Right(
      ApiResponse(200, ApiBody.Text(metrics.render(), "text/plain; version=0.0.4; charset=utf-8"))
    )
