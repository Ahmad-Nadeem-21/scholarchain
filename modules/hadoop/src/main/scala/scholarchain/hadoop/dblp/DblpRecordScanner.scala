package scholarchain.hadoop.dblp

import java.io.{ByteArrayOutputStream, InputStream, PushbackInputStream}
import java.nio.charset.StandardCharsets.US_ASCII

/** One raw DBLP record: its byte offset in the (decompressed) file, its element name, its bytes
  * from `<` of the start tag through `>` of the end tag (at most the configured maximum record
  * size), and whether that end tag was found within the size bound.
  *
  * An element name of "" with bytes starting `<!` or `<?` is unterminated top-level markup (see
  * DblpRecordScanner), never complete.
  */
final case class RawDblpRecord(offset: Long, element: String, bytes: Array[Byte], complete: Boolean)

/** Result of skipping non-tag markup. */
private enum Markup:
  case NotMarkup, Closed, Unterminated

/** Finds complete DBLP records in a byte stream with a small XML lexer, so that a file can be cut
  * into splits.
  *
  * Lexical rules (Phase 4 repair-02): the scanner tracks comments (`<!-- ... -->`), CDATA sections
  * (`<![CDATA[ ... ]]>`), processing instructions (`<? ... ?>`), declarations such as the DOCTYPE
  * with its internal subset (quotes, brackets, and nested comments honoured), and quoted attribute
  * values of a record's start tag. Record-like text inside any of these is data, never a record.
  *
  * Record-boundary rule (it is what keeps a record from being split across mappers):
  *   - A record starts at a `<` in ordinary character data (not inside a comment, CDATA section,
  *     processing instruction, or declaration) that is immediately followed by one of the
  *     configured record element names and then by whitespace, `>`, or `/`.
  *   - A record belongs to the split that contains the byte offset of that `<`. It never starts at
  *     or after the split end; the scanner reads past the split end to finish its last record.
  *   - The record ends at the matching end tag `</name>`, which may have whitespace before `>`
  *     (`</article >`, valid XML), or at `/>` of a self-closing start tag. If another record start,
  *     or the end of input comes first, the record is returned incomplete (the mapper rejects it).
  *     A record longer than the maximum record size keeps only its first `maxRecordBytes` bytes and
  *     is returned incomplete; lexing continues through its real end, so its tail is never misread
  *     as new records.
  *
  * Unterminated top-level markup, Human-approved decision (Phase 4, repair-03): "reject and count".
  * When the input ends inside a comment, CDATA section, processing instruction, or declaration that
  * began outside every record, `next()` returns no more records (none follow, as in XML), and
  * `unterminatedMarkup` then holds that construct as an incomplete pseudo-record (empty element
  * name, bytes from its `<`, at most `maxRecordBytes` of them). It belongs to the split that
  * contains its `<`, like a record, so exactly one split reports it; DblpRecordReader passes it on
  * after the last record and the mapper rejects it with UNTERMINATED_MARKUP: the records it
  * swallowed are visible as that one reject. Markup left open inside a record makes that record
  * incomplete instead (MALFORMED_SYNTAX or RECORD_TOO_LARGE).
  *
  * Splits: the lexical state at an arbitrary byte offset depends on everything before it (a split
  * may begin inside a comment or CDATA section). A split reader therefore scans the file from byte
  * 0 with `ownFrom` set to the split start (see `forSplit`): records before `ownFrom` are lexed
  * identically but not buffered or returned. Every split sees the same lexing as a whole-file scan,
  * so any split point gives exactly the whole-file records, each read once. Cost: split k reads the
  * bytes before its start once more (O(file size) per split, no buffering); compressed inputs are
  * not split at all.
  *
  * @param in
  *   stream positioned at `start`; the lexer assumes ordinary character data at `start` (true for
  *   offset 0, and for `forSplit`, which always starts at 0)
  * @param end
  *   first byte offset that belongs to the next split (Long.MaxValue for unsplittable input)
  * @param ownFrom
  *   records whose `<` lies before this offset are lexed but not returned
  */
