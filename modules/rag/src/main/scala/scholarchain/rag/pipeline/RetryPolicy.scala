package scholarchain.rag.pipeline

import scala.util.control.NonFatal

import scholarchain.core.model.{QueryStage, StageAudit}
import scholarchain.core.modelcall.{LlmPort, LlmRequest, LlmResponse, ModelCallError, TokenUsage}
import scholarchain.rag.plan.{Rejection, RejectionCode}

/** The one bounded retry policy of the runtime LLM stages (Phase 9, step 9d; spec "Retry malformed
  * structured output only within a bounded policy").
  *
  * Rules, for the planner and for answer synthesis alike:
  *   - `maxAttempts` is `runtime.structured_output_max_attempts` and counts ALL model calls of a
  *     stage, the first included, whether a call failed with a transient error or its reply was
  *     refused;
  *   - only a transient model error and a refused reply are retried; a permanent error or an
  *     invalid request ends the stage at once;
  *   - a retry after a refused reply carries a fixed notice made of the attempt numbers and the
  *     rejection CODES, never any model text; a retry after a transient error repeats the request;
  *   - there is no wait or backoff in this module (no clock is read for pacing); the model-call
  *     adapter owns throttling.
  */
final case class RetryPolicy(maxAttempts: Int):
  require(maxAttempts >= 1, "at least one attempt")

  /** True for an error that may be retried while attempts remain. */
  def retryable(e: ModelCallError): Boolean = e.retryable

  /** The notice added to the prompt of attempt `next` after a refused reply. */
  def notice(next: Int, rejections: Vector[Rejection]): String =
    RetryPolicy.notice(next, maxAttempts, rejections.map(_.code))

object RetryPolicy:
  def fromLimits(limits: RuntimeLimits): RetryPolicy =
    RetryPolicy(limits.runtime.structuredOutputMaxAttempts)

  /** The fixed notice text (identical to the 9a planner's, which now calls this function). */
  def notice(next: Int, max: Int, codes: Vector[RejectionCode]): String =
    s"Retry notice: this is attempt $next of $max. Your previous reply was rejected " +
      s"(${codes.map(_.wire).distinct.sorted.mkString(", ")}). " +
      "Reply with one valid JSON object of the schema and nothing else.\n\n"

  /** The longest notice any retry can carry (every code, the last attempt number). Prompt budgets
    * reserve this much so that a retry never pushes a prompt over the budget.
    */
  def noticeReserve(max: Int): Int =
    if max <= 1 then 0 else notice(max, max, RejectionCode.values.toVector).length

/** What one model call did, for the stage audit and for tests. */
final case class ModelAttempt(
    attempt: Int,
    latencyMs: Long,
    usage: Option[TokenUsage],
    outcome: ModelAttempt.Outcome
)

object ModelAttempt:
  enum Outcome:
    case Accepted
    case TransientError(message: String)
    case PermanentError(message: String)
    case Rejected(codes: Vector[RejectionCode])

/** Why a bounded structured call produced nothing. */
sealed trait CallFailure:
  def code: String
  def message: String

object CallFailure:
  /** The request could not be built (bound broken); no call was made for it. */
  final case class InvalidRequest(message: String) extends CallFailure:
    val code = "REQUEST_INVALID"

  /** The model call failed and cannot help: a permanent error, or a transient error on every
    * attempt. `attempts` is the number of model calls made.
    */
  final case class ModelFailed(error: ModelCallError, attempts: Int) extends CallFailure:
    val code = "MODEL_FAILED"
    def message: String = s"model call failed after $attempts call(s): ${error.message}"

  /** Every allowed attempt returned a refused reply (or the retry no longer fit the prompt budget).
    */
  final case class OutputRejected(attempts: Int, rejections: Vector[Rejection]) extends CallFailure:
    val code = "OUTPUT_REJECTED"
    def message: String =
      s"no valid output after $attempts attempt(s): " + rejections.map(
        _.code.wire
      ).distinct.mkString(
        ", "
      )

/** The generic loop of the policy. Used by answer synthesis; the planner keeps its own loop (9a)
  * and takes the attempt bound and notice from [[RetryPolicy]].
  */
