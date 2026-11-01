package scholarchain.rag.prompt

import java.text.Normalizer

/** How untrusted text enters a prompt. User questions, and later any retrieved title, abstract or
  * chunk, are placed in a prompt only as ONE JSON string literal produced by [[jsonStringLiteral]].
  *
  * The literal is safe to put between fixed delimiter lines because it can contain none of the
  * characters a delimiter, a new instruction line, or a hidden control sequence needs:
  *   - no raw quote or backslash (so the literal cannot be closed early);
  *   - no `<` or `>`, and no character that folds to one (NFKC) or looks like an angle bracket, so
  *     the text can never spell the closing delimiter `<<<QUESTION_DATA_END>>>`;
  *   - no control character (C0, DEL, C1), no line or paragraph separator (U+2028, U+2029, which
  *     some tools treat as line breaks although JSON allows them), no format character (bidi marks,
  *     zero-width characters), no private-use, unassigned or unpaired-surrogate code point.
  * Each escaped character is written as a `\uXXXX` escape (one per UTF-16 unit), or as the short
  * escape for quote, backslash and the five common controls. Ordinary letters, digits and
  * punctuation, including non-ASCII letters, stay readable. The result is a single physical line.
  *
  * This is neutralization of the delimiter channel, not a claim that the model will obey: the
  * system prompt tells the model that the block is data, and everything the model returns is
  * validated by the planner regardless of what the block said.
  */
object PromptEscaping:

  /** Angle-bracket look-alikes that NFKC does not fold to `<` or `>`. */
  private val AngleLookAlikes: Set[Int] =
    Set(0xab, 0xbb, 0x2039, 0x203a, 0x2329, 0x232a, 0x27e8, 0x27e9, 0x3008, 0x3009)

  private val EscapedTypes: Set[Int] = Set(
    Character.FORMAT.toInt,
    Character.PRIVATE_USE.toInt,
    Character.SURROGATE.toInt,
    Character.UNASSIGNED.toInt,
    Character.LINE_SEPARATOR.toInt,
    Character.PARAGRAPH_SEPARATOR.toInt
  )

  private def foldsToAngle(cp: Int): Boolean =
    cp > 0x7f && {
      val folded = Normalizer.normalize(new String(Character.toChars(cp)), Normalizer.Form.NFKC)
      folded.indexOf('<') >= 0 || folded.indexOf('>') >= 0
    }

  private def mustEscape(cp: Int): Boolean =
    cp == 0x22 || cp == 0x5c || cp == 0x3c || cp == 0x3e ||
      cp < 0x20 || (cp >= 0x7f && cp <= 0x9f) || cp == 0x2028 || cp == 0x2029 ||
      AngleLookAlikes.contains(cp) || EscapedTypes.contains(Character.getType(cp)) ||
      foldsToAngle(cp)

  private def unit(sb: StringBuilder, c: Char): Unit =
    sb ++= "\\u"
    sb ++= f"${c.toInt}%04x"

  /** The text as one JSON string literal, quotes included. A null text is the empty literal. */
  def jsonStringLiteral(text: String): String =
    val s = if text == null then "" else text
    val sb = new StringBuilder(s.length + 2)
    sb += '"'
    var i = 0
    while i < s.length do
      val cp = s.codePointAt(i)
      val n = Character.charCount(cp)
      // an unpaired surrogate reads back as itself, as one code unit
      val lone = n == 1 && Character.isSurrogate(s.charAt(i))
      if lone then unit(sb, s.charAt(i))
      else if mustEscape(cp) then
        if cp == 0x22 then sb ++= "\\\""
        else if cp == 0x5c then sb ++= "\\\\"
        else if cp == 0x0a then sb ++= "\\n"
        else if cp == 0x0d then sb ++= "\\r"
        else if cp == 0x09 then sb ++= "\\t"
        else if cp == 0x08 then sb ++= "\\b"
        else if cp == 0x0c then sb ++= "\\f"
        else (0 until n).foreach(k => unit(sb, s.charAt(i + k)))
      else sb ++= s.substring(i, i + n)
      i += n
    sb += '"'
    sb.toString
end PromptEscaping
