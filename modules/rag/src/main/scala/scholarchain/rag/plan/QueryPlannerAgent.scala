package scholarchain.rag.plan

import scala.util.control.NonFatal

import scholarchain.core.ids.IdSyntax
import scholarchain.core.model.{
  CollaborationMetric,
  QueryOperation,
  QueryPlan,
  QueryStage,
  StageAudit
}
import scholarchain.core.modelcall.{
  LlmPort,
  LlmRequest,
  LlmResponse,
  ModelCallError,
  ModelCallLimits,
  StructuredOutputSpec,
  TokenUsage
}
import scholarchain.rag.json.{SchemaCheck, StrictJson}
import scholarchain.rag.pipeline.{RetryPolicy, RunContext, RuntimeLimits}
import scholarchain.rag.prompt.{PromptEscaping, PromptLibrary, PromptSpec, StructuredOutputs}

/** An operation the plan names that this release does not serve (decision D-02 Q5): the pipeline
  * answers with an explicit not-supported abstention and does not guess.
  */
final case class UnsupportedOperation(operation: QueryOperation, reason: String)

/** A plan that passed every check, plus what the later stages need to know about it.
  *
  * @param unsupported
  *   operations to abstain from. INSTITUTION_FILTER, or a plan that lists institutions, is not
  *   supported yet.
  * @param contextOnly
  *   operations that only select descriptive context (TOPIC_FILTER): they never change a graph
  *   metric or a path
  * @param openWindows
  *   periods the question started without an end ("since 2015") whose end year CODE took from the
  *   served windows; the answer states them
  */
final case class PlannedQuery(
    plan: QueryPlan,
    unsupported: Vector[UnsupportedOperation],
    contextOnly: Vector[QueryOperation],
    openWindows: Vector[OpenWindow] = Vector.empty,
    normalizations: Vector[Normalization] = Vector.empty
)

/** Why no plan was produced. The pipeline turns each into an abstaining answer. */
sealed trait PlannerFailure:
  def code: String
  def message: String

object PlannerFailure:
  /** The caller's input is unusable (blank question, blank query ID, no run). No model call. */
  final case class InvalidInput(message: String) extends PlannerFailure:
    val code = "PLANNER_INVALID_INPUT"

  /** The prompt (system plus user text) is longer than `runtime.prompt_budget_chars`. No model call
    * was made for it.
    */
  final case class OverBudget(chars: Int, budget: Int) extends PlannerFailure:
    val code = "PLANNER_OVER_BUDGET"
    def message: String = s"the planner prompt has $chars characters, the budget is $budget"

  /** The model call failed and cannot help: a permanent error, a refused request, or transient
    * errors on every attempt. `attempts` is the number of model calls made.
    */
  final case class ModelFailed(error: ModelCallError, attempts: Int) extends PlannerFailure:
    val code = "PLANNER_MODEL_FAILED"
    def message: String = s"model call failed after $attempts call(s): ${error.message}"

  /** Every allowed attempt returned a reply that was refused. `rejections` are the reasons for the
    * last reply.
    */
  final case class OutputRejected(attempts: Int, rejections: Vector[Rejection])
      extends PlannerFailure:
    val code = "PLANNER_OUTPUT_REJECTED"
    def message: String =
      s"no valid plan after $attempts attempt(s): " + rejections.map(
        _.code.wire
      ).distinct.mkString(", ")

    /** The closed `path / SPECIFIC_CODE` keys of the last reply's rejections (see
      * [[Rejection.pathCode]]): fixed wires and code-built paths, never model text. A harness
      * counts these to see which rule refused a schema-valid reply.
      */
    def pathCodes: Vector[String] = rejections.map(_.pathCode).distinct

/** What one model call did, for the stage audit and for tests. */
final case class PlannerCall(
    attempt: Int,
    latencyMs: Long,
    usage: Option[TokenUsage],
    outcome: PlannerCall.Outcome,
    rejections: Vector[Rejection] = Vector.empty,
    normalizations: Vector[Normalization] = Vector.empty
):
  /** `path / SPECIFIC_CODE` keys of this call's refusals (empty for an accepted call). */
  def pathCodes: Vector[String] = rejections.map(_.pathCode).distinct

