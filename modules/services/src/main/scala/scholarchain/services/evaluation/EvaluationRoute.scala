package scholarchain.services.evaluation

import scholarchain.rag.evaluation.{
  EvaluationFailure,
  EvaluationRequest,
  PlanSource,
  RankedEvidence,
  RankedId,
  RankedList,
  RetrievalEvaluation,
  RetrievalEvaluator,
  RetrievalMode
}
import scholarchain.rag.json.StrictJson
import scholarchain.services.ServiceLimits
import scholarchain.services.auth.Permission
import scholarchain.services.http.*
import scholarchain.services.query.QueryInput

/** A validated `POST /v1/evaluation/retrieval` body. */
final case class EvaluationInput(
    question: String,
    modes: Vector[RetrievalMode],
    k: Int,
    plan: PlanSource
):
  def request: EvaluationRequest = EvaluationRequest(question, modes, k, plan)

object EvaluationInput:
  val Fields: Vector[String] = Vector("question", "modes", "k", "plan")

  /** Largest `k` the body parser accepts before the evaluator applies its own, configured bound. */
  private val ParseCeilingK = 1000000

  private def bad(detail: String) = Left(ApiFailure.invalid(detail))

  /** Strict UTF-8, strict JSON, an object with only the allowed fields. `plan`, when present, is a
    * JSON object (the planner-output-v2 document); it is handed to the evaluator as compact JSON
    * text and goes through the evaluator's own strict parse, schema allowlist, bounds and
    * grounding. No message echoes any content of the body.
    */
  def parse(body: Array[Byte], limits: ServiceLimits): Either[ApiFailure, EvaluationInput] =
    for
      text <- QueryInput.decode(body)
      json <- StrictJson.parse(text).left.map(_ => ApiFailure.of(ApiError.InvalidJson))
      obj <- json match
        case o: ujson.Obj => Right(o)
        case _ => bad("The body must be a JSON object.")
      _ <-
        if obj.value.keys.forall(Fields.contains) then Right(())
        else bad(s"Allowed fields: ${Fields.mkString(", ")}.")
      question <- obj.value.get("question") match
        case Some(ujson.Str(s)) => Right(s)
        case _ => bad("question is required and must be a string.")
      _ <- QueryInput.checkQuestion(question, limits)
      modes <- parseModes(obj.value.get("modes"))
      k <- obj.value.get("k") match
        case Some(ujson.Num(d)) if d.isWhole && d >= 1 && d <= ParseCeilingK => Right(d.toInt)
        case Some(_) => bad("k must be a whole number from 1 up to the configured maximum.")
        case None => bad("k is required.")
      plan <- obj.value.get("plan") match
        case None | Some(ujson.Null) => Right(PlanSource.Planner)
        case Some(o: ujson.Obj) => Right(PlanSource.Scripted(ujson.write(o)))
        case Some(_) => bad("plan must be a JSON object.")
    yield EvaluationInput(question, modes, k, plan)

  private def parseModes(v: Option[ujson.Value]): Either[ApiFailure, Vector[RetrievalMode]] =
    val allowed = RetrievalMode.values.map(_.wire).mkString(", ")
    v match
      case Some(a: ujson.Arr) if a.value.nonEmpty && a.value.size <= RetrievalMode.values.length =>
        val parsed = a.value.toVector.map {
          case ujson.Str(w) => RetrievalMode.parse(w)
          case _ => None
        }
        if parsed.exists(_.isEmpty) then bad(s"modes must be from: $allowed.")
        else
          val modes = parsed.flatten
          if modes.distinct.size != modes.size then bad("modes must not repeat.")
          else Right(modes)
      case _ => bad(s"modes is required: a non-empty list from $allowed.")

/** JSON of the evaluation response. Built from the evaluator's result fields only: the result has
  * no field for the question, a prompt or a model reply, so none can reach a response.
  */
