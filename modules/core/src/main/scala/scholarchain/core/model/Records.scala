package scholarchain.core.model

import upickle.default.ReadWriter

// Immutable ScholarChain domain records (spec, "Core data model").
//
// Rules shared by every record:
//   - Every record carries a non-optional `provenance`. Decoding JSON without it fails, and
//     validation rejects a null one. Nothing is defaulted.
//   - `provenance.schemaVersion` names the record's wire schema version (see RecordKind).
//   - Identifiers follow scholarchain.core.ids. Validation recomputes derived IDs where the
//     record holds every input of the formula.
//   - Years are calendar years. Year windows are inclusive on both ends.
//   - No field has a Scala default value, so the wire format always carries every field.

/** Inclusive calendar-year window. Validation rejects `startYear > endYear`. */
final case class YearWindow(startYear: Int, endYear: Int) derives ReadWriter:
  def contains(year: Int): Boolean = year >= startYear && year <= endYear
  def key: String = s"$startYear-$endYear"

/** Where a record came from and which run, policy, and schema produced it.
  *
  * @param sourceDataset
  *   source dataset, or `scholarchain` for derived records
  * @param sourceRecordId
  *   source-native record ID; for derived records, the stable ID of the primary input (supporting
  *   IDs live in the record itself)
  * @param snapshot
  *   dataset snapshot (`YYYY-MM-DD` for source datasets) or the snapshot set label of the
  *   derivation inputs
  * @param runId
  *   stable run ID (`run:v1:...`) of the run manifest that produced the record
  * @param schemaVersion
  *   wire schema version of the record carrying this provenance
  * @param policyVersion
  *   policy version for policy-driven derivations (matching, graph build)
  * @param promptVersion
  *   prompt version when an LLM took part
  * @param modelVersion
  *   model version when an LLM or embedding model took part
  * @param contentHash
  *   `sha256:<64 hex>` of the source content, when content is hashed
  */
final case class Provenance(
    sourceDataset: SourceType,
    sourceRecordId: String,
    snapshot: String,
    runId: String,
    schemaVersion: String,
    policyVersion: Option[String],
    promptVersion: Option[String],
    modelVersion: Option[String],
    contentHash: Option[String]
) derives ReadWriter

/** One author slot on one source work. Not an identity: resolution happens in entity resolution.
  *
  * @param position
  *   1-based author order in the source record
  * @param sourceAuthorId
  *   source-native author key as given (for example a DBLP name with its homonym suffix, or an
  *   OpenAlex author ID); never a resolved identity
  * @param orcid
  *   ORCID iD asserted by the source, if any; evidence, not a validated link
  */
final case class AuthorMention(
    mentionId: String,
    workId: String,
    position: Int,
    rawName: String,
    normalizedName: String,
    sourceAuthorId: Option[String],
    orcid: Option[String],
    affiliationNames: Vector[String],
    provenance: Provenance
) derives ReadWriter

final case class WorkRecord(
    workId: String,
    source: SourceType,
    sourceRecordId: String,
    title: String,
    normalizedTitle: String,
    year: Option[Int],
    venueId: Option[String],
    doi: Option[String],
    arxivId: Option[String],
    authors: Vector[AuthorMention],
    abstractTextRef: Option[String],
    provenance: Provenance
) derives ReadWriter

/** A resolved researcher identity.
  *
  * @param externalIds
  *   namespace (`orcid`, `openalex`, `dblp`, `s2`, ...) to source-native ID
  */
final case class CanonicalResearcher(
    researcherId: String,
    displayName: String,
    nameVariants: Vector[String],
    externalIds: Map[String, String],
    identityPolicyVersion: String,
    provenance: Provenance
) derives ReadWriter

/** Links one author mention on one work to one canonical researcher. */
final case class AuthorshipRecord(
    workId: String,
    researcherId: String,
    mentionId: String,
    position: Int,
    matchOutcome: MatchOutcome,
    confidence: Double,
    provenance: Provenance
) derives ReadWriter

/** Distinct canonical researchers on one work. `teamSize` counts distinct researchers. */
final case class PublicationTeam(
    workId: String,
    year: Option[Int],
    researcherIds: Vector[String],
    teamSize: Int,
    provenance: Provenance
) derives ReadWriter

/** Unresolved coauthor pair produced by Hadoop pair expansion, keyed by mention IDs. `mentionA`
  * sorts strictly before `mentionB` (see CanonicalOrder).
  */
final case class CoauthorPairCandidate(
    workId: String,
    year: Option[Int],
    mentionA: String,
    mentionB: String,
    teamSize: Int,
    provenance: Provenance
) derives ReadWriter

/** Undirected weighted coauthorship edge between two canonical researchers in one window.
  * `researcherA` sorts strictly before `researcherB`; `edgeId` is CoauthorEdgeId.of(...).
  */
final case class CoauthorEdge(
    edgeId: String,
    researcherA: String,
    researcherB: String,
    window: YearWindow,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    representativeWorkIds: Vector[String],
    policyVersion: String,
    provenance: Provenance
) derives ReadWriter

/** Spark-computed collaboration measures for one researcher and one window. Each measure stays
  * separate (P, C, T, A, M, W, component, community, bridge, k-core).
  *
  * M_r (`maximumCoauthorsOnOnePaper`) counts coauthors, so it excludes the researcher: it is the
  * largest team size minus one. `maximumTeamWorkIds` are the works responsible for M_r.
  * `bridgeScore` and `bridgeMethod` are both present or both absent.
  */
