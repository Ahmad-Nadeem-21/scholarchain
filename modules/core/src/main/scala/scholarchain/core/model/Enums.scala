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

/** Claim-verification result (spec, ClaimVerificationAgent). */
enum VerificationStatus(val wire: String):
  case Verified extends VerificationStatus("VERIFIED")
  case PartiallySupported extends VerificationStatus("PARTIALLY_SUPPORTED")
  case Unsupported extends VerificationStatus("UNSUPPORTED")
  case Conflicting extends VerificationStatus("CONFLICTING")

object VerificationStatus:
  given ReadWriter[VerificationStatus] =
    WireEnum.readWriter("VerificationStatus", values, _.wire)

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
