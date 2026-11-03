package scholarchain.core.ids

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

import scholarchain.core.model.{
  EdgeType,
  EvidenceType,
  MatchCandidateType,
  RunManifest,
  SourceAuthorNamespace,
  SourceType,
  YearWindow
}

// Stable, deterministic, timestamp-independent identifiers.
//
// Hashed IDs have the form `<prefix>:v<N>:<32 lowercase hex>`, where `v<N>` is the ID-scheme
// version of that prefix. Every scheme is `v1` except researcher identities, which have the legacy
// `scr:v1:` and the current `scr:v2:` (Phase 6 repair-01; see ResearcherId). The hex is the first
// 128 bits of SHA-256 over a domain-separated, length-prefixed encoding of the inputs
// (Digest.fields), and each scheme version has its own hashing domain. No function here reads a
// clock, a random source, or the environment. A change to any formula is a new ID-scheme version
// (`v2`, `v3`, ...) with a new domain, never an edit of an existing version.

/** SHA-256 helpers and the canonical field encoding used by every hashed ID. */
object Digest:
  private val Hex = "0123456789abcdef".toCharArray

  def sha256Hex(bytes: Array[Byte]): String =
    val d = MessageDigest.getInstance("SHA-256").digest(bytes)
    val out = new Array[Char](d.length * 2)
    var i = 0
    while i < d.length do
      out(2 * i) = Hex((d(i) >> 4) & 0xf)
      out(2 * i + 1) = Hex(d(i) & 0xf)
      i += 1
    new String(out)

  /** Encoding: for the domain tag and then each field, `<UTF-8 byte length>:<UTF-8 bytes>;`. Length
    * prefixes make the encoding injective, so no field value can imitate a separator.
    */
  def encode(domain: String, fields: Seq[String]): Array[Byte] =
    val out = new java.io.ByteArrayOutputStream()
    (domain +: fields).foreach { f =>
      val b = f.getBytes(UTF_8)
      out.write(s"${b.length}:".getBytes(UTF_8))
      out.write(b)
      out.write(';')
    }
    out.toByteArray

  /** First 32 hex characters (128 bits) of SHA-256 over `encode(domain, fields)`. */
  def fields(domain: String, fields: Seq[String]): String =
    sha256Hex(encode(domain, fields)).take(32)

/** Content hashes: `sha256:<64 lowercase hex>` over the exact UTF-8 bytes of the text. No
  * normalization is applied; producers normalize before hashing when they need to.
  */
object ContentHash:
  private val Pattern = "^sha256:[0-9a-f]{64}$".r

  def of(text: String): String = "sha256:" + Digest.sha256Hex(text.getBytes(UTF_8))
  def isValid(s: String): Boolean = Pattern.matches(s)

/** Canonical ordering for undirected pairs: unsigned lexicographic order of UTF-8 bytes (equal to
  * Unicode code-point order and to Hadoop Text / Spark binary string order). A canonical pair
  * `(a, b)` has `a` strictly before `b`; equal members are a self-pair and are rejected.
  */
object CanonicalOrder:
  def compare(a: String, b: String): Int =
    val x = a.getBytes(UTF_8)
    val y = b.getBytes(UTF_8)
    val n = math.min(x.length, y.length)
    var i = 0
    while i < n do
      val c = (x(i) & 0xff) - (y(i) & 0xff)
      if c != 0 then return c
      i += 1
    x.length - y.length

  def isCanonical(a: String, b: String): Boolean = compare(a, b) < 0

  def pair(a: String, b: String): Either[String, (String, String)] =
    val c = compare(a, b)
    if c == 0 then Left(s"self-pair: both members are '$a'")
    else if c < 0 then Right((a, b))
    else Right((b, a))

/** Shared syntax rules for version tokens and ID shapes. */
object IdSyntax:
  private val VersionToken = "^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$".r
  private val Namespaced = "^[a-z][a-z0-9-]*:\\S+$".r

  def hashed(prefix: String): scala.util.matching.Regex = hashed(prefix, 1)

  /** `<prefix>:v<schemeVersion>:<32 lowercase hex>`: one ID scheme version of a hashed ID. */
  def hashed(prefix: String, schemeVersion: Int): scala.util.matching.Regex =
    s"^$prefix:v$schemeVersion:[0-9a-f]{32}$$".r

  /** Policy, schema-adjacent, prompt, model, and metric versions: 1-64 chars, no whitespace. */
  def isVersionToken(s: String): Boolean = s != null && VersionToken.matches(s)

  /** Generic `<namespace>:<value>` ID (venues, institutions, topics, components, snapshots). */
  def isNamespaced(s: String): Boolean = s != null && Namespaced.matches(s)

/** Work IDs: `<namespace>:<normalized authoritative source ID>` when the source supplies one,
  * otherwise the versioned fallback `scw:v1:<hex>`.
  */
enum WorkNamespace(val prefix: String):
  case Dblp extends WorkNamespace("dblp")
  case Doi extends WorkNamespace("doi")
  case Arxiv extends WorkNamespace("arxiv")
  case OpenAlex extends WorkNamespace("openalex")
  case SemanticScholar extends WorkNamespace("s2")

