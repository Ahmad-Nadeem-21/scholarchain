package scholarchain.core.model

import upickle.default.{ReadWriter, readwriter}

/** Shared wire encoding for ScholarChain enums.
  *
  * Every enum case has an explicit, frozen `wire` string. JSON carries only that string, so a Scala
  * rename never changes the wire format. An unknown wire string is a decode error, never a silent
  * default.
  */
object WireEnum:
  def readWriter[E](typeName: String, values: Array[E], wire: E => String): ReadWriter[E] =
    val byWire: Map[String, E] = values.iterator.map(v => wire(v) -> v).toMap
    require(byWire.size == values.length, s"$typeName: duplicate wire values")
    readwriter[String].bimap[E](
      wire,
      s =>
        byWire.getOrElse(
          s,
          throw new IllegalArgumentException(s"unknown $typeName wire value '$s'")
        )
    )

  def parse[E](typeName: String, values: Array[E], wire: E => String)(
      s: String
  ): Either[String, E] =
    values.find(v => wire(v) == s).toRight(s"unknown $typeName wire value '$s'")

/** Source dataset of a record. Wire values equal the dataset IDs in
  * `datasets/dataset-manifest.yaml`. `Scholarchain` marks records derived by a ScholarChain
  * pipeline stage or runtime workflow.
  */
enum SourceType(val wire: String):
  case Dblp extends SourceType("dblp")
  case OpenAlex extends SourceType("openalex")
  case Orcid extends SourceType("orcid")
  case Crossref extends SourceType("crossref")
  case SemanticScholar extends SourceType("semantic_scholar")
  case Scholarchain extends SourceType("scholarchain")

object SourceType:
  given ReadWriter[SourceType] = WireEnum.readWriter("SourceType", values, _.wire)
  def parse(s: String): Either[String, SourceType] = WireEnum.parse("SourceType", values, _.wire)(s)

/** Entity-resolution outcome. All four are required and kept distinct (spec, entity linkage
  * policy).
  */
enum MatchOutcome(val wire: String):
  case Accepted extends MatchOutcome("ACCEPTED")
  case Rejected extends MatchOutcome("REJECTED")
  case Unresolved extends MatchOutcome("UNRESOLVED")
  case Conflict extends MatchOutcome("CONFLICT")

object MatchOutcome:
  given ReadWriter[MatchOutcome] = WireEnum.readWriter("MatchOutcome", values, _.wire)

/** Kind of evidence. `isSemantic` separates descriptive semantic context from deterministic graph
  * and record evidence; an [[EvidenceBundle]] keeps the two apart.
  */
enum EvidenceType(val wire: String, val isSemantic: Boolean):
  case Publication extends EvidenceType("PUBLICATION", false)
  case Authorship extends EvidenceType("AUTHORSHIP", false)
  case CoauthorEdge extends EvidenceType("COAUTHOR_EDGE", false)
  case GraphPath extends EvidenceType("GRAPH_PATH", false)
  case Metric extends EvidenceType("METRIC", false)
  case Community extends EvidenceType("COMMUNITY", false)
  case IdentityMatch extends EvidenceType("IDENTITY_MATCH", false)
  case TextChunk extends EvidenceType("TEXT_CHUNK", true)
  case Profile extends EvidenceType("PROFILE", true)

object EvidenceType:
  given ReadWriter[EvidenceType] = WireEnum.readWriter("EvidenceType", values, _.wire)

/** Collaboration measures. Each one is distinct and never collapsed into a single score. `symbol`
  * is the spec's notation (P_r, C_r, T_r, A_r, M_r, W_r) where one exists.
  */
enum CollaborationMetric(val wire: String, val symbol: Option[String]):
  case PublicationCount extends CollaborationMetric("PUBLICATION_COUNT", Some("P"))
  case DistinctCoauthorCount extends CollaborationMetric("DISTINCT_COAUTHOR_COUNT", Some("C"))
  case TotalCoauthorOccurrences
      extends CollaborationMetric("TOTAL_COAUTHOR_OCCURRENCES", Some("T"))
  case AverageCoauthorsPerPaper
      extends CollaborationMetric("AVERAGE_COAUTHORS_PER_PAPER", Some("A"))
  case MaximumCoauthorsOnOnePaper
      extends CollaborationMetric("MAXIMUM_COAUTHORS_ON_ONE_PAPER", Some("M"))
  case WeightedDegree extends CollaborationMetric("WEIGHTED_DEGREE", Some("W"))
  case ConnectedComponent extends CollaborationMetric("CONNECTED_COMPONENT", None)
  case ShortestPath extends CollaborationMetric("SHORTEST_PATH", None)
  case Community extends CollaborationMetric("COMMUNITY", None)
  case Bridge extends CollaborationMetric("BRIDGE", None)
  case KCore extends CollaborationMetric("K_CORE", None)

