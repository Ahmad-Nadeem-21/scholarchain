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
  *   - Phase 6 repair-01/02 (human decision, review-02 m1): `scr:v2` researcher IDs are accepted by
  *     ResearcherId.isValid and intentionally did NOT bump any record schema, because the value is
  *     self-describing (its own ID-scheme version and hashing domain) and the wire shape and the
  *     field meaning (a researcher identity) are unchanged.
  *   - Phase 6 repair-02 (human decision, review-02 m2): `researcher-metrics-v2`. Same JSON shape
  *     as v1, narrower value domain: `componentId` must be a core ComponentId (`cmp:v1:<hex>`) and
  *     `communityId`, when present, a core CommunityId (`cmty:v1:<hex>`); v1 only required them to
  *     be non-blank. Human decision (Phase 6 repair-02, final): v1 stays readable (superseded) and
  *     is validated exactly as before (non-blank IDs), because its shape is identical and rejecting
  *     it would gain nothing; see SchemaVersions.stillReadable. Producers write v2.
  *   - Phase 9 step 9-0 (human decision D-02): `query-plan-v2` (replaces `window` with an ordered,
  *     bounded `windows` list for TEMPORAL_COMPARISON; replaces the single `rankingMetric` with
  *     typed per-operation `targets`: researcher names, ranking metric, result limit). The v1 form
  *     is NOT readable by this build: its JSON lacks the required `windows` and `targets`, and its
  *     version string is rejected. No v1 plan was ever persisted as a record (storage keeps only a
  *     plan hash and limits). New kind `query-audit-v1` (one query's audit record).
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
  case ResearcherMetrics extends RecordKind("researcher-metrics-v2")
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
  case QueryPlan extends RecordKind("query-plan-v2")
  case QueryAudit extends RecordKind("query-audit-v1")
  case AnswerClaim extends RecordKind("answer-claim-v1")
  case AnswerResponse extends RecordKind("answer-response-v1")

  /** Versions this build reads and validates: the current version plus any older version that a
    * recorded decision keeps readable (SchemaVersions.stillReadable).
    */
  def supported: Set[String] = Set(current) ++ SchemaVersions.stillReadable(this)

object SchemaVersions:
  /** Version of the run-manifest wire format (the manifest is the provenance root). */
  val RunManifest: String = "run-manifest-v1"

  /** The plan version a planner stamps on a `query-plan-v2` plan (`QueryPlan.planVersion`). The
    * validator only requires a version token; the planner (rag) writes this value.
    */
  val QueryPlanVersion: String = "plan-v2"

  /** Version of the configuration file contract (`config_version` key). */
  val ConfigContract: Int = 1

  /** Superseded `researcher-metrics` version, still readable (see the version history). */
  val ResearcherMetricsV1: String = "researcher-metrics-v1"

  /** Older versions of a kind that this build still reads, by recorded decision. Every other
    * superseded version is rejected as an unsupported schema version.
    */
  def stillReadable(kind: RecordKind): Set[String] = kind match
    case RecordKind.ResearcherMetrics => Set(ResearcherMetricsV1)
    case _ => Set.empty

  def isSupported(kind: RecordKind, version: String): Boolean = kind.supported.contains(version)
