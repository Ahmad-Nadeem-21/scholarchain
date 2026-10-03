package scholarchain.tests.adversarial

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.util.zip.GZIPOutputStream

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.ContentHash
import scholarchain.core.json.WireCodec
import scholarchain.core.model.WorkRecord
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.{JobNames, JobResult, ReasonCode, RejectRecord, SettingKeys}
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.tests.support.{LocalMr, MrFixture}
import scholarchain.tests.support.MrFixture.{req, required}

/** Phase 4 repair-03, D11 (human decision "reject and count"): unterminated top-level markup is one
  * UNTERMINATED_MARKUP reject, owned by the split that holds its `<`, with `raw` capped at
  * `dblp.max-record-bytes`; everything before it is processed, every other file is processed. Every
  * test runs the real dblp-extract job and states exact counters, offsets, and raw text.
  */
class UnterminatedMarkupRepair03Spec extends AnyFunSuite:
  LocalMr.init()

  private val xmlDecl = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
  private val open = xmlDecl + "<dblp>\n"

  private def rec(key: String, title: String = "T.") =
    s"<article key=\"$key\"><author>A B</author><title>$title</title></article>\n"

  private val Split = "mapreduce.input.fileinputformat.split.maxsize"

  private var runs = 0

  /** Runs dblp-extract over `files` (relative name to bytes) below `<tmp>/in`, input = that dir. */
  private def runFiles(
      tag: String,
      files: Seq[(String, Array[Byte])],
      extra: Map[String, String] = Map.empty,
      maxRecordBytes: Int = 65536
  ): (JobResult, Path) =
    runs += 1
    val root = MrFixture.tempDir(s"$tag-$runs")
    files.foreach((name, b) => MrFixture.writeBytes(root.resolve("in").resolve(name), b))
    val conf =
      MrFixture.conf(root, tag, MrFixture.settings(maxRecordBytes = maxRecordBytes) ++ extra)
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), root.resolve("in").toUri.toString)
    (DblpExtractJob.run(conf), MrFixture.jobDir(root, tag, JobNames.DblpExtract))

  private def run1(tag: String, text: String, extra: Map[String, String] = Map.empty) =
    runFiles(tag, Seq("u.xml" -> text.getBytes(UTF_8)), extra)

  private def keys(dir: Path): Vector[String] =
    MrFixture.lines(dir, "works")
      .map(l => WireCodec.decode[WorkRecord](l).fold(es => fail(es.mkString("; ")), identity))
      .map(_.sourceRecordId).sorted

  private def markupRejects(dir: Path): Vector[RejectRecord] =
    MrFixture.rejects(dir).filter(_.reasonCode == ReasonCode.UNTERMINATED_MARKUP)

  private def logical(dir: Path) =
    Vector("works", "mentions", "venues", "rejects", "flags").map(s =>
      MrFixture.lines(dir, s).sorted
    )

  /** Records R1..Rn of about 60 bytes each. */
  private def records(prefix: String, n: Int): String =
    (1 to n).map(i => rec(s"j/$prefix/R$i")).mkString

  /** Asserts one file with unterminated markup at `markupAt` gives exactly `kept` works and one
    * reject, whole and with `splitBytes`-byte splits, and that the markup's split index is
    * `expectedSplit` of `splitCount` (so the test really covers the first, a middle, or the last
    * split).
    */
  private def checkPlacement(
      tag: String,
      text: String,
      opener: String,
      kept: Vector[String],
      splitBytes: Int,
      where: String
  ): Unit =
    val markupAt = text.indexOf(opener)
    assert(markupAt >= 0)
    val size = text.getBytes(UTF_8).length
    val splitIndex = markupAt / splitBytes
    val lastIndex = (size - 1) / splitBytes
    where match
      case "first" => assert(splitIndex == 0, s"markup at $markupAt is not in the first split")
      case "last" =>
        // FileInputFormat merges a tail shorter than 10% of the split size into the last split.
        assert(splitIndex >= lastIndex - 1 && splitIndex > 0, s"markup at $markupAt, size $size")
      case _ => assert(splitIndex > 0 && splitIndex < lastIndex - 1, s"markup at $markupAt")
    val (r, dir) = run1(tag, text)
    val (rs, dirS) = run1(tag, text, Map(Split -> splitBytes.toString))
    Vector((r, dir), (rs, dirS)).foreach { (res, d) =>
      assert(required(res) == req(kept.size + 1L, kept.size.toLong, 1, schema = 1), where)
      assert(res.counters.getOrElse("UNSUPPORTED_RECORDS", 0L) == 0L)
      assert(keys(d) == kept.sorted, where)
      val m = MrFixture.rejects(d)
      assert(m.map(x => (x.reasonCode, x.inputFile, x.inputOffset, x.sourceRecordId)) ==
        Vector((ReasonCode.UNTERMINATED_MARKUP, Some("in/u.xml"), Some(markupAt.toLong), None)))
      assert(m.head.raw == text.substring(markupAt))
      assert(m.head.rawContentHash == ContentHash.of(m.head.raw))
    }
    assert(logical(dirS) == logical(dir), where)

  test("unterminated comment at EOF whose '<' is in the first split swallows the whole file") {
    val text = open + "<!-- open\n" + records("f", 6) + "</dblp>\n"
    checkPlacement("d11-first", text, "<!-- open", Vector.empty, 64, "first")
  }

  test("unterminated CDATA whose '<' is in a middle split keeps the records before it") {
    val text = open + records("m", 3) + "<![CDATA[ open\n" + records("x", 4) + "</dblp>\n"
    checkPlacement(
      "d11-middle",
      text,
      "<![CDATA[",
      Vector("j/m/R1", "j/m/R2", "j/m/R3"),
      64,
      "middle"
    )
  }

  test("unterminated PI immediately after the last record, in the last split, at EOF") {
    val text = open + records("l", 5).stripSuffix("\n") + "<?pi never closed"
    checkPlacement(
      "d11-last",
      text,
      "<?pi",
      Vector("j/l/R1", "j/l/R2", "j/l/R3", "j/l/R4", "j/l/R5"),
      64,
      "last"
    )
  }

  test("unterminated comment immediately after a record's end tag (no whitespace)") {
    val text = open + "<article key=\"j/a/K\"><author>A B</author><title>K</title></article>" +
      "<!--" + rec("j/a/Lost") + "</dblp>\n"
    val (r, dir) = run1("d11-adjacent", text)
    assert(required(r) == req(2, 1, 1, schema = 1))
    assert(keys(dir) == Vector("j/a/K"))
    val m = markupRejects(dir)
    assert(m.map(_.inputOffset) == Vector(Some(text.indexOf("<!--").toLong)))
    assert(m.head.raw == "<!--" + rec("j/a/Lost") + "</dblp>\n")
    assert(m.head.message.contains("a comment"))
  }

  test("an unterminated DOCTYPE in a small file is one reject of 'a declaration'") {
    val text = xmlDecl + "<!DOCTYPE dblp [\n<!ENTITY uuml \"&#252;\">\n<dblp>\n" + rec("j/d/Lost")
    val (r, dir) = run1("d11-doctype", text)
    assert(required(r) == req(1, 0, 1, schema = 1))
    assert(keys(dir).isEmpty)
    val m = markupRejects(dir)
    assert(m.map(_.inputOffset) == Vector(Some(xmlDecl.length.toLong)))
    assert(m.head.raw == text.substring(xmlDecl.length))
    assert(m.head.message.contains("a declaration"))
  }

  test("several files in one job: each file's markup is rejected once, the clean file is whole") {
    val a = open + rec("j/fa/R1") + "<!-- a never closes\n" + rec("j/fa/Lost") + "</dblp>\n"
    val b = open + rec("j/fb/R1") + rec("j/fb/R2") + "</dblp>\n"
    val c = open + "<?pi c never closes\n" + rec("j/fc/Lost") + "</dblp>\n"
    val files = Seq(
      "a.xml" -> a.getBytes(UTF_8),
      "b.xml" -> b.getBytes(UTF_8),
      "sub/c.xml" -> c.getBytes(UTF_8)
    )
    val (r, dir) = runFiles("d11-multi", files)
    val (rs, dirS) = runFiles("d11-multi", files, Map(Split -> "16"))
    Vector((r, dir), (rs, dirS)).foreach { (res, d) =>
      assert(required(res) == req(5, 3, 2, schema = 2))
      assert(keys(d) == Vector("j/fa/R1", "j/fb/R1", "j/fb/R2"))
      assert(markupRejects(d).map(x => (x.inputFile, x.inputOffset)).sortBy(_._1.toString) ==
        Vector(
          (Some("in/a.xml"), Some(a.indexOf("<!--").toLong)),
          (Some("in/sub/c.xml"), Some(c.indexOf("<?pi").toLong))
        ))
      assert(MrFixture.rejects(d).size == 2)
    }
    assert(logical(dirS) == logical(dir))
  }

  test("a gzip file (one unsplittable split) reports its unterminated markup once") {
    val text = open + rec("j/gz/R1") + "<![CDATA[ open\n" + rec("j/gz/Lost") + "</dblp>\n"
    val bos = new ByteArrayOutputStream()
    val gz = new GZIPOutputStream(bos)
    gz.write(text.getBytes(UTF_8))
    gz.close()
    val (r, dir) = runFiles("d11-gzip", Seq("u.xml.gz" -> bos.toByteArray), Map(Split -> "16"))
    assert(required(r) == req(2, 1, 1, schema = 1))
    assert(keys(dir) == Vector("j/gz/R1"))
    assert(markupRejects(dir).map(x => (x.inputFile, x.inputOffset)) ==
      Vector((Some("in/u.xml.gz"), Some(text.indexOf("<![CDATA[").toLong))))
  }

  // ------------------------------------------------------------------ the raw cap

  private val Cap = 96

  /** A file whose unterminated comment runs exactly `markupBytes` bytes to EOF (ASCII). */
  private def capFile(markupBytes: Int): (String, String) =
    val head = open + rec("j/c/K")
    val markup = "<!--" + ("x" * (markupBytes - 4))
    (head + markup, markup)

  test("raw is the whole construct when it is exactly dblp.max-record-bytes long") {
    val (text, markup) = capFile(Cap)
    assert(markup.length == Cap)
    val (r, dir) =
      runFiles("d11-cap-at", Seq("u.xml" -> text.getBytes(UTF_8)), maxRecordBytes = Cap)
    assert(required(r) == req(2, 1, 1, schema = 1))
    val m = markupRejects(dir)
    assert(m.size == 1)
    assert(m.head.raw == markup)
    assert(m.head.raw.length == Cap)
  }

  test("raw is cut at dblp.max-record-bytes when the construct is one byte longer") {
    val (text, markup) = capFile(Cap + 1)
    val (r, dir) =
      runFiles("d11-cap-over", Seq("u.xml" -> text.getBytes(UTF_8)), maxRecordBytes = Cap)
    assert(required(r) == req(2, 1, 1, schema = 1))
    val m = markupRejects(dir)
    assert(m.size == 1)
    assert(m.head.raw == markup.take(Cap))
    assert(m.head.rawContentHash == ContentHash.of(markup.take(Cap)))
  }

  test("a two-byte character cut by the raw cap is shown as \\xHH, never as U+FFFD") {
    val head = open + rec("j/c/K")
    // Cap - 1 ASCII bytes, then 'ü' (C3 BC): the cap falls between its two bytes.
    val markup = "<!--" + ("y" * (Cap - 5)) + "ü tail"
    val (r, dir) =
      runFiles(
        "d11-cap-utf8",
        Seq("u.xml" -> (head + markup).getBytes(UTF_8)),
        maxRecordBytes = Cap
      )
    assert(required(r) == req(2, 1, 1, schema = 1))
    val m = markupRejects(dir)
    assert(m.size == 1)
    assert(m.head.raw == "<!--" + ("y" * (Cap - 5)) + "\\xC3")
    assert(!m.head.raw.contains('�'))
  }