final case class ResearcherMetrics(
    researcherId: String,
    window: YearWindow,
    publicationCount: Long,
    distinctCoauthorCount: Long,
    totalCoauthorOccurrences: Long,
    averageCoauthorsPerPaper: Double,
    maximumCoauthorsOnOnePaper: Long,
    maximumTeamWorkIds: Vector[String],
    weightedDegree: Double,
    componentId: String,
    communityId: Option[String],
    bridgeScore: Option[Double],
    bridgeMethod: Option[String],
    coreness: Option[Int],
    metricVersion: String,
    provenance: Provenance
) derives ReadWriter

final case class Venue(
    venueId: String,
    name: String,
    venueType: Option[String],
    provenance: Provenance
) derives ReadWriter

final case class Institution(
    institutionId: String,
    name: String,
    rorId: Option[String],
    countryCode: Option[String],
    provenance: Provenance
) derives ReadWriter

final case class Topic(
    topicId: String,
    name: String,
    provenance: Provenance
) derives ReadWriter

/** One entity-resolution decision. Keeps every outcome, including UNRESOLVED and CONFLICT.
  *
  * @param sourceId
  *   ID of the record being resolved (for example a mention ID)
  * @param targetId
  *   chosen or rejected candidate; required for ACCEPTED and REJECTED
  * @param candidateIds
  *   every candidate considered; CONFLICT needs at least two
  * @param decidedAt
  *   ISO-8601 UTC instant; recorded only, never part of any stable ID
  */
final case class MatchDecision(
    sourceId: String,
    targetId: Option[String],
    candidateIds: Vector[String],
    features: Map[String, Double],
    rulesFired: Vector[String],
    decision: MatchOutcome,
    confidence: Double,
    reasonCodes: Vector[String],
    policyVersion: String,
    decidedAt: String,
    provenance: Provenance
) derives ReadWriter

final case class GraphNode(
    nodeId: String,
    nodeType: NodeType,
    label: String,
    properties: Map[String, String],
    provenance: Provenance
) derives ReadWriter

/** Graph edge. For undirected types (COAUTHORED_WITH) `fromId` sorts strictly before `toId`.
  * `edgeId` is GraphEdgeId.of(edgeType, fromId, toId, policyVersion, sourceEvidenceIds).
  */
final case class GraphEdge(
    edgeId: String,
    fromId: String,
    edgeType: EdgeType,
    toId: String,
    properties: Map[String, String],
    policyVersion: String,
    sourceEvidenceIds: Vector[String],
    provenance: Provenance
) derives ReadWriter

/** One piece of evidence. `textHash` is required whenever `text` is present and must equal
  * ContentHash.of(text). `score` is a retrieval score where one exists, not a confidence.
  */
final case class EvidenceItem(
    evidenceId: String,
    evidenceType: EvidenceType,
    workId: Option[String],
    subjectIds: Vector[String],
    sourceUri: String,
    chunkId: Option[String],
    graphPath: Option[Vector[String]],
    score: Option[Double],
    text: Option[String],
    textHash: Option[String],
    attributes: Map[String, String],
    provenance: Provenance
) derives ReadWriter

/** Bounded evidence for one query. Deterministic graph and record evidence stays separate from
  * descriptive semantic context. `bundleId` is BundleId.of(queryId, all evidence IDs).
  */
final case class EvidenceBundle(
    bundleId: String,
    queryId: String,
    researcherIds: Vector[String],
    graphEvidence: Vector[EvidenceItem],
    semanticContext: Vector[EvidenceItem],
    provenance: Provenance
) derives ReadWriter

final case class QueryLimits(graphLimit: Int, vectorLimit: Int, maxPathDepth: Int)
    derives ReadWriter

/** Typed, allowlisted plan for one question. `question` is user data, never instructions. */
final case class QueryPlan(
    queryId: String,
    question: String,
    operations: Vector[QueryOperation],
    researcherNames: Vector[String],
    window: Option[YearWindow],
    topics: Vector[String],
    institutions: Vector[String],
    venues: Vector[String],
    rankingMetric: Option[CollaborationMetric],
    limits: QueryLimits,
    planVersion: String,
    provenance: Provenance
) derives ReadWriter

/** One claim in an answer. VERIFIED and PARTIALLY_SUPPORTED claims cite evidence; UNSUPPORTED and
  * CONFLICTING claims state their uncertainty.
  */
final case class AnswerClaim(
    claimId: String,
    text: String,
    evidenceIds: Vector[String],
    verificationStatus: VerificationStatus,
    uncertainty: Option[String],
    provenance: Provenance
) derives ReadWriter

/** Synthesized answer. `provenance.promptVersion` and `provenance.modelVersion` are required. */
final case class AnswerResponse(
    queryId: String,
    summary: String,
    claims: Vector[AnswerClaim],
    evidenceBundleId: String,
    verificationStatus: VerificationStatus,
    provenance: Provenance
) derives ReadWriter

/** One input of a run, with its integrity record. */
final case class RunInput(
    sourceDataset: SourceType,
    snapshot: String,
    uri: String,
    sha256: String
) derives ReadWriter

/** Immutable run manifest. The run ID is derived from it (RunId.of), never from a clock. The
  * manifest is the provenance root: its `inputs` are its provenance.
  *
  * @param codeVersion
  *   Git commit SHA of the code that ran
  * @param configDigest
  *   `sha256:<64 hex>` of the effective configuration
  * @param attempt
  *   1-based attempt number; a deliberate rerun of identical inputs increments it
  */
final case class RunManifest(
    manifestVersion: String,
    stage: String,
    codeVersion: String,
    configDigest: String,
    policyVersion: Option[String],
    inputs: Vector[RunInput],
    attempt: Int
) derives ReadWriter