object WorkId:
  private val DoiPattern = "^10\\.[0-9]{4,9}/\\S+$".r
  private val OpenAlexWork = "^W[0-9]+$".r
  private val ArxivNew = "^[0-9]{4}\\.[0-9]{4,5}$".r
  private val ArxivOld = "^[a-z-]+(\\.[A-Z]{2})?/[0-9]{7}$".r
  private val S2 = "^[A-Za-z0-9]+$".r
  private val NoSpace = "^\\S+$".r
  private val Fallback = IdSyntax.hashed("scw")

  private val DoiPrefixes =
    Seq("https://doi.org/", "http://doi.org/", "https://dx.doi.org/", "http://dx.doi.org/", "doi:")

  private def stripPrefixIgnoreCase(s: String, prefixes: Seq[String]): String =
    prefixes.find(p => s.regionMatches(true, 0, p, 0, p.length)).fold(s)(p => s.drop(p.length))

  private def isEdgeSpace(c: Char): Boolean =
    c <= ' ' || Character.isWhitespace(c) || Character.isSpaceChar(c)

  /** Strips leading and trailing control, whitespace, and Unicode space-separator characters.
    * Interior characters are never touched.
    */
  private def stripEdgeSpace(s: String): String =
    var start = 0
    var end = s.length
    while start < end && isEdgeSpace(s.charAt(start)) do start += 1
    while end > start && isEdgeSpace(s.charAt(end - 1)) do end -= 1
    s.substring(start, end)

  /** Lower-cases ASCII A-Z only. DOI case-insensitivity covers ASCII letters; every other code
    * point is kept, so no non-ASCII letter (KELVIN SIGN, dotted capital I) folds onto ASCII.
    */
  private def asciiLower(s: String): String =
    val sb = new java.lang.StringBuilder(s.length)
    s.foreach(c => sb.append(if c >= 'A' && c <= 'Z' then (c + 32).toChar else c))
    sb.toString

  /** DOI normalization: strip edge whitespace and space separators, drop a resolver URL or `doi:`
    * prefix, lower-case ASCII letters only (DOIs are ASCII case-insensitive). Must then start with
    * `10.<registrant>/`.
    */
  def normalizeDoi(raw: String): Either[String, String] =
    val s = asciiLower(stripPrefixIgnoreCase(stripEdgeSpace(raw), DoiPrefixes))
    Either.cond(DoiPattern.matches(s), s, "malformed DOI: must be 10.<registrant>/<suffix>")

  def normalize(ns: WorkNamespace, raw: String): Either[String, String] =
    val t = raw.trim
    ns match
      case WorkNamespace.Doi => normalizeDoi(t)
      case WorkNamespace.OpenAlex =>
        val s =
          stripPrefixIgnoreCase(t, Seq("https://openalex.org/")).toUpperCase(java.util.Locale.ROOT)
        Either.cond(OpenAlexWork.matches(s), s, "malformed OpenAlex work ID")
      case WorkNamespace.Arxiv =>
        val s = stripPrefixIgnoreCase(t, Seq("arxiv:")).replaceFirst("v[0-9]+$", "")
        Either.cond(ArxivNew.matches(s) || ArxivOld.matches(s), s, "malformed arXiv ID")
      case WorkNamespace.SemanticScholar =>
        Either.cond(S2.matches(t), t, "malformed Semantic Scholar paper ID")
      case WorkNamespace.Dblp =>
        Either.cond(NoSpace.matches(t), t, "malformed DBLP key")

  /** `<namespace>:<normalized id>`, for example `dblp:journals/scsynth/QuorvaneTA19`. */
  def fromSource(ns: WorkNamespace, raw: String): Either[String, String] =
    normalize(ns, raw).map(id => s"${ns.prefix}:$id")

  /** Fallback when no authoritative source ID exists: hash of the normalized title, year (empty
    * when absent), the normalized author keys in source order, and the work-ID policy version.
    */
  def fallback(
      normalizedTitle: String,
      year: Option[Int],
      normalizedAuthorKeys: Vector[String],
      policyVersion: String
  ): Either[String, String] =
    if normalizedTitle.trim.isEmpty then Left("fallback work ID needs a normalized title")
    else if !IdSyntax.isVersionToken(policyVersion) then
      Left(s"malformed policy version '$policyVersion'")
    else
      val fs = Vector(policyVersion, normalizedTitle, year.fold("")(_.toString)) ++
        normalizedAuthorKeys
      Right("scw:v1:" + Digest.fields("scholarchain/work-fallback/v1", fs))

  def isValid(id: String): Boolean =
    if id == null then false
    else if Fallback.matches(id) then true
    else
      val i = id.indexOf(':')
      i > 0 && WorkNamespace.values.find(_.prefix == id.take(i)).exists { ns =>
        val rest = id.drop(i + 1)
        normalize(ns, rest) == Right(rest)
      }

/** Researcher IDs: a validated canonical external identifier (`orcid:<iD>` preferred, then
  * `openalex:A<digits>`), otherwise a versioned ScholarChain identity ID.
  *
  * ScholarChain identity schemes:
  *   - `scr:v2:<hex>` (current, Phase 6 repair-01, human-decided): anchored on ONE ResearcherAnchor
  *     (a source-native person key, or a mention ID as fallback). See ResearcherAnchor, `anchored`,
  *     `ofCluster`, and `unlinked`. Producers must use this scheme.
  *   - `scr:v1:<hex>` (legacy): hash over the sorted set of all anchor keys (`scholarchain`,
  *     `provisional`). Still syntax-valid so existing records stay readable; it must not be used
  *     for new identity clusters, because a v1 ID changes whenever the anchor set grows.
  *
  * The two schemes use different version tokens and hashing domains, so a v1 and a v2 ID can never
  * be equal or be mistaken for each other.
  *
  * Core checks syntax only. Deciding that an external identifier is *validated* for a researcher is
  * entity resolution's job.
  */
