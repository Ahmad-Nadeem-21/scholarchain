package scholarchain.storage.modelcall

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.modelcall.*

/** The Anthropic `thinking` request field is model-aware (decision D-04: synthesis moves to Amazon
  * Nova Lite; Anthropic stays a configuration-only switch-back). It is sent only for Anthropic
  * model IDs, and never for Nova or any other family, whatever `disableThinking` says.
  */
class BedrockThinkingFamilySpec extends AnyFunSuite:

  private val Limits = ModelCallLimits.of(1000, 500, 2000, 512).toOption.get
  private val Req = LlmRequest.of(Some("sys"), "prompt", 256, 0.0, Limits).toOption.get

  private def thinkingSent(modelId: String, disable: Boolean): Boolean =
    BedrockLlmPort.toConverse(modelId, Req, disable).additionalModelRequestFields != null

  private val Anthropic = Vector(
    "anthropic.claude-haiku-5-5",
    "anthropic.claude-sonnet-4-5-20250929-v1:0",
    "us.anthropic.claude-haiku-5-5",
    "eu.anthropic.claude-sonnet-4-5",
    "apac.anthropic.claude-haiku-5-5",
    "global.anthropic.claude-sonnet-4-5",
    "us-gov.anthropic.claude-sonnet-4-5",
    "arn:aws:bedrock:us-east-1:123456789012:inference-profile/us.anthropic.claude-haiku-5-5"
  )

  private val Others = Vector(
    "amazon.nova-lite-v1:0",
    "us.amazon.nova-lite-v1:0",
    "amazon.nova-2-lite-v1:0",
    "us.amazon.nova-2-lite-v1:0",
    "meta.llama3-1-70b-instruct-v1:0",
    "mistral.mistral-large-2407-v1:0",
    "arn:aws:bedrock:us-east-1:123456789012:inference-profile/us.amazon.nova-lite-v1:0",
    "notanthropic.model",
    "us.notanthropic.model",
    "anthropic",
    "anthropic.",
    ""
  )

  test("the thinking field is sent for Anthropic model IDs and profiles when asked for") {
    Anthropic.foreach { id =>
      assert(BedrockLlmPort.isAnthropic(id), id)
      assert(thinkingSent(id, disable = true), id)
      val doc = BedrockLlmPort.toConverse(id, Req, true).additionalModelRequestFields
      assert(doc.asMap.get("thinking").asMap.get("type").asString == "disabled")
    }
  }

  test("the thinking field is never sent to Amazon Nova or any other family, even when asked for") {
    Others.foreach { id =>
      assert(!BedrockLlmPort.isAnthropic(id), id)
      assert(!thinkingSent(id, disable = true), id)
      assert(!thinkingSent(id, disable = false), id)
    }
    assert(!BedrockLlmPort.isAnthropic(null))
  }

  test("the explicit override still leaves the field out for Anthropic (the spike harness)") {
    Anthropic.foreach(id => assert(!thinkingSent(id, disable = false), id))
  }

  test("the rest of the request does not depend on the family") {
    val a = BedrockLlmPort.toConverse("anthropic.claude-haiku-5-5", Req, false)
    val n = BedrockLlmPort.toConverse("amazon.nova-lite-v1:0", Req, true)
    assert(a.messages == n.messages && a.system == n.system)
    assert(a.inferenceConfig == n.inferenceConfig)
  }
