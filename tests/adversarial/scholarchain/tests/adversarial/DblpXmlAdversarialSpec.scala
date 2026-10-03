package scholarchain.tests.adversarial

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.SourceType
import scholarchain.hadoop.common.{Normalized, Problem, ReasonCode}
import scholarchain.hadoop.dblp.{
  DblpEntities,
  DblpNormalizer,
  DblpRecordParser,
  DblpRecordScanner,
  RawDblpRecord
}
import scholarchain.tests.support.MrFixture

/** Adversarial DBLP XML at the reader level: scanner record boundaries, the StAX record parser, the
  * entity subset, and the normalizer. Each test feeds one concrete hostile input.
  */
class DblpXmlAdversarialSpec extends AnyFunSuite:
  private val elements = MrFixture.elements.split(",").toSet
  private val selected = MrFixture.selected.split(",").toSet
  private val ctx = MrFixture.ctx(SourceType.Dblp)

  private def scan(bytes: Array[Byte], start: Long, end: Long, max: Int): Vector[RawDblpRecord] =
    val in = new ByteArrayInputStream(bytes, start.toInt, bytes.length - start.toInt)
    val s = DblpRecordScanner(in, start, end, elements, max)
    Iterator.continually(s.next()).takeWhile(_.isDefined).flatten.toVector

  private def whole(doc: String, max: Int = 1 << 20): Vector[RawDblpRecord] =
    scan(doc.getBytes(UTF_8), 0L, Long.MaxValue, max)

  /** Records of every split of `bytes` at the given cut points (cuts sorted, within the file). */
  private def splitScan(bytes: Array[Byte], cuts: Seq[Int], max: Int): Vector[RawDblpRecord] =
    val bounds = (0 +: cuts.sorted :+ bytes.length).distinct
    bounds.sliding(2).toVector.flatMap {
      case Seq(a, b) => scan(bytes, a.toLong, b.toLong, max)
      case _ => Vector.empty
    }

  private def sig(rs: Vector[RawDblpRecord]) =
    rs.map(r => (r.offset, r.element, new String(r.bytes, UTF_8), r.complete))

  /** Scanner, then parser, then normalizer: accepted works and problems, as the mapper does it. */
  private def pipeline(doc: String, subset: String = ""): Vector[Either[Problem, Normalized]] =
    val parser = new DblpRecordParser(subset)
    whole(doc).map { r =>
      val raw = new String(r.bytes, UTF_8)
      parser.parse(raw) match
        case Left(err) => Left(Problem(ReasonCode.MALFORMED_SYNTAX, err, None))
        case Right(rec) => DblpNormalizer.normalize(rec, raw, ctx, selected)
    }

  private def acceptedKeys(rs: Vector[Either[Problem, Normalized]]): Vector[String] =
    rs.collect { case Right(n) => n.work.sourceRecordId }

  private def wrap(body: String): String =
    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n" + body + "\n</dblp>\n"

  // ------------------------------------------------------------------ comments and CDATA

  test("a complete record inside an XML comment must not become an accepted work") {
    val doc = wrap(
      """<!-- removed: <article key="journals/x/Ghost"><author>Ghost Author</author><title>Phantom.</title></article> -->
        |<article key="journals/x/Real"><author>Real Author</author><title>Real.</title><year>2020</year></article>""".stripMargin
    )
    val out = pipeline(doc)
    // Only the real record may be accepted; text inside a comment is not data.
    assert(acceptedKeys(out) == Vector("journals/x/Real"))
  }

  test("record-like text inside CDATA in a title must not cut the enclosing record") {
    val doc = wrap(
      """<article key="journals/x/Cdata"><author>Cee Data</author><title><![CDATA[On <article key="y"> tags]]></title><year>2021</year></article>
        |<article key="journals/x/After"><author>A B</author><title>After.</title></article>""".stripMargin
    )
    val out = pipeline(doc)
    assert(acceptedKeys(out) == Vector("journals/x/Cdata", "journals/x/After"))
    val title = out.collect {
      case Right(n) if n.work.sourceRecordId == "journals/x/Cdata" =>
        n.work.title
    }
    assert(title == Vector("On <article key=\"y\"> tags"))
  }

  // ------------------------------------------------------------------ nesting and termination

  test("inline markup nested inside a title is kept as text, whitespace collapsed") {
    val doc = wrap(
      """<article key="journals/x/Nest"><author>N E</author><title>H<sub>2</sub>O and <i>very</i>
        |   <b>bold</b> claims.</title></article>""".stripMargin
    )
    val out = pipeline(doc)
    val titles = out.collect { case Right(n) => n.work.title }
    assert(titles == Vector("H2O and very bold claims."))
  }

  test("an unterminated child element rejects only its record; the next record is accepted") {
    val doc = wrap(
      """<article key="journals/x/Broken"><author>A B</author><title>Never closed.</article>
        |<article key="journals/x/Fine"><author>A B</author><title>Fine.</title></article>""".stripMargin
    )
    val out = pipeline(doc)
    assert(out.size == 2)
    assert(out.head.left.toOption.map(_.reason).contains(ReasonCode.MALFORMED_SYNTAX))
    assert(acceptedKeys(out) == Vector("journals/x/Fine"))
  }

  test("an end tag with whitespace before '>' (valid XML) closes the record, also as last record") {
    val doc = wrap(
      """<article key="journals/x/Mid"><author>A B</author><title>Mid.</title></article >
        |<article key="journals/x/Last"><author>A B</author><title>Last.</title></article >""".stripMargin
    )
    val out = pipeline(doc)
    assert(acceptedKeys(out) == Vector("journals/x/Mid", "journals/x/Last"))
  }

  test("a self-closing record is one complete record and is rejected for its missing title") {
    val doc = wrap(
      """<article key="journals/x/Empty"/>
        |<article key="journals/x/Next"><author>A B</author><title>Next.</title></article>""".stripMargin
    )
    val recs = whole(doc)
    assert(recs.map(r => (r.element, r.complete)) == Vector("article" -> true, "article" -> true))
    val out = pipeline(doc)
    assert(out.head.left.toOption.map(_.reason).contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(acceptedKeys(out) == Vector("journals/x/Next"))
  }

  // ------------------------------------------------------------------ split boundaries

  /** CRLF line ends, multi-byte UTF-8 (2, 3 and 4 bytes), a record element name used as a prefix of
    * a child name (`book` / `booktitle`), an attribute holding `>`, and records back to back.
    */
  private val awkward: String =
    ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n<dblp>\r\n" +
      "<inproceedings key=\"conf/x/A\" note=\"a>b\"><author>Zoë Ångström</author>" +
      "<title>Ünïcödé 名字 😀 title.</title><booktitle>BOOK</booktitle></inproceedings>" +
      "<article key=\"journals/x/B\"><author>Ж Б</author><title>B.</title></article>\r\n" +
      "<book key=\"books/x/C\"><author>C D</author><title>C\r\nspans lines.</title></book>\r\n" +
      "<www key=\"homepages/x/D\"><author>D E</author><title>Home Page</title></www>\r\n" +
      "</dblp>\r\n")

  test("every two-way split point of an awkward file yields exactly the whole-file records") {
    val bytes = awkward.getBytes(UTF_8)
    val expected = sig(scan(bytes, 0L, Long.MaxValue, 1 << 20))
    assert(expected.size == 4)
    val bad =
      (1 until bytes.length).filter(cut => sig(splitScan(bytes, Seq(cut), 1 << 20)) != expected)
    assert(bad.isEmpty, s"split points that change the records: ${bad.take(20)}")
  }

  test("every three-way split with cuts 1..9 bytes apart yields exactly the whole-file records") {
    val bytes = awkward.getBytes(UTF_8)
    val expected = sig(scan(bytes, 0L, Long.MaxValue, 1 << 20))
    val bad =
      for
        a <- 1 until bytes.length
        gap <- 1 to 9
        b = a + gap
        if b < bytes.length
        if sig(splitScan(bytes, Seq(a, b), 1 << 20)) != expected
      yield (a, b)
    assert(bad.isEmpty, s"cut pairs that change the records: ${bad.take(20)}")
  }

  test("one-byte splits everywhere still read each record exactly once") {
    val bytes = awkward.getBytes(UTF_8)
    val expected = sig(scan(bytes, 0L, Long.MaxValue, 1 << 20))
    assert(sig(splitScan(bytes, 1 until bytes.length, 1 << 20)) == expected)
  }

  // ------------------------------------------------------------------ entities

  test("declared entities from the file's internal subset decode; undeclared ones reject") {
    val prologue =
      """<?xml version="1.0" encoding="UTF-8"?>
        |<!DOCTYPE dblp [
        |<!ENTITY eacute "&#233;">
        |<!ENTITY auml "&#xE4;">
        |]>
        |<dblp>""".stripMargin
    val subset = DblpEntities.internalSubset(
      new ByteArrayInputStream(prologue.getBytes(UTF_8)),
      65536
    ).toOption.get
    val decls = DblpEntities.parseDeclarations(subset)
    assert(decls == Vector("eacute" -> "&#233;", "auml" -> "&#xE4;"))
    val doc = prologue + "\n" +
      """<article key="journals/x/Ent"><author>Ren&eacute; M&auml;rz</author><title>T.</title></article>
        |<article key="journals/x/Undecl"><author>A &nbsp; B</author><title>T.</title></article>
        |</dblp>""".stripMargin
    val out = pipeline(doc, DblpEntities.subset(decls))
    val names = out.collect { case Right(n) => n.work.authors.map(_.rawName) }
    assert(names == Vector(Vector("René März")))
    assert(out(1).left.toOption.map(_.reason).contains(ReasonCode.MALFORMED_SYNTAX))
  }

  test("an external SYSTEM entity is never declared, so its use rejects the record") {
    val subsetText =
      """<!ENTITY xxe SYSTEM "file:///etc/passwd">
        |<!ENTITY ok "fine">""".stripMargin
    val decls = DblpEntities.parseDeclarations(subsetText)
    assert(decls == Vector("ok" -> "fine"))
    val doc =
      wrap("""<article key="journals/x/Xxe"><author>A B</author><title>&xxe;</title></article>""")
    val out = pipeline(doc, DblpEntities.subset(decls))
    assert(out.map(_.left.toOption.map(_.reason)) == Vector(Some(ReasonCode.MALFORMED_SYNTAX)))
  }

  test(
    "an entity value that encodes '&' as a character reference must not create nested expansion"
  ) {
    // The documented rule: values with entity references are ignored, so expansion cannot nest.
    // `&#38;a;` is an entity reference spelled with a character reference; after declaration it
    // is the text `&a;`, which an XML parser expands again.
    val subsetText =
      """<!ENTITY a "x">
        |<!ENTITY b "&#38;a;&#38;a;">""".stripMargin
    val decls = DblpEntities.parseDeclarations(subsetText)
    val doc =
      wrap("""<article key="journals/x/Nested"><author>A B</author><title>&b;</title></article>""")
    val titles = pipeline(doc, DblpEntities.subset(decls)).collect { case Right(n) => n.work.title }
    assert(!titles.contains("xx"), s"entity b expanded through entity a: $titles")
  }

  test("an exponential entity bomb is bounded: the record is rejected, not expanded") {
    val levels = (1 to 9).map(i => s"""<!ENTITY l$i "${("&#38;l" + (i - 1) + ";") * 10}">""")
    val subsetText = ("<!ENTITY l0 \"lol\">" +: levels).mkString("\n")
    val decls = DblpEntities.parseDeclarations(subsetText)
    val doc =
      wrap("""<article key="journals/x/Bomb"><author>A B</author><title>&l9;</title></article>""")
    val started = System.nanoTime()
    val out = pipeline(doc, DblpEntities.subset(decls))
    val seconds = (System.nanoTime() - started) / 1e9
    assert(seconds < 30.0, s"took $seconds s")
    assert(out.collect { case Right(n) => n.work.title.length }.forall(_ < 1000000))
    assert(out.map(_.left.toOption.map(_.reason)) == Vector(Some(ReasonCode.MALFORMED_SYNTAX)))
  }

  // ------------------------------------------------------------------ size bounds

  test("a record of exactly max-record-bytes is complete; one byte more is cut at the bound") {
    val head = """<article key="journals/x/Size"><author>A B</author><title>"""
    val tail = """</title></article>"""
    val max = 400
    val exact = head + "t" * (max - head.length - tail.length) + tail
    assert(exact.getBytes(UTF_8).length == max)
    val r1 = scan(wrap(exact).getBytes(UTF_8), 0L, Long.MaxValue, max)
    assert(r1.map(r => (r.bytes.length, r.complete)) == Vector((max, true)))
    val over = head + "t" * (max - head.length - tail.length + 1) + tail
    val r2 = scan(wrap(over + "\n" + exact).getBytes(UTF_8), 0L, Long.MaxValue, max)
    assert(r2.map(r => (r.bytes.length, r.complete)) == Vector((max, false), (max, true)))
  }

  test("a very large record (2 MiB title) is cut at the bound and the following record survives") {
    val big = """<article key="journals/x/Huge"><author>A B</author><title>""" +
      "x" * (2 << 20) + "</title></article>"
    val next = """<article key="journals/x/Small"><author>A B</author><title>S.</title></article>"""
    val recs = whole(wrap(big + "\n" + next), max = 65536)
    assert(recs.map(r => (r.bytes.length, r.complete)) == Vector(
      (65536, false),
      (next.length, true)
    ))
  }

  // ------------------------------------------------------------------ missing and odd fields

  private def rejectReason(body: String): Option[ReasonCode] =
    pipeline(wrap(body)).headOption.flatMap(_.left.toOption.map(_.reason))

  test("DBLP missing and malformed fields map to the documented reason codes, never defaults") {
    assert(rejectReason("""<article><author>A B</author><title>T.</title></article>""")
      .contains(ReasonCode.MISSING_KEY))
    assert(rejectReason("""<article key=""><author>A B</author><title>T.</title></article>""")
      .contains(ReasonCode.MISSING_KEY))
    assert(rejectReason("""<article key="   "><author>A B</author><title>T.</title></article>""")
      .contains(ReasonCode.MISSING_KEY))
    assert(rejectReason("""<article key="a b/c"><author>A B</author><title>T.</title></article>""")
      .contains(ReasonCode.MALFORMED_KEY))
    assert(rejectReason("""<article key="j/x/NoTitle"><author>A B</author></article>""")
      .contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(rejectReason(
      """<article key="j/x/EmptyTitle"><author>A B</author><title>  </title></article>"""
    )
      .contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(rejectReason(
      """<article key="j/x/TwoTitles"><title>One.</title><title>Two.</title></article>"""
    )
      .contains(ReasonCode.MALFORMED_FIELD))
    assert(
      rejectReason("""<article key="j/x/BadYear"><title>T.</title><year>20x0</year></article>""")
        .contains(ReasonCode.MALFORMED_FIELD)
    )
    assert(rejectReason(
      """<article key="j/x/TwoYears"><title>T.</title><year>2020</year><year>2021</year></article>"""
    )
      .contains(ReasonCode.MALFORMED_FIELD))
    assert(rejectReason(
      """<article key="j/x/BlankAuthor"><author> </author><title>T.</title></article>"""
    )
      .contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(rejectReason(
      """<article key="j/x/PunctAuthor"><author>...</author><title>T.</title></article>"""
    )
      .contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(rejectReason(
      """<article key="j/x/MarkOnly"><author>&#769;</author><title>T.</title></article>"""
    )
      .contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(rejectReason(
      """<www key="homepages/x/P"><author>A B</author><title>Home Page</title></www>"""
    )
      .contains(ReasonCode.UNSUPPORTED_RECORD_TYPE))
    assert(rejectReason("""<data key="data/x/D"><author>A B</author><title>D.</title></data>""")
      .contains(ReasonCode.UNSUPPORTED_RECORD_TYPE))
  }

  test("a DBLP record with no year and no authors is accepted with None and zero mentions") {
    val out = pipeline(wrap(
      """<proceedings key="conf/x/2020"><editor>E D</editor><title>Proc.</title></proceedings>"""
    ))
    val ws = out.collect { case Right(n) => n.work }
    assert(ws.map(w => (w.year, w.authors.size, w.recordType)) == Vector((
      None,
      0,
      Some("proceedings")
    )))
  }
