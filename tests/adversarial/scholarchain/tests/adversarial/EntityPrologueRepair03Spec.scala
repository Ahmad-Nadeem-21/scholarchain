package scholarchain.tests.adversarial

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.WorkRecord
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.{JobNames, JobResult, ReasonCode, SettingKeys}
import scholarchain.hadoop.dblp.{DblpExtractJob, DblpRecordScanner, RawDblpRecord}
import scholarchain.tests.support.{LocalMr, MrFixture}
import scholarchain.tests.support.MrFixture.{req, required}

/** Phase 4 repair-03, D10: the DOCTYPE and its internal subset are found by a prologue/DTD lexer
  * (DblpEntities). Each fixture is one concrete hostile prologue, run through the real dblp-extract
  * job (whole file and tiny splits) and through the record scanner at every split point; the
  * expected accepted names and rejects are stated exactly.
  */
class EntityPrologueRepair03Spec extends AnyFunSuite:
  LocalMr.init()

  private val xmlDecl = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
  private val elements = MrFixture.elements.split(",").toSet

  // ------------------------------------------------------------------ helpers

  /** What DblpRecordReader returns for one split: its records, then its unterminated markup. */
  private def split(bytes: Array[Byte], start: Int, end: Int): Vector[RawDblpRecord] =
    val s = DblpRecordScanner.forSplit(
      new ByteArrayInputStream(bytes),
      start.toLong,
      end.toLong,
      elements,
      1 << 20
    )
    Iterator.continually(s.next()).takeWhile(_.isDefined).flatten.toVector ++ s.unterminatedMarkup

  private def sig(rs: Vector[RawDblpRecord]) =
    rs.map(r => (r.offset, r.element, new String(r.bytes, UTF_8), r.complete))

  /** Split points (two-way) whose records differ from the whole-file records. */
  private def badSplitPoints(bytes: Array[Byte]): Vector[Int] =
    val whole = sig(split(bytes, 0, bytes.length))
    (1 until bytes.length).toVector.filter(c =>
      sig(split(bytes, 0, c) ++ split(bytes, c, bytes.length)) != whole
    )

  private var runs = 0

  private def runJob(
      tag: String,
      text: String,
      extra: Map[String, String] = Map.empty,
      dtd: Option[String] = None
  ): (JobResult, Path) =
    runs += 1
    val root = MrFixture.tempDir(s"$tag-$runs")
    val xml = MrFixture.writeBytes(root.resolve("in/e.xml"), text.getBytes(UTF_8))
    val conf = MrFixture.conf(root, tag, MrFixture.settings() ++ extra)
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), xml.toUri.toString)
    dtd.foreach { d =>
      val f = MrFixture.write(root.resolve("dtd/dblp.dtd"), d)
      conf.set(SettingKeys.DblpDtdPath, f.toUri.toString)
    }
    (DblpExtractJob.run(conf), MrFixture.jobDir(root, tag, JobNames.DblpExtract))

  private def works(dir: Path): Vector[WorkRecord] =
    MrFixture.lines(dir, "works")
      .map(l => WireCodec.decode[WorkRecord](l).fold(es => fail(es.mkString("; ")), identity))
      .sortBy(_.sourceRecordId)

  /** (sourceRecordId, first author's raw name, title) of the accepted works. */
  private def accepted(dir: Path): Vector[(String, String, String)] =
    works(dir).map(w => (w.sourceRecordId, w.authors.headOption.fold("")(_.rawName), w.title))

  private def rejected(dir: Path): Vector[(Option[String], ReasonCode)] =
    MrFixture.rejects(dir).map(x => (x.sourceRecordId, x.reasonCode)).sortBy(_._1.toString)

  private def logical(dir: Path): Vector[Vector[String]] =
    Vector("works", "mentions", "venues", "rejects", "flags").map(s =>
      MrFixture.lines(dir, s).sorted
    )

  /** Runs `text` whole and with 5-byte splits; checks every split point of the scanner; returns the
    * whole-file result after asserting the split run is identical.
    */
  private def runEverySplit(tag: String, text: String, dtd: Option[String] = None) =
    val bytes = text.getBytes(UTF_8)
    val bad = badSplitPoints(bytes)
    assert(bad.isEmpty, s"$tag: split points that change the records: ${bad.take(20)}")
    val (r, dir) = runJob(tag, text, dtd = dtd)
    val (rs, dirS) =
      runJob(tag, text, Map("mapreduce.input.fileinputformat.split.maxsize" -> "5"), dtd)
    assert(
      required(rs) == required(r),
      s"$tag: counters differ between whole file and 5-byte splits"
    )
    assert(
      logical(dirS) == logical(dir),
      s"$tag: outputs differ between whole file and 5-byte splits"
    )
    (r, dir)

  private def rec(key: String, author: String, title: String = "T.") =
    s"<article key=\"$key\"><author>$author</author><title>$title</title></article>\n"

  // ------------------------------------------------------------------ fixtures

  // Test names stay short enough for `{` to fit on the same line: a `{` that scalafmt moves to the
  // next line is not an argument of `test(...)`, and the test is silently never registered.
  test("DOCTYPE after leading PIs and a comment that holds a fake DOCTYPE") {
    val text = xmlDecl +
      "<?xml-stylesheet type=\"text/xsl\" href=\"a.xsl?x=1>2\" ?>\n" +
      "<!-- old -- header: <!DOCTYPE dblp [ <!ENTITY uuml \"EVIL1\"> ]> -->\n" +
      "<?pi <!DOCTYPE dblp [ <!ENTITY uuml \"EVIL2\"> ]> ?>\n" +
      "<!DOCTYPE dblp [\n<!ENTITY uuml \"&#252;\">\n]>\n<dblp>\n" +
      rec("j/x/E", "J&uuml;rgen M&uuml;ller") + "</dblp>\n"
    val (r, dir) = runEverySplit("d10-leading-pi", text)
    assert(required(r) == req(1, 1, 0))
    assert(accepted(dir) == Vector(("j/x/E", "Jürgen Müller", "T.")))
  }

  test("a single-quoted entity value holding '\"' and ']>' does not end the subset") {
    val text = xmlDecl +
      "<!DOCTYPE dblp [\n<!ENTITY q 'say \"hi\" ]> now'>\n<!ENTITY ouml '&#246;'>\n" +
      "<!ENTITY uuml \"&#252;\">\n]>\n<dblp>\n" +
      rec("j/x/E", "J&uuml;rgen M&ouml;ller") + rec("j/x/Q", "A B", "&q;") + "</dblp>\n"
    val (r, dir) = runEverySplit("d10-single-quote", text)
    // E is accepted with both entities. Q uses the value holding '"': it is either expanded to
    // exactly that text or rejected as MALFORMED_SYNTAX; it is never expanded to anything else.
    assert(r.counters("INPUT_RECORDS") == 2L)
    val acc = accepted(dir)
    assert(acc.contains(("j/x/E", "Jürgen Möller", "T.")), acc)
    val q = acc.find(_._1 == "j/x/Q")
    q match
      case Some(x) => assert(x._3 == "say \"hi\" ]> now")
      case None => assert(rejected(dir) == Vector((Some("j/x/Q"), ReasonCode.MALFORMED_SYNTAX)))
  }

  test("a parameter-entity reference in the subset is never expanded into a general entity") {
    val text = xmlDecl +
      "<!DOCTYPE dblp [\n<!ENTITY % pe \"<!ENTITY evil 'EVIL'>\">\n%pe;\n" +
      "<!ENTITY uuml \"&#252;\">\n]>\n<dblp>\n" +
      rec("j/x/E", "J&uuml;rgen") + rec("j/x/V", "A &evil; B") + "</dblp>\n"
    val (r, dir) = runEverySplit("d10-pe-ref", text)
    assert(required(r) == req(2, 1, 1, schema = 1))
    assert(accepted(dir) == Vector(("j/x/E", "Jürgen", "T.")))
    assert(rejected(dir) == Vector((Some("j/x/V"), ReasonCode.MALFORMED_SYNTAX)))
  }

  test("duplicate declarations: an external or unsafe first declaration blocks a later safe one") {
    val text = xmlDecl +
      "<!DOCTYPE dblp [\n" +
      "<!ENTITY uuml SYSTEM \"file:///etc/hosts\">\n<!ENTITY uuml \"&#252;\">\n" +
      "<!ENTITY ouml \"&#38;uuml;\">\n<!ENTITY ouml \"&#246;\">\n" +
      "<!ENTITY auml PUBLIC \"-//X//EN\" \"a.ent\">\n<!ENTITY auml '&#228;'>\n" +
      "<!ENTITY eacute \"&#233;\">\n<!ENTITY eacute \"EVIL\">\n]>\n<dblp>\n" +
      rec("j/x/U", "J&uuml;rgen") + rec("j/x/O", "J&ouml;rg") + rec("j/x/A", "M&auml;x") +
      rec("j/x/Ok", "Ren&eacute;") + "</dblp>\n"
    val (r, dir) = runEverySplit("d10-dup-decl", text)
    assert(required(r) == req(4, 1, 3, schema = 3))
    assert(accepted(dir) == Vector(("j/x/Ok", "René", "T.")))
    assert(rejected(dir) == Vector(
      (Some("j/x/A"), ReasonCode.MALFORMED_SYNTAX),
      (Some("j/x/O"), ReasonCode.MALFORMED_SYNTAX),
      (Some("j/x/U"), ReasonCode.MALFORMED_SYNTAX)
    ))
  }

  test("a parameter entity named like a general entity does not block the general entity") {
    val text = xmlDecl +
      "<!DOCTYPE dblp [\n<!ENTITY % uuml \"EVIL\">\n<!ENTITY uuml \"&#252;\">\n]>\n<dblp>\n" +
      rec("j/x/E", "J&uuml;rgen") + "</dblp>\n"
    val (r, dir) = runEverySplit("d10-pe-same-name", text)
    assert(required(r) == req(1, 1, 0))
    assert(accepted(dir) == Vector(("j/x/E", "Jürgen", "T.")))
  }

  test("an unsafe first declaration in the internal subset beats a safe one in the DTD file") {
    val text = xmlDecl +
      "<!DOCTYPE dblp SYSTEM \"dblp.dtd\" [\n<!ENTITY uuml SYSTEM \"x.ent\">\n]>\n<dblp>\n" +
      rec("j/x/U", "J&uuml;rgen") + rec("j/x/O", "J&ouml;rg") + "</dblp>\n"
    val dtd = "<!ENTITY uuml \"&#252;\">\n<!ENTITY ouml \"&#246;\">\n"
    val (r, dir) = runEverySplit("d10-dtd-precedence", text, Some(dtd))
    assert(required(r) == req(2, 1, 1, schema = 1))
    assert(accepted(dir) == Vector(("j/x/O", "Jörg", "T.")))
    assert(rejected(dir) == Vector((Some("j/x/U"), ReasonCode.MALFORMED_SYNTAX)))
  }

  test("a conditional section in the internal subset declares nothing and hides no record") {
    val text = xmlDecl +
      "<!DOCTYPE dblp [\n<![IGNORE[ <!ENTITY uuml \"EVIL\"> ]]>\n" +
      "<![INCLUDE[ <!ENTITY ouml \"&#246;\"> ]]>\n<!ENTITY uuml \"&#252;\">\n]>\n<dblp>\n" +
      rec("j/x/E", "J&uuml;rgen") + rec("j/x/O", "J&ouml;rg") + "</dblp>\n"
    val (r, dir) = runEverySplit("d10-conditional", text)
    assert(required(r) == req(2, 1, 1, schema = 1))
    assert(accepted(dir) == Vector(("j/x/E", "Jürgen", "T.")))
    assert(rejected(dir) == Vector((Some("j/x/O"), ReasonCode.MALFORMED_SYNTAX)))
  }

  test("an IGNORE section in the DTD file does not declare its entities") {
    val text = xmlDecl + "<!DOCTYPE dblp SYSTEM \"dblp.dtd\">\n<dblp>\n" +
      rec("j/x/E", "J&uuml;rgen") + "</dblp>\n"
    val dtd = "<![IGNORE[ <!ENTITY uuml \"EVIL\"> ]]>\n<!ENTITY uuml \"&#252;\">\n"
    val (r, dir) = runEverySplit("d10-dtd-ignore", text, Some(dtd))
    assert(required(r) == req(1, 1, 0))
    assert(accepted(dir) == Vector(("j/x/E", "Jürgen", "T.")))
  }

  test("a DOCTYPE after the root element declares nothing; records using it are rejected") {
    val text = xmlDecl + "<dblp>\n<!DOCTYPE dblp [ <!ENTITY uuml \"EVIL\"> ]>\n" +
      rec("j/x/E", "J&uuml;rgen") + rec("j/x/P", "Plain Name") + "</dblp>\n"
    val (r, dir) = runEverySplit("d10-root-first", text)
    assert(required(r) == req(2, 1, 1, schema = 1))
    assert(accepted(dir) == Vector(("j/x/P", "Plain Name", "T.")))
    assert(rejected(dir) == Vector((Some("j/x/E"), ReasonCode.MALFORMED_SYNTAX)))
  }

  // ------------------------------------------------------------------ the prologue bound

  private val boundedPrologue = xmlDecl + "<!DOCTYPE dblp [\n<!ENTITY uuml \"&#252;\">\n]>"
  private val boundedBody = "\n<dblp>\n" + rec("j/x/E", "J&uuml;rgen") + "</dblp>\n"
  private val prologueBytes = boundedPrologue.getBytes(UTF_8).length

  private def withPrologueBound(bound: Int) =
    Map(SettingKeys.DblpMaxPrologueBytes -> bound.toString)

  test("a prologue that ends exactly at dblp.max-prologue-bytes is read; entities apply") {
    val (r, dir) =
      runJob("d10-bound-at", boundedPrologue + boundedBody, withPrologueBound(prologueBytes))
    assert(required(r) == req(1, 1, 0))
    assert(accepted(dir) == Vector(("j/x/E", "Jürgen", "T.")))
  }

  test("a prologue one byte over dblp.max-prologue-bytes fails the job and writes no success") {
    val root = MrFixture.tempDir("d10-bound-over")
    val xml = MrFixture.write(root.resolve("in/e.xml"), boundedPrologue + boundedBody)
    val conf = MrFixture.conf(
      root,
      "d10-bound-over",
      MrFixture.settings() ++ withPrologueBound(prologueBytes - 1)
    )
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), xml.toUri.toString)
    val outcome = scala.util.Try(DblpExtractJob.run(conf))
    assert(outcome.isFailure, s"job succeeded: ${outcome.map(required)}")
    val dir = MrFixture.jobDir(root, "d10-bound-over", JobNames.DblpExtract)
    assert(!Files.exists(dir.resolve("_SUCCESS")))
    assert(MrFixture.lines(dir, "works").isEmpty)
  }

  test("a file exactly dblp.max-prologue-bytes long that ends inside its prologue is rejected") {
    // README: the job fails only when the bound ends inside the prologue AND the file goes on; if
    // the file itself ends there, no entity is declared and the unterminated construct is
    // rejected with UNTERMINATED_MARKUP. A file of exactly the bound's length does not go on.
    val text = xmlDecl + "<!-- truncated header that never closes"
    val len = text.getBytes(UTF_8).length
    val outcome = scala.util.Try(runJob("d10-bound-eof", text, withPrologueBound(len)))
    assert(outcome.isSuccess, s"job failed for a file of exactly the bound ($len bytes): $outcome")
    outcome.foreach { (r, dir) =>
      assert(required(r) == req(1, 0, 1, schema = 1))
      assert(MrFixture.rejects(dir).map(x => (x.reasonCode, x.inputOffset)) ==
        Vector((ReasonCode.UNTERMINATED_MARKUP, Some(xmlDecl.length.toLong))))
    }
  }

  test("a file one byte under the prologue bound that ends in its prologue is rejected") {
    val text = xmlDecl + "<!-- truncated header that never closes"
    val len = text.getBytes(UTF_8).length
    val (r, dir) = runJob("d10-bound-eof-short", text, withPrologueBound(len + 1))
    assert(required(r) == req(1, 0, 1, schema = 1))
    assert(MrFixture.rejects(dir).map(x => (x.reasonCode, x.inputOffset)) ==
      Vector((ReasonCode.UNTERMINATED_MARKUP, Some(xmlDecl.length.toLong))))
  }
