package scholarchain.hadoop.dblp

import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}

/** Named character entities for DBLP records.
  *
  * Real DBLP files are expected to take their entities from `dblp.dtd`; the synthetic sample
  * declares them in an internal DTD subset (datasets/schemas/dblp-xml.md, UNVERIFIED for real
  * snapshots). A mapper sees one record at a time, so it collects declarations from (a) the
  * internal subset in the prologue of the record's file and (b) an optional DTD file named by
  * configuration, and re-declares them in a small internal subset for every record it parses.
  *
  * Only internal general entities whose replacement text is plain text and numeric character
  * references are accepted. External (`SYSTEM`/`PUBLIC`) entities, parameter entities, and values
  * containing markup or entity references are ignored, so no file or network resource is read and
  * entity expansion cannot nest. A character reference that decodes to `&` or `<` (for example
  * `&#38;`) counts as an entity reference or markup and makes the value unsafe too, because XML
  * expands character references at declaration time and parses the result again on use (Phase 4
  * repair-02). A record that uses an entity not accepted here fails to parse and is rejected with
  * MALFORMED_SYNTAX.
  *
  * Lexing (Phase 4 repair-03): the prologue and the DTD text are read with a small lexer, never by
  * text search. In the prologue it skips the XML declaration, processing instructions, comments,
  * and whitespace; the first real `<!DOCTYPE` before the root element is the document type
  * declaration, and its internal subset ends at the first `]` outside every declaration, comment,
  * and processing instruction. In DTD text, comments and processing instructions are skipped, and a
  * markup declaration (`<!ENTITY ...>`, `<!ATTLIST ...>`, ...) ends at the first `>` outside its
  * quoted literals. So a DOCTYPE or declaration inside a comment, a quoted literal, or a parameter
  * entity's literal is never taken as real, and `]>` inside a quoted value does not end the subset.
  * Conditional sections (`<![ ... ]]>`, external DTD only) are skipped and declare nothing.
  *
  * The first real declaration of a name wins, as in XML, even when its value is not accepted: a
  * later declaration of the same name never replaces an earlier unsafe or external one.
  */