object ResearcherId:
  private val OrcidShape = "^[0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9X]$".r
  private val OpenAlexAuthor = "^A[0-9]+$".r
  private val Scr = IdSyntax.hashed("scr")
  private val ScrV2 = IdSyntax.hashed("scr", 2)

  /** Hashing domain of the `scr:v2:` scheme. */
  val AnchoredDomain: String = "scholarchain/researcher/v2"

  /** ORCID check character, ISO 7064 MOD 11-2 over the first 15 digits. The algorithm choice is not
    * yet confirmed against ORCID documentation (dataset-engineer note).
    */
  def orcidCheckChar(first15: String): Char =
    val total = first15.foldLeft(0)((t, c) => (t + (c - '0')) * 2)
    val r = (12 - total % 11) % 11
    if r == 10 then 'X' else ('0' + r).toChar

  def normalizeOrcid(raw: String): Either[String, String] =
    val s = raw.trim
      .replaceFirst("(?i)^https?://orcid\\.org/", "")
      .toUpperCase(java.util.Locale.ROOT)
    if !OrcidShape.matches(s) then Left(s"malformed ORCID iD '$raw'")
    else
      val digits = s.filter(_ != '-')
      Either.cond(
        orcidCheckChar(digits.take(15)) == digits.last,
        s,
        s"ORCID iD '$raw' fails the MOD 11-2 check character"
      )

  def fromOrcid(raw: String): Either[String, String] = normalizeOrcid(raw).map("orcid:" + _)

  def fromOpenAlex(raw: String): Either[String, String] =
    val s =
      raw.trim.replaceFirst("(?i)^https://openalex\\.org/", "").toUpperCase(java.util.Locale.ROOT)
    Either.cond(OpenAlexAuthor.matches(s), "openalex:" + s, s"malformed OpenAlex author ID '$raw'")

  /** LEGACY scheme `scr:v1:` (superseded by `ofCluster` / `anchored`, scheme v2). Hash of the
    * identity-policy version and the sorted, distinct anchor keys of the identity cluster (for
    * example `dblp-person:Pell Ruskin 0002`). The same anchor set under the same policy always gets
    * the same ID; a new policy version gives new IDs. Kept unchanged so v1 records and frozen
    * vectors stay valid.
    */
  def scholarchain(
      identityPolicyVersion: String,
      anchorKeys: Vector[String]
  ): Either[String, String] =
    val anchors =
      anchorKeys.map(_.trim).filter(_.nonEmpty).distinct.sortWith(CanonicalOrder.compare(_, _) < 0)
    if !IdSyntax.isVersionToken(identityPolicyVersion) then
      Left(s"malformed identity policy version '$identityPolicyVersion'")
    else if anchors.isEmpty then Left("ScholarChain identity ID needs at least one anchor key")
    else
      Right("scr:v1:" + Digest.fields(
        "scholarchain/researcher/v1",
        identityPolicyVersion +: anchors
      ))

  /** LEGACY scheme `scr:v1:` (superseded by `unlinked`, scheme v2). Provisional singleton identity
    * of one author mention: the ScholarChain identity whose only anchor key is the mention ID
    * (`scholarchain(policyVersion, Vector(mentionId))`). An UNRESOLVED mention is attributed to
    * this identity and never to an external or shared one. The mention ID itself is
    * MentionId.of(workId, position), so the identity derives from the mention alone.
    */
  def provisional(identityPolicyVersion: String, mentionId: String): Either[String, String] =
    if !MentionId.isValid(mentionId) then Left(s"malformed mention ID '$mentionId'")
    else scholarchain(identityPolicyVersion, Vector(mentionId))

  /** Scheme `scr:v2:`: `"scr:v2:" + Digest.fields("scholarchain/researcher/v2", Seq(identity policy
    * version, anchor.kind.wire, anchor.key))`. Rejects a malformed policy version and an anchor
    * whose key is not in its kind's normalized form (ResearcherAnchor.isValid).
    */
  def anchored(identityPolicyVersion: String, anchor: ResearcherAnchor): Either[String, String] =
    if !IdSyntax.isVersionToken(identityPolicyVersion) then
      Left(s"malformed identity policy version '$identityPolicyVersion'")
    else if anchor == null || !ResearcherAnchor.isValid(anchor) then
      Left(s"malformed researcher anchor '$anchor'")
    else
      Right("scr:v2:" + Digest.fields(
        AnchoredDomain,
        Seq(identityPolicyVersion, anchor.kind.wire, anchor.key)
      ))

  /** Scheme v2 ID of one identity cluster: `anchored(policy, ResearcherAnchor.choose(...))`.
    *
    * @param uncontestedPersonKeys
    *   the cluster's normalized person keys (ResearcherAnchor.personKey) MINUS every key that is
    *   contested in the run (ResearcherAnchor.contestedKeys). Passing a contested key breaks the
    *   no-collision guarantee.
    * @param mentionIds
    *   every mention ID in the cluster (at least one)
    */
  def ofCluster(
      identityPolicyVersion: String,
      uncontestedPersonKeys: Iterable[String],
      mentionIds: Iterable[String]
  ): Either[String, String] =
    ResearcherAnchor.choose(uncontestedPersonKeys, mentionIds)
      .flatMap(anchored(identityPolicyVersion, _))

  /** Scheme v2 identity of an unlinked author mention (in no ACCEPTED decision, for example
    * UNRESOLVED): `anchored(policy, ResearcherAnchor.mention(mentionId))`, whatever person key the
    * mention carries. It derives from the mention alone, so it is never shared with another mention
    * or cluster. Equal to `ofCluster(policy, keys, Vector(mentionId))` for any VALID person keys
    * (each one ResearcherAnchor.isPersonKey); a key that is not a normalized person key makes
    * `ofCluster` return Left instead.
    */
  def unlinked(identityPolicyVersion: String, mentionId: String): Either[String, String] =
    if !MentionId.isValid(mentionId) then Left(s"malformed mention ID '$mentionId'")
    else anchored(identityPolicyVersion, ResearcherAnchor.mention(mentionId))

  /** True for the mention's own singleton identity under either scheme (`provisional`, v1, or
    * `unlinked`, v2). Used by the UNRESOLVED-authorship rule.
    */
  def isOwnSingleton(identityPolicyVersion: String, mentionId: String, id: String): Boolean =
    id != null && (provisional(identityPolicyVersion, mentionId) == Right(id) ||
      unlinked(identityPolicyVersion, mentionId) == Right(id))

  /** True for a syntactically valid ScholarChain identity ID of scheme v2. */
  def isAnchored(id: String): Boolean = id != null && ScrV2.matches(id)

  def isValid(id: String): Boolean =
    if id == null then false
    else if Scr.matches(id) || ScrV2.matches(id) then true
    else if id.startsWith("orcid:") then normalizeOrcid(id.drop(6)) == Right(id.drop(6))
    else if id.startsWith("openalex:") then fromOpenAlex(id.drop(9)) == Right(id)
    else false

/** Author mention ID: hash of the work ID and the 1-based author position. */
object MentionId:
  private val Pattern = IdSyntax.hashed("mnt")

  def of(workId: String, position: Int): Either[String, String] =
    if !WorkId.isValid(workId) then Left(s"malformed work ID '$workId'")
    else if position < 1 then Left(s"author position must be >= 1, got $position")
    else Right("mnt:v1:" + Digest.fields("scholarchain/mention/v1", Seq(workId, position.toString)))

  def isValid(id: String): Boolean = id != null && Pattern.matches(id)

/** Venue IDs: `<namespace>:<normalized source venue ID>`. Venues without a source identifier get no
  * venue ID; their printed name stays in WorkRecord.venueName. There is no hashed fallback.
  *
  * Human-approved decision (Phase 4, repair-02): the two venue schemes are
  * `dblp-venue:<DBLP record key minus its last segment>` and `openalex:S<digits>`. The DBLP
  * stream-key assumption (see DblpStream) is still UNVERIFIED; dataset-engineer must confirm it.
  */
enum VenueNamespace(val prefix: String):
  /** DBLP stream key: a DBLP record key without its last segment (`journals/scsynth` for the key
    * `journals/scsynth/QuorvaneTA19`). That the key prefix identifies the venue stream is an
    * assumption recorded in Phase 4 repair-01 (UNVERIFIED against DBLP documentation).
    */
  case DblpStream extends VenueNamespace("dblp-venue")

  /** OpenAlex source: `S<digits>` (OpenAlex type letters keep it apart from works and authors). */
  case OpenAlex extends VenueNamespace("openalex")

object VenueId:
  private val OpenAlexSource = "^S[0-9]+$".r
  private val StreamKey = "^[^/\\s]+(/[^/\\s]+)*$".r

  def normalize(ns: VenueNamespace, raw: String): Either[String, String] =
    val t = raw.trim
    ns match
      case VenueNamespace.DblpStream =>
        Either.cond(StreamKey.matches(t), t, s"malformed DBLP stream key '$raw'")
      case VenueNamespace.OpenAlex =>
        val s =
          t.replaceFirst("(?i)^https://openalex\\.org/", "").toUpperCase(java.util.Locale.ROOT)
        Either.cond(OpenAlexSource.matches(s), s, s"malformed OpenAlex source ID '$raw'")

  /** `<namespace>:<normalized id>`, for example `openalex:S0000000001`. */
  def fromSource(ns: VenueNamespace, raw: String): Either[String, String] =
    normalize(ns, raw).map(id => s"${ns.prefix}:$id")

  /** DBLP venue ID from a DBLP record key: `dblp-venue:` plus the key without its last segment. A
    * key with fewer than two segments has no stream and is rejected.
    */
  def fromDblpKey(dblpKey: String): Either[String, String] =
    WorkId.normalize(WorkNamespace.Dblp, dblpKey).flatMap { k =>
      val segments = k.split("/", -1).toVector
      if segments.size < 2 || segments.exists(_.isEmpty) then
        Left(s"DBLP key '$dblpKey' has no venue stream prefix")
      else fromSource(VenueNamespace.DblpStream, segments.init.mkString("/"))
    }

  def isValid(id: String): Boolean =
    if id == null then false
    else
      val i = id.indexOf(':')
      i > 0 && VenueNamespace.values.find(_.prefix == id.take(i)).exists { ns =>
        val rest = id.drop(i + 1)
        normalize(ns, rest) == Right(rest)
      }

