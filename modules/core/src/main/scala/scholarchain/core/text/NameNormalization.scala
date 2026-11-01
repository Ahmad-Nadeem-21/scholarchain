package scholarchain.core.text

import java.text.Normalizer
import java.util.Locale

import scholarchain.core.model.SourceType

/** The name-normalization contract (Phase 9, step 9-0, decision D-02 Q1).
  *
  * The stored `AuthorMention.normalizedName` is computed once, at ingestion, by the Hadoop module's
  * `TextNorm` (algorithm `hadoop-normalize-v2`). The runtime must compute the SAME lookup key from
  * a researcher name typed in a question, or the by-normalized-name index finds nothing. This
  * object is that one shared definition, so both sides can call it. It reproduces the Hadoop
  * functions character for character (same steps, same tables, same regular expressions); the
  * golden corpus [[NameNormalizationGolden]] pins its outputs, and test-engineer pins it equal to
  * Hadoop's `TextNorm` across modules.
  *
  * It is a string canonicalization, not a match policy: it decides no identity.
  *
  * Algorithm (identical to `hadoop-normalize-v2`):
  *   1. Unicode NFKD.
  *   2. Remove default-ignorable characters (all Cf format characters, variation selectors, U+034F,
  *      Hangul fillers and the other listed code points). They are removed, not turned into breaks.
  *   3. Fold combining marks after Latin and Greek letters and after non-letters; keep marks after
  *      letters of every other script.
  *   4. Lower-case with the root locale.
  *   5. Fold letters NFKD does not decompose (`oe ae ss o l d d th i` and final sigma).
  *   6. Every run of characters that are not letters, marks or digits becomes one space; trim.
  *   7. Unicode NFC.
  *
  * Per source, the stored `normalizedName` is [[normalizedName]]: DBLP drops a trailing homonym
  * number first (`Pell Ruskin 0001` gives the key of `Pell Ruskin`); every other source normalizes
  * the raw name as is.
  *
  * Caveat: the result depends on the Unicode tables of the running JDK (`Character.getType`,
  * `Normalizer`, `UnicodeScript`). Producer and consumer must run on JDKs with the same Unicode
  * version for code points added recently; the golden corpus covers long-stable code points only.
  */
object NameNormalization:

  /** Version of this shared definition. A change to any output is a new version. */
  val normalizationVersion: String = "name-normalize-v1"

  /** The stored-record algorithm this object reproduces: the `policyVersion` Hadoop writes in the
    * provenance of every record whose `normalizedName` it computed. If Hadoop's version changes,
    * this object and [[normalizationVersion]] must change in the same step.
    */
  val storedPolicyVersion: String = "hadoop-normalize-v2"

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

  /** Scripts whose diacritics are folded in step 3. */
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

  /** Steps 1 to 7 (Hadoop `TextNorm.normalize`). Idempotent. */
  def normalizeText(s: String): String =
    val decomposed = Normalizer.normalize(s, Normalizer.Form.NFKD)
    val stripped = dropIgnorablesAndFoldedMarks(decomposed)
    val folded = stripped.toLowerCase(Locale.ROOT).flatMap(c => Fold.getOrElse(c, c.toString))
    val words = NonWord.replaceAllIn(folded, " ").trim
    Normalizer.normalize(words, Normalizer.Form.NFC)

  /** Collapses whitespace runs (Hadoop `TextNorm.collapseWhitespace`). */
  def collapseWhitespace(s: String): String = Spaces.replaceAllIn(s, " ").trim

  /** Drops a trailing DBLP homonym suffix (Hadoop `TextNorm.stripDblpHomonymSuffix`):
    * `Pell Ruskin 0001` gives `Pell Ruskin`. Only a run of whitespace followed by exactly four
    * ASCII digits at the very end is dropped.
    */
  def stripDblpHomonymSuffix(name: String): String = DblpHomonymSuffix.replaceFirstIn(name, "")

  /** The stored `normalizedName` of a mention whose `rawName` came from `source`. For DBLP the
    * homonym suffix is dropped first; for every other source the raw name is normalized as is.
    * `rawName` is the stored `AuthorMention.rawName` (or the name a user typed).
    */
  def normalizedName(source: SourceType, rawName: String): String = source match
    case SourceType.Dblp => normalizeText(stripDblpHomonymSuffix(rawName))
    case SourceType.OpenAlex | SourceType.Orcid | SourceType.Crossref |
        SourceType.SemanticScholar | SourceType.Scholarchain =>
      normalizeText(rawName)

  /** The lookup key for a name typed by a user, whose source is unknown: the non-DBLP form
    * (normalize only). A typed `Name 0001` keeps its digits; it is not a DBLP record.
    */
  def lookupKey(typedName: String): String = normalizeText(typedName)
