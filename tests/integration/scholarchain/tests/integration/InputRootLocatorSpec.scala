package scholarchain.tests.integration

import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.hadoop.HadoopPipeline
import scholarchain.hadoop.common.{JobNames, JobResult, ReasonCode, RejectRecord, SettingKeys}
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.hadoop.sources.SemanticScholarPapers
import scholarchain.tests.support.{LocalMr, MrFixture}

/** Phase 4 repair-03, D12: a reject's `inputFile` is the input file's path relative to the job's
  * input root (the deepest directory containing every configured input path), and reducers write
  * every reject and flag line with no dedup. Each test builds a concrete input layout, runs the
  * real jobs on LocalJobRunner, and states the exact locators and counts.
  */
class InputRootLocatorSpec extends AnyFunSuite:
  LocalMr.init()

  private val decl = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n"

  /** A DBLP file with one good record and one record without a title (MISSING_REQUIRED_FIELD). */
  private def dblp(tag: String): String =
    decl +
      s"<article key=\"j/$tag/Good\"><author>Ada Lov</author><author>Bo Ek</author>" +
      s"<title>Good $tag.</title><year>2020</year></article>\n" +
      s"<article key=\"j/$tag/Bad\"><author>A B</author></article>\n</dblp>\n"

  /** A Hadoop path string without percent-encoding (Hadoop's Path would keep `%20` literally). */
  private def hp(p: Path): String =
    val s = p.toAbsolutePath.toString.replace('\\', '/')
    if s.startsWith("/") then "file://" + s else "file:///" + s

  private var runs = 0

  private def runDblp(tag: String, root: Path, inputs: Seq[String]): (JobResult, Path) =
    runs += 1
    val out = root.resolve(s"run$runs")
    val conf = MrFixture.conf(out, tag, MrFixture.settings())
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), inputs.mkString(","))
    (DblpExtractJob.run(conf), MrFixture.jobDir(out, tag, JobNames.DblpExtract))

  /** (inputFile, sourceRecordId) of every reject line, sorted. */
  private def locs(dir: Path): Vector[(String, String)] =
    MrFixture.rejects(dir).map(x =>
      (x.inputFile.getOrElse("<none>"), x.sourceRecordId.getOrElse(""))
    )
      .sorted

  test("nested inputs given as files: locators are relative to their deepest common directory") {
    val root = MrFixture.tempDir("d12-nested-files")
    val x = MrFixture.write(root.resolve("in/a/x.xml"), dblp("x"))
    val y = MrFixture.write(root.resolve("in/a/b/y.xml"), dblp("y"))
    val (r, dir) = runDblp("d12-nested-files", root, Seq(hp(x), hp(y)))
    assert(locs(dir) == Vector(("b/y.xml", "j/y/Bad"), ("x.xml", "j/x/Bad")))
    assert(r.counters("REJECTED_RECORDS") == 2L)
  }

  test("nested input directories: a file under both is read twice and both rejects are written") {
    val root = MrFixture.tempDir("d12-nested-dirs")
    MrFixture.write(root.resolve("in/a/x.xml"), dblp("x"))
    MrFixture.write(root.resolve("in/a/b/y.xml"), dblp("y"))
    val (r, dir) = runDblp(
      "d12-nested-dirs",
      root,
      Seq(hp(root.resolve("in/a")), hp(root.resolve("in/a/b")))
    )
    // Input `in/a` lists x.xml and (recursively) b/y.xml; input `in/a/b` lists y.xml again.
    assert(locs(dir) == Vector(
      ("a/b/y.xml", "j/y/Bad"),
      ("a/b/y.xml", "j/y/Bad"),
      ("a/x.xml", "j/x/Bad")
    ))
    assert(r.counters("INPUT_RECORDS") == 6L)
    assert(r.counters("ACCEPTED_RECORDS") == 2L)
    assert(r.counters("DUPLICATE_RECORDS") == 1L)
    assert(r.counters("REJECTED_RECORDS") == 3L)
    assert(r.counters("SCHEMA_FAILURE_RECORDS") == 3L)
    // Two identical reject lines, not one.
    val yLines = MrFixture.lines(dir, "rejects").filter(_.contains("j/y/Bad"))
    assert(yLines.size == 2 && yLines.distinct.size == 1)
  }

  test("one file given as a file, as its directory, with a trailing slash, and as a glob") {
    val root = MrFixture.tempDir("d12-forms")
    val f = MrFixture.write(root.resolve("in/2024-01/dblp.xml"), dblp("f"))
    val forms = Vector(
      hp(f) -> "dblp.xml",
      hp(root.resolve("in/2024-01")) -> "2024-01/dblp.xml",
      (hp(root.resolve("in/2024-01")) + "/") -> "2024-01/dblp.xml",
      (hp(root.resolve("in")) + "/*/dblp.xml") -> "2024-01/dblp.xml"
    )
    forms.foreach { (input, expected) =>
      val (r, dir) = runDblp("d12-forms", root, Seq(input))
      assert(locs(dir) == Vector((expected, "j/f/Bad")), input)
      assert(r.counters("REJECTED_RECORDS") == 1L, input)
    }
  }

  test("Unicode, space, and percent characters in directory and file names") {
    val root = MrFixture.tempDir("d12-unicode")
    val u = MrFixture.write(root.resolve("in/dír with space/ü ñ.xml"), dblp("u"))
    val p = MrFixture.write(root.resolve("in/100% done/π.xml"), dblp("p"))
    val q = MrFixture.write(root.resolve("in/plain/q.xml"), dblp("q"))
    val (r, dir) = runDblp("d12-unicode", root, Seq(hp(u), hp(p), hp(q)))
    assert(locs(dir) == Vector(
      ("100% done/π.xml", "j/p/Bad"),
      ("dír with space/ü ñ.xml", "j/u/Bad"),
      ("plain/q.xml", "j/q/Bad")
    ))
    assert(r.counters("REJECTED_RECORDS") == 3L)
  }

  test("two inputs where one name is a string prefix of the other are told apart") {
    val root = MrFixture.tempDir("d12-prefix")
    MrFixture.write(root.resolve("in/run1/d.xml"), dblp("one"))
    MrFixture.write(root.resolve("in/run10/d.xml"), dblp("ten"))
    MrFixture.write(root.resolve("in/a/x.xml"), dblp("ax"))
    val ab = MrFixture.write(root.resolve("in/ab.xml"), dblp("ab"))
    val (_, dirs) = runDblp(
      "d12-prefix",
      root,
      Seq(hp(root.resolve("in/run1")), hp(root.resolve("in/run10")))
    )
    assert(locs(dirs) == Vector(("run1/d.xml", "j/one/Bad"), ("run10/d.xml", "j/ten/Bad")))
    val (_, files) = runDblp(
      "d12-prefix",
      root,
      Seq(hp(root.resolve("in/run1/d.xml")), hp(root.resolve("in/run10/d.xml")))
    )
    assert(locs(files) == Vector(("run1/d.xml", "j/one/Bad"), ("run10/d.xml", "j/ten/Bad")))
    val (_, mixed) = runDblp("d12-prefix", root, Seq(hp(root.resolve("in/a")), hp(ab)))
    assert(locs(mixed) == Vector(("a/x.xml", "j/ax/Bad"), ("ab.xml", "j/ab/Bad")))
  }

  // ------------------------------------------------------------------ whole pipeline

  private val s2Lines = Vector(
    """{"corpusid": 801, "title": "S2 good.", "authors": [{"authorId": "8", "name": "Ada Lov"}], "year": 2020}""",
    """{"title": "No id."}""",
    """{"corpusid": 802, "title": 5}"""
  )

  /** The same nested layout below `base`; returns the dblp and s2 input strings. */
  private def layout(base: Path): (String, String) =
    MrFixture.write(base.resolve("in/dblp/a/x.xml"), dblp("px"))
    MrFixture.write(base.resolve("in/dblp/a/b/y.xml"), dblp("py"))
    MrFixture.write(base.resolve("in/s2/one/p.jsonl"), s2Lines.mkString("", "\n", "\n"))
    MrFixture.write(base.resolve("in/s2/one/two/p.jsonl"), s2Lines.take(2).mkString("", "\n", "\n"))
    (
      Seq(hp(base.resolve("in/dblp/a")), hp(base.resolve("in/dblp/a/b"))).mkString(","),
      Seq(hp(base.resolve("in/s2/one/p.jsonl")), hp(base.resolve("in/s2/one/two/p.jsonl")))
        .mkString(",")
    )

  private val pipeTag = "d12-pipeline"

  private def pipeline(base: Path): (Path, Map[String, JobResult]) =
    val (d, s) = layout(base)
    val conf = MrFixture.conf(base, pipeTag, MrFixture.settings(maxTeam = 50))
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), d)
    conf.set(SettingKeys.input(SemanticScholarPapers.inputKind), s)
    val results = HadoopPipeline.run(conf, MrFixture.allJobs)
    (MrFixture.runDir(base, pipeTag), results.map(r => r.jobName -> r).toMap)

  private lazy val runA = pipeline(MrFixture.tempDir("d12-pipe-a"))
  private lazy val runB =
    pipeline(MrFixture.tempDir("d12-pipe-b").resolve("deeper/nested-further/root"))

  test("repeat runs of the same layout in different absolute roots are byte-identical") {
    val (dirA, resA) = runA
    val (dirB, resB) = runB
    MrFixture.allJobs.foreach { j =>
      val a = MrFixture.files(dirA.resolve(j))
      val b = MrFixture.files(dirB.resolve(j))
      assert(a.keySet == b.keySet, j)
      val differing = a.keySet.toVector.sorted.filterNot(k => java.util.Arrays.equals(a(k), b(k)))
      assert(differing.isEmpty, s"$j: files that differ: $differing")
      assert(MrFixture.required(resA(j)) == MrFixture.required(resB(j)), j)
    }
    // Locators are relative, so no absolute path of either root appears in any reject.
    val rej = MrFixture.rejects(dirA.resolve(JobNames.DblpExtract)) ++
      MrFixture.rejects(dirA.resolve(JobNames.SourceNormalize))
    assert(rej.nonEmpty)
    assert(rej.forall(x => x.inputFile.exists(f => !f.contains(":") && !f.startsWith("/"))), rej)
  }

  test("pipeline locators: dblp and s2 rejects name their files below each job's input root") {
    val (dirA, _) = runA
    assert(locs(dirA.resolve(JobNames.DblpExtract)) == Vector(
      ("a/b/y.xml", "j/py/Bad"),
      ("a/b/y.xml", "j/py/Bad"),
      ("a/x.xml", "j/px/Bad")
    ))
    val s2 = MrFixture.rejects(dirA.resolve(JobNames.SourceNormalize))
      .map(x => (x.inputFile.getOrElse("<none>"), x.inputOffset, x.reasonCode)).sortBy(_.toString)
    val second = s2Lines(0).length + 1L
    val third = second + s2Lines(1).length + 1L
    // The s2 inputs are the files in/s2/one/p.jsonl and in/s2/one/two/p.jsonl: their deepest
    // common directory is in/s2/one (source-normalize computes its own root from its inputs).
    assert(s2 == Vector(
      ("p.jsonl", Some(second), ReasonCode.MISSING_KEY),
      ("p.jsonl", Some(third), ReasonCode.MALFORMED_FIELD),
      ("two/p.jsonl", Some(second), ReasonCode.MISSING_KEY)
    ).sortBy(_.toString))
  }

  test("every job of the pipeline: counters reconcile with its reject and flag lines") {
    val (dirA, res) = runA
    def c(r: JobResult, k: String) = r.counters.getOrElse(k, 0L)
    val problems = MrFixture.allJobs.flatMap { j =>
      val r = res(j)
      val rej = MrFixture.rejects(dirA.resolve(j))
      val fl = MrFixture.flags(dirA.resolve(j))
      val checks = Vector(
        ("REJECTED_RECORDS", c(r, "REJECTED_RECORDS"), rej.size.toLong),
        ("FLAGGED_RECORDS", c(r, "FLAGGED_RECORDS"), fl.size.toLong),
        (
          "MISSING_KEY_RECORDS",
          c(r, "MISSING_KEY_RECORDS"),
          rej.count(_.reasonCode == ReasonCode.MISSING_KEY).toLong
        )
      ) ++ (if j == JobNames.DblpExtract || j == JobNames.SourceNormalize then
              Vector((
                "INPUT = ACCEPTED + DUPLICATE + REJECTED",
                c(r, "INPUT_RECORDS"),
                c(r, "ACCEPTED_RECORDS") + c(r, "DUPLICATE_RECORDS") + c(r, "REJECTED_RECORDS")
              ))
            else Vector.empty)
      checks.collect { case (n, counter, out) if counter != out => s"$j: $n $counter vs $out" }
    }
    assert(problems.isEmpty, problems.mkString("; "))
    // Exact totals of the two ingestion jobs (y.xml is read twice; s2 has 5 lines).
    assert(c(res(JobNames.DblpExtract), "INPUT_RECORDS") == 6L)
    assert(c(res(JobNames.DblpExtract), "REJECTED_RECORDS") == 3L)
    assert(c(res(JobNames.SourceNormalize), "INPUT_RECORDS") == 5L)
    assert(c(res(JobNames.SourceNormalize), "REJECTED_RECORDS") == 3L)
    assert(c(res(JobNames.SourceNormalize), "MISSING_KEY_RECORDS") == 2L)
  }