/** Source author profile keys: `<namespace prefix>:<normalized source-native author ID>`, for
  * example `openalex-author:A0000000001`, `s2-author:900000101`,
  * `orcid-record:0000-0000-0000-001X`, `dblp-person:Pell Ruskin 0002`. A profile key names a source
  * record about an author, never a canonical researcher. Its prefixes are
  * SourceAuthorNamespace.prefix.
  *
  * Human-approved decision (Phase 4, repair-02): the profile-key prefixes are `dblp-person`,
  * `openalex-author`, `s2-author`, and `orcid-record`.
  */
object SourceAuthorKey:
  private val S2Author = "^[A-Za-z0-9]+$".r

  def normalize(ns: SourceAuthorNamespace, raw: String): Either[String, String] =
    if raw == null then Left("source author ID is missing")
    else
      val t = raw.trim
      ns match
        case SourceAuthorNamespace.DblpPerson =>
          Either.cond(
            t.nonEmpty && !t.exists(Character.isISOControl),
            t,
            s"malformed DBLP person name '$raw'"
          )
        case SourceAuthorNamespace.OpenAlex =>
          ResearcherId.fromOpenAlex(t).map(_.stripPrefix("openalex:"))
        case SourceAuthorNamespace.SemanticScholar =>
          Either.cond(S2Author.matches(t), t, s"malformed Semantic Scholar author ID '$raw'")
        case SourceAuthorNamespace.Orcid => ResearcherId.normalizeOrcid(t)

  def of(ns: SourceAuthorNamespace, raw: String): Either[String, String] =
    normalize(ns, raw).map(id => s"${ns.prefix}:$id")

  def isValid(key: String): Boolean =
    if key == null then false
    else
      val i = key.indexOf(':')
      i > 0 && SourceAuthorNamespace.values.find(_.prefix == key.take(i)).exists { ns =>
        val rest = key.drop(i + 1)
        normalize(ns, rest) == Right(rest)
      }

/** Kind of a scheme-v2 researcher anchor. The wire value is hashed into the ID (domain separation
  * between a person key and a mention ID). Renaming a wire value is an ID-scheme change.
  */
enum AnchorKind(val wire: String):
  /** A source-native person key (`dblp-person:`, `openalex-author:`, `s2-author:`). */
  case PersonKey extends AnchorKind("person-key")

  /** A mention ID (`mnt:v1:`): fallback, and the identity of an unlinked mention. */
  case Mention extends AnchorKind("mention")

/** One input mention of the anchor rule: its ID, the source dataset of its work, and its
  * source-native author ID as carried on the core AuthorMention (`sourceAuthorId`).
  */
final case class AnchorMention(
    mentionId: String,
    sourceDataset: SourceType,
    sourceAuthorId: Option[String]
)

/** The single anchor a scheme-v2 researcher ID (`scr:v2:`) is derived from. */
final case class ResearcherAnchor(kind: AnchorKind, key: String)

/** Researcher anchor contract (Phase 6 repair-01; human decision: anchor on a source-native person
  * key that entity resolution vouches for, else on the smallest mention ID).
  *
  *   1. Eligible person keys. A mention's `sourceAuthorId`, read in the namespace of its work's
  *      source dataset: `dblp` → `dblp-person`, `openalex` → `openalex-author`, `semantic_scholar`
  *      → `s2-author`. No other source gives an anchor (Crossref mentions carry no author ID; ORCID
  *      iDs, the mention's `orcid` field, profile-asserted IDs, and Spark `externalIds` stay
  *      evidence and are never anchors).
  *   2. Normalization (`personKey`): Unicode NFC first, then per namespace. DBLP person: every run
  *      of Unicode white space (including NBSP) becomes one ASCII space, the ends are stripped,
  *      case and the homonym number (` 0001`) are kept, ISO control characters are rejected.
  *      OpenAlex and S2: the core SourceAuthorKey normalization (`A<digits>` upper-cased, URL
  *      prefix dropped; S2 ASCII alphanumeric). The key is written
  *      `<SourceAuthorNamespace.prefix>:<normalized id>`. A value that does not normalize is not a
  *      key (never guessed); it is simply not a candidate.
  *   3. Vouching and contested keys (`contestedKeys`). Entity resolution vouches for a key in a
  *      cluster by putting the key's mentions into that cluster (its ACCEPTED decisions). Only
  *      linked clusters (two or more distinct mentions) can anchor on a key. A key carried by
  *      mentions of two or more linked clusters of the same run is CONTESTED: entity resolution
  *      kept its mentions apart, so it does not name one person, and NO cluster anchors on it. This
  *      makes key anchors unique within a run, so two clusters can never receive the same
  *      researcher ID (no silent merge).
  *   4. Choice (`choose`). Among a linked cluster's uncontested keys: the namespace with the
  *      highest precedence present (`dblp-person` < `openalex-author` < `s2-author`, see
  *      `Precedence`), then the smallest key by CanonicalOrder within it. This is a pure function
  *      of the key SET: a cluster that gains mentions of keys it already has keeps its anchor. (A
  *      "most mentions" rule was rejected: its winner flips as counts change, which is exactly the
  *      instability being fixed.) DBLP first because DBLP is the primary corpus and its person keys
  *      are curated, homonym-numbered identities; OpenAlex and S2 author IDs are algorithmic
  *      clusters those sources merge and split more often.
  *   5. Fallback. A linked cluster with no uncontested key anchors on its smallest mention ID by
  *      CanonicalOrder. An unlinked mention (a cluster of exactly one mention) always anchors on
  *      its own mention ID, whatever key it carries: the UNRESOLVED-authorship rule allows only the
  *      mention's own singleton identity.
  *
  * Stability (documented limits): the ID of a linked cluster stays the same while its anchor stays
  * the same. It changes when (a) a key of higher precedence, or a smaller key of the same
  * namespace, joins the cluster; (b) its key becomes contested or uncontested; (c) a keyless
  * cluster gains a smaller mention ID; (d) an unlinked mention becomes linked to a keyed cluster;
  * (e) the source renames or merges the person key; or (f) the identity policy version changes.
  */
