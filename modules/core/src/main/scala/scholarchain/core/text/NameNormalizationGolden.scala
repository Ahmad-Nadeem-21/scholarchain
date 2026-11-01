package scholarchain.core.text

/** Golden corpus for [[NameNormalization]] (Phase 9, step 9-0, decision D-02 Q1).
  *
  * Every expected value was computed by running the Hadoop module's `TextNorm` (algorithm
  * `hadoop-normalize-v2`) on the input, not by running [[NameNormalization]]: DBLP expectations are
  * `TextNorm.normalize(TextNorm.stripDblpHomonymSuffix(raw))` (the call in `DblpNormalizer`), and
  * every other source's expectation is `TextNorm.normalize(raw)` (the call in `SourceNormalizers`).
  * The cross-module equality pin (core against Hadoop, owner: test-engineer) can import [[cases]]
  * and compare both sides on every row.
  *
  * The source is ASCII. Every non-ASCII, invisible, or control code point is written as a
  * backslash, `u`, and four hex digits inside an ordinary string (a doubled backslash in the Scala
  * source), and [[decode]] turns those sequences into the characters. They are not Scala unicode
  * escapes on purpose: the project formatter rewrites a real unicode escape into the literal
  * character, which would hide invisible code points from a reviewer. Supplementary code points are
  * written as two surrogate escapes.
  *
  * It lives in `main` (not in test resources) so that the cross-module tests can import it without
  * a test-to-test dependency; it carries no behaviour. A row is stable: changing an expected value
  * means changing the normalization, which needs a new [[NameNormalization.normalizationVersion]].
  *
  * @param raw
  *   the raw author name as stored in `AuthorMention.rawName`
  * @param dblp
  *   the stored `normalizedName` when the source is DBLP
  * @param other
  *   the stored `normalizedName` for every other source
  */
final case class NameGolden(raw: String, dblp: String, other: String)