object EvaluationJson:
  val SchemaVersion: String = "retrieval-evaluation-response-v1"

  private def strs(v: Vector[String]): ujson.Value = ujson.Arr.from(v.map(ujson.Str(_)))
  private def opt[A](v: Option[A])(f: A => ujson.Value): ujson.Value =
    v.fold[ujson.Value](ujson.Null)(f)
  private def int(n: Int): ujson.Value = ujson.Num(n.toDouble)

  private def rankedId(r: RankedId): ujson.Value =
    ujson.Obj(
      "rank" -> int(r.rank),
      "id" -> r.id,
      "kind" -> r.kind.wire,
      "side" -> r.side.wire,
      "score" -> opt(r.score)(ujson.Num(_)),
      "scoreKind" -> opt(r.scoreKind)(ujson.Str(_)),
      "evidenceIds" -> strs(r.evidenceIds)
    )

  private def rankedList(l: RankedList): ujson.Value =
    ujson.Obj(
      "kind" -> l.kind.wire,
      "total" -> int(l.total),
      "truncated" -> l.truncated,
      "items" -> ujson.Arr.from(l.items.map(rankedId))
    )

  private def evidence(e: RankedEvidence): ujson.Value =
    ujson.Obj(
      "rank" -> int(e.rank),
      "evidenceId" -> e.evidenceId,
      "evidenceType" -> e.evidenceType,
      "evidenceKind" -> opt(e.evidenceKind)(ujson.Str(_)),
      "side" -> e.side.wire,
      "role" -> e.role.wire,
      "score" -> opt(e.score)(ujson.Num(_)),
      "scoreKind" -> opt(e.scoreKind)(ujson.Str(_))
    )

  def one(r: RetrievalEvaluation): ujson.Value =
    ujson.Obj(
      "mode" -> r.mode.wire,
      "k" -> int(r.k),
      "queryId" -> r.queryId,
      "planOrigin" -> r.planOrigin.wire,
      "planHash" -> r.planHash,
      "operations" -> ujson.Arr.from(
        r.operations.map(o => ujson.Obj("operation" -> o.operation, "status" -> o.status))
      ),
      "graphRunId" -> r.graphRunId,
      "vectorRunId" -> opt(r.vectorRunId)(ujson.Str(_)),
      "snapshot" -> r.snapshot,
      "resolvedResearcherIds" -> strs(r.resolvedResearcherIds),
      "abstentionReason" -> opt(r.abstentionReason)(ujson.Str(_)),
      "evidenceTotal" -> int(r.evidenceTotal),
      "evidence" -> ujson.Arr.from(r.evidence.map(evidence)),
      "researchers" -> rankedList(r.researchers),
      "works" -> rankedList(r.works),
      "summaries" -> rankedList(r.summaries),
      "metricVersions" -> strs(r.metricVersions),
      "semantic" -> ujson.Obj(
        "upstream" -> r.semantic.upstream,
        "servedCalls" -> int(r.semantic.servedCalls),
        "failedCalls" -> int(r.semantic.failedCalls),
        "skippedCalls" -> int(r.semantic.skippedCalls),
        "withheldItems" -> int(r.semantic.withheldItems),
        "droppedItems" -> int(r.semantic.droppedItems),
        "modelMismatch" -> r.semantic.modelMismatch
      )
    )

  def of(results: Vector[RetrievalEvaluation]): ujson.Value =
    ujson.Obj("schemaVersion" -> SchemaVersion, "results" -> ujson.Arr.from(results.map(one)))

/** The evaluation failure to typed error mapping, in one place.
  *   - invalid request or refused scripted plan: 400 `VALIDATION_FAILED`;
  *   - graph unavailable: 503 `DOWNSTREAM_UNAVAILABLE`;
  *   - deadline: 504 `TIMEOUT`;
  *   - the planner model produced no plan, or the evidence could not be built: 502
  *     `UPSTREAM_FAILED`.
  *
  * The details are the evaluator's fixed texts and codes (bounds, plan-rejection wire codes,
  * planner failure codes): none holds the question, a model reply or a store error.
  */
object EvaluationErrors:
  def of(f: EvaluationFailure): ApiFailure = f match
    case EvaluationFailure.InvalidRequest(m) => ApiFailure.invalid(m.capitalize + ".")
    case p: EvaluationFailure.PlanRejected => ApiFailure.invalid(p.message.capitalize + ".")
    case p: EvaluationFailure.PlanFailed =>
      ApiFailure(ApiError.UpstreamFailed, Some(p.message.capitalize + "."))
    case EvaluationFailure.BuildFailed => ApiFailure(ApiError.UpstreamFailed)
    case EvaluationFailure.GraphUnavailable => ApiFailure.of(ApiError.DownstreamUnavailable)
    case _: EvaluationFailure.TimedOut => ApiFailure.of(ApiError.Timeout)

/** The application service of the evaluation API: a thin wrapper that keeps the route free of rag
  * types. It holds the read-only [[RetrievalEvaluator]] and nothing that writes.
  */
final class EvaluationService(evaluator: RetrievalEvaluator):
  def maxK: Int = evaluator.bounds.maxK

  def evaluate(input: EvaluationInput): Either[ApiFailure, Vector[RetrievalEvaluation]] =
    evaluator.evaluate(input.request).left.map(EvaluationErrors.of)

/** `POST /v1/evaluation/retrieval`, permission `query` (the same as `POST /v1/query`).
  *
  * A read-only experiment endpoint: per retrieval mode (GRAPH_ONLY, VECTOR_ONLY, FUSED) it returns
  * the ranked researcher, work and summary IDs the tier retrieves for a question, with ranks,
  * scores, operation notes and provenance (plan hash, run IDs, snapshot). It writes nothing (no
  * session, bundle, audit, idempotency or answer record), calls no synthesis model and needs no
  * `Idempotency-Key`: the request has no side effect, so a repeat is simply a new read. The
  * response does not repeat the question.
  *
  * The route exists only when `ServiceComposition.build` sees `services.evaluation_enabled` true
  * (env `SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED`, default false). When it is off the route is not
  * registered at all, so the path answers the same 404 `NOT_FOUND` as any path that does not exist
  * (a 403 would say the route is there).
  */
final class EvaluationRoute(service: EvaluationService, limits: ServiceLimits) extends Route:
  val method = "POST"
  val pattern = "/v1/evaluation/retrieval"
  val auth: AuthRequirement = AuthRequirement.Needs(Permission.Query)
  override val readsBody = true

  def handle(ctx: RequestContext, req: ApiRequest): Either[ApiFailure, ApiResponse] =
    for
      _ <- ctx.principal.toRight(ApiFailure.unauthorized)
      input <- EvaluationInput.parse(req.body, limits)
      _ <- Either.cond(ctx.remainingMs > 0L, (), ApiFailure.of(ApiError.Timeout))
      results <- service.evaluate(input)
    yield ApiResponse.json(200, EvaluationJson.of(results))
