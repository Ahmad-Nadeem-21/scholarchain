package scholarchain.core.validation

import scala.util.Try

import scholarchain.core.ids.*
import scholarchain.core.model.*

/** Stable error codes. Consumers may branch on them; their wire names are frozen. */
enum ErrorCode:
  case MissingProvenance
  case UnsupportedSchemaVersion
  case ConfidenceOutOfRange
  case MalformedId
  case InvalidPairOrder
  case SelfPair
  case InvalidTimeWindow
  case BlankField
  case IdMismatch
  case NegativeValue
  case NonFiniteNumber
  case Inconsistent
  case DuplicateId
  case DecodeError

final case class ValidationError(path: String, code: ErrorCode, message: String):
  override def toString: String = s"$path: $code: $message"

/** Validates one record type. `errors` returns every problem found, not only the first. */
trait Validator[A]:
  /** True for every record except the run manifest, which is the provenance root. */
  def requiresProvenance: Boolean = true
  def errors(a: A, path: String): Vector[ValidationError]

object Validation:
  /** Inclusive confidence range for every confidence value in ScholarChain. NaN is rejected. */
  val ConfidenceMin: Double = 0.0
  val ConfidenceMax: Double = 1.0

  /** Accepted calendar years: four digits. A format rule, not an analysis window. */
  val MinYear: Int = 1000
  val MaxYear: Int = 9999

  def validate[A](a: A)(using v: Validator[A]): Either[Vector[ValidationError], A] =
    val es = v.errors(a, "$")
    if es.isEmpty then Right(a) else Left(es)

  def isValid[A](a: A)(using v: Validator[A]): Boolean = v.errors(a, "$").isEmpty

/** Small checks that the validators compose. Each returns zero or more errors. */
object Checks:
  type Errs = Vector[ValidationError]
  private val none: Errs = Vector.empty
  private def err(path: String, code: ErrorCode, msg: String): Errs =
    Vector(ValidationError(path, code, msg))

  def when(cond: Boolean)(path: String, code: ErrorCode, msg: => String): Errs =
    if cond then err(path, code, msg) else none

  def nonBlank(path: String, s: String): Errs =
    when(s == null || s.trim.isEmpty)(path, ErrorCode.BlankField, "must not be blank")

  def id(path: String, s: String, valid: String => Boolean, what: String): Errs =
    if s == null then err(path, ErrorCode.MalformedId, s"$what is missing")
    else when(!valid(s))(path, ErrorCode.MalformedId, s"malformed $what '$s'")

  def version(path: String, s: String): Errs =
    when(!IdSyntax.isVersionToken(s))(path, ErrorCode.MalformedId, s"malformed version '$s'")

  def finite(path: String, d: Double): Errs =
    when(d.isNaN || d.isInfinite)(path, ErrorCode.NonFiniteNumber, s"must be finite, got $d")

  def confidence(path: String, d: Double): Errs =
    when(d.isNaN || d < Validation.ConfidenceMin || d > Validation.ConfidenceMax)(
      path,
      ErrorCode.ConfidenceOutOfRange,
      s"confidence must be in [${Validation.ConfidenceMin}, ${Validation.ConfidenceMax}], got $d"
    )

  def nonNegative(path: String, n: Long): Errs =
    when(n < 0)(path, ErrorCode.NegativeValue, s"must be >= 0, got $n")

  def nonNegative(path: String, d: Double): Errs =
    finite(path, d) ++ when(d < 0)(path, ErrorCode.NegativeValue, s"must be >= 0, got $d")

  def year(path: String, y: Int): Errs =
    when(y < Validation.MinYear || y > Validation.MaxYear)(
      path,
      ErrorCode.InvalidTimeWindow,
      s"year must have four digits, got $y"
    )

  def window(path: String, w: YearWindow): Errs =
    if w == null then err(path, ErrorCode.InvalidTimeWindow, "window is missing")
    else
      year(s"$path.startYear", w.startYear) ++ year(s"$path.endYear", w.endYear) ++
        when(w.startYear > w.endYear)(
          path,
          ErrorCode.InvalidTimeWindow,
          s"startYear ${w.startYear} exceeds endYear ${w.endYear}"
        )

  def canonicalPair(pathA: String, a: String, b: String): Errs =
    if a == null || b == null then none
    else
      val c = CanonicalOrder.compare(a, b)
      when(c == 0)(pathA, ErrorCode.SelfPair, s"self-pair on '$a'") ++
        when(c > 0)(
          pathA,
          ErrorCode.InvalidPairOrder,
          s"undirected pair is not canonically ordered: '$a' must sort before '$b'"
        )

  def distinct(path: String, xs: Vector[String]): Errs =
    if xs == null then none
    else
      val dups = xs.diff(xs.distinct).distinct
      when(dups.nonEmpty)(path, ErrorCode.DuplicateId, s"duplicate values ${dups.mkString(", ")}")

  /** Lower-case identifier namespace used as a map key (`orcid`, `dblp`, `s2`, ...). */
  def namespaceKey(path: String, k: String): Errs =
    when(k == null || !k.matches("^[a-z][a-z0-9_-]*$"))(
      path,
      ErrorCode.MalformedId,
      s"malformed namespace '$k'"
    )

  /** A non-blank value with no surrounding whitespace (identifier values are stored trimmed). */
  def trimmedValue(path: String, s: String): Errs =
    nonBlank(path, s) ++
      when(s != null && s.trim.nonEmpty && s != s.trim)(
        path,
        ErrorCode.MalformedId,
        s"value '$s' has surrounding whitespace"
      )

  def matches(path: String, expected: Either[String, String], actual: String, what: String): Errs =
    expected match
      case Left(why) => err(path, ErrorCode.Inconsistent, s"cannot derive $what: $why")
      case Right(e) =>
        when(e != actual)(path, ErrorCode.IdMismatch, s"$what '$actual' != derived '$e'")

  def contentHash(path: String, h: String): Errs =
    when(!ContentHash.isValid(h))(path, ErrorCode.MalformedId, s"malformed content hash '$h'")

  def provenance(path: String, p: Provenance, kind: RecordKind): Errs =
    if p == null then err(path, ErrorCode.MissingProvenance, "record has no provenance")
    else
      when(p.sourceDataset == null)(
        s"$path.sourceDataset",
        ErrorCode.MissingProvenance,
        "source dataset is missing"
      ) ++
        nonBlank(s"$path.sourceRecordId", p.sourceRecordId) ++
        nonBlank(s"$path.snapshot", p.snapshot) ++
        id(s"$path.runId", p.runId, RunId.isValid, "run ID") ++
        when(p.schemaVersion == null || !SchemaVersions.isSupported(kind, p.schemaVersion))(
          s"$path.schemaVersion",
          ErrorCode.UnsupportedSchemaVersion,
          s"schema version '${p.schemaVersion}' is not supported for ${kind.toString} " +
            s"(supported: ${kind.supported.mkString(", ")})"
        ) ++
        p.policyVersion.toVector.flatMap(version(s"$path.policyVersion", _)) ++
        p.promptVersion.toVector.flatMap(version(s"$path.promptVersion", _)) ++
        p.modelVersion.toVector.flatMap(version(s"$path.modelVersion", _)) ++
        p.contentHash.toVector.flatMap(contentHash(s"$path.contentHash", _))

