package scholarchain.hadoop.dblp

import java.nio.charset.StandardCharsets.{ISO_8859_1, US_ASCII, UTF_16BE, UTF_16LE, UTF_8}

import org.scalatest.funsuite.AnyFunSuite

/** Phase 4 repair-02 (D7): encoding detection and strict decoding. */
class DblpEncodingSpec extends AnyFunSuite:
  private def head(s: String) = s.getBytes(ISO_8859_1)

  test("UTF-8 is the default; declared UTF-8, US-ASCII, and ISO-8859-1 are supported") {
    assert(DblpEncoding.detect(head("<dblp>")) == Right(FileEncoding(Some(UTF_8), "UTF-8")))
    assert(DblpEncoding.detect(head("<?xml version=\"1.0\"?>\n<dblp>")).map(_.charset) ==
      Right(Some(UTF_8)))
    assert(DblpEncoding.detect(head("<?xml version=\"1.0\" encoding='utf-8'?>")).map(_.charset) ==
      Right(Some(UTF_8)))
    assert(DblpEncoding.detect(head("<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>"))
      .map(_.charset) == Right(Some(ISO_8859_1)))
    assert(DblpEncoding.detect(head("<?xml version=\"1.0\" encoding=\"latin1\"?>"))
      .map(_.charset) == Right(Some(ISO_8859_1)))
    assert(DblpEncoding.detect(head("<?xml version=\"1.0\" encoding=\"US-ASCII\"?>"))
      .map(_.charset) == Right(Some(US_ASCII)))
    val bom = Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte) ++ head("<?xml version=\"1.0\"?>")
    assert(DblpEncoding.detect(bom).map(_.charset) == Right(Some(UTF_8)))
  }

  test("other declared encodings are unsupported (records rejected), wide ones fail the file") {
    assert(DblpEncoding.detect(head("<?xml version=\"1.0\" encoding=\"windows-1252\"?>")) ==
      Right(FileEncoding(None, "windows-1252")))
    assert(DblpEncoding.detect(head("<?xml version=\"1.0\" encoding=\"no-such-cs\"?>"))
      .map(_.charset) == Right(None))
    val bomLatin =
      Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte) ++
        head("<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>")
    assert(DblpEncoding.detect(bomLatin).map(_.charset) == Right(None))
    assert(DblpEncoding.detect("<?xml version=\"1.0\"?>".getBytes(UTF_16LE)).isLeft)
    assert(DblpEncoding.detect("<?xml version=\"1.0\"?>".getBytes(UTF_16BE)).isLeft)
    assert(DblpEncoding.detect(Array(0xff.toByte, 0xfe.toByte, '<'.toByte, 0)).isLeft)
  }

  test("strict decoding rejects invalid bytes with their offset; nothing becomes U+FFFD") {
    val bytes = "<a>M".getBytes(UTF_8) ++ Array(0xfc.toByte) ++ "ller</a>".getBytes(UTF_8)
    assert(DblpEncoding.decodeStrict(bytes, 0, bytes.length, UTF_8) ==
      Left("invalid UTF-8 at byte 4: 0xFC"))
    assert(DblpEncoding.decodeStrict(bytes, 0, bytes.length, ISO_8859_1) == Right("<a>Müller</a>"))
    assert(DblpEncoding.decodeStrict(bytes, 0, bytes.length, US_ASCII).isLeft)
    val shown = DblpEncoding.decodeForReport(bytes, 0, bytes.length, UTF_8)
    assert(shown == "<a>M\\xFCller</a>")
    assert(!shown.contains("�"))
    val valid = "Zoë 名字 😀".getBytes(UTF_8)
    assert(DblpEncoding.decodeStrict(valid, 0, valid.length, UTF_8) == Right("Zoë 名字 😀"))
    // A truncated multi-byte sequence at the end is invalid too.
    assert(DblpEncoding.decodeStrict(valid, 0, valid.length - 1, UTF_8).isLeft)
  }