object PlannerCall:
  enum Outcome:
    case Accepted
    case TransientError(message: String)
    case PermanentError(message: String)
    case Rejected(codes: Vector[RejectionCode])

/** The planner stage's result: the plan or a typed failure, every call it made, and the
  * `StageAudit` for `QueryStage.Plan` (latency of the stage including retries, retries, token sums
  * when every call reported usage, model and prompt and schema versions).
  */
final case class PlannerResult(
    outcome: Either[PlannerFailure, PlannedQuery],
    calls: Vector[PlannerCall],
    audit: StageAudit
)

/** QueryPlannerAgent: turns one question into a typed, validated `query-plan-v2` plan through an
  * [[LlmPort]], and nothing else. It builds no query text: the model's reply is data that must pass
  * a strict parse, the closed output schema, the allowlist of operations (the schema's enum,
  * checked against `QueryOperation` at construction), the core plan validator and the runtime
  * bounds. A refused reply is never repaired; it costs one attempt.
  *
  * Bounds (all from [[RuntimeLimits]], none hardcoded):
  *   - `runtime.prompt_budget_chars`: system plus user text; an over-budget question is refused
  *     before any call;
  *   - `runtime.planner_max_output_tokens`: the request's output bound;
  *   - `runtime.structured_output_max_attempts`: total model calls per plan (the first included),
  *     whether a call failed transiently or its reply was refused.
  *
  * The temperature is explicitly 0. A retry after a refused reply adds a fixed notice with the
  * attempt number and the rejection codes (never model text); a retry after a transient error
  * repeats the same request.
  */
