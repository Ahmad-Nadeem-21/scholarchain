package scholarchain.core.config

/** Reader for the strict YAML subset used by ScholarChain configuration files.
  *
  * The project pins no YAML or HOCON library for `core`, so configuration files use a small,
  * strictly checked subset of YAML that any YAML parser reads the same way:
  *
  *   - block mappings only, indented with spaces (no tabs); keys match `[a-z][a-z0-9_]*`;
  *   - scalar values: plain, single-quoted (`''` escape), or double-quoted (`\"` and `\\` escapes);
  *   - `null`, `~`, or an empty value with no nested keys means "not set";
  *   - `#` comments (at line start, or after a space outside quotes).
  *
  * Only U+0020 spaces are removed around a line's content and a plain scalar. Every other
  * character, including tabs after the indentation and invisible or control characters, is kept in
  * the value (or makes the line a syntax error), so that ConfigText rejects it; nothing is silently
  * stripped. Comment text is not a value and is not checked.
  *
  * Everything else is rejected with a line number: sequences, flow collections, anchors, aliases,
  * tags, block scalars, document markers, duplicate keys, and inconsistent indentation. The result
  * is a flat list of dotted keys (`storage.raw_bucket`) with optional string values.
  */
object YamlSubset:
  // DOTALL: a value keeps every character, including U+0085, U+2028, U+2029, and CR, so that the
  // typed reader rejects it (ConfigText) instead of the line silently failing to match.
  private val KeyLine = "(?s)^([a-z][a-z0-9_]*):(?:[ ]+(.*))?$".r

  def parse(
      text: String,
      origin: String
  ): Either[Vector[ConfigError], Vector[(String, Option[String])]] =
    final case class Frame(indent: Int, prefix: String)
    final case class Pending(key: String, indent: Int)

    val errors = Vector.newBuilder[ConfigError]
    val out = Vector.newBuilder[(String, Option[String])]
    val seen = scala.collection.mutable.Set.empty[String]
    var stack = List(Frame(0, ""))
    var pending: Option[Pending] = None

    // The origin (for example a file path) is shown only as a ConfigText label (Phase 7 D-09, m2).
    val label = ConfigText.label(origin)
    def fail(line: Int, m: String): Unit = errors += ConfigError(s"$label:$line", m)

    val lines = text.split("\n", -1).map(_.stripSuffix("\r"))
    lines.zipWithIndex.foreach { (raw, i) =>
      val lineNo = i + 1
      val leading = raw.takeWhile(c => c == ' ' || c == '\t')
      val content = stripComment(raw)
      // Only U+0020 is removed around the content: any other character (tab after the
      // indentation, control, format, non-ASCII space) stays in the line and is rejected, either
      // here as syntax or by the typed reader as a forbidden value character (ConfigText).
      val rest = ConfigText.stripSpaces(content.drop(leading.length))
      if leading.contains('\t') && rest.nonEmpty then fail(lineNo, "tab in indentation")
      else if rest.nonEmpty then
        val indent = leading.length
        rest match
          case KeyLine(key, value) =>
            pending.foreach { p =>
              if indent > p.indent then stack = Frame(indent, p.key) :: stack
              else out += (p.key -> None)
            }
            pending = None
            while stack.head.indent > indent && stack.tail.nonEmpty do stack = stack.tail
            if stack.head.indent != indent then fail(lineNo, "inconsistent indentation")
            else
              val full = if stack.head.prefix.isEmpty then key else s"${stack.head.prefix}.$key"
              if !seen.add(full) then fail(lineNo, s"duplicate key '$full'")
              else if value == null || ConfigText.stripSpaces(value).isEmpty then
                pending = Some(Pending(full, indent))
              else
                scalar(ConfigText.stripSpaces(value)) match
                  case Right(v) => out += (full -> v)
                  case Left(m) => fail(lineNo, s"key '$full': $m")
          case _ =>
            fail(
              lineNo,
              "unsupported syntax (only 'key: scalar' mappings are allowed): " +
                ConfigText.escape(rest)
            )
    }
    pending.foreach(p => out += (p.key -> None))
    val es = errors.result()
    if es.isEmpty then Right(out.result()) else Left(es)

  /** Removes a `#` comment that starts the line or follows whitespace, outside quotes. */
  private def stripComment(line: String): String =
    var inSingle = false
    var inDouble = false
    var i = 0
    while i < line.length do
      val c = line.charAt(i)
      if inDouble then
        if c == '\\' then i += 1
        else if c == '"' then inDouble = false
      else if inSingle then
        if c == '\'' then inSingle = false
      else if c == '"' then inDouble = true
      else if c == '\'' then inSingle = true
      else if c == '#' && (i == 0 || line.charAt(i - 1) == ' ') then return line.substring(0, i)
      i += 1
    line

  private def scalar(v: String): Either[String, Option[String]] =
    if v == "null" || v == "~" then Right(None)
    else if v.startsWith("\"") then
      if v.length < 2 || !v.endsWith("\"") then Left("unterminated double-quoted string")
      else unescapeDouble(v.substring(1, v.length - 1)).map(Some(_))
    else if v.startsWith("'") then
      if v.length < 2 || !v.endsWith("'") then Left("unterminated single-quoted string")
      else
        val inner = v.substring(1, v.length - 1)
        if inner.replace("''", "").contains('\'') then
          Left("unescaped quote in single-quoted string")
        else Right(Some(inner.replace("''", "'")))
    else if "[{&*!|>%@`\"'".contains(v.head) then
      Left(s"unsupported YAML construct starting with '${v.head}'")
    else if v == "-" || v.startsWith("- ") then Left("sequences are not supported")
    else if v.contains(": ") || v.endsWith(":") then Left("ambiguous plain scalar; quote it")
    else Right(Some(v))

  private def unescapeDouble(s: String): Either[String, String] =
    val sb = new StringBuilder
    var i = 0
    while i < s.length do
      val c = s.charAt(i)
      if c == '\\' then
        if i + 1 >= s.length then return Left("dangling backslash")
        s.charAt(i + 1) match
          case '"' => sb += '"'
          case '\\' => sb += '\\'
          // The escaped character is shown only in escaped form (Phase 7 D-09, m2).
          case o =>
            return Left(
              s"unsupported escape: backslash followed by ${ConfigText.escape(o.toString)}"
            )
        i += 2
      else if c == '"' then return Left("unescaped quote in double-quoted string")
      else
        sb += c
        i += 1
    Right(sb.toString)
