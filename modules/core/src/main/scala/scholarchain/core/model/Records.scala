package scholarchain.core.model

import upickle.default.ReadWriter
import upickle.implicits.allowUnknownKeys

// Immutable ScholarChain domain records (spec, "Core data model").
//
// Rules shared by every record:
//   - Strict decoding (Phase 4 repair-05): every record class is annotated
//     `@allowUnknownKeys(false)`, so a JSON object key that is not a field of the record is a
//     decode error, at the top level and in every nested record (Provenance, AuthorMention,
//     YearWindow, ...). Map-typed fields are data, not records: their keys are free. A new record
//     class must carry the annotation; RecordStrictnessSpec checks this.
//   - Every record carries a non-optional `provenance`. Decoding JSON without it fails, and
//     validation rejects a null one. Nothing is defaulted.
//   - `provenance.schemaVersion` names the record's wire schema version (see RecordKind).
//   - Identifiers follow scholarchain.core.ids. Validation recomputes derived IDs where the
//     record holds every input of the formula.
//   - Years are calendar years. Year windows are inclusive on both ends.
//   - No field has a Scala default value, so the wire format always carries every field.

/** Inclusive calendar-year window. Validation rejects `startYear > endYear`. */
@allowUnknownKeys(false)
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
@allowUnknownKeys(false)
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
  * @param affiliationNames
  *   affiliation names as printed by the source, in source order (may be empty)
  * @param affiliationIds
  *   (v2) namespaced institution IDs the source attaches to this mention, for example
  *   `openalex:I0000000001`; distinct, in source order; empty when the source gives none
  */
@allowUnknownKeys(false)
final case class AuthorMention(
    mentionId: String,
    workId: String,
    position: Int,
    rawName: String,
    normalizedName: String,
    sourceAuthorId: Option[String],
    orcid: Option[String],
    affiliationNames: Vector[String],
    affiliationIds: Vector[String],
    provenance: Provenance
) derives ReadWriter

/** One source work record (`work-v2`).
  *
  * @param recordType
  *   (v2) the source's own record type as given, for example the DBLP element name (`article`,
  *   `inproceedings`) or the OpenAlex `type`; None when the source has none. Not normalized across
  *   sources.
  * @param venueId
  *   VenueId of the venue, when the source identifies one
  * @param venueName
  *   (v2) venue name as printed by the source (DBLP `journal`/`booktitle`, S2 `venue`, Crossref
  *   `container-title`). Present whenever the source prints one, with or without `venueId`; it is
  *   the only venue information for sources that give no venue identifier.
  * @param doi
  *   normalized DOI (the only place a work's DOI is held; never repeated in `externalIds`)
  * @param arxivId
  *   normalized arXiv ID (the only place a work's arXiv ID is held)
  * @param eeLinks
  *   (v2) electronic-edition links as given (DBLP `ee`), in source order; may be empty
  * @param urls
  *   (v2) URLs as given (DBLP `url`, which may be dblp-relative), in source order; may be empty
  * @param externalIds
  *   (v2) other source-specific work IDs, keyed by namespace (`dblp`, `openalex`, `s2`, or another
  *   lower-case namespace), one value per namespace, for example S2 `externalids.DBLP` under
  *   `dblp`. Keys `doi` and `arxiv` are not allowed (dedicated fields). Values for the namespaces
  *   `dblp`, `openalex`, and `s2` must be in WorkId-normalized form, so `<key>:<value>` is a valid
  *   WorkId. May be empty.
  * @param authors
  *   author mentions in position order; `authors(i).position == i + 1`
  * @param topicIds
  *   (v2) namespaced topic IDs the source attaches to the work (`openalex:T...`); distinct, in
  *   source order; may be empty
  */
@allowUnknownKeys(false)
final case class WorkRecord(
    workId: String,
    source: SourceType,
    sourceRecordId: String,
    recordType: Option[String],
    title: String,
    normalizedTitle: String,
    year: Option[Int],
    venueId: Option[String],
    venueName: Option[String],
    doi: Option[String],
    arxivId: Option[String],
    eeLinks: Vector[String],
    urls: Vector[String],
    externalIds: Map[String, String],
    authors: Vector[AuthorMention],
    topicIds: Vector[String],
    abstractTextRef: Option[String],
    provenance: Provenance
) derives ReadWriter

