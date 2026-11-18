package scholarchain.storage.modelcall

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.core.exception.{
  ApiCallAttemptTimeoutException,
  ApiCallTimeoutException,
  SdkClientException
}
import software.amazon.awssdk.services.bedrockruntime.model.{
  AccessDeniedException,
  ConflictException,
  ContentBlock,
  ConversationRole,
  ConverseRequest,
  ConverseResponse,
  InferenceConfiguration,
  InternalServerException,
  Message,
  ModelErrorException,
  ModelNotReadyException,
  ModelTimeoutException,
  ResourceNotFoundException,
  ServiceQuotaExceededException,
  ServiceUnavailableException,
  SpecificToolChoice,
  SystemContentBlock,
  ThrottlingException,
  Tool,
  ToolChoice,
  ToolConfiguration,
  ToolInputSchema,
  ToolSpecification,
  ValidationException
}

import scholarchain.core.config.ModelSettings
import scholarchain.core.modelcall.*
import scholarchain.storage.StorageError

/** The seam between [[BedrockLlmPort]] and the AWS SDK: one Converse call. A test stubs it, so the
  * adapter is exercised without a network. The real implementation is [[SdkConverseClient]].
  */
trait ConverseClient:
  /** One synchronous Converse call. May throw an SDK exception; the port maps it to a typed error.
    */
  def converse(request: ConverseRequest): ConverseResponse

/** An LLM text call through the Amazon Bedrock Runtime Converse API (Phase 9 step 9e, D-02 item 8).
  * It implements the core [[LlmPort]], so rag depends on the port and never on this class.
  *
  * Request mapping: `system` becomes one system content block, `prompt` one user text message, and
  * `maxOutputTokens` and `temperature` go to `inferenceConfig` explicitly. Nothing else is sent
  * except, when `disableThinking` is set AND the model is an Anthropic one, the model field
  * `thinking.type = disabled` (never sent to Amazon Nova or other families). For an Amazon Nova
  * model (and only for it) the model field `inferenceConfig.topK = 1` is sent: greedy decoding
  * (Phase 15 D-01 item 4; shape from the Nova Converse guide). Anthropic models answer with
  * adaptive thinking by default, and thinking tokens are billed as output tokens and count against
  * `maxTokens`; a structured-output call must not spend its bound on thinking.
  *
  * Response mapping: the text blocks of the assistant message are joined in order; reasoning blocks
  * are never read or kept. Stop reason `max_tokens` gives `truncated = true`. `end_turn` and
  * `stop_sequence` are normal. Any other stop reason (a content filter, a refusal, a tool request,
  * an exceeded context window, a value this code does not know) is a `Permanent` error: nothing is
  * guessed. Input and output token counts become [[TokenUsage]].
  *
  * Structured output (Phase 14): with `request.structuredOutput` set, the request carries a
  * Converse `toolConfig` of exactly that one tool and a forced `toolChoice`; stop reason `tool_use`
  * is then a normal finish, and `LlmResponse.text` is the input of the one matching tool call as
  * compact JSON (EMPTY for zero, several or wrongly named calls; text blocks are ignored). Without
  * a spec nothing changes, and `tool_use` stays `Permanent`.
  *
  * Throttle backoff (D-06): still one wire call per `complete`. After a throttle the next call
  * waits a bounded, jittered, exponentially growing delay (see [[ThrottleGate]]).
  *
  * Errors are values, never exceptions (see [[BedrockLlmPort.mapFailure]]). Messages carry only the
  * exception class name, the HTTP status and the AWS error code. They never carry the SDK message,
  * the prompt or the answer, because a service message may echo input. Neither the prompt nor the
  * answer is logged: this class has no logger.
  *
  * @param model
  *   the identity reported on every response; the model ID is the configured
  *   `models.synthesis_model_id`
  * @param limits
  *   bounds re-checked before a call, so a request built under looser limits is still refused
  */