object ResearcherAnchor:
  /** Eligible namespaces in precedence order (index 0 is preferred). */
  val Precedence: Vector[SourceAuthorNamespace] = Vector(
    SourceAuthorNamespace.DblpPerson,
    SourceAuthorNamespace.OpenAlex,
    SourceAuthorNamespace.SemanticScholar
  )

  private val UnicodeSpace = "(?U)\\s+".r

  def mention(mentionId: String): ResearcherAnchor = ResearcherAnchor(AnchorKind.Mention, mentionId)

  /** The person-key namespace of a mention's `sourceAuthorId`, by its work's source dataset. */
  def namespaceOf(source: SourceType): Option[SourceAuthorNamespace] = source match
    case SourceType.Dblp => Some(SourceAuthorNamespace.DblpPerson)
    case SourceType.OpenAlex => Some(SourceAuthorNamespace.OpenAlex)
    case SourceType.SemanticScholar => Some(SourceAuthorNamespace.SemanticScholar)
    case _ => None

  /** True when `s` is well-formed UTF-16: every high surrogate is immediately followed by a low
    * surrogate, and every low surrogate immediately follows a high one. Only such strings encode to
    * UTF-8 injectively; an unpaired surrogate is replaced by `?` (Digest.encode, CanonicalOrder),
    * so two different keys could hash to the same ID (review-02 m7).
    */
  private def isWellFormedUtf16(s: String): Boolean =
    var i = 0
    var ok = true
    while ok && i < s.length do
      val c = s.charAt(i)
      if Character.isHighSurrogate(c) then
        if i + 1 < s.length && Character.isLowSurrogate(s.charAt(i + 1)) then i += 2
        else ok = false
      else if Character.isLowSurrogate(c) then ok = false
      else i += 1
    ok

  /** Normalized source-native id within an eligible namespace (rule 2). Left for a null value or
    * namespace, a namespace that is not in `Precedence`, a value that is not well-formed UTF-16 (an
    * unpaired surrogate; never repaired or replaced), and a value that does not normalize.
    */
  def normalizeId(ns: SourceAuthorNamespace, raw: String): Either[String, String] =
    if raw == null then Left("source author ID is missing")
    else if ns == null then Left("source author namespace is missing")
    else if !Precedence.contains(ns) then
      Left(s"namespace '${ns.prefix}' is not an anchor namespace")
    else if !isWellFormedUtf16(raw) then
      Left(s"source author ID is not well-formed UTF-16 (unpaired surrogate) in ${ns.prefix}")
    else
      val nfc = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFC)
      ns match
        case SourceAuthorNamespace.DblpPerson =>
          val s = UnicodeSpace.replaceAllIn(nfc, " ").strip()
          Either.cond(
            s.nonEmpty && !s.exists(Character.isISOControl),
            s,
            s"malformed DBLP person key '$raw'"
          )
        case other => SourceAuthorKey.normalize(other, nfc)

  /** Rules 1-2: `<prefix>:<normalized id>` for a mention's source-native author ID, or Left when
    * the source is missing (null), the source gives no anchor namespace, or the ID does not
    * normalize.
    */
  def personKey(source: SourceType, sourceAuthorId: String): Either[String, String] =
    if source == null then Left("source dataset is missing")
    else
      namespaceOf(source) match
        case None => Left(s"source '${source.wire}' gives no person-key anchor")
        case Some(ns) => normalizeId(ns, sourceAuthorId).map(id => s"${ns.prefix}:$id")

  /** Null-safe `personKey` over wire strings (for Spark column functions): None for a NULL or
    * unknown source, a NULL ID, or an ID that does not normalize.
    */
  def personKeyOrNone(sourceDatasetWire: String, sourceAuthorId: String): Option[String] =
    if sourceDatasetWire == null || sourceAuthorId == null then None
    else SourceType.parse(sourceDatasetWire).toOption.flatMap(personKey(_, sourceAuthorId).toOption)

  private def namespaceOfKey(key: String): Option[SourceAuthorNamespace] =
    if key == null then None
    else
      val i = key.indexOf(':')
      if i <= 0 then None else Precedence.find(_.prefix == key.take(i))

  /** True when `key` is a person key in normalized form (normalization is idempotent on it). */
  def isPersonKey(key: String): Boolean =
    namespaceOfKey(key).exists { ns =>
      val rest = key.drop(ns.prefix.length + 1)
      normalizeId(ns, rest) == Right(rest)
    }

  /** Precedence rank of a person key (0 is preferred); Int.MaxValue when it is not a person key. */
  def rank(key: String): Int =
    namespaceOfKey(key).map(Precedence.indexOf).getOrElse(Int.MaxValue)

  def isValid(a: ResearcherAnchor): Boolean =
    a != null && a.kind != null && (a.kind match
      case AnchorKind.PersonKey => isPersonKey(a.key)
      case AnchorKind.Mention => MentionId.isValid(a.key))

  private def smallest(xs: Iterable[String]): String =
    xs.reduce((a, b) => if CanonicalOrder.compare(a, b) <= 0 then a else b)

  /** The distinct mention IDs of one cluster. Left for a missing (null) collection, no mention ID,
    * or a null or malformed mention ID: these are caller errors, rejected rather than dropped.
    * `choose` and `contestedKeys` both classify clusters through this function, so they always
    * agree on which clusters are linked (`isLinked`).
    */
  private def clusterMentionIds(mentionIds: Iterable[String]): Either[String, Vector[String]] =
    if mentionIds == null then Left("mention ID collection is missing (null)")
    else
      val all = mentionIds.iterator.toVector
      if all.isEmpty then Left("researcher anchor needs at least one mention ID")
      else
        all.find(!MentionId.isValid(_)) match
          case Some(null) => Left("mention ID is missing (null)")
          case Some(bad) => Left(s"malformed mention ID '$bad'")
          case None => Right(all.distinct)

  /** Rule 3/5 boundary: a cluster is linked when it has two or more distinct mention IDs. */
  private def isLinked(distinctMentionIds: Vector[String]): Boolean = distinctMentionIds.size >= 2

  /** The distinct person keys passed to `choose`. Left for a missing (null) collection, a null key,
    * or a key that is not a normalized person key.
    */
  private def checkedPersonKeys(keys: Iterable[String]): Either[String, Vector[String]] =
    if keys == null then Left("person key collection is missing (null)")
    else
      val all = keys.iterator.toVector
      all.find(!isPersonKey(_)) match
        case Some(null) => Left("person key is missing (null)")
        case Some(bad) => Left(s"'$bad' is not a normalized person key")
        case None => Right(all.distinct)

  /** Rules 4-5 for one cluster. Input order and duplicates do not matter. Left when there is no
    * mention, a mention ID is null or malformed, a key is null or not a normalized person key, or
    * either collection is null (caller errors; nothing is dropped or defaulted).
    *
    * @param uncontestedPersonKeys
    *   the cluster's person keys minus the run's contested keys (see `contestedKeys`)
    * @param mentionIds
    *   every mention ID in the cluster
    */
  def choose(
      uncontestedPersonKeys: Iterable[String],
      mentionIds: Iterable[String]
  ): Either[String, ResearcherAnchor] =
    for
      ms <- clusterMentionIds(mentionIds)
      ks <- checkedPersonKeys(uncontestedPersonKeys)
    yield
      if !isLinked(ms) then mention(ms.head)
      else if ks.isEmpty then mention(smallest(ms))
      else
        val best = ks.map(rank).min
        ResearcherAnchor(AnchorKind.PersonKey, smallest(ks.filter(rank(_) == best)))

  /** One validated input mention. Left for a null mention, a null or malformed mention ID, a null
    * source dataset, or a null `sourceAuthorId` option (or `Some(null)`).
    */
  private def checkedMention(m: AnchorMention): Either[String, AnchorMention] =
    if m == null then Left("anchor mention is missing (null)")
    else if m.mentionId == null then Left("anchor mention has no mention ID (null)")
    else if !MentionId.isValid(m.mentionId) then Left(s"malformed mention ID '${m.mentionId}'")
    else if m.sourceDataset == null then
      Left(s"mention '${m.mentionId}' has no source dataset (null)")
    else if m.sourceAuthorId == null || m.sourceAuthorId.contains(null) then
      Left(s"mention '${m.mentionId}' has a null sourceAuthorId (use None for no ID)")
    else Right(m)

  /** One validated cluster with its distinct mention IDs. */
  private def checkedCluster(
      c: Iterable[AnchorMention]
  ): Either[String, (Vector[AnchorMention], Vector[String])] =
    if c == null then Left("cluster is missing (null)")
    else
      val ms = c.iterator.toVector
      ms.foldLeft[Either[String, Unit]](Right(()))((acc, m) =>
        acc.flatMap(_ => checkedMention(m).map(_ => ()))
      )
        .flatMap(_ => clusterMentionIds(ms.map(_.mentionId)))
        .map(ids => (ms, ids))

  /** Person keys of a validated cluster's mentions, in mention order (may repeat). Values that do
    * not normalize are not keys (rule 2).
    */
  private def mentionKeys(ms: Vector[AnchorMention]): Vector[String] =
    ms.flatMap(m => m.sourceAuthorId.flatMap(personKey(m.sourceDataset, _).toOption))

  /** Rule 3 with input checks: the person keys carried by mentions of two or more linked clusters
    * (clusters with at least two distinct mention IDs, exactly as `choose` classifies them). Left,
    * naming the cluster index, for a null collection, a null or empty cluster, or any mention that
    * `checkedMention` rejects. Mentions whose ID does not normalize to a key carry no key.
    */
  def contestedKeysChecked(
      clusters: Iterable[Iterable[AnchorMention]]
  ): Either[String, Set[String]] =
    if clusters == null then Left("cluster collection is missing (null)")
    else
      clusters.iterator.zipWithIndex
        .foldLeft[Either[String, Vector[String]]](Right(Vector.empty)) { case (acc, (c, i)) =>
          acc.flatMap { keys =>
            checkedCluster(c).left.map(e => s"cluster $i: $e").map { (ms, ids) =>
              // Each key counts once per cluster: mentions of one cluster that share a key (also
              // after normalization) do not contest it against themselves (review-02 m6).
              if isLinked(ids) then keys ++ mentionKeys(ms).distinct else keys
            }
          }
        }
        .map(_.groupBy(identity).collect { case (k, occurrences) if occurrences.size >= 2 => k }
          .toSet)

  /** Rule 3: `contestedKeysChecked` for callers that need a plain Set.
    *
    * Documented handling of malformed input (review-02 m8): a null collection, a null or empty
    * cluster, a null mention, a null or malformed mention ID, a null source dataset, or a null
    * `sourceAuthorId` option is a caller error. It is never dropped or defaulted: this function
    * throws IllegalArgumentException carrying the same message `contestedKeysChecked` returns as
    * Left (never a NullPointerException). Use `contestedKeysChecked` or `assign` to get an Either.
    */
  def contestedKeys(clusters: Iterable[Iterable[AnchorMention]]): Set[String] =
    contestedKeysChecked(clusters).fold(e => throw new IllegalArgumentException(e), identity)

  /** Reference implementation of the whole rule for one run, in input order: rules 1-5 over every
    * cluster. Left when the input is malformed (see `contestedKeysChecked`: null collection,
    * cluster, mention, mention ID, or source dataset), a mention ID appears in two clusters, or any
    * cluster is invalid. Never throws on such input. Distributed producers (Spark) must give the
    * same anchors as this function.
    */
  def assign(clusters: Vector[Vector[AnchorMention]]): Either[String, Vector[ResearcherAnchor]] =
    contestedKeysChecked(clusters).flatMap { contested =>
      val owners =
        clusters.zipWithIndex.flatMap((c, i) => c.map(_.mentionId).distinct.map(_ -> i))
      owners.groupBy(_._1).find(_._2.size > 1) match
        case Some((m, _)) => Left(s"mention '$m' appears in more than one cluster")
        case None =>
          val out = Vector.newBuilder[ResearcherAnchor]
          clusters.foldLeft[Either[String, Unit]](Right(())) { (acc, c) =>
            acc.flatMap { _ =>
              choose(mentionKeys(c).filterNot(contested), c.map(_.mentionId)).map { a =>
                out += a
                ()
              }
            }
          }.map(_ => out.result())
    }