/** Source author profile (`source-author-profile-v1`): what one source says about one of its own
  * author records (OpenAlex author, Semantic Scholar author, ORCID record, DBLP person).
  *
  * It is NOT a canonical researcher and carries no resolved identity. Entity resolution may use it
  * as evidence; it is never itself a researcher ID. Researcher anchors (scheme `scr:v2:`) come from
  * the mentions' own `sourceAuthorId` under ResearcherAnchor, not from profiles (the legacy
  * `scr:v1:` ResearcherId.scholarchain took arbitrary anchor keys such as a `profileKey`).
  *
  * @param profileKey
  *   SourceAuthorKey.of(namespace, sourceAuthorId), for example `openalex-author:A0000000001`
  * @param sourceAuthorId
  *   normalized source-native author ID (SourceAuthorKey.normalize)
  * @param nameVariants
  *   other names the source lists (aliases, alternatives), in source order; may be empty
  * @param externalIds
  *   identifiers the source asserts for this author, keyed by lower-case namespace, each with one
  *   or more distinct values in source order (S2 lists several DBLP names). Values under `orcid`
  *   must be normalized, check-character-valid iDs. Assertions are evidence, not validated links.
  * @param affiliationIds
  *   namespaced institution IDs (`openalex:I...`); distinct; may be empty
  * @param affiliationNames
  *   affiliation or employer names as printed (ORCID employments); may be empty
  */
@allowUnknownKeys(false)
final case class SourceAuthorProfile(
    profileKey: String,
    namespace: SourceAuthorNamespace,
    sourceAuthorId: String,
    displayName: String,
    nameVariants: Vector[String],
    externalIds: Map[String, Vector[String]],
    affiliationIds: Vector[String],
    affiliationNames: Vector[String],
    provenance: Provenance
) derives ReadWriter

/** A resolved researcher identity.
  *
  * @param externalIds
  *   namespace (`orcid`, `openalex`, `dblp`, `s2`, ...) to source-native ID
  */
@allowUnknownKeys(false)
final case class CanonicalResearcher(
    researcherId: String,
    displayName: String,
    nameVariants: Vector[String],
    externalIds: Map[String, String],
    identityPolicyVersion: String,
    provenance: Provenance
) derives ReadWriter

/** Links one author mention on one work to one canonical researcher. */
@allowUnknownKeys(false)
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
@allowUnknownKeys(false)
final case class PublicationTeam(
    workId: String,
    year: Option[Int],
    researcherIds: Vector[String],
    teamSize: Int,
    provenance: Provenance
) derives ReadWriter

/** Ordered author mentions of one work, before entity resolution (`publication-mention-team-v1`).
  * Produced by Hadoop; PublicationTeam is the resolved, researcher-level counterpart.
  *
  * @param mentionIds
  *   every author mention of the work in position order: `mentionIds(i) == MentionId.of(workId, i +
  *   1)`. Repeated source names stay separate mentions.
  * @param teamSize
  *   number of author mentions (`mentionIds.size`, >= 1); not a count of distinct people
  */
@allowUnknownKeys(false)
final case class PublicationMentionTeam(
    workId: String,
    year: Option[Int],
    mentionIds: Vector[String],
    teamSize: Int,
    provenance: Provenance
) derives ReadWriter

