package scholarchain.core.ids

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

import scholarchain.core.model.{
  EdgeType,
  EvidenceType,
  MatchCandidateType,
  RunManifest,
  SourceAuthorNamespace,
  YearWindow
}

// Stable, deterministic, timestamp-independent identifiers.
//
// Hashed IDs have the form `<prefix>:v1:<32 lowercase hex>`. The hex is the first 128 bits of
// SHA-256 over a domain-separated, length-prefixed encoding of the inputs (Digest.fields). No
// function here reads a clock, a random source, or the environment. A change to any formula is a
// new ID-scheme version (`v2`), never an edit of `v1`.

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

  def hashed(prefix: String): scala.util.matching.Regex = s"^$prefix:v1:[0-9a-f]{32}$$".r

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

  /** DOI normalization: trim, drop a resolver URL or `doi:` prefix, lower-case (DOIs are
    * case-insensitive). Must then start with `10.<registrant>/`.
    */
  def normalizeDoi(raw: String): Either[String, String] =
    val s = stripPrefixIgnoreCase(raw.trim, DoiPrefixes).toLowerCase(java.util.Locale.ROOT)
    Either.cond(DoiPattern.matches(s), s, s"malformed DOI '$raw'")

  def normalize(ns: WorkNamespace, raw: String): Either[String, String] =
    val t = raw.trim
    ns match
      case WorkNamespace.Doi => normalizeDoi(t)
      case WorkNamespace.OpenAlex =>
        val s =
          stripPrefixIgnoreCase(t, Seq("https://openalex.org/")).toUpperCase(java.util.Locale.ROOT)
        Either.cond(OpenAlexWork.matches(s), s, s"malformed OpenAlex work ID '$raw'")
      case WorkNamespace.Arxiv =>
        val s = stripPrefixIgnoreCase(t, Seq("arxiv:")).replaceFirst("v[0-9]+$", "")
        Either.cond(ArxivNew.matches(s) || ArxivOld.matches(s), s, s"malformed arXiv ID '$raw'")
      case WorkNamespace.SemanticScholar =>
        Either.cond(S2.matches(t), t, s"malformed Semantic Scholar paper ID '$raw'")
      case WorkNamespace.Dblp =>
        Either.cond(NoSpace.matches(t), t, s"malformed DBLP key '$raw'")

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
  * `openalex:A<digits>`), otherwise a versioned ScholarChain identity ID `scr:v1:<hex>`.
  *
  * Core checks syntax only. Deciding that an external identifier is *validated* for a researcher is
  * entity resolution's job.
  */
object ResearcherId:
  private val OrcidShape = "^[0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9X]$".r
  private val OpenAlexAuthor = "^A[0-9]+$".r
  private val Scr = IdSyntax.hashed("scr")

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

  /** Versioned ScholarChain identity: hash of the identity-policy version and the sorted, distinct
    * anchor keys of the identity cluster (for example `dblp-person:Pell Ruskin 0002`). The same
    * cluster under the same policy always gets the same ID; a new policy version gives new IDs.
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

  /** Provisional singleton identity of one author mention: the ScholarChain identity whose only
    * anchor key is the mention ID (`scholarchain(policyVersion, Vector(mentionId))`). An UNRESOLVED
    * mention is attributed to this identity and never to an external or shared one. The mention ID
    * itself is MentionId.of(workId, position), so the identity derives from the mention alone.
    */
  def provisional(identityPolicyVersion: String, mentionId: String): Either[String, String] =
    if !MentionId.isValid(mentionId) then Left(s"malformed mention ID '$mentionId'")
    else scholarchain(identityPolicyVersion, Vector(mentionId))

  def isValid(id: String): Boolean =
    if id == null then false
    else if Scr.matches(id) then true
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
