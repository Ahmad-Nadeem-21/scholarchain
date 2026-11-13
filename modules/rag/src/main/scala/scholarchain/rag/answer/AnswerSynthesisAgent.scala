package scholarchain.rag.answer

import scholarchain.core.ids.IdSyntax
import scholarchain.core.model.{EvidenceBundle, QueryStage, StageAudit}
import scholarchain.core.modelcall.{
  LlmPort,
  LlmRequest,
  LlmResponse,
  ModelCallLimits,
  StructuredOutputSpec
}
import scholarchain.rag.evidence.{EvidenceBuildResult, OperationEvidence}
import scholarchain.rag.json.{SchemaCheck, StrictJson}
import scholarchain.rag.pipeline.{
  BoundedModelCall,
  CallFailure,
  ModelAttempt,
  RetryPolicy,
  RuntimeLimits
}
import scholarchain.rag.plan.{Rejection, RejectionCode}
import scholarchain.rag.prompt.{PromptEscaping, PromptLibrary, PromptSpec, StructuredOutputs}

/** What the synthesis stage is given: the user's question (data), the built bundle, and the
  * operations the model answers (see [[Abstentions.modelOperations]]; the system states the others
  * itself).
  */
final case class SynthesisInput(
    question: String,
    build: EvidenceBuildResult,
    operations: Vector[OperationEvidence]
)

object SynthesisInput:
  /** The input for the operations that need the model. */
  def of(question: String, build: EvidenceBuildResult): SynthesisInput =
    SynthesisInput(question, build, Abstentions.modelOperations(build))

/** The prompt as the model receives it, and the bundle view it shows. */
final case class RenderedPrompt(
    system: String,
    user: String,
    shown: EvidenceBundle,
    trimmedSemanticIds: Vector[String]
):
  def chars: Int = system.length + user.length

/** Why no claims were produced. The pipeline turns each into an abstaining answer. */
sealed trait SynthesisFailure:
  def code: String
  def message: String

object SynthesisFailure:
  /** The input is unusable (blank question, no operation to answer). No model call. */
  final case class InvalidInput(message: String) extends SynthesisFailure:
    val code = "SYNTHESIS_INVALID_INPUT"

  /** The graph evidence an answerable operation needs does not fit `runtime.prompt_budget_chars`
    * even with all semantic context trimmed. Graph evidence is never cut, so the answer abstains.
    */
  final case class OverBudget(chars: Int, budget: Int) extends SynthesisFailure:
    val code = "SYNTHESIS_OVER_BUDGET"
    def message: String =
      s"the synthesis prompt needs $chars characters without semantic context, the budget is $budget"

  final case class CallFailed(failure: CallFailure) extends SynthesisFailure:
    def code: String = s"SYNTHESIS_${failure.code}"
    def message: String = failure.message

/** An accepted reply.
  *
  * @param shown
  *   the bundle view the model saw; claims are verified against it
  * @param trimmedSemanticIds
  *   semantic items left out of the prompt by the budget
  */
final case class SynthesisSuccess(
    output: SynthesisOutput,
    shown: EvidenceBundle,
    trimmedSemanticIds: Vector[String],
    promptChars: Int
)

/** The synthesis stage's result: the claims or a typed failure, every call it made, and the
  * `StageAudit` for `QueryStage.Synthesize`.
  */
final case class SynthesisResult(
    outcome: Either[SynthesisFailure, SynthesisSuccess],
    attempts: Vector[ModelAttempt],
    audit: StageAudit
)

/** AnswerSynthesisAgent: turns a built evidence bundle into typed, UNVERIFIED claims through an
  * [[LlmPort]]. It computes nothing and verifies nothing; `ClaimVerifier` decides what stands.
  *
  * Contract:
  *   - the bundle is rendered as delimited, escaped data lines ([[EvidenceRendering]]); retrieved
  *     titles, summaries and names are data and cannot close a delimiter or start an instruction
  *     line;
  *   - the reply is strict JSON (no duplicate key, no trailing text, no fence), validated against
  *     the closed schema `answer-synthesis-output-v3` (no reasoning field: an extra key is a
  *     refusal), then decoded;
  *   - bounds, all from [[RuntimeLimits]]: `runtime.prompt_budget_chars` (system plus user text),
  *     `runtime.synthesis_max_output_tokens`, `runtime.structured_output_max_attempts` (total model
  *     calls under the shared [[RetryPolicy]]); temperature is 0; a retry notice names rejection
  *     codes only, never model text;
  *   - over budget, semantic context is trimmed first (farthest first, recorded); graph evidence of
  *     an answered operation is never trimmed: a prompt that still does not fit is a typed refusal
  *     and makes no model call.
  */