object DblpEntities:

  /** The first bytes of a file, and whether they are all of it. */
  final case class Head(bytes: Array[Byte], wholeFile: Boolean)

  private val EntityDecl =
    """(?s)<!ENTITY\s+([A-Za-z_][A-Za-z0-9._-]*)\s+(?:"([^"]*)"|'([^']*)')\s*>""".r
  private val GeneralEntityName = """(?s)<!ENTITY\s+([^\s%][^\s]*)\s.*""".r
  private val SafeShape = """(?:[^&<%"]|&#[0-9]{1,7};|&#x[0-9A-Fa-f]{1,6};)*""".r
  private val CharRef = """&#(x?)([0-9A-Fa-f]+);""".r

  /** True when `v` is plain text plus character references that decode to XML characters other than
    * `&` and `<`.
    */
  def isSafeValue(v: String): Boolean =
    SafeShape.matches(v) && CharRef.findAllMatchIn(v).forall { m =>
      val cp = Integer.parseInt(m.group(2), if m.group(1).isEmpty then 10 else 16)
      cp != '&' && cp != '<' && isXmlChar(cp)
    }

  private def isXmlChar(cp: Int): Boolean =
    cp == 0x9 || cp == 0xa || cp == 0xd || (cp >= 0x20 && cp <= 0xd7ff) ||
      (cp >= 0xe000 && cp <= 0xfffd) || (cp >= 0x10000 && cp <= 0x10ffff)

  // ------------------------------------------------------------------ DTD lexer

  /** How a DTD lexing pass ended. */
  private enum DtdEnd:
    /** A `]` outside every construct, at this index (internal subset only). */
    case Bracket(at: Int)

    /** The end of the text, outside every construct. */
    case EndOfText

    /** The end of the text inside a comment, processing instruction, declaration, or literal. */
    case Unterminated

  private def isSpace(c: Char): Boolean = c == ' ' || c == '\t' || c == '\n' || c == '\r'

  /** Index just after `close`, searching from `from`, or -1. */
  private def after(t: String, close: String, from: Int): Int =
    val i = t.indexOf(close, from)
    if i < 0 then -1 else i + close.length

  /** Index just after the `>` that ends a markup declaration starting at `from` (just after `<!`),
    * skipping quoted literals, or -1.
    */
  private def declarationEnd(t: String, from: Int): Int =
    var i = from
    var quote = 0.toChar
    var result = -2
    while result == -2 do
      if i >= t.length then result = -1
      else
        val c = t.charAt(i)
        if quote != 0 then
          (if c == quote then quote = 0.toChar
        )
        else if c == '"' || c == '\'' then quote = c
        else if c == '>' then result = i + 1
        i += 1
    result

  /** Index just after the `]]>` closing a conditional section that starts at `from` (just after
    * `<![`), honouring nested sections, or -1.
    */
  private def conditionalEnd(t: String, from: Int): Int =
    var i = from
    var depth = 1
    while depth > 0 && i >= 0 && i < t.length do
      if t.startsWith("<![", i) then
        depth += 1; i += 3
      else if t.startsWith("]]>", i) then
        depth -= 1; i += 3
      else i += 1
    if depth == 0 then i else -1

  /** Lexes DTD text from `from`. Collects every markup declaration (`<!` ... `>`) in order. Stops
    * at the first `]` outside every construct when `stopAtBracket`, otherwise at the end of the
    * text.
    */
  private def lexDtd(t: String, from: Int, stopAtBracket: Boolean): (Vector[String], DtdEnd) =
    val decls = Vector.newBuilder[String]
    var i = from
    var end: DtdEnd = null
    while end == null do
      if i >= t.length then end = DtdEnd.EndOfText
      else if t.charAt(i) == ']' && stopAtBracket then end = DtdEnd.Bracket(i)
      else if t.startsWith("<!--", i) then
        i = after(t, "-->", i + 4); if i < 0 then end = DtdEnd.Unterminated
      else if t.startsWith("<?", i) then
        i = after(t, "?>", i + 2); if i < 0 then end = DtdEnd.Unterminated
      else if t.startsWith("<![", i) then
        i = conditionalEnd(t, i + 3); if i < 0 then end = DtdEnd.Unterminated
      else if t.startsWith("<!", i) then
        val j = declarationEnd(t, i + 2)
        if j < 0 then end = DtdEnd.Unterminated
        else
          decls += t.substring(i, j); i = j
      else i += 1
    (decls.result(), end)

  /** Entity declarations in DTD text (an internal subset, a DTD file, or both concatenated) with
    * safe replacement text, in document order. Only real markup declarations count (see the lexer
    * rules above). The first declaration of a general entity name wins, as in XML; it is kept only
    * when it is an internal entity with a safe value.
    */
  def parseDeclarations(text: String): Vector[(String, String)] =
    val (decls, _) = lexDtd(text, 0, stopAtBracket = false)
    val seen = scala.collection.mutable.Set.empty[String]
    decls.flatMap { d =>
      d match
        case GeneralEntityName(name) if seen.add(name) =>
          d match
            case EntityDecl(n, dq, sq) =>
              val v = Option(dq).getOrElse(sq)
              if n == name && isSafeValue(v) then Some(n -> v) else None
            case _ => None
        case _ => None
    }

  // ------------------------------------------------------------------ prologue

  /** The first `maxBytes` bytes of `in` and whether they are the whole file.
    *
    * Reads one byte past the bound (Phase 4 repair-04, D14): a file of exactly `maxBytes` bytes is
    * whole; only a file that goes on past the bound is not.
    */
  def readHead(in: InputStream, maxBytes: Int): Head =
    val bytes = in.readNBytes(math.min(maxBytes.toLong + 1, Int.MaxValue.toLong).toInt)
    if bytes.length > maxBytes then Head(bytes.take(maxBytes), wholeFile = false)
    else Head(bytes, wholeFile = true)

  /** The internal DTD subset of a UTF-8 document prologue, if any. `in` is read up to `maxBytes`
    * (see `readHead`).
    */
  def internalSubset(in: InputStream, maxBytes: Int): Either[String, String] =
    val head = readHead(in, maxBytes)
    internalSubset(head.bytes, UTF_8, head.wholeFile)

  /** The internal DTD subset in the first bytes of a file (`head`), decoded strictly with the
    * file's encoding.
    *
    * The prologue is lexed at byte level (ASCII-compatible encodings only, one char per byte), so a
    * multi-byte character cut at the end of `head` does not matter. Result:
    *   - `Right("")` when the root element (or any other content) comes before a DOCTYPE, when the
    *     DOCTYPE has no internal subset, or when `wholeFile` is true and the file ends inside the
    *     prologue (an unterminated comment, PI, or DOCTYPE: the record reader rejects that
    *     construct with UNTERMINATED_MARKUP; no entity comes from it);
    *   - `Left` when `head` ends inside the prologue and is not the whole file (the bound
    *     `dblp.max-prologue-bytes` is too small to decide), when the subset is not closed by `]`,
    *     optional whitespace, and `>`, or when the subset bytes are not valid in `charset`.
    */
  def internalSubset(
      head: Array[Byte],
      charset: Charset,
      wholeFile: Boolean = false
  ): Either[String, String] =
    val t = new String(head, ISO_8859_1)
    val tooShort =
      Left(s"the prologue does not end within the first ${head.length} bytes")
    def endOfInput: Either[String, String] = if wholeFile then Right("") else tooShort
    var i = 0
    var result: Either[String, String] = null
    while result == null do
      if i >= t.length then result = endOfInput
      else if t.startsWith("<?", i) then
        i = after(t, "?>", i + 2); if i < 0 then result = endOfInput
      else if t.startsWith("<!--", i) then
        i = after(t, "-->", i + 4); if i < 0 then result = endOfInput
      else if t.startsWith("<!DOCTYPE", i) then result = doctype(t, head, i + 9, charset, wholeFile)
      else if t.charAt(i) == '<' then result = Right("") // root element (or other content) first
      else i += 1
    result

  /** True when the prologue in `head` has a DOCTYPE with an external identifier (`SYSTEM` or
    * `PUBLIC`) and no internal subset: its entities can then come only from a configured DTD file.
    * False for no DOCTYPE (root element or other content first), for a DOCTYPE with an internal
    * subset, for a DOCTYPE with no external identifier, and when `head` ends before the DOCTYPE
    * does (undecidable here; the mapper reports that case). The prologue is lexed as in
    * `internalSubset`: comments and processing instructions are skipped, quoted literals are
    * ignored.
    */
  def externalDoctypeWithoutSubset(head: Array[Byte]): Boolean =
    val t = new String(head, ISO_8859_1)
    var i = 0
    var result: Option[Boolean] = None
    while result.isEmpty do
      if i >= t.length then result = Some(false)
      else if t.startsWith("<?", i) then
        i = after(t, "?>", i + 2); if i < 0 then result = Some(false)
      else if t.startsWith("<!--", i) then
        i = after(t, "-->", i + 4); if i < 0 then result = Some(false)
      else if t.startsWith("<!DOCTYPE", i) then
        var j = i + 9
        var quote = 0.toChar
        val outside = new StringBuilder
        var done = false
        while !done do
          if j >= t.length then
            result = Some(false); done = true
          else
            val c = t.charAt(j)
            if quote != 0 then
              (if c == quote then quote = 0.toChar
            )
            else if c == '"' || c == '\'' then
              quote = c; outside.append(' ')
            else if c == '[' then
              result = Some(false); done = true
            else if c == '>' then
              val tokens = outside.toString.trim.split("\\s+").toVector.drop(1)
              result = Some(tokens.exists(k => k == "SYSTEM" || k == "PUBLIC")); done = true
            else outside.append(c)
            j += 1
      else if t.charAt(i) == '<' then result = Some(false)
      else i += 1
    result.get

  /** The internal subset of the DOCTYPE whose keyword ends at `from`. */
  private def doctype(
      t: String,
      head: Array[Byte],
      from: Int,
      charset: Charset,
      wholeFile: Boolean
  ): Either[String, String] =
    val tooShort =
      Left(s"internal DTD subset does not end within the first ${head.length} bytes")
    def endOfInput: Either[String, String] = if wholeFile then Right("") else tooShort
    // Name and external ID: up to `[` or `>` outside quoted literals.
    var i = from
    var quote = 0.toChar
    var open = -2
    while open == -2 do
      if i >= t.length then open = -1
      else
        val c = t.charAt(i)
        if quote != 0 then
          (if c == quote then quote = 0.toChar
        )
        else if c == '"' || c == '\'' then quote = c
        else if c == '[' then open = i
        else if c == '>' then open = -3
        i += 1
    if open == -3 then Right("")
    else if open < 0 then endOfInput
    else
      lexDtd(t, open + 1, stopAtBracket = true)._2 match
        case DtdEnd.Bracket(close) =>
          var j = close + 1
          while j < t.length && isSpace(t.charAt(j)) do j += 1
          if j >= t.length then endOfInput
          else if t.charAt(j) != '>' then
            Left(s"malformed DOCTYPE: ']' at byte $close is not followed by '>'")
          else
            DblpEncoding.decodeStrict(head, open + 1, close, charset).left.map(e =>
              s"internal DTD subset: $e"
            )
        case _ => endOfInput

  /** Internal-subset text re-declaring `decls`. */
  def subset(decls: Vector[(String, String)]): String =
    decls.map((n, v) => s"""<!ENTITY $n "$v">""").mkString("\n")
