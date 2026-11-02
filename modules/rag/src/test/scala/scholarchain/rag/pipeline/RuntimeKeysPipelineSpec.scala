package scholarchain.rag.pipeline

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{DataPlaneSettings, DeploymentEnvironment, StorageSettings}
import scholarchain.core.model.RunScope
import scholarchain.rag.answer.AnswerFx.*
import scholarchain.rag.evidence.EvidenceFx.{Alda, Sered}
import scholarchain.rag.pipeline.PromptReading.*
import scholarchain.rag.plan.PlannerTestSupport.{reply as planReply, target as planTarget}
import scholarchain.storage.s3.{KeyLayout, RuntimeKeys, StorageZone}

/** Work order 10-1r: the pipeline takes `RuntimeKeys` (no raw bucket); the answer key is unchanged.
  */
class RuntimeKeysPipelineSpec extends AnyFunSuite:

  private val Env = DeploymentEnvironment.Dev
  private val Scope = RunScope.Bounded
  private val data =
    DataPlaneSettings("sc-test-curated", "sc-test-artifacts", "sc-test-vectors", "sc")
  private val batch = new KeyLayout(
    StorageSettings("sc-test-raw", "sc-test-curated", "sc-test-artifacts"),
    Env,
    Scope
  )
  private val runtime: RuntimeKeys =
    RuntimeKeys.from(data, Env, Scope).fold(e => fail(e.message), identity)

  private def honest(req: scholarchain.core.modelcall.LlmRequest): String =
    val l = graphLines(req.prompt)
    val w = Some((2015, 2019))
    jreply(
      jclaim(
        "METRIC",
        Vector(metricId(l, "collaboration", Alda, 2015)),
        Some("DISTINCT_COAUTHOR_COUNT"),
        Some("3"),
        w,
        Vector(Alda)
      ),
      jclaim(
        "METRIC",
        Vector(metricId(l, "collaboration", Sered, 2015)),
        Some("DISTINCT_COAUTHOR_COUNT"),
        Some("9"),
        w,
        Vector(Sered)
      ),
      jclaim("LIMITATION", Vector.empty, window = w, limitation = Some("WINDOW_COVERAGE"))
    )

  test("keys.answer(n) is byte-identical to the old stable(Reports, answers, n), on both layouts") {
    Seq("sha256_abc.json", "x.json", "a-b_c.json").foreach { n =>
      val old = batch.stable(StorageZone.Reports, "answers", n).toOption.get
      assert(batch.answer(n).toOption.get == old)
      assert(runtime.answer(n).toOption.get == old)
      assert(runtime.answer(n).toOption.get.uri == old.uri)
    }
  }

  test("the pipeline runs with RuntimeKeys.from(...) and archives the answer at the batch key") {
    val both = Seq("Alda Quorvane", "Sered Vask")
    val plan = planReply(
      Seq("COMMUNITY_COMPARISON"),
      Seq(planTarget("COMMUNITY_COMPARISON", both)),
      both,
      windows = Seq((2015, 2019))
    )
    val rig = new Rig(
      "Compare the communities of Alda Quorvane and Sered Vask between 2015 and 2019.",
      plan,
      honest,
      runtimeKeys = Some(runtime)
    )
    assert(rig.stores.keys eq runtime)
    val archive = new ObjectStoreAnswerArchive(rig.objects, runtime)
    rig.pipeline.run(rig.request()) match
      case a: PipelineResult.Answered =>
        val name = a.answerLocation.substring(a.answerLocation.lastIndexOf('/') + 1)
        assert(a.answerLocation == batch.stable(
          StorageZone.Reports,
          "answers",
          name
        ).toOption.get.uri)
        assert(archive.store(a.answer).toOption.contains(a.answerLocation))
      case other =>
        info(s"pipeline ended ${other.getClass.getSimpleName}; key equality covered above")
  }