final class AnswerSynthesisAgent private (
    llm: LlmPort,
    spec: PromptSpec,
    limits: RuntimeLimits,
    callLimits: ModelCallLimits,
    structuredOutput: StructuredOutputSpec,
    nanoTime: () => Long
):
  import AnswerSynthesisAgent.*

  def promptVersion: String = spec.version
  def outputSchemaVersion: String = spec.outputSchemaVersion

  private def userText(
      question: String,
      evidence: RenderedEvidence,
      notice: Option[String]
  ): Either[String, String] =
    spec.renderUser(
      Map(
        "RETRY_NOTICE" -> notice.getOrElse(""),
        "QUESTION_JSON" -> PromptEscaping.jsonStringLiteral(question),
        "OPERATIONS" -> evidence.operations,
        "GRAPH_EVIDENCE" -> evidence.graph,
        "SEMANTIC_CONTEXT" -> evidence.semantic
      )
    )

  private def reserve: Int = RetryPolicy.noticeReserve(RetryPolicy.fromLimits(limits).maxAttempts)

  /** The prompt for an input: the most semantic context that fits the budget (with room for a retry
    * notice), or a typed refusal. `notice` is the retry notice of a later attempt.
    */
  def render(
      input: SynthesisInput,
      notice: Option[String]
  ): Either[SynthesisFailure, RenderedPrompt] =
    if input == null || input.question == null || input.question.trim.isEmpty then
      Left(SynthesisFailure.InvalidInput("the question is blank"))
    else if input.operations.isEmpty then
      Left(SynthesisFailure.InvalidInput("no operation can be answered"))
    else
      val budget = limits.runtime.synthesisPromptBudgetChars
      val all = EvidenceRendering.semanticCandidates(input.build, input.operations).size
      def attempt(keep: Int): Either[SynthesisFailure, RenderedPrompt] =
        val ev = EvidenceRendering.render(input.build, input.operations, keep)
        userText(input.question, ev, notice).left.map(SynthesisFailure.InvalidInput(_)).map(user =>
          RenderedPrompt(spec.system, user, ev.shown, ev.trimmedSemanticIds)
        )
      // the largest keep count whose prompt, plus the notice reserve, fits the budget
      var keep = all
      var chosen: Option[Either[SynthesisFailure, RenderedPrompt]] = None
      while chosen.isEmpty && keep >= 0 do
        attempt(keep) match
          case Right(p) if p.chars + reserve <= budget => chosen = Some(Right(p))
          case Left(f) => chosen = Some(Left(f))
          case Right(_) => keep -= 1
      chosen.getOrElse {
        attempt(0).flatMap(p => Left(SynthesisFailure.OverBudget(p.chars + reserve, budget)))
      }

  /** Runs the stage. */
  def synthesize(input: SynthesisInput): SynthesisResult =
    val start = nanoTime()
    def finish(
        outcome: Either[SynthesisFailure, SynthesisSuccess],
        attempts: Vector[ModelAttempt]
    ): SynthesisResult =
      SynthesisResult(
        outcome,
        attempts,
        BoundedModelCall.stageAudit(
          QueryStage.Synthesize,
          llm,
          attempts,
          (nanoTime() - start) / 1000000L,
          spec.version,
          spec.outputSchemaVersion
        )
      )
    render(input, None) match
      case Left(f) => finish(Left(f), Vector.empty)
      case Right(first) =>
        val run = BoundedModelCall.run[SynthesisOutput](
          llm,
          RetryPolicy.fromLimits(limits),
          nanoTime,
          notice => requestFor(input, first, notice),
          accept
        )
        finish(
          run.result match
            case Right(out) =>
              Right(SynthesisSuccess(out, first.shown, first.trimmedSemanticIds, first.chars))
            case Left(f) => Left(SynthesisFailure.CallFailed(f))
          ,
          run.attempts
        )

  /** The request of an attempt. The evidence part is fixed by the first render (the same trim); a
    * retry only adds the notice, and ends the stage when the notice no longer fits.
    */
  private def requestFor(
      input: SynthesisInput,
      first: RenderedPrompt,
      notice: Option[String]
  ): Either[CallFailure, LlmRequest] =
    val prompt: Either[String, RenderedPrompt] = notice match
      case None => Right(first)
      case Some(_) =>
        // the retry shows exactly what the first attempt showed, plus the notice
        val ev =
          EvidenceRendering.render(input.build, input.operations, first.shown.semanticContext.size)
        userText(input.question, ev, notice).map(u =>
          RenderedPrompt(spec.system, u, ev.shown, ev.trimmedSemanticIds)
        )
    prompt.left.map(CallFailure.InvalidRequest(_)).flatMap { p =>
      if p.chars > limits.runtime.synthesisPromptBudgetChars then
        Left(CallFailure.InvalidRequest("the retry prompt is over the budget"))
      else
        LlmRequest.of(
          Some(p.system),
          p.user,
          limits.runtime.synthesisMaxOutputTokens,
          Temperature,
          callLimits,
          Some(structuredOutput)
        ).left.map(e => CallFailure.InvalidRequest(e.message))
    }

  /** Strict parse, schema check, decode of one reply. */
  private def accept(response: LlmResponse): Either[Vector[Rejection], SynthesisOutput] =
    if response.truncated then
      Left(Vector(Rejection(RejectionCode.Truncated, "the reply reached the output token bound")))
    else if response.text.trim.isEmpty then
      // no tool call came back (the port returns empty text then): refused as NOT_JSON, never repaired
      Left(Vector(Rejection(RejectionCode.NotJson, "the reply is empty")))
    else
      for
        json <- StrictJson.parse(response.text.trim).left.map { e =>
          val code = e.code match
            case "duplicate-key" => RejectionCode.DuplicateKey
            case "truncated" => RejectionCode.Truncated
            case _ => RejectionCode.NotJson
          Vector(Rejection(code, s"${e.code} at ${e.offset}"))
        }
        _ <- schemaRejections(json)
        out <- SynthesisOutput.decode(json)
      yield out

  private def schemaRejections(json: ujson.Value): Either[Vector[Rejection], Unit] =
    val vs = SchemaCheck.check(spec.compiledSchema, json)
    if vs.isEmpty then Right(())
    else
      Left(vs.take(MaxReported).map { v =>
        val code =
          if v.keyword == "additionalProperties" then RejectionCode.UnknownProperty
          else RejectionCode.SchemaViolation
        Rejection(code, s"${v.path}: ${v.keyword}")
      })