/** Match candidate ID: hash of the candidate type, the canonically ordered pair, the blocking
  * family and key, and the feature version. Argument order of the pair does not matter; a self-pair
  * is rejected. The same pair found in two blocks gets two candidate IDs (one per block);
  * consolidation by pair is the consumer's choice.
  */
object MatchCandidateId:
  private val Pattern = IdSyntax.hashed("mc")

  def memberValid(candidateType: MatchCandidateType, id: String): Boolean =
    candidateType match
      case MatchCandidateType.WorkWork => WorkId.isValid(id)
      case MatchCandidateType.MentionMention => MentionId.isValid(id)

  def of(
      candidateType: MatchCandidateType,
      id1: String,
      id2: String,
      blockingFamily: String,
      blockingKey: String,
      featureVersion: String
  ): Either[String, String] =
    for
      _ <- Either.cond(
        memberValid(candidateType, id1),
        (),
        s"malformed ${candidateType.wire} member '$id1'"
      )
      _ <- Either.cond(
        memberValid(candidateType, id2),
        (),
        s"malformed ${candidateType.wire} member '$id2'"
      )
      _ <- Either.cond(
        IdSyntax.isVersionToken(blockingFamily),
        (),
        s"malformed blocking family '$blockingFamily'"
      )
      _ <- Either.cond(
        blockingKey != null && blockingKey.trim.nonEmpty,
        (),
        "blocking key is blank"
      )
      _ <- Either.cond(
        IdSyntax.isVersionToken(featureVersion),
        (),
        s"malformed feature version '$featureVersion'"
      )
      p <- CanonicalOrder.pair(id1, id2)
    yield "mc:v1:" + Digest.fields(
      "scholarchain/match-candidate/v1",
      Seq(candidateType.wire, p._1, p._2, blockingFamily, blockingKey, featureVersion)
    )

  def isValid(id: String): Boolean = id != null && Pattern.matches(id)

/** Coauthor edge ID: hash of the canonically ordered researcher IDs, the graph window, and the
  * graph policy version. Argument order does not matter; a self-pair is rejected.
  */
object CoauthorEdgeId:
  private val Pattern = IdSyntax.hashed("cae")

  def of(
      researcher1: String,
      researcher2: String,
      window: YearWindow,
      policyVersion: String
  ): Either[String, String] =
    for
      _ <- Either.cond(
        ResearcherId.isValid(researcher1),
        (),
        s"malformed researcher ID '$researcher1'"
      )
      _ <- Either.cond(
        ResearcherId.isValid(researcher2),
        (),
        s"malformed researcher ID '$researcher2'"
      )
      _ <- Either.cond(window.startYear <= window.endYear, (), s"invalid window ${window.key}")
      _ <- Either.cond(
        IdSyntax.isVersionToken(policyVersion),
        (),
        s"malformed policy version '$policyVersion'"
      )
      p <- CanonicalOrder.pair(researcher1, researcher2)
    yield "cae:v1:" + Digest.fields(
      "scholarchain/coauthor-edge/v1",
      Seq(p._1, p._2, window.startYear.toString, window.endYear.toString, policyVersion)
    )

  def isValid(id: String): Boolean = id != null && Pattern.matches(id)

