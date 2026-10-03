package scholarchain.tests.adversarial

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.{AuthorMention, WorkRecord}
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.{JobNames, ReasonCode, SettingKeys}
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.tests.support.{LocalMr, MrFixture}
import scholarchain.tests.support.MrFixture.{req, required}

/** Adversarial DBLP XML through the real dblp-extract MapReduce job on LocalJobRunner. */
class DblpExtractMrAdversarialSpec extends AnyFunSuite:
  LocalMr.init()

  private def run(tag: String, file: Path, root: Path, extra: Map[String, String] = Map.empty) =
    val conf = MrFixture.conf(root, tag, MrFixture.settings() ++ extra)
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), file.toUri.toString)
    val r = DblpExtractJob.run(conf)
    (r, MrFixture.jobDir(root, tag, JobNames.DblpExtract))

  private def works(dir: Path): Vector[WorkRecord] =
    MrFixture.lines(dir, "works")
      .map(l => WireCodec.decode[WorkRecord](l).fold(es => fail(es.mkString("; ")), identity))

  private val decl = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"

  test("missing-field DBLP records: every input is accepted or rejected and the counters match") {
    val root = MrFixture.tempDir("dblp-missing")
    val xml = MrFixture.write(
      root.resolve("missing.xml"),
      decl +
        """<dblp>
          |<article key="j/x/Ok"><author>A B</author><title>Fine.</title><year>2020</year></article>
          |<article><author>A B</author><title>No key.</title></article>
          |<article key=""><author>A B</author><title>Empty key.</title></article>
          |<article key="j/x/NoTitle"><author>A B</author></article>
          |<article key="j/x/BadYear"><title>T.</title><year>MMXX</year></article>
          |<article key="j/x/NoYear"><author>C D</author><title>No year.</title></article>
          |<article key="j/x/NoAuthors"><title>No authors.</title><year>2019</year></article>
          |<article key="j/x/BlankAuthor"><author>  </author><title>T.</title></article>
          |<www key="homepages/x/P"><author>A B</author><title>Home Page</title></www>
          |<data key="data/x/D"><title>D.</title></data>
          |<person key="persons/x/Q"><title>Not a configured record element.</title></person>
          |</dblp>
          |""".stripMargin
    )
    val (r, dir) = run("dblp-missing", xml, root)
    // 10 records (<person> is not a record element). Accepted: Ok, NoYear, NoAuthors.
    // Rejected: 2 missing key, NoTitle, BadYear, BlankAuthor (schema), 2 unsupported types.
    assert(required(r) == req(10, 3, 7, missingKey = 2, schema = 3))
    assert(r.counters("UNSUPPORTED_RECORDS") == 2)
    val ws = works(dir).map(w => w.sourceRecordId -> (w.year, w.authors.size)).toMap
    assert(ws == Map(
      "j/x/Ok" -> (Some(2020), 1),
      "j/x/NoYear" -> (None, 1),
      "j/x/NoAuthors" -> (Some(2019), 0)
    ))
    val reasons = MrFixture.rejects(dir).map(_.reasonCode.toString).sorted
    assert(reasons == Vector(
      "MALFORMED_FIELD",
      "MISSING_KEY",
      "MISSING_KEY",
      "MISSING_REQUIRED_FIELD",
      "MISSING_REQUIRED_FIELD",
      "UNSUPPORTED_RECORD_TYPE",
      "UNSUPPORTED_RECORD_TYPE"
    ))
    assert(MrFixture.rejects(dir).forall(x =>
      x.rejectSchemaVersion == "hadoop-reject-v1" && x.inputFile.contains("missing.xml") &&
        x.inputOffset.isDefined && x.snapshot == MrFixture.Snapshot
    ))
  }

  test("a UTF-8 BOM before the XML declaration does not lose or corrupt any record") {
    val root = MrFixture.tempDir("dblp-bom")
    val body = decl +
      """<dblp>
        |<article key="j/x/Bom1"><author>Zoë Bom</author><title>First.</title></article>
        |<article key="j/x/Bom2"><author>A B</author><title>Second.</title></article>
        |</dblp>
        |""".stripMargin
    val bytes = Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte) ++ body.getBytes(UTF_8)
    val xml = MrFixture.writeBytes(root.resolve("bom.xml"), bytes)
    val (r, dir) = run("dblp-bom", xml, root)
    assert(required(r) == req(2, 2, 0))
    assert(works(dir).flatMap(_.authors.map(_.rawName)).toSet == Set("Zoë Bom", "A B"))
  }

  test("CRLF line ends: multi-line titles are collapsed and no carriage return reaches output") {
    val root = MrFixture.tempDir("dblp-crlf")
    val body = (decl +
      "<dblp>\n<article key=\"j/x/Crlf\">\n<author>A\nB</author>\n<title>Line one\nline two.</title>\n" +
      "<year>2020</year>\n</article>\n</dblp>\n").replace("\n", "\r\n")
    val xml = MrFixture.write(root.resolve("crlf.xml"), body)
    val (r, dir) = run("dblp-crlf", xml, root)
    assert(required(r) == req(1, 1, 0))
    val w = works(dir).head
    assert(w.title == "Line one line two.")
    assert(w.authors.map(_.rawName) == Vector("A B"))
    assert(!MrFixture.lines(dir, "works").exists(_.contains("\\r")))
  }

  test("invalid UTF-8 bytes in a record are never accepted as U+FFFD replacement characters") {
    val root = MrFixture.tempDir("dblp-bad-utf8")
    val good = (decl + "<dblp>\n<article key=\"j/x/Bad\"><author>M").getBytes(UTF_8)
    val latin = "üller".getBytes(ISO_8859_1) // 0xFC is not valid UTF-8 here
    val rest =
      ("</author><title>Encoding.</title></article>\n" +
        "<article key=\"j/x/Ok\"><author>A B</author><title>Ok.</title></article>\n</dblp>\n")
        .getBytes(UTF_8)
    val xml = MrFixture.writeBytes(root.resolve("bad-utf8.xml"), good ++ latin ++ rest)
    val (r, dir) = run("dblp-bad-utf8", xml, root)
    val accepted = MrFixture.lines(dir, "works") ++ MrFixture.lines(dir, "mentions")
    assert(!accepted.exists(_.contains("�")), "a replacement character was accepted as data")
    // The undecodable record must be visible as a reject, not silently repaired.
    assert(r.counters("INPUT_RECORDS") == 2)
    assert(r.counters("ACCEPTED_RECORDS") + r.counters("REJECTED_RECORDS") == 2)
    assert(MrFixture.rejects(dir).exists(_.sourceRecordId.contains("j/x/Bad")))
  }

  test("a file declared ISO-8859-1 is decoded as declared or rejected, never mis-decoded") {
    val root = MrFixture.tempDir("dblp-latin1")
    val text = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>\n<dblp>\n" +
      "<article key=\"j/x/Latin\"><author>Jürgen Müller</author><title>Größe.</title></article>\n" +
      "</dblp>\n"
    val xml = MrFixture.writeBytes(root.resolve("latin1.xml"), text.getBytes(ISO_8859_1))
    val (_, dir) = run("dblp-latin1", xml, root)
    val names = works(dir).flatMap(_.authors.map(_.rawName))
    val rejected = MrFixture.rejects(dir).exists(_.sourceRecordId.contains("j/x/Latin"))
    assert(
      names == Vector("Jürgen Müller") || (names.isEmpty && rejected),
      s"accepted names: $names"
    )
  }

  test("RECORD_TOO_LARGE: an oversized record is rejected with that reason and counted once") {
    val root = MrFixture.tempDir("dblp-large")
    val big = "<article key=\"j/x/Huge\"><author>A B</author><title>" + "x" * 5000 +
      "</title></article>"
    val xml = MrFixture.write(
      root.resolve("large.xml"),
      decl + "<dblp>\n" + big +
        "\n<article key=\"j/x/After\"><author>A B</author><title>After.</title></article>\n</dblp>\n"
    )
    val (r, dir) = run("dblp-large", xml, root, Map(SettingKeys.DblpMaxRecordBytes -> "1024"))
    assert(required(r) == req(2, 1, 1, schema = 1))
    val rej = MrFixture.rejects(dir)
    assert(rej.map(x => (x.reasonCode, x.sourceRecordId)) ==
      Vector((ReasonCode.RECORD_TOO_LARGE, Some("j/x/Huge"))))
    assert(works(dir).map(_.sourceRecordId) == Vector("j/x/After"))
  }

  test("tiny input splits (37 bytes) over an awkward file give the whole-file logical output") {
    val root = MrFixture.tempDir("dblp-splits")
    val body = decl +
      "<dblp>\r\n" +
      (1 to 12).map { i =>
        val names = (1 to (i % 4) + 1).map(j => s"<author>Ñame$j Ünï$i 名$j</author>").mkString
        s"<article key=\"j/x/S$i\">$names<title>Tïtle\r\n$i.</title><year>20${10 + i}</year></article>"
      }.mkString("\r\n") +
      "\r\n<www key=\"homepages/x/W\"><author>W W</author><title>Home Page</title></www>\r\n</dblp>\r\n"
    val xml = MrFixture.write(root.resolve("splits.xml"), body)
    val (rWhole, dirWhole) = run("dblp-splits", xml, root.resolve("whole"))
    val (rSplit, dirSplit) = run(
      "dblp-splits",
      xml,
      root.resolve("split"),
      Map("mapreduce.input.fileinputformat.split.maxsize" -> "37")
    )
    assert(required(rWhole) == req(13, 12, 1))
    assert(required(rSplit) == required(rWhole))
    def logical(d: Path) = Vector("works", "mentions", "venues", "rejects").map(s =>
      MrFixture.lines(d, s).sorted
    )
    assert(logical(dirSplit) == logical(dirWhole))
    val mentions = MrFixture.lines(dirWhole, "mentions")
      .map(l => WireCodec.decode[AuthorMention](l).fold(es => fail(es.mkString), identity))
    assert(mentions.size == (1 to 12).map(i => (i % 4) + 1).sum)
  }