object BoundedModelCall:

  /** The result of a stage's calls: the accepted value or a typed failure, and every attempt. */
  final case class Run[A](result: Either[CallFailure, A], attempts: Vector[ModelAttempt])

  /** Runs `llm` for at most `policy.maxAttempts` calls.
    *
    * @param request
    *   builds the request for an attempt from the retry notice (None on the first attempt); a Left
    *   ends the stage (for example the retry no longer fits the prompt budget)
    * @param accept
    *   checks a reply: the value, or the rejections; it must never throw on model text
    */
  def run[A](
      llm: LlmPort,
      policy: RetryPolicy,
      nanoTime: () => Long,
      request: Option[String] => Either[CallFailure, LlmRequest],
      accept: LlmResponse => Either[Vector[Rejection], A]
  ): Run[A] =
    val log = Vector.newBuilder[ModelAttempt]
    var made = 0
    var notice: Option[String] = None
    var lastRejections = Vector.empty[Rejection]
    var lastError: Option[ModelCallError] = None
    var result: Option[Either[CallFailure, A]] = None
    while result.isEmpty && made < policy.maxAttempts do
      request(notice) match
        case Left(f) =>
          result = Some(
            if made == 0 then Left(f) else Left(CallFailure.OutputRejected(made, lastRejections))
          )
        case Right(req) =>
          made += 1
          val attempt = made
          val t0 = nanoTime()
          val answer: Either[ModelCallError, LlmResponse] =
            try llm.complete(req)
            catch
              case NonFatal(e) =>
                Left(ModelCallError.Permanent(s"model call threw ${e.getClass.getSimpleName}"))
          val ms = math.max(0L, (nanoTime() - t0) / 1000000L)
          answer match
            case Left(e) if policy.retryable(e) =>
              log += ModelAttempt(attempt, ms, None, ModelAttempt.Outcome.TransientError(e.message))
              lastError = Some(e)
              lastRejections = Vector.empty
            case Left(e) =>
              log += ModelAttempt(attempt, ms, None, ModelAttempt.Outcome.PermanentError(e.message))
              result = Some(Left(CallFailure.ModelFailed(e, made)))
            case Right(response) =>
              val judged =
                try accept(response)
                catch
                  case NonFatal(_) =>
                    Left(Vector(Rejection(RejectionCode.SchemaViolation, "the checker failed")))
              judged match
                case Right(value) =>
                  log += ModelAttempt(attempt, ms, response.usage, ModelAttempt.Outcome.Accepted)
                  result = Some(Right(value))
                case Left(rejections) =>
                  log += ModelAttempt(
                    attempt,
                    ms,
                    response.usage,
                    ModelAttempt.Outcome.Rejected(rejections.map(_.code).distinct)
                  )
                  lastRejections = rejections
                  lastError = None
                  notice = Some(policy.notice(attempt + 1, rejections))
    val failure: Either[CallFailure, A] = result.getOrElse {
      if lastRejections.nonEmpty then Left(CallFailure.OutputRejected(made, lastRejections))
      else
        Left(
          CallFailure.ModelFailed(
            lastError.getOrElse(ModelCallError.Transient("no model call was made")),
            made
          )
        )
    }
    Run(failure, log.result())

  /** The stage audit of a model stage: latency of the whole stage, retries, token sums when every
    * call reported usage, and the model, prompt and schema versions (only when a call was made).
    */
  def stageAudit(
      stage: QueryStage,
      llm: LlmPort,
      attempts: Vector[ModelAttempt],
      latencyMs: Long,
      promptVersion: String,
      outputSchemaVersion: String
  ): StageAudit =
    val usages = attempts.map(_.usage)
    val allReported = attempts.nonEmpty && usages.forall(_.isDefined)
    val used = attempts.nonEmpty
    StageAudit(
      stage = stage,
      latencyMs = math.max(0L, latencyMs),
      retryCount = math.max(0, attempts.size - 1),
      inputTokens = Option.when(allReported)(usages.flatten.map(_.inputTokens).sum),
      outputTokens = Option.when(allReported)(usages.flatten.map(_.outputTokens).sum),
      modelId = Option.when(used)(llm.model.modelId),
      modelVersion = Option.when(used)(llm.model.modelVersion),
      promptVersion = Some(promptVersion),
      outputSchemaVersion = Option.when(used)(outputSchemaVersion)
    )
end BoundedModelCall
