package scholarchain.rag.answer

import java.nio.charset.StandardCharsets.UTF_8

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.modelcall.{DeterministicLlm, LlmModelIdentity}
import scholarchain.rag.answer.AnswerFx.*
import scholarchain.rag.evidence.EvidenceFx.{Alda, W1}
import scholarchain.rag.pipeline.ModelAttempt
import scholarchain.rag.plan.{PlannerTestSupport, RejectionCode}

/** Phase 14 D-03 item 1: synthesis asks for its claims through ONE forced tool whose input schema
  * is the manifest-bound output schema text. Acceptance is unchanged.
  */
class SynthesisStructuredOutputSpec extends AnyFunSuite:

  private val model =
    LlmModelIdentity.of("test-synth", "v1").fold(p => sys.error(p.mkString), identity)
  private val Env = Map("SCHOLARCHAIN_RUNTIME_SYNTHESIS_PROMPT_BUDGET_CHARS" -> "60000")
  private lazy val com = community()

  private def agent(llm: DeterministicLlm, extra: Map[String, String] = Map.empty) =
    AnswerSynthesisAgent.create(
      llm,
      PlannerTestSupport.library,
      PlannerTestSupport.limits(Env ++ extra),
      PlannerTestSupport.stepClock()
    ).fold(ps => sys.error(ps.mkString("; ")), identity)

  private def good = jclaim(
    "METRIC",
    Vector(metricOf(com.build, "collaboration", Alda, W1.key).evidenceId),
    Some("DISTINCT_COAUTHOR_COUNT"),
    Some("3"),
    Some((2015, 2019)),
    Vector(Alda)
  )
  private def input = SynthesisInput.of(Q, com.build)

  private def schemaText: String =
    new String(
      java.nio.file.Files.readAllBytes(
        PlannerTestSupport.promptsRuntimeDir().getParent.resolve("schemas")
          .resolve("answer-synthesis-output-v2.schema.json")
      ),
      UTF_8
    ).replace("\r\n", "\n")

  test("the active synthesis prompt is answer-synthesis-v4 with the unchanged output schema v2") {
    val spec = PlannerTestSupport.library.get("answer-synthesis").get
    assert(
      spec.version == "answer-synthesis-v4" &&
        spec.outputSchemaVersion == "answer-synthesis-output-v2"
    )
    assert(spec.system.contains("submit_answer_synthesis"))
    assert(!spec.system.contains("exactly one JSON object"))
    assert(spec.userTemplate.contains("submit_answer_synthesis"))
  }

  test("every request carries exactly one spec: the fixed tool name and the exact schema text") {
    val llm = new DeterministicLlm(model)
    val a = agent(llm)
    a.synthesize(input) // unscripted: every reply refused, so every retry is a request too
    val specs = llm.structuredOutputs
    assert(specs.size == 3 && specs.forall(_.isDefined))
    specs.flatten.foreach { s =>
      assert(s.toolName == "submit_answer_synthesis")
      assert(s.toolName == AnswerSynthesisAgent.SynthesisToolName)
      assert(
        s.schemaJson == scholarchain.rag.prompt.StructuredOutputs.apiSchemaText(
          PlannerTestSupport.library.get("answer-synthesis").get
        )
      )
      assert(s.schemaJson != schemaText)
      assert(!s.schemaJson.contains("maxLength") && schemaText.contains("maxLength"))
    }
  }

  test("a scripted valid JSON reply is accepted as before, with the new prompt version") {
    val llm = new DeterministicLlm(model)
    val a = agent(llm)
    llm.answer(a.render(input, None).toOption.get.user, jreply(good))
    val r = a.synthesize(input)
    assert(r.outcome.isRight && llm.calls == 1)
    assert(r.audit.promptVersion.contains("answer-synthesis-v4"))
  }

  test("an empty reply (no tool call) is NOT_JSON and retried within the bound") {
    val llm = new DeterministicLlm(model)
    val a = agent(llm)
    llm.answer(a.render(input, None).toOption.get.user, "")
    val r = a.synthesize(input)
    assert(r.outcome.isLeft && llm.calls == 3)
    r.attempts.head.outcome match
      case ModelAttempt.Outcome.Rejected(codes) =>
        assert(codes.distinct == Vector(RejectionCode.NotJson))
      case other => fail(s"unexpected $other")
  }

  test("strictness is unchanged: a fenced or prose-wrapped reply is still refused") {
    val ok = jreply(good)
    Seq("```json\n" + ok + "\n```", "Here are the claims: " + ok, ok + " thanks").foreach { t =>
      val llm = new DeterministicLlm(model)
      val a = agent(llm, Map("SCHOLARCHAIN_RUNTIME_STRUCTURED_OUTPUT_MAX_ATTEMPTS" -> "1"))
      llm.answer(a.render(input, None).toOption.get.user, t)
      val r = a.synthesize(input)
      assert(r.outcome.isLeft && llm.calls == 1)
    }
  }

  test("the agent is not created when the tool schema does not fit the synthesis budget") {
    val r = AnswerSynthesisAgent.create(
      new DeterministicLlm(model),
      PlannerTestSupport.library,
      PlannerTestSupport.limits(Map("SCHOLARCHAIN_RUNTIME_SYNTHESIS_PROMPT_BUDGET_CHARS" -> "1000"))
    )
    assert(r.left.exists(_.exists(_.contains("the synthesis tool"))))
  }