object NameNormalizationGolden:
  private val Escape = """\\u([0-9A-Fa-f]{4})""".r

  /** Expands each backslash-`u`-four-hex sequence into that UTF-16 code unit. */
  def decode(s: String): String =
    Escape.replaceAllIn(
      s,
      m =>
        java.util.regex.Matcher.quoteReplacement(Integer.parseInt(m.group(1), 16).toChar.toString)
    )

  private def g(raw: String, dblp: String, other: String): NameGolden =
    NameGolden(decode(raw), decode(dblp), decode(other))

  /** Rows in a fixed order. Grouped: DBLP homonym suffixes, whitespace and ASCII, Latin letters and
    * diacritics, compatibility forms, default-ignorables and bidi marks, punctuation, Greek,
    * Cyrillic and Indic scripts that keep their marks, CJK and Hangul.
    */
  val cases: Vector[NameGolden] = Vector(
    // DBLP homonym suffixes (DBLP drops a trailing four-digit number; other sources keep it).
    g("Pell Ruskin 0001", "pell ruskin", "pell ruskin 0001"),
    g("Pell Ruskin 0012", "pell ruskin", "pell ruskin 0012"),
    g("Pell Ruskin", "pell ruskin", "pell ruskin"),
    g("Pell Ruskin 12345", "pell ruskin 12345", "pell ruskin 12345"),
    g("Pell Ruskin 001", "pell ruskin 001", "pell ruskin 001"),
    g("Pell Ruskin  0002", "pell ruskin", "pell ruskin 0002"),
    g("Pell Ruskin\\u00A00003", "pell ruskin 0003", "pell ruskin 0003"),
    g("Pell Ruskin\t0004", "pell ruskin", "pell ruskin 0004"),
    g("0001", "0001", "0001"),
    g(" 0001", "", "0001"),
    g("Jos\\u00E9 Garc\\u00EDa 0002", "jose garcia", "jose garcia 0002"),
    // ASCII, case, and whitespace.
    g("Alda Quorvane", "alda quorvane", "alda quorvane"),
    g("ALDA   QUORVANE", "alda quorvane", "alda quorvane"),
    g("  leading and trailing  ", "leading and trailing", "leading and trailing"),
    g("", "", ""),
    g("   ", "", ""),
    g("\t\n", "", ""),
    g("Alda\nQuorvane", "alda quorvane", "alda quorvane"),
    g("Alda\\u2028Quorvane", "alda quorvane", "alda quorvane"),
    g("Alda\\u00A0Quorvane", "alda quorvane", "alda quorvane"),
    // Latin letters and diacritics (precomposed and decomposed).
    g("Zo\\u00EB \\u00C5ngstr\\u00F6m-V\\u0153l", "zoe angstrom voel", "zoe angstrom voel"),
    g("Z\\u0153 Stra\\u00DFe", "zoe strasse", "zoe strasse"),
    g("\\u1E9E", "ss", "ss"),
    g("\\u00D8rsted", "orsted", "orsted"),
    g("\\u0141ukasz", "lukasz", "lukasz"),
    g("\\u0111or\\u0111e \\u00F0 \\u00FE\\u00F3r", "dorde d thor", "dorde d thor"),
    g("\\u0131stanbul", "istanbul", "istanbul"),
    g("\\u0130stanbul", "istanbul", "istanbul"),
    g("\\u00C6var", "aevar", "aevar"),
    g("Jose\\u0301 Garci\\u0301a", "jose garcia", "jose garcia"),
    g("Nguy\\u1EC5n V\\u0103n \\u0110\\u1EE9c", "nguyen van duc", "nguyen van duc"),
    g("Mar\\u00EDa-Jos\\u00E9 \\u00D1and\\u00FA", "maria jose nandu", "maria jose nandu"),
    g("\\u00E9\\u0301", "e", "e"),
    g("1\\u0301a", "1a", "1a"),
    // NFKC and NFKD compatibility forms.
    g("\\uFB01nd", "find", "find"),
    g("\\uFF21\\uFF4C\\uFF44\\uFF41 \\uFF31", "alda q", "alda q"),
    g("x\\u00B2 \\u2460", "x2 1", "x2 1"),
    g("\\u2126 \\u212B", "\\u03C9 a", "\\u03C9 a"),
    g("\\uD835\\uDC00lda", "alda", "alda"),
    // Default-ignorable characters and bidi marks are removed, not turned into spaces.
    g("Al\\u200Bda", "alda", "alda"),
    g("Al\\u200Cda\\u200D", "alda", "alda"),
    g("\\uFEFFAlda", "alda", "alda"),
    g("Al\\u00ADda", "alda", "alda"),
    g("\\u2060Alda\\u2060", "alda", "alda"),
    g("Al\\uFE0Fda", "alda", "alda"),
    g("Al\\u034Fda", "alda", "alda"),
    g(
      "\\u200F\\u0623\\u062D\\u0645\\u062F\\u200E",
      "\\u0623\\u062D\\u0645\\u062F",
      "\\u0623\\u062D\\u0645\\u062F"
    ),
    g("\\u202EAlda\\u202C", "alda", "alda"),
    // Punctuation and symbols become single spaces.
    g("O'Brien-Smith, J.", "o brien smith j", "o brien smith j"),
    g("Smith, John", "smith john", "smith john"),
    g("A.B. Cooper", "a b cooper", "a b cooper"),
    g("Alda \\uD83D\\uDE00 Quorvane", "alda quorvane", "alda quorvane"),
    // Greek: tonos and dialytika folded, every sigma becomes the medial sigma.
    g(
      "\\u03A0\\u03B1\\u03C0\\u03B1\\u03B4\\u03CC\\u03C0\\u03BF\\u03C5\\u03BB\\u03BF\\u03C2",
      "\\u03C0\\u03B1\\u03C0\\u03B1\\u03B4\\u03BF\\u03C0\\u03BF\\u03C5\\u03BB\\u03BF\\u03C3",
      "\\u03C0\\u03B1\\u03C0\\u03B1\\u03B4\\u03BF\\u03C0\\u03BF\\u03C5\\u03BB\\u03BF\\u03C3"
    ),
    g(
      "\\u03A0\\u0391\\u03A0\\u0391\\u0394\\u039F\\u03A0\\u039F\\u03A5\\u039B\\u039F\\u03A3",
      "\\u03C0\\u03B1\\u03C0\\u03B1\\u03B4\\u03BF\\u03C0\\u03BF\\u03C5\\u03BB\\u03BF\\u03C3",
      "\\u03C0\\u03B1\\u03C0\\u03B1\\u03B4\\u03BF\\u03C0\\u03BF\\u03C5\\u03BB\\u03BF\\u03C3"
    ),
    g("\\u0393.\\u03A3.", "\\u03B3 \\u03C3", "\\u03B3 \\u03C3"),
    g("\\u0393. \\u03A3.", "\\u03B3 \\u03C3", "\\u03B3 \\u03C3"),
    g("\\u03CE \\u03CA \\u0390", "\\u03C9 \\u03B9 \\u03B9", "\\u03C9 \\u03B9 \\u03B9"),
    // Cyrillic and Devanagari keep their marks (they carry the spelling).
    g(
      "\\u0419\\u043E\\u0441\\u0438\\u0444",
      "\\u0439\\u043E\\u0441\\u0438\\u0444",
      "\\u0439\\u043E\\u0441\\u0438\\u0444"
    ),
    g(
      "\\u0415\\u043B\\u0435\\u043D\\u0430 \\u0401\\u043B\\u043A\\u0438\\u043D",
      "\\u0435\\u043B\\u0435\\u043D\\u0430 \\u0451\\u043B\\u043A\\u0438\\u043D",
      "\\u0435\\u043B\\u0435\\u043D\\u0430 \\u0451\\u043B\\u043A\\u0438\\u043D"
    ),
    g("\\u0418\\u0306", "\\u0439", "\\u0439"),
    g(
      "\\u0915\\u094B\\u092E\\u0932",
      "\\u0915\\u094B\\u092E\\u0932",
      "\\u0915\\u094B\\u092E\\u0932"
    ),
    g("\\u0915\\u092E\\u0932", "\\u0915\\u092E\\u0932", "\\u0915\\u092E\\u0932"),
    // CJK and Hangul (jamo are recomposed into syllables by the final NFC).
    g("\\u5F20\\u4F1F", "\\u5F20\\u4F1F", "\\u5F20\\u4F1F"),
    g(
      "\\u7530\\u4E2D \\u592A\\u90CE",
      "\\u7530\\u4E2D \\u592A\\u90CE",
      "\\u7530\\u4E2D \\u592A\\u90CE"
    ),
    g("\\u1112\\u1161\\u11AB", "\\uD55C", "\\uD55C"),
    g("\\uD55C\\uAE00", "\\uD55C\\uAE00", "\\uD55C\\uAE00")
  )
