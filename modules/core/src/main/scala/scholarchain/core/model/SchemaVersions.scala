package scholarchain.core.model

/** Record kinds and their wire schema versions.
  *
  * Every record carries its schema version in `provenance.schemaVersion` (the spec's evidence
  * example puts `"schemaVersion": "evidence-v1"` inside provenance). A wire-format change to a
  * record requires a new version here, a new frozen example under
  * `modules/core/src/test/resources/wire/`, and an explicit decision about whether the old version
  * stays readable. Validation rejects any version not in `supported`.
  *
  * Version history:
  *   - Phase 4 repair-01: `work-v2` (adds recordType, eeLinks, urls, venueName, externalIds,
  *     topicIds; authors must be in position order 1..n), `author-mention-v2` (adds
  *     affiliationIds), `coauthor-pair-candidate-v2` (adds positionA, positionB, sameSourceAuthor).
  *     New kinds: `publication-mention-team-v1`, `match-candidate-v1`, `source-author-profile-v1`.
  *     Decision: the v1 versions of the three changed kinds are NOT readable by this build. Their
  *     JSON lacks required v2 fields, so decoding fails, and their version string is rejected. No
  *     v1 data was ever accepted as a phase output.
  *   - Human-approved decision (Phase 4, repair-02): the v1 forms of `work`, `author-mention`, and
  *     `coauthor-pair-candidate` are deliberately no longer readable. The human approved this
  *     because no v1 outputs had been accepted.
  */
enum RecordKind(val current: String):
  case Work extends RecordKind("work-v2")
  case AuthorMention extends RecordKind("author-mention-v2")
  case CanonicalResearcher extends RecordKind("canonical-researcher-v1")
  case Authorship extends RecordKind("authorship-v1")
  case PublicationTeam extends RecordKind("publication-team-v1")
  case PublicationMentionTeam extends RecordKind("publication-mention-team-v1")
  case CoauthorPairCandidate extends RecordKind("coauthor-pair-candidate-v2")
  case CoauthorEdge extends RecordKind("coauthor-edge-v1")
  case ResearcherMetrics extends RecordKind("researcher-metrics-v1")
  case Venue extends RecordKind("venue-v1")
  case Institution extends RecordKind("institution-v1")
  case Topic extends RecordKind("topic-v1")
  case MatchCandidate extends RecordKind("match-candidate-v1")
  case MatchDecision extends RecordKind("match-decision-v1")
  case SourceAuthorProfile extends RecordKind("source-author-profile-v1")
  case GraphNode extends RecordKind("graph-node-v1")
  case GraphEdge extends RecordKind("graph-edge-v1")
  case Evidence extends RecordKind("evidence-v1")
  case EvidenceBundle extends RecordKind("evidence-bundle-v1")
  case QueryPlan extends RecordKind("query-plan-v1")
  case AnswerClaim extends RecordKind("answer-claim-v1")
  case AnswerResponse extends RecordKind("answer-response-v1")

  /** Versions this build reads and validates. Only the current version exists today. */
  def supported: Set[String] = Set(current)

object SchemaVersions:
  /** Version of the run-manifest wire format (the manifest is the provenance root). */
  val RunManifest: String = "run-manifest-v1"

  /** Version of the configuration file contract (`config_version` key). */
  val ConfigContract: Int = 1

  def isSupported(kind: RecordKind, version: String): Boolean = kind.supported.contains(version)