final class BedrockLlmPort private[modelcall] (
    val model: LlmModelIdentity,
    modelId: String,
    client: ConverseClient,
    limits: ModelCallLimits,
    disableThinking: Boolean,
    gate: ThrottleGate
) extends LlmPort:

  /** Throttle counters of this port (a measured result for the load experiment). */
  def throttleStats: ThrottleStats = gate.stats

  def complete(request: LlmRequest): Either[ModelCallError, LlmResponse] =
    if request == null then Left(ModelCallError.InvalidInput("request is null"))
    else
      boundProblems(request) match
        case Some(problem) => Left(ModelCallError.InvalidInput(problem))
        case None =>
          val sdkRequest =
            try Right(BedrockLlmPort.toConverse(modelId, request, disableThinking))
            catch
              case NonFatal(e) =>
                Left(ModelCallError.Permanent(
                  s"request could not be built (${e.getClass.getSimpleName})"
                ))
          sdkRequest.flatMap { r =>
            // One wire call; after a throttle the next call waits out a bounded backoff first.
            gate.run(client.converse(r)).flatMap(BedrockLlmPort.fromConverse(
              _,
              model,
              request.structuredOutput
            ))
          }

  private def boundProblems(r: LlmRequest): Option[String] =
    val problems =
      (if r.prompt.length > limits.maxPromptChars then
         Vector(s"prompt has ${r.prompt.length} characters, the limit is ${limits.maxPromptChars}")
       else Vector.empty) ++
        r.system
          .filter(_.length > limits.maxSystemChars)
          .map(s =>
            s"system text has ${s.length} characters, the limit is ${limits.maxSystemChars}"
          ) ++
        (if r.maxOutputTokens > limits.maxOutputTokens then
           Vector(
             s"maxOutputTokens ${r.maxOutputTokens} is over the limit ${limits.maxOutputTokens}"
           )
         else Vector.empty)
    if problems.isEmpty then None else Some(StorageError.ascii(problems.mkString("; ")))