end AnswerSynthesisAgent

object AnswerSynthesisAgent:
  /** Synthesis is a rewrite of stored facts: no sampling noise. */
  val Temperature: Double = 0.0

  val PromptId: String = "answer-synthesis"

  /** The one forced tool of the stage (phase-14 D-03 item 1). */
  val SynthesisToolName: String = StructuredOutputs.SynthesisToolName
  val SynthesisToolDescription: String = StructuredOutputs.SynthesisToolDescription

  /** Most violations kept per refused reply. A log bound, not a policy value. */
  private val MaxReported = 10

  /** Builds the agent, or reports every configuration problem: the prompt exists, the schema's
    * claim type enum is exactly [[ClaimType]], the model and prompt versions are version tokens,
    * and the request bounds are valid.
    */
  def create(
      llm: LlmPort,
      prompts: PromptLibrary,
      limits: RuntimeLimits,
      nanoTime: () => Long = () => System.nanoTime()
  ): Either[Vector[String], AnswerSynthesisAgent] =
    prompts.get(PromptId) match
      case None => Left(Vector(s"no prompt '$PromptId' in the library"))
      case Some(spec) =>
        val problems = Vector.newBuilder[String]
        if !IdSyntax.isVersionToken(llm.model.modelVersion) then
          problems += "the model version is not a version token, so it cannot go into provenance"
        problems ++= claimTypeProblems(spec.outputSchema)
        if spec.outputSchema.obj.get("properties").exists(_.obj.contains("reasoning")) then
          problems += "the schema must have no reasoning field"
        problems ++= freeTextProblems(spec.outputSchema)
        val budget = limits.runtime.synthesisPromptBudgetChars
        val callLimits =
          ModelCallLimits.of(1, budget, budget, limits.runtime.synthesisMaxOutputTokens)
        callLimits.left.foreach(problems ++= _)
        val toolSpec = callLimits.toOption.map(cl =>
          StructuredOutputs.specFor(spec, SynthesisToolName, SynthesisToolDescription, cl)
        )
        toolSpec.foreach(_.left.foreach(e => problems += s"the synthesis tool: ${e.message}"))
        val ps = problems.result()
        (callLimits, toolSpec) match
          case (Right(cl), Some(Right(tool))) if ps.isEmpty =>
            Right(new AnswerSynthesisAgent(llm, spec, limits, cl, tool, nanoTime))
          case _ => Left(ps)

  /** Decision D-05 as a configuration check: a claim of the output schema has no sentence. Every
    * claim property is an enum, a number, a boolean, an array of such, or a string with a pattern
    * and a length bound, and none is named like a free-text field. A schema that allows free text
    * is refused at creation.
    */
  def freeTextProblems(schema: ujson.Value): Vector[String] =
    def isString(v: ujson.Value): Boolean = v.objOpt.exists { o =>
      o.get("type") match
        case Some(ujson.Str("string")) => true
        case Some(ujson.Arr(ts)) => ts.contains(ujson.Str("string"))
        case _ => false
    }
    def bounded(v: ujson.Value): Boolean =
      v.objOpt.exists(o => o.contains("pattern") && o.contains("maxLength"))
    val named = Vector("text", "sentence", "summary", "narrative", "reasoning", "explanation")
    SynthesisOutput.ClaimArrays.flatMap { array =>
      claimProperties(schema, array) match
        case None => Vector(s"the schema has no claim array '$array' with claim properties")
        case Some(ps) =>
          ps.toVector.flatMap { (k, v) =>
            val itemIsString = v.objOpt.flatMap(_.get("items")).exists(isString)
            val itemBounded = v.objOpt.flatMap(_.get("items")).exists(bounded)
            Vector(
              Option.when(named.contains(k))(s"$array: free-text-like property '$k'"),
              Option.when(isString(v) && !bounded(v))(
                s"$array: property '$k' is a string without pattern and length bound"
              ),
              Option.when(itemIsString && !itemBounded)(
                s"$array: property '$k' holds strings without pattern and length bound"
              )
            ).flatten
          }
    }

  /** The claim types the schema's claim arrays can carry must be exactly [[ClaimType]]: the types
    * of the arrays that hold one type are implied by the array, the others name theirs in a
    * `claimType` enum.
    */
  def claimTypeProblems(schema: ujson.Value): Vector[String] =
    val props = schema.objOpt.flatMap(_.get("properties")).flatMap(_.objOpt).map(_.value.keySet)
      .getOrElse(Set.empty[String])
    val missingArrays = SynthesisOutput.ClaimArrays.filterNot(props.contains)
      .map(a => s"the schema has no claim array '$a'")
    val extraArrays = (props - "schemaVersion" -- SynthesisOutput.ClaimArrays).toVector.sorted
      .map(a => s"the schema has a property '$a' that is not a claim array")
    val typed = SynthesisOutput.Kinds.map(_.claimType).toSet
    val typeProblems =
      if typed != ClaimType.values.toSet then
        Vector("the schema's claim arrays do not cover exactly ClaimType")
      else Vector.empty
    val claimTypeFields = SynthesisOutput.ClaimArrays.filter(a =>
      claimProperties(schema, a).exists(_.contains("claimType"))
    ).map(a => s"'$a' has a claimType field, but the array implies the type")
    missingArrays ++ extraArrays ++ typeProblems ++ claimTypeFields

  private def claimProperties(
      schema: ujson.Value,
      array: String
  ): Option[collection.Map[String, ujson.Value]] =
    Vector("properties", array, "items", "properties")
      .foldLeft(Option(schema))((n, k) => n.flatMap(_.objOpt).flatMap(_.get(k)))
      .flatMap(_.objOpt).map(_.value)
end AnswerSynthesisAgent
