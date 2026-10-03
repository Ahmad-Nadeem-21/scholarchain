package scholarchain.tests.integration

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.hadoop.HadoopPipeline
import scholarchain.hadoop.common.{JobResult, SettingKeys}
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.hadoop.sources.{CrossrefWorks, OpenAlexWorks, SemanticScholarPapers}
import scholarchain.tests.support.{LocalMr, MrFixture}

/** Repeated runs over adversarial inputs: byte-identical output into a fresh root, logically
  * identical output for another reducer count, and a rerun into the same root changes nothing.
  *
  * Limit (review finding #7, Phase 4 repair-05): LocalJobRunner merges the values of one key in a
  * deterministic order, so these job-level reruns cannot expose a reducer whose output depends on
  * value order. ReducerValueOrderSpec covers that by feeding permuted values to every reducer.
  */
class DeterminismSpec extends AnyFunSuite:
  LocalMr.init()

  private val tag = "determinism"

  private lazy val inputs: Path =
    val root = MrFixture.tempDir("determinism-in")
    val common = (1 to 8).map(i =>
      s"""<article key="journals/d/C$i"><author>Wei Zhang</author><author>Zoë Ångström $i</author><title>Common $i.</title><year>20${10 + i}</year><journal>J D</journal></article>"""
    )
    val team = (1 to 30).map(i => s"<author>Ŧeam$i Mëmber</author>").mkString
    MrFixture.write(
      root.resolve("dblp.xml"),
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n<dblp>\r\n" + common.mkString(
        "\r\n"
      ) + "\r\n" +
        s"""<article key="journals/d/Team">$team<title>Team.</title><year>2020</year></article>
           |<article key="journals/d/Rep"><author>X Y</author><author>Z W</author><author>X Y</author><title>Repeat.</title><ee>https://doi.org/10.7777/D1</ee></article>
           |<article key="journals/d/Clash"><author>A B</author><title>One.</title></article>
           |<article key="journals/d/Clash"><author>A B</author><title>Two.</title></article>
           |<www key="homepages/d/P"><author>P</author><title>Home Page</title></www>
           |<article key="journals/d/Open"><title>unterminated
           |</dblp>
           |""".stripMargin
    )
    MrFixture.write(
      root.resolve("crossref.jsonl"),
      """{"DOI": "10.7777/d1", "title": ["Repeat."], "author": [{"given": "X", "family": "Y"}]}""" +
        "\n" + """{"DOI": null}""" + "\n"
    )
    MrFixture.write(
      root.resolve("openalex.jsonl"),
      """{"id": "W77", "doi": "https://doi.org/10.7777/D1", "title": "Repeat.", "authorships": [{"author": {"id": "A7", "display_name": "Wei Zhang"}, "institutions": []}]}""" + "\n"
    )
    MrFixture.write(
      root.resolve("s2.jsonl"),
      """{"corpusid": 77, "title": "Repeat.", "externalids": {"DBLP": "journals/d/Rep"}, "authors": [{"authorId": "5", "name": "Wei Zhang"}]}""" +
        "\n"
    )
    root

  private def runInto(root: Path, reducers: Int): Vector[JobResult] =
    val c =
      MrFixture.conf(root, tag, MrFixture.settings(reducers = reducers, maxTeam = 20, maxBlock = 6))
    c.set(SettingKeys.input(DblpExtractJob.InputKind), inputs.resolve("dblp.xml").toUri.toString)
    c.set(
      SettingKeys.input(CrossrefWorks.inputKind),
      inputs.resolve("crossref.jsonl").toUri.toString
    )
    c.set(
      SettingKeys.input(OpenAlexWorks.inputKind),
      inputs.resolve("openalex.jsonl").toUri.toString
    )
    c.set(
      SettingKeys.input(SemanticScholarPapers.inputKind),
      inputs.resolve("s2.jsonl").toUri.toString
    )
    HadoopPipeline.run(c, MrFixture.allJobs)

  private lazy val first: (Path, Vector[JobResult]) =
    val r = MrFixture.tempDir("determinism-a")
    (r, runInto(r, 2))

  private def out(root: Path) = MrFixture.runDir(root, tag)

  /** Directory (without part file name) to sorted JSON lines: output independent of partitioning.
    */
  private def logical(root: Path): Map[String, Vector[String]] =
    MrFixture.files(out(root)).toVector
      .filter(_._1.split('/').last.startsWith("part-"))
      .groupBy(_._1.split('/').init.mkString("/"))
      .view.mapValues(fs =>
        fs.flatMap((_, b) => new String(b, UTF_8).split("\n").toVector.filter(_.nonEmpty)).sorted
      ).toMap

  test(
    "the adversarial pipeline exercises rejects, conflicts, oversize teams, and oversize blocks"
  ) {
    val c = first._2.map(r => r.jobName -> r.counters).toMap
    assert(c("dblp-extract")("REJECTED_RECORDS") == 4) // 2 Clash versions, Open, www
    assert(c("dblp-extract")("CONFLICT_RECORDS") == 1)
    assert(c("team-pairs")("OVERSIZE_AUTHOR_TEAMS") == 1)
    assert(c("blocking")("OVERSIZE_BLOCKS") >= 1)
  }

  test("a second run into a fresh root writes byte-identical files") {
    val (rootA, _) = first
    val rootB = MrFixture.tempDir("determinism-b")
    runInto(rootB, 2)
    val a = MrFixture.files(out(rootA))
    val b = MrFixture.files(out(rootB))
    assert(a.keySet == b.keySet)
    val differing = a.keySet.filter(k => !java.util.Arrays.equals(a(k), b(k)))
    assert(differing.isEmpty, s"files differ: $differing")
  }

  test("a different reducer count gives the same logical output") {
    val (rootA, _) = first
    val rootC = MrFixture.tempDir("determinism-c")
    runInto(rootC, 4)
    val a = logical(rootA)
    val c = logical(rootC)
    assert(a.keySet == c.keySet)
    val differing = a.keySet.filter(k => a(k) != c(k))
    assert(differing.isEmpty, s"logical output differs in: $differing")
  }

  test("rerunning into the same root skips every job and changes no file or timestamp") {
    val (rootA, _) = first
    def snapshot = Files.walk(out(rootA)).iterator().asScala.filter(Files.isRegularFile(_))
      .map(p =>
        p.toString -> (Files.getLastModifiedTime(p).toMillis, Files.readAllBytes(p).toVector)
      )
      .toMap
    val before = snapshot
    val again = runInto(rootA, 2)
    assert(again.forall(_.skipped))
    assert(snapshot == before)
  }