final class QueryPlannerAgent private (
    llm: LlmPort,
    spec: PromptSpec,
    limits: RuntimeLimits,
    callLimits: ModelCallLimits,
    structuredOutput: StructuredOutputSpec,
    nanoTime: () => Long
):
  import QueryPlannerAgent.*

  def promptVersion: String = spec.version
  def outputSchemaVersion: String = spec.outputSchemaVersion

  /** The request text for a question, exactly as the model receives it (used by tests and by the
    * audit of prompt rendering).
    */
  def render(question: String, retryNotice: Option[String]): Either[String, (String, String)] =
    spec.renderUser(
      Map(
        "RETRY_NOTICE" -> retryNotice.getOrElse(""),
        "QUESTION_JSON" -> PromptEscaping.jsonStringLiteral(question)
      )
    ).map(user => (spec.system, user))

  def plan(
      queryId: String,
      question: String,
      run: RunContext,
      servedWindows: Vector[String] = Vector.empty
  ): PlannerResult =
    val start = nanoTime()
    val calls = Vector.newBuilder[PlannerCall]
    var made = 0

    def finish(outcome: Either[PlannerFailure, PlannedQuery]): PlannerResult =
      val log = calls.result()
      val elapsedMs = math.max(0L, (nanoTime() - start) / 1000000L)
      val usages = log.map(_.usage)
      val allReported = log.nonEmpty && usages.forall(_.isDefined)
      val modelUsed = log.nonEmpty
      PlannerResult(
        outcome,
        log,
        StageAudit(
          stage = QueryStage.Plan,
          latencyMs = elapsedMs,
          retryCount = math.max(0, log.size - 1),
          inputTokens = Option.when(allReported)(usages.flatten.map(_.inputTokens).sum),
          outputTokens = Option.when(allReported)(usages.flatten.map(_.outputTokens).sum),
          modelId = Option.when(modelUsed)(llm.model.modelId),
          modelVersion = Option.when(modelUsed)(llm.model.modelVersion),
          promptVersion = Some(spec.version),
          outputSchemaVersion = Option.when(modelUsed)(spec.outputSchemaVersion)
        )
      )

    if queryId == null || queryId.trim.isEmpty then
      finish(Left(PlannerFailure.InvalidInput("the query ID is blank")))
    else if question == null || question.trim.isEmpty then
      finish(Left(PlannerFailure.InvalidInput("the question is blank")))
    else if run == null || run.runId == null || run.snapshot == null then
      finish(Left(PlannerFailure.InvalidInput("the run context is missing")))
    else
      var notice: Option[String] = None
      var lastRejections = Vector.empty[Rejection]
      var lastError: Option[ModelCallError] = None
      var result: Option[Either[PlannerFailure, PlannedQuery]] = None
      val maxAttempts = RetryPolicy.fromLimits(limits).maxAttempts

      while result.isEmpty && made < maxAttempts do
        val attempt = made + 1
        render(question, notice) match
          case Left(m) => result = Some(Left(PlannerFailure.InvalidInput(m)))
          case Right((system, user)) =>
            val chars = system.length + user.length
            if chars > limits.runtime.promptBudgetChars then
              result = Some(
                if made == 0 then
                  Left(PlannerFailure.OverBudget(chars, limits.runtime.promptBudgetChars))
                else Left(PlannerFailure.OutputRejected(made, lastRejections))
              )
            else
              LlmRequest.of(
                Some(system),
                user,
                limits.runtime.plannerMaxOutputTokens,
                Temperature,
                callLimits,
                Some(structuredOutput)
              ) match
                case Left(e) => result = Some(Left(PlannerFailure.ModelFailed(e, made)))
                case Right(request) =>
                  made += 1
                  val t0 = nanoTime()
                  val answer: Either[ModelCallError, LlmResponse] =
                    try llm.complete(request)
                    catch
                      case NonFatal(e) =>
                        Left(
                          ModelCallError.Permanent(s"model call threw ${e.getClass.getSimpleName}")
                        )
                  val ms = math.max(0L, (nanoTime() - t0) / 1000000L)
                  answer match
                    case Left(e: ModelCallError.Transient) =>
                      calls += PlannerCall(
                        attempt,
                        ms,
                        None,
                        PlannerCall.Outcome.TransientError(e.message)
                      )
                      lastError = Some(e)
                      lastRejections = Vector.empty
                    case Left(e) =>
                      calls += PlannerCall(
                        attempt,
                        ms,
                        None,
                        PlannerCall.Outcome.PermanentError(e.message)
                      )
                      result = Some(Left(PlannerFailure.ModelFailed(e, made)))
                    case Right(response) =>
                      accept(response, queryId, question, run, servedWindows) match
                        case Right(planned) =>
                          calls += PlannerCall(
                            attempt,
                            ms,
                            response.usage,
                            PlannerCall.Outcome.Accepted,
                            Vector.empty,
                            planned.normalizations
                          )
                          result = Some(Right(planned))
                        case Left(rejections) =>
                          calls += PlannerCall(
                            attempt,
                            ms,
                            response.usage,
                            PlannerCall.Outcome.Rejected(rejections.map(_.code).distinct),
                            rejections
                          )
                          lastRejections = rejections
                          lastError = None
                          notice = Some(retryNotice(attempt + 1, maxAttempts, rejections))
      end while
      finish(result.getOrElse {
        if lastRejections.nonEmpty then Left(PlannerFailure.OutputRejected(made, lastRejections))
        else
          Left(
            PlannerFailure.ModelFailed(
              lastError.getOrElse(ModelCallError.Transient("no model call was made")),
              made
            )
          )
      })

  /** Strict parse, schema check, decode, map and plan checks of one reply. */
  private def accept(
      response: LlmResponse,
      queryId: String,
      question: String,
      run: RunContext,
      servedWindows: Vector[String]
  ): Either[Vector[Rejection], PlannedQuery] =
    if response.truncated then
      Left(Vector(Rejection(RejectionCode.Truncated, "the reply reached the output token bound")))
    else if response.text.trim.isEmpty then
      // no tool call came back (the port returns empty text then): refused as NOT_JSON, never repaired
      Left(Vector(Rejection(RejectionCode.NotJson, "the reply is empty")))
    else validated(response.text.trim, queryId, question, run, servedWindows)

  /** Validates a PRECOMPUTED plan reply (a `query-planner-output-v2` JSON document) exactly like a
    * model reply: strict parse, closed output schema (so the operations allowlist), decode, the
    * core plan validator, the runtime bounds, and the grounding of every name, year, topic, venue
    * and institution in `question`. No model call is made. Used by the retrieval evaluation, which
    * runs a benchmark question on a scripted plan so that planner variance is out of the
    * measurement. The text is data: it is never repaired, and it is bounded by
    * `runtime.prompt_budget_chars`.
    */
  def planFromReply(
      replyJson: String,
      queryId: String,
      question: String,
      run: RunContext,
      servedWindows: Vector[String] = Vector.empty
  ): Either[Vector[Rejection], PlannedQuery] =
    def bad(m: String) = Left(Vector(Rejection.plan(PlanRule.InvalidInput, m, "$")))
    if queryId == null || queryId.trim.isEmpty then bad("the query ID is blank")
    else if question == null || question.trim.isEmpty then bad("the question is blank")
    else if run == null || run.runId == null || run.snapshot == null then
      bad("the run context is missing")
    else if replyJson == null || replyJson.trim.isEmpty then
      Left(Vector(Rejection(RejectionCode.NotJson, "the plan is empty")))
    else if replyJson.length > limits.runtime.promptBudgetChars then
      Left(Vector(Rejection(
        RejectionCode.SchemaViolation,
        s"the plan has ${replyJson.length} characters, the bound is ${limits.runtime.promptBudgetChars}"
      )))
    else validated(replyJson.trim, queryId, question, run, servedWindows)

  private def validated(
      text: String,
      queryId: String,
      question: String,
      run: RunContext,
      servedWindows: Vector[String]
  ): Either[Vector[Rejection], PlannedQuery] =
    for
      json <- StrictJson.parse(text).left.map { e =>
        val code = e.code match
          case "duplicate-key" => RejectionCode.DuplicateKey
          case "truncated" => RejectionCode.Truncated
          case _ => RejectionCode.NotJson
        Vector(Rejection.of(code, s"${e.code} at ${e.offset}", "$"))
      }
      _ <- schemaRejections(json)
      out <- PlannerOutput.decode(json)
      mapped <- QueryPlanMapper.mapResolved(
        out,
        question,
        queryId,
        run,
        limits,
        spec.version,
        llm.model.modelVersion,
        servedWindows
      )
    yield
      val (plan, opens) = mapped
      val institutions =
        plan.operations.contains(QueryOperation.InstitutionFilter) || plan.institutions.nonEmpty
      PlannedQuery(
        plan,
        if institutions then
          Vector(UnsupportedOperation(QueryOperation.InstitutionFilter, InstitutionReason))
        else Vector.empty,
        plan.operations.filter(_ == QueryOperation.TopicFilter),
        opens,
        out.normalizations
      )

  private def schemaRejections(json: ujson.Value): Either[Vector[Rejection], Unit] =
    val vs = SchemaCheck.check(spec.compiledSchema, json)
    if vs.isEmpty then Right(())
    else
      Left(vs.take(MaxReported).map { v =>
        val code =
          if v.keyword == "additionalProperties" then RejectionCode.UnknownProperty
          else if v.keyword == "enum" &&
            (v.path.startsWith("$.operations") || v.path.endsWith(".operation"))
          then RejectionCode.OperationNotAllowed
          else RejectionCode.SchemaViolation
        // an unknown or odd key is model text: its path is never reported, only the object's
        val path =
          if v.keyword == "additionalProperties" || v.keyword == "control-character" then "$"
          else v.path
        Rejection.of(code, s"${v.path}: ${v.keyword}", path)
      })
