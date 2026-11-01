package scholarchain.rag.json

/** A strict JSON parser for model output. It exists because model output is untrusted and the
  * general parsers are lenient in ways that matter here: they keep the last of two equal keys, they
  * accept trailing text, and they accept non-standard numbers. This parser accepts exactly RFC 8259
  * JSON, and also refuses:
  *   - a duplicate key in one object (two answers to one field is ambiguity, not a choice);
  *   - text after the value (a second object, prose, a code fence);
  *   - nesting deeper than [[StrictJson.MaxDepth]];
  *   - a raw control character inside a string;
  *   - an unpaired surrogate (a string that cannot be encoded as UTF-8);
  *   - a number that is not finite as a double.
  *
  * It never repairs. A leading byte-order mark, a code fence or a comment is a parse error.
  */
object StrictJson:

  /** Why the text is not strict JSON. `offset` is the UTF-16 index where parsing stopped. */
  final case class ParseError(offset: Int, code: String, message: String)

  /** Deepest nesting accepted. A structural limit of the parser (stack safety), not a tunable
    * policy value: the schemas in `prompts/schemas/` nest four levels.
    */
  val MaxDepth: Int = 16

  def parse(text: String): Either[ParseError, ujson.Value] =
    if text == null then Left(ParseError(0, "not-json", "text is missing"))
    else
      val p = new Parser(text)
      try
        val v = p.value(0)
        p.skipWhitespace()
        if p.pos < text.length then
          Left(ParseError(p.pos, "trailing-text", "text after the JSON value"))
        else Right(v)
      catch case e: Failure => Left(ParseError(e.offset, e.code, e.getMessage))

  private final class Failure(val offset: Int, val code: String, message: String)
      extends RuntimeException(message, null, false, false)

  private final class Parser(s: String):
    var pos: Int = 0

    private def fail(code: String, message: String): Nothing =
      throw new Failure(pos, code, message)

    def skipWhitespace(): Unit =
      while pos < s.length && (s.charAt(pos) match
          case ' ' | '\t' | '\n' | '\r' => true
          case _ => false)
      do pos += 1

    private def expect(c: Char): Unit =
      if pos < s.length && s.charAt(pos) == c then pos += 1
      else fail("not-json", s"expected '$c'")

    def value(depth: Int): ujson.Value =
      if depth > MaxDepth then fail("too-deep", s"nesting is deeper than $MaxDepth")
      skipWhitespace()
      if pos >= s.length then fail("truncated", "the text ends before the value does")
      s.charAt(pos) match
        case '{' => obj(depth)
        case '[' => arr(depth)
        case '"' => ujson.Str(string())
        case 't' => literal("true", ujson.True)
        case 'f' => literal("false", ujson.False)
        case 'n' => literal("null", ujson.Null)
        case c if c == '-' || (c >= '0' && c <= '9') => number()
        case _ => fail("not-json", "not a JSON value")

    private def literal(word: String, v: ujson.Value): ujson.Value =
      if s.startsWith(word, pos) then
        pos += word.length
        v
      else if word.startsWith(s.substring(pos)) then
        fail("truncated", "the text ends inside a word")
      else fail("not-json", "not a JSON value")

    private def obj(depth: Int): ujson.Value =
      pos += 1
      val result = ujson.Obj()
      val fields = result.value
      skipWhitespace()
      if pos < s.length && s.charAt(pos) == '}' then
        pos += 1
        result
      else
        var more = true
        while more do
          skipWhitespace()
          if pos >= s.length then fail("truncated", "the text ends inside an object")
          if s.charAt(pos) != '"' then fail("not-json", "an object key must be a string")
          val key = string()
          if fields.contains(key) then fail("duplicate-key", "an object has the same key twice")
          skipWhitespace()
          expect(':')
          fields(key) = value(depth + 1)
          skipWhitespace()
          if pos >= s.length then fail("truncated", "the text ends inside an object")
          s.charAt(pos) match
            case ',' => pos += 1
            case '}' =>
              pos += 1
              more = false
            case _ => fail("not-json", "expected ',' or '}'")
        result

    private def arr(depth: Int): ujson.Value =
      pos += 1
      val result = ujson.Arr()
      val items = result.value
      skipWhitespace()
      if pos < s.length && s.charAt(pos) == ']' then
        pos += 1
        result
      else
        var more = true
        while more do
          items += value(depth + 1)
          skipWhitespace()
          if pos >= s.length then fail("truncated", "the text ends inside an array")
          s.charAt(pos) match
            case ',' => pos += 1
            case ']' =>
              pos += 1
              more = false
            case _ => fail("not-json", "expected ',' or ']'")
        result

    private def hex4(): Int =
      if pos + 4 > s.length then fail("truncated", "the text ends inside a \\u escape")
      var n = 0
      var i = 0
      while i < 4 do
        val d = Character.digit(s.charAt(pos + i), 16)
        if d < 0 then fail("not-json", "malformed \\u escape")
        n = n * 16 + d
        i += 1
      pos += 4
      n

    private def string(): String =
      expect('"')
      val sb = new StringBuilder
      var done = false
      while !done do
        if pos >= s.length then fail("truncated", "the text ends inside a string")
        val c = s.charAt(pos)
        if c == '"' then
          pos += 1
          done = true
        else if c < ' ' then fail("not-json", "a raw control character in a string")
        else if c == '\\' then
          pos += 1
          if pos >= s.length then fail("truncated", "the text ends inside an escape")
          s.charAt(pos) match
            case '"' => sb += '"'; pos += 1
            case '\\' => sb += '\\'; pos += 1
            case '/' => sb += '/'; pos += 1
            case 'b' => sb += '\b'; pos += 1
            case 'f' => sb += '\f'; pos += 1
            case 'n' => sb += '\n'; pos += 1
            case 'r' => sb += '\r'; pos += 1
            case 't' => sb += '\t'; pos += 1
            case 'u' =>
              pos += 1
              sb += hex4().toChar
            case _ => fail("not-json", "unknown escape")
        else
          sb += c
          pos += 1
      val out = sb.toString
      var i = 0
      while i < out.length do
        val ch = out.charAt(i)
        if Character.isHighSurrogate(ch) then
          if i + 1 < out.length && Character.isLowSurrogate(out.charAt(i + 1)) then i += 2
          else fail("not-json", "an unpaired surrogate in a string")
        else if Character.isLowSurrogate(ch) then
          fail("not-json", "an unpaired surrogate in a string")
        else i += 1
      out

    private def number(): ujson.Value =
      val start = pos
      if s.charAt(pos) == '-' then pos += 1
      if pos >= s.length then fail("truncated", "the text ends inside a number")
      if s.charAt(pos) == '0' then pos += 1
      else if s.charAt(pos) >= '1' && s.charAt(pos) <= '9' then digits()
      else fail("not-json", "malformed number")
      if pos < s.length && s.charAt(pos) == '.' then
        pos += 1
        if pos >= s.length || !isDigit(s.charAt(pos)) then fail("not-json", "malformed number")
        digits()
      if pos < s.length && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E') then
        pos += 1
        if pos < s.length && (s.charAt(pos) == '+' || s.charAt(pos) == '-') then pos += 1
        if pos >= s.length || !isDigit(s.charAt(pos)) then fail("not-json", "malformed number")
        digits()
      val d = s.substring(start, pos).toDouble
      if d.isNaN || d.isInfinite then fail("not-json", "number is not finite")
      ujson.Num(d)

    private def isDigit(c: Char): Boolean = c >= '0' && c <= '9'

    private def digits(): Unit =
      while pos < s.length && isDigit(s.charAt(pos)) do pos += 1
end StrictJson
