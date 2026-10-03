package scholarchain.hadoop.common

import java.text.Normalizer
import java.util.Locale

/** Mechanical text normalization used to fill the core `normalizedName` and `normalizedTitle`
  * fields. It is a string canonicalization, not a match policy: it decides no identity.
  *
  * Algorithm `hadoop-normalize-v2` (recorded in `provenance.policyVersion` of every record this
  * module derives; a change to the algorithm is a new version). v2 replaced v1 in Phase 4
  * repair-02:
  *   1. Unicode NFKD.
  *   2. Remove default-ignorable characters (format characters such as U+200B ZERO WIDTH SPACE,
  *      U+200C/U+200D joiners, U+2060 WORD JOINER, U+FEFF, U+00AD SOFT HYPHEN, bidi marks;
  *      variation selectors; U+034F; Hangul fillers). They are removed, not turned into token
  *      breaks.
  *   3. Latin and Greek diacritics are folded; other scripts keep their marks. Human-approved
  *      decision (Phase 4, repair-02). A combining mark is removed when its base character is a
  *      Latin-script letter (`é`→`e`, `ü`→`u`, `Å`→`A`) or a Greek-script letter (tonos and
  *      dialytika: `ώ`→`ω`, `ϊ`→`ι`, `ΐ`→`ι`), and also when its base is not a letter at all (a
  *      digit, punctuation, a space, or nothing): a mark on a digit is removed too. Marks are kept
  *      only after letters of all other scripts, because they carry the spelling there: Cyrillic
  *      `й` and `ё` stay distinct from `и` and `е`; Devanagari vowel signs and virama keep `कोमल`
  *      distinct from `कमल`.
  *   4. Lower-case with the root locale.
  *   5. Fold letters that NFKD does not decompose: `œ`→`oe`, `æ`→`ae`, `ß`→`ss`, `ø`→`o`, `ł`→`l`,
  *      `đ`→`d`, `ð`→`d`, `þ`→`th`, `ı`→`i`, and Greek final sigma `ς`→`σ`. Folding after
  *      lower-casing makes capital sharp s (U+1E9E, lower-cased to `ß`) and `ß` both become `ss`.
  *      Final sigma: Human-approved decision (Phase 4, repair-03); the version stays
  *      `hadoop-normalize-v2` because no v2 output has been accepted or published. Java lower-cases
  *      `Σ` to `ς` or `σ` by its context (Unicode Final_Sigma), so `Γ.Σ.` and `Γ. Σ.` differed;
  *      after the fold every sigma is `σ`, whatever the spacing or case (`ΠΑΠΑΔΟΠΟΥΛΟΣ` and
  *      `Παπαδόπουλος` both give `παπαδοπουλοσ`).
  *   6. Every run of characters that are not Unicode letters, kept combining marks, or digits
  *      becomes one space; trim.
  *   7. Unicode NFC, so kept marks are recomposed (`й` stays one character; Hangul jamo become
  *      syllables).
  *
  * normalize(normalize(x)) == normalize(x): NFKD of the NFC output gives back the step-6 output, on
  * which steps 2 to 6 change nothing.
  */
object TextNorm:
  val Version = "hadoop-normalize-v2"

  private val Fold: Map[Char, String] = Map(
    'œ' -> "oe",
    'æ' -> "ae",
    'ß' -> "ss",
    'ø' -> "o",
    'ł' -> "l",
    'đ' -> "d",
    'ð' -> "d",
    'þ' -> "th",
    'ı' -> "i",
    'ς' -> "σ"
  )

  private val NonWord = """[^\p{L}\p{M}\p{N}]+""".r
  private val Spaces = """\s+""".r
  private val DblpHomonymSuffix = """\s+[0-9]{4}$""".r

  /** Default-ignorable code points (Unicode DerivedCoreProperties, Default_Ignorable_Code_Point)
    * that can occur in names and titles: all format characters (Cf) plus the non-Cf ones listed.
    */
  def isDefaultIgnorable(cp: Int): Boolean =
    Character.getType(cp) == Character.FORMAT ||
      cp == 0x034f || cp == 0x115f || cp == 0x1160 || (cp >= 0x17b4 && cp <= 0x17b5) ||
      (cp >= 0x180b && cp <= 0x180f) || cp == 0x3164 || (cp >= 0xfe00 && cp <= 0xfe0f) ||
      cp == 0xffa0 || (cp >= 0xe0100 && cp <= 0xe01ef)

  private def isMark(cp: Int): Boolean =
    val t = Character.getType(cp)
    t == Character.NON_SPACING_MARK || t == Character.COMBINING_SPACING_MARK ||
    t == Character.ENCLOSING_MARK

  /** Scripts whose diacritics are folded in step 3. Human-approved decision (Phase 4, repair-02).
    */
  private val FoldedMarkScripts: Set[Character.UnicodeScript] =
    Set(Character.UnicodeScript.LATIN, Character.UnicodeScript.GREEK)

  /** Steps 2 and 3 on an NFKD string. */
  private def dropIgnorablesAndFoldedMarks(s: String): String =
    val sb = new java.lang.StringBuilder(s.length)
    // Whether marks at the current position are kept: true only after a letter of a script other
    // than Latin or Greek (and the marks that follow it).
    var keepMarks = false
    var i = 0
    while i < s.length do
      val cp = s.codePointAt(i)
      i += Character.charCount(cp)
      if isDefaultIgnorable(cp) then ()
      else if isMark(cp) then
        if keepMarks then sb.appendCodePoint(cp)
      else
        keepMarks = Character.isLetter(cp) && !FoldedMarkScripts(Character.UnicodeScript.of(cp))
        sb.appendCodePoint(cp)
    sb.toString

  def normalize(s: String): String =
    val decomposed = Normalizer.normalize(s, Normalizer.Form.NFKD)
    val stripped = dropIgnorablesAndFoldedMarks(decomposed)
    val folded = stripped.toLowerCase(Locale.ROOT).flatMap(c => Fold.getOrElse(c, c.toString))
    val words = NonWord.replaceAllIn(folded, " ").trim
    Normalizer.normalize(words, Normalizer.Form.NFC)

  /** Collapses whitespace runs (including line breaks inside multi-line XML titles). */
  def collapseWhitespace(s: String): String = Spaces.replaceAllIn(s, " ").trim

  /** Drops a trailing DBLP homonym suffix (`Pell Ruskin 0001` → `Pell Ruskin`). The suffix stays in
    * `sourceAuthorId`; only the comparable name loses it. The convention is UNVERIFIED against the
    * DBLP DTD (datasets/schemas/dblp-xml.md).
    */
  def stripDblpHomonymSuffix(name: String): String = DblpHomonymSuffix.replaceFirstIn(name, "")
