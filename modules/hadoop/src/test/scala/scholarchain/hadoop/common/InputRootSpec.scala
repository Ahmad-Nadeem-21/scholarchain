package scholarchain.hadoop.common

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.apache.hadoop.fs.{Path as HPath}
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.SourceType
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.hadoop.testkit.{LocalHadoop, PipelineFixture}

/** Phase 4 repair-03 (D12): rejects locate their input relative to the job's input root, so files
  * with the same base name in different directories keep apart, every counted reject is written,
  * and runs over the same layout in another directory give byte-identical rejects.
  */
class InputRootSpec extends AnyFunSuite:
  LocalHadoop.init()

  test("the input root is the common directory of the inputs; locators are relative to it") {
    val conf = LocalHadoop.conf()
    val base = PipelineFixture.tempDir("input-root-unit")
    val a = new HPath(base.resolve("in/2024-01/dblp.xml").toUri)
    val b = new HPath(base.resolve("in/2024-02/dblp.xml").toUri)
    InputRoot.set(conf, Vector(a, b))
    assert(InputRoot.locator(conf, a) == "2024-01/dblp.xml")
    assert(InputRoot.locator(conf, b) == "2024-02/dblp.xml")
    // One input file: its base name. One input directory: the directory name and below.
    InputRoot.set(conf, Vector(a))
    assert(InputRoot.locator(conf, a) == "dblp.xml")
    val dir = new HPath(base.resolve("in/blocks").toUri)
    InputRoot.set(conf, Vector(dir))
    assert(InputRoot.locator(conf, new HPath(dir, "family=x/part-r-00000")) ==
      "blocks/family=x/part-r-00000")
    // A glob contributes the directories before its first glob segment.
    InputRoot.set(conf, Vector(new HPath(base.resolve("in").toUri.toString + "/*/dblp.xml")))
    assert(InputRoot.locator(conf, a) == "2024-01/dblp.xml")
    // A file outside the root keeps its full qualified URI (unique, never a bare base name).
    InputRoot.set(conf, Vector(a))
    val outside = new HPath(base.resolve("other/dblp.xml").toUri)
    assert(InputRoot.locator(conf, outside).endsWith("/other/dblp.xml"))
    assert(InputRoot.locator(conf, outside).contains(":"))
    // Inputs on different file systems share no root.
    assert(InputRoot.compute(conf, Vector(a, new HPath("s3a://bucket/x/dblp.xml"))).isEmpty)
    // Tasks never guess: a missing root is an error.
    assert(intercept[IllegalStateException](InputRoot.locator(LocalHadoop.conf(), a))
      .getMessage.contains(InputRoot.Key))
  }

  private val text = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n" +
    "<article key=\"j/b/Good\"><author>A B</author><title>Good.</title></article>\n" +
    "<article key=\"j/b/Bad\"><author>A B</author></article>\n</dblp>\n"

  private def runIn(root: Path, runId: Option[String]): (JobResult, Path, String) =
    val a = root.resolve("in/2024-01/dblp.xml")
    val b = root.resolve("in/2024-02/dblp.xml")
    Vector(a, b).foreach { f =>
      Files.createDirectories(f.getParent); Files.write(f, text.getBytes(UTF_8))
    }
    val s = PipelineFixture.settings()
    val conf = LocalHadoop.conf()
    s.foreach((k, v) => conf.set(k, v))
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), s"${a.toUri},${b.toUri}")
    val id = runId.getOrElse(PipelineFixture.runId(Vector(SourceType.Dblp -> a), s))
    conf.set(SettingKeys.RunIdKey, id)
    conf.set(SettingKeys.OutputRoot, root.resolve("out").toUri.toString)
    val r = DblpExtractJob.run(conf)
    (r, root.resolve("out").resolve(JobSupport.runSegment(id)).resolve(JobNames.DblpExtract), id)

  test("dblp-extract: two files with the same base name keep both rejects; counters reconcile") {
    val (r, dir, runId) = runIn(PipelineFixture.tempDir("input-root-mr-a"), None)
    val rejects = PipelineFixture.lines(dir, "rejects").map(RejectRecord.decode)
    assert(r.counters("INPUT_RECORDS") == 4)
    assert(r.counters("ACCEPTED_RECORDS") == 1 && r.counters("DUPLICATE_RECORDS") == 1)
    assert(r.counters("REJECTED_RECORDS") == 2 && r.counters("SCHEMA_FAILURE_RECORDS") == 2)
    assert(rejects.map(x => (x.inputFile, x.sourceRecordId, x.reasonCode)) == Vector(
      (Some("2024-01/dblp.xml"), Some("j/b/Bad"), ReasonCode.MISSING_REQUIRED_FIELD),
      (Some("2024-02/dblp.xml"), Some("j/b/Bad"), ReasonCode.MISSING_REQUIRED_FIELD)
    ))
    // The same layout below another directory gives byte-identical rejects.
    val (_, dirB, _) = runIn(PipelineFixture.tempDir("input-root-mr-b"), Some(runId))
    assert(PipelineFixture.files(dirB.resolve("rejects")).view.mapValues(_.toVector).toMap ==
      PipelineFixture.files(dir.resolve("rejects")).view.mapValues(_.toVector).toMap)
  }

  test("a file read twice (its directory and itself are inputs): every counted reject is written") {
    // Identical input entries are refused by the settings; a directory plus a file inside it are
    // not, and the file is then read twice with the same locator.
    val root = PipelineFixture.tempDir("input-root-twice")
    val f = root.resolve("in/dblp.xml")
    Files.createDirectories(f.getParent)
    Files.write(f, text.getBytes(UTF_8))
    val s = PipelineFixture.settings()
    val conf = LocalHadoop.conf()
    s.foreach((k, v) => conf.set(k, v))
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), s"${f.getParent.toUri},${f.toUri}")
    val runId = PipelineFixture.runId(Vector(SourceType.Dblp -> f), s)
    conf.set(SettingKeys.RunIdKey, runId)
    conf.set(SettingKeys.OutputRoot, root.resolve("out").toUri.toString)
    val r = DblpExtractJob.run(conf)
    val dir =
      root.resolve("out").resolve(JobSupport.runSegment(runId)).resolve(JobNames.DblpExtract)
    assert(r.counters("INPUT_RECORDS") == 4)
    assert(r.counters("SCHEMA_FAILURE_RECORDS") == 2 && r.counters("REJECTED_RECORDS") == 2)
    val rejects = PipelineFixture.lines(dir, "rejects").map(RejectRecord.decode)
    assert(rejects.map(_.inputFile) == Vector(Some("in/dblp.xml"), Some("in/dblp.xml")))
  }