final class DblpRecordScanner(
    in: InputStream,
    start: Long,
    end: Long,
    elements: Set[String],
    maxRecordBytes: Int,
    ownFrom: Long = Long.MinValue
):
  private val maxNameLength = elements.iterator.map(_.length).maxOption.getOrElse(0)
  private val src = new PushbackInputStream(in, maxNameLength + 16)
  private var pos: Long = start
  private var pending: Option[(Long, String, Array[Byte])] = None
  private var unterminated: Option[RawDblpRecord] = None

  private val CommentOpen = "!--".getBytes(US_ASCII)
  private val CdataOpen = "![CDATA[".getBytes(US_ASCII)

  def position: Long = pos

  /** Unterminated top-level markup owned by this split (see the class comment). Defined only once
    * `next()` has returned None.
    */
  def unterminatedMarkup: Option[RawDblpRecord] = unterminated

  private def read(): Int =
    val b = src.read()
    if b >= 0 then pos += 1
    b

  private def unread(b: Int): Unit =
    src.unread(b); pos -= 1

  /** Consumes `lit` if the next bytes equal it; otherwise consumes nothing. */
  private def consumeIf(lit: Array[Byte]): Boolean =
    var i = 0
    var ok = true
    val got = new Array[Int](lit.length)
    while ok && i < lit.length do
      val b = read()
      if b < 0 then ok = false
      else
        got(i) = b
        i += 1
        if b != (lit(i - 1) & 0xff) then ok = false
    if !ok then
      var j = i - 1
      while j >= 0 do
        unread(got(j)); j -= 1
    ok

  private def consumeIf(c: Char): Boolean =
    val b = read()
    if b == c then true
    else
      if b >= 0 then unread(b)
      false

  private def isNameByte(b: Int): Boolean =
    (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z')

  private def isSpace(b: Int): Boolean = b == ' ' || b == '\t' || b == '\n' || b == '\r'

  private def isDelimiter(b: Int): Boolean = isSpace(b) || b == '>' || b == '/'

  /** Reads at most `maxNameLength + 1` name bytes; the first other byte is pushed back. A name
    * longer than every record element name is cut there and so never equals one.
    */
  private def readName(): String =
    val name = new StringBuilder
    var b = read()
    while b >= 0 && isNameByte(b) && name.length <= maxNameLength do
      name.append(b.toChar)
      b = read()
    if b >= 0 then unread(b)
    name.toString

  /** Called just after a `<` was consumed. Reads a tag name; returns it as a record element name if
    * this is a record start tag, together with the bytes consumed after `<`. The delimiter is
    * pushed back, so the caller sees it again.
    */
  private def tagAfterLt(): (Option[String], Array[Byte]) =
    val name = readName()
    val b = read()
    if b >= 0 then unread(b)
    val isStart = b >= 0 && isDelimiter(b) && elements.contains(name)
    (if isStart then Some(name) else None, name.getBytes(US_ASCII))

  // ------------------------------------------------------------------ markup skippers
  // Each is called after its opening delimiter was consumed and passes every byte it consumes to
  // `out`, through the closing delimiter or the end of input. Each returns true when it found its
  // closing delimiter, false when the input ended first.

  private def skipComment(out: Int => Unit): Boolean =
    var dashes = 0
    var done = false
    var closed = false
    while !done do
      val b = read()
      if b < 0 then done = true
      else
        out(b)
        if b == '>' && dashes >= 2 then
          done = true; closed = true
        else dashes = if b == '-' then dashes + 1 else 0
    closed

  private def skipCdata(out: Int => Unit): Boolean =
    var brackets = 0
    var done = false
    var closed = false
    while !done do
      val b = read()
      if b < 0 then done = true
      else
        out(b)
        if b == '>' && brackets >= 2 then
          done = true; closed = true
        else brackets = if b == ']' then brackets + 1 else 0
    closed

  private def skipPi(out: Int => Unit): Boolean =
    var prev = -1
    var done = false
    var closed = false
    while !done do
      val b = read()
      if b < 0 then done = true
      else
        out(b)
        if b == '>' && prev == '?' then
          done = true; closed = true
        prev = b
    closed

  /** A declaration after `<!` (DOCTYPE and the declarations of its internal subset): ends at `>`
    * outside quotes and outside `[...]`; comments and processing instructions inside the subset are
    * skipped as such.
    */
  private def skipDeclaration(out: Int => Unit): Boolean =
    var quote = -1
    var depth = 0
    var done = false
    var closed = false
    while !done do
      val b = read()
      if b < 0 then done = true
      else
        out(b)
        if quote >= 0 then
          (if b == quote then quote = -1
        )
        else if b == '"' || b == '\'' then quote = b
        else if b == '[' then depth += 1
        else if b == ']' then depth = math.max(0, depth - 1)
        else if b == '>' && depth == 0 then
          done = true; closed = true
        else if b == '<' && depth > 0 then
          // A nested comment or PI that is never closed reaches the end of input; the loop then
          // ends with `closed` still false.
          if consumeIf(CommentOpen) then
            CommentOpen.foreach(x => out(x & 0xff))
            val _ = skipComment(out)
          else if consumeIf('?') then
            out('?')
            val _ = skipPi(out)
    closed

  /** Handles the markup after a `<` that is not a start or end tag: comment, CDATA, declaration, or
    * processing instruction. Returns NotMarkup when the next bytes open none of these, Closed when
    * the construct ended, and Unterminated when the input ended inside it.
    */
  private def skipNonTagMarkup(out: Int => Unit, inRecord: Boolean): Markup =
    def of(closed: Boolean) = if closed then Markup.Closed else Markup.Unterminated
    if consumeIf(CommentOpen) then
      CommentOpen.foreach(x => out(x & 0xff)); of(skipComment(out))
    else if consumeIf(CdataOpen) then
      CdataOpen.foreach(x => out(x & 0xff)); of(skipCdata(out))
    else if consumeIf('!') then
      out('!')
      // Inside a record a declaration is malformed; it is kept for the parser to reject.
      of(if inRecord then skipToGt(out) else skipDeclaration(out))
    else if consumeIf('?') then
      out('?'); of(skipPi(out))
    else Markup.NotMarkup

  private def skipToGt(out: Int => Unit): Boolean =
    var done = false
    var closed = false
    while !done do
      val b = read()
      if b < 0 then done = true
      else
        out(b)
        if b == '>' then
          done = true; closed = true
    closed

  private val discard: Int => Unit = _ => ()

  // ------------------------------------------------------------------ records

  /** Scans for the next record start whose `<` lies before `end`. Top-level markup that the input
    * ends inside is returned as `Left`: a pseudo-record with an empty element name whose bytes hold
    * the construct and everything it swallowed (at most `maxRecordBytes`; none when not owned),
    * never complete.
    */
  private def findStart(): Option[Either[RawDblpRecord, (Long, String, Array[Byte])]] =
    var found: Option[Either[RawDblpRecord, (Long, String, Array[Byte])]] = None
    var stop = false
    while found.isEmpty && !stop do
      val b = read()
      if b < 0 then stop = true
      else if b == '<' then
        val ltAt = pos - 1
        if ltAt >= end then stop = true
        else
          val owned = ltAt >= ownFrom
          val s = Sink(owned)
          s.put('<')
          skipNonTagMarkup(if owned then s.put else discard, inRecord = false) match
            case Markup.NotMarkup =>
              val (name, consumed) = tagAfterLt()
              name.foreach(n => found = Some(Right((ltAt, n, consumed))))
            case Markup.Closed => ()
            case Markup.Unterminated =>
              val bytes = if owned then s.buf.toByteArray else Array.emptyByteArray
              found = Some(Left(RawDblpRecord(ltAt, "", bytes, complete = false)))
    found

  /** The record buffer: counts every byte, keeps at most `maxRecordBytes` of them (none when the
    * record is not owned by this split).
    */
  private final class Sink(keep: Boolean):
    val buf: ByteArrayOutputStream = if keep then new ByteArrayOutputStream() else null
    var size = 0L
    val put: Int => Unit = b =>
      size += 1
      if keep && size <= maxRecordBytes then buf.write(b)

  private def readRecord(at: Long, name: String, consumed: Array[Byte]): RawDblpRecord =
    val owned = at >= ownFrom
    val s = Sink(owned)
    s.put('<')
    consumed.foreach(b => s.put(b & 0xff))
    var done = false
    var complete = false
    // Start tag: until '>' outside quotes. `<www key="k"/>` is a whole record. A '<' ends the
    // start tag (it cannot occur in a valid start tag), so a broken quote cannot swallow the file.
    var inStartTag = true
    var quote = -1
    var previous = -1
    while !done do
      val b = read()
      if b < 0 then done = true
      else if inStartTag then
        if b == '<' then
          unread(b); inStartTag = false
        else
          s.put(b)
          if quote >= 0 then
            (if b == quote then quote = -1
          )
          else if b == '"' || b == '\'' then quote = b
          else if b == '>' then
            inStartTag = false
            if previous == '/' then
              done = true; complete = true
          previous = b
      else if b != '<' then s.put(b)
      else
        val ltAt = pos - 1
        // The '<' is written only once it is known not to open the next record.
        var ltWritten = false
        val out: Int => Unit = x =>
          if !ltWritten then
            s.put('<'); ltWritten = true
          s.put(x)
        if skipNonTagMarkup(out, inRecord = true) == Markup.NotMarkup then
          if consumeIf('/') then
            out('/')
            val other = readName()
            other.getBytes(US_ASCII).foreach(x => s.put(x & 0xff))
            if other == name then
              var c = read()
              while c >= 0 && isSpace(c) do
                s.put(c); c = read()
              if c == '>' then
                s.put(c); done = true; complete = true
              else if c >= 0 then unread(c)
          else
            val (next, more) = tagAfterLt()
            next match
              case Some(n) =>
                // A new record starts before this one closed: this one is incomplete.
                pending = Some((ltAt, n, more))
                done = true
              case None =>
                s.put('<')
                more.foreach(x => s.put(x & 0xff))
    val bytes = if owned then s.buf.toByteArray else Array.emptyByteArray
    RawDblpRecord(at, name, bytes, complete && s.size <= maxRecordBytes)

  /** The next record of this split, or None when the split is exhausted. */
  def next(): Option[RawDblpRecord] =
    var result: Option[RawDblpRecord] = None
    var exhausted = false
    while result.isEmpty && !exhausted do
      val startTag = pending.map(Right(_)).orElse(findStart())
      pending = None
      startTag match
        case Some(Right((at, name, consumed))) if at < end =>
          val r = readRecord(at, name, consumed)
          if at >= ownFrom then result = Some(r)
        case Some(Left(markup)) =>
          // The input ended inside it: nothing follows.
          if markup.offset >= ownFrom then unterminated = Some(markup)
          exhausted = true
        case _ => exhausted = true
    result

object DblpRecordScanner:
  /** True when the first `length` bytes of a value returned by the scanner are unterminated
    * top-level markup rather than a record (records start with `<` and a letter).
    */
  def isUnterminatedMarkup(bytes: Array[Byte], length: Int): Boolean =
    length >= 2 && bytes(0) == '<' && (bytes(1) == '!' || bytes(1) == '?')

  /** The scanner of one input split. `fileFromStart` must be positioned at byte 0 of the
    * (uncompressed) file: the lexer reads the bytes before `splitStart` to know its state there,
    * and returns only the records whose `<` lies in [splitStart, splitEnd).
    */
  def forSplit(
      fileFromStart: InputStream,
      splitStart: Long,
      splitEnd: Long,
      elements: Set[String],
      maxRecordBytes: Int
  ): DblpRecordScanner =
    new DblpRecordScanner(fileFromStart, 0L, splitEnd, elements, maxRecordBytes, splitStart)
