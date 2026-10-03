package scholarchain.tests.integration

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.hadoop.HadoopPipeline
import scholarchain.hadoop.common.{JobNames, JobResult, ReasonCode, RejectRecord, SettingKeys}
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.hadoop.sources.SemanticScholarPapers
import scholarchain.tests.support.{LocalMr, MrFixture}

/** Counter reconciliation (repair-02 work order, item 6): for each job, the required counters must
  * agree with the reject and flag lines the job wrote.
  *
  * Invariants checked per job:
  *   - REJECTED_RECORDS = reject lines; FLAGGED_RECORDS = flag lines.
  *   - MISSING_KEY_RECORDS = rejects with MISSING_KEY; UNSUPPORTED_RECORDS = rejects with
  *     UNSUPPORTED_RECORD_TYPE; SCHEMA_FAILURE_RECORDS = all other non-conflict rejects.
  *   - CONFLICT_RECORDS = keys with CONFLICTING_DUPLICATE rejects + conflict-reason flags and
  *     conflict-reason rejects that are not CONFLICTING_DUPLICATE.
  *   - Ingestion jobs: INPUT_RECORDS = ACCEPTED_RECORDS + DUPLICATE_RECORDS + REJECTED_RECORDS
  *     (every input record is accepted once, absorbed as an identical duplicate, or rejected).
  */
