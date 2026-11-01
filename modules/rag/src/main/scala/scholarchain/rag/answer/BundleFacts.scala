package scholarchain.rag.answer

import scala.util.Try

import scholarchain.core.ids.ContentHash
import scholarchain.core.model.{EvidenceBundle, EvidenceItem}

/** What the displayed answer may take from the bundle the model was shown: stored display names,
  * the low-confidence identities, and the stored summaries of semantic items. All of it is data
  * read from stored evidence by rag code, never model text (decision D-05). A stored item whose
  * text does not match its hash is not read.
  *
  * A stored display name is untrusted data too (a name field can hold an instruction), so it is
  * shown only when it has the shape of a short personal name (letters, marks, spaces, apostrophes,
  * dots and hyphens, at most [[BundleFacts.MaxNameChars]] characters); otherwise the researcher is
  * shown by ID alone.
  */
final class BundleFacts(val bundle: EvidenceBundle):
  import BundleFacts.*

  private def trusted(e: EvidenceItem): Boolean =
    e.text.forall(t => e.textHash.contains(ContentHash.of(t)))

  private def jsonOf(e: EvidenceItem): Option[ujson.Value] =
    if !trusted(e) || e.evidenceType.isSemantic then None
    else e.text.flatMap(t => Try(ujson.read(t)).toOption)

  /** Researcher ID to stored display name: from identity candidates and ranking rows. */
  val displayNames: Map[String, String] =
    bundle.graphEvidence.flatMap { e =>
      jsonOf(e).toVector.flatMap { j =>
        val cand = Try {
          val c = j.obj("candidate").obj
          (c("researcherId").str, c("displayName").str)
        }.toOption.toVector
        val rows = Try(j.obj("rows").arr.toVector.map { r =>
          (r.obj("researcherId").str, r.obj("displayName").str)
        }).getOrElse(Vector.empty)
        cand ++ rows
      }
    }.filter((id, name) => safe(id).isDefined && NamePattern.matches(name))
      .groupBy(_._1).view.mapValues(_.head._2).toMap

  /** Researchers whose identity the resolver accepted with low confidence. */
  val lowConfidence: Set[String] =
    bundle.graphEvidence.filter(Abstentions.isLowConfidenceIdentity).flatMap(_.subjectIds).toSet

  /** The stored summary text of a semantic item of the bundle, cleaned and cut to a bounded length,
    * or None when the item is not in the semantic list, has no text, or fails its hash.
    */
  def summaryOf(evidenceId: String): Option[String] =
    bundle.semanticContext.find(_.evidenceId == evidenceId).filter(trusted)
      .flatMap(_.text).map(cleanSummary).filter(_.nonEmpty)

  /** The researcher as shown: "Name (id)" when a stored name of a safe shape exists, else the ID.
    */
  def who(id: String): String =
    safe(id) match
      case None => "(unshown identifier)"
      case Some(i) => displayNames.get(id).fold(i)(n => s"$n ($i)")
end BundleFacts

