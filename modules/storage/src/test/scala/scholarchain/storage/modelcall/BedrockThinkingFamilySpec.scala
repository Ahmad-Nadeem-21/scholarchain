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

  private def fields(modelId: String, disable: Boolean) =
    BedrockLlmPort.toConverse(modelId, Req, disable).additionalModelRequestFields

  private def thinkingSent(modelId: String, disable: Boolean): Boolean =
    val d = fields(modelId, disable)
    d != null && d.asMap.containsKey("thinking")

  /** `topK` as the Nova guide documents it for Converse: `{"inferenceConfig":{"topK":1}}`. */
  private def topKSent(modelId: String, disable: Boolean): Boolean =
    val d = fields(modelId, disable)
    d != null && d.asMap.containsKey("inferenceConfig")

  private val Nova = Vector(
    "amazon.nova-lite-v1:0",
    "us.amazon.nova-lite-v1:0",
    "amazon.nova-pro-v1:0",
    "us.amazon.nova-pro-v1:0",
    "amazon.nova-2-lite-v1:0",
    "us.amazon.nova-2-lite-v1:0",
    "arn:aws:bedrock:us-east-1:123456789012:inference-profile/us.amazon.nova-lite-v1:0"
  )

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

  test("Nova gets topK 1 through additionalModelRequestFields, in the documented shape (FIXTURE)") {
    Nova.foreach { id =>
      assert(BedrockLlmPort.isNova(id), id)
      Vector(true, false).foreach { disable =>
        val d = fields(id, disable)
        assert(d.asMap.size == 1, id)
        val ic = d.asMap.get("inferenceConfig").asMap
        assert(ic.size == 1 && ic.get("topK").asNumber.intValue == 1, id)
        assert(ujson.read(scholarchain.storage.modelcall.DocumentJson.write(d)) ==
          ujson.Obj("inferenceConfig" -> ujson.Obj("topK" -> 1)))
      }
    }
    // topK is a model field: the Converse inferenceConfig itself never carries it
    val cfg = BedrockLlmPort.toConverse(Nova.head, Req, true).inferenceConfig
    assert(cfg.maxTokens == 256 && cfg.temperature == 0.0f)
  }

  test("topK is never sent to a model that is not Amazon Nova") {
    (Anthropic ++ Others.filterNot(Nova.contains)).foreach { id =>
      assert(!BedrockLlmPort.isNova(id), id)
      assert(!topKSent(id, disable = true), id)
      assert(!topKSent(id, disable = false), id)
    }
    assert(!BedrockLlmPort.isNova(null))
    // Anthropic keeps its thinking field and gains nothing else
    assert(fields("anthropic.claude-haiku-5-5", true).asMap.size == 1)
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
