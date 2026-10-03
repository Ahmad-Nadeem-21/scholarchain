package scholarchain.hadoop.dblp

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.hadoop.testkit.PipelineFixture

class DblpRecordScannerSpec extends AnyFunSuite:
  private val elements = PipelineFixture.elements.split(",").toSet

  private def scan(bytes: Array[Byte], start: Long, end: Long, max: Int = 1 << 20)
      : Vector[RawDblpRecord] =
    val in = new ByteArrayInputStream(bytes, start.toInt, bytes.length - start.toInt)
    val s = DblpRecordScanner(in, start, end, elements, max)
    Iterator.continually(s.next()).takeWhile(_.isDefined).flatten.toVector

  private def scanSplits(bytes: Array[Byte], size: Int): Vector[RawDblpRecord] =
    (0 until bytes.length by size).toVector.flatMap(s =>
      scan(bytes, s.toLong, math.min(bytes.length.toLong, s.toLong + size))
    )

  private def view(rs: Vector[RawDblpRecord]) =
    rs.map(r => (r.offset, r.element, new String(r.bytes, UTF_8), r.complete))

  private val sample = Files.readAllBytes(PipelineFixture.sample("dblp/sample.xml"))
  private val sampleText = new String(sample, UTF_8)

  test("reads the six records of the sample, each from '<' through its end tag") {
    val rs = scan(sample, 0, sample.length.toLong)
    assert(rs.map(_.element) ==
      Vector("article", "inproceedings", "inproceedings", "article", "inproceedings", "www"))
    assert(rs.forall(_.complete))
    rs.foreach { r =>
      val text = new String(r.bytes, UTF_8)
      assert(text.startsWith(s"<${r.element} "))
      assert(text.endsWith(s"</${r.element}>"))
      // The offset is the byte position of '<' in the file.
      assert(java.util.Arrays.equals(
        sample.slice(r.offset.toInt, r.offset.toInt + r.bytes.length),
        r.bytes
      ))
    }
    // Nothing from the prologue (DOCTYPE, comments mentioning record names) is a record.
    assert(rs.head.offset == sampleText.getBytes(UTF_8).indexOfSlice("<article ".getBytes(UTF_8)))
  }

  test("every two-way split point yields exactly the same records, each read once") {
    val whole = view(scan(sample, 0, sample.length.toLong))
    (0 to sample.length).foreach { cut =>
      val parts = scan(sample, 0, cut.toLong) ++ scan(sample, cut.toLong, sample.length.toLong)
      assert(view(parts) == whole, s"split at byte $cut")
    }
  }

  test("many small splits (1, 2, 7, 64, 100, 257, 1000 bytes) yield the same records") {
    val whole = view(scan(sample, 0, sample.length.toLong))
    Seq(1, 2, 7, 64, 100, 257, 1000).foreach(size =>
      assert(view(scanSplits(sample, size)) == whole, s"split size $size")
    )
  }

  test("an unterminated record is returned incomplete and the next record is still found") {
    val text =
      "<dblp>\n<article key=\"a\"><title>T</title>\n<inproceedings key=\"b\"><title>U</title></inproceedings>\n</dblp>"
    val rs = scan(text.getBytes(UTF_8), 0, text.length.toLong)
    assert(rs.map(r => (r.element, r.complete)) == Vector(
      ("article", false),
      ("inproceedings", true)
    ))
    assert(new String(rs(0).bytes, UTF_8) == "<article key=\"a\"><title>T</title>\n")
  }

  test("a record that reaches the size bound is cut at exactly the bound; scanning resumes") {
    val big = "<article key=\"big\"><title>" + ("x" * 500) + "</title></article>\n"
    val text = "<dblp>" + big + "<article key=\"ok\"><title>ok</title></article></dblp>"
    val rs = scan(text.getBytes(UTF_8), 0, text.length.toLong, max = 100)
    assert(rs.map(r => (r.element, r.complete, r.bytes.length)).head == ("article", false, 100))
    assert(new String(rs.last.bytes, UTF_8) == "<article key=\"ok\"><title>ok</title></article>")
  }

  test("end of input inside a record gives an incomplete record") {
    val text = "<dblp><article key=\"a\"><title>T</ti"
    val rs = scan(text.getBytes(UTF_8), 0, text.length.toLong)
    assert(rs.map(_.complete) == Vector(false))
  }

  test("only exact record element names followed by a delimiter start records") {
    val text = "<dblp><articles key=\"x\"/><article>t</article><www key=\"k\"/></dblp>"
    val rs = scan(text.getBytes(UTF_8), 0, text.length.toLong)
    assert(view(rs).map(v => (v._2, v._3, v._4)) ==
      Vector(("article", "<article>t</article>", true), ("www", "<www key=\"k\"/>", true)))
  }

  test("a record whose '<' lies in a later split is not read by this split") {
    val text = "<dblp><article>a</article><article>b</article></dblp>"
    val bytes = text.getBytes(UTF_8)
    val second = text.indexOf("<article>b")
    assert(scan(bytes, 0, second.toLong).map(_.offset) == Vector(text.indexOf("<article>a").toLong))
    assert(scan(bytes, 0, second.toLong + 1).map(_.offset).last == second.toLong)
  }

  // ------------------------------------------------------------------ Phase 4 repair-02 (D3-D5)

  /** The records of one split as the record reader reads them: the file from byte 0. */
  private def scanForSplit(bytes: Array[Byte], start: Long, end: Long, max: Int = 1 << 20) =
    val s = DblpRecordScanner.forSplit(new ByteArrayInputStream(bytes), start, end, elements, max)
    Iterator.continually(s.next()).takeWhile(_.isDefined).flatten.toVector

  private def scanCuts(bytes: Array[Byte], cuts: Seq[Int], max: Int = 1 << 20) =
    val bounds = (0 +: cuts.sorted :+ bytes.length).distinct
    bounds.sliding(2).toVector.flatMap {
      case Seq(a, b) => scanForSplit(bytes, a.toLong, b.toLong, max)
      case _ => Vector.empty
    }

  /** Record-like text inside a DOCTYPE comment, an entity value, a processing instruction, comments
    * (outside and inside a record), and CDATA sections (inside and outside a record); end tags with
    * whitespace; an attribute holding `>`.
    */
  private val tricky: String =
    """<?xml version="1.0" encoding="UTF-8"?>
      |<!DOCTYPE dblp [
      |<!-- don't read this: <article key="dtd/Ghost"> -->
      |<!ENTITY e "<article key='ent/Ghost'>">
      |]>
      |<?note <article key="pi/Ghost"></article> ?>
      |<dblp>
      |<!-- <article key="c/Ghost"><title>G</title></article> -->
      |<article key="a/One"><title><![CDATA[x <article key="cd/Ghost"> </article> y]]></title><!-- </article> <article key="c2/Ghost"> --></article >
      |<![CDATA[<inproceedings key="cd2/Ghost"></inproceedings>]]>
      |<inproceedings key="a/Two" note="x>y"><title>T</title></inproceedings
      |>
      |<www key="a/Three"/>
      |</dblp>
      |""".stripMargin

  private def keys(rs: Vector[RawDblpRecord]) =
    rs.map(r => """key="([^"]*)"""".r.findFirstMatchIn(new String(r.bytes, UTF_8)).map(_.group(1)))

  test("record-like text in comments, CDATA, PIs, and the DOCTYPE never becomes a record") {
    val bytes = tricky.getBytes(UTF_8)
    val rs = scanForSplit(bytes, 0, bytes.length.toLong)
    assert(keys(rs) == Vector(Some("a/One"), Some("a/Two"), Some("a/Three")))
    assert(rs.forall(_.complete))
    val one = new String(rs.head.bytes, UTF_8)
    assert(one.contains("<![CDATA[x <article key=\"cd/Ghost\"> </article> y]]>"))
    assert(one.endsWith("--></article >"))
    assert(new String(rs(1).bytes, UTF_8).endsWith("</inproceedings\n>"))
    rs.foreach(r =>
      assert(java.util.Arrays.equals(
        bytes.slice(r.offset.toInt, r.offset.toInt + r.bytes.length),
        r.bytes
      ))
    )
  }

  test("an end tag with whitespace before '>' closes the record, also as the last record") {
    val text = "<dblp><article key=\"a\"><title>T</title></article >\n" +
      "<article key=\"b\"><title>U</title></article\t\r\n></dblp>"
    val rs = scan(text.getBytes(UTF_8), 0, text.length.toLong)
    assert(rs.map(r => (new String(r.bytes, UTF_8), r.complete)) == Vector(
      ("<article key=\"a\"><title>T</title></article >", true),
      ("<article key=\"b\"><title>U</title></article\t\r\n>", true)
    ))
    // A longer element name is not the record's end tag.
    val t2 = "<dblp><book key=\"a\"><booktitle>B</booktitle ></book></dblp>"
    val r2 = scan(t2.getBytes(UTF_8), 0, t2.length.toLong)
    assert(r2.map(r => (new String(r.bytes, UTF_8), r.complete)) ==
      Vector(("<book key=\"a\"><booktitle>B</booktitle ></book>", true)))
  }

  test("every two-way split point, also inside comments and CDATA, gives the same records") {
    val bytes = tricky.getBytes(UTF_8)
    val whole = view(scanForSplit(bytes, 0, bytes.length.toLong))
    assert(whole.size == 3)
    val bad = (0 to bytes.length).filter(cut => view(scanCuts(bytes, Seq(cut))) != whole)
    assert(bad.isEmpty, s"split points that change the records: ${bad.take(20)}")
    // A split that starts inside a comment or a CDATA section (the old scanner misread both).
    val insideComment = tricky.indexOf("<article key=\"c/Ghost\"")
    val insideCdata = tricky.indexOf("<article key=\"cd/Ghost\"")
    assert(insideComment > 0 && insideCdata > 0)
    Seq(insideComment, insideCdata).foreach { at =>
      assert(view(scanForSplit(bytes, at.toLong, bytes.length.toLong)) ==
        whole.filter(_._1 >= at))
    }
  }

  test("three-way splits 1..9 bytes apart and one-byte splits give the same records") {
    val bytes = tricky.getBytes(UTF_8)
    val whole = view(scanForSplit(bytes, 0, bytes.length.toLong))
    val bad =
      for
        a <- 1 until bytes.length
        gap <- 1 to 9
        b = a + gap
        if b < bytes.length
        if view(scanCuts(bytes, Seq(a, b))) != whole
      yield (a, b)
    assert(bad.isEmpty, s"cut pairs that change the records: ${bad.take(20)}")
    assert(view(scanCuts(bytes, 1 until bytes.length)) == whole)
  }

  test(
    "an oversize record is lexed through its real end: record-like text in its tail is ignored"
  ) {
    val big = "<article key=\"big\"><title><![CDATA[" + ("x" * 200) +
      "<article key=\"tail/Ghost\"><title>G</title></article>]]></title></article>\n"
    val okRecord = "<article key=\"ok\"><title>ok</title></article>"
    val text = "<dblp>" + big + okRecord + "</dblp>"
    val bytes = text.getBytes(UTF_8)
    val rs = scan(bytes, 0, bytes.length.toLong, max = 100)
    assert(rs.map(r => (r.element, r.complete, r.bytes.length)) ==
      Vector(("article", false, 100), ("article", true, okRecord.length)))
    assert(keys(rs) == Vector(Some("big"), Some("ok")))
    val whole = view(rs)
    assert((0 to bytes.length).forall(cut => view(scanCuts(bytes, Seq(cut), max = 100)) == whole))
  }