end QueryPlannerAgent

object QueryPlannerAgent:
  /** The planner's temperature, explicit: planning is classification, so no sampling noise. */
  val Temperature: Double = 0.0

  val PromptId: String = "query-planner"

  /** The one forced tool of the stage (phase-14 D-03 item 1). */
  val PlannerToolName: String = StructuredOutputs.PlannerToolName
  val PlannerToolDescription: String = StructuredOutputs.PlannerToolDescription

  val InstitutionReason: String =
    "institution filtering is not supported by this release; the question can be answered without it"

  /** Most violations kept per refused reply. A log bound, not a policy value. */
  private val MaxReported = 10

  /** The shared policy's fixed notice text: rejection codes only, never model text. */
  private[plan] def retryNotice(next: Int, max: Int, rejections: Vector[Rejection]): String =
    RetryPolicy.notice(next, max, rejections.map(_.code))

  /** Builds the agent, or reports every configuration problem: the prompt exists, the schema's
    * operation enum is exactly `QueryOperation`'s wire values and its metric enum names only
    * rankable metrics, the model and prompt versions are version tokens (they go into plan
    * provenance), and the request bounds are valid.
    */
  def create(
      llm: LlmPort,
      prompts: PromptLibrary,
      limits: RuntimeLimits,
      nanoTime: () => Long = () => System.nanoTime()
  ): Either[Vector[String], QueryPlannerAgent] =
    prompts.get(PromptId) match
      case None => Left(Vector(s"no prompt '$PromptId' in the library"))
      case Some(spec) =>
        val problems = Vector.newBuilder[String]
        if !IdSyntax.isVersionToken(llm.model.modelVersion) then
          problems += "the model version is not a version token, so it cannot go into provenance"
        schemaEnum(spec.outputSchema, Vector("properties", "operations", "items")) match
          case Some(ops) =>
            if ops != QueryOperation.values.map(_.wire).toSet then
              problems += "the schema's operations enum differs from QueryOperation"
          case None => problems += "the schema has no operations enum"
        // the reply is flat (query-planner-output-v2): no `targets`, and an old schema that still
        // has one is refused
        if spec.outputSchema.objOpt.flatMap(_.get("properties")).flatMap(_.objOpt)
            .exists(_.contains("targets"))
        then problems += "the schema must be flat: it has a targets property"
        schemaEnum(spec.outputSchema, Vector("properties", "rankingMetric")) match
          case Some(ms) =>
            val allowed =
              CollaborationMetric.values.filterNot(
                PlannerOutput.NotRankable.contains
              ).map(_.wire).toSet
            if !ms.subsetOf(allowed) then
              problems += "the schema's metric enum names a metric that cannot be ranked"
          case None => problems += "the schema has no ranking metric enum"
        val budget = limits.runtime.promptBudgetChars
        val callLimits =
          ModelCallLimits.of(1, budget, budget, limits.runtime.plannerMaxOutputTokens)
        callLimits.left.foreach(problems ++= _)
        val toolSpec = callLimits.toOption.map(cl =>
          StructuredOutputs.specFor(spec, PlannerToolName, PlannerToolDescription, cl)
        )
        toolSpec.foreach(_.left.foreach(e => problems += s"the planner tool: ${e.message}"))
        val ps = problems.result()
        (callLimits, toolSpec) match
          case (Right(cl), Some(Right(tool))) if ps.isEmpty =>
            Right(new QueryPlannerAgent(llm, spec, limits, cl, tool, nanoTime))
          case _ => Left(ps)

  private def schemaEnum(
      schema: ujson.Value,
      path: Vector[String]
  ): Option[Set[String]] =
    path.foldLeft(Option(schema))((n, k) => n.flatMap(_.objOpt).flatMap(_.get(k)))
      .flatMap(_.objOpt).flatMap(_.get("enum")).flatMap(_.arrOpt)
      .map(_.collect { case ujson.Str(s) => s }.toSet)
end QueryPlannerAgent