object CollaborationMetric:
  given ReadWriter[CollaborationMetric] =
    WireEnum.readWriter("CollaborationMetric", values, _.wire)

/** Allowlisted query operations a QueryPlan may contain (spec, QueryPlannerAgent). */
enum QueryOperation(val wire: String):
  case ResearcherRanking extends QueryOperation("RESEARCHER_RANKING")
  case MaximumTeamSize extends QueryOperation("MAXIMUM_TEAM_SIZE")
  case DirectCoauthors extends QueryOperation("DIRECT_COAUTHORS")
  case ShortestPath extends QueryOperation("SHORTEST_PATH")
  case ComponentLookup extends QueryOperation("COMPONENT_LOOKUP")
  case CommunityComparison extends QueryOperation("COMMUNITY_COMPARISON")
  case BridgeRanking extends QueryOperation("BRIDGE_RANKING")
  case TemporalComparison extends QueryOperation("TEMPORAL_COMPARISON")
  case TopicFilter extends QueryOperation("TOPIC_FILTER")
  case InstitutionFilter extends QueryOperation("INSTITUTION_FILTER")
  case SemanticExplanation extends QueryOperation("SEMANTIC_EXPLANATION")

object QueryOperation:
  given ReadWriter[QueryOperation] = WireEnum.readWriter("QueryOperation", values, _.wire)

/** One stage of answering a query, in execution order (`ordinal` order; a [[QueryAudit]] lists its
  * stages in this order). `mayUseModel` says whether the stage may call an LLM, so only those
  * stages may record token counts, a model identity, a prompt version or an output-schema version.
  */
enum QueryStage(val wire: String, val mayUseModel: Boolean):
  case Resolve extends QueryStage("RESOLVE", false)
  case Plan extends QueryStage("PLAN", true)
  case Retrieve extends QueryStage("RETRIEVE", false)
  case Synthesize extends QueryStage("SYNTHESIZE", true)
  case Verify extends QueryStage("VERIFY", true)

object QueryStage:
  given ReadWriter[QueryStage] = WireEnum.readWriter("QueryStage", values, _.wire)

/** Claim-verification result (spec, ClaimVerificationAgent). */
enum VerificationStatus(val wire: String):
  case Verified extends VerificationStatus("VERIFIED")
  case PartiallySupported extends VerificationStatus("PARTIALLY_SUPPORTED")
  case Unsupported extends VerificationStatus("UNSUPPORTED")
  case Conflicting extends VerificationStatus("CONFLICTING")

object VerificationStatus:
  given ReadWriter[VerificationStatus] =
    WireEnum.readWriter("VerificationStatus", values, _.wire)

/** What a [[MatchCandidate]] pairs. Both sides of one candidate always have the same kind:
  * `WORK_WORK` pairs two work IDs (WorkId), `MENTION_MENTION` pairs two author mention IDs
  * (MentionId).
  */
enum MatchCandidateType(val wire: String):
  case WorkWork extends MatchCandidateType("WORK_WORK")
  case MentionMention extends MatchCandidateType("MENTION_MENTION")

object MatchCandidateType:
  given ReadWriter[MatchCandidateType] =
    WireEnum.readWriter("MatchCandidateType", values, _.wire)

/** Namespace of a source author profile (see [[SourceAuthorProfile]] and
  * scholarchain.core.ids.SourceAuthorKey). `prefix` is the frozen key prefix; `wire` is the JSON
  * value. The prefixes are deliberately distinct from work namespaces (`dblp:`, `openalex:`, `s2:`)
  * and from researcher IDs (`orcid:`, `openalex:`), so a profile key can never be mistaken for a
  * work or a canonical researcher.
  *
  * Human-approved decision (Phase 4, repair-02): the prefixes `dblp-person`, `openalex-author`,
  * `s2-author`, and `orcid-record`.
  */
enum SourceAuthorNamespace(val wire: String, val prefix: String):
  /** DBLP person: the DBLP author string including any homonym suffix (`Pell Ruskin 0002`). */
  case DblpPerson extends SourceAuthorNamespace("dblp_person", "dblp-person")

  /** OpenAlex author: `A<digits>`. */
  case OpenAlex extends SourceAuthorNamespace("openalex", "openalex-author")

  /** Semantic Scholar author: the S2 author ID (alphanumeric). */
  case SemanticScholar extends SourceAuthorNamespace("semantic_scholar", "s2-author")

  /** ORCID record: the normalized, check-character-valid iD. */
  case Orcid extends SourceAuthorNamespace("orcid", "orcid-record")

object SourceAuthorNamespace:
  given ReadWriter[SourceAuthorNamespace] =
    WireEnum.readWriter("SourceAuthorNamespace", values, _.wire)