/** Chunk or profile ID: hash of entity ID, source version, document type, ordinal (empty when not
  * needed), and the text's content hash.
  */
object ChunkId:
  private val Pattern = IdSyntax.hashed("chk")

  def of(
      entityId: String,
      sourceVersion: String,
      documentType: String,
      ordinal: Option[Int],
      textHash: String
  ): Either[String, String] =
    for
      _ <- Either.cond(IdSyntax.isNamespaced(entityId), (), s"malformed entity ID '$entityId'")
      _ <- Either.cond(sourceVersion.trim.nonEmpty, (), "source version is blank")
      _ <- Either.cond(
        IdSyntax.isVersionToken(documentType),
        (),
        s"malformed document type '$documentType'"
      )
      _ <- Either.cond(ordinal.forall(_ >= 0), (), "ordinal must be >= 0")
      _ <- Either.cond(ContentHash.isValid(textHash), (), s"malformed text hash '$textHash'")
    yield "chk:v1:" + Digest.fields(
      "scholarchain/chunk/v1",
      Seq(entityId, sourceVersion, documentType, ordinal.fold("")(_.toString), textHash)
    )

  def isValid(id: String): Boolean = id != null && Pattern.matches(id)

/** Graph edge ID: hash of edge type, endpoints (canonically ordered for undirected types), policy
  * version, and the sorted distinct source evidence IDs.
  */
object GraphEdgeId:
  private val Pattern = IdSyntax.hashed("ge")

  def of(
      edgeType: EdgeType,
      fromId: String,
      toId: String,
      policyVersion: String,
      sourceEvidenceIds: Vector[String]
  ): Either[String, String] =
    val evidence = sourceEvidenceIds.distinct.sortWith(CanonicalOrder.compare(_, _) < 0)
    for
      _ <- Either.cond(IdSyntax.isNamespaced(fromId), (), s"malformed endpoint '$fromId'")
      _ <- Either.cond(IdSyntax.isNamespaced(toId), (), s"malformed endpoint '$toId'")
      _ <- Either.cond(
        IdSyntax.isVersionToken(policyVersion),
        (),
        s"malformed policy version '$policyVersion'"
      )
      _ <- Either.cond(evidence.nonEmpty, (), "graph edge needs at least one source evidence ID")
      ends <-
        if edgeType.undirected then CanonicalOrder.pair(fromId, toId)
        else Either.cond(fromId != toId, (fromId, toId), s"self-loop on '$fromId'")
    yield "ge:v1:" + Digest.fields(
      "scholarchain/graph-edge/v1",
      Seq(edgeType.wire, ends._1, ends._2, policyVersion) ++ evidence
    )

  def isValid(id: String): Boolean = id != null && Pattern.matches(id)

/** Evidence ID: hash of evidence type, the stable ID of the thing the evidence points at (work,
  * chunk, edge, metric record, path), its source version (snapshot, metric version, or run ID), and
  * the content hash when the evidence carries content.
  */
object EvidenceId:
  private val Pattern = IdSyntax.hashed("ev")

  def of(
      evidenceType: EvidenceType,
      basisId: String,
      sourceVersion: String,
      contentHash: Option[String]
  ): Either[String, String] =
    for
      _ <- Either.cond(basisId.trim.nonEmpty, (), "evidence basis ID is blank")
      _ <- Either.cond(sourceVersion.trim.nonEmpty, (), "evidence source version is blank")
      _ <- Either.cond(contentHash.forall(ContentHash.isValid), (), "malformed content hash")
    yield "ev:v1:" + Digest.fields(
      "scholarchain/evidence/v1",
      Seq(evidenceType.wire, basisId, sourceVersion, contentHash.getOrElse(""))
    )

  def isValid(id: String): Boolean = id != null && Pattern.matches(id)

/** Evidence bundle ID: hash of the query ID and the sorted distinct evidence IDs. */
object BundleId:
  private val Pattern = IdSyntax.hashed("evb")

  def of(queryId: String, evidenceIds: Vector[String]): Either[String, String] =
    if queryId.trim.isEmpty then Left("query ID is blank")
    else
      val ids = evidenceIds.distinct.sortWith(CanonicalOrder.compare(_, _) < 0)
      Right("evb:v1:" + Digest.fields("scholarchain/evidence-bundle/v1", queryId +: ids))

  def isValid(id: String): Boolean = id != null && Pattern.matches(id)

/** Incarnation-scoped query ID `qi:v1:<32 lowercase hex>` (Phase 11 D-05 option A).
  *
  * A query session ID (`qs:v1:...`, derived from principal and idempotency key) is reused when a
  * session is retained, expires, and is created again; each such incarnation has its own
  * `createdAt` (epoch milliseconds, the session record's creation time). The query ID is
  * `f(sessionId, createdAt)`, so two incarnations of one session never share a query ID and
  * therefore never share an evidence-bundle ID (BundleId.of takes the query ID).
  *
  * Formula: `qi:v1:` + Digest.fields("scholarchain/query-incarnation/v1", Seq(sessionId,
  * createdAt.toString)), where `createdAt` is rendered as canonical decimal digits (no sign, no
  * leading zeros). The ID is URL-safe (`[a-z0-9:]`, fixed 38 characters) and is one-way: the
  * session ID and createdAt are not recoverable from it, so storage keeps them as record fields.
  *
  * Roles: jobId stays the session ID (Phase 10 P-2). queryId is this ID (narrows Phase 10 P-3 for
  * the API). Old form: before this rule queryId equaled the session ID (`qs:v1:...`). The two forms
  * are told apart by prefix alone: `qi:` is incarnation-scoped, `qs:` is the legacy session-valued
  * form. New code produces only `qi:`; `isLegacy` lets readers recognise stored `qs:` values.
  */
object QueryId:
  private val Pattern = IdSyntax.hashed("qi")
  private val SessionPattern = IdSyntax.hashed("qs")
  private val Domain = "scholarchain/query-incarnation/v1"

  def forIncarnation(sessionId: String, createdAt: Long): Either[String, String] =
    for
      _ <- Either.cond(
        sessionId != null && SessionPattern.matches(sessionId),
        (),
        "malformed session ID: must be qs:v1:<32 hex>"
      )
      _ <- Either.cond(createdAt >= 0L, (), s"session createdAt $createdAt is negative")
    yield "qi:v1:" + Digest.fields(Domain, Seq(sessionId, createdAt.toString))

  /** Strict syntax check for the incarnation-scoped form only. */
  def isValid(id: String): Boolean = id != null && Pattern.matches(id)

  /** Strict parser for path parameters and storage keys: the valid ID or a refusal message. */
  def parse(id: String): Either[String, String] =
    if isValid(id) then Right(id) else Left("malformed query ID: must be qi:v1:<32 hex>")

  /** The legacy form (queryId equal to a session ID, `qs:v1:<32 hex>`). Never produced any more. */
  def isLegacy(id: String): Boolean = id != null && SessionPattern.matches(id)

