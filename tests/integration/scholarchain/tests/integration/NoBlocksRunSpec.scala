package scholarchain.tests.integration

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.SourceType
import scholarchain.hadoop.HadoopPipeline
import scholarchain.hadoop.common.{Counters, JobNames, JobResult, SettingKeys}
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.hadoop.matching.MatchCandidateJob
import scholarchain.tests.support.{LocalMr, MrFixture}

/** Phase 4 repair-05, hadoop #3: a blocking run that succeeds without writing any block (every
  * block key a singleton or oversize) records match-candidates as a zero-result stage
  * (`_NO_INPUT_BLOCKS.json`, `_SUCCESS`, EMPTY_INPUT_STAGES = 1) and team-pairs still runs. A
  * blocking run that fails, or never ran, must fail clearly and is never recorded as empty.
  */
class NoBlocksRunSpec extends AnyFunSuite:
  LocalMr.init()

  private val stages =
    Vector(JobNames.DblpExtract, JobNames.Blocking, JobNames.MatchCandidates, JobNames.TeamPairs)

  // Every block key is a singleton except "alda quorvane" / "quorvane|a" (3 mentions), which is
  // oversize with max-block-size 2. Titles, DOIs, and surnames are all distinct.
  private val dblp: String =
    val shared = (1 to 3).map(i =>
      s"""<article key="journals/nb/S$i"><author>Alda Quorvane</author><title>Shared $i.</title><year>202$i</year></article>"""
    )
    val solo = Vector("Bexley Tamarind", "Pell Ruskin", "Zoe Angstrom").zipWithIndex.map((n, i) =>
      s"""<article key="journals/nb/U$i"><author>$n</author><title>Unique $i.</title><year>2019</year></article>"""
    )
    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n" + (shared ++ solo).mkString("\n") +
      "\n</dblp>\n"

  private def conf(root: Path, tag: String, input: Path) =
    val c = MrFixture.conf(root, tag, MrFixture.settings(reducers = 2, maxBlock = 2))
    c.set(SettingKeys.input(DblpExtractJob.InputKind), input.toUri.toString)
    c

  private def runNoBlocks(tag: String): (Path, Vector[JobResult]) =
    val root = MrFixture.tempDir(tag)
    val in = MrFixture.write(root.resolve("in/dblp.xml"), dblp)
    (root, HadoopPipeline.run(conf(root, tag, in), stages))

  private lazy val first = runNoBlocks("no-blocks")
  private def dir(job: String) = MrFixture.jobDir(first._1, "no-blocks", job)
  private def result(job: String) = first._2.find(_.jobName == job).get

  test("blocking succeeds with only singleton and oversize keys and writes no blocks/") {
    val b = result(JobNames.Blocking)
    assert(!b.skipped)
    assert(Files.exists(dir(JobNames.Blocking).resolve("_SUCCESS")))
    assert(!Files.exists(dir(JobNames.Blocking).resolve("blocks")))
    assert(b.counters.getOrElse("BLOCKS_WRITTEN", 0L) == 0L)
    // mention-normalized-name "alda quorvane" and mention-surname-initial "quorvane|a".
    assert(b.counters("OVERSIZE_BLOCKS") == 2L)
    assert(b.counters("BLOCK_SINGLETONS") > 0L)
  }

  test("match-candidates is recorded as a zero-result stage with exactly the documented counters") {
    val m = result(JobNames.MatchCandidates)
    assert(!m.skipped)
    val expected = Counters.Required.map(_.toString -> 0L).toMap ++ Map(
      "MATCH_CANDIDATES_GENERATED" -> 0L,
      "MATCH_CANDIDATES_WRITTEN" -> 0L,
      "EMPTY_INPUT_STAGES" -> 1L
    )
    assert(m.counters == expected)
    val files = MrFixture.files(dir(JobNames.MatchCandidates)).keySet
    assert(files == Set(MatchCandidateJob.NoBlocksMarker, "_SUCCESS"))
    val marker = ujson.read(
      new String(
        Files.readAllBytes(dir(JobNames.MatchCandidates).resolve(MatchCandidateJob.NoBlocksMarker)),
        UTF_8
      )
    )
    assert(marker("markerSchemaVersion").str == "hadoop-empty-stage-v1")
    assert(marker("job").str == JobNames.MatchCandidates)
    assert(marker("runId").str == MrFixture.runId("no-blocks"))
    assert(marker("reason").str == "NO_INPUT_BLOCKS")
    assert(marker("missingInput").str == "blocking/blocks")
    assert(marker.obj.keySet == Set(
      "markerSchemaVersion",
      "job",
      "runId",
      "reason",
      "missingInput",
      "detail"
    ))
  }

  test("team-pairs still runs after the zero-result stage and writes every team") {
    val t = result(JobNames.TeamPairs)
    assert(!t.skipped)
    assert(t.counters("TEAMS_WRITTEN") == 6L)
    assert(MrFixture.lines(dir(JobNames.TeamPairs), "teams").size == 6)
  }

  test("a rerun skips every stage, including the zero-result one, and changes no file") {
    val runDir = MrFixture.runDir(first._1, "no-blocks")
    def snap = Files.walk(runDir).iterator().asScala.filter(Files.isRegularFile(_))
      .map(p =>
        p.toString -> (Files.getLastModifiedTime(p).toMillis, Files.readAllBytes(p).toVector)
      )
      .toMap
    val before = snap
    val again = HadoopPipeline.run(
      conf(first._1, "no-blocks", first._1.resolve("in/dblp.xml")),
      stages
    )
    assert(again.map(r => r.jobName -> r.skipped) == stages.map(_ -> true))
    assert(snap == before)
  }

  test("the zero-result marker is byte-identical in another output root") {
    val (other, _) = runNoBlocks("no-blocks")
    val a = MrFixture.files(dir(JobNames.MatchCandidates))
    val b = MrFixture.files(MrFixture.jobDir(other, "no-blocks", JobNames.MatchCandidates))
    assert(a.keySet == b.keySet)
    assert(a.keySet.forall(k => java.util.Arrays.equals(a(k), b(k))))
  }

  test("blocking failing midway fails the pipeline clearly and records nothing as empty") {
    val tag = "blocks-fail"
    val root = MrFixture.tempDir(tag)
    val works = root.resolve("curated/works")
    MrFixture.writeCurated(
      works,
      SourceType.Dblp,
      Seq(MrFixture.dblpWork("F1", Some(2020), "Alda Quorvane"))
    )
    // A second part file that claims gzip but is not: the blocking map task fails reading it.
    MrFixture.writeBytes(
      works.resolve(s"dataset=dblp/snapshot=${MrFixture.Snapshot}/part-r-00001.gz"),
      "this is not gzip data\n".getBytes(UTF_8)
    )
    val c = MrFixture.conf(root, tag, MrFixture.settings(reducers = 1))
    c.set(SettingKeys.input("curated-works"), works.toUri.toString)
    val run =
      Vector(JobNames.Blocking, JobNames.MatchCandidates, JobNames.TeamPairs)
    val e = intercept[IllegalStateException](HadoopPipeline.run(c, run))
    assert(e.getMessage.contains("job blocking failed"), e.getMessage)
    val mc = MrFixture.jobDir(root, tag, JobNames.MatchCandidates)
    assert(!Files.exists(mc), s"match-candidates output after a failed blocking run: $mc")
    assert(!Files.exists(MrFixture.jobDir(root, tag, JobNames.Blocking).resolve("_SUCCESS")))
    // A rerun also fails (partial blocking output or the same read failure); still never empty.
    val again = intercept[IllegalStateException](HadoopPipeline.run(c, run))
    assert(
      again.getMessage.contains("without _SUCCESS") ||
        again.getMessage.contains("job blocking failed"),
      again.getMessage
    )
    assert(!Files.exists(mc))
  }

  test("match-candidates without a completed blocking run fails and writes no marker") {
    val tag = "blocks-missing"
    val root = MrFixture.tempDir(tag)
    val in = MrFixture.write(root.resolve("in/dblp.xml"), dblp)
    val c = conf(root, tag, in)
    HadoopPipeline.run(c, Vector(JobNames.DblpExtract))
    val e =
      intercept[IllegalStateException](HadoopPipeline.run(c, Vector(JobNames.MatchCandidates)))
    assert(e.getMessage.contains("has not completed"), e.getMessage)
    assert(!Files.exists(MrFixture.jobDir(root, tag, JobNames.MatchCandidates)))
  }
