package scholarchain.tests.integration

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.pipeline.PipelineResult
import scholarchain.rag.prompt.StructuredOutputs
import scholarchain.tests.support.{MrFixture, Phase9Benchmark, Phase9Support}

/** Phase 14 work order 14-P1d part B: the planner and synthesis requests of a whole pipeline run
  * (real planner, resolver, retrieval, builder, synthesis, verifier over the Phase 9 rig) carry the
  * forced-tool structured-output spec of phase-14 D-03 item 1: the fixed tool name and a schema
  * text equal to the schema file of the manifest-bound prompt (rag's unit specs prove the agents;
  * this proves the composed pipeline sends it). Prompt versions and hashes are read from
  * `prompts/runtime/manifest.json` itself, not from the code under test.
  */
class ForcedToolPipelineSpec extends AnyFunSuite:

  private def promptsDir = MrFixture.repoRoot.resolve("prompts")

  private def file(rel: String): String =
    new String(Files.readAllBytes(promptsDir.resolve(rel)), UTF_8).replace("\r\n", "\n")

  private lazy val manifest = ujson.read(file("runtime/manifest.json"))

  private def entry(id: String): ujson.Value =
    manifest("prompts").arr.find(_("id").str == id).getOrElse(fail(s"no manifest entry $id"))

  private lazy val answered = Phase9Benchmark.outcomes.values.flatMap(_.toOption).filter(o =>
    o.synthesisPrompt.isDefined && o.result.isInstanceOf[PipelineResult.Answered]
  ).toVector

  test(
    "the manifest pins planner v4 and synthesis v5 with the reported hashes; the library agrees"
  ) {
    assert(entry("query-planner")("version").str == "query-planner-v4")
    assert(
      entry("query-planner")("promptSha256").str ==
        "sha256:a9ad2cd3bd5caeccbef850a5403daad99515c422852c7abd770a5064afecc592"
    )
    assert(entry("answer-synthesis")("version").str == "answer-synthesis-v5")
    assert(
      entry("answer-synthesis")("promptSha256").str ==
        "sha256:66279951d8f51cfd7bdb5697527724307c49dd9942be4a6594abde93e82e9b16"
    )
    Vector("query-planner", "answer-synthesis").foreach { id =>
      val spec = Phase9Support.library.get(id).get
      assert(spec.version == entry(id)("version").str, id)
      assert(spec.promptSha256 == entry(id)("promptSha256").str, id)
    }
  }

  test(
    "every planner and synthesis request of the pipeline carries its forced tool and the schema"
  ) {
    assert(answered.nonEmpty, "no benchmark question was answered with a synthesis stage")
    val plannerSchema = file("schemas/query-planner-output-v2.schema.json")
    val synthesisSchema = file("schemas/answer-synthesis-output-v3.schema.json")
    // the full schema file is still what each stage validates against locally (the sent copy is the
    // API copy: apiSchemaText of the same spec)
    val plannerSpec = Phase9Support.library.get("query-planner").get
    val synthesisSpec = Phase9Support.library.get("answer-synthesis").get
    assert(plannerSpec.outputSchemaText == plannerSchema, "planner full schema differs from file")
    assert(
      synthesisSpec.outputSchemaText == synthesisSchema,
      "synthesis full schema differs from file"
    )
    assert(
      plannerSpec.compiledSchema.schema == ujson.read(plannerSchema),
      "planner compiled schema is not the full schema file"
    )
    assert(
      synthesisSpec.compiledSchema.schema == ujson.read(synthesisSchema),
      "synthesis compiled schema is not the full schema file"
    )
    answered.foreach { o =>
      val planner = o.rig.models.plannerRequests.toVector
      val synthesis = o.rig.models.synthesisRequests.toVector
      assert(planner.nonEmpty && synthesis.nonEmpty, o.spec.queryId)
      planner.foreach { r =>
        val s =
          r.structuredOutput.getOrElse(fail(s"${o.spec.queryId}: planner request has no spec"))
        assert(s.toolName == "submit_query_plan", o.spec.queryId)
        assert(
          s.schemaJson == StructuredOutputs.apiSchemaText(plannerSpec),
          s"${o.spec.queryId}: planner API schema text differs"
        )
      }
      synthesis.foreach { r =>
        val s =
          r.structuredOutput.getOrElse(fail(s"${o.spec.queryId}: synthesis request has no spec"))
        assert(s.toolName == "submit_answer_synthesis", o.spec.queryId)
        assert(
          s.schemaJson == StructuredOutputs.apiSchemaText(synthesisSpec),
          s"${o.spec.queryId}: synthesis API schema text differs"
        )
      }
    }
  }