/** Unresolved coauthor pair produced by Hadoop pair expansion, keyed by mention IDs
  * (`coauthor-pair-candidate-v2`). `mentionA` sorts strictly before `mentionB` (see
  * CanonicalOrder).
  *
  * @param positionA
  *   (v2) 1-based author position of `mentionA`: `mentionA == MentionId.of(workId, positionA)`.
  *   Canonical order follows mention IDs, not positions, so `positionA` may exceed `positionB`.
  * @param positionB
  *   (v2) 1-based author position of `mentionB`
  * @param teamSize
  *   number of author mentions on the work (>= 2); both positions are <= teamSize
  * @param sameSourceAuthor
  *   (v2) true when both mentions carry the same non-empty source author key (AuthorMention
  *   `sourceAuthorId`, exact string equality), for example a DBLP author string repeated on one
  *   paper. Such pairs are emitted, never dropped, and flagged. The flag is a source observation,
  *   not an identity decision: whether the two mentions are one person is entity resolution's call,
  *   and Spark must not count a flagged pair as a collaboration without that decision.
  *
  * Human-approved decision (Phase 4, repair-01): a pair whose two mentions share a source author
  * key is emitted with `sameSourceAuthor = true`, not rejected.
  */
@allowUnknownKeys(false)
final case class CoauthorPairCandidate(
    workId: String,
    year: Option[Int],
    mentionA: String,
    mentionB: String,
    positionA: Int,
    positionB: Int,
    teamSize: Int,
    sameSourceAuthor: Boolean,
    provenance: Provenance
) derives ReadWriter

/** A candidate pair for entity resolution, produced by blocking (`match-candidate-v1`). It is a
  * candidate, not a decision: it carries no outcome, score, or confidence.
  *
  * @param candidateId
  *   MatchCandidateId.of(candidateType, leftId, rightId, blockingFamily, blockingKey,
  *   featureVersion)
  * @param leftId
  *   sorts strictly before `rightId` (CanonicalOrder); both are WorkIds for WORK_WORK and
  *   MentionIds for MENTION_MENTION
  * @param leftSource
  *   source dataset of the left record (swapped together with the IDs when canonicalizing)
  * @param blockingFamily
  *   name of the blocking-key family that produced the pair (version-token syntax), for example
  *   `mention-normalized-name`
  * @param blockingKey
  *   the block key value both records shared
  * @param features
  *   named deterministic features, finite values only; the feature set is open and defined by the
  *   producer under `featureVersion`, so new features need a new featureVersion, not a schema
  *   change
  *
  * Human-approved decision (Phase 4, repair-02): provenance convention. A candidate is derived, not
  * a source record, so its producer fills `provenance` as follows:
  *   - `sourceDataset` = `scholarchain` (SourceType.Scholarchain)
  *   - `sourceRecordId` = `leftId`
  *   - `snapshot` = the two members' distinct snapshot labels, sorted and joined with `+`
  *   - `contentHash` covers both members' feature inputs
  *
  * These four rules are a producer convention, not validated here: core validation only requires
  * provenance to be present and well formed (non-blank `sourceRecordId` and `snapshot`, a valid
  * content hash when present).
  *
  * Human-approved decision (Phase 4, repair-02): a MatchCandidate carries no score, confidence, or
  * decision. Its features are mechanical, defined by the producer's `featureVersion`. The Phase 4
  * baseline is hadoop-engineer's `hadoop-mc-features-v1`; entity-resolution may replace it with its
  * own feature version in Phase 5.
  */
@allowUnknownKeys(false)
final case class MatchCandidate(
    candidateId: String,
    candidateType: MatchCandidateType,
    leftId: String,
    rightId: String,
    leftSource: SourceType,
    rightSource: SourceType,
    blockingFamily: String,
    blockingKey: String,
    features: Map[String, Double],
    featureVersion: String,
    provenance: Provenance
) derives ReadWriter

/** Undirected weighted coauthorship edge between two canonical researchers in one window.
  * `researcherA` sorts strictly before `researcherB`; `edgeId` is CoauthorEdgeId.of(...).
  */
@allowUnknownKeys(false)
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
@allowUnknownKeys(false)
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

/** A venue. `venueId` must be a VenueId (`dblp-venue:<stream key>` or `openalex:S<digits>`). */
@allowUnknownKeys(false)
final case class Venue(
    venueId: String,
    name: String,
    venueType: Option[String],
    provenance: Provenance
) derives ReadWriter