/** Run ID: hash of the immutable run manifest (stage, code version, config digest, policy version,
  * sorted inputs with their checksums, attempt). No timestamp is involved: the same manifest always
  * gives the same run ID, and a deliberate rerun increments `attempt`.
  */
object RunId:
  private val Pattern = IdSyntax.hashed("run")

  def of(m: RunManifest): String =
    // Each input is first reduced to its own field digest, so input order and separator
    // characters inside URIs cannot change or collide the run ID.
    val inputs = m.inputs
      .map(i =>
        Digest.fields(
          "scholarchain/run-input/v1",
          Seq(i.sourceDataset.wire, i.snapshot, i.uri, i.sha256)
        )
      )
      .sortWith(CanonicalOrder.compare(_, _) < 0)
    val fs = Seq(
      m.manifestVersion,
      m.stage,
      m.codeVersion,
      m.configDigest,
      m.policyVersion.getOrElse(""),
      m.attempt.toString,
      inputs.size.toString
    ) ++ inputs
    "run:v1:" + Digest.fields("scholarchain/run/v1", fs)

  def isValid(id: String): Boolean = id != null && Pattern.matches(id)

/** Shared checks of the window-graph IDs below. */
private object GraphIds:
  def window(w: YearWindow): Either[String, Unit] =
    if w == null then Left("graph window is missing")
    else
      Either.cond(w.startYear <= w.endYear, (), s"invalid window ${w.startYear}-${w.endYear}")

  def version(what: String, v: String): Either[String, Unit] =
    Either.cond(IdSyntax.isVersionToken(v), (), s"malformed $what '$v'")

  def researcher(what: String, id: String): Either[String, Unit] =
    Either.cond(ResearcherId.isValid(id), (), s"malformed $what researcher ID '$id'")

/** Connected-component ID of one window graph (Phase 6 repair-01; was Spark-local `SparkIds`):
  * `"cmp:v1:" + Digest.fields("scholarchain/component/v1", Seq(startYear, endYear, graph policy
  * version, seed))`, where the seed is the component's smallest member researcher ID by
  * CanonicalOrder. Components of one window are disjoint, so their seeds and IDs differ. The ID is
  * scoped to one window graph: the same graph gives the same ID; a component that gains a smaller
  * member gets a new ID.
  */
object ComponentId:
  private val Pattern = IdSyntax.hashed("cmp")
  val Domain: String = "scholarchain/component/v1"

  def of(
      window: YearWindow,
      graphPolicyVersion: String,
      seedResearcherId: String
  ): Either[String, String] =
    for
      _ <- GraphIds.window(window)
      _ <- GraphIds.version("graph policy version", graphPolicyVersion)
      _ <- GraphIds.researcher("seed", seedResearcherId)
    yield "cmp:v1:" + Digest.fields(
      Domain,
      Seq(window.startYear.toString, window.endYear.toString, graphPolicyVersion, seedResearcherId)
    )

  /** `of` with the seed taken as the smallest of `members` by CanonicalOrder. */
  def ofMembers(
      window: YearWindow,
      graphPolicyVersion: String,
      members: Iterable[String]
  ): Either[String, String] =
    val ms = Option(members).fold(Vector.empty[String])(_.iterator.filter(_ != null).toVector)
    if ms.isEmpty then Left("component needs at least one member")
    else
      ms.find(!ResearcherId.isValid(_)) match
        case Some(bad) => Left(s"malformed member researcher ID '$bad'")
        case None =>
          of(
            window,
            graphPolicyVersion,
            ms.reduce((a, b) => if CanonicalOrder.compare(a, b) <= 0 then a else b)
          )

  def isValid(id: String): Boolean = id != null && Pattern.matches(id)

/** Community ID of one window graph (Phase 6 repair-01; was Spark-local): `"cmty:v1:" +
  * Digest.fields("scholarchain/community/v1", Seq(startYear, endYear, graph policy version, metric
  * version, label))`, where the label is the researcher ID that labels the community when the
  * community algorithm stops (communities of one window have distinct labels).
  *
  * Change from the Spark-local scheme: the metric version is an input. Community detection is a
  * heuristic whose result depends on the algorithm and its parameters, so two metric versions can
  * give different communities with the same label; they must not share an ID.
  */
object CommunityId:
  private val Pattern = IdSyntax.hashed("cmty")
  val Domain: String = "scholarchain/community/v1"

  def of(
      window: YearWindow,
      graphPolicyVersion: String,
      metricVersion: String,
      labelResearcherId: String
  ): Either[String, String] =
    for
      _ <- GraphIds.window(window)
      _ <- GraphIds.version("graph policy version", graphPolicyVersion)
      _ <- GraphIds.version("metric version", metricVersion)
      _ <- GraphIds.researcher("label", labelResearcherId)
    yield "cmty:v1:" + Digest.fields(
      Domain,
      Seq(
        window.startYear.toString,
        window.endYear.toString,
        graphPolicyVersion,
        metricVersion,
        labelResearcherId
      )
    )

  def isValid(id: String): Boolean = id != null && Pattern.matches(id)

/** Path evidence ID in one window graph (Phase 6 repair-01; was Spark-local): `"pth:v1:" +
  * Digest.fields("scholarchain/path/v1", Seq(startYear, endYear, graph policy version, node count)
  * ++ node researcher IDs in path order)`.
  *
  * The ID names the path itself, a graph fact: the ordered node sequence (source first). Order
  * matters (a reversed path is a different ID). Hop edge IDs are not inputs because each one is
  * CoauthorEdgeId.of(consecutive nodes, window, graph policy), so they add no information; nodes
  * also cover a length-0 path. Change from the Spark-local scheme: the query ID is NOT an input, so
  * two queries that find the same path cite the same path evidence; the query link stays on the
  * result row and in EvidenceId/BundleId. A path is simple: no node may repeat.
  */
object PathId:
  private val Pattern = IdSyntax.hashed("pth")
  val Domain: String = "scholarchain/path/v1"

  def of(
      window: YearWindow,
      graphPolicyVersion: String,
      nodeResearcherIds: Vector[String]
  ): Either[String, String] =
    for
      _ <- GraphIds.window(window)
      _ <- GraphIds.version("graph policy version", graphPolicyVersion)
      nodes <- Option(nodeResearcherIds).filter(_.nonEmpty).toRight("path needs at least one node")
      _ <- nodes.find(!ResearcherId.isValid(_))
        .fold[Either[String, Unit]](Right(()))(b => Left(s"malformed node researcher ID '$b'"))
      _ <- Either.cond(nodes.distinct.size == nodes.size, (), "path repeats a node")
    yield "pth:v1:" + Digest.fields(
      Domain,
      Seq(
        window.startYear.toString,
        window.endYear.toString,
        graphPolicyVersion,
        nodes.size.toString
      ) ++ nodes
    )

  def isValid(id: String): Boolean = id != null && Pattern.matches(id)
