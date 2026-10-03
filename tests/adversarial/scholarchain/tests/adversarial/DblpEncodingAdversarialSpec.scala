package scholarchain.tests.adversarial

import java.nio.charset.StandardCharsets.{ISO_8859_1, US_ASCII, UTF_16BE, UTF_16LE, UTF_8}
import java.nio.file.{Files, Path}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.WorkRecord
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.{JobNames, ReasonCode, SettingKeys}
import scholarchain.hadoop.dblp.{DblpEncoding, DblpExtractJob}
import scholarchain.tests.support.{LocalMr, MrFixture}
import scholarchain.tests.support.MrFixture.{req, required}

/** Adversarial encodings for the repair-02 DBLP reader (DblpEncoding plus the dblp-extract mapper).
  * Counters and reject reason codes are asserted exactly, and U+FFFD must never appear in any
  * output file.
  */
class DblpEncodingAdversarialSpec extends AnyFunSuite:
  LocalMr.init()

  private def b(xs: Int*): Array[Byte] = xs.map(_.toByte).toArray

  private def runJob(tag: String, file: Path, root: Path, extra: Map[String, String] = Map.empty) =
    val conf = MrFixture.conf(root, tag, MrFixture.settings() ++ extra)
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), file.toUri.toString)
    val r = DblpExtractJob.run(conf)
    (r, MrFixture.jobDir(root, tag, JobNames.DblpExtract))

  private def works(dir: Path): Vector[WorkRecord] =
    MrFixture.lines(dir, "works")
      .map(l => WireCodec.decode[WorkRecord](l).fold(es => fail(es.mkString("; ")), identity))

  private def reasons(dir: Path): Vector[(Option[String], ReasonCode)] =
    MrFixture.rejects(dir).map(x => (x.sourceRecordId, x.reasonCode)).sortBy(_._1)

  /** No output file below `dir` contains U+FFFD, raw or as a JSON escape. */
  private def assertNoReplacementChar(dir: Path): Unit =
    val hits = MrFixture.files(dir).collect {
      case (p, bytes) if
            new String(bytes, UTF_8).contains("�") ||
              new String(bytes, UTF_8).toLowerCase.contains("\\ufffd") => p
    }
    assert(hits.isEmpty, s"U+FFFD in output files: $hits")

  private def logical(d: Path) =
    Vector("works", "mentions", "venues", "rejects", "flags").map(s => MrFixture.lines(d, s).sorted)

  // ------------------------------------------------------------------ detection (unit level)

  test("declaration in single quotes, mixed case, and extra whitespace selects ISO-8859-1") {
    val heads = Vector(
      "<?xml version='1.0' encoding='ISO-8859-1'?>",
      "<?xml version=\"1.0\"   encoding  =  \"iso-8859-1\"  ?>",
      "<?xml version='1.0'\n\tencoding\n=\n'Iso-8859-1'?>"
    )
    heads.foreach { h =>
      val e = DblpEncoding.detect((h + "\n<dblp/>").getBytes(US_ASCII))
      assert(e.map(_.charset) == Right(Some(ISO_8859_1)), h)
    }
  }

  test("no declaration means UTF-8; US-ASCII is supported; windows-1252 and EBCDIC are not") {
    assert(DblpEncoding.detect("<dblp/>".getBytes(US_ASCII)).map(_.charset) == Right(Some(UTF_8)))
    assert(DblpEncoding.detect("<?xml version='1.0' encoding='US-ASCII'?><d/>".getBytes(US_ASCII))
      .map(_.charset) == Right(Some(US_ASCII)))
    assert(
      DblpEncoding.detect("<?xml version='1.0' encoding='windows-1252'?><d/>".getBytes(US_ASCII))
        .map(_.charset) == Right(None)
    )
    assert(DblpEncoding.detect("<?xml version='1.0' encoding='IBM037'?><d/>".getBytes(US_ASCII))
      .map(_.charset) == Right(None))
    assert(DblpEncoding.detect("<?xml version='1.0' encoding='no-such-cs'?><d/>".getBytes(US_ASCII))
      .map(_.charset) == Right(None))
  }

  test("a UTF-8 byte-order mark with a different declared encoding is unsupported") {
    val bom = b(0xef, 0xbb, 0xbf)
    val latin = bom ++ "<?xml version='1.0' encoding='ISO-8859-1'?><d/>".getBytes(US_ASCII)
    val ascii = bom ++ "<?xml version='1.0' encoding='US-ASCII'?><d/>".getBytes(US_ASCII)
    val utf8 = bom ++ "<?xml version='1.0' encoding='utf-8'?><d/>".getBytes(US_ASCII)
    assert(DblpEncoding.detect(latin).map(_.charset) == Right(None))
    assert(DblpEncoding.detect(ascii).map(_.charset) == Right(None))
    assert(DblpEncoding.detect(utf8).map(_.charset) == Right(Some(UTF_8)))
  }

  test("UTF-16 and UTF-32 heads (with and without byte-order marks) are refused") {
    val text = "<?xml version=\"1.0\" encoding=\"UTF-16\"?><dblp/>"
    val heads = Vector(
      b(0xfe, 0xff) ++ text.getBytes(UTF_16BE),
      b(0xff, 0xfe) ++ text.getBytes(UTF_16LE),
      text.getBytes(UTF_16BE),
      text.getBytes(UTF_16LE),
      b(0x00, 0x00, 0xfe, 0xff, 0x00, 0x00, 0x00, '<'.toInt),
      b(0xff, 0xfe, 0x00, 0x00, '<'.toInt, 0x00, 0x00, 0x00)
    )
    heads.zipWithIndex.foreach((h, i) => assert(DblpEncoding.detect(h).isLeft, s"head $i"))
  }

  test("strict UTF-8 decoding refuses overlong forms, surrogates, and code points above U+10FFFF") {
    val bad = Vector(
      "overlong /" -> b(0xc0, 0xaf),
      "overlong NUL" -> b(0xc0, 0x80),
      "overlong 3-byte" -> b(0xe0, 0x80, 0xaf),
      "overlong 4-byte" -> b(0xf0, 0x80, 0x80, 0xaf),
      "high surrogate" -> b(0xed, 0xa0, 0x80),
      "low surrogate" -> b(0xed, 0xbf, 0xbf),
      "CESU pair" -> b(0xed, 0xa0, 0xbd, 0xed, 0xb8, 0x80),
      "above U+10FFFF" -> b(0xf4, 0x90, 0x80, 0x80),
      "5-byte form" -> b(0xf8, 0x88, 0x80, 0x80, 0x80),
      "lone continuation" -> b(0x80),
      "truncated 3-byte" -> b(0xe2, 0x82),
      "FE byte" -> b(0xfe),
      "FF byte" -> b(0xff)
    )
    bad.foreach { (name, bytes) =>
      val in = "ab".getBytes(UTF_8) ++ bytes ++ "cd".getBytes(UTF_8)
      val r = DblpEncoding.decodeStrict(in, 0, in.length, UTF_8)
      assert(r.isLeft, s"$name decoded as ${r.map(_.map(_.toInt.toHexString))}")
      assert(r.left.toOption.exists(_.contains("at byte 2")), s"$name: $r")
      val shown = DblpEncoding.decodeForReport(in, 0, in.length, UTF_8)
      assert(!shown.contains("�"), s"$name report: $shown")
      assert(
        shown.startsWith("ab") && shown.endsWith("cd") && shown.contains("\\x"),
        s"$name: $shown"
      )
    }
  }

  // ------------------------------------------------------------------ through the real job

  private val decl = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n"

  /** One record per invalid sequence, plus a valid one and a noncharacter record. */
  private def badUtf8File(): Array[Byte] =
    def rec(key: String, nameBytes: Array[Byte]) =
      s"<article key=\"j/x/$key\"><author>N".getBytes(UTF_8) ++ nameBytes ++
        "x Y</author><title>T.</title></article>\n".getBytes(UTF_8)
    decl.getBytes(UTF_8) ++
      rec("Overlong", b(0xc0, 0xaf)) ++
      rec("Surrogate", b(0xed, 0xa0, 0x80)) ++
      rec("TooHigh", b(0xf4, 0x90, 0x80, 0x80)) ++
      rec("Continuation", b(0x80, 0x80)) ++
      rec("Truncated", b(0xe2, 0x82)) ++
      rec("Ok", "ő".getBytes(UTF_8)) ++
      rec("NonChar", b(0xef, 0xbf, 0xbe)) ++ // U+FFFE: valid UTF-8, not an XML character
      "</dblp>\n".getBytes(UTF_8)

  test("invalid UTF-8 sequences reject exactly their records with INVALID_ENCODING, no U+FFFD") {
    val root = MrFixture.tempDir("enc-bad-utf8")
    val xml = MrFixture.writeBytes(root.resolve("bad.xml"), badUtf8File())
    val (r, dir) = runJob("enc-bad-utf8", xml, root)
    assert(required(r) == req(7, 1, 6, schema = 6))
    assert(reasons(dir) == Vector(
      (Some("j/x/Continuation"), ReasonCode.INVALID_ENCODING),
      (Some("j/x/NonChar"), ReasonCode.MALFORMED_SYNTAX),
      (Some("j/x/Overlong"), ReasonCode.INVALID_ENCODING),
      (Some("j/x/Surrogate"), ReasonCode.INVALID_ENCODING),
      (Some("j/x/TooHigh"), ReasonCode.INVALID_ENCODING),
      (Some("j/x/Truncated"), ReasonCode.INVALID_ENCODING)
    ))
    val raws = MrFixture.rejects(dir).map(x => x.sourceRecordId.get -> x.raw).toMap
    assert(raws("j/x/Overlong").contains("N\\xC0\\xAFx Y"), raws("j/x/Overlong"))
    assert(raws("j/x/Surrogate").contains("\\xED"), raws("j/x/Surrogate"))
    assert(works(dir).flatMap(_.authors.map(_.rawName)) == Vector("Nőx Y"))
    assertNoReplacementChar(dir)
  }

  test("invalid bytes straddling split boundaries: every split size gives the same output") {
    val root = MrFixture.tempDir("enc-bad-utf8-splits")
    val xml = MrFixture.writeBytes(root.resolve("bad.xml"), badUtf8File())
    val (rWhole, dWhole) = runJob("enc-split", xml, root.resolve("whole"))
    Vector(3, 7, 11).foreach { size =>
      val (rS, dS) = runJob(
        "enc-split",
        xml,
        root.resolve(s"split-$size"),
        Map("mapreduce.input.fileinputformat.split.maxsize" -> size.toString)
      )
      assert(required(rS) == required(rWhole), s"split size $size")
      assert(logical(dS) == logical(dWhole), s"split size $size")
      assertNoReplacementChar(dS)
    }
  }

  test("an ISO-8859-1 file with 5-byte splits decodes every record as declared") {
    val root = MrFixture.tempDir("enc-latin1-tiny")
    val text = "<?xml version='1.0' encoding='ISO-8859-1'?>\n<dblp>\n" +
      (1 to 6).map(i =>
        s"<article key=\"j/x/L$i\"><author>Jürgen Müller$i</author><author>Ñúñez Ø$i</author>" +
          s"<title>Größe ½ $i.</title><year>201$i</year></article>"
      ).mkString("\n") + "\n</dblp>\n"
    val xml = MrFixture.writeBytes(root.resolve("latin1.xml"), text.getBytes(ISO_8859_1))
    val (rWhole, dWhole) = runJob("enc-latin1", xml, root.resolve("whole"))
    val (rSplit, dSplit) = runJob(
      "enc-latin1",
      xml,
      root.resolve("split"),
      Map("mapreduce.input.fileinputformat.split.maxsize" -> "5")
    )
    assert(required(rWhole) == req(6, 6, 0))
    assert(required(rSplit) == required(rWhole))
    assert(logical(dSplit) == logical(dWhole))
    val names = works(dWhole).sortBy(_.sourceRecordId).flatMap(_.authors.map(_.rawName))
    assert(names == (1 to 6).flatMap(i => Vector(s"Jürgen Müller$i", s"Ñúñez Ø$i")))
    assert(works(dWhole).map(_.title).toSet == (1 to 6).map(i => s"Größe ½ $i.").toSet)
    assertNoReplacementChar(dWhole)
  }

  test("a US-ASCII file with a byte above 0x7F rejects that record with INVALID_ENCODING") {
    val root = MrFixture.tempDir("enc-ascii")
    val bytes = "<?xml version='1.0' encoding='US-ASCII'?>\n<dblp>\n".getBytes(US_ASCII) ++
      "<article key=\"j/x/Hi\"><author>Ren".getBytes(US_ASCII) ++ b(0xe9) ++
      "</author><title>T.</title></article>\n".getBytes(US_ASCII) ++
      "<article key=\"j/x/Lo\"><author>Rene</author><title>T.</title></article>\n</dblp>\n"
        .getBytes(US_ASCII)
    val xml = MrFixture.writeBytes(root.resolve("ascii.xml"), bytes)
    val (r, dir) = runJob("enc-ascii", xml, root)
    assert(required(r) == req(2, 1, 1, schema = 1))
    assert(reasons(dir) == Vector((Some("j/x/Hi"), ReasonCode.INVALID_ENCODING)))
    assertNoReplacementChar(dir)
  }

  test("a UTF-8 BOM with an ISO-8859-1 declaration rejects every record as UNSUPPORTED_ENCODING") {
    val root = MrFixture.tempDir("enc-bom-mismatch")
    val bytes = b(0xef, 0xbb, 0xbf) ++
      ("<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>\n<dblp>\n" +
        "<article key=\"j/x/M1\"><author>A B</author><title>T.</title></article>\n" +
        "<article key=\"j/x/M2\"><author>C D</author><title>U.</title></article>\n</dblp>\n")
        .getBytes(US_ASCII)
    val xml = MrFixture.writeBytes(root.resolve("bom.xml"), bytes)
    val (r, dir) = runJob("enc-bom-mismatch", xml, root)
    assert(required(r) == req(2, 0, 2, schema = 2))
    assert(reasons(dir) == Vector(
      (Some("j/x/M1"), ReasonCode.UNSUPPORTED_ENCODING),
      (Some("j/x/M2"), ReasonCode.UNSUPPORTED_ENCODING)
    ))
    assertNoReplacementChar(dir)
  }

  test("a windows-1252 declaration rejects every record as UNSUPPORTED_ENCODING, none decoded") {
    val root = MrFixture.tempDir("enc-cp1252")
    val bytes = "<?xml version='1.0' encoding='windows-1252'?>\n<dblp>\n".getBytes(US_ASCII) ++
      "<article key=\"j/x/W1\"><author>".getBytes(US_ASCII) ++ b(0x93) ++ "Q".getBytes(US_ASCII) ++
      b(0x94) ++ "</author><title>T.</title></article>\n</dblp>\n".getBytes(US_ASCII)
    val xml = MrFixture.writeBytes(root.resolve("cp1252.xml"), bytes)
    val (r, dir) = runJob("enc-cp1252", xml, root)
    assert(required(r) == req(1, 0, 1, schema = 1))
    assert(reasons(dir) == Vector((Some("j/x/W1"), ReasonCode.UNSUPPORTED_ENCODING)))
    assert(MrFixture.lines(dir, "works").isEmpty)
    assertNoReplacementChar(dir)
  }

  test("a UTF-16 file fails the dblp-extract job instead of producing an empty success") {
    val root = MrFixture.tempDir("enc-utf16")
    val text = "<?xml version=\"1.0\" encoding=\"UTF-16\"?>\n<dblp>\n" +
      "<article key=\"j/x/Wide\"><author>A B</author><title>T.</title></article>\n</dblp>\n"
    val xml =
      MrFixture.writeBytes(root.resolve("wide.xml"), b(0xff, 0xfe) ++ text.getBytes(UTF_16LE))
    val err = intercept[IllegalStateException](runJob("enc-utf16", xml, root))
    assert(err.getMessage.contains("dblp-extract"), err.getMessage)
    val succ = MrFixture.jobDir(root, "enc-utf16", JobNames.DblpExtract).resolve("_SUCCESS")
    assert(!Files.exists(succ))
  }
