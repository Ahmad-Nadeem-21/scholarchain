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
    val dups = xs.diff(xs.distinct).distinct
    when(dups.nonEmpty)(path, ErrorCode.DuplicateId, s"duplicate values ${dups.mkString(", ")}")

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
        )

  given Validator[WorkRecord] with
    def errors(w: WorkRecord, path: String): Errs =
      provenance(s"$path.provenance", w.provenance, RecordKind.Work) ++
        work(s"$path.workId", w.workId) ++
        nonBlank(s"$path.sourceRecordId", w.sourceRecordId) ++
        nonBlank(s"$path.title", w.title) ++
        nonBlank(s"$path.normalizedTitle", w.normalizedTitle) ++
        w.year.toVector.flatMap(year(s"$path.year", _)) ++
        w.venueId.toVector.flatMap(namespaced(s"$path.venueId", _, "venue ID")) ++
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
        distinct(s"$path.authors", w.authors.map(_.mentionId))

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
    //   - UNRESOLVED attributes the mention only to its own provisional singleton identity,
    //     ResearcherId.provisional(provenance.policyVersion, mentionId); never to an external
    //     (orcid:, openalex:) or another cluster's scr: identity. This prevents a silent merge.
    private def outcomeErrors(a: AuthorshipRecord, path: String): Errs =
      a.matchOutcome match
        case MatchOutcome.Rejected | MatchOutcome.Conflict =>
          Vector(ValidationError(
            s"$path.matchOutcome",
            ErrorCode.Inconsistent,
            s"a ${a.matchOutcome.wire} match cannot attribute authorship"
          ))
        case MatchOutcome.Unresolved =>
          val expected =
            Option(a.provenance).flatMap(_.policyVersion) match
              case None => Left("UNRESOLVED authorship needs provenance.policyVersion")
              case Some(pv) => ResearcherId.provisional(pv, a.mentionId)
          matches(
            s"$path.researcherId",
            expected,
            a.researcherId,
            "UNRESOLVED researcher ID (must be the mention's provisional identity)"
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

  given Validator[CoauthorPairCandidate] with
    def errors(c: CoauthorPairCandidate, path: String): Errs =
      provenance(s"$path.provenance", c.provenance, RecordKind.CoauthorPairCandidate) ++
        work(s"$path.workId", c.workId) ++
        c.year.toVector.flatMap(year(s"$path.year", _)) ++
        id(s"$path.mentionA", c.mentionA, MentionId.isValid, "mention ID") ++
        id(s"$path.mentionB", c.mentionB, MentionId.isValid, "mention ID") ++
        canonicalPair(s"$path.mentionA", c.mentionA, c.mentionB) ++
        when(c.teamSize < 2)(
          s"$path.teamSize",
          ErrorCode.Inconsistent,
          "a pair needs a team of >= 2"
        )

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
        nonBlank(s"$path.componentId", m.componentId) ++
        m.communityId.toVector.flatMap(nonBlank(s"$path.communityId", _)) ++
        m.bridgeScore.toVector.flatMap(finite(s"$path.bridgeScore", _)) ++
        when(m.bridgeScore.isDefined != m.bridgeMethod.isDefined)(
          s"$path.bridgeMethod",
          ErrorCode.Inconsistent,
          "bridgeScore and bridgeMethod must be both present or both absent"
        ) ++
        m.bridgeMethod.toVector.flatMap(version(s"$path.bridgeMethod", _)) ++
        m.coreness.toVector.flatMap(c => nonNegative(s"$path.coreness", c.toLong)) ++
        version(s"$path.metricVersion", m.metricVersion)

  given Validator[Venue] with
    def errors(v: Venue, path: String): Errs =
      provenance(s"$path.provenance", v.provenance, RecordKind.Venue) ++
        namespaced(s"$path.venueId", v.venueId, "venue ID") ++ nonBlank(s"$path.name", v.name)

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

  given Validator[QueryPlan] with
    def errors(q: QueryPlan, path: String): Errs =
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
        q.window.toVector.flatMap(window(s"$path.window", _)) ++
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
