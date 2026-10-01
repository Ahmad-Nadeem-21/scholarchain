package scholarchain.core.config

/** Reader for the strict YAML subset used by ScholarChain configuration files.
  *
  * The project pins no YAML or HOCON library for `core`, so configuration files use a small,
  * strictly checked subset of YAML that any YAML parser reads the same way:
  *
  *   - block mappings only, indented with spaces (no tabs); keys match `[a-z][a-z0-9_]*`;
  *   - scalar values: plain, single-quoted (`''` escape), or double-quoted (`\"` and `\\` escapes);
  *   - `null`, `~`, or an empty value with no nested keys means "not set";
  *   - `#` comments (at line start, or after whitespace outside quotes).
  *
  * Everything else is rejected with a line number: sequences, flow collections, anchors, aliases,
  * tags, block scalars, document markers, duplicate keys, and inconsistent indentation. The result
  * is a flat list of dotted keys (`storage.raw_bucket`) with optional string values.
  */
object YamlSubset:
  private val KeyLine = "^([a-z][a-z0-9_]*):(?:[ ]+(.*))?$".r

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

    def fail(line: Int, m: String): Unit = errors += ConfigError(s"$origin:$line", m)

    val lines = text.split("\n", -1).map(_.stripSuffix("\r"))
    lines.zipWithIndex.foreach { (raw, i) =>
      val lineNo = i + 1
      val leading = raw.takeWhile(c => c == ' ' || c == '\t')
      val content = stripComment(raw)
      if leading.contains('\t') && content.trim.nonEmpty then fail(lineNo, "tab in indentation")
      else if content.trim.nonEmpty then
        val indent = leading.length
        val rest = content.trim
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
              else if value == null || value.trim.isEmpty then pending = Some(Pending(full, indent))
              else
                scalar(value.trim) match
                  case Right(v) => out += (full -> v)
                  case Left(m) => fail(lineNo, s"key '$full': $m")
          case _ =>
            fail(lineNo, s"unsupported syntax (only 'key: scalar' mappings are allowed): '$rest'")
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
          case o => return Left(s"unsupported escape '\\$o'")
        i += 2
      else if c == '"' then return Left("unescaped quote in double-quoted string")
      else
        sb += c
        i += 1
    Right(sb.toString)
