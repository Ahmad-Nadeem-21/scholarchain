package scholarchain.services.explain

import scholarchain.core.ids.QueryId
import scholarchain.core.model.{EvidenceBundle, QueryAudit, StageAudit}
import scholarchain.services.auth.{Permission, Principal}
import scholarchain.services.http.*
import scholarchain.services.query.{JobJson, JobJudge, QueryErrors}
import scholarchain.services.read.StoreReads
import scholarchain.storage.dynamodb.{
  EvidenceBundles,
  JobPhase,
  PlanRef,
  QueryLookup,
  QuerySessions,
  SessionRecord
}

/** What an explanation holds. It is built from stored records only: the session (state, plan
  * reference), the audit (stages, versions, counters, verification) and the evidence bundle (the
  * score of each item). It has no field for the question, a prompt, a model reply or reasoning, so
  * none can reach a response.
  */
final case class Explanation(
    record: SessionRecord,
    phase: JobPhase,
    audit: Option[QueryAudit],
    bundle: Option[EvidenceBundle]
)

object ExplainJson:
  private def opt[A](v: Option[A])(f: A => ujson.Value): ujson.Value =
    v.fold[ujson.Value](ujson.Null)(f)
  private def strs(v: Vector[String]): ujson.Value = ujson.Arr.from(v.map(ujson.Str(_)))

  /** A whole number as a JSON number (`ujson` writes a `Long` as a string). */
  private def n(v: Long): ujson.Value = ujson.Num(v.toDouble)

  private def plan(p: PlanRef): ujson.Value =
    ujson.Obj(
      "planVersion" -> p.planVersion,
      "planHash" -> p.planHash,
      "operations" -> strs(p.operations),
      "windows" -> strs(p.windows),
      "limits" -> ujson.Obj(
        "graphLimit" -> p.graphLimit,
        "vectorLimit" -> p.vectorLimit,
        "maxPathDepth" -> p.maxPathDepth
      ),
      "runId" -> p.runId,
      "snapshot" -> p.snapshot
    )

  private def stage(s: StageAudit): ujson.Value =
    ujson.Obj(
      "stage" -> s.stage.wire,
      "latencyMs" -> n(s.latencyMs),
      "retryCount" -> s.retryCount,
      "inputTokens" -> opt(s.inputTokens)(i => ujson.Num(i.toDouble)),
      "outputTokens" -> opt(s.outputTokens)(i => ujson.Num(i.toDouble)),
      "modelId" -> opt(s.modelId)(ujson.Str(_)),
      "modelVersion" -> opt(s.modelVersion)(ujson.Str(_)),
      "promptVersion" -> opt(s.promptVersion)(ujson.Str(_)),
      "outputSchemaVersion" -> opt(s.outputSchemaVersion)(ujson.Str(_))
    )

  def of(e: Explanation): ujson.Value =
    val r = e.record
    val out = ujson.Obj(
      "queryId" -> r.queryId,
      "status" -> e.phase.wire,
      "stage" -> opt(r.stage)(s => ujson.Str(s.wire)),
      "createdAt" -> JobJson.instant(r.createdAt),
      "updatedAt" -> JobJson.instant(r.lastChange),
      "expiresAt" -> JobJson.instant(r.expiresAt),
      "plan" -> opt(r.plan)(plan)
    )
    out("audit") = e.audit.fold[ujson.Value](ujson.Null) { a =>
      ujson.Obj(
        "stages" -> ujson.Arr.from(a.stages.map(stage)),
        "versions" -> ujson.Obj(
          "promptVersion" -> opt(
            r.answer.map(_.promptVersion).orElse(r.plan.flatMap(_.promptVersion))
          )(ujson.Str(_)),
          "modelVersion" -> opt(
            r.answer.map(_.modelVersion).orElse(r.plan.flatMap(_.modelVersion))
          )(ujson.Str(_)),
          "metricVersions" -> strs(a.metricVersions),
          "graphRunId" -> opt(a.graphRunId)(ujson.Str(_)),
          "auditSchemaVersion" -> a.provenance.schemaVersion
        ),
        "researcherIds" -> strs(a.researcherIds),
        "evidence" -> ujson.Obj(
          "bundleId" -> opt(a.evidenceBundleId)(ujson.Str(_)),
          "evidenceIds" -> strs(a.evidenceIds),
          "scores" -> ujson.Arr.from(
            e.bundle.toVector.flatMap(b => b.graphEvidence ++ b.semanticContext).map { i =>
              ujson.Obj(
                "evidenceId" -> i.evidenceId,
                "evidenceType" -> i.evidenceType.wire,
                "score" -> opt(i.score)(ujson.Num(_))
              )
            }
          )
        ),
        "verification" -> ujson.Obj(
          "status" -> opt(a.verificationStatus)(s => ujson.Str(s.wire)),
          "counts" -> ujson.Obj(
            "verified" -> a.verificationCounts.verified,
            "partiallySupported" -> a.verificationCounts.partiallySupported,
            "unsupported" -> a.verificationCounts.unsupported,
            "conflicting" -> a.verificationCounts.conflicting
          )
        ),
        "counters" -> ujson.Obj(
          "totalLatencyMs" -> n(a.totalLatencyMs),
          "stageCount" -> a.stages.size,
          "retryCount" -> a.stages.map(_.retryCount).sum,
          "evidenceCount" -> a.evidenceIds.size,
          "researcherCount" -> a.researcherIds.size
        ),
        "answerHash" -> opt(a.answerHash)(ujson.Str(_)),
        "abstentionReason" -> opt(a.abstentionReason)(ujson.Str(_))
      )
    }
    out

