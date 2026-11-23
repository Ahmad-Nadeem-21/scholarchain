package scholarchain.hadoop

import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.hadoop.common.*
import scholarchain.hadoop.testkit.{LocalHadoop, PipelineFixture}

/** Phase 15 incident (hadoop-h8): on EMR, `hadoop jar <jar> scholarchain.hadoop.HadoopPipeline -D
  * k=v ... stage1 ... stage6` made the class name argv[0], GenericOptionsParser stopped there, and
  * `-D` was read as a stage name. The entry point (ToolRunner, as main uses it) is run here with
  * the exact EMR argument shapes.
  */
class PipelineCliSpec extends AnyFunSuite:
  LocalHadoop.init()

  /** `-D k=v` pairs for everything the sample configuration sets beyond the local base. */
  private def dArgs(root: java.nio.file.Path): Array[String] =
    val conf = PipelineFixture.sampleConf(root)
    val keys = PipelineFixture.settings().keySet ++
      PipelineFixture.inputs.map((kind, _, _) => SettingKeys.input(kind)) +
      SettingKeys.RunIdKey + SettingKeys.OutputRoot
    keys.toVector.sorted.flatMap(k => Vector("-D", s"$k=${conf.get(k)}")).toArray

  test("manifest-main form: -D options reach the Configuration and all six stages run") {
    val root = PipelineFixture.tempDir("cli-main")
    val expected = PipelineFixture.sampleConf(root)
    val argv = dArgs(root) ++ HadoopPipeline.Stages
    val code = HadoopPipeline.runCli(LocalHadoop.conf(), argv)
    assert(code == 0)
    val runDir = root.resolve(JobSupport.runSegment(expected.get(SettingKeys.RunIdKey)))
    HadoopPipeline.Stages.foreach { s =>
      assert(Files.exists(runDir.resolve(s).resolve("_SUCCESS")), s)
    }
  }

  test("manifest-main form with no stage names runs all stages") {
    assert(HadoopPipeline.parseStages(Array.empty[String]) == HadoopPipeline.Stages)
  }

  test("a leading class name before the options is refused with a message naming the cause") {
    val root = PipelineFixture.tempDir("cli-classname")
    val argv = Array(HadoopPipeline.MainClassName) ++ dArgs(root) ++ HadoopPipeline.Stages
    val e = intercept[IllegalArgumentException](HadoopPipeline.runCli(LocalHadoop.conf(), argv))
    val msg = e.getMessage
    assert(msg.contains("class name"), msg)
    assert(msg.contains("Main-Class"), msg)
    assert(!msg.contains("unknown stages"), msg)
    // Nothing was run: the run directory was not created.
    assert(!Files.exists(root.resolve(JobSupport.runSegment(
      PipelineFixture.sampleConf(root).get(SettingKeys.RunIdKey)
    ))))
  }

  test("a generic option after a stage name is refused with a clear message") {
    val e = intercept[IllegalArgumentException](
      HadoopPipeline.parseStages(Array(JobNames.DblpExtract, "-D", "k=v"))
    )
    assert(e.getMessage.contains("must come before the stage names"), e.getMessage)
  }