@allowUnknownKeys(false)
final case class Institution(
    institutionId: String,
    name: String,
    rorId: Option[String],
    countryCode: Option[String],
    provenance: Provenance
) derives ReadWriter

@allowUnknownKeys(false)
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
@allowUnknownKeys(false)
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

@allowUnknownKeys(false)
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
@allowUnknownKeys(false)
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
@allowUnknownKeys(false)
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
@allowUnknownKeys(false)
final case class EvidenceBundle(
    bundleId: String,
    queryId: String,
    researcherIds: Vector[String],
    graphEvidence: Vector[EvidenceItem],
    semanticContext: Vector[EvidenceItem],
    provenance: Provenance
) derives ReadWriter

@allowUnknownKeys(false)
final case class QueryLimits(graphLimit: Int, vectorLimit: Int, maxPathDepth: Int)
    derives ReadWriter

/** The typed parameters of ONE operation of a [[QueryPlan]] (`query-plan-v2`). A plan has at most
  * one target per operation. Every name in `researcherNames` is also in the plan's own
  * `researcherNames` (the plan lists each mentioned name once; targets say which operation uses
  * which). Names are the text typed by the user, in the order the operation needs them: for
  * SHORTEST_PATH the two endpoints; for COMMUNITY_COMPARISON the researchers compared. They are
  * data to resolve, never identifiers.
  *
  * @param researcherNames
  *   the researchers the operation applies to; see [[QueryPlanContract]] for the per-operation
  *   counts
  * @param rankingMetric
  *   the metric a ranking orders by: required for RESEARCHER_RANKING, `BRIDGE` or absent for
  *   BRIDGE_RANKING, absent for every other operation
  * @param resultLimit
  *   the most results the operation returns, in [1, plan limits.graphLimit]; only for the list
  *   operations RESEARCHER_RANKING, BRIDGE_RANKING and DIRECT_COAUTHORS
  */
@allowUnknownKeys(false)
final case class OperationTarget(
    operation: QueryOperation,
    researcherNames: Vector[String],
    rankingMetric: Option[CollaborationMetric],
    resultLimit: Option[Int]
) derives ReadWriter

/** Typed, allowlisted plan for one question (`query-plan-v2`). `question` is user data, never
  * instructions.
  *
  * @param researcherNames
  *   every researcher name the question mentions, each once, in order of first mention
  * @param windows
  *   the time windows of the question, in the order asked. TEMPORAL_COMPARISON needs at least two;
  *   any other plan has at most one. Distinct, each with start year <= end year, at most
  *   [[QueryPlanContract.MaxWindows]]. Empty means "no window given", never a default window.
  * @param targets
  *   one [[OperationTarget]] per operation that needs parameters; may be empty
  */
@allowUnknownKeys(false)
final case class QueryPlan(
    queryId: String,
    question: String,
    operations: Vector[QueryOperation],
    targets: Vector[OperationTarget],
    researcherNames: Vector[String],
    windows: Vector[YearWindow],
    topics: Vector[String],
    institutions: Vector[String],
    venues: Vector[String],
    limits: QueryLimits,
    planVersion: String,
    provenance: Provenance
) derives ReadWriter

/** Structural ceilings of a [[QueryPlan]]'s lists. They bound the contract itself (a plan above
  * them is invalid on any deployment); the effective runtime caps are configuration and lower or
  * equal (`query.*`, `graph.max_windows`, `runtime.*`).
  */
object QueryPlanContract:
  val MaxResearcherNames: Int = 16
  val MaxWindows: Int = 8
  val MaxTopics: Int = 16
  val MaxInstitutions: Int = 16
  val MaxVenues: Int = 16

/** The audit of one stage of a query. Token counts are as the model service reported them: absent
  * (None) when it did not report a count, and zero is a reported zero. Token counts, model
  * identity, prompt version and output-schema version are allowed only on stages with
  * [[QueryStage.mayUseModel]].
  *
  * @param latencyMs
  *   wall-clock time of the stage including its retries
  * @param retryCount
  *   model or store calls repeated after the first attempt
  * @param outputSchemaVersion
  *   the version of the JSON schema the model output was validated against
  */
