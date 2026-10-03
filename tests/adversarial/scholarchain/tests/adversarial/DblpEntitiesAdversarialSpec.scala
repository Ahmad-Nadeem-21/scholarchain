package scholarchain.tests.adversarial

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.WorkRecord
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.{JobNames, ReasonCode, SettingKeys}
import scholarchain.hadoop.dblp.{DblpEntities, DblpExtractJob, DblpRecordParser}
import scholarchain.tests.support.{LocalMr, MrFixture}
import scholarchain.tests.support.MrFixture.{req, required}

/** Adversarial entity declarations for the repair-02 DblpEntities rules: character references to
  * `&` and `<` in hex and decimal, references to non-XML characters, parameter entities, and
  * declarations that only look like declarations (inside comments, literals, or a commented-out
  * DOCTYPE).
  */
class DblpEntitiesAdversarialSpec extends AnyFunSuite:
  LocalMr.init()

  test("character references to '&' and '<' are unsafe in decimal, hex, and zero-padded forms") {
    val unsafe = Vector(
      "&#38;",
      "&#038;",
      "&#0000038;",
      "&#x26;",
      "&#x026;",
      "&#x000026;",
      "&#60;",
      "&#060;",
      "&#x3c;",
      "&#x3C;",
      "&#x00003C;",
      "a&#38;amp;b",
      "&#38;#38;"
    )
    unsafe.foreach(v => assert(!DblpEntities.isSafeValue(v), v))
  }

  test("character references to non-XML characters are unsafe") {
    val unsafe = Vector(
      "&#0;",
      "&#x0;",
      "&#1;",
      "&#x1F;",
      "&#xD800;",
      "&#xDFFF;",
      "&#55296;",
      "&#xFFFE;",
      "&#xFFFF;",
      "&#65535;",
      "&#x110000;",
      "&#1114112;",
      "&#9999999;"
    )
    unsafe.foreach(v => assert(!DblpEntities.isSafeValue(v), v))
  }

  test("plain text and references to ordinary characters are safe") {
    val safe = Vector("&#252;", "&#xFC;", "&#xfc;", "&#62;", "&#x3E;", "&#x1F600;", "&#9;", "Ä'x>")
    safe.foreach(v => assert(DblpEntities.isSafeValue(v), v))
  }

  test("raw '&', '<', '%', '\"' and named references are unsafe values") {
    Vector("a & b", "a < b", "%pe;", "&amp;", "&uuml;", "&#;", "&#x;", "&#X26;", "\"")
      .foreach(v => assert(!DblpEntities.isSafeValue(v), v))
  }

  test("parameter entity declarations are never taken as general entities") {
    val subset = "<!ENTITY % pe \"Evil\">\n<!ENTITY %pe2 \"Evil\">\n<!ENTITY ok \"fine\">"
    assert(DblpEntities.parseDeclarations(subset) == Vector("ok" -> "fine"))
  }

  test("a general-entity declaration inside a parameter entity's literal is not a declaration") {
    // XML: `pe` is declared but never referenced, so `uuml` is declared only by the second line.
    val subset = "<!ENTITY % pe '<!ENTITY uuml \"EVIL\">'>\n<!ENTITY uuml \"&#252;\">"
    assert(DblpEntities.parseDeclarations(subset) == Vector("uuml" -> "&#252;"))
  }

  test("a commented-out entity declaration does not override the real one") {
    val subset = "<!-- old: <!ENTITY uuml \"EVIL\"> -->\n<!ENTITY uuml \"&#252;\">"
    assert(DblpEntities.parseDeclarations(subset) == Vector("uuml" -> "&#252;"))
  }

  test("an entity whose value references '&' cannot inject an entity reference into a record") {
    val subset = DblpEntities.subset(
      DblpEntities.parseDeclarations(
        "<!ENTITY a \"&#38;b;\"><!ENTITY b \"X\"><!ENTITY c \"&#x26;b;\">"
      )
    )
    assert(subset == "<!ENTITY b \"X\">")
    val p = new DblpRecordParser(subset)
    assert(p.parse("<article key=\"k\"><title>&a;</title></article>").isLeft)
    assert(p.parse("<article key=\"k\"><title>&c;</title></article>").isLeft)
    assert(p.parse("<article key=\"k\"><title>&b;</title></article>").map(_.titles) ==
      Right(Vector("X")))
  }

  // ------------------------------------------------------------------ through the real job

  private def runJob(tag: String, text: String) =
    val root = MrFixture.tempDir(tag)
    val xml = MrFixture.writeBytes(root.resolve(s"$tag.xml"), text.getBytes(UTF_8))
    val conf = MrFixture.conf(root, tag, MrFixture.settings())
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), xml.toUri.toString)
    val r = DblpExtractJob.run(conf)
    (r, MrFixture.jobDir(root, tag, JobNames.DblpExtract))

  private def names(dir: Path): Vector[String] =
    MrFixture.lines(dir, "works")
      .map(l => WireCodec.decode[WorkRecord](l).fold(es => fail(es.mkString("; ")), identity))
      .flatMap(_.authors.map(_.rawName))

  private val record =
    "<dblp>\n<article key=\"j/x/E\"><author>J&uuml;rgen M&uuml;ller</author>" +
      "<title>T.</title></article>\n</dblp>\n"

  test("a DOCTYPE inside a leading comment does not supply the file's entities") {
    val text = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
      "<!-- previous header: <!DOCTYPE dblp [ <!ENTITY uuml \"EVIL\"> ]> -->\n" +
      "<!DOCTYPE dblp [\n<!ENTITY uuml \"&#252;\">\n]>\n" + record
    val (r, dir) = runJob("ent-comment-doctype", text)
    assert(required(r) == req(1, 1, 0))
    assert(names(dir) == Vector("Jürgen Müller"))
  }

  test("']>' inside a quoted entity value does not end the internal subset") {
    val text = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
      "<!DOCTYPE dblp [\n<!ENTITY note \"see [1]> below\">\n<!ENTITY uuml \"&#252;\">\n]>\n" + record
    val (r, dir) = runJob("ent-quoted-close", text)
    assert(required(r) == req(1, 1, 0))
    assert(names(dir) == Vector("Jürgen Müller"))
  }

  test("a commented-out declaration in the internal subset does not override the real entity") {
    val text = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
      "<!DOCTYPE dblp [\n<!-- <!ENTITY uuml \"EVIL\"> -->\n<!ENTITY uuml \"&#252;\">\n]>\n" + record
    val (r, dir) = runJob("ent-comment-decl", text)
    assert(required(r) == req(1, 1, 0))
    assert(names(dir) == Vector("Jürgen Müller"))
  }

  test("a record using an entity whose value decodes to '<' is rejected, not expanded") {
    val text = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
      "<!DOCTYPE dblp [\n<!ENTITY lt2 \"&#x3C;article key='inj'>\">\n<!ENTITY nul \"&#0;\">\n]>\n" +
      "<dblp>\n<article key=\"j/x/Lt\"><author>A &lt2; B</author><title>T.</title></article>\n" +
      "<article key=\"j/x/Nul\"><author>A &nul; B</author><title>T.</title></article>\n</dblp>\n"
    val (r, dir) = runJob("ent-lt", text)
    assert(required(r) == req(2, 0, 2, schema = 2))
    assert(MrFixture.rejects(dir).map(x => (x.sourceRecordId, x.reasonCode)).sortBy(_._1) == Vector(
      (Some("j/x/Lt"), ReasonCode.MALFORMED_SYNTAX),
      (Some("j/x/Nul"), ReasonCode.MALFORMED_SYNTAX)
    ))
  }