/** Validator instances for every record. */
object Validators:
  import Checks.*

  private def researcher(path: String, s: String) =
    id(path, s, ResearcherId.isValid, "researcher ID")
  private def work(path: String, s: String) = id(path, s, WorkId.isValid, "work ID")
  private def namespaced(path: String, s: String, what: String) =
    id(path, s, IdSyntax.isNamespaced, what)
  private def all[A](path: String, xs: Vector[A])(f: (String, A) => Errs): Errs =
    if xs == null then Vector(ValidationError(path, ErrorCode.BlankField, "list is missing"))
    else xs.zipWithIndex.flatMap((x, i) => f(s"$path[$i]", x))
  private def entries[V](path: String, m: Map[String, V])(f: (String, String, V) => Errs): Errs =
    if m == null then Vector(ValidationError(path, ErrorCode.BlankField, "map is missing"))
    else m.toVector.flatMap((k, v) => f(s"$path.$k", k, v))
  private def namespacedIds(path: String, xs: Vector[String], what: String): Errs =
    all(path, xs)((p, s) => namespaced(p, s, what)) ++ distinct(path, xs)

  /** Work namespaces whose values in WorkRecord.externalIds must be WorkId-normalized. */
  private val WorkIdNamespaces: Set[String] =
    Set(WorkNamespace.Dblp, WorkNamespace.OpenAlex, WorkNamespace.SemanticScholar).map(_.prefix)

  /** Namespaces with a dedicated WorkRecord field; they may not appear in `externalIds`. */
  private val DedicatedWorkIdKeys: Set[String] =
    Set(WorkNamespace.Doi, WorkNamespace.Arxiv).map(_.prefix)

  /** Feature names: a letter, then letters, digits, `_`, `.`, `-`; at most 128 characters. */
  private val FeatureName = "^[A-Za-z][A-Za-z0-9_.-]{0,127}$".r

  /** Source dataset that must produce each kind of source author profile. */
  private def profileSource(ns: SourceAuthorNamespace): SourceType = ns match
    case SourceAuthorNamespace.DblpPerson => SourceType.Dblp
    case SourceAuthorNamespace.OpenAlex => SourceType.OpenAlex
    case SourceAuthorNamespace.SemanticScholar => SourceType.SemanticScholar
    case SourceAuthorNamespace.Orcid => SourceType.Orcid

  given Validator[YearWindow] with
    def errors(w: YearWindow, path: String): Errs = window(path, w)

  given Validator[AuthorMention] with
    def errors(m: AuthorMention, path: String): Errs =
      provenance(s"$path.provenance", m.provenance, RecordKind.AuthorMention) ++
        work(s"$path.workId", m.workId) ++
        when(m.position < 1)(s"$path.position", ErrorCode.NegativeValue, "position is 1-based") ++
        matches(
          s"$path.mentionId",
          MentionId.of(m.workId, m.position),
          m.mentionId,
          "mention ID"
        ) ++
        nonBlank(s"$path.rawName", m.rawName) ++
        nonBlank(s"$path.normalizedName", m.normalizedName) ++
        m.orcid.toVector.flatMap(o =>
          when(ResearcherId.normalizeOrcid(o) != Right(o))(
            s"$path.orcid",
            ErrorCode.MalformedId,
            s"ORCID iD '$o' is not a normalized, check-digit-valid iD"
          )
        ) ++
        namespacedIds(s"$path.affiliationIds", m.affiliationIds, "institution ID")

  given Validator[WorkRecord] with
    def errors(w: WorkRecord, path: String): Errs =
      provenance(s"$path.provenance", w.provenance, RecordKind.Work) ++
        work(s"$path.workId", w.workId) ++
        nonBlank(s"$path.sourceRecordId", w.sourceRecordId) ++
        w.recordType.toVector.flatMap(nonBlank(s"$path.recordType", _)) ++
        nonBlank(s"$path.title", w.title) ++
        nonBlank(s"$path.normalizedTitle", w.normalizedTitle) ++
        w.year.toVector.flatMap(year(s"$path.year", _)) ++
        w.venueId.toVector.flatMap(id(s"$path.venueId", _, VenueId.isValid, "venue ID")) ++
        w.venueName.toVector.flatMap(nonBlank(s"$path.venueName", _)) ++
        all(s"$path.eeLinks", w.eeLinks)(nonBlank) ++
        all(s"$path.urls", w.urls)(nonBlank) ++
        entries(s"$path.externalIds", w.externalIds)((p, k, v) =>
          namespaceKey(p, k) ++ trimmedValue(p, v) ++
            when(DedicatedWorkIdKeys.contains(k))(
              p,
              ErrorCode.Inconsistent,
              s"'$k' has a dedicated field and must not appear in externalIds"
            ) ++
            when(WorkIdNamespaces.contains(k) && v != null && !WorkId.isValid(s"$k:$v"))(
              p,
              ErrorCode.MalformedId,
              s"'$v' is not a normalized $k work ID"
            )
        ) ++
        namespacedIds(s"$path.topicIds", w.topicIds, "topic ID") ++
        w.doi.toVector.flatMap(d =>
          when(WorkId.normalizeDoi(d) != Right(d))(
            s"$path.doi",
            ErrorCode.MalformedId,
            s"DOI '$d' is not normalized"
          )
        ) ++
        w.arxivId.toVector.flatMap(a =>
          when(WorkId.normalize(WorkNamespace.Arxiv, a) != Right(a))(
            s"$path.arxivId",
            ErrorCode.MalformedId,
            s"arXiv ID '$a' is not normalized"
          )
        ) ++
        all(s"$path.authors", w.authors)((p, m) =>
          summon[Validator[AuthorMention]].errors(m, p) ++
            when(m.workId != w.workId)(
              s"$p.workId",
              ErrorCode.Inconsistent,
              "mention belongs to another work"
            )
        ) ++
        Option(w.authors).toVector.flatten.zipWithIndex.flatMap((m, i) =>
          when(m != null && m.position != i + 1)(
            s"$path.authors[$i].position",
            ErrorCode.Inconsistent,
            s"authors must be in position order 1..n: index $i holds position ${m.position}"
          )
        ) ++
        distinct(s"$path.authors", Option(w.authors).toVector.flatten.map(_.mentionId))

  given Validator[CanonicalResearcher] with
    def errors(r: CanonicalResearcher, path: String): Errs =
      provenance(s"$path.provenance", r.provenance, RecordKind.CanonicalResearcher) ++
        researcher(s"$path.researcherId", r.researcherId) ++
        nonBlank(s"$path.displayName", r.displayName) ++
        version(s"$path.identityPolicyVersion", r.identityPolicyVersion) ++
        r.externalIds.toVector.flatMap((k, v) =>
          nonBlank(s"$path.externalIds.$k", v) ++
            when(!k.matches("^[a-z][a-z0-9_-]*$"))(
              s"$path.externalIds",
              ErrorCode.MalformedId,
              s"malformed namespace '$k'"
            )
        )

  given Validator[AuthorshipRecord] with
    def errors(a: AuthorshipRecord, path: String): Errs =
      provenance(s"$path.provenance", a.provenance, RecordKind.Authorship) ++
        work(s"$path.workId", a.workId) ++
        researcher(s"$path.researcherId", a.researcherId) ++
        matches(
          s"$path.mentionId",
          MentionId.of(a.workId, a.position),
          a.mentionId,
          "mention ID"
        ) ++
        confidence(s"$path.confidence", a.confidence) ++
        outcomeErrors(a, path)

    // PROVISIONAL POLICY (Phase 3 repair-01, human-directed; open to revision in Phase 5 by
    // entity-resolution-engineer and human review):
    //   - REJECTED and CONFLICT never attribute authorship to any identity.
    //   - UNRESOLVED attributes the mention only to its own singleton identity under
    //     provenance.policyVersion: either the v2 ResearcherId.unlinked(policyVersion, mentionId)
    //     (current) or the legacy v1 ResearcherId.provisional(policyVersion, mentionId)
    //     (ResearcherId.isOwnSingleton; Phase 6 repair-01). Never an external (orcid:, openalex:)
    //     identity, another mention's singleton, or a cluster's scr: identity. This prevents a
    //     silent merge. A missing policyVersion is Inconsistent; a mismatch reports the v2 ID.
    private def outcomeErrors(a: AuthorshipRecord, path: String): Errs =
      a.matchOutcome match
        case MatchOutcome.Rejected | MatchOutcome.Conflict =>
          Vector(ValidationError(
            s"$path.matchOutcome",
            ErrorCode.Inconsistent,
            s"a ${a.matchOutcome.wire} match cannot attribute authorship"
          ))
        case MatchOutcome.Unresolved =>
          // Phase 6 repair-01: the mention's own singleton identity under either ID scheme,
          // ResearcherId.unlinked (scr:v2, current) or ResearcherId.provisional (scr:v1, legacy).
          val what = "UNRESOLVED researcher ID (must be the mention's own singleton identity)"
          Option(a.provenance).flatMap(_.policyVersion) match
            case None =>
              matches(
                s"$path.researcherId",
                Left("UNRESOLVED authorship needs provenance.policyVersion"),
                a.researcherId,
                what
              )
            case Some(pv) if ResearcherId.isOwnSingleton(pv, a.mentionId, a.researcherId) =>
              Vector.empty
            case Some(pv) =>
              matches(
                s"$path.researcherId",
                ResearcherId.unlinked(pv, a.mentionId),
                a.researcherId,
                what
              )
        case _ => Vector.empty

  given Validator[PublicationTeam] with
    def errors(t: PublicationTeam, path: String): Errs =
      provenance(s"$path.provenance", t.provenance, RecordKind.PublicationTeam) ++
        work(s"$path.workId", t.workId) ++
        t.year.toVector.flatMap(year(s"$path.year", _)) ++
        all(s"$path.researcherIds", t.researcherIds)(researcher) ++
        distinct(s"$path.researcherIds", t.researcherIds) ++
        when(t.teamSize < 1)(
          s"$path.teamSize",
          ErrorCode.NegativeValue,
          "team size must be >= 1"
        ) ++
        when(t.researcherIds != null && t.teamSize != t.researcherIds.size)(
          s"$path.teamSize",
          ErrorCode.Inconsistent,
          s"teamSize ${t.teamSize} != ${t.researcherIds.size} distinct researchers"
        )

  given Validator[PublicationMentionTeam] with
    def errors(t: PublicationMentionTeam, path: String): Errs =
      val ids = Option(t.mentionIds).toVector.flatten
      provenance(s"$path.provenance", t.provenance, RecordKind.PublicationMentionTeam) ++
        work(s"$path.workId", t.workId) ++
        t.year.toVector.flatMap(year(s"$path.year", _)) ++
        all(s"$path.mentionIds", t.mentionIds)((p, m) =>
          id(p, m, MentionId.isValid, "mention ID")
        ) ++
        distinct(s"$path.mentionIds", t.mentionIds) ++
        when(t.teamSize < 1)(
          s"$path.teamSize",
          ErrorCode.NegativeValue,
          "team size must be >= 1"
        ) ++
        when(t.mentionIds != null && t.teamSize != ids.size)(
          s"$path.teamSize",
          ErrorCode.Inconsistent,
          s"teamSize ${t.teamSize} != ${ids.size} mentions"
        ) ++
        // Position order: the mention at index i is the mention at position i + 1.
        (if !WorkId.isValid(t.workId) then Vector.empty
         else
           ids.zipWithIndex.flatMap((m, i) =>
             if m == null || !MentionId.isValid(m) then Vector.empty
             else
               matches(
                 s"$path.mentionIds[$i]",
                 MentionId.of(t.workId, i + 1),
                 m,
                 s"mention ID at position ${i + 1}"
               )
           ))

  given Validator[CoauthorPairCandidate] with
    def errors(c: CoauthorPairCandidate, path: String): Errs =
      def position(name: String, pos: Int, mention: String): Errs =
        when(pos < 1)(s"$path.$name", ErrorCode.NegativeValue, "position is 1-based") ++
          when(pos > c.teamSize)(
            s"$path.$name",
            ErrorCode.Inconsistent,
            s"position $pos exceeds team size ${c.teamSize}"
          ) ++
          (if pos < 1 || !WorkId.isValid(c.workId) || !MentionId.isValid(mention) then Vector.empty
           else
             matches(
               s"$path.$name",
               MentionId.of(c.workId, pos),
               mention,
               s"mention ID for $name $pos"
             ))
      provenance(s"$path.provenance", c.provenance, RecordKind.CoauthorPairCandidate) ++
        work(s"$path.workId", c.workId) ++
        c.year.toVector.flatMap(year(s"$path.year", _)) ++
        id(s"$path.mentionA", c.mentionA, MentionId.isValid, "mention ID") ++
        id(s"$path.mentionB", c.mentionB, MentionId.isValid, "mention ID") ++
        canonicalPair(s"$path.mentionA", c.mentionA, c.mentionB) ++
        position("positionA", c.positionA, c.mentionA) ++
        position("positionB", c.positionB, c.mentionB) ++
        when(c.teamSize < 2)(
          s"$path.teamSize",
          ErrorCode.Inconsistent,
          "a pair needs a team of >= 2"
        )

  given Validator[MatchCandidate] with
    def errors(m: MatchCandidate, path: String): Errs =
      val typed = m.candidateType != null
      def member(p: String, s: String): Errs =
        if !typed then Vector.empty
        else
          id(
            p,
            s,
            MatchCandidateId.memberValid(m.candidateType, _),
            s"${m.candidateType.wire} member ID"
          )
      provenance(s"$path.provenance", m.provenance, RecordKind.MatchCandidate) ++
        when(!typed)(s"$path.candidateType", ErrorCode.BlankField, "candidate type is missing") ++
        member(s"$path.leftId", m.leftId) ++
        member(s"$path.rightId", m.rightId) ++
        canonicalPair(s"$path.leftId", m.leftId, m.rightId) ++
        when(m.leftSource == null)(s"$path.leftSource", ErrorCode.BlankField, "missing") ++
        when(m.rightSource == null)(s"$path.rightSource", ErrorCode.BlankField, "missing") ++
        version(s"$path.blockingFamily", m.blockingFamily) ++
        nonBlank(s"$path.blockingKey", m.blockingKey) ++
        version(s"$path.featureVersion", m.featureVersion) ++
        entries(s"$path.features", m.features)((p, k, v) =>
          when(k == null || !FeatureName.matches(k))(
            p,
            ErrorCode.MalformedId,
            s"malformed feature name '$k'"
          ) ++ finite(p, v)
        ) ++
        id(s"$path.candidateId", m.candidateId, MatchCandidateId.isValid, "match candidate ID") ++
        (if !typed || m.leftId == null || m.rightId == null || m.blockingKey == null then
           Vector.empty
         else
           matches(
             s"$path.candidateId",
             MatchCandidateId.of(
               m.candidateType,
               m.leftId,
               m.rightId,
               m.blockingFamily,
               m.blockingKey,
               m.featureVersion
             ),
             m.candidateId,
             "match candidate ID"
           ))

  given Validator[SourceAuthorProfile] with
    def errors(a: SourceAuthorProfile, path: String): Errs =
      val nsErrs =
        if a.namespace == null then
          Vector(ValidationError(s"$path.namespace", ErrorCode.BlankField, "namespace is missing"))
        else
          when(a.sourceAuthorId == null ||
            SourceAuthorKey.normalize(a.namespace, a.sourceAuthorId) != Right(a.sourceAuthorId))(
            s"$path.sourceAuthorId",
            ErrorCode.MalformedId,
            s"'${a.sourceAuthorId}' is not a normalized ${a.namespace.wire} author ID"
          ) ++
            (if a.sourceAuthorId == null then Vector.empty
             else
               matches(
                 s"$path.profileKey",
                 SourceAuthorKey.of(a.namespace, a.sourceAuthorId),
                 a.profileKey,
                 "source author profile key"
               )) ++
            when(
              a.provenance != null && a.provenance.sourceDataset != null &&
                a.provenance.sourceDataset != profileSource(a.namespace)
            )(
              s"$path.provenance.sourceDataset",
              ErrorCode.Inconsistent,
              s"a ${a.namespace.wire} profile must come from ${profileSource(a.namespace).wire}"
            )
      provenance(s"$path.provenance", a.provenance, RecordKind.SourceAuthorProfile) ++
        id(s"$path.profileKey", a.profileKey, SourceAuthorKey.isValid, "source author key") ++
        nsErrs ++
        nonBlank(s"$path.displayName", a.displayName) ++
        all(s"$path.nameVariants", a.nameVariants)(nonBlank) ++
        entries(s"$path.externalIds", a.externalIds)((p, k, vs) =>
          namespaceKey(p, k) ++
            when(vs == null || vs.isEmpty)(p, ErrorCode.BlankField, "needs at least one value") ++
            all(p, vs)(trimmedValue) ++
            distinct(p, vs) ++
            (if k != "orcid" then Vector.empty
             else
               all(p, vs)((q, o) =>
                 when(o != null && ResearcherId.normalizeOrcid(o) != Right(o))(
                   q,
                   ErrorCode.MalformedId,
                   s"ORCID iD '$o' is not a normalized, check-digit-valid iD"
                 )
               ))
        ) ++
        namespacedIds(s"$path.affiliationIds", a.affiliationIds, "institution ID") ++
        all(s"$path.affiliationNames", a.affiliationNames)(nonBlank)

  given Validator[CoauthorEdge] with
    def errors(e: CoauthorEdge, path: String): Errs =
      val windowErrs = window(s"$path.window", e.window)
      provenance(s"$path.provenance", e.provenance, RecordKind.CoauthorEdge) ++
        researcher(s"$path.researcherA", e.researcherA) ++
        researcher(s"$path.researcherB", e.researcherB) ++
        canonicalPair(s"$path.researcherA", e.researcherA, e.researcherB) ++
        windowErrs ++
        version(s"$path.policyVersion", e.policyVersion) ++
        when(e.jointPublicationCount < 1)(
          s"$path.jointPublicationCount",
          ErrorCode.NegativeValue,
          "an edge needs at least one joint publication"
        ) ++
        when(e.firstCollaborationYear > e.lastCollaborationYear)(
          s"$path.firstCollaborationYear",
          ErrorCode.InvalidTimeWindow,
          s"first year ${e.firstCollaborationYear} exceeds last year ${e.lastCollaborationYear}"
        ) ++
        when(windowErrs.isEmpty && !(e.window.contains(e.firstCollaborationYear) &&
          e.window.contains(e.lastCollaborationYear)))(
          s"$path.window",
          ErrorCode.InvalidTimeWindow,
          s"collaboration years fall outside window ${e.window.key}"
        ) ++
        when(e.representativeWorkIds == null || e.representativeWorkIds.isEmpty)(
          s"$path.representativeWorkIds",
          ErrorCode.BlankField,
          "at least one supporting work ID is required"
        ) ++
        all(s"$path.representativeWorkIds", e.representativeWorkIds)(work) ++
        when(e.representativeWorkIds != null &&
          e.representativeWorkIds.size.toLong > e.jointPublicationCount)(
          s"$path.representativeWorkIds",
          ErrorCode.Inconsistent,
          "more representative works than joint publications"
        ) ++
        (if windowErrs.nonEmpty then Vector.empty
         else
           matches(
             s"$path.edgeId",
             CoauthorEdgeId.of(e.researcherA, e.researcherB, e.window, e.policyVersion),
             e.edgeId,
             "coauthor edge ID"
           ))

  given Validator[ResearcherMetrics] with
    def errors(m: ResearcherMetrics, path: String): Errs =
      val expectedAvg =
        if m.publicationCount > 0 then m.totalCoauthorOccurrences.toDouble / m.publicationCount
        else 0.0
      provenance(s"$path.provenance", m.provenance, RecordKind.ResearcherMetrics) ++
        researcher(s"$path.researcherId", m.researcherId) ++
        window(s"$path.window", m.window) ++
        nonNegative(s"$path.publicationCount", m.publicationCount) ++
        nonNegative(s"$path.distinctCoauthorCount", m.distinctCoauthorCount) ++
        nonNegative(s"$path.totalCoauthorOccurrences", m.totalCoauthorOccurrences) ++
        nonNegative(s"$path.averageCoauthorsPerPaper", m.averageCoauthorsPerPaper) ++
        nonNegative(s"$path.maximumCoauthorsOnOnePaper", m.maximumCoauthorsOnOnePaper) ++
        nonNegative(s"$path.weightedDegree", m.weightedDegree) ++
        when(m.distinctCoauthorCount > m.totalCoauthorOccurrences)(
          s"$path.distinctCoauthorCount",
          ErrorCode.Inconsistent,
          "C_r cannot exceed T_r"
        ) ++
        when(m.maximumCoauthorsOnOnePaper > m.totalCoauthorOccurrences)(
          s"$path.maximumCoauthorsOnOnePaper",
          ErrorCode.Inconsistent,
          "M_r cannot exceed T_r"
        ) ++
        when(math.abs(m.averageCoauthorsPerPaper - expectedAvg) > 1e-9 * math.max(
          1.0,
          expectedAvg
        ))(
          s"$path.averageCoauthorsPerPaper",
          ErrorCode.Inconsistent,
          s"A_r ${m.averageCoauthorsPerPaper} != T_r / P_r = $expectedAvg"
        ) ++
        when(
          m.publicationCount > 0 && (m.maximumTeamWorkIds == null || m.maximumTeamWorkIds.isEmpty)
        )(
          s"$path.maximumTeamWorkIds",
          ErrorCode.BlankField,
          "works responsible for M_r are required when P_r > 0"
        ) ++
        all(s"$path.maximumTeamWorkIds", m.maximumTeamWorkIds)(work) ++
        graphIdErrors(m, path) ++
        m.bridgeScore.toVector.flatMap(finite(s"$path.bridgeScore", _)) ++
        when(m.bridgeScore.isDefined != m.bridgeMethod.isDefined)(
          s"$path.bridgeMethod",
          ErrorCode.Inconsistent,
          "bridgeScore and bridgeMethod must be both present or both absent"
        ) ++
        m.bridgeMethod.toVector.flatMap(version(s"$path.bridgeMethod", _)) ++
        m.coreness.toVector.flatMap(c => nonNegative(s"$path.coreness", c.toLong)) ++
        version(s"$path.metricVersion", m.metricVersion)

    /** `researcher-metrics-v2` (Phase 6 repair-02, review-02 m2): `componentId` must be a core
      * ComponentId and `communityId`, when present, a core CommunityId. The superseded, still
      * readable `researcher-metrics-v1` keeps its original rule (both only non-blank). Every other
      * version gets the current rule (and is reported as unsupported by `provenance`).
      */
    private def graphIdErrors(m: ResearcherMetrics, path: String): Errs =
      val legacyV1 = m.provenance != null &&
        m.provenance.schemaVersion == SchemaVersions.ResearcherMetricsV1
      if legacyV1 then
        nonBlank(s"$path.componentId", m.componentId) ++
          m.communityId.toVector.flatMap(nonBlank(s"$path.communityId", _))
      else
        id(s"$path.componentId", m.componentId, ComponentId.isValid, "component ID") ++
          m.communityId.toVector.flatMap(c =>
            id(s"$path.communityId", c, CommunityId.isValid, "community ID")
          )

  given Validator[Venue] with
    def errors(v: Venue, path: String): Errs =
      provenance(s"$path.provenance", v.provenance, RecordKind.Venue) ++
        id(s"$path.venueId", v.venueId, VenueId.isValid, "venue ID") ++
        nonBlank(s"$path.name", v.name)

  given Validator[Institution] with
    def errors(i: Institution, path: String): Errs =
      provenance(s"$path.provenance", i.provenance, RecordKind.Institution) ++
        namespaced(s"$path.institutionId", i.institutionId, "institution ID") ++
        nonBlank(s"$path.name", i.name) ++
        i.countryCode.toVector.flatMap(c =>
          when(!c.matches("^[A-Z]{2}$"))(
            s"$path.countryCode",
            ErrorCode.MalformedId,
            s"country code must be two upper-case letters, got '$c'"
          )
        )

  given Validator[Topic] with
    def errors(t: Topic, path: String): Errs =
      provenance(s"$path.provenance", t.provenance, RecordKind.Topic) ++
        namespaced(s"$path.topicId", t.topicId, "topic ID") ++ nonBlank(s"$path.name", t.name)

  given Validator[MatchDecision] with
    def errors(d: MatchDecision, path: String): Errs =
      provenance(s"$path.provenance", d.provenance, RecordKind.MatchDecision) ++
        nonBlank(s"$path.sourceId", d.sourceId) ++
        d.targetId.toVector.flatMap(nonBlank(s"$path.targetId", _)) ++
        confidence(s"$path.confidence", d.confidence) ++
        version(s"$path.policyVersion", d.policyVersion) ++
        d.features.toVector.flatMap((k, v) => finite(s"$path.features.$k", v)) ++
        when(d.reasonCodes == null || d.reasonCodes.isEmpty)(
          s"$path.reasonCodes",
          ErrorCode.BlankField,
          "at least one reason code is required"
        ) ++
        when(
          (d.decision == MatchOutcome.Accepted || d.decision == MatchOutcome.Rejected) &&
            d.targetId.isEmpty
        )(s"$path.targetId", ErrorCode.Inconsistent, s"${d.decision.wire} needs a target ID") ++
        when(d.decision == MatchOutcome.Conflict && d.candidateIds.distinct.size < 2)(
          s"$path.candidateIds",
          ErrorCode.Inconsistent,
          "CONFLICT needs at least two distinct candidates"
        ) ++
        d.targetId.toVector.flatMap(t =>
          when(d.candidateIds.nonEmpty && !d.candidateIds.contains(t))(
            s"$path.targetId",
            ErrorCode.Inconsistent,
            "target ID is not among the candidates"
          )
        ) ++
        when(d.decidedAt == null || Try(java.time.Instant.parse(d.decidedAt)).isFailure)(
          s"$path.decidedAt",
          ErrorCode.BlankField,
          s"decidedAt must be an ISO-8601 instant, got '${d.decidedAt}'"
        )

  given Validator[GraphNode] with
    def errors(n: GraphNode, path: String): Errs =
      val idCheck: String => Boolean = n.nodeType match
        case NodeType.Researcher => ResearcherId.isValid
        case NodeType.Work => WorkId.isValid
        case NodeType.AuthorMention => MentionId.isValid
        case NodeType.TextChunk => ChunkId.isValid
        case _ => IdSyntax.isNamespaced
      provenance(s"$path.provenance", n.provenance, RecordKind.GraphNode) ++
        id(s"$path.nodeId", n.nodeId, idCheck, s"${n.nodeType.wire} node ID") ++
        nonBlank(s"$path.label", n.label)

  given Validator[GraphEdge] with
    def errors(e: GraphEdge, path: String): Errs =
      provenance(s"$path.provenance", e.provenance, RecordKind.GraphEdge) ++
        namespaced(s"$path.fromId", e.fromId, "endpoint ID") ++
        namespaced(s"$path.toId", e.toId, "endpoint ID") ++
        version(s"$path.policyVersion", e.policyVersion) ++
        (if e.edgeType.undirected then canonicalPair(s"$path.fromId", e.fromId, e.toId)
         else when(e.fromId == e.toId)(s"$path.toId", ErrorCode.SelfPair, "self-loop")) ++
        matches(
          s"$path.edgeId",
          GraphEdgeId.of(e.edgeType, e.fromId, e.toId, e.policyVersion, e.sourceEvidenceIds),
          e.edgeId,
          "graph edge ID"
        ) ++
        (if e.edgeType == EdgeType.CoauthoredWith then coauthoredWithErrors(e, path)
         else Vector.empty)

    /** Spec line 664: COAUTHORED_WITH edges carry jointPublicationCount (integer >= 1) and
      * firstCollaborationYear <= lastCollaborationYear (four-digit years) as properties.
      */
    private def coauthoredWithErrors(e: GraphEdge, path: String): Errs =
      val props = Option(e.properties).getOrElse(Map.empty[String, String])
      def intProp(key: String): (Errs, Option[Long]) =
        val p = s"$path.properties.$key"
        props.get(key) match
          case None =>
            (Vector(ValidationError(p, ErrorCode.BlankField, "required on COAUTHORED_WITH")), None)
          case Some(v) =>
            v.toLongOption match
              case None =>
                (
                  Vector(ValidationError(p, ErrorCode.Inconsistent, s"not an integer: '$v'")),
                  None
                )
              case some => (Vector.empty, some)
      val (countErrs, count) = intProp("jointPublicationCount")
      val (firstErrs, first) = intProp("firstCollaborationYear")
      val (lastErrs, last) = intProp("lastCollaborationYear")
      def yearErrs(key: String, y: Option[Long]): Errs =
        y.toVector.flatMap(v =>
          when(v < Validation.MinYear || v > Validation.MaxYear)(
            s"$path.properties.$key",
            ErrorCode.InvalidTimeWindow,
            s"year must have four digits, got $v"
          )
        )
      countErrs ++ firstErrs ++ lastErrs ++
        count.toVector.flatMap(c =>
          when(c < 1)(
            s"$path.properties.jointPublicationCount",
            ErrorCode.NegativeValue,
            "an edge needs at least one joint publication"
          )
        ) ++
        yearErrs("firstCollaborationYear", first) ++
        yearErrs("lastCollaborationYear", last) ++
        (for f <- first; l <- last if f > l
        yield ValidationError(
          s"$path.properties.firstCollaborationYear",
          ErrorCode.InvalidTimeWindow,
          s"first year $f exceeds last year $l"
        )).toVector

  given Validator[EvidenceItem] with
    def errors(e: EvidenceItem, path: String): Errs =
      provenance(s"$path.provenance", e.provenance, RecordKind.Evidence) ++
        id(s"$path.evidenceId", e.evidenceId, EvidenceId.isValid, "evidence ID") ++
        e.workId.toVector.flatMap(work(s"$path.workId", _)) ++
        nonBlank(s"$path.sourceUri", e.sourceUri) ++
        e.chunkId.toVector.flatMap(id(s"$path.chunkId", _, ChunkId.isValid, "chunk ID")) ++
        e.score.toVector.flatMap(finite(s"$path.score", _)) ++
        when(e.evidenceType == EvidenceType.TextChunk && e.chunkId.isEmpty)(
          s"$path.chunkId",
          ErrorCode.Inconsistent,
          "TEXT_CHUNK evidence needs a chunk ID"
        ) ++
        when(e.evidenceType == EvidenceType.GraphPath && e.graphPath.forall(_.size < 2))(
          s"$path.graphPath",
          ErrorCode.Inconsistent,
          "GRAPH_PATH evidence needs a path of at least two nodes"
        ) ++
        textHashErrors(e, path)

    private def textHashErrors(e: EvidenceItem, path: String): Errs =
      (e.text, e.textHash) match
        case (Some(t), Some(h)) =>
          contentHash(s"$path.textHash", h) ++
            when(ContentHash.isValid(h) && ContentHash.of(t) != h)(
              s"$path.textHash",
              ErrorCode.IdMismatch,
              "textHash does not match text"
            )
        case (Some(_), None) =>
          Vector(ValidationError(s"$path.textHash", ErrorCode.BlankField, "text needs a textHash"))
        case (None, Some(h)) => contentHash(s"$path.textHash", h)
        case (None, None) => Vector.empty

  given Validator[EvidenceBundle] with
    def errors(b: EvidenceBundle, path: String): Errs =
      val ev = summon[Validator[EvidenceItem]]
      val allIds = (b.graphEvidence ++ b.semanticContext).map(_.evidenceId)
      provenance(s"$path.provenance", b.provenance, RecordKind.EvidenceBundle) ++
        nonBlank(s"$path.queryId", b.queryId) ++
        all(s"$path.researcherIds", b.researcherIds)(researcher) ++
        all(s"$path.graphEvidence", b.graphEvidence)((p, e) =>
          ev.errors(e, p) ++ when(e.evidenceType.isSemantic)(
            s"$p.evidenceType",
            ErrorCode.Inconsistent,
            s"${e.evidenceType.wire} is semantic context, not graph evidence"
          )
        ) ++
        all(s"$path.semanticContext", b.semanticContext)((p, e) =>
          ev.errors(e, p) ++ when(!e.evidenceType.isSemantic)(
            s"$p.evidenceType",
            ErrorCode.Inconsistent,
            s"${e.evidenceType.wire} is graph evidence, not semantic context"
          )
        ) ++
        distinct(s"$path.evidenceIds", allIds) ++
        matches(s"$path.bundleId", BundleId.of(b.queryId, allIds), b.bundleId, "bundle ID")

  private def listAtMost(path: String, xs: Vector[?], max: Int, what: String): Errs =
    when(xs != null && xs.size > max)(
      path,
      ErrorCode.Inconsistent,
      s"at most $max $what allowed, got ${xs.size}"
    )

  /** Free-text plan entries (topics, institutions, venues): non-blank and distinct, bounded. */
  private def textList(path: String, xs: Vector[String], max: Int, what: String): Errs =
    all(path, xs)((p, s) => nonBlank(p, s)) ++ distinct(path, xs) ++ listAtMost(path, xs, max, what)

  /** Names a [[OperationTarget]] must carry, by operation: (minimum, maximum). */
  private def nameCount(op: QueryOperation): (Int, Int) = op match
    case QueryOperation.ShortestPath => (2, 2)
    case QueryOperation.CommunityComparison => (2, QueryPlanContract.MaxResearcherNames)
    case QueryOperation.DirectCoauthors | QueryOperation.ComponentLookup =>
      (1, QueryPlanContract.MaxResearcherNames)
    case _ => (0, QueryPlanContract.MaxResearcherNames)

  private def takesResultLimit(op: QueryOperation): Boolean = op match
    case QueryOperation.ResearcherRanking | QueryOperation.BridgeRanking |
        QueryOperation.DirectCoauthors => true
    case _ => false

  private def targetErrors(q: QueryPlan, t: OperationTarget, path: String): Errs =
    if t == null then Vector(ValidationError(path, ErrorCode.BlankField, "target is missing"))
    else
      val op = t.operation
      val planNames = Option(q.researcherNames).getOrElse(Vector.empty)
      val names = Option(t.researcherNames).getOrElse(Vector.empty)
      val opErrs =
        if op == null then
          Vector(ValidationError(s"$path.operation", ErrorCode.BlankField, "operation is missing"))
        else
          val (min, max) = nameCount(op)
          when(q.operations != null && !q.operations.contains(op))(
            s"$path.operation",
            ErrorCode.Inconsistent,
            s"${op.wire} is not one of the plan's operations"
          ) ++
            when(names.size < min || names.size > max)(
              s"$path.researcherNames",
              ErrorCode.Inconsistent,
              s"${op.wire} needs " + (if min == max then s"exactly $min" else s"$min to $max") +
                s" researcher names, got ${names.size}"
            ) ++
            (op match
              case QueryOperation.ResearcherRanking =>
                when(t.rankingMetric.isEmpty)(
                  s"$path.rankingMetric",
                  ErrorCode.BlankField,
                  "RESEARCHER_RANKING needs a ranking metric"
                )
              case QueryOperation.BridgeRanking =>
                when(t.rankingMetric.exists(_ != CollaborationMetric.Bridge))(
                  s"$path.rankingMetric",
                  ErrorCode.Inconsistent,
                  "BRIDGE_RANKING ranks by BRIDGE or names no metric"
                )
              case _ =>
                when(t.rankingMetric.isDefined)(
                  s"$path.rankingMetric",
                  ErrorCode.Inconsistent,
                  s"${op.wire} takes no ranking metric"
                )) ++
            when(t.resultLimit.isDefined && !takesResultLimit(op))(
              s"$path.resultLimit",
              ErrorCode.Inconsistent,
              s"${op.wire} takes no result limit"
            )
      opErrs ++
        all(s"$path.researcherNames", names)((p, s) => trimmedValue(p, s)) ++
        distinct(s"$path.researcherNames", names) ++
        names.filterNot(planNames.contains).distinct.map(n =>
          ValidationError(
            s"$path.researcherNames",
            ErrorCode.Inconsistent,
            s"'$n' is not in the plan's researcherNames"
          )
        ) ++
        t.resultLimit.toVector.flatMap(n =>
          when(n < 1 || (q.limits != null && q.limits.graphLimit >= 1 && n > q.limits.graphLimit))(
            s"$path.resultLimit",
            ErrorCode.Inconsistent,
            s"must be in [1, limits.graphLimit], got $n"
          )
        )

  given Validator[QueryPlan] with
    def errors(q: QueryPlan, path: String): Errs =
      val windows = Option(q.windows).getOrElse(Vector.empty)
      val temporal =
        q.operations != null && q.operations.contains(QueryOperation.TemporalComparison)
      provenance(s"$path.provenance", q.provenance, RecordKind.QueryPlan) ++
        nonBlank(s"$path.queryId", q.queryId) ++
        when(q.operations == null || q.operations.isEmpty)(
          s"$path.operations",
          ErrorCode.BlankField,
          "a plan needs at least one operation"
        ) ++
        when(q.operations != null && q.operations.distinct.size != q.operations.size)(
          s"$path.operations",
          ErrorCode.DuplicateId,
          "operations must be distinct"
        ) ++
        all(s"$path.researcherNames", q.researcherNames)((p, s) => trimmedValue(p, s)) ++
        distinct(s"$path.researcherNames", q.researcherNames) ++
        listAtMost(
          s"$path.researcherNames",
          q.researcherNames,
          QueryPlanContract.MaxResearcherNames,
          "researcher names"
        ) ++
        all(s"$path.targets", q.targets)((p, t) => targetErrors(q, t, p)) ++
        (if q.targets == null then Vector.empty
         else
           val ops = q.targets.filter(_ != null).map(_.operation)
           when(ops.distinct.size != ops.size)(
             s"$path.targets",
             ErrorCode.DuplicateId,
             "at most one target per operation"
           )) ++
        all(s"$path.windows", q.windows)((p, w) => window(p, w)) ++
        when(q.windows != null && windows.distinct.size != windows.size)(
          s"$path.windows",
          ErrorCode.DuplicateId,
          "windows must be distinct"
        ) ++
        listAtMost(s"$path.windows", q.windows, QueryPlanContract.MaxWindows, "windows") ++
        when(q.windows != null && temporal && windows.size < 2)(
          s"$path.windows",
          ErrorCode.Inconsistent,
          "TEMPORAL_COMPARISON needs at least two windows"
        ) ++
        when(q.windows != null && !temporal && windows.size > 1)(
          s"$path.windows",
          ErrorCode.Inconsistent,
          "more than one window needs the TEMPORAL_COMPARISON operation"
        ) ++
        textList(s"$path.topics", q.topics, QueryPlanContract.MaxTopics, "topics") ++
        textList(
          s"$path.institutions",
          q.institutions,
          QueryPlanContract.MaxInstitutions,
          "institutions"
        ) ++
        textList(s"$path.venues", q.venues, QueryPlanContract.MaxVenues, "venues") ++
        when(q.limits.graphLimit < 1)(
          s"$path.limits.graphLimit",
          ErrorCode.NegativeValue,
          "must be >= 1"
        ) ++
        when(q.limits.vectorLimit < 0)(
          s"$path.limits.vectorLimit",
          ErrorCode.NegativeValue,
          "must be >= 0"
        ) ++
        when(q.limits.maxPathDepth < 1)(
          s"$path.limits.maxPathDepth",
          ErrorCode.NegativeValue,
          "must be >= 1"
        ) ++
        version(s"$path.planVersion", q.planVersion)

  /** Model IDs and versions such as `amazon.titan-embed-text-v2:0` or `2024-05`: 1 to 128
    * characters of letters, digits, and `. _ : / @ -` (same rule as the model-call identities).
    */
  private val ModelToken = "^[A-Za-z0-9][A-Za-z0-9._:/@-]{0,127}$".r

  private val SessionIdPattern = IdSyntax.hashed("qs")

  private def modelToken(path: String, s: String): Errs =
    when(s == null || !ModelToken.matches(s))(
      path,
      ErrorCode.MalformedId,
      s"'$s' is not 1 to 128 allowed characters"
    )

  private def stageErrors(s: StageAudit, path: String): Errs =
    if s == null then Vector(ValidationError(path, ErrorCode.BlankField, "stage is missing"))
    else
      val usesModelFields = s.inputTokens.isDefined || s.outputTokens.isDefined ||
        s.modelId.isDefined || s.modelVersion.isDefined || s.promptVersion.isDefined ||
        s.outputSchemaVersion.isDefined
      when(s.stage == null)(s"$path.stage", ErrorCode.BlankField, "stage is missing") ++
        nonNegative(s"$path.latencyMs", s.latencyMs) ++
        when(s.retryCount < 0)(s"$path.retryCount", ErrorCode.NegativeValue, "must be >= 0") ++
        s.inputTokens.toVector.flatMap(n => nonNegative(s"$path.inputTokens", n.toLong)) ++
        s.outputTokens.toVector.flatMap(n => nonNegative(s"$path.outputTokens", n.toLong)) ++
        s.modelId.toVector.flatMap(modelToken(s"$path.modelId", _)) ++
        s.modelVersion.toVector.flatMap(modelToken(s"$path.modelVersion", _)) ++
        s.promptVersion.toVector.flatMap(version(s"$path.promptVersion", _)) ++
        s.outputSchemaVersion.toVector.flatMap(version(s"$path.outputSchemaVersion", _)) ++
        when(s.stage != null && !s.stage.mayUseModel && usesModelFields)(
          path,
          ErrorCode.Inconsistent,
          s"${s.stage.wire} does not use a model: no tokens, model, prompt or schema version"
        ) ++
        when((s.inputTokens.isDefined || s.outputTokens.isDefined) && s.modelId.isEmpty)(
          s"$path.modelId",
          ErrorCode.Inconsistent,
          "token counts need the model identity"
        )

  given Validator[QueryAudit] with
    def errors(a: QueryAudit, path: String): Errs =
      val stages =
        Option(a.stages).getOrElse(Vector.empty).filter(s => s != null && s.stage != null)
      val c = a.verificationCounts
      val countErrs =
        if c == null then
          Vector(ValidationError(s"$path.verificationCounts", ErrorCode.BlankField, "missing"))
        else
          Vector(
            "verified" -> c.verified,
            "partiallySupported" -> c.partiallySupported,
            "unsupported" -> c.unsupported,
            "conflicting" -> c.conflicting
          ).flatMap((n, v) =>
            when(v < 0)(s"$path.verificationCounts.$n", ErrorCode.NegativeValue, "must be >= 0")
          ) ++
            (a.verificationStatus match
              case None =>
                when(c.total != 0)(
                  s"$path.verificationCounts",
                  ErrorCode.Inconsistent,
                  "verification did not run: all counts must be 0"
                )
              case Some(VerificationStatus.Verified) =>
                when(c.verified < 1 || c.partiallySupported != 0 || c.unsupported != 0 ||
                  c.conflicting != 0)(
                  s"$path.verificationCounts",
                  ErrorCode.Inconsistent,
                  "a VERIFIED answer has at least one verified claim and no other status"
                )
              case Some(_) => Vector.empty)
      provenance(s"$path.provenance", a.provenance, RecordKind.QueryAudit) ++
        nonBlank(s"$path.queryId", a.queryId) ++
        a.sessionId.toVector.flatMap(s =>
          id(s"$path.sessionId", s, SessionIdPattern.matches(_), "session ID")
        ) ++
        contentHash(s"$path.planHash", a.planHash) ++
        all(s"$path.researcherIds", a.researcherIds)(researcher) ++
        distinct(s"$path.researcherIds", a.researcherIds) ++
        a.evidenceBundleId.toVector.flatMap(id(
          s"$path.evidenceBundleId",
          _,
          BundleId.isValid,
          "bundle ID"
        )) ++
        all(s"$path.evidenceIds", a.evidenceIds)((p, s) =>
          id(p, s, EvidenceId.isValid, "evidence ID")
        ) ++
        distinct(s"$path.evidenceIds", a.evidenceIds) ++
        when(a.evidenceBundleId.isEmpty && a.evidenceIds != null && a.evidenceIds.nonEmpty)(
          s"$path.evidenceIds",
          ErrorCode.Inconsistent,
          "evidence IDs need the evidence bundle ID"
        ) ++
        all(s"$path.metricVersions", a.metricVersions)(version) ++
        distinct(s"$path.metricVersions", a.metricVersions) ++
        a.graphRunId.toVector.flatMap(id(s"$path.graphRunId", _, RunId.isValid, "run ID")) ++
        when(a.stages == null || a.stages.isEmpty)(
          s"$path.stages",
          ErrorCode.BlankField,
          "an audit needs at least one stage"
        ) ++
        all(s"$path.stages", a.stages)((p, s) => stageErrors(s, p)) ++
        when(stages.map(_.stage).distinct.size != stages.size)(
          s"$path.stages",
          ErrorCode.DuplicateId,
          "each stage at most once; count repeats in retryCount"
        ) ++
        when(stages.map(_.stage.ordinal) != stages.map(_.stage.ordinal).sorted)(
          s"$path.stages",
          ErrorCode.Inconsistent,
          "stages must be in execution order: " + QueryStage.values.map(_.wire).mkString(", ")
        ) ++
        nonNegative(s"$path.totalLatencyMs", a.totalLatencyMs) ++
        when(stages.nonEmpty && a.totalLatencyMs < stages.map(_.latencyMs).max)(
          s"$path.totalLatencyMs",
          ErrorCode.Inconsistent,
          "total latency is below the longest stage"
        ) ++
        countErrs ++
        when(a.verificationStatus.isDefined && a.answerHash.isEmpty)(
          s"$path.answerHash",
          ErrorCode.Inconsistent,
          "a verified answer needs its hash"
        ) ++
        a.answerHash.toVector.flatMap(contentHash(s"$path.answerHash", _)) ++
        a.abstentionReason.toVector.flatMap(r => trimmedValue(s"$path.abstentionReason", r)) ++
        when(a.answerHash.isEmpty && a.abstentionReason.isEmpty)(
          path,
          ErrorCode.Inconsistent,
          "an audit records an outcome: an answer hash or an abstention reason"
        )

  given Validator[AnswerClaim] with
    def errors(c: AnswerClaim, path: String): Errs =
      val supported = c.verificationStatus == VerificationStatus.Verified ||
        c.verificationStatus == VerificationStatus.PartiallySupported
      provenance(s"$path.provenance", c.provenance, RecordKind.AnswerClaim) ++
        nonBlank(s"$path.claimId", c.claimId) ++
        nonBlank(s"$path.text", c.text) ++
        all(s"$path.evidenceIds", c.evidenceIds)((p, s) =>
          id(p, s, EvidenceId.isValid, "evidence ID")
        ) ++
        when(supported && c.evidenceIds.isEmpty)(
          s"$path.evidenceIds",
          ErrorCode.Inconsistent,
          s"${c.verificationStatus.wire} claims must cite evidence"
        ) ++
        when(!supported && c.uncertainty.forall(_.trim.isEmpty))(
          s"$path.uncertainty",
          ErrorCode.Inconsistent,
          s"${c.verificationStatus.wire} claims must state their uncertainty"
        )

  given Validator[AnswerResponse] with
    def errors(r: AnswerResponse, path: String): Errs =
      val cv = summon[Validator[AnswerClaim]]
      val allVerified = r.claims.forall(_.verificationStatus == VerificationStatus.Verified)
      provenance(s"$path.provenance", r.provenance, RecordKind.AnswerResponse) ++
        nonBlank(s"$path.queryId", r.queryId) ++
        nonBlank(s"$path.summary", r.summary) ++
        id(s"$path.evidenceBundleId", r.evidenceBundleId, BundleId.isValid, "bundle ID") ++
        all(s"$path.claims", r.claims)((p, c) => cv.errors(c, p)) ++
        distinct(s"$path.claims", r.claims.map(_.claimId)) ++
        when(r.verificationStatus == VerificationStatus.Verified && r.claims.isEmpty)(
          s"$path.claims",
          ErrorCode.Inconsistent,
          "a VERIFIED answer needs at least one claim"
        ) ++
        when(r.verificationStatus == VerificationStatus.Verified && !allVerified)(
          s"$path.verificationStatus",
          ErrorCode.Inconsistent,
          "an answer is VERIFIED only when every claim is VERIFIED"
        ) ++
        when(
          r.provenance != null && (r.provenance.promptVersion.isEmpty || r.provenance.modelVersion.isEmpty)
        )(
          s"$path.provenance",
          ErrorCode.MissingProvenance,
          "a synthesized answer needs promptVersion and modelVersion"
        )

  given Validator[RunManifest] with
    override def requiresProvenance: Boolean = false
    def errors(m: RunManifest, path: String): Errs =
      when(m.manifestVersion != SchemaVersions.RunManifest)(
        s"$path.manifestVersion",
        ErrorCode.UnsupportedSchemaVersion,
        s"run manifest version '${m.manifestVersion}' is not supported"
      ) ++
        version(s"$path.stage", m.stage) ++
        nonBlank(s"$path.codeVersion", m.codeVersion) ++
        contentHash(s"$path.configDigest", m.configDigest) ++
        m.policyVersion.toVector.flatMap(version(s"$path.policyVersion", _)) ++
        when(m.attempt < 1)(s"$path.attempt", ErrorCode.NegativeValue, "attempt is 1-based") ++
        when(m.inputs == null || m.inputs.isEmpty)(
          s"$path.inputs",
          ErrorCode.MissingProvenance,
          "a run manifest needs at least one input"
        ) ++
        all(s"$path.inputs", m.inputs)((p, i) =>
          nonBlank(s"$p.snapshot", i.snapshot) ++ nonBlank(s"$p.uri", i.uri) ++
            contentHash(s"$p.sha256", i.sha256)
        )

  /** Runtime bound check for a v2 plan: the four-argument check plus the window count against the
    * configured cap (`graph.max_windows`, `GraphSettings.maxWindows`).
    */
  def withinBounds(
      q: QueryPlan,
      maxGraphLimit: Int,
      maxVectorLimit: Int,
      maxPathDepth: Int,
      maxWindows: Int
  ): Errs =
    withinBounds(q, maxGraphLimit, maxVectorLimit, maxPathDepth) ++
      when(q.windows.size > maxWindows)(
        "$.windows",
        ErrorCode.Inconsistent,
        s"${q.windows.size} windows exceed configured maximum $maxWindows"
      )

  /** Runtime bound check: a plan must stay inside the configured query bounds. */
  def withinBounds(q: QueryPlan, maxGraphLimit: Int, maxVectorLimit: Int, maxPathDepth: Int): Errs =
    when(q.limits.graphLimit > maxGraphLimit)(
      "$.limits.graphLimit",
      ErrorCode.Inconsistent,
      s"exceeds configured maximum $maxGraphLimit"
    ) ++ when(q.limits.vectorLimit > maxVectorLimit)(
      "$.limits.vectorLimit",
      ErrorCode.Inconsistent,
      s"exceeds configured maximum $maxVectorLimit"
    ) ++ when(q.limits.maxPathDepth > maxPathDepth)(
      "$.limits.maxPathDepth",
      ErrorCode.Inconsistent,
      s"exceeds configured maximum $maxPathDepth"
    )
