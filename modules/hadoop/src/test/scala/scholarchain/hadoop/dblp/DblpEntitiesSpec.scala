package scholarchain.hadoop.dblp

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}

import org.scalatest.funsuite.AnyFunSuite

/** Phase 4 repair-02 (D6): entity values cannot nest or inject markup through character references.
  */
class DblpEntitiesSpec extends AnyFunSuite:
  test("character references that decode to '&' or '<' make an entity value unsafe") {
    val decls = DblpEntities.parseDeclarations(
      """<!ENTITY a "x">
        |<!ENTITY b "&#38;a;&#38;a;">
        |<!ENTITY c "&#x26;a;">
        |<!ENTITY d "&#60;i>markup&#x3C;/i>">
        |<!ENTITY nul "&#0;">
        |<!ENTITY ok "&#252;&#xE4; plain">""".stripMargin
    )
    assert(decls == Vector("a" -> "x", "ok" -> "&#252;&#xE4; plain"))
    assert(!DblpEntities.isSafeValue("&#38;a;"))
    assert(!DblpEntities.isSafeValue("&#0038;a;"))
    assert(!DblpEntities.isSafeValue("&#x003c;b>"))
    assert(DblpEntities.isSafeValue("&#233;t&#xE9;"))
  }

  test("an entity spelled with '&#38;' is not declared, so using it rejects the record") {
    val decls = DblpEntities.parseDeclarations(
      """<!ENTITY a "x">
        |<!ENTITY b "&#38;a;&#38;a;">""".stripMargin
    )
    val parser = DblpRecordParser(DblpEntities.subset(decls))
    assert(parser.parse("<article key=\"k\"><title>&a;</title></article>").map(_.titles) ==
      Right(Vector("x")))
    assert(parser.parse("<article key=\"k\"><title>&b;</title></article>").isLeft)
  }

  test("the internal subset is found at byte level and decoded with the file's encoding") {
    val prologue = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>\n<!DOCTYPE dblp [\n" +
      "<!-- Größe -->\n<!ENTITY ok \"ü\">\n]>\n<dblp>"
    val latin = prologue.getBytes(ISO_8859_1)
    val subset = DblpEntities.internalSubset(latin, ISO_8859_1)
    assert(subset.map(DblpEntities.parseDeclarations) == Right(Vector("ok" -> "ü")))
    // The same bytes read as UTF-8 are invalid (0xF6, 0xFC): an error, never U+FFFD.
    assert(DblpEntities.internalSubset(latin, UTF_8).isLeft)
    // A multi-byte character cut at the end of the head (after the subset) does not matter.
    val utf8 = (prologue.replace("ISO-8859-1", "UTF-8") + "<article><title>é").getBytes(UTF_8)
    assert(DblpEntities.internalSubset(utf8.dropRight(1), UTF_8).isRight)
  }
