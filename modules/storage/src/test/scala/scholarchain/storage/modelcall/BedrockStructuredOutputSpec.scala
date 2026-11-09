package scholarchain.storage.modelcall

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.bedrockruntime.model as sdk

import scholarchain.core.config.ModelSettings
import scholarchain.core.modelcall.*

/** Forced-tool structured output and credential-failure mapping (Phase 14, M2). No network. */
class BedrockStructuredOutputSpec extends AnyFunSuite:

  private val ModelId = "us.amazon.nova-2-lite-v1:0"
  private val Settings = ModelSettings("embed-model", ModelId)
  private val Limits = ModelCallLimits.of(1000, 500, 2000, 512).toOption.get
  private val Schema =
    """{"type":"object","properties":{"b":{"type":"integer"},"a":{"type":"string"}},"required":["a"]}"""
  private val Spec = StructuredOutputSpec.of("plan", "the plan", Schema, Limits).toOption.get

  private def plain: LlmRequest = LlmRequest.of(None, "q", 100, 0.0, Limits).toOption.get
  private def forced: LlmRequest =
    LlmRequest.of(None, "q", 100, 0.0, Limits, Some(Spec)).toOption.get

  private def resp(blocks: Seq[sdk.ContentBlock], stop: String): sdk.ConverseResponse =
    val msg = sdk.Message
      .builder()
      .role(sdk.ConversationRole.ASSISTANT)
      .content(blocks.asJava)
      .build()
    sdk.ConverseResponse
      .builder()
      .output(sdk.ConverseOutput.fromMessage(msg))
      .stopReason(stop)
      .usage(
        sdk.TokenUsage
          .builder()
          .inputTokens(Integer.valueOf(5))
          .outputTokens(Integer.valueOf(6))
          .totalTokens(Integer.valueOf(11))
          .build()
      )
      .build()

  private def toolBlock(name: String, json: String): sdk.ContentBlock =
    sdk.ContentBlock.fromToolUse(
      sdk.ToolUseBlock.builder().toolUseId("t1").name(name).input(DocumentJson.parse(json)).build()
    )

  private final class Stub(answer: sdk.ConverseResponse) extends ConverseClient:
    var seen: Vector[sdk.ConverseRequest] = Vector.empty
    def converse(r: sdk.ConverseRequest): sdk.ConverseResponse =
      seen :+= r
      answer

  private def port(c: ConverseClient): BedrockLlmPort =
    BedrockLlmPort.fromConfig(Settings, c, Limits).toOption.get

  private def run(blocks: Seq[sdk.ContentBlock], stop: String, req: LlmRequest = forced) =
    port(new Stub(resp(blocks, stop))).complete(req)

  test("the request carries one forced tool exactly when a spec is set") {
    val stub = new Stub(resp(Seq(toolBlock("plan", "{}")), "tool_use"))
    port(stub).complete(forced)
    val tc = stub.seen.head.toolConfig
    assert(tc.tools.size == 1)
    val ts = tc.tools.get(0).toolSpec
    assert(ts.name == "plan" && ts.description == "the plan")
    assert(DocumentJson.write(ts.inputSchema.json) == Schema)
    assert(tc.toolChoice.tool.name == "plan")
    val none = new Stub(resp(Seq(sdk.ContentBlock.fromText("x")), "end_turn"))
    port(none).complete(plain)
    assert(none.seen.head.toolConfig == null)
  }

  test("thinking is not sent to Nova with a spec") {
    val stub = new Stub(resp(Seq(toolBlock("plan", "{}")), "tool_use"))
    port(stub).complete(forced)
    assert(stub.seen.head.additionalModelRequestFields == null)
  }

  test("the tool input comes back as compact JSON and tool_use is a normal finish") {
    val r = run(Seq(toolBlock("plan", """{ "b" : 2, "a" : "x" }""")), "tool_use").toOption.get
    assert(r.text == """{"b":2,"a":"x"}""")
    assert(!r.truncated)
    assert(r.usage.contains(TokenUsage(5, 6)))
    assert(r.model.modelId == ModelId)
  }

  test("end_turn and stop_sequence are fine with a spec; max_tokens is truncated") {
    assert(!run(Seq(toolBlock("plan", "{}")), "end_turn").toOption.get.truncated)
    assert(!run(Seq(toolBlock("plan", "{}")), "stop_sequence").toOption.get.truncated)
    assert(run(Seq(toolBlock("plan", "{}")), "max_tokens").toOption.get.truncated)
  }

  test("zero, two, or wrong-name tool calls give empty text, not an error") {
    assert(run(Seq.empty, "tool_use").toOption.get.text.isEmpty)
    assert(run(
      Seq(toolBlock("plan", "{}"), toolBlock("plan", "{}")),
      "tool_use"
    ).toOption.get.text.isEmpty)
    assert(run(Seq(toolBlock("other", "{}")), "tool_use").toOption.get.text.isEmpty)
    assert(
      run(
        Seq(toolBlock("plan", "{}"), toolBlock("other", "{}")),
        "tool_use"
      ).toOption.get.text.isEmpty
    )
  }

  test("text blocks are ignored with a spec") {
    val text = sdk.ContentBlock.fromText("""{"a":"from text"}""")
    assert(run(Seq(text), "end_turn").toOption.get.text.isEmpty)
    assert(run(
      Seq(text, toolBlock("plan", """{"a":"t"}""")),
      "tool_use"
    ).toOption.get.text == """{"a":"t"}""")
  }

  test("without a spec the path is unchanged and tool_use stays Permanent") {
    val ok = run(Seq(sdk.ContentBlock.fromText("hi")), "end_turn", plain).toOption.get
    assert(ok.text == "hi")
    val r = run(Seq(toolBlock("plan", "{}")), "tool_use", plain)
    assert(r.left.toOption.exists(_.isInstanceOf[ModelCallError.Permanent]))
  }

  test("Document conversion round-trips nested values, nulls, big numbers, unicode and escapes") {
    val json =
      """{"z":[1,{"y":null,"x":[true,false,[]]}],"a":{},"big":9007199254740993,"neg":-12,""" +
        """"dec":0.1,"exp":1.5E+3,"u":"h\u00e9llo \u4e2d","esc":"q\"b\\n\n\t\u0001"}"""
    val doc = DocumentJson.parse(json)
    assert(doc.asMap.keySet.asScala.toList == List(
      "z",
      "a",
      "big",
      "neg",
      "dec",
      "exp",
      "u",
      "esc"
    ))
    val out = DocumentJson.write(doc)
    assert(ujson.read(out) == ujson.read(json))
    assert(out.contains("9007199254740993") && out.contains("0.1") && out.contains("-12"))
    assert(
      out.indexOf("\"z\"") < out.indexOf("\"a\"") && out.indexOf("\"a\"") < out.indexOf("\"big\"")
    )
    assert(DocumentJson.write(DocumentJson.parse(out)) == out)
    assert(DocumentJson.parse("""{"s":"é"}""").asMap.get("s").asString == "\u00e9")
    assert(DocumentJson.write(Document.fromString("a\"\n")) == "\"a\\\"\\n\"")
  }

  private val CredMsg = "Unable to load credentials from any of the providers in the chain"
  private def failing(e: => Throwable) =
    port(new ConverseClient:
      def converse(r: sdk.ConverseRequest): sdk.ConverseResponse = throw e).complete(plain)

  test("a credential-resolution SdkClientException is Permanent, names classes, not messages") {
    val e = SdkClientException.create(CredMsg, new IllegalStateException("SECRET-DETAIL"))
    val m = failing(e).left.toOption.get
    assert(m.isInstanceOf[ModelCallError.Permanent] && !m.retryable)
    assert(m.message.contains("SdkClientException") && m.message.contains("IllegalStateException"))
    assert(!m.message.contains("SECRET-DETAIL") && !m.message.contains("providers"))
    assert(m.message.length <= 200 && m.message.forall(c => c >= 0x20 && c <= 0x7e))
    val nested = SdkClientException.create("wrapper", SdkClientException.create(CredMsg))
    assert(failing(nested).left.toOption.exists(_.isInstanceOf[ModelCallError.Permanent]))
  }

  test("other SdkClientExceptions stay Transient") {
    val net = SdkClientException.create("connection reset", new java.io.IOException("reset"))
    assert(failing(net).left.toOption.exists(_.isInstanceOf[ModelCallError.Transient]))
  }

  test("the Titan embedder maps a credential failure to Permanent too") {
    val wire: InvokeModelWire = _ => throw SdkClientException.create(CredMsg)
    val e = TitanFixtures.embedder(wire).embed("text").left.toOption.get
    assert(e.isInstanceOf[ModelCallError.Permanent])
  }
