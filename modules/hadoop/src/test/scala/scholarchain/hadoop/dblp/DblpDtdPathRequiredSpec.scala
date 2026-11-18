package scholarchain.hadoop.dblp

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.zip.GZIPOutputStream

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.{SourceType, WorkRecord}
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.*
import scholarchain.hadoop.testkit.{LocalHadoop, PipelineFixture}

/** Phase 15 hadoop-h7 (decision D-08 item 5): a DBLP input whose DOCTYPE has a SYSTEM/PUBLIC
  * identifier and no internal subset needs `dblp.dtd-path`; without it the dblp-extract driver
  * fails before any output exists, with a fixed message that names the setting and never echoes
  * file contents.
  */
class DblpDtdPathRequiredSpec extends AnyFunSuite:
  LocalHadoop.init()

  private val decl = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
  private val records =
    "<dblp>\n" +
      "<article key=\"j/dtd/One\"><author>J&uuml;rgen SECRETNAME</author>" +
      "<title>T one.</title><year>2020</year></article>\n" +
      "<article key=\"j/dtd/Two\"><author>Zo&uuml; B</author><title>T two.</title>" +
      "<year>2021</year></article>\n</dblp>\n"
  private val systemOnly = decl + "<!DOCTYPE dblp SYSTEM \"dblp-2023-06-28.dtd\">\n" + records
  private val publicOnly =
    decl + "<!DOCTYPE dblp PUBLIC \"-//X//DTD dblp//EN\" \"dblp.dtd\">\n" + records
  private val internal =
    decl + "<!DOCTYPE dblp [\n<!ENTITY uuml \"&#252;\">\n]>\n" + records
  private val internalAndSystem =
    decl + "<!DOCTYPE dblp SYSTEM \"dblp.dtd\" [\n<!ENTITY uuml \"&#252;\">\n]>\n" + records
  private val noDoctype = decl + records
  private val dtdText = "<!ELEMENT dblp ANY>\n<!ENTITY uuml \"&#252;\">\n"

  private var runs = 0

  private def gzip(b: Array[Byte]): Array[Byte] =
    val bo = new ByteArrayOutputStream()
    val g = new GZIPOutputStream(bo)
    g.write(b); g.close()
    bo.toByteArray

  /** Runs dblp-extract; returns the result (or the failure), the output root and the run dir. */
  private def run(text: String, name: String, dtd: Option[String], gz: Boolean = false) =
    runs += 1
    val root = PipelineFixture.tempDir(s"dtd-required-$runs")
    val file = root.resolve("in").resolve(name + (if gz then ".xml.gz" else ".xml"))
    Files.createDirectories(file.getParent)
    val raw = text.getBytes(UTF_8)
    Files.write(file, if gz then gzip(raw) else raw)
    val extra = dtd.map { content =>
      val p = root.resolve("dblp.dtd")
      Files.writeString(p, content, UTF_8)
      SettingKeys.DblpDtdPath -> p.toUri.toString
    }.toMap
    val s = PipelineFixture.settings() ++ extra
    val conf = LocalHadoop.conf()
    s.foreach((k, v) => conf.set(k, v))
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), file.toUri.toString)
    val runId = PipelineFixture.runId(Vector(SourceType.Dblp -> file), s)
    conf.set(SettingKeys.RunIdKey, runId)
    val out = root.resolve("out")
    conf.set(SettingKeys.OutputRoot, out.toUri.toString)
    val result = scala.util.Try(DblpExtractJob.run(conf))
    (result, out, out.resolve(JobSupport.runSegment(runId)).resolve(JobNames.DblpExtract))

  private def names(dir: Path): Vector[String] =
    PipelineFixture.lines(dir, "works")
      .map(l => WireCodec.decode[WorkRecord](l).fold(es => fail(es.mkString("; ")), identity))
      .flatMap(_.authors.map(_.rawName))
      .sorted

  private def assertRefused(text: String, name: String, gz: Boolean = false): Unit =
    val (r, out, dir) = run(text, name, None, gz)
    val e = r.failed.getOrElse(fail("the job should have failed")).asInstanceOf[Throwable]
    assert(e.isInstanceOf[IllegalArgumentException], e.toString)
    assert(e.getMessage.contains("scholarchain.hadoop.dblp.dtd-path"))
    assert(e.getMessage.startsWith(DblpExtractJob.MissingDtdMessage))
    // Never the file's contents.
    assert(!e.getMessage.contains("SECRETNAME") && !e.getMessage.contains("uuml"))
    assert(!Files.exists(dir), "no job output directory")
    assert(!Files.exists(out) || PipelineFixture.files(out).isEmpty, "no output files")

  test(
    "SYSTEM-only DOCTYPE and no dtd-path: the job fails before any output, with a fixed message"
  ) {
    assertRefused(systemOnly, "system")
  }

  test("PUBLIC-only DOCTYPE and no dtd-path fails too") {
    assertRefused(publicOnly, "public")
  }

  test("a gzip input with a SYSTEM-only DOCTYPE and no dtd-path fails too") {
    assertRefused(systemOnly, "gz-system", gz = true)
  }

  test("SYSTEM-only DOCTYPE with dtd-path: succeeds, entities come from the DTD") {
    val (r, _, dir) = run(systemOnly, "system-dtd", Some(dtdText))
    val res = r.get
    assert(res.counters("INPUT_RECORDS") == 2 && res.counters("ACCEPTED_RECORDS") == 2)
    assert(res.counters("REJECTED_RECORDS") == 0)
    assert(names(dir) == Vector("Jürgen SECRETNAME", "Zoü B"))
    val (rg, _, dirg) = run(systemOnly, "gz-system-dtd", Some(dtdText), gz = true)
    assert(rg.get.counters("ACCEPTED_RECORDS") == 2)
    assert(names(dirg) == names(dir))
  }

  test("an internal subset and no dtd-path works as before, also next to a SYSTEM identifier") {
    Seq(internal -> "internal", internalAndSystem -> "internal-system").foreach { (t, n) =>
      val (r, _, dir) = run(t, n, None)
      assert(r.get.counters("ACCEPTED_RECORDS") == 2, n)
      assert(names(dir) == Vector("Jürgen SECRETNAME", "Zoü B"), n)
    }
  }

  test("no DOCTYPE and no dtd-path works as before: only predefined entities resolve") {
    val (r, _, dir) = run(noDoctype, "none", None)
    val res = r.get
    // &uuml; is undeclared without any DTD: both records are rejected, not a job failure.
    assert(res.counters("INPUT_RECORDS") == 2)
    assert(res.counters("REJECTED_RECORDS") == 2)
    val ok = decl + "<dblp>\n<article key=\"j/dtd/Ok\"><author>A &amp; B C</author>" +
      "<title>T &#252;.</title></article>\n</dblp>\n"
    val (r2, _, dir2) = run(ok, "none-predefined", None)
    assert(r2.get.counters("ACCEPTED_RECORDS") == 1)
    assert(names(dir2) == Vector("A & B C"))
    assert(dir.toString.nonEmpty)
  }

  test("externalDoctypeWithoutSubset: lexing rules") {
    def ext(s: String) = DblpEntities.externalDoctypeWithoutSubset(s.getBytes(UTF_8))
    assert(ext(systemOnly) && ext(publicOnly))
    assert(!ext(internal) && !ext(internalAndSystem) && !ext(noDoctype))
    // A DOCTYPE inside a comment is not the DOCTYPE; a bracket inside a literal is not a subset.
    assert(!ext(decl + "<!-- <!DOCTYPE dblp SYSTEM \"x.dtd\"> -->\n<dblp/>"))
    assert(ext(decl + "<!DOCTYPE dblp SYSTEM \"a[1].dtd\">\n<dblp/>"))
    // No external identifier; or the name alone; or a keyword only inside a literal.
    assert(!ext(decl + "<!DOCTYPE dblp>\n<dblp/>"))
    assert(!ext(decl + "<!DOCTYPE dblp \"SYSTEM\">\n<dblp/>"))
    // Undecidable (head ends inside the DOCTYPE) is left to the mapper.
    assert(!ext(decl + "<!DOCTYPE dblp SYSTEM \"dblp.dt"))
    // A root element first: no DOCTYPE even if the text later mentions one.
    assert(!ext("<dblp><!-- --></dblp><!DOCTYPE dblp SYSTEM \"x\">"))
  }
