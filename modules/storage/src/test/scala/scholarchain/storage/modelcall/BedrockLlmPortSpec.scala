package scholarchain.storage.modelcall

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

import org.scalatest.funsuite.AnyFunSuite

import software.amazon.awssdk.awscore.exception.{AwsErrorDetails, AwsServiceException}
import software.amazon.awssdk.core.exception.{ApiCallTimeoutException, SdkClientException}
import software.amazon.awssdk.services.bedrockruntime.model as sdk

import scholarchain.core.config.ModelSettings
import scholarchain.core.modelcall.*

/** The Bedrock adapter against a stubbed [[ConverseClient]]: no network, no credential. */
class BedrockLlmPortSpec extends AnyFunSuite:

  private val ModelId = "anthropic.claude-haiku-5-5"
  private val Settings = ModelSettings("embed-model", ModelId)
  private val Limits = ModelCallLimits.of(1000, 500, 2000, 512).toOption.get

  private val Secret = "SECRET-PROMPT-TEXT-xyz"

  private def request(
      prompt: String = "list the coauthors",
      system: Option[String] = Some("you are precise"),
      maxOut: Int = 256,
      temperature: Double = 0.0
  ): LlmRequest = LlmRequest.of(system, prompt, maxOut, temperature, Limits).toOption.get

  private def reply(
      text: String = "{\"ok\":true}",
      stop: String = "end_turn",
      usage: Option[(Int, Int)] = Some((11, 7))
  ): sdk.ConverseResponse =
    val msg = sdk.Message
      .builder()
      .role(sdk.ConversationRole.ASSISTANT)
      .content(sdk.ContentBlock.fromText(text))
      .build()
    val b = sdk.ConverseResponse
      .builder()
      .output(sdk.ConverseOutput.fromMessage(msg))
      .stopReason(stop)
    usage
      .fold(b)((i, o) =>
        b.usage(
          sdk.TokenUsage
            .builder()
            .inputTokens(Integer.valueOf(i))
            .outputTokens(Integer.valueOf(o))
            .totalTokens(Integer.valueOf(i + o))
            .build()
        )
      )
      .build()

  private final class Stub(answer: sdk.ConverseRequest => sdk.ConverseResponse)
      extends ConverseClient:
    var seen: Vector[sdk.ConverseRequest] = Vector.empty
    def converse(r: sdk.ConverseRequest): sdk.ConverseResponse =
      seen :+= r
      answer(r)

  private def port(stub: ConverseClient, thinking: Boolean = true): BedrockLlmPort =
    BedrockLlmPort.fromConfig(Settings, stub, Limits, None, thinking).toOption.get

  private def failing(e: => Throwable): BedrockLlmPort = port(new Stub(_ => throw e))

  private def serviceError[B <: AwsServiceException.Builder](
      b: B,
      status: Int,
      code: String
  ): B =
    b.statusCode(status)
      .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).errorMessage(Secret).build())
      .message(Secret)
    b

  test("the request carries system, prompt, explicit maxTokens and temperature, and the model ID") {
    val stub = new Stub(_ => reply())
    val r = port(stub).complete(request(temperature = 0.25, maxOut = 300))
    assert(r.isRight)
    val sent = stub.seen.head
    assert(sent.modelId == ModelId)
    assert(sent.system.size == 1 && sent.system.get(0).text == "you are precise")
    assert(sent.messages.size == 1 && sent.messages.get(0).role == sdk.ConversationRole.USER)
    assert(sent.messages.get(0).content.get(0).text == "list the coauthors")
    assert(sent.inferenceConfig.maxTokens.intValue == 300)
    assert(sent.inferenceConfig.temperature.floatValue == 0.25f)
  }

  test("no system block is sent for a request without system text") {
    val stub = new Stub(_ => reply())
    port(stub).complete(request(system = None))
    assert(!stub.seen.head.hasSystem)
  }

  test("thinking is disabled by default and can be left to the model") {
    val on = new Stub(_ => reply())
    port(on).complete(request())
    val doc = on.seen.head.additionalModelRequestFields
    assert(doc.asMap.get("thinking").asMap.get("type").asString == "disabled")
    val off = new Stub(_ => reply())
    port(off, thinking = false).complete(request())
    assert(off.seen.head.additionalModelRequestFields == null)
  }

  test("text, usage and the configured model identity map into the response") {
    val r = port(new Stub(_ => reply("hello", "end_turn", Some((120, 33))))).complete(request())
    val resp = r.toOption.get
    assert(resp.text == "hello")
    assert(resp.usage.contains(TokenUsage(120, 33)))
    assert(!resp.truncated)
    assert(resp.model.modelId == ModelId && resp.model.modelVersion == ModelId)
  }

  test("an explicit model version replaces the model ID as version") {
    val p = BedrockLlmPort
      .fromConfig(Settings, new Stub(_ => reply()), Limits, Some("2026-10"))
      .toOption
      .get
    assert(p.complete(request()).toOption.get.model.modelVersion == "2026-10")
    assert(p.model.fingerprint == s"$ModelId@2026-10")
  }

  test("stop reason max_tokens is truncated, stop_sequence is not") {
    assert(
      port(new Stub(_ => reply("cut", "max_tokens"))).complete(request()).toOption.get.truncated
    )
    assert(
      !port(new Stub(_ => reply("x", "stop_sequence"))).complete(request()).toOption.get.truncated
    )
  }

  test("a missing usage block gives usage None, not a guess") {
    val r = port(new Stub(_ => reply(usage = None))).complete(request())
    assert(r.toOption.get.usage.isEmpty)
  }

  test("multiple text blocks are joined; reasoning blocks are never read") {
    val reasoning = sdk.ContentBlock.fromReasoningContent(
      sdk.ReasoningContentBlock.fromReasoningText(
        sdk.ReasoningTextBlock.builder().text("HIDDEN-REASONING").build()
      )
    )
    val msg = sdk.Message
      .builder()
      .role(sdk.ConversationRole.ASSISTANT)
      .content(reasoning, sdk.ContentBlock.fromText("A"), sdk.ContentBlock.fromText("B"))
      .build()
    val resp = sdk.ConverseResponse
      .builder()
      .output(sdk.ConverseOutput.fromMessage(msg))
      .stopReason("end_turn")
      .build()
    val out = port(new Stub(_ => resp)).complete(request()).toOption.get
    assert(out.text == "AB" && !out.text.contains("HIDDEN"))
  }

  test("a response with no text is a Permanent error") {
    val msg = sdk.Message.builder().role(sdk.ConversationRole.ASSISTANT).build()
    val resp = sdk.ConverseResponse
      .builder()
      .output(sdk.ConverseOutput.fromMessage(msg))
      .stopReason("end_turn")
      .build()
    assert(port(
      new Stub(_ => resp)
    ).complete(request()).left.toOption.exists(_.isInstanceOf[ModelCallError.Permanent]))
  }

  test("content filter, refusal, tool use, context overflow and unknown stops are Permanent") {
    for s <- Seq(
        "content_filtered",
        "guardrail_intervened",
        "refusal",
        "tool_use",
        "model_context_window_exceeded",
        "something_new",
        ""
      )
    do
      val r = port(new Stub(_ => reply("x", s))).complete(request())
      assert(r.left.toOption.exists(_.isInstanceOf[ModelCallError.Permanent]), s)
  }

  test("throttling, unavailable, model timeout, internal fault and not-ready are Transient") {
    val errors: Seq[Throwable] = Seq(
      serviceError(sdk.ThrottlingException.builder(), 429, "ThrottlingException").build(),
      serviceError(sdk.ServiceUnavailableException.builder(), 503, "ServiceUnavailable").build(),
      serviceError(sdk.ModelTimeoutException.builder(), 408, "ModelTimeout").build(),
      serviceError(sdk.InternalServerException.builder(), 500, "InternalServer").build(),
      serviceError(sdk.ModelNotReadyException.builder(), 429, "ModelNotReady").build(),
      serviceError(sdk.ServiceQuotaExceededException.builder(), 400, "Quota").build()
    )
    errors.foreach { e =>
      val r = failing(e).complete(request())
      assert(r.left.toOption.exists(_.retryable), e.getClass.getSimpleName)
    }
  }

  test("client timeouts and network faults are Transient") {
    val timeout = ApiCallTimeoutException.create(1000L)
    val net = SdkClientException.builder().message(Secret).build()
    assert(failing(timeout).complete(request()).left.toOption.exists(_.retryable))
    assert(failing(net).complete(request()).left.toOption.exists(_.retryable))
  }

  test("an unmodelled service error is Transient on 429 or 5xx and Permanent otherwise") {
    def gen(status: Int): Throwable =
      serviceError(AwsServiceException.builder(), status, "Other").build()
    assert(failing(gen(502)).complete(request()).left.toOption.exists(_.retryable))
    assert(failing(gen(429)).complete(request()).left.toOption.exists(_.retryable))
    assert(failing(
      gen(404)
    ).complete(request()).left.toOption.exists(_.isInstanceOf[ModelCallError.Permanent]))
  }

  test("validation, access denied, missing model and model error are Permanent") {
    val errors: Seq[Throwable] = Seq(
      serviceError(sdk.ValidationException.builder(), 400, "ValidationException").build(),
      serviceError(sdk.AccessDeniedException.builder(), 403, "AccessDenied").build(),
      serviceError(sdk.ResourceNotFoundException.builder(), 404, "NotFound").build(),
      serviceError(sdk.ModelErrorException.builder(), 424, "ModelError").build()
    )
    errors.foreach { e =>
      val r = failing(e).complete(request())
      assert(
        r.left.toOption.exists(_.isInstanceOf[ModelCallError.Permanent]),
        e.getClass.getSimpleName
      )
    }
  }

  test("an unexpected exception is a typed Permanent error, never thrown") {
    val r = failing(new IllegalStateException(Secret)).complete(request())
    assert(r.left.toOption.exists(_.isInstanceOf[ModelCallError.Permanent]))
  }

  test("error messages never carry the SDK message, the prompt or the answer") {
    val errors: Seq[Throwable] = Seq(
      serviceError(sdk.ValidationException.builder(), 400, "ValidationException").build(),
      serviceError(sdk.ThrottlingException.builder(), 429, "ThrottlingException").build(),
      SdkClientException.builder().message(Secret).build(),
      new IllegalStateException(Secret)
    )
    errors.foreach { e =>
      val msg = failing(e).complete(request(prompt = Secret)).left.toOption.get.message
      assert(!msg.contains(Secret), msg)
      assert(msg.forall(c => c >= 0x20 && c <= 0x7e), msg)
    }
    val stop = port(new Stub(_ => reply(Secret, "refusal"))).complete(request()).left.toOption.get
    assert(!stop.message.contains(Secret))
  }

  test("a request over the adapter limits is InvalidInput and makes no call") {
    val looser = ModelCallLimits.of(1000, 500, 5000, 4096).toOption.get
    val big = LlmRequest.of(None, "x" * 3000, 100, 0.0, looser).toOption.get
    val tokens = LlmRequest.of(None, "x", 2000, 0.0, looser).toOption.get
    val stub = new Stub(_ => reply())
    val p = port(stub)
    assert(p.complete(big).left.toOption.exists(_.isInstanceOf[ModelCallError.InvalidInput]))
    assert(p.complete(tokens).left.toOption.exists(_.isInstanceOf[ModelCallError.InvalidInput]))
    assert(stub.seen.isEmpty)
    assert(p.complete(null).left.toOption.exists(_.isInstanceOf[ModelCallError.InvalidInput]))
  }

  test("fromConfig refuses missing inputs and an invalid model ID") {
    val ok = new Stub(_ => reply())
    assert(BedrockLlmPort.fromConfig(null, ok, Limits).isLeft)
    assert(BedrockLlmPort.fromConfig(Settings, null, Limits).isLeft)
    assert(BedrockLlmPort.fromConfig(Settings, ok, null).isLeft)
    assert(BedrockLlmPort.fromConfig(ModelSettings("e", "bad id with spaces"), ok, Limits).isLeft)
    assert(BedrockLlmPort.fromConfig(ModelSettings("e", ""), ok, Limits).isLeft)
  }

  test("the adapter sources do not log, print or hardcode a model ID or credentials") {
    val dir = Paths.get("modules/storage/src/main/scala/scholarchain/storage/modelcall")
    val root =
      if Files.isDirectory(dir) then dir
      else Paths.get("src/main/scala/scholarchain/storage/modelcall")
    assert(Files.isDirectory(root), root.toString)
    val files = Files.list(root)
    val srcs =
      try files.toArray.map(_.asInstanceOf[java.nio.file.Path]).map(p =>
          new String(Files.readAllBytes(p), UTF_8)
        )
      finally files.close()
    assert(srcs.length >= 2)
    srcs.foreach { s =>
      val code = s.linesIterator.filterNot(l =>
        l.trim.startsWith("*") || l.trim.startsWith("/**")
      ).mkString("\n")
      Seq(
        "LoggerFactory",
        "println",
        "System.out",
        "System.err",
        "slf4j",
        "anthropic.claude",
        "accessKey",
        "secretKey",
        "AwsBasicCredentials",
        "StaticCredentialsProvider"
      ).foreach { bad =>
        assert(!code.contains(bad), s"found $bad")
      }
    }
  }

  test(
    "the SDK client factory refuses a missing Region or missing bounds without building a client"
  ) {
    import scholarchain.core.config.AwsSettings
    assert(SdkConverseClient.fromConfig(null, null).isLeft)
    assert(SdkConverseClient.fromConfig(AwsSettings("", "000000000000"), null).isLeft)
    assert(SdkConverseClient.fromConfig(AwsSettings("us-east-1", "000000000000"), null).isLeft)
  }