object BundleFacts:
  val MaxNameChars: Int = 80
  val MaxSummaryChars: Int = 240

  private val SafeToken = "[A-Za-z0-9:_.\\-]{1,200}"
  private val NamePattern =
    s"[\\p{L}][\\p{L}\\p{M}'’.\\- ]{0,${MaxNameChars - 1}}".r

  /** The token if it is a plain identifier or number, else None. */
  def safe(s: String): Option[String] = Option.when(s != null && s.matches(SafeToken))(s)

  /** Quote characters (typographic, guillemets, backquote) and the ASCII double quote; each becomes
    * the one safe form, an apostrophe.
    */
  private val QuoteLike: Set[Int] = Set(
    0x22,
    0x60,
    0x2018,
    0x2019,
    0x201a,
    0x201b,
    0x201c,
    0x201d,
    0x201e,
    0x201f,
    0xab,
    0xbb,
    0x2039,
    0x203a
  )

  /** Angle brackets and their look-alikes (the prompt delimiters are `<<<...>>>`) and square
    * brackets: each becomes a round bracket.
    */
  private val OpenLike: Set[Int] = Set('<'.toInt, '['.toInt, 0x2329, 0x27e8, 0x3008)
  private val CloseLike: Set[Int] = Set('>'.toInt, ']'.toInt, 0x232a, 0x27e9, 0x3009)

  /** Explicit invisible and direction-control characters (all format characters, `Cf`, are dropped
    * too): bidi marks and overrides, isolates, zero-width characters, the word joiner, the byte
    * order mark and the Arabic letter mark.
    */
  private val Invisible: Set[Int] = Set(
    0x200b,
    0x200c,
    0x200d,
    0x200e,
    0x200f,
    0x061c,
    0x2060,
    0xfeff,
    0x00ad
  ) ++ (0x202a to 0x202e) ++ (0x2066 to 0x2069)

  private val SpaceTypes: Set[Int] = Set(
    Character.CONTROL.toInt,
    Character.LINE_SEPARATOR.toInt,
    Character.PARAGRAPH_SEPARATOR.toInt,
    Character.SPACE_SEPARATOR.toInt,
    Character.PRIVATE_USE.toInt,
    Character.UNASSIGNED.toInt,
    Character.SURROGATE.toInt
  )

  /** Text for a labelled quote (review m2). The stored summary is retrieved data and must not be
    * able to look like a fact line, a template line, an evidence reference or a prompt delimiter.
    * In order:
    *   1. NFKC normalization (full-width and compatibility forms fold to their plain forms);
    *   2. format and direction characters are removed (bidi controls U+202A to U+202E, U+2066 to
    *      U+2069, U+200E, U+200F, U+061C, zero-width U+200B to U+200D, U+2060, U+FEFF and every
    *      other `Cf` character);
    *   3. ASCII and typographic quotes (U+2018 to U+201F, guillemets, backquote) become an
    *      apostrophe, so the text cannot close the quote it is shown in;
    *   4. square brackets and angle brackets (and look-alikes) become round brackets, so
    *      `[evidence: ...]` and `<<<...>>>` cannot appear;
    *   5. every colon becomes " -", so no "Name: ..." fact line and none of the template prefixes
    *      ("Withheld, not stated as fact:", "Limitation:", "Uncertainty:", "Missing evidence:",
    *      "Note:") can be spelled;
    *   6. control, separator, private-use, unassigned and lone surrogate characters become spaces,
    *      runs of spaces collapse;
    *   7. the length is cut.
    */
  def cleanSummary(s: String): String =
    val text = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC)
    val sb = new StringBuilder(text.length)
    text.codePoints.forEach { cp =>
      val t = Character.getType(cp)
      if Invisible.contains(cp) || t == Character.FORMAT.toInt then ()
      else if QuoteLike.contains(cp) then sb += '\''
      else if OpenLike.contains(cp) then sb += '('
      else if CloseLike.contains(cp) then sb += ')'
      else if cp == ':' then sb ++= " -"
      else if SpaceTypes.contains(t) then sb += ' '
      else sb.appendAll(Character.toChars(cp))
    }
    val flat = sb.toString.replaceAll(" +", " ").trim
    if flat.length > MaxSummaryChars then
      val cut = flat.take(MaxSummaryChars)
      // never end on half of a surrogate pair
      val whole = if cut.nonEmpty && Character.isHighSurrogate(cut.last) then cut.init else cut
      whole + "..."
    else flat

  val Empty: BundleFacts = new BundleFacts(
    EvidenceBundle(
      "evb:v1:" + "0" * 32,
      "q",
      Vector.empty,
      Vector.empty,
      Vector.empty,
      scholarchain.core.model.Provenance(
        scholarchain.core.model.SourceType.Scholarchain,
        "empty",
        "empty",
        "run:v1:" + "0" * 32,
        scholarchain.core.model.RecordKind.EvidenceBundle.current,
        None,
        None,
        None,
        None
      )
    )
  )
end BundleFacts