/** The application service of the Explain API. */
final class ExplainService(reads: StoreReads, judge: JobJudge):
  /** The query ID is the incarnation ID (`qi:`), not the session (job) ID.
    *   - a malformed ID is 400 `VALIDATION_FAILED`, as for the job and evidence routes (the shape
    *     of an ID is public);
    *   - a legacy `qs:` ID (a session ID used as a query ID) is `NOT_FOUND` with the body of an
    *     unknown ID, and no store is called;
    *   - an unknown ID, another principal's query and an expired incarnation are all `NOT_FOUND`.
    *     The lookup of an expired incarnation holds no record, so its owner cannot be told from
    *     another principal; the answer is the same for both.
    */
  def explain(principal: Principal, queryId: String): Either[ApiFailure, Explanation] =
    for
      // The principal is checked on the record: the lookup does not check it.
      found <- ownQuery(principal, queryId)
      (record, audit) = found
      bundle <- audit.flatMap(_.evidenceBundleId) match
        case None => Right(None)
        case Some(id) =>
          EvidenceBundles
            .load(reads.dynamo, reads.objects, reads.ledger, reads.keys, id)
            .left
            .map(QueryErrors.fromRead(_))
            .flatMap(_.toRight(ApiFailure.of(ApiError.IntegrityFailure)).map(Some(_)))
    yield Explanation(record, judge.phase(record), audit, bundle)

  private def ownQuery(
      principal: Principal,
      queryId: String
  ): Either[ApiFailure, (SessionRecord, Option[QueryAudit])] =
    if QueryId.isLegacy(queryId) then Left(ApiFailure.of(ApiError.NotFound))
    else if !QueryId.isValid(queryId) then Left(ApiFailure.invalid("The ID is not a query ID."))
    else
      QuerySessions
        .lookupByQueryId(reads.dynamo, reads.ledger, queryId, reads.now)
        .left
        .map(QueryErrors.fromRead(_))
        .flatMap {
          case QueryLookup.Live(r, audit) if r.principal == principal.keyId => Right((r, audit))
          case _ => Left(ApiFailure.of(ApiError.NotFound))
        }

/** `GET /v1/explain/{queryId}`, permission `audit`.
  *
  * Returns how the answer was made, from stored records: the plan reference (operations, windows,
  * plan hash and version, limits), the stages that ran with their latency, retries, tokens and
  * model, prompt and schema versions, the evidence IDs and the retrieval score of each item, the
  * claim counts and the verification status. It never returns the question, a prompt, a model's raw
  * output or any reasoning: the response is built from fields that do not hold them. A query still
  * running shows what exists (`audit` is null until the query ends).
  *
  * `{queryId}` is the incarnation query ID (`qi:`) from the query response, not the job ID.
  *
  * Errors: 400 for a malformed ID; 404 for another principal's query, an unknown ID, a legacy `qs:`
  * ID and an expired query (the lookup of an expired incarnation holds no owner, so 410 cannot be
  * given without telling other principals that it existed); 500 `INTEGRITY_FAILURE`; 503 when a
  * store is down or its breaker is open.
  */
final class ExplainRoute(service: ExplainService) extends Route:
  val method = "GET"
  val pattern = "/v1/explain/{queryId}"
  val auth: AuthRequirement = AuthRequirement.Needs(Permission.Audit)

  def handle(ctx: RequestContext, req: ApiRequest): Either[ApiFailure, ApiResponse] =
    for
      principal <- ctx.principal.toRight(ApiFailure.unauthorized)
      e <- service.explain(principal, req.pathParams("queryId"))
    yield ApiResponse.json(200, ExplainJson.of(e))
