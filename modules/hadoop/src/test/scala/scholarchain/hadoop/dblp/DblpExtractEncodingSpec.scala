package scholarchain.hadoop.dblp

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.file.{Files, Path}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.{SourceType, WorkRecord}
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.*
import scholarchain.hadoop.testkit.{LocalHadoop, PipelineFixture}

/** Phase 4 repair-02: the real dblp-extract job on LocalJobRunner over hand-made files (D3, D4, D5,
  * D7 at job level).
  */
class DblpExtractEncodingSpec extends AnyFunSuite:
  LocalHadoop.init()

  private def run(tag: String, bytes: Array[Byte], extra: Map[String, String] = Map.empty)
      : (JobResult, Path) =
    val root = PipelineFixture.tempDir(tag)
    val file = root.resolve("in").resolve(s"$tag.xml")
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

  private def works(dir: Path): Vector[WorkRecord] =
    PipelineFixture.lines(dir, "works")
      .map(l => WireCodec.decode[WorkRecord](l).fold(es => fail(es.mkString("; ")), identity))

  private def rejects(dir: Path): Vector[RejectRecord] =
    PipelineFixture.lines(dir, "rejects").map(RejectRecord.decode)

  /** Works without run-specific provenance (each run here has its own run ID). */
  private def logical(dir: Path) =
    works(dir).map(w => (w.workId, w.title, w.year, w.authors.map(_.rawName))).sortBy(_._1)

  private val decl = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"

  test("invalid UTF-8 rejects its record with INVALID_ENCODING; no U+FFFD anywhere") {
    val bytes = (decl + "<dblp>\n<article key=\"j/x/Bad\"><author>M").getBytes(UTF_8) ++
      Array(0xfc.toByte) ++
      ("ller</author><title>Encoding.</title></article>\n" +
        "<article key=\"j/x/Ok\"><author>A B</author><title>Ok.</title></article>\n</dblp>\n")
        .getBytes(UTF_8)
    val (r, dir) = run("enc-bad-utf8", bytes)
    assert(r.counters("INPUT_RECORDS") == 2)
    assert(r.counters("ACCEPTED_RECORDS") == 1)
    assert(r.counters("REJECTED_RECORDS") == 1)
    assert(r.counters("SCHEMA_FAILURE_RECORDS") == 1)
    assert(works(dir).map(_.sourceRecordId) == Vector("j/x/Ok"))
    val rej = rejects(dir)
    assert(rej.map(x => (x.reasonCode, x.sourceRecordId)) ==
      Vector((ReasonCode.INVALID_ENCODING, Some("j/x/Bad"))))
    assert(rej.head.raw.contains("M\\xFCller"))
    val all = PipelineFixture.files(dir).values.map(b => new String(b, UTF_8))
    assert(!all.exists(_.contains("�")))
  }

  test("a file declared ISO-8859-1 is decoded as declared, also with tiny splits") {
    val text = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>\n<dblp>\n" +
      "<article key=\"j/x/Latin\"><author>Jürgen Müller</author><title>Größe.</title></article>\n" +
      "<article key=\"j/x/Latin2\"><author>Zoë Ångström</author><title>Æsir.</title></article>\n" +
      "</dblp>\n"
    val bytes = text.getBytes(ISO_8859_1)
    val (r, dir) = run("enc-latin1", bytes)
    assert(r.counters("ACCEPTED_RECORDS") == 2 && r.counters("REJECTED_RECORDS") == 0)
    assert(works(dir).flatMap(_.authors.map(_.rawName)) == Vector("Jürgen Müller", "Zoë Ångström"))
    assert(works(dir).map(_.title) == Vector("Größe.", "Æsir."))
    val (_, split) =
      run("enc-latin1-split", bytes, Map("mapreduce.input.fileinputformat.split.maxsize" -> "23"))
    assert(logical(split) == logical(dir))
  }

  test("an unsupported declared encoding rejects every record with UNSUPPORTED_ENCODING") {
    val text = "<?xml version=\"1.0\" encoding=\"windows-1252\"?>\n<dblp>\n" +
      "<article key=\"j/x/W1\"><author>A B</author><title>T.</title></article>\n" +
      "<article key=\"j/x/W2\"><author>C D</author><title>U.</title></article>\n</dblp>\n"
    val (r, dir) = run("enc-cp1252", text.getBytes(ISO_8859_1))
    assert(r.counters("INPUT_RECORDS") == 2 && r.counters("ACCEPTED_RECORDS") == 0)
    assert(rejects(dir).map(x => (x.reasonCode, x.sourceRecordId)) == Vector(
      (ReasonCode.UNSUPPORTED_ENCODING, Some("j/x/W1")),
      (ReasonCode.UNSUPPORTED_ENCODING, Some("j/x/W2"))
    ))
  }

  test("comments, CDATA, and spaced end tags give the same works for whole-file and tiny splits") {
    val text = decl + "<dblp>\n" +
      "<!-- removed: <article key=\"j/x/Ghost\"><author>G H</author><title>G.</title></article> -->\n" +
      "<article key=\"j/x/Cdata\"><author>Cee Data</author>" +
      "<title><![CDATA[On <article key=\"y\"> tags]]></title><year>2021</year></article >\n" +
      "<article key=\"j/x/Last\"><author>A B</author><title>Last.</title></article >\n</dblp>\n"
    val bytes = text.getBytes(UTF_8)
    val (r, dir) = run("enc-markup", bytes)
    assert(r.counters("INPUT_RECORDS") == 2 && r.counters("ACCEPTED_RECORDS") == 2)
    assert(works(dir).map(w => (w.sourceRecordId, w.title)) == Vector(
      ("j/x/Cdata", "On <article key=\"y\"> tags"),
      ("j/x/Last", "Last.")
    ))
    val (rs, split) =
      run("enc-markup-split", bytes, Map("mapreduce.input.fileinputformat.split.maxsize" -> "17"))
    assert(rs.counters("INPUT_RECORDS") == 2)
    assert(logical(split) == logical(dir))
  }
