package scholarchain.er.normalize

import java.text.Normalizer
import java.util.Locale

import scholarchain.core.ids.{ResearcherId, WorkId, WorkNamespace}

/** A parsed, normalized person name. `tokens` are er-normalize-v1 text tokens in given-then-family
  * order; the last token is the family name, the others are given names or initials.
  */
final case class PersonName(tokens: Vector[String]):
  def isEmpty: Boolean = tokens.isEmpty
  def surname: Option[String] = tokens.lastOption
  def givenNames: Vector[String] = if tokens.size <= 1 then Vector.empty else tokens.init
  def initials: Vector[Char] = givenNames.flatMap(_.headOption)
  def full: String = tokens.mkString(" ")

  /** `<surname>|<first initial>`, the ER author key used for coauthor overlap; None without a
    * given-name token.
    */
  def surnameInitialKey: Option[String] =
    for s <- surname; i <- initials.headOption yield s"$s|$i"

/** Normalization `er-normalize-v1` and `er-normalize-v2`.
  *
  * Text (`text`) is the ratified Phase 4 algorithm `hadoop-normalize-v2`, re-implemented here
  * because entity resolution must not link Hadoop code (CLAUDE.md boundary rule 2):
  *   1. Unicode NFKD.
  *   2. Remove default-ignorable code points (format characters, variation selectors, U+034F,
  *      Hangul fillers).
  *   3. Fold Latin and Greek diacritics (and marks on non-letters); keep marks after letters of any
  *      other script, so Cyrillic `й`/`ё` and Devanagari vowel signs stay distinct (human-approved
  *      decision, Phase 4 repair-02).
  *   4. Lower-case with the root locale.
  *   5. Fold `œ ae ß ø ł đ ð þ ı` and final sigma `ς`→`σ` (Phase 4 repair-03).
  *   6. Every run of characters that are not letters, kept marks, or digits becomes one space;
  *      trim.
  *   7. NFC.
  * ER tests pin this equivalence on the ratified Phase 4 literals.
  *
  * Divergences from hadoop-normalize-v2, all applied BEFORE the shared text algorithm and only in
  * ER feature computation (records keep their Hadoop `normalizedName`/`normalizedTitle`):
  *   - Titles (`title`): markup tags (`<i>`, `<sub>`, `<jats:italic>`, ...) are removed before
  *     normalization. v2 would turn `<i>x</i>` into the stray tokens `i x i`. Justification: title
  *     markup differs across sources for the same work (DBLP `i`/`sup`/`sub`, Crossref JATS).
  *   - Names (`name`): a trailing DBLP homonym suffix (` 0001`) is dropped (as Hadoop does for the
  *     comparable name); a single-comma `Family, Given` form is reordered to `Given Family`; a
  *     trailing generational suffix token (`jr`, `sr`, `ii`, `iii`, `iv`) is dropped.
  *   - Identifiers: DOI, arXiv, and ORCID accept more resolver-URL forms than core (for example
  *     `doi.org/...` without a scheme, `arxiv.org/abs/...`, scheme-less `orcid.org/...`) and
  *     percent-decoding in DOIs; the result must then pass the core normalizer unchanged, so every
  *     normalized value is a core-valid value.
  *
  * `er-normalize-v2` = v1 plus one rule: a DataCite arXiv DOI `10.48550/arXiv.<id>` (any resolver
  * form) identifies the arXiv preprint `<id>`, so it is classified as arXiv, never as a DOI
  * (`classifyLink(url, arxivDoiAsArxiv = true)`, `workDoi`). Under v1 it stayed a DOI, which let a
  * record carrying both a journal DOI and the arXiv DOI agree "on DOI" with the preprint.
  */
