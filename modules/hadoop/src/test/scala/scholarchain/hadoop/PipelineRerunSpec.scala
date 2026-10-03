package scholarchain.hadoop

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.apache.hadoop.conf.Configuration
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.SourceType
import scholarchain.hadoop.common.*
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.hadoop.matching.MatchCandidateJob
import scholarchain.hadoop.testkit.{LocalHadoop, PipelineFixture}

/** Phase 4 repair-05: findings #3 (match-candidates with no blocks is a zero-result stage and
  * team-pairs still runs) and #4 (reruns into a run directory must use the inputs it was written
  * from; `_RUN_INPUTS.json`).
  */
class PipelineRerunSpec extends AnyFunSuite:
  LocalHadoop.init()

  private def runDir(root: Path, conf: Configuration) =
    root.resolve(JobSupport.runSegment(conf.get(SettingKeys.RunIdKey)))

  // ------------------------------------------------------------------ #3: no blocks

  /** Three single-author works by one name: every name block has 3 members (> cap 2, oversize);
    * every title block is a singleton. So blocking completes without writing any block.
    */
  private def noBlocksConf(root: Path): Configuration =
    val xml = root.resolve("in/solo.xml")
    Files.createDirectories(xml.getParent)
    Files.writeString(
      xml,
      (1 to 3).map(i =>
        s"""<article key="journals/s/P$i"><author>Ann Lee</author><title>Paper $i.</title><year>200$i</year></article>"""
      ).mkString("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n", "\n", "\n</dblp>\n"),
      UTF_8
    )
    val conf = PipelineFixture.sampleConf(root, Map(SettingKeys.MaxBlockSize -> "2"))
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), xml.toUri.toString)
    conf

  private val noSourceStages = HadoopPipeline.Stages.filterNot(_ == JobNames.SourceNormalize)

  test("blocking writes no block: match-candidates is a zero-result stage and team-pairs runs") {
    val root = PipelineFixture.tempDir("no-blocks")
    val conf = noBlocksConf(root)
    val results = HadoopPipeline.run(conf, noSourceStages)
    assert(results.map(_.jobName) == noSourceStages)
    assert(results.forall(!_.skipped))
    def c(job: String) = results.find(_.jobName == job).get.counters
    assert(c(JobNames.Blocking)("OVERSIZE_BLOCKS") == 2)
    assert(c(JobNames.Blocking).getOrElse("BLOCKS_WRITTEN", 0L) == 0)
    val mc = c(JobNames.MatchCandidates)
    assert(Counters.Required.forall(r => mc(r.toString) == 0L))
    assert(mc("EMPTY_INPUT_STAGES") == 1 && mc("MATCH_CANDIDATES_WRITTEN") == 0)
    assert(c(JobNames.TeamPairs)("TEAMS_WRITTEN") == 3)
    assert(c(JobNames.TeamPairs)("TEAMS_SINGLE_AUTHOR") == 3)
    val out = runDir(root, conf).resolve(JobNames.MatchCandidates)
    assert(Files.exists(out.resolve("_SUCCESS")))
    val marker = upickle.default.read[MatchCandidateJob.EmptyStage](
      Files.readString(out.resolve(MatchCandidateJob.NoBlocksMarker), UTF_8)
    )
    assert(marker.reason == "NO_INPUT_BLOCKS" && marker.missingInput == "blocking/blocks")
    assert(marker.runId == conf.get(SettingKeys.RunIdKey))
    // A rerun skips every stage, the zero-result stage included, and changes nothing.
    val before = PipelineFixture.files(runDir(root, conf))
    val again = HadoopPipeline.run(noBlocksConf(root), noSourceStages)
    assert(again.forall(_.skipped))
    val after = PipelineFixture.files(runDir(root, conf))
    assert(before.keySet == after.keySet)
    before.foreach((k, v) => assert(java.util.Arrays.equals(v, after(k)), k))
  }

  test("match-candidates before blocking has completed fails with a clear message") {
    val root = PipelineFixture.tempDir("no-blocking")
    val e = intercept[IllegalStateException](
      HadoopPipeline.run(noBlocksConf(root), Vector(JobNames.MatchCandidates))
    )
    assert(e.getMessage.contains("has not completed"))
  }

  // ------------------------------------------------------------------ #4: run-inputs record

  private def dblpOnly(root: Path, extra: Map[String, String] = Map.empty): Configuration =
    PipelineFixture.sampleConf(root, extra)

  private val dblpStage = Vector(JobNames.DblpExtract)

  test("the first run writes a root-independent run-inputs record; the same inputs skip") {
    val root = PipelineFixture.tempDir("run-inputs-same")
    val conf = dblpOnly(root)
    assert(HadoopPipeline.run(conf, dblpStage).forall(!_.skipped))
    val file = runDir(root, conf).resolve(RunInputs.FileName)
    val text = Files.readString(file, UTF_8)
    val rec = upickle.default.read[RunInputsRecord](text)
    assert(rec.recordSchemaVersion == RunInputs.SchemaVersion)
    assert(rec.runId == conf.get(SettingKeys.RunIdKey))
    // Relative to the input root (datasets/samples): no absolute or machine-specific path.
    assert(rec.inputs.find(_.kind == "dblp-xml").map(_.paths) == Some(Vector("dblp/sample.xml")))
    assert(!text.contains("file:"))
    assert(rec.inputs.flatMap(_.paths).forall(p => !p.contains(":") && !p.startsWith("/")))
    assert(rec.snapshots.map(_.dataset).toSet ==
      SourceType.values.filter(_ != SourceType.Scholarchain).map(_.wire).toSet)
    // A second root with the same inputs writes the same bytes.
    val root2 = PipelineFixture.tempDir("run-inputs-same-2")
    val conf2 = dblpOnly(root2)
    HadoopPipeline.run(conf2, dblpStage)
    assert(Files.readString(runDir(root2, conf2).resolve(RunInputs.FileName), UTF_8) == text)
    // Rerun with the same inputs (and another reducer count, an execution parameter): skipped.
    // Set after sampleConf, which derives the run ID from all its settings: same run ID.
    val retuned = dblpOnly(root)
    retuned.set(SettingKeys.reducers(JobNames.DblpExtract), "3")
    assert(retuned.get(SettingKeys.RunIdKey) == conf.get(SettingKeys.RunIdKey))
    val again = HadoopPipeline.run(retuned, dblpStage)
    assert(again.forall(_.skipped))
    assert(Files.readString(file, UTF_8) == text)
  }

  private def refused(tag: String, change: (Path, Configuration) => Unit, expected: String) =
    val root = PipelineFixture.tempDir(tag)
    val conf = dblpOnly(root)
    HadoopPipeline.run(conf, dblpStage)
    val before = PipelineFixture.files(runDir(root, conf))
    val changed = dblpOnly(root)
    change(root, changed)
    val e = intercept[IllegalStateException](
      HadoopPipeline.run(changed, HadoopPipeline.Stages)
    )
    assert(e.getMessage.contains("different inputs") && e.getMessage.contains(expected), e)
    // Nothing was skipped or started: no file changed and no job directory was added.
    val after = PipelineFixture.files(runDir(root, conf))
    assert(before.keySet == after.keySet)
    before.foreach((k, v) => assert(java.util.Arrays.equals(v, after(k)), k))

  test("a rerun with a changed snapshot label fails before any job") {
    refused(
      "run-inputs-snapshot",
      (_, c) => c.set(SettingKeys.snapshot(SourceType.Dblp), "another-snapshot"),
      "snapshots: recorded"
    )
  }

  test("a rerun with a changed input path fails before any job") {
    def moveDblp(root: Path, c: Configuration): Unit =
      val copy = root.resolve("moved/dblp-copy.xml")
      Files.createDirectories(copy.getParent)
      Files.copy(PipelineFixture.sample("dblp/sample.xml"), copy)
      c.set(SettingKeys.input(DblpExtractJob.InputKind), copy.toUri.toString)
    refused("run-inputs-path", moveDblp, "inputs: recorded")
  }

  test("a rerun with a changed logical setting fails before any job") {
    refused(
      "run-inputs-setting",
      (_, c) => c.set(SettingKeys.MaxTeamSize, "7"),
      "settingsDigest: recorded"
    )
  }

  test("a run directory with job output but no run-inputs record is refused") {
    val root = PipelineFixture.tempDir("run-inputs-missing")
    val conf = dblpOnly(root)
    DblpExtractJob.run(conf) // direct job invocation writes no record
    val e = intercept[IllegalStateException](HadoopPipeline.run(conf, dblpStage))
    assert(e.getMessage.contains("no " + RunInputs.FileName))
  }
