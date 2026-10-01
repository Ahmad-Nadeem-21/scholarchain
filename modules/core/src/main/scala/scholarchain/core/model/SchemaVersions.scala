package scholarchain.core.model

/** Record kinds and their wire schema versions.
  *
  * Every record carries its schema version in `provenance.schemaVersion` (the spec's evidence
  * example puts `"schemaVersion": "evidence-v1"` inside provenance). A wire-format change to a
  * record requires a new version here, a new frozen example under
  * `modules/core/src/test/resources/wire/`, and an explicit decision about whether the old version
  * stays readable. Validation rejects any version not in `supported`.
  */
enum RecordKind(val current: String):
  case Work extends RecordKind("work-v1")
  case AuthorMention extends RecordKind("author-mention-v1")
  case CanonicalResearcher extends RecordKind("canonical-researcher-v1")
  case Authorship extends RecordKind("authorship-v1")
  case PublicationTeam extends RecordKind("publication-team-v1")
  case CoauthorPairCandidate extends RecordKind("coauthor-pair-candidate-v1")
  case CoauthorEdge extends RecordKind("coauthor-edge-v1")
  case ResearcherMetrics extends RecordKind("researcher-metrics-v1")
  case Venue extends RecordKind("venue-v1")
  case Institution extends RecordKind("institution-v1")
  case Topic extends RecordKind("topic-v1")
  case MatchDecision extends RecordKind("match-decision-v1")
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