@allowUnknownKeys(false)
final case class StageAudit(
    stage: QueryStage,
    latencyMs: Long,
    retryCount: Int,
    inputTokens: Option[Int],
    outputTokens: Option[Int],
    modelId: Option[String],
    modelVersion: Option[String],
    promptVersion: Option[String],
    outputSchemaVersion: Option[String]
) derives ReadWriter

/** How many claims ended in each [[VerificationStatus]]. */
@allowUnknownKeys(false)
final case class VerificationCounts(
    verified: Int,
    partiallySupported: Int,
    unsupported: Int,
    conflicting: Int
) derives ReadWriter:
  def total: Int = verified + partiallySupported + unsupported + conflicting

/** The audit record of one query (`query-audit-v1`): what it resolved, which evidence and graph run
  * it used, which prompt, schema, model and metric versions produced the answer, what each stage
  * cost, and how the claims verified. It holds hashes and identifiers, never answer text, prompts
  * or hidden reasoning. Storage persists it beside the query session; services read it.
  *
  * @param sessionId
  *   the query session (`qs:v1:<32 hex>`) when the query ran inside one
  * @param planHash
  *   `sha256:<hex>` of the plan's JSON as core writes it
  * @param researcherIds
  *   the canonical researchers the question resolved to, each once
  * @param evidenceBundleId
  *   the bundle the answer rests on; absent when the query ended before retrieval
  * @param evidenceIds
  *   every evidence ID in that bundle; empty when `evidenceBundleId` is absent
  * @param metricVersions
  *   the versions of the metric sets the evidence came from (for example `metrics-v1`), each once
  * @param graphRunId
  *   the run that built the graph the evidence was read from; absent when no graph was read
  * @param stages
  *   one entry per stage that ran, in execution order, each stage at most once; retries of a stage
  *   are counted in its `retryCount`
  * @param totalLatencyMs
  *   wall-clock time of the whole query; at least the longest stage
  * @param verificationStatus
  *   the overall status of the answer; absent when verification did not run
  * @param verificationCounts
  *   claims per status; all zero when verification did not run
  * @param answerHash
  *   `sha256:<hex>` of the answer's JSON (an abstention answer has one too)
  * @param abstentionReason
  *   why the system abstained, when it did
  */
@allowUnknownKeys(false)
final case class QueryAudit(
    queryId: String,
    sessionId: Option[String],
    planHash: String,
    researcherIds: Vector[String],
    evidenceBundleId: Option[String],
    evidenceIds: Vector[String],
    metricVersions: Vector[String],
    graphRunId: Option[String],
    stages: Vector[StageAudit],
    totalLatencyMs: Long,
    verificationStatus: Option[VerificationStatus],
    verificationCounts: VerificationCounts,
    answerHash: Option[String],
    abstentionReason: Option[String],
    provenance: Provenance
) derives ReadWriter

/** One claim in an answer. VERIFIED and PARTIALLY_SUPPORTED claims cite evidence; UNSUPPORTED and
  * CONFLICTING claims state their uncertainty.
  */
@allowUnknownKeys(false)
final case class AnswerClaim(
    claimId: String,
    text: String,
    evidenceIds: Vector[String],
    verificationStatus: VerificationStatus,
    uncertainty: Option[String],
    provenance: Provenance
) derives ReadWriter

/** Synthesized answer. `provenance.promptVersion` and `provenance.modelVersion` are required. */
@allowUnknownKeys(false)
final case class AnswerResponse(
    queryId: String,
    summary: String,
    claims: Vector[AnswerClaim],
    evidenceBundleId: String,
    verificationStatus: VerificationStatus,
    provenance: Provenance
) derives ReadWriter

/** One input of a run, with its integrity record. */
@allowUnknownKeys(false)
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
@allowUnknownKeys(false)
final case class RunManifest(
    manifestVersion: String,
    stage: String,
    codeVersion: String,
    configDigest: String,
    policyVersion: Option[String],
    inputs: Vector[RunInput],
    attempt: Int
) derives ReadWriter