object BedrockLlmPort:

  /** The one factory a caller (rag wiring, a `RequiresAws` test) uses. The model ID is
    * `settings.synthesisModelId`. The model version is `modelVersion` when given; otherwise it is
    * the model ID itself, because a Bedrock model ID is the versioned identifier (core
    * configuration has no separate synthesis version key). An invalid identity is a `Left`.
    */
  def fromConfig(
      settings: ModelSettings,
      client: ConverseClient,
      limits: ModelCallLimits,
      modelVersion: Option[String] = None,
      disableThinking: Boolean = true,
      throttle: ThrottleGate = ThrottleGate.system()
  ): Either[Vector[String], BedrockLlmPort] =
    if settings == null then Left(Vector("model settings are missing"))
    else if client == null then Left(Vector("converse client is missing"))
    else if limits == null then Left(Vector("model call limits are missing"))
    else if throttle == null then Left(Vector("throttle gate is missing"))
    else
      LlmModelIdentity
        .of(settings.synthesisModelId, modelVersion.getOrElse(settings.synthesisModelId))
        .map(identity =>
          new BedrockLlmPort(
            identity,
            settings.synthesisModelId,
            client,
            limits,
            disableThinking,
            throttle
          )
        )

  private val AnthropicId = "^(?:[a-z][a-z-]*\\.)?anthropic\\..+".r

  /** True for an Anthropic model: a model ID `anthropic.<model>` or a geo / global inference
    * profile `<geo>.anthropic.<model>`, also when given as the ARN of an inference profile. Only
    * these families know the `thinking` request field; Amazon Nova and others reject or ignore an
    * unknown field, so it is never sent to them (decision D-04).
    */
  def isAnthropic(modelId: String): Boolean =
    modelId != null && {
      val id = if modelId.startsWith("arn:") then modelId.substring(modelId.lastIndexOf('/') + 1)
      else modelId
      AnthropicId.matches(id)
    }

  private val NovaId = "^(?:[a-z][a-z-]*\\.)?amazon\\.nova-.+".r

  /** True for an Amazon Nova model: `amazon.nova-<name>` or a geo inference profile
    * `<geo>.amazon.nova-<name>`, also when given as the ARN of an inference profile. Nova takes
    * `topK` only through `additionalModelRequestFields` (decision D-01 item 4, greedy decoding).
    */
  def isNova(modelId: String): Boolean =
    modelId != null && {
      val id = if modelId.startsWith("arn:") then modelId.substring(modelId.lastIndexOf('/') + 1)
      else modelId
      NovaId.matches(id)
    }

  /** Greedy decoding for Nova (decision D-01 item 4): `topK` 1 in the shape the Nova guide
    * documents for the Converse API, `additionalModelRequestFields = {"inferenceConfig": {"topK":
    * 1}}` (https://docs.aws.amazon.com/nova/latest/userguide/using-converse-api.html). The Converse
    * `inferenceConfig` itself has no `topK` member.
    */
  private def novaGreedy: Document =
    Document
      .mapBuilder()
      .putDocument(
        "inferenceConfig",
        Document.mapBuilder().putNumber("topK", 1).build()
      )
      .build()

  /** The Converse request for `r`. Pure; public so a test can see exactly what would be sent.
    *
    * `disableThinking` is a request, not an order: the `thinking` field is added only when it is
    * true AND [[isAnthropic]] holds for `modelId`. With `false` it is never sent (the spike
    * harness's explicit override). For an Amazon Nova model ([[isNova]]) the model field
    * `inferenceConfig.topK = 1` is sent instead (greedy decoding); no other family receives it.
    */
  def toConverse(modelId: String, r: LlmRequest, disableThinking: Boolean): ConverseRequest =
    val message = Message
      .builder()
      .role(ConversationRole.USER)
      .content(ContentBlock.fromText(r.prompt))
      .build()
    val base = ConverseRequest
      .builder()
      .modelId(modelId)
      .messages(message)
      .inferenceConfig(
        InferenceConfiguration
          .builder()
          .maxTokens(Integer.valueOf(r.maxOutputTokens))
          .temperature(java.lang.Float.valueOf(r.temperature.toFloat))
          .build()
      )
    val withSystem = r.system match
      case Some(s) => base.system(SystemContentBlock.builder().text(s).build())
      case None => base
    val withThinking =
      if disableThinking && isAnthropic(modelId) then
        withSystem.additionalModelRequestFields(
          Document
            .mapBuilder()
            .putDocument("thinking", Document.mapBuilder().putString("type", "disabled").build())
            .build()
        )
      else if isNova(modelId) then withSystem.additionalModelRequestFields(novaGreedy)
      else withSystem
    val withTool = r.structuredOutput match
      case Some(spec) =>
        val toolSpec = ToolSpecification
          .builder()
          .name(spec.toolName)
          .description(spec.description)
          .inputSchema(ToolInputSchema.fromJson(DocumentJson.parse(spec.schemaJson)))
          .build()
        withThinking.toolConfig(
          ToolConfiguration
            .builder()
            .tools(Tool.fromToolSpec(toolSpec))
            .toolChoice(
              ToolChoice.fromTool(SpecificToolChoice.builder().name(spec.toolName).build())
            )
            .build()
        )
      case None => withThinking
    withTool.build()

  /** The typed result for a Converse answer. */
  def fromConverse(
      response: ConverseResponse,
      model: LlmModelIdentity,
      structured: Option[StructuredOutputSpec] = None
  ): Either[ModelCallError, LlmResponse] =
    if response == null then Left(ModelCallError.Permanent("the service returned no response"))
    else
      val stop = Option(response.stopReasonAsString()).getOrElse("")
      def read: Either[ModelCallError, String] = structured match
        case Some(spec) => Right(toolText(response, spec))
        case None => text(response)
      stop match
        case "end_turn" | "stop_sequence" => read.map(build(_, response, model, false))
        case "tool_use" if structured.isDefined => read.map(build(_, response, model, false))
        case "max_tokens" => read.map(build(_, response, model, true))
        case "" => Left(ModelCallError.Permanent("the response has no stop reason"))
        case other =>
          Left(ModelCallError.Permanent(
            s"the model stopped with '${StorageError.ascii(other.take(60))}'"
          ))

  /** The input of the one tool call named `spec.toolName` as compact JSON text. Zero, several, or a
    * differently named tool call, or an input with no JSON form, give EMPTY text (not an error) so
    * the caller's strict parser rejects it. Text blocks are never returned.
    */
  private def toolText(response: ConverseResponse, spec: StructuredOutputSpec): String =
    val calls =
      for
        output <- Option(response.output()).toVector
        message <- Option(output.message()).toVector
        block <- message.content().asScala.toVector
        use <- Option(block.toolUse()).toVector
      yield use
    calls match
      case Vector(one) if one.name() == spec.toolName =>
        try DocumentJson.write(one.input())
        catch case NonFatal(_) => ""
      case _ => ""

  private def text(response: ConverseResponse): Either[ModelCallError, String] =
    val blocks =
      for
        output <- Option(response.output()).toVector
        message <- Option(output.message()).toVector
        block <- message.content().asScala.toVector
        t <- Option(block.text()).toVector
      yield t
    if blocks.isEmpty then Left(ModelCallError.Permanent("the response holds no text"))
    else Right(blocks.mkString)

  private def build(
      t: String,
      response: ConverseResponse,
      model: LlmModelIdentity,
      truncated: Boolean
  ): LlmResponse =
    val usage = Option(response.usage()).flatMap { u =>
      for in <- Option(u.inputTokens()); out <- Option(u.outputTokens())
      yield TokenUsage(in.intValue, out.intValue)
    }
    LlmResponse(t, model, usage, truncated)

  /** Maps an SDK failure to a typed error. Throttling, a busy or failing service, a model timeout,
    * a client-side timeout, a network fault and any HTTP 429 or 5xx are `Transient`. Validation,
    * access denied, a missing model and every other service refusal are `Permanent` (retrying the
    * same request gives the same answer). The message holds only class, status and error code.
    */
  def mapFailure(e: Throwable): ModelCallError =
    val name = e.getClass.getSimpleName
    e match
      case _: ThrottlingException | _: ServiceUnavailableException | _: ModelTimeoutException |
          _: InternalServerException | _: ModelNotReadyException |
          _: ServiceQuotaExceededException =>
        ModelCallError.Transient(describe(name, e))
      case _: ValidationException | _: AccessDeniedException | _: ResourceNotFoundException |
          _: ModelErrorException | _: ConflictException =>
        ModelCallError.Permanent(describe(name, e))
      case _: ApiCallTimeoutException | _: ApiCallAttemptTimeoutException =>
        ModelCallError.Transient(s"$name: the call timed out")
      case a: AwsServiceException =>
        val status = a.statusCode()
        if status == 429 || status >= 500 then ModelCallError.Transient(describe(name, a))
        else ModelCallError.Permanent(describe(name, a))
      case c: SdkClientException =>
        if CredentialFailure.isCredentialFailure(c) then
          ModelCallError.Permanent(CredentialFailure.describe(c))
        else ModelCallError.Transient(s"$name: client or network fault")
      case _ => ModelCallError.Permanent(s"$name: unexpected failure")

  private def describe(name: String, e: Throwable): String =
    e match
      case a: AwsServiceException =>
        val code = Option(a.awsErrorDetails()).flatMap(d => Option(d.errorCode())).getOrElse("none")
        StorageError.ascii(s"$name: status ${a.statusCode()}, code ${code.take(60)}")
      case _ => name
