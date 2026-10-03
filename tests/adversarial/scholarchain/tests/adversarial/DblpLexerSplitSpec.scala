package scholarchain.tests.adversarial

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.WorkRecord
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.{JobNames, SettingKeys}
import scholarchain.hadoop.dblp.{DblpExtractJob, DblpRecordScanner, RawDblpRecord}
import scholarchain.tests.support.{LocalMr, MrFixture}
import scholarchain.tests.support.MrFixture.{req, required}

/** Adversarial input for the repair-02 byte-level DBLP lexer (DblpRecordScanner), driven the way
  * DblpXmlInputFormat drives it: every split reader is built with `forSplit` from byte 0 of the
  * file. Each test feeds one concrete hostile layout and states the exact records expected.
  */
class DblpLexerSplitSpec extends AnyFunSuite:
  LocalMr.init()

  private val elements = MrFixture.elements.split(",").toSet
  private val Big = 1 << 20

  /** Records of one split [start, end), as the input format reads them. */
  private def split(bytes: Array[Byte], start: Long, end: Long, max: Int): Vector[RawDblpRecord] =
    val s = DblpRecordScanner.forSplit(new ByteArrayInputStream(bytes), start, end, elements, max)
    Iterator.continually(s.next()).takeWhile(_.isDefined).flatten.toVector

  private def whole(bytes: Array[Byte], max: Int = Big) = split(bytes, 0L, bytes.length.toLong, max)

  private def cutAt(bytes: Array[Byte], cuts: Seq[Int], max: Int = Big): Vector[RawDblpRecord] =
    val bounds = (0 +: cuts.filter(c => c > 0 && c < bytes.length).sorted :+ bytes.length).distinct
    bounds.sliding(2).toVector.flatMap {
      case Seq(a, b) => split(bytes, a.toLong, b.toLong, max)
      case _ => Vector.empty
    }

  private def sig(rs: Vector[RawDblpRecord]) =
    rs.map(r => (r.offset, r.element, new String(r.bytes, UTF_8), r.complete))

  /** (element, key attribute, complete) of each record. */
  private def keys(rs: Vector[RawDblpRecord]): Vector[(String, String, Boolean)] =
    val Key = """key="([^"]*)"""".r
    rs.map(r =>
      (
        r.element,
        Key.findFirstMatchIn(new String(r.bytes, UTF_8)).map(_.group(1)).getOrElse(""),
        r.complete
      )
    )

  // One fixture combining every lexical trap of the work order. Record-like text appears inside a
  // DOCTYPE internal subset (in quotes, in a comment, in a PI), a top-level comment with `--`, a
  // top-level CDATA section with a nested-looking opener, a stray `]]>` outside CDATA, a PI, quoted
  // attributes holding `>` and `/>`, a CDATA title holding `</article>`, an end tag with whitespace
  // and a line break before `>`, and a self-closing record.
  private val combined: String =
    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
      "<!DOCTYPE dblp SYSTEM \"dblp[1].dtd\" [\n" +
      "  <!ENTITY uuml \"&#252;\">\n" +
      "  <!ENTITY note \"a > b ' ]> c\">\n" +
      "  <!ATTLIST article note CDATA '\" ]>'>\n" +
      "  <!-- it's [ <article key=\"InSubsetComment\"><title>x</title></article> -->\n" +
      "  <?pi ' ]> <article key=\"InSubsetPi\"> ?>\n" +
      "]>\n" +
      "<dblp>\n" +
      "<!-- a -- b --- <article key=\"InComment\"><title>x</title></article> -->\n" +
      "<![CDATA[ <article key=\"InTopCdata\"> <![CDATA[ nested ]]>\n" +
      " ]]> stray close outside CDATA <article\tkey=\"j/x/A0\"><title>T0</title></article>\n" +
      "<?proc <article key=\"InPi\"></article> ?>\n" +
      "<article key=\"j/x/A1\" mdate=\"a>b\" note='/>' x=\"<article\"><author>A&uuml;</author>" +
      "<title><![CDATA[</article> <article key=\"q\">]]>T1</title></article >\n" +
      "<article key=\"j/x/A2\"><title>T2<!-- </article> --><?x </article> ?></title><year>2020</year></article\n>\n" +
      "<inproceedings key=\"c/x/B1\" mdate='2020-01-01'/>\n" +
      "<www key=\"h/x/W\"><author>W</author></www>\n" +
      "</dblp>\n"

  private val combinedBytes = combined.getBytes(UTF_8)

  private val combinedExpected = Vector(
    ("article", "j/x/A0", true),
    ("article", "j/x/A1", true),
    ("article", "j/x/A2", true),
    ("inproceedings", "c/x/B1", true),
    ("www", "h/x/W", true)
  )

  test("combined lexer fixture: whole-file scan returns exactly the five real records") {
    // `<article x="<article">` is a quoted attribute holding `<`; the scanner ends the start tag
    // there, so record A1 is the canary for `<` inside quotes. It must still be one complete record
    // whose bytes run through `</article >`.
    val rs = whole(combinedBytes)
    assert(keys(rs) == combinedExpected)
    val a1 = new String(rs(1).bytes, UTF_8)
    assert(a1.endsWith("T1</title></article >"), a1)
    val a2 = new String(rs(2).bytes, UTF_8)
    assert(a2.endsWith("</article\n>"), a2)
    assert(new String(rs(3).bytes, UTF_8) == "<inproceedings key=\"c/x/B1\" mdate='2020-01-01'/>")
  }

  test("combined lexer fixture: every two-way split point gives exactly the whole-file records") {
    val expected = sig(whole(combinedBytes))
    val bad =
      (1 until combinedBytes.length).filter(c => sig(cutAt(combinedBytes, Seq(c))) != expected)
    assert(bad.isEmpty, s"split points that change the records: ${bad.take(20)}")
  }

  test("combined lexer fixture: every three-way split with cuts 1..6 bytes apart is exact") {
    val expected = sig(whole(combinedBytes))
    val bad =
      for
        a <- 1 until combinedBytes.length
        d <- 1 to 6
        b = a + d
        if b < combinedBytes.length && sig(cutAt(combinedBytes, Seq(a, b))) != expected
      yield (a, b)
    assert(bad.isEmpty, s"split pairs that change the records: ${bad.take(20)}")
  }

  test("combined lexer fixture: one-byte splits everywhere read each record exactly once") {
    assert(sig(cutAt(combinedBytes, 1 until combinedBytes.length)) == sig(whole(combinedBytes)))
  }

  test("a record start tag cut at every byte by a split belongs to the split holding its '<'") {
    val doc = "<dblp>\n<article key=\"j/x/S\"><title>S</title></article>\n</dblp>\n"
    val bytes = doc.getBytes(UTF_8)
    val lt = doc.indexOf("<article")
    (lt to lt + 9).foreach { c =>
      val left = split(bytes, 0L, c.toLong, Big)
      val right = split(bytes, c.toLong, bytes.length.toLong, Big)
      if c <= lt then
        assert(left.isEmpty && keys(right) == Vector(("article", "j/x/S", true)), s"cut $c")
      else assert(keys(left) == Vector(("article", "j/x/S", true)) && right.isEmpty, s"cut $c")
    }
  }

  // ------------------------------------------------------------------ unterminated markup

  private val unterminated: Vector[(String, String)] = Vector(
    "comment" -> "<!-- never closed <article key=\"j/x/Lost\"><title>L</title></article>\n</dblp>\n",
    "CDATA" -> "<![CDATA[ never closed <article key=\"j/x/Lost\"><title>L</title></article>\n</dblp>\n",
    "PI" -> "<?pi never closed <article key=\"j/x/Lost\"><title>L</title></article>\n</dblp>\n"
  )

  unterminated.foreach { (what, tail) =>
    test(s"an unterminated $what at end of file: every split point agrees with the whole file") {
      val doc = "<dblp>\n<article key=\"j/x/Kept\"><title>K</title></article>\n" + tail
      val bytes = doc.getBytes(UTF_8)
      val expected = sig(whole(bytes))
      assert(keys(whole(bytes)) == Vector(("article", "j/x/Kept", true)))
      val bad = (1 until bytes.length).filter(c => sig(cutAt(bytes, Seq(c))) != expected)
      assert(bad.isEmpty, s"split points that change the records: ${bad.take(20)}")
    }
  }

  test("an unterminated comment inside a record makes that record incomplete at every split") {
    val doc = "<dblp>\n<article key=\"j/x/Open\"><title>T<!-- </article>\n" +
      "<article key=\"j/x/Next\"><title>N</title></article>\n</dblp>\n"
    val bytes = doc.getBytes(UTF_8)
    assert(keys(whole(bytes)) == Vector(("article", "j/x/Open", false)))
    val expected = sig(whole(bytes))
    assert((1 until bytes.length).forall(c => sig(cutAt(bytes, Seq(c))) == expected))
  }

  test("'--' inside a comment and '--->' as its end do not end or extend the comment wrongly") {
    val doc = "<dblp>\n<!-- a -- <article key=\"j/x/G1\"></article> -- b --->\n" +
      "<!--><article key=\"j/x/G2\"></article>-->\n" +
      "<!---><article key=\"j/x/G3\"></article>-->\n" +
      "<article key=\"j/x/Real\"><title>R</title></article>\n</dblp>\n"
    // `<!-->` and `<!--->` do not close the comment they open (XML 1.0, production [15]).
    assert(keys(whole(doc.getBytes(UTF_8))) == Vector(("article", "j/x/Real", true)))
  }

  test("']]>' outside CDATA and nested-looking CDATA openers do not hide or invent records") {
    val doc = "<dblp>\n]]> <![CDATA[ <![CDATA[ <article key=\"j/x/InCdata\"> ]]>" +
      "<article key=\"j/x/AfterCdata\"><title>A ]]&gt; B</title></article>\n</dblp>\n"
    assert(keys(whole(doc.getBytes(UTF_8))) == Vector(("article", "j/x/AfterCdata", true)))
  }

  test("a DOCTYPE internal subset with '>' and ']' in quotes and comments hides its records") {
    val doc = "<?xml version=\"1.0\"?>\n<!DOCTYPE dblp [\n" +
      "<!ENTITY a \"x > ]> <article key='InQuote'>\">\n" +
      "<!-- ]> <article key=\"InComment\"></article> -->\n" +
      "<!ENTITY b '\"]>'>\n" +
      "]>\n<dblp><article key=\"j/x/After\"><title>A</title></article></dblp>\n"
    assert(keys(whole(doc.getBytes(UTF_8))) == Vector(("article", "j/x/After", true)))
  }

  test("an attribute holding '>' and '/>' in single and double quotes stays in its start tag") {
    val doc = "<dblp><article key=\"j/x/Q\" a='x>y' b=\"/>\" c='/'><title>Q</title></article>" +
      "<article key=\"j/x/R\"/></dblp>"
    val rs = whole(doc.getBytes(UTF_8))
    assert(keys(rs) == Vector(("article", "j/x/Q", true), ("article", "j/x/R", true)))
    assert(new String(rs.head.bytes, UTF_8).endsWith("<title>Q</title></article>"))
  }

  // ------------------------------------------------------------------ through the real job

  private def runJob(tag: String, file: Path, root: Path, extra: Map[String, String] = Map.empty) =
    val conf = MrFixture.conf(root, tag, MrFixture.settings() ++ extra)
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), file.toUri.toString)
    val r = DblpExtractJob.run(conf)
    (r, MrFixture.jobDir(root, tag, JobNames.DblpExtract))

  private def works(dir: Path): Vector[WorkRecord] =
    MrFixture.lines(dir, "works")
      .map(l => WireCodec.decode[WorkRecord](l).fold(es => fail(es.mkString("; ")), identity))

  test("combined lexer fixture through dblp-extract: 7-byte splits equal the whole-file output") {
    val root = MrFixture.tempDir("lexer-combined")
    val xml = MrFixture.writeBytes(root.resolve("combined.xml"), combinedBytes)
    val (rWhole, dWhole) = runJob("lexer-combined", xml, root.resolve("whole"))
    val (rSplit, dSplit) = runJob(
      "lexer-combined",
      xml,
      root.resolve("split"),
      Map("mapreduce.input.fileinputformat.split.maxsize" -> "7")
    )
    // A0, A1, A2, B1 are read; A1 has `<` inside a quoted attribute, which is not well-formed XML,
    // so it is rejected (MALFORMED_SYNTAX); the self-closing B1 has no title
    // (MISSING_REQUIRED_FIELD); www is an unsupported type. Accepted: A0, A2.
    assert(required(rWhole) == req(5, 2, 3, schema = 2))
    assert(rWhole.counters("UNSUPPORTED_RECORDS") == 1)
    assert(MrFixture.rejects(dWhole).map(x => (x.sourceRecordId, x.reasonCode.toString)).sorted ==
      Vector(
        (Some("c/x/B1"), "MISSING_REQUIRED_FIELD"),
        (Some("h/x/W"), "UNSUPPORTED_RECORD_TYPE"),
        (Some("j/x/A1"), "MALFORMED_SYNTAX")
      ))
    assert(works(dWhole).map(_.sourceRecordId).sorted == Vector("j/x/A0", "j/x/A2"))
    assert(works(dWhole).find(_.sourceRecordId == "j/x/A2").map(_.title).contains("T2"))
    assert(required(rSplit) == required(rWhole))
    def logical(d: Path) =
      Vector("works", "mentions", "venues", "rejects", "flags").map(s =>
        MrFixture.lines(d, s).sorted
      )
    assert(logical(dSplit) == logical(dWhole))
  }

  test("records swallowed by an unterminated top-level comment are not dropped without a trace") {
    // A truncated or damaged file: the comment opened before j/x/Lost never closes, so the rest of
    // the file is not well-formed. Losing j/x/Lost is acceptable only if it is visible: the job
    // fails, or the loss appears as a reject. A successful run that reports one input record and
    // no reject drops data silently.
    val root = MrFixture.tempDir("lexer-lost")
    val xml = MrFixture.write(
      root.resolve("lost.xml"),
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n" +
        "<article key=\"j/x/Kept\"><title>K</title></article>\n" +
        "<!-- truncated comment\n" +
        "<article key=\"j/x/Lost\"><title>L</title></article>\n</dblp>\n"
    )
    val outcome = scala.util.Try(runJob("lexer-lost", xml, root))
    outcome.foreach { (r, dir) =>
      val visible = MrFixture.rejects(dir).nonEmpty || r.counters("REJECTED_RECORDS") > 0
      assert(
        visible,
        s"job succeeded with counters ${required(r)} and accepted " +
          s"${works(dir).map(_.sourceRecordId)}; the unterminated comment and j/x/Lost left no reject"
      )
    }
  }
