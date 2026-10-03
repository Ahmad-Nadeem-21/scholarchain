package scholarchain.hadoop.dblp

import java.nio.{ByteBuffer, CharBuffer}
import java.nio.charset.{Charset, CodingErrorAction}
import java.nio.charset.StandardCharsets.{ISO_8859_1, US_ASCII, UTF_8}

import scala.util.control.NonFatal

/** The character encoding of one DBLP XML file, decided from the file's first bytes.
  *
  * @param charset
  *   the charset records are decoded with; None when the file declares an encoding this reader does
  *   not support (every record of the file is then rejected with UNSUPPORTED_ENCODING)
  * @param label
  *   the encoding as declared (or `UTF-8` when there is no declaration), for reject messages
  */
final case class FileEncoding(charset: Option[Charset], label: String)

/** Encoding rules of the DBLP reader (Phase 4 repair-02).
  *
  * The record scanner works on bytes and recognises ASCII markup, so only ASCII-compatible
  * encodings can be split safely. Supported: UTF-8 (the default when the XML declaration names no
  * encoding, with or without a UTF-8 byte-order mark), US-ASCII, and ISO-8859-1. The decision
  * depends only on the file's first bytes, which every mapper of the file reads, so it is the same
  * for every split.
  *   - A UTF-16 or UTF-32 file (byte-order mark, or `<` with zero bytes) fails the job: its records
  *     cannot be found, and dropping them silently is not allowed.
  *   - Another declared encoding, or a UTF-8 byte-order mark with a different declared encoding,
  *     gives `charset = None`: each record is rejected with UNSUPPORTED_ENCODING.
  *   - Record bytes are decoded strictly: a malformed or unmappable byte rejects the record with
  *     INVALID_ENCODING. Nothing is replaced with U+FFFD.
  */
object DblpEncoding:
  private val Supported: Vector[Charset] = Vector(UTF_8, US_ASCII, ISO_8859_1)
  private val Declaration =
    """^<\?xml\s[^>]*?encoding\s*=\s*(["'])([A-Za-z][A-Za-z0-9._-]*)\1""".r

  def detect(head: Array[Byte]): Either[String, FileEncoding] =
    def at(i: Int): Int = if i < head.length then head(i) & 0xff else -1
    val utf8Bom = at(0) == 0xef && at(1) == 0xbb && at(2) == 0xbf
    // Byte-order marks of UTF-16 and UTF-32 (FF FE also starts UTF-32LE), or a zero byte among the
    // first two bytes, which no ASCII-compatible XML document has.
    val wide =
      (at(0) == 0xfe && at(1) == 0xff) || (at(0) == 0xff && at(1) == 0xfe) ||
        at(0) == 0 || at(1) == 0
    if wide then
      Left("the file is UTF-16 or UTF-32; the DBLP reader supports ASCII-compatible encodings only")
    else
      val skip = if utf8Bom then 3 else 0
      val body = new String(head, skip, math.max(0, head.length - skip), ISO_8859_1)
      val declared = Declaration.findFirstMatchIn(body).map(_.group(2))
      val label = declared.getOrElse("UTF-8")
      val charset =
        try Some(Charset.forName(label))
        catch case NonFatal(_) => None
      val supported = charset.filter(Supported.contains)
      val consistent = supported.filter(c => !utf8Bom || c == UTF_8)
      val shownLabel = if utf8Bom && supported.isDefined && consistent.isEmpty then
        s"$label (with a UTF-8 byte-order mark)"
      else label
      Right(FileEncoding(consistent, shownLabel))

  /** Decodes `bytes[from, until)` strictly. Left: a message naming the first bad byte offset
    * (relative to `from`) and its value.
    */
  def decodeStrict(
      bytes: Array[Byte],
      from: Int,
      until: Int,
      charset: Charset
  ): Either[String, String] =
    val decoder = charset.newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
    val in = ByteBuffer.wrap(bytes, from, until - from)
    val out = CharBuffer.allocate(
      math.ceil((until - from).toDouble * decoder.maxCharsPerByte()).toInt + 1
    )
    val r = decoder.decode(in, out, true)
    val r2 = if r.isError then r else decoder.flush(out)
    if r2.isError then
      val bad = in.position()
      val shown =
        (bad until math.min(until, bad + r2.length())).map(i => f"0x${bytes(i) & 0xff}%02X")
      Left(s"invalid ${charset.name} at byte ${bad - from}: ${shown.mkString(" ")}")
    else
      out.flip()
      Right(out.toString)

  /** A readable rendering of bytes that failed strict decoding, for reject records only: valid
    * sequences are decoded, every invalid byte is written as `\xHH`. Never used for accepted data.
    */
  def decodeForReport(bytes: Array[Byte], from: Int, until: Int, charset: Charset): String =
    val decoder = charset.newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
    val in = ByteBuffer.wrap(bytes, from, until - from)
    val out = CharBuffer.allocate(
      math.ceil((until - from).toDouble * decoder.maxCharsPerByte()).toInt + 1
    )
    val sb = new StringBuilder
    var done = false
    while !done do
      val r = decoder.decode(in, out, true)
      out.flip(); sb.append(out); out.clear()
      if r.isError then
        (0 until r.length()).foreach { _ =>
          sb.append(f"\\x${in.get() & 0xff}%02X")
        }
      else if r.isUnderflow then done = true
    decoder.flush(out)
    out.flip(); sb.append(out)
    sb.toString
