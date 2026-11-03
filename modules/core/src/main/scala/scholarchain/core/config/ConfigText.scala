package scholarchain.core.config

/** Character hygiene for configuration values (Phase 7, D-06 a, review N1).
  *
  * A configuration value is never cleaned of invisible characters: a value that contains a
  * forbidden character anywhere is rejected with a ConfigError naming the key. The only
  * normalization applied to a value is removal of leading and trailing ASCII space (U+0020), in
  * every layer (reference, file, environment).
  *
  * Forbidden code points (Java `Character.getType` of the code point):
  *
  *   - `CONTROL` (Cc): U+0000..U+001F and U+007F..U+009F, so TAB, LF, CR, ESC, DEL, and C1 controls
  *     such as U+0085 (NEXT LINE);
  *   - `FORMAT` (Cf): for example U+00AD (soft hyphen), U+200B..U+200F (zero-width space, joiners,
  *     directional marks), U+202A..U+202E and U+2066..U+2069 (bidirectional embeddings, overrides,
  *     and isolates), U+2060..U+2064, U+FEFF (byte-order mark), and the tag characters;
  *   - `LINE_SEPARATOR` (Zl, U+2028) and `PARAGRAPH_SEPARATOR` (Zp, U+2029);
  *   - `SPACE_SEPARATOR` (Zs) other than U+0020: U+00A0, U+1680, U+2000..U+200A, U+202F, U+205F,
  *     U+3000 (they look like a space but are not removed by the U+0020 normalization);
  *   - `SURROGATE` (Cs): an unpaired UTF-16 surrogate;
  *   - `PRIVATE_USE` (Co);
  *   - `UNASSIGNED` (Cn), including the noncharacters U+FFFE and U+FFFF.
  *
  * Everything else (printable ASCII, letters, digits, marks, symbols, punctuation in any script)
  * passes this check; each typed key then applies its own format rule (see Settings). Numeric keys,
  * for example, accept ASCII digits only (Phase 7 D-09, Q1).
  *
  * Known gap, accepted by the human (Phase 7 D-09, review n3): default-ignorable code points whose
  * general category is not listed above, such as U+034F, the Hangul fillers, the variation
  * selectors, U+17B4 and U+17B5, and U+180B..U+180D and U+180F (categories Mn or Lo), pass this
  * check although they render blank; only free-text keys such as `models.*` can carry them.
  *
  * Error messages never echo a raw configuration value or environment value (Phase 11 D-C4): a
  * secret pasted into the wrong variable must not reach a log. They name the key and the reason.
  * Only origins that were read successfully, such as a configuration file path, are shown, and then
  * through `label`.
  */
object ConfigText:

  /** True when code point `cp` may not appear in a configuration value. */
  def isForbidden(cp: Int): Boolean = category(cp).isDefined

  /** Name of the forbidden class of `cp`, or None when `cp` is allowed. */
  def category(cp: Int): Option[String] =
    Character.getType(cp).toByte match
      case Character.CONTROL => Some("control character")
      case Character.FORMAT => Some("format character")
      case Character.LINE_SEPARATOR => Some("line separator")
      case Character.PARAGRAPH_SEPARATOR => Some("paragraph separator")
      case Character.SPACE_SEPARATOR if cp != ' ' => Some("non-ASCII space")
      case Character.SURROGATE => Some("unpaired surrogate")
      case Character.PRIVATE_USE => Some("private-use character")
      case Character.UNASSIGNED => Some("unassigned code point")
      case _ => None

  /** (UTF-16 index, code point) of the first forbidden code point in `s`, if any. */
  def firstForbidden(s: String): Option[(Int, Int)] =
    var i = 0
    while i < s.length do
      val cp = s.codePointAt(i)
      if isForbidden(cp) then return Some(i -> cp)
      i += Character.charCount(cp)
    None

  /** Removes leading and trailing U+0020 only. Tabs and every other character are kept. */
  def stripSpaces(s: String): String =
    var a = 0
    var b = s.length
    while a < b && s.charAt(a) == ' ' do a += 1
    while b > a && s.charAt(b - 1) == ' ' do b -= 1
    s.substring(a, b)

  /** `s` in double quotes, safe to print: printable ASCII is kept except `"` and `\` (escaped as
    * `\"` and `\\`); every other UTF-16 unit is written as `\uXXXX` (uppercase hex).
    */
  def escape(s: String): String =
    val sb = new StringBuilder("\"")
    s.foreach { c =>
      if c == '"' then sb ++= "\\\""
      else if c == '\\' then sb ++= "\\\\"
      else if c >= 0x20 && c <= 0x7e then sb += c
      else sb ++= f"\\u${c.toInt}%04X"
    }
    sb += '"'
    sb.toString

  /** `s` unchanged when every UTF-16 unit is printable ASCII (U+0020..U+007E), otherwise
    * `escape(s)`. For labels shown in error keys and messages, such as a configuration file path:
    * ordinary labels stay readable, and a label with any other character is shown only escaped.
    */
  def label(s: String): String =
    if s.forall(c => c >= 0x20 && c <= 0x7e) then s else escape(s)

  /** U+XXXX notation for a code point. */
  def codePointName(cp: Int): String = f"U+$cp%04X"

  /** Checks `raw` and strips surrounding U+0020. Left is an error message (without the key) that
    * shows the value only in escaped form.
    */
  def clean(raw: String): Either[String, String] =
    firstForbidden(raw) match
      case Some((i, cp)) =>
        Left(
          s"value contains a forbidden ${category(cp).getOrElse("character")} " +
            s"${codePointName(cp)} at index $i"
        )
      case None => Right(stripSpaces(raw))
