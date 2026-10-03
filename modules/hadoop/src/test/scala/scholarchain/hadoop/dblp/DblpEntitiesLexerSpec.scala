package scholarchain.hadoop.dblp

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.{SourceType, WorkRecord}
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.*
import scholarchain.hadoop.testkit.{LocalHadoop, PipelineFixture}

/** Phase 4 repair-03 (D10): entity declarations are found by a lexer that honours comments, PIs,
  * quoted literals, and parameter-entity literals, never by text search.
  */
class DblpEntitiesLexerSpec extends AnyFunSuite:
  LocalHadoop.init()

  private def subsetOf(prologue: String, wholeFile: Boolean = true) =
    DblpEntities.internalSubset(prologue.getBytes(UTF_8), UTF_8, wholeFile)

  private def declsOf(prologue: String) =
    subsetOf(prologue).map(DblpEntities.parseDeclarations)

  private val xmlDecl = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
  private val real = "<!DOCTYPE dblp [\n<!ENTITY uuml \"&#252;\">\n]>\n<dblp>"

  test("a DOCTYPE inside a leading comment or PI is not the document's DOCTYPE") {
    val evil = "<!DOCTYPE dblp [ <!ENTITY uuml \"EVIL\"> ]>"
    assert(declsOf(xmlDecl + s"<!-- $evil -->\n" + real) == Right(Vector("uuml" -> "&#252;")))
    assert(declsOf(xmlDecl + s"<?note $evil ?>\n" + real) == Right(Vector("uuml" -> "&#252;")))
    // A DOCTYPE after the root element is not a document type declaration.
    assert(declsOf(xmlDecl + "<dblp>\n" + evil) == Right(Vector.empty))
  }

  test("']>' inside a quoted literal does not end the internal subset") {
    val prologue = xmlDecl + "<!DOCTYPE dblp [\n<!ENTITY note \"see [1]> below\">\n" +
      "<!ATTLIST article x CDATA ']>'>\n<!ENTITY uuml \"&#252;\">\n]>\n<dblp>"
    assert(declsOf(prologue) ==
      Right(Vector("note" -> "see [1]> below", "uuml" -> "&#252;")))
  }

  test("declarations inside comments, PIs, and parameter-entity literals are not declarations") {
    val subset = "<!-- <!ENTITY uuml \"EVIL1\"> -->\n<?pi <!ENTITY uuml \"EVIL2\"> ?>\n" +
      "<!ENTITY % pe '<!ENTITY uuml \"EVIL3\">'>\n<!ENTITY uuml \"&#252;\">"
    assert(DblpEntities.parseDeclarations(subset) == Vector("uuml" -> "&#252;"))
    assert(declsOf(xmlDecl + "<!DOCTYPE dblp [\n" + subset + "\n]>\n<dblp>") ==
      Right(Vector("uuml" -> "&#252;")))
  }

  test("the first real declaration wins, even when it is not accepted") {
    // XML binds a name to its first declaration; a later safe one must not replace it.
    val decls = DblpEntities.parseDeclarations(
      "<!ENTITY a SYSTEM \"x.ent\">\n<!ENTITY a \"later\">\n" +
        "<!ENTITY b \"&#38;c;\">\n<!ENTITY b \"later\">\n" +
        "<!ENTITY c 'single'>\n<!ENTITY c \"later\">"
    )
    assert(decls == Vector("c" -> "single"))
  }

  // D15 (repair-04): the body brace must stay on the `test(` line, or the test never registers.
  test("prologue bound: undecidable head fails; unterminated whole file declares nothing") {
    val longComment = xmlDecl + "<!-- " + ("x" * 100) + " -->\n" + real
    val head = longComment.getBytes(UTF_8).take(60)
    // The head ends inside the leading comment and the file goes on: cannot decide.
    assert(DblpEntities.internalSubset(head, UTF_8, wholeFile = false).isLeft)
    // The whole file ends inside the comment: no DOCTYPE, the record reader rejects the comment.
    assert(DblpEntities.internalSubset(head, UTF_8, wholeFile = true) == Right(""))
    // A subset closed by ']' and something other than '>' is malformed.
    assert(subsetOf(xmlDecl + "<!DOCTYPE dblp [ <!ENTITY a \"x\"> ] x>").isLeft)
    // No internal subset, or no DOCTYPE at all.
    assert(subsetOf(xmlDecl + "<!DOCTYPE dblp SYSTEM \"dblp[1].dtd\">\n<dblp>") == Right(""))
    assert(subsetOf(xmlDecl + "<dblp>") == Right(""))
  }

  test("through dblp-extract: a commented-out DOCTYPE does not supply the entities, any split") {
    val text = xmlDecl +
      "<!-- old: <!DOCTYPE dblp [ <!ENTITY uuml \"EVIL\"> ]> -->\n" +
      "<!DOCTYPE dblp [\n<!-- <!ENTITY uuml \"EVIL2\"> -->\n<!ENTITY note \"a ]> b\">\n" +
      "<!ENTITY uuml \"&#252;\">\n]>\n<dblp>\n" +
      "<article key=\"j/x/E\"><author>J&uuml;rgen M&uuml;ller</author><title>T.</title></article>\n" +
      "</dblp>\n"
    def names(extra: Map[String, String]) =
      val (r, dir) = run(text.getBytes(UTF_8), extra)
      assert(r.counters("ACCEPTED_RECORDS") == 1 && r.counters("REJECTED_RECORDS") == 0)
      PipelineFixture.lines(dir, "works")
        .map(l => WireCodec.decode[WorkRecord](l).fold(es => fail(es.mkString("; ")), identity))
        .flatMap(_.authors.map(_.rawName))
    assert(names(Map.empty) == Vector("Jürgen Müller"))
    assert(names(Map("mapreduce.input.fileinputformat.split.maxsize" -> "13")) ==
      Vector("Jürgen Müller"))
  }

  // ------------------------------------------------------------------ D14 (repair-04)

  private def stream(bytes: Array[Byte]) = new java.io.ByteArrayInputStream(bytes)

  test("readHead: a file of exactly the bound is whole; one byte more is not") {
    val bytes = "abcdefgh".getBytes(UTF_8)
    val at = DblpEntities.readHead(stream(bytes), 8)
    assert(at.wholeFile && at.bytes.toVector == bytes.toVector)
    val under = DblpEntities.readHead(stream(bytes), 9)
    assert(under.wholeFile && under.bytes.toVector == bytes.toVector)
    val over = DblpEntities.readHead(stream(bytes), 7)
    assert(!over.wholeFile && over.bytes.toVector == bytes.take(7).toVector)
    assert(DblpEntities.readHead(stream(bytes), Int.MaxValue).wholeFile)
  }

  private val truncated = xmlDecl + "<!-- truncated header that never closes"

  test("internalSubset(stream): a file of exactly the bound that ends in its prologue") {
    val bytes = truncated.getBytes(UTF_8)
    assert(DblpEntities.internalSubset(stream(bytes), bytes.length) == Right(""))
    assert(DblpEntities.internalSubset(stream(bytes), bytes.length + 1) == Right(""))
    assert(DblpEntities.internalSubset(stream(bytes), bytes.length - 1).isLeft)
  }

  test("through dblp-extract: a file of exactly the prologue bound is rejected, not failed") {
    val bytes = truncated.getBytes(UTF_8)
    def bound(n: Int) = Map(SettingKeys.DblpMaxPrologueBytes -> n.toString)
    Vector(bytes.length, bytes.length + 1).foreach { n =>
      val (r, dir) = run(bytes, bound(n))
      assert(
        Counters.Required.map(c => c.toString -> r.counters(c.toString)).toMap == Map(
          "INPUT_RECORDS" -> 1L,
          "ACCEPTED_RECORDS" -> 0L,
          "REJECTED_RECORDS" -> 1L,
          "DUPLICATE_RECORDS" -> 0L,
          "CONFLICT_RECORDS" -> 0L,
          "OVERSIZE_BLOCKS" -> 0L,
          "OVERSIZE_AUTHOR_TEAMS" -> 0L,
          "EMITTED_PAIRS" -> 0L,
          "MISSING_KEY_RECORDS" -> 0L,
          "SCHEMA_FAILURE_RECORDS" -> 1L
        ),
        s"bound $n"
      )
      val rej = PipelineFixture.lines(dir, "rejects").map(RejectRecord.decode)
      assert(
        rej.map(x => (x.reasonCode, x.inputOffset)) ==
          Vector((ReasonCode.UNTERMINATED_MARKUP, Some(xmlDecl.length.toLong))),
        s"bound $n"
      )
    }
    // One byte short of the file: the head ends inside the prologue and the file goes on.
    assert(scala.util.Try(run(bytes, bound(bytes.length - 1))).isFailure)
  }

  private var runs = 0

  private def run(bytes: Array[Byte], extra: Map[String, String]): (JobResult, Path) =
    runs += 1
    val root = PipelineFixture.tempDir(s"entities-lexer-$runs")
    val file = root.resolve("in").resolve("e.xml")
    Files.createDirectories(file.getParent)
    Files.write(file, bytes)
    val s = PipelineFixture.settings() ++ extra
    val conf = LocalHadoop.conf()
    s.foreach((k, v) => conf.set(k, v))
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), file.toUri.toString)
    val runId = PipelineFixture.runId(Vector(SourceType.Dblp -> file), s)
    conf.set(SettingKeys.RunIdKey, runId)
    conf.set(SettingKeys.OutputRoot, root.resolve("out").toUri.toString)
    val r = DblpExtractJob.run(conf)
    (r, root.resolve("out").resolve(JobSupport.runSegment(runId)).resolve(JobNames.DblpExtract))
