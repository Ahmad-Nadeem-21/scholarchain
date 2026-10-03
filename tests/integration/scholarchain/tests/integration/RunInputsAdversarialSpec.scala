package scholarchain.tests.integration

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.hadoop.HadoopPipeline
import scholarchain.hadoop.common.{JobNames, RunInputs, SettingKeys}
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.tests.support.{LocalMr, MrFixture}

/** Phase 4 repair-05, hadoop #4: `_RUN_INPUTS.json` (`hadoop-run-inputs-v1`). A rerun into a run
  * directory must name the same inputs, snapshots, and logical settings, or fail before any job is
  * skipped or started. Execution parameters (reducer counts, codec) may change. The same relative
  * layout under another input root is accepted (documented residual risk).
  *
  * Most cases run the pipeline with no stage selected: the check runs before any stage, so the
  * record logic is exercised without a MapReduce job. One case reruns a real completed stage.
  */
class RunInputsAdversarialSpec extends AnyFunSuite:
  LocalMr.init()

  private val dblp =
    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n" +
      """<article key="journals/ri/R1"><author>Alda Quorvane</author><title>Run Inputs.</title><year>2020</year></article>""" +
      "\n</dblp>\n"

  /** Two DBLP inputs `in/2024-01/dblp.xml` and `in/2024-02/dblp.xml` (and a DTD) below `base`. */
  private def layout(base: Path): (Path, Path, Path) =
    (
      MrFixture.write(base.resolve("in/2024-01/dblp.xml"), dblp),
      MrFixture.write(base.resolve("in/2024-02/dblp.xml"), dblp.replace("R1", "R2")),
      MrFixture.write(base.resolve("in/dblp.dtd"), "<!ENTITY uuml \"&#252;\">\n")
    )

  private def conf(outRoot: Path, tag: String, inputs: Seq[Path], dtd: Option[Path])
      : Configuration =
    val c = MrFixture.conf(outRoot, tag, MrFixture.settings(reducers = 2))
    c.set(SettingKeys.input(DblpExtractJob.InputKind), inputs.map(_.toUri.toString).mkString(","))
    dtd.foreach(d => c.set(SettingKeys.DblpDtdPath, d.toUri.toString))
    c

  private def record(outRoot: Path, tag: String): Path =
    MrFixture.runDir(outRoot, tag).resolve(RunInputs.FileName)

  /** A run directory with a written record; returns (root, conf of the first run, record bytes). */
  private def fresh(tag: String): (Path, Configuration, Array[Byte]) =
    val root = MrFixture.tempDir(tag)
    val (a, b, d) = layout(root)
    val c = conf(root, tag, Seq(a, b), Some(d))
    assert(HadoopPipeline.run(c, Vector.empty).isEmpty)
    val f = record(root, tag)
    assert(Files.isRegularFile(f))
    (root, c, Files.readAllBytes(f))

  private def runDirListing(root: Path, tag: String): Set[String] =
    Files.list(MrFixture.runDir(root, tag)).iterator().asScala.map(_.getFileName.toString)
      .filterNot(_.endsWith(".crc")).toSet

  private def refused(root: Path, tag: String, c: Configuration, before: Array[Byte])
      : IllegalStateException =
    val e = intercept[IllegalStateException](HadoopPipeline.run(c, Vector(JobNames.DblpExtract)))
    // Nothing was started: no job directory appeared and the record is unchanged.
    assert(runDirListing(root, tag) == Set(RunInputs.FileName))
    assert(java.util.Arrays.equals(Files.readAllBytes(record(root, tag)), before))
    e

  test("the record holds relative input paths, snapshots, and the digest; no absolute path") {
    val (root, _, bytes) = fresh("ri-shape")
    val text = new String(bytes, UTF_8)
    val j = ujson.read(text)
    assert(j("recordSchemaVersion").str == "hadoop-run-inputs-v1")
    assert(j("runId").str == MrFixture.runId("ri-shape"))
    val inputs = j("inputs").arr.map(o => o("kind").str -> o("paths").arr.map(_.str).toVector).toMap
    assert(inputs == Map(
      "dblp-xml" -> Vector("2024-01/dblp.xml", "2024-02/dblp.xml"),
      "dblp.dtd-path" -> Vector("dblp.dtd")
    ))
    assert(!text.contains(root.getFileName.toString), "record contains the machine-specific root")
    assert(j("digestedSettings").arr.map(_.str).toVector == RunInputs.DigestedSettings)
  }

  test("the same inputs given in a different order are accepted and the record is unchanged") {
    val (root, c, before) = fresh("ri-order")
    val (a, b) = (root.resolve("in/2024-01/dblp.xml"), root.resolve("in/2024-02/dblp.xml"))
    val c2 = new Configuration(c)
    c2.set(SettingKeys.input(DblpExtractJob.InputKind), s"${b.toUri}, ${a.toUri}")
    assert(HadoopPipeline.run(c2, Vector.empty).isEmpty)
    assert(java.util.Arrays.equals(Files.readAllBytes(record(root, "ri-order")), before))
  }

  test("another output root and input root with the same layout write byte-identical records") {
    val (_, _, first) = fresh("ri-root")
    val (_, _, second) = fresh("ri-root")
    assert(java.util.Arrays.equals(first, second))
  }

  test("documented residual: the same relative layout under another input root is accepted") {
    val (root, _, before) = fresh("ri-moved")
    val elsewhere = MrFixture.tempDir("ri-moved-elsewhere")
    // Different content under the same relative names: accepted, because the record holds
    // relative paths only (the run ID is what names input content).
    val a = MrFixture.write(elsewhere.resolve("in/2024-01/dblp.xml"), dblp.replace("R1", "Changed"))
    val b = MrFixture.write(elsewhere.resolve("in/2024-02/dblp.xml"), dblp)
    val d = MrFixture.write(elsewhere.resolve("in/dblp.dtd"), "")
    assert(HadoopPipeline.run(conf(root, "ri-moved", Seq(a, b), Some(d)), Vector.empty).isEmpty)
    assert(java.util.Arrays.equals(Files.readAllBytes(record(root, "ri-moved")), before))
  }

  test("a changed snapshot label fails before any job, naming the snapshots") {
    val (root, c, before) = fresh("ri-snap")
    val c2 = new Configuration(c)
    c2.set(SettingKeys.snapshot(scholarchain.core.model.SourceType.Dblp), "adv-snap-2")
    val e = refused(root, "ri-snap", c2, before)
    assert(e.getMessage.contains("snapshots: recorded"), e.getMessage)
    assert(e.getMessage.contains("dblp=adv-snap-2"), e.getMessage)
  }

  test("an added, a removed, or a renamed input fails before any job, naming the inputs") {
    val (root, c, before) = fresh("ri-set")
    val third = MrFixture.write(root.resolve("in/2024-03/dblp.xml"), dblp.replace("R1", "R3"))
    val (a, b) = (root.resolve("in/2024-01/dblp.xml"), root.resolve("in/2024-02/dblp.xml"))
    val variants = Vector(Seq(a, b, third), Seq(a), Seq(a, third))
    variants.foreach { ins =>
      val c2 = new Configuration(c)
      c2.set(SettingKeys.input(DblpExtractJob.InputKind), ins.map(_.toUri.toString).mkString(","))
      val e = refused(root, "ri-set", c2, before)
      assert(e.getMessage.contains("inputs: recorded"), e.getMessage)
    }
    // Dropping the DTD is an input change too.
    val noDtd = new Configuration(c)
    noDtd.unset(SettingKeys.DblpDtdPath)
    assert(refused(root, "ri-set", noDtd, before).getMessage.contains("inputs: recorded"))
  }

  test("each of the eight logical settings, changed alone, fails before any job") {
    val (root, c, before) = fresh("ri-settings")
    val changed = Map(
      SettingKeys.DblpRecordElements -> "article,inproceedings",
      SettingKeys.DblpSelectedTypes -> "article",
      SettingKeys.DblpMaxRecordBytes -> "65537",
      SettingKeys.DblpMaxPrologueBytes -> "65537",
      SettingKeys.MaxTeamSize -> "51",
      SettingKeys.MaxBlockSize -> "51",
      SettingKeys.BlockingFamilies -> "mention-normalized-name",
      SettingKeys.MaxIdentifierGroupSize -> "51"
    )
    assert(changed.keySet == RunInputs.DigestedSettings.toSet)
    changed.foreach { (k, v) =>
      val c2 = new Configuration(c)
      c2.set(k, v)
      val e = refused(root, "ri-settings", c2, before)
      assert(e.getMessage.contains("settingsDigest: recorded"), s"$k: ${e.getMessage}")
    }
  }

  test("changing only reducer counts or the intermediate codec is accepted") {
    val (root, c, before) = fresh("ri-exec")
    val c2 = new Configuration(c)
    MrFixture.allJobs.foreach(j => c2.set(SettingKeys.reducers(j), "7"))
    c2.set(SettingKeys.IntermediateCodec, "org.apache.hadoop.io.compress.GzipCodec")
    assert(HadoopPipeline.run(c2, Vector.empty).isEmpty)
    assert(java.util.Arrays.equals(Files.readAllBytes(record(root, "ri-exec")), before))
  }

  test("a corrupted, truncated, empty, or foreign-version record fails before any job") {
    val (root, c, good) = fresh("ri-corrupt")
    val text = new String(good, UTF_8)
    val bad = Vector(
      "{not json",
      text.take(text.length / 2),
      "",
      text.replace("hadoop-run-inputs-v1", "hadoop-run-inputs-v0"),
      text.replace("\"settingsDigest\"", "\"settingsDigestX\"")
    )
    // Hadoop's local file system keeps a client-side checksum beside the record; object stores
    // and HDFS do not. Remove it so the record's own parsing is what is tested.
    Files.deleteIfExists(record(
      root,
      "ri-corrupt"
    ).resolveSibling("." + RunInputs.FileName + ".crc"))
    bad.foreach { b =>
      val bytes = b.getBytes(UTF_8)
      Files.write(record(root, "ri-corrupt"), bytes)
      val e = refused(root, "ri-corrupt", c, bytes)
      assert(
        e.getMessage.contains("is not a readable hadoop-run-inputs-v1 record") ||
          e.getMessage.contains("recordSchemaVersion: recorded"),
        s"${b.take(40)}: ${e.getMessage}"
      )
    }
  }

  test("a run directory with job output but no record is refused before any job") {
    val tag = "ri-norecord"
    val root = MrFixture.tempDir(tag)
    val (a, b, d) = layout(root)
    val partial = MrFixture.write(
      MrFixture.jobDir(root, tag, JobNames.DblpExtract).resolve("_SUCCESS"),
      ""
    )
    val e = intercept[IllegalStateException](
      HadoopPipeline.run(conf(root, tag, Seq(a, b), Some(d)), Vector(JobNames.DblpExtract))
    )
    assert(
      e.getMessage.contains(s"holds output of ${JobNames.DblpExtract} but no _RUN_INPUTS.json")
    )
    assert(!Files.exists(record(root, tag)))
    assert(Files.exists(partial))
    assert(runDirListing(root, tag) == Set(JobNames.DblpExtract))
  }

  test("a completed stage is not skipped under different inputs: the rerun fails first") {
    val tag = "ri-real"
    val root = MrFixture.tempDir(tag)
    val (a, b, d) = layout(root)
    val c = conf(root, tag, Seq(a, b), Some(d))
    val first = HadoopPipeline.run(c, Vector(JobNames.DblpExtract))
    assert(first.map(_.skipped) == Vector(false))
    val out = MrFixture.jobDir(root, tag, JobNames.DblpExtract)
    val before = MrFixture.files(out).map((k, v) => k -> v.toVector)
    val c2 = new Configuration(c)
    c2.set(SettingKeys.MaxTeamSize, "3")
    val e = intercept[IllegalStateException](HadoopPipeline.run(c2, Vector(JobNames.DblpExtract)))
    assert(e.getMessage.contains("nothing was skipped or started"), e.getMessage)
    assert(MrFixture.files(out).map((k, v) => k -> v.toVector) == before)
    // The unchanged configuration still skips the completed stage.
    assert(HadoopPipeline.run(c, Vector(JobNames.DblpExtract)).map(_.skipped) == Vector(true))
  }
