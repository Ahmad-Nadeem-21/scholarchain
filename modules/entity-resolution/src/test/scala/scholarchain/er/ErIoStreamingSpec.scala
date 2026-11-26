package scholarchain.er

import java.io.{OutputStream, Reader}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{ContentHash, Digest}
import scholarchain.er.io.ErIo

/** SF-1 / SF-2: ErIo streams reads and writes. The output bytes and the input digest equal the
  * former whole-file implementations (reproduced here as references). The streaming tests use a
  * generated reader and a recording stream as seams, so they fail if the file were materialized.
  */
class ErIoStreamingSpec extends AnyFunSuite:

  // The former implementations, as references.
  private def legacyLines(bytes: Array[Byte]): Vector[(Int, String)] =
    new String(bytes, UTF_8).linesIterator.zipWithIndex
      .filter(_._1.trim.nonEmpty).map((l, i) => (i + 1, l)).toVector

  private def legacyWrite[A: upickle.default.Writer](xs: Vector[A]): Array[Byte] =
    xs.map(x => upickle.default.write(x) + "\n").mkString.getBytes(UTF_8)

  private def legacyDigest(files: Vector[Array[Byte]]): String =
    val parts = files.map(b => ContentHash.of(new String(b, UTF_8)))
    "sha256:" + Digest.sha256Hex(parts.mkString("\n").getBytes(UTF_8))

  private def streamed(bytes: Array[Byte], buf: Int): Vector[(Int, String)] =
    val f = Files.createTempFile("er-io", ".jsonl")
    try
      Files.write(f, bytes)
      val b = Vector.newBuilder[(Int, String)]
      ErIo.foreachLine(f, buf)((_, n, l) => b += ((n, l)))
      b.result()
    finally Files.delete(f)

  private val Tricky: Array[Byte] =
    ("alpha\r\nbeta\n\n   \ngamma\rdelta\r\n\r\nzeta éü 中文 😀\n\tlast-no-newline")
      .getBytes(UTF_8)

  test(
    "reading: the streamed lines equal the former whole-file split (separators, blanks, UTF-8)"
  ) {
    assert(streamed(Tricky, 4) == legacyLines(Tricky))
    assert(streamed(Tricky, ErIo.BufferChars) == legacyLines(Tricky))
    val trailing = "a\nb\n".getBytes(UTF_8)
    assert(streamed(trailing, 8) == legacyLines(trailing))
    val malformed = Array[Byte]('a', '\n', 0xc3.toByte, 0x28, '\n', 0xff.toByte, 'z')
    assert(streamed(malformed, 8) == legacyLines(malformed))
    assert(streamed(Array.emptyByteArray, 8).isEmpty)
  }

  test("reading: a file much larger than the buffer is read in buffer-sized chunks, same lines") {
    val body =
      (1 to 40000).map(i => s"""{"i":$i,"pad":"${"x" * (i % 50)}"}""").mkString("\n") + "\n"
    val bytes = body.getBytes(UTF_8)
    assert(bytes.length > 1000000)
    assert(streamed(bytes, 512) == legacyLines(bytes))
  }

  test("reading seam: a generated 60M-char input is consumed incrementally, never as one String") {
    val lineChars = 100
    val lines = 600000
    val total = lines.toLong * (lineChars + 1)
    val buffer = 8192
    final class Gen extends Reader:
      private var pos = 0L
      var consumed = 0L
      var maxRequest = 0
      def read(cbuf: Array[Char], off: Int, len: Int): Int =
        maxRequest = math.max(maxRequest, len)
        if pos >= total then -1
        else
          val n = math.min(len.toLong, total - pos).toInt
          var i = 0
          while i < n do
            cbuf(off + i) = if (pos + i) % (lineChars + 1) == lineChars then '\n' else 'x'
            i += 1
          pos += n
          consumed = pos
          n
      def close(): Unit = ()
    val src = new Gen
    var count = 0
    var firstSeenConsumed = -1L
    var longest = 0
    ErIo.foreachLineOf(src, buffer) { (n, l) =>
      if count == 0 then firstSeenConsumed = src.consumed
      count += 1
      longest = math.max(longest, l.length)
      assert(n == count)
    }
    assert(count == lines && longest == lineChars)
    // The first line was handed over after one buffer, not after the whole 60M chars.
    assert(firstSeenConsumed <= buffer, s"first line after $firstSeenConsumed chars")
    // No single read asked for more than the configured buffer.
    assert(src.maxRequest <= buffer, s"max request ${src.maxRequest}")
    assert(total > 60000000L)
  }

  test("writing: bytes equal the former mkString implementation (round trip, ordering, newlines)") {
    val xs = Vector("a", "b\nc", "dé中😀", "", "q\"r\\s")
    val f = Files.createTempFile("er-io-w", ".jsonl")
    try
      ErIo.writeLines(f, xs)
      assert(java.util.Arrays.equals(Files.readAllBytes(f), legacyWrite(xs)))
      val (back, errs) = ErIo.readJsonLines[String](f)
      assert(errs.isEmpty && back == xs)
    finally Files.delete(f)
    val empty = Files.createTempFile("er-io-w", ".jsonl")
    try
      ErIo.writeLines(empty, Vector.empty[String])
      assert(Files.size(empty) == 0L)
    finally Files.delete(empty)
  }

  test("writing seam: output is flushed in bounded writes while the source is still producing") {
    val n = 300000
    var produced = 0
    var writtenAtLastElement = -1L
    var bytes = 0L
    var maxWrite = 0
    val sink = new OutputStream:
      def write(b: Int): Unit =
        bytes += 1
        maxWrite = math.max(maxWrite, 1)
      override def write(b: Array[Byte], off: Int, len: Int): Unit =
        bytes += len
        maxWrite = math.max(maxWrite, len)
    val it = Iterator.tabulate(n) { i =>
      produced += 1
      if produced == n then writtenAtLastElement = bytes
      "x" * 90 + i
    }
    ErIo.writeLinesTo(sink, it)
    assert(bytes > 25000000L)
    // Most of the output was already written when the last element was produced: nothing was
    // accumulated into one whole-output String or array.
    assert(writtenAtLastElement > bytes - 3 * ErIo.BufferChars, s"$writtenAtLastElement of $bytes")
    assert(maxWrite <= 4 * ErIo.BufferChars, s"largest single write $maxWrite bytes")
  }

  test("digest: equals the former whole-file digest, and the data-file filter is unchanged") {
    val d = Files.createTempDirectory("er-io-d")
    val a = "x\né\n".getBytes(UTF_8)
    val b = Array[Byte]('p', '\n', 0xff.toByte, 'q')
    Files.write(d.resolve("part-r-00000"), a)
    Files.write(d.resolve("part-r-00001"), b)
    Files.write(d.resolve("_SUCCESS"), Array.emptyByteArray)
    assert(ErIo.digest(d) == legacyDigest(Vector(a, b)))
    assert(ErIo.digest(d.resolve("part-r-00000")) == legacyDigest(Vector(a)))
  }
end ErIoStreamingSpec
