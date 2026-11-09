package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.modelcall.*

/** Phase 14 (D-03 item 1, work order 14-M1): the optional structured-output request field. */
class StructuredOutputSpec extends AnyFunSuite:

  private val limits = ModelCallLimits.of(50, 30, 200, 100).toOption.get
  private val schema = """{"type":"object","properties":{"a":{"type":"string"}}}"""
  private val llmModel = LlmModelIdentity.of("test-llm", "1").toOption.get

  private def spec(
      name: String = "plan_query",
      desc: String = "Return the plan.",
      json: String = schema
  ) = scholarchain.core.modelcall.StructuredOutputSpec.of(name, desc, json, limits)

  test("a valid spec is accepted") {
    val s = spec().toOption.get
    assert(s.toolName == "plan_query" && s.schemaJson == schema)
  }

  test("tool name pattern and length") {
    assert(spec(name = "A").isRight)
    assert(spec(name = "a" * 64).isRight)
    assert(spec(name = "a" * 65).isLeft)
    for bad <- Seq("", "1abc", "a b", "a.b", "-a", null) do
      assert(spec(name = bad).isLeft, String.valueOf(bad))
  }

  test("description is non-empty and bounded") {
    assert(spec(desc = "").isLeft)
    assert(spec(desc = "   ").isLeft)
    assert(spec(desc = null).isLeft)
    assert(spec(desc = "d" * 1000).isRight)
    assert(spec(desc = "d" * 1001).isLeft)
  }

  test("schema must be a JSON object within maxPromptChars") {
    for bad <- Seq("", null, "[]", "\"x\"", "7", "null", "{not json", "{} trailing") do
      assert(spec(json = bad).isLeft, String.valueOf(bad))
    assert(spec(json = "{}").isRight)
    val padded = "{\"k\":\"" + "x" * 200 + "\"}"
    assert(padded.length > 200)
    assert(spec(json = padded).isLeft)
  }

  test("errors are fixed texts and never echo the schema or name") {
    val secretSchema = "[\"SECRET-SCHEMA-TEXT\"]"
    val e = spec(name = "bad name SECRET-NAME", json = secretSchema).left.toOption.get
    assert(!e.message.contains("SECRET"))
    assert(e.message.contains("tool name") && e.message.contains("not a JSON object"))
  }

  test("LlmRequest.of keeps its five-argument form and means no structured output") {
    val r = LlmRequest.of(None, "hi", 10, 0.0, limits).toOption.get
    assert(r.structuredOutput.isEmpty)
  }

  test("LlmRequest.of with a spec carries it, and re-checks it against the limits") {
    val s = spec().toOption.get
    val r = LlmRequest.of(None, "hi", 10, 0.0, limits, Some(s)).toOption.get
    assert(r.structuredOutput.contains(s))
    val tight = ModelCallLimits.of(50, 30, 20, 100).toOption.get
    assert(LlmRequest.of(None, "hi", 10, 0.0, tight, Some(s)).isLeft)
    assert(LlmRequest.of(None, "hi", 10, 0.0, limits, null).isLeft)
  }

  test("DeterministicLlm records the spec of each request") {
    val llm = new DeterministicLlm(llmModel)
    val s = spec().toOption.get
    llm.complete(LlmRequest.of(None, "a", 10, 0.0, limits).toOption.get)
    llm.complete(LlmRequest.of(None, "b", 10, 0.0, limits, Some(s)).toOption.get)
    assert(llm.structuredOutputs == Vector(None, Some(s)))
  }