object ErNormalize:
  /** Current normalizer version (v2). v1 behavior is selected by `arxivDoiAsArxiv = false`. */
  val Version: String = scholarchain.er.ErVersions.Normalizer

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
  private val Markup = """<[^<>]{0,200}>""".r
  private val DblpHomonymSuffix = """\s+[0-9]{4}$""".r

  /** True when a DBLP author string carries a DBLP homonym number (` 0001`): by DBLP's own
    * convention such a string names exactly one disambiguated person.
    */
  def hasDblpHomonymNumber(raw: String): Boolean =
    Option(raw).exists(r => DblpHomonymSuffix.findFirstIn(r.trim).isDefined)
  private val GenerationalSuffix = Set("jr", "sr", "ii", "iii", "iv")

  private def isDefaultIgnorable(cp: Int): Boolean =
    Character.getType(cp) == Character.FORMAT ||
      cp == 0x034f || cp == 0x115f || cp == 0x1160 || (cp >= 0x17b4 && cp <= 0x17b5) ||
      (cp >= 0x180b && cp <= 0x180f) || cp == 0x3164 || (cp >= 0xfe00 && cp <= 0xfe0f) ||
      cp == 0xffa0 || (cp >= 0xe0100 && cp <= 0xe01ef)

  private def isMark(cp: Int): Boolean =
    val t = Character.getType(cp)
    t == Character.NON_SPACING_MARK || t == Character.COMBINING_SPACING_MARK ||
    t == Character.ENCLOSING_MARK

  private val FoldedMarkScripts: Set[Character.UnicodeScript] =
    Set(Character.UnicodeScript.LATIN, Character.UnicodeScript.GREEK)

  private def dropIgnorablesAndFoldedMarks(s: String): String =
    val sb = new java.lang.StringBuilder(s.length)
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

  /** The shared text algorithm (identical to hadoop-normalize-v2). Idempotent. */
  def text(s: String): String =
    if s == null then ""
    else
      val decomposed = Normalizer.normalize(s, Normalizer.Form.NFKD)
      val stripped = dropIgnorablesAndFoldedMarks(decomposed)
      val folded = stripped.toLowerCase(Locale.ROOT).flatMap(c => Fold.getOrElse(c, c.toString))
      Normalizer.normalize(NonWord.replaceAllIn(folded, " ").trim, Normalizer.Form.NFC)

  /** Title normalization: markup removed, then `text`. */
  def title(s: String): String = if s == null then "" else text(Markup.replaceAllIn(s, " "))

  def tokens(s: String): Vector[String] = s.split(' ').toVector.filter(_.nonEmpty)

  /** Person-name normalization (see the object comment). */
  def name(raw: String): PersonName =
    if raw == null then PersonName(Vector.empty)
    else
      val noSuffix = DblpHomonymSuffix.replaceFirstIn(raw.trim, "")
      val reordered = noSuffix.split(",", -1).toVector match
        case Vector(family, givenPart) if family.trim.nonEmpty && givenPart.trim.nonEmpty =>
          val g = text(givenPart)
          if GenerationalSuffix(g) then family else s"$givenPart $family"
        case _ => noSuffix
      val ts = tokens(text(reordered))
      PersonName(if ts.size > 1 && GenerationalSuffix(ts.last) then ts.init else ts)

  // ------------------------------------------------------------------ identifiers

  private val DoiPrefixes = Vector(
    "https://dx.doi.org/",
    "http://dx.doi.org/",
    "https://www.doi.org/",
    "http://www.doi.org/",
    "https://doi.org/",
    "http://doi.org/",
    "dx.doi.org/",
    "doi.org/",
    "doi:"
  )

  private def stripPrefixIgnoreCase(s: String, prefixes: Seq[String]): String =
    prefixes.find(p => s.regionMatches(true, 0, p, 0, p.length)).fold(s)(p => s.drop(p.length))

  /** Decodes `%XX` escapes (UTF-8); leaves malformed escapes untouched. `+` stays `+`. */
  def percentDecode(s: String): String =
    if !s.contains('%') then s
    else
      val out = new java.io.ByteArrayOutputStream()
      var i = 0
      while i < s.length do
        val c = s.charAt(i)
        if c == '%' && i + 2 < s.length &&
          Character.digit(s.charAt(i + 1), 16) >= 0 && Character.digit(s.charAt(i + 2), 16) >= 0
        then
          out.write(Integer.parseInt(s.substring(i + 1, i + 3), 16))
          i += 3
        else
          out.write(String.valueOf(c).getBytes(java.nio.charset.StandardCharsets.UTF_8))
          i += 1
      new String(out.toByteArray, java.nio.charset.StandardCharsets.UTF_8)

  /** Normalized DOI (`10.<registrant>/<suffix>`, lower case) or None. */
  def doi(raw: String): Option[String] =
    Option(raw).map(_.trim).filter(_.nonEmpty).flatMap { t =>
      val stripped = stripPrefixIgnoreCase(t, DoiPrefixes).trim
      WorkId.normalizeDoi(percentDecode(stripped)).toOption
    }

  /** Normalized arXiv ID (version suffix dropped) or None. */
  def arxiv(raw: String): Option[String] =
    Option(raw).map(_.trim).filter(_.nonEmpty).flatMap { t =>
      val noUrl = stripPrefixIgnoreCase(
        t,
        Vector(
          "https://arxiv.org/abs/",
          "http://arxiv.org/abs/",
          "https://arxiv.org/pdf/",
          "http://arxiv.org/pdf/",
          "arxiv.org/abs/",
          "arxiv.org/pdf/"
        )
      )
      val noPdf = if noUrl.toLowerCase(Locale.ROOT).endsWith(".pdf") then noUrl.dropRight(4)
      else noUrl
      WorkId.normalize(WorkNamespace.Arxiv, noPdf).toOption
    }

  /** Normalized, check-character-valid ORCID iD or None. Accepts bare iDs, `orcid.org/<iD>` with or
    * without scheme, and `orcid:` prefixes.
    */
  def orcid(raw: String): Option[String] =
    Option(raw).map(_.trim).filter(_.nonEmpty).flatMap { t =>
      val s = stripPrefixIgnoreCase(
        t,
        Vector("https://orcid.org/", "http://orcid.org/", "orcid.org/", "orcid:")
      )
      ResearcherId.normalizeOrcid(s).toOption
    }

  /** Normalized OpenAlex work ID (`W<digits>`) or None. */
  def openAlexWork(raw: String): Option[String] =
    Option(raw).flatMap(r => WorkId.normalize(WorkNamespace.OpenAlex, r).toOption)

  /** Normalized OpenAlex author ID (`A<digits>`) or None. */
  def openAlexAuthor(raw: String): Option[String] =
    Option(raw).flatMap(r => ResearcherId.fromOpenAlex(r).toOption.map(_.stripPrefix("openalex:")))

  private val S2Id = "^[A-Za-z0-9]+$".r

  /** Semantic Scholar paper or author ID: alphanumeric; a URL contributes its last path segment. */
  def semanticScholar(raw: String): Option[String] =
    Option(raw).map(_.trim).filter(_.nonEmpty).flatMap { t =>
      val last =
        if t.contains("semanticscholar.org/") then t.stripSuffix("/").split('/').last else t
      Option.when(S2Id.matches(last))(last)
    }

  /** DBLP record key or None (no whitespace). */
  def dblpKey(raw: String): Option[String] =
    Option(raw).flatMap(r => WorkId.normalize(WorkNamespace.Dblp, r).toOption)

  /** DBLP person key: the DBLP author string including any homonym suffix, whitespace collapsed.
    * Kept case-sensitive and unfolded: DBLP distinguishes persons by this exact string.
    */
  def dblpPerson(raw: String): Option[String] =
    Option(raw).map(_.trim.replaceAll("\\s+", " ")).filter(s =>
      s.nonEmpty && !s.exists(Character.isISOControl)
    )

  /** Code hosts whose URLs identify a source repository as `<host>/<owner>/<repo>`. */
  val RepositoryHosts: Set[String] =
    Set("github.com", "gitlab.com", "bitbucket.org", "codeberg.org")

  /** Repository URL normalized to `<host>/<owner>/<repo>` (lower case, no `www.`, no `.git`, no
    * query or fragment), or None when the URL is not a repository on a known code host.
    */
  def repositoryUrl(raw: String): Option[String] =
    Option(raw).map(_.trim).filter(_.nonEmpty).flatMap { t =>
      val noScheme = t.replaceFirst("(?i)^(https?|git)://", "").replaceFirst("(?i)^git@", "")
      val cut = noScheme.takeWhile(c => c != '?' && c != '#')
      val parts = cut.replace(':', '/').split('/').toVector.filter(_.nonEmpty)
      parts match
        case host +: owner +: repo +: _ =>
          val h = host.toLowerCase(Locale.ROOT).stripPrefix("www.")
          val r = repo.toLowerCase(Locale.ROOT).stripSuffix(".git")
          Option.when(RepositoryHosts(h) && owner.nonEmpty && r.nonEmpty)(
            s"$h/${owner.toLowerCase(Locale.ROOT)}/$r"
          )
        case _ => None
    }

  /** What an electronic-edition link or URL identifies. */
  enum LinkKind:
    case Doi(value: String)
    case Arxiv(value: String)
    case Repository(value: String)
    case Other

  /** er-normalize-v1 link classification (an arXiv DOI stays a DOI). */
  def classifyLink(url: String): LinkKind = classifyLink(url, arxivDoiAsArxiv = false)

  /** Link classification; with `arxivDoiAsArxiv` (er-normalize-v2) an arXiv DOI is arXiv. */
  def classifyLink(url: String, arxivDoiAsArxiv: Boolean): LinkKind =
    val t = Option(url).map(_.trim).getOrElse("")
    val lower = t.toLowerCase(Locale.ROOT)
    if lower.contains("doi.org/") then
      doi(t).fold(LinkKind.Other)(d => workDoi(d, arxivDoiAsArxiv))
    else if lower.contains("arxiv.org/") then arxiv(t).fold(LinkKind.Other)(LinkKind.Arxiv(_))
    else repositoryUrl(t).fold(LinkKind.Other)(LinkKind.Repository(_))

  /** DataCite registrant prefix of arXiv DOIs (normalized DOIs are lower case). */
  val ArxivDoiPrefix: String = "10.48550/arxiv."

  /** The arXiv ID named by a normalized arXiv DOI (`10.48550/arxiv.<id>`), or None. */
  def arxivFromDoi(normalizedDoi: String): Option[String] =
    Option(normalizedDoi).filter(_.startsWith(ArxivDoiPrefix))
      .flatMap(d => arxiv(d.substring(ArxivDoiPrefix.length)))

  /** What a normalized DOI identifies: arXiv (v2 rule, for an arXiv DOI) or a DOI. */
  def workDoi(normalizedDoi: String, arxivDoiAsArxiv: Boolean): LinkKind =
    if arxivDoiAsArxiv then
      arxivFromDoi(normalizedDoi).fold(LinkKind.Doi(normalizedDoi))(LinkKind.Arxiv(_))
    else LinkKind.Doi(normalizedDoi)