/** Scope of a pipeline run (Phase 6 decision D-04 item 2, "m2, run scope").
  *
  * `Bounded` is a bounded sample run; `Full` is a full-corpus run. The two never share a load
  * target (Phase 7 D-05, extending D-04 m2): every one of the four loaders (S3 Vectors, Neptune,
  * DynamoDB, S3) records the pair (runScope, environment) on its target (vector index, graph,
  * tables, prefix) when it creates it, and refuses any run whose pair differs from the recorded
  * one. Bounded and full runs therefore never share an S3 Vectors index, a Neptune graph, DynamoDB
  * tables, or S3 load outputs. The wire strings are frozen, lowercase, and matched exactly by
  * `parse` and the JSON codec: any other spelling (a different case, surrounding whitespace of any
  * kind, a look-alike letter) is rejected, never mapped to a default. Configuration key `run.scope`
  * (env `SCHOLARCHAIN_RUN_SCOPE`) supplies the value; the configuration reader first removes
  * leading and trailing ASCII spaces (U+0020) only, and rejects a value containing any control or
  * other non-printable character (scholarchain.core.config.ConfigText) instead of stripping it; see
  * scholarchain.core.config.Settings.runScope.
  *
  * RunScope is run metadata. It is never part of any stable entity, edge, chunk or summary ID or
  * key (D-02: such keys must not include configuration-derived values). It is part of the run ID
  * (through the configuration digest), and therefore of run-scoped keys such as a run record keyed
  * by run ID and run output or checkpoint paths (Phase 7 D-09, m3 wording).
  */
enum RunScope(val wire: String):
  case Bounded extends RunScope("bounded")
  case Full extends RunScope("full")

object RunScope:
  given ReadWriter[RunScope] = WireEnum.readWriter("RunScope", values, _.wire)

  /** Exact parse of the wire string. No trimming, no case folding, no default. */
  def parse(s: String): Either[String, RunScope] = WireEnum.parse("RunScope", values, _.wire)(s)

  /** The frozen wire string. */
  def render(scope: RunScope): String = scope.wire

/** Distance metric of an embedding index (Phase 7 D-39 item 4 Q1). A closed set: S3 Vectors offers
  * exactly these two and the choice is immutable once an index exists. Wire values are frozen,
  * lowercase, and matched exactly by `parse` and the JSON codec: any other spelling (a different
  * case, surrounding whitespace, a look-alike letter) is rejected, never mapped to a default.
  * Configuration key `models.embedding_distance_metric` (env
  * `SCHOLARCHAIN_EMBEDDING_DISTANCE_METRIC`) supplies the value.
  */
enum EmbeddingDistanceMetric(val wire: String):
  case Cosine extends EmbeddingDistanceMetric("cosine")
  case Euclidean extends EmbeddingDistanceMetric("euclidean")

object EmbeddingDistanceMetric:
  given ReadWriter[EmbeddingDistanceMetric] =
    WireEnum.readWriter("EmbeddingDistanceMetric", values, _.wire)

  /** Exact parse of the wire string. No trimming, no case folding, no default. */
  def parse(s: String): Either[String, EmbeddingDistanceMetric] =
    WireEnum.parse("EmbeddingDistanceMetric", values, _.wire)(s)

/** Graph node classes (spec, research graph model). */
enum NodeType(val wire: String):
  case Researcher extends NodeType("Researcher")
  case AuthorMention extends NodeType("AuthorMention")
  case Work extends NodeType("Work")
  case Venue extends NodeType("Venue")
  case Institution extends NodeType("Institution")
  case Topic extends NodeType("Topic")
  case TextChunk extends NodeType("TextChunk")
  case DatasetSnapshot extends NodeType("DatasetSnapshot")

object NodeType:
  given ReadWriter[NodeType] = WireEnum.readWriter("NodeType", values, _.wire)

/** Graph edge classes (spec, research graph model). Only COAUTHORED_WITH is undirected. */
enum EdgeType(val wire: String, val undirected: Boolean):
  case Authored extends EdgeType("AUTHORED", false)
  case ResolvesTo extends EdgeType("RESOLVES_TO", false)
  case CoauthoredWith extends EdgeType("COAUTHORED_WITH", true)
  case PublishedIn extends EdgeType("PUBLISHED_IN", false)
  case AffiliatedWith extends EdgeType("AFFILIATED_WITH", false)
  case HasTopic extends EdgeType("HAS_TOPIC", false)
  case DerivedFrom extends EdgeType("DERIVED_FROM", false)
  case SupportedBy extends EdgeType("SUPPORTED_BY", false)

object EdgeType:
  given ReadWriter[EdgeType] = WireEnum.readWriter("EdgeType", values, _.wire)
