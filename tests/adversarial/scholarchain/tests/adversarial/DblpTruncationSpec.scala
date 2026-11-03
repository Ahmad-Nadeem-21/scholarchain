package scholarchain.tests.adversarial

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.SourceType
import scholarchain.hadoop.HadoopPipeline
import scholarchain.hadoop.common.{JobNames, Normalized, Problem, ReasonCode, SettingKeys}
import scholarchain.hadoop.dblp.{
  DblpExtractJob,
  DblpNormalizer,
  DblpRecordParser,
  DblpRecordScanner,
  RawDblpRecord
}
import scholarchain.tests.support.{LocalMr, MrFixture}

/** Phase 11 batch A, category 1: truncated and malformed DBLP XML.
  *
  * A DBLP dump that is cut short (failed download, full disk, killed writer) must never yield a
  * partly read record. Two properties are checked here: (1) at EVERY byte offset of a document, the
  * reader accepts exactly the records whose end tag is fully present and accepts them with exactly
  * the content of the whole-file read; (2) through the real dblp-extract job, files cut at each
  * structural boundary reject the cut record visibly and never decode a half character.
  */
class DblpTruncationSpec extends AnyFunSuite:
  LocalMr.init()

  private val elements = MrFixture.elements.split(",").toSet
  private val selected = MrFixture.selected.split(",").toSet
  private val ctx = MrFixture.ctx(SourceType.Dblp)

  private def scan(bytes: Array[Byte]): Vector[RawDblpRecord] =
    val s = DblpRecordScanner(new ByteArrayInputStream(bytes), 0L, Long.MaxValue, elements, 1 << 20)
    Iterator.continually(s.next()).takeWhile(_.isDefined).flatten.toVector

  /** Scanner, parser, normalizer: what the dblp-extract mapper does with each scanned record. */
  private def read(bytes: Array[Byte]): Vector[Either[Problem, Normalized]] =
    val parser = new DblpRecordParser("")
    scan(bytes).map { r =>
      val raw = new String(r.bytes, UTF_8)
      parser.parse(raw) match
        case Left(err) => Left(Problem(ReasonCode.MALFORMED_SYNTAX, err, None))
        case Right(rec) => DblpNormalizer.normalize(rec, raw, ctx, selected)
    }

  private def accepted(rs: Vector[Either[Problem, Normalized]]): Vector[Normalized] =
    rs.collect { case Right(n) => n }

  private val head = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n"

  /** Real records in file order, with a commented-out ghost record between R1 and R2. */
  private val r1 =
    "<article key=\"journals/x/R1\"><author>Zoë Ångström</author>" +
      "<title>First 名字 😀.</title><year>2020</year></article>"
  private val ghost =
    "<!-- <article key=\"journals/x/Ghost\"><author>G H</author><title>Ghost.</title></article> -->"
  private val r2 =
    "<inproceedings key=\"conf/x/R2\"><author>Ж Б</author><author>C D</author>" +
      "<title><![CDATA[Two <b> & three]]></title><booktitle>BK</booktitle><year>2021</year>" +
      "</inproceedings>"
  private val r3 = "<book key=\"books/x/R3\"><author>E F</author><title>Third.</title></book>"
  private val r4 =
    "<article key=\"journals/x/R4\"><author>G H</author><title>Fourth.</title></article >"
  private val doc = head + Vector(r1, ghost, r2, r3, r4).mkString("\n") + "\n</dblp>\n"
  private val docBytes = doc.getBytes(UTF_8)

  /** (key, byte offset just past the record's closing '>') for the four real records. */
  private val ends: Vector[(String, Int)] =
    Vector("journals/x/R1" -> r1, "conf/x/R2" -> r2, "books/x/R3" -> r3, "journals/x/R4" -> r4)
      .map((k, r) =>
        val at = doc.indexOf(r)
        assert(at >= 0)
        k -> doc.substring(0, at + r.length).getBytes(UTF_8).length
      )

  private lazy val full: Map[String, Normalized] =
    accepted(read(docBytes)).map(n => n.work.sourceRecordId -> n).toMap

  test("the whole document accepts exactly the four real records and never the commented ghost") {
    assert(ends.map(_._1) == Vector("journals/x/R1", "conf/x/R2", "books/x/R3", "journals/x/R4"))
    assert(full.keySet == ends.map(_._1).toSet)
    assert(full("conf/x/R2").work.title == "Two <b> & three")
  }

  test("a document cut at EVERY byte offset accepts exactly the records whose end tag is present") {
    val bad = (0 to docBytes.length).flatMap { n =>
      val got = accepted(read(docBytes.take(n))).map(_.work.sourceRecordId)
      val want = ends.filter(_._2 <= n).map(_._1)
      if got != want then Some(s"cut at $n: accepted $got, expected $want") else None
    }
    assert(bad.isEmpty, bad.take(10).mkString("; "))
  }

  test("a record accepted from a cut document equals the whole-file record, field for field") {
    val bad = (0 to docBytes.length).flatMap { n =>
      accepted(read(docBytes.take(n))).filter(x => full.get(x.work.sourceRecordId).forall(_ != x))
        .map(x => s"cut at $n: ${x.work.sourceRecordId} differs from the whole-file read")
    }
    assert(bad.isEmpty, bad.take(10).mkString("; "))
  }

  test("a cut inside the commented-out ghost never exposes the ghost as a record") {
    val start = doc.indexOf(ghost)
    val inner = doc.indexOf("<article key=\"journals/x/Ghost\"")
    val from = doc.substring(0, inner).getBytes(UTF_8).length
    val to = doc.substring(0, start + ghost.length).getBytes(UTF_8).length
    (from to to).foreach { n =>
      val keys = accepted(read(docBytes.take(n))).map(_.work.sourceRecordId)
      assert(keys == Vector("journals/x/R1"), s"cut at $n")
    }
  }

  // ------------------------------------------------------------------ markup inside a record

  private def one(body: String): Vector[Either[Problem, Normalized]] =
    read((head + body + "\n</dblp>\n").getBytes(UTF_8))

  test("a '/>' inside an attribute value of a record's start tag does not make it self-closing") {
    val out = one(
      "<article key=\"journals/x/Slash\" note=\"x/>y\"><author>A B</author><title>Slash.</title>" +
        "</article>"
    )
    assert(accepted(out).map(n => n.work.sourceRecordId -> n.work.title) ==
      Vector("journals/x/Slash" -> "Slash."))
  }

  test("a single-quoted key attribute is read like a double-quoted one") {
    val out = one("<article key='journals/x/Sq'><author>A B</author><title>Sq.</title></article>")
    assert(accepted(out).map(_.work.sourceRecordId) == Vector("journals/x/Sq"))
  }

  test("a CDATA section holding ']]>' split over two sections gives the literal text") {
    val out = one(
      "<article key=\"journals/x/Cd\"><author>A B</author>" +
        "<title><![CDATA[a]]]]><![CDATA[>b]]></title></article>"
    )
    assert(accepted(out).map(_.work.title) == Vector("a]]>b"))
  }

  test("a comment and a processing instruction inside a title are not part of the title") {
    val out = one(
      "<article key=\"journals/x/Cm\"><author>A B</author>" +
        "<title>Left<!-- hidden </title></article> -->Right<?pi data?>End</title></article>"
    )
    val titles = accepted(out).map(_.work.title)
    assert(titles == Vector("LeftRightEnd"), s"got $titles")
  }

  test("a comment inside an author name is dropped; the name is the text around it") {
    val out = one(
      "<article key=\"journals/x/Ca\"><author>An<!-- no -->na Bo</author><title>T.</title></article>"
    )
    assert(accepted(out).map(_.work.authors.map(_.rawName)) == Vector(Vector("Anna Bo")))
  }

  test("a DBLP file with no records, or only the XML declaration, is read as zero records") {
    assert(read(head.getBytes(UTF_8)).isEmpty)
    assert(read("<?xml version=\"1.0\" encoding=\"UTF-8\"?>".getBytes(UTF_8)).isEmpty)
    assert(read(Array.emptyByteArray).isEmpty)
  }

  // ------------------------------------------------------------------ through dblp-extract

  private val tag = "dblp-trunc"

  private def fileWith(complete: Seq[(String, String)], tail: Array[Byte]): Array[Byte] =
    val body = complete.map { (k, a) =>
      s"<article key=\"journals/t/$k\"><author>$a</author><title>Title $k.</title></article>\n"
    }.mkString
    (head + body).getBytes(UTF_8) ++ tail

  private lazy val run: (Path, Map[String, Long]) =
    val root = MrFixture.tempDir(tag)
    val f1 = fileWith(
      Seq("A1" -> "Aa Aa"),
      "<article key=\"journals/t/Cut1\"><author>Trunc One".getBytes(UTF_8)
    )
    val f2 = fileWith(Seq("B1" -> "Bb Bb", "B2" -> "Bc Bc"), Array.emptyByteArray)
    val f3 = fileWith(Seq("C1" -> "Cc Cc"), "<article ke".getBytes(UTF_8))
    // 'Ж' is 0xD0 0x96 in UTF-8: cut after the lead byte.
    val f4 = fileWith(
      Seq("D1" -> "Dd Dd"),
      "<article key=\"journals/t/Cut4\"><author>Trunc Four</author><title>Ж".getBytes(
        UTF_8
      ).dropRight(1)
    )
    val f5 = fileWith(
      Seq("E1" -> "Ee Ee"),
      ("<article key=\"journals/t/Cut5\"><author>Trunc Five</author><title>T.</title></arti")
        .getBytes(UTF_8)
    )
    val uris = Vector("f1", "f2", "f3", "f4", "f5").zip(Vector(f1, f2, f3, f4, f5)).map((n, b) =>
      MrFixture.writeBytes(root.resolve(s"in/dblp/$n.xml"), b).toUri.toString
    )
    val conf = MrFixture.conf(root, tag, MrFixture.settings())
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), uris.mkString(","))
    val res = HadoopPipeline.run(conf, Vector(JobNames.DblpExtract))
    (root, res.head.counters)

  private def dir = MrFixture.jobDir(run._1, tag, JobNames.DblpExtract)

  test("files cut at structural boundaries accept exactly their complete records") {
    val keys = MrFixture.lines(dir, "works").map(l => ujson.read(l)("sourceRecordId").str).sorted
    assert(keys == Vector(
      "journals/t/A1",
      "journals/t/B1",
      "journals/t/B2",
      "journals/t/C1",
      "journals/t/D1",
      "journals/t/E1"
    ))
  }

  test("a record cut mid-text, mid-character, or mid-end-tag is one visible reject, not a work") {
    val rej = MrFixture.rejects(dir)
    Vector("Trunc One", "Trunc Four", "Trunc Five").foreach { marker =>
      val hits = rej.filter(_.raw.contains(marker))
      assert(hits.size == 1, s"$marker: ${hits.map(h => (h.reasonCode, h.raw))}")
      assert(
        hits.head.reasonCode == ReasonCode.MALFORMED_SYNTAX ||
          hits.head.reasonCode == ReasonCode.INVALID_ENCODING,
        s"$marker rejected as ${hits.head.reasonCode}"
      )
    }
    assert(rej.forall(r => !r.raw.contains("Bb Bb") && !r.raw.contains("Bc Bc")))
  }

  test("no half character reaches an output: no replacement character in any works line") {
    val all = MrFixture.lines(dir, "works").mkString("\n")
    assert(!all.contains('�'))
  }

  test("every scanned record is accepted or rejected exactly once (counters reconcile)") {
    val c = run._2
    val in = c("INPUT_RECORDS")
    val out = c("ACCEPTED_RECORDS") + c("REJECTED_RECORDS") + c("DUPLICATE_RECORDS")
    assert(c("ACCEPTED_RECORDS") == 6L)
    assert(in == out, s"input $in != accepted+rejected+duplicate $out")
  }