class CounterReconciliationSpec extends AnyFunSuite:
  LocalMr.init()

  private val conflictReasons = Set(
    ReasonCode.IDENTIFIER_CONFLICT,
    ReasonCode.IDENTIFIER_COLLISION_WITHIN_SOURCE,
    ReasonCode.CONFLICTING_DUPLICATE,
    ReasonCode.DERIVED_ENTITY_CONFLICT
  )

  /** Every violated invariant of one job, as readable strings. */
  private def violations(r: JobResult, dir: Path, ingestion: Boolean): Vector[String] =
    def c(name: String) = r.counters.getOrElse(name, 0L)
    val rej = MrFixture.rejects(dir)
    val fl = MrFixture.flags(dir)
    def count(xs: Vector[RejectRecord], p: RejectRecord => Boolean) = xs.count(p).toLong
    val nonConflict = rej.filterNot(x => conflictReasons(x.reasonCode))
    val checks = Vector(
      ("REJECTED_RECORDS", c("REJECTED_RECORDS"), rej.size.toLong),
      ("FLAGGED_RECORDS", c("FLAGGED_RECORDS"), fl.size.toLong),
      (
        "MISSING_KEY_RECORDS",
        c("MISSING_KEY_RECORDS"),
        count(rej, _.reasonCode == ReasonCode.MISSING_KEY)
      ),
      (
        "UNSUPPORTED_RECORDS",
        c("UNSUPPORTED_RECORDS"),
        count(rej, _.reasonCode == ReasonCode.UNSUPPORTED_RECORD_TYPE)
      ),
      (
        "SCHEMA_FAILURE_RECORDS",
        c("SCHEMA_FAILURE_RECORDS"),
        count(
          nonConflict,
          x =>
            x.reasonCode != ReasonCode.MISSING_KEY && x.reasonCode != ReasonCode.UNSUPPORTED_RECORD_TYPE
        )
      ),
      (
        "CONFLICT_RECORDS",
        c("CONFLICT_RECORDS"),
        rej.filter(_.reasonCode == ReasonCode.CONFLICTING_DUPLICATE)
          .map(x => x.sourceRecordId).distinct.size.toLong +
          count(fl, x => conflictReasons(x.reasonCode)) +
          count(
            rej,
            x => conflictReasons(x.reasonCode) && x.reasonCode != ReasonCode.CONFLICTING_DUPLICATE
          )
      )
    ) ++ (if ingestion then
            Vector((
              "INPUT_RECORDS = ACCEPTED + DUPLICATE + REJECTED",
              c("INPUT_RECORDS"),
              c("ACCEPTED_RECORDS") + c("DUPLICATE_RECORDS") + c("REJECTED_RECORDS")
            ))
          else Vector.empty)
    checks.collect {
      case (name, counter, fromOutput) if counter != fromOutput =>
        s"${r.jobName}: $name counter $counter, outputs say $fromOutput"
    }

  private val decl = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n"

  /** DBLP records covering every reject category and flag kind the mapper produces. */
  private val dblpBytes: Array[Byte] =
    (decl +
      "<article key=\"j/r/Ok\"><author>Ada Lov</author><author>Bo Ek</author><author>Cy Dee</author><title>Ok.</title><year>2020</year><journal>J R</journal></article>\n" +
      "<article key=\"j/r/Dup\"><author>Ada Lov</author><title>Dup.</title></article>\n" +
      "<article key=\"j/r/Dup\"><author>Ada Lov</author><title>Dup.</title></article>\n" +
      "<article key=\"j/r/Clash\"><author>A B</author><title>One.</title></article>\n" +
      "<article key=\"j/r/Clash\"><author>A B</author><title>Two.</title></article>\n" +
      "<article key=\"j/r/Clash\"><author>A B</author><title>Two.</title></article>\n" +
      "<article><author>No Key</author><title>Missing.</title></article>\n" +
      "<www key=\"h/r/W\"><author>W</author><title>Home Page</title></www>\n" +
      "<article key=\"j/r/NoTitle\"><author>A B</author></article>\n" +
      "<article key=\"j/r/BadXml\"><author>A B</author><title>x</titel></article>\n" +
      "<article key=\"j/r/TwoDois\"><author>C D</author><title>Two DOIs.</title>" +
      "<ee>https://doi.org/10.5555/r1</ee><ee>https://doi.org/10.5555/r2</ee></article>\n" +
      "<article key=\"j/r/BadDoi\"><author>C D</author><title>Bad DOI.</title><ee>https://doi.org/nonsense</ee></article>\n")
      .getBytes(UTF_8) ++
      "<article key=\"j/r/Enc\"><author>M".getBytes(UTF_8) ++ "ü".getBytes(ISO_8859_1) ++
      "ller</author><title>Enc.</title></article>\n</dblp>\n".getBytes(UTF_8)

  private val s2Lines = Vector(
    """{"corpusid": 501, "title": "S2 ok.", "authors": [{"authorId": "7", "name": "Ada Lov"}], "year": 2020}""",
    """{"corpusid": 501, "title": "S2 ok.", "authors": [{"authorId": "7", "name": "Ada Lov"}], "year": 2020}""",
    """{"corpusid": 502, "title": "Clash A."}""",
    """{"corpusid": 502, "title": "Clash B."}""",
    """{"title": "No id."}""",
    """{"corpusid": 9007199254740993, "title": "Too big."}""",
    """{"corpusid": 503, "title": "Bad link.", "externalids": {"DBLP": "bad key"}}""",
    """{"corpusid": 504, "title": 5}""",
    """{"corpusid": 505, "title": "Broken JSON."""
  )

  private val tag = "reconcile"

  private lazy val pipeline: (Path, Map[String, JobResult]) =
    val root = MrFixture.tempDir("reconcile")
    val xml = MrFixture.writeBytes(root.resolve("in/dblp.xml"), dblpBytes)
    val s2 = MrFixture.write(root.resolve("in/s2.jsonl"), s2Lines.mkString("", "\n", "\n"))
    val conf = MrFixture.conf(root, tag, MrFixture.settings(maxTeam = 2, maxBlock = 2))
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), xml.toUri.toString)
    conf.set(SettingKeys.input(SemanticScholarPapers.inputKind), s2.toUri.toString)
    val results = HadoopPipeline.run(conf, MrFixture.allJobs)
    (root, results.map(r => r.jobName -> r).toMap)

  private def dir(job: String) = MrFixture.jobDir(pipeline._1, tag, job)

  test("dblp-extract: required counters reconcile with rejects/ and flags/") {
    val r = pipeline._2(JobNames.DblpExtract)
    assert(
      violations(r, dir(JobNames.DblpExtract), ingestion = true).isEmpty,
      violations(r, dir(JobNames.DblpExtract), ingestion = true).mkString("; ")
    )
    // Sanity: the fixture really exercises every category.
    val reasons = MrFixture.rejects(dir(JobNames.DblpExtract)).map(_.reasonCode).toSet
    assert(
      Set(
        ReasonCode.MISSING_KEY,
        ReasonCode.UNSUPPORTED_RECORD_TYPE,
        ReasonCode.MISSING_REQUIRED_FIELD,
        ReasonCode.MALFORMED_SYNTAX,
        ReasonCode.INVALID_ENCODING,
        ReasonCode.CONFLICTING_DUPLICATE
      ).subsetOf(reasons),
      reasons
    )
    assert(MrFixture.flags(dir(JobNames.DblpExtract)).map(_.reasonCode).toSet.contains(
      ReasonCode.IDENTIFIER_CONFLICT
    ))
    assert(r.counters("INPUT_RECORDS") == 13L)
    assert(r.counters("DUPLICATE_RECORDS") == 2L)
  }

  test("source-normalize: required counters reconcile with rejects/ and flags/") {
    val r = pipeline._2(JobNames.SourceNormalize)
    val v = violations(r, dir(JobNames.SourceNormalize), ingestion = true)
    assert(v.isEmpty, v.mkString("; "))
    assert(r.counters("INPUT_RECORDS") == s2Lines.size.toLong)
    assert(MrFixture.rejects(dir(JobNames.SourceNormalize))
      .exists(x =>
        x.reasonCode == ReasonCode.MALFORMED_FIELD && x.raw.contains("9007199254740993")
      ))
  }

  test("identifier-keys, blocking, match-candidates, team-pairs: counters reconcile with outputs") {
    val jobs = Vector(
      JobNames.IdentifierKeys,
      JobNames.Blocking,
      JobNames.MatchCandidates,
      JobNames.TeamPairs
    )
    val v = jobs.flatMap(j => violations(pipeline._2(j), dir(j), ingestion = false))
    assert(v.isEmpty, v.mkString("; "))
    // Every job reports all ten required counters, zero included.
    MrFixture.allJobs.foreach(j =>
      assert(!MrFixture.required(pipeline._2(j)).values.exists(_ < 0), j)
    )
  }

  test("two input files with the same base name in different directories: no reject disappears") {
    // Both copies have one good and one bad record at identical offsets. Four input records: the
    // good work is accepted once and counted once as a duplicate; each bad record must still be
    // accounted for, so INPUT = ACCEPTED + DUPLICATE + REJECTED and the schema-failure counter
    // equals the reject lines.
    val root = MrFixture.tempDir("reconcile-basename")
    val text = decl +
      "<article key=\"j/b/Good\"><author>A B</author><title>Good.</title></article>\n" +
      "<article key=\"j/b/Bad\"><author>A B</author></article>\n</dblp>\n"
    val a = MrFixture.write(root.resolve("in/2024-01/dblp.xml"), text)
    val b = MrFixture.write(root.resolve("in/2024-02/dblp.xml"), text)
    val conf = MrFixture.conf(root, "reconcile-basename", MrFixture.settings())
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), s"${a.toUri},${b.toUri}")
    val r = DblpExtractJob.run(conf)
    val d = MrFixture.jobDir(root, "reconcile-basename", JobNames.DblpExtract)
    assert(r.counters("INPUT_RECORDS") == 4L)
    val v = violations(r, d, ingestion = true)
    assert(v.isEmpty, v.mkString("; ") + s"; reject lines: ${MrFixture.rejects(d).size}")
  }
