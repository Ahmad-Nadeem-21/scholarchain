package scholarchain.services.query

import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction}
import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.ids.ContentHash
import scholarchain.core.model.AnswerResponse
import scholarchain.rag.json.StrictJson
import scholarchain.services.ServiceLimits
import scholarchain.services.http.{ApiError, ApiFailure}
import scholarchain.storage.dynamodb.JobPhase

/** How the caller wants the answer delivered. */
enum QueryMode(val wire: String):
  /** Wait for the answer up to `services.sync_wait_ms`; a run that takes longer becomes a job. */
  case Sync extends QueryMode("sync")

  /** Return a 202 job reference at once; the answer is read from the job API. */
  case Async extends QueryMode("async")

/** A validated `POST /v1/query` body. */
final case class QueryInput(question: String, mode: QueryMode):
  /** `sha256:<hex>` of the canonical request: object keys in fixed order, every default filled in.
    * `{"question":"x"}` and `{"question":"x","mode":"sync"}` are the same request.
    */
  def digest: String =
    ContentHash.of(ujson.write(ujson.Obj("mode" -> mode.wire, "question" -> question)))

object QueryInput:
  val Fields: Vector[String] = Vector("question", "mode")

  private def bad(detail: String) = Left(ApiFailure.invalid(detail))

  /** Parses and validates a request body. The body is untrusted: it is decoded as strict UTF-8 and
    * strict JSON (no duplicate key, no trailing text, bounded depth), must be an object, and may
    * hold only the allowed fields. No message echoes any of its content.
    */
  def parse(body: Array[Byte], limits: ServiceLimits): Either[ApiFailure, QueryInput] =
    for
      text <- decode(body)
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
      _ <- checkQuestion(question, limits)
      mode <- obj.value.get("mode") match
        case None => Right(QueryMode.Sync)
        case Some(ujson.Str(w)) =>
          QueryMode.values.find(_.wire == w).toRight(
            ApiFailure.invalid(
              s"mode must be one of ${QueryMode.values.map(_.wire).mkString(", ")}."
            )
          )
        case Some(_) => bad("mode must be a string.")
    yield QueryInput(question, mode)

  private[services] def decode(body: Array[Byte]): Either[ApiFailure, String] =
    try
      Right(
        UTF_8.newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(body))
          .toString
      )
    catch case _: CharacterCodingException => Left(ApiFailure.of(ApiError.InvalidJson))

  private[services] def checkQuestion(q: String, limits: ServiceLimits): Either[ApiFailure, Unit] =
    if q.trim.isEmpty || q.length > limits.maxQuestionChars then
      bad(s"question must be 1 to ${limits.maxQuestionChars} characters.")
    else if q.exists(c => (c < ' ' && c != '\n' && c != '\t') || c == 0x7f) then
      bad("question must not contain control characters other than tab and line feed.")
    else Right(())

/** What the application service hands back to the route. */
enum QueryReply:
  /** An evidence-backed answer; `replay` is true for the stored result of an earlier request. */
  case Answered(answer: AnswerResponse, replay: Boolean)

  /** The query ended without an answer (ambiguous names, no evidence, ...). `summary` is None on a
    * replay: storage keeps the reason code and no text.
    */
  case Abstained(
      queryId: String,
      reasonCode: String,
      summary: Option[String],
      evidenceBundleId: Option[String],
      replay: Boolean
  )

  /** The run is not finished: a job reference (202). `replay` is true when the key had been seen
    * before (the reply then names the job that already exists). `jobId` is the session ID.
    * `queryId` is the incarnation query ID (`qi:`) of the stored session; it is `None` while the
    * session has not begun yet (a run only queued), because the ID is derived from the session's
    * creation time. A client reads it from the job once the session exists.
    */
  case Accepted(jobId: String, queryId: Option[String], phase: JobPhase, replay: Boolean)

/** JSON shapes of the query API. Every shape is built from stored or returned values; the contract
  * examples under `src/test/resources/examples` pin them.
  */
object QueryJson:
  /** Lines of a summary that state a limit of the answer. These labels are the fixed prefixes the
    * answer templates in rag write; the view is computed from the answer itself, so a stored answer
    * and a fresh one give the same `limitations`.
    */
  val LimitationPrefixes: Vector[String] = Vector(
    "Limitation:",
    "Not answered:",
    "Uncertainty:",
    "Missing evidence:",
    "Withheld, not stated as fact:"
  )

  def limitations(summary: String): Vector[String] =
    summary.linesIterator.map(_.trim).filter(l => LimitationPrefixes.exists(l.startsWith)).toVector

  def answered(a: AnswerResponse): ujson.Value =
    val evidenceIds = a.claims.flatMap(_.evidenceIds).distinct
    ujson.Obj(
      "queryId" -> a.queryId,
      "status" -> "ANSWERED",
      "verificationStatus" -> a.verificationStatus.wire,
      "summary" -> a.summary,
      "claims" -> ujson.Arr.from(a.claims.map { c =>
        ujson.Obj(
          "claimId" -> c.claimId,
          "text" -> c.text,
          "evidenceIds" -> ujson.Arr.from(c.evidenceIds.map(ujson.Str(_))),
          "verificationStatus" -> c.verificationStatus.wire,
          "uncertainty" -> c.uncertainty.fold[ujson.Value](ujson.Null)(ujson.Str(_))
        )
      }),
      "evidenceIds" -> ujson.Arr.from(evidenceIds.map(ujson.Str(_))),
      "evidenceBundleId" -> a.evidenceBundleId,
      "limitations" -> ujson.Arr.from(limitations(a.summary).map(ujson.Str(_))),
      "provenance" -> ujson.Obj(
        "runId" -> a.provenance.runId,
        "snapshot" -> a.provenance.snapshot,
        "promptVersion" -> a.provenance.promptVersion.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
        "modelVersion" -> a.provenance.modelVersion.fold[ujson.Value](ujson.Null)(ujson.Str(_))
      )
    )

  def abstained(
      queryId: Option[String],
      reasonCode: String,
      summary: Option[String],
      evidenceBundleId: Option[String]
  ): ujson.Value =
    ujson.Obj(
      "queryId" -> queryId.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "status" -> "ABSTAINED",
      "abstention" -> ujson.Obj(
        "reasonCode" -> reasonCode,
        "summary" -> summary.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
        "evidenceBundleId" -> evidenceBundleId.fold[ujson.Value](ujson.Null)(ujson.Str(_))
      )
    )

  /** The paths of one job: its state and its result. */
  def links(jobId: String): ujson.Value =
    ujson.Obj("job" -> s"/v1/jobs/$jobId", "result" -> s"/v1/jobs/$jobId/result")

  /** The 202 reply of `POST /v1/query`. The job ID is the session ID; the query ID is the
    * incarnation ID of the session (null until the session has begun).
    */
  def accepted(jobId: String, queryId: Option[String], phase: JobPhase): ujson.Value =
    ujson.Obj(
      "queryId" -> queryId.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "jobId" -> jobId,
      "status" -> phase.wire,
      "links" -> links(jobId)
    )
