package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*

/** Representative records built from the synthetic, fictional scenario in dataset-engineer's
  * samples (names, DBLP keys, DOIs `10.99999/scholarchain-synthetic.NNNN`, synthetic ORCID iDs,
  * OpenAlex IDs). Values are copied here; no code reads the datasets tree. Years, windows,
  * snapshots, and versions below are test data only, never configuration defaults.
  */
object Fixtures:
  extension [A](e: Either[String, A])
    def orFail: A = e.fold(m => throw new AssertionError(m), identity)

  val snapshot = "2024-06-01"

  val runManifest: RunManifest = RunManifest(
    manifestVersion = SchemaVersions.RunManifest,
    stage = "hadoop.normalize-dblp",
    codeVersion = "0000000000000000000000000000000000000000",
    configDigest = ContentHash.of("synthetic configuration"),
    policyVersion = Some("norm-v1"),
    inputs = Vector(
      RunInput(
        SourceType.Dblp,
        snapshot,
        "s3://${SCHOLARCHAIN_RAW_BUCKET}/raw/dblp/snapshot_date=2024-06-01/sample.xml",
        ContentHash.of("synthetic dblp sample")
      )
    ),
    attempt = 1
  )

  val runId: String = RunId.of(runManifest)

  def prov(
      kind: RecordKind,
      source: SourceType,
      recordId: String,
      policy: Option[String] = None,
      prompt: Option[String] = None,
      model: Option[String] = None
  ): Provenance =
    Provenance(source, recordId, snapshot, runId, kind.current, policy, prompt, model, None)

  // ------------------------------------------------------------ identities
  val r1: String = ResearcherId.fromOrcid("https://orcid.org/0000-0000-0000-001X").orFail
  val r2: String = ResearcherId.fromOpenAlex("https://openalex.org/A0000000002").orFail
  val r3: String = ResearcherId.fromOrcid("0000-0000-0000-0028").orFail
  val r5: String = ResearcherId.scholarchain("id-v1", Vector("dblp-person:Pell Ruskin 0002")).orFail

  // ------------------------------------------------------------ works
  val w1: String = WorkId.fromSource(WorkNamespace.Dblp, "journals/scsynth/QuorvaneTA19").orFail
  val w5: String = WorkId.fromSource(WorkNamespace.Dblp, "conf/scsynthconf/TamarindTQ22").orFail

  private def mention(workId: String, pos: Int, raw: String, norm: String, orcid: Option[String]) =
    AuthorMention(
      mentionId = MentionId.of(workId, pos).orFail,
      workId = workId,
      position = pos,
      rawName = raw,
      normalizedName = norm,
      sourceAuthorId = Some(raw),
      orcid = orcid,
      affiliationNames = Vector.empty,
      provenance = prov(RecordKind.AuthorMention, SourceType.Dblp, "journals/scsynth/QuorvaneTA19")
    )

  val mention1: AuthorMention = mention(w1, 1, "Alda Quorvane", "alda quorvane", None)
  val mention2: AuthorMention = mention(w1, 2, "Bexley Tamarind", "bexley tamarind", None)
  val mention3: AuthorMention =
    mention(w1, 3, "Zoë Ångström-Vœl", "zoe angstrom-voel", None)

  val work: WorkRecord = WorkRecord(
    workId = w1,
    source = SourceType.Dblp,
    sourceRecordId = "journals/scsynth/QuorvaneTA19",
    title = "Synthetic Coauthorship Ledgers for Collaboration Studies.",
    normalizedTitle = "synthetic coauthorship ledgers for collaboration studies",
    year = Some(2019),
    venueId = Some("dblp-venue:journals/scsynth"),
    doi = Some(WorkId.normalizeDoi("https://doi.org/10.99999/scholarchain-synthetic.0001").orFail),
    arxivId = None,
    authors = Vector(mention1, mention2, mention3),
    abstractTextRef = None,
    provenance = prov(RecordKind.Work, SourceType.Dblp, "journals/scsynth/QuorvaneTA19")
  )

  val researcher: CanonicalResearcher = CanonicalResearcher(
    researcherId = r1,
    displayName = "Alda Quorvane",
    nameVariants = Vector("Alda Quorvane", "A. Quorvane"),
    externalIds = Map("orcid" -> "0000-0000-0000-001X", "openalex" -> "A0000000001"),
    identityPolicyVersion = "id-v1",
    provenance = prov(RecordKind.CanonicalResearcher, SourceType.Scholarchain, r1, Some("id-v1"))
  )

  val authorship: AuthorshipRecord = AuthorshipRecord(
    workId = w1,
    researcherId = r1,
    mentionId = mention1.mentionId,
    position = 1,
    matchOutcome = MatchOutcome.Accepted,
    confidence = 0.97,
    provenance =
      prov(RecordKind.Authorship, SourceType.Scholarchain, mention1.mentionId, Some("er-v1"))
  )

  val team: PublicationTeam = PublicationTeam(
    workId = w1,
    year = Some(2019),
    researcherIds = Vector(r1, r2, r3),
    teamSize = 3,
    provenance = prov(RecordKind.PublicationTeam, SourceType.Scholarchain, w1)
  )

  val pairCandidate: CoauthorPairCandidate =
    val (a, b) = CanonicalOrder.pair(mention1.mentionId, mention2.mentionId).orFail
    CoauthorPairCandidate(
      workId = w1,
      year = Some(2019),
      mentionA = a,
      mentionB = b,
      teamSize = 3,
      provenance =
        prov(RecordKind.CoauthorPairCandidate, SourceType.Dblp, "journals/scsynth/QuorvaneTA19")
    )

  val window: YearWindow = YearWindow(2015, 2026)

  val edge: CoauthorEdge =
    val (a, b) = CanonicalOrder.pair(r1, r2).orFail
    CoauthorEdge(
      edgeId = CoauthorEdgeId.of(r1, r2, window, "graph-v1").orFail,
      researcherA = a,
      researcherB = b,
      window = window,
      jointPublicationCount = 2,
      firstCollaborationYear = 2019,
      lastCollaborationYear = 2022,
      representativeWorkIds = Vector(w1, w5),
      policyVersion = "graph-v1",
      provenance =
        prov(RecordKind.CoauthorEdge, SourceType.Scholarchain, s"$a|$b", Some("graph-v1"))
    )

  val metrics: ResearcherMetrics = ResearcherMetrics(
    researcherId = r1,
    window = window,
    publicationCount = 3,
    distinctCoauthorCount = 3,
    totalCoauthorOccurrences = 4,
    averageCoauthorsPerPaper = 4.0 / 3.0,
    maximumCoauthorsOnOnePaper = 2,
    maximumTeamWorkIds = Vector(w1),
    weightedDegree = 4.0,
    componentId = "cc:1",
    communityId = Some("community:17"),
    bridgeScore = Some(0.125),
    bridgeMethod = Some("approx-betweenness"),
    coreness = Some(2),
    metricVersion = "metrics-v1",
    provenance = prov(RecordKind.ResearcherMetrics, SourceType.Scholarchain, r1, Some("graph-v1"))
  )

  val venue: Venue = Venue(
    "openalex:S0000000001",
    "Synthetic Journal of Collaboration Studies",
    Some("journal"),
    prov(RecordKind.Venue, SourceType.OpenAlex, "https://openalex.org/S0000000001")
  )

  val institution: Institution = Institution(
    "openalex:I0000000001",
    "Synthetic Institute of Graph Studies",
    None,
    None,
    prov(RecordKind.Institution, SourceType.OpenAlex, "https://openalex.org/I0000000001")
  )

  val topic: Topic = Topic(
    "openalex:T0000000001",
    "Synthetic Collaboration Networks",
    prov(RecordKind.Topic, SourceType.OpenAlex, "https://openalex.org/T0000000001")
  )

  val matchDecision: MatchDecision = MatchDecision(
    sourceId = mention1.mentionId,
    targetId = Some(r1),
    candidateIds = Vector(r1),
    features = Map("orcid_exact" -> 1.0, "name_similarity" -> 0.92),
    rulesFired = Vector("ORCID_EXACT"),
    decision = MatchOutcome.Accepted,
    confidence = 0.97,
    reasonCodes = Vector("EXACT_IDENTIFIER"),
    policyVersion = "er-v1",
    decidedAt = "2024-06-02T00:00:00Z",
    provenance =
      prov(RecordKind.MatchDecision, SourceType.Scholarchain, mention1.mentionId, Some("er-v1"))
  )

  /** The ORCID record with no works (Pell Ruskin) must stay UNRESOLVED, never merged. */
  val unresolvedDecision: MatchDecision = matchDecision.copy(
    sourceId = "orcid:0000-0000-0000-0036",
    targetId = None,
    candidateIds = Vector(
      ResearcherId.scholarchain("id-v1", Vector("dblp-person:Pell Ruskin 0001")).orFail,
      r5
    ),
    features = Map("name_similarity" -> 1.0),
    rulesFired = Vector("NAME_ONLY_EVIDENCE"),
    decision = MatchOutcome.Unresolved,
    confidence = 0.5,
    reasonCodes = Vector("INSUFFICIENT_EVIDENCE"),
    provenance =
      prov(RecordKind.MatchDecision, SourceType.Orcid, "0000-0000-0000-0036", Some("er-v1"))
  )

  val graphNode: GraphNode = GraphNode(
    nodeId = r1,
    nodeType = NodeType.Researcher,
    label = "Alda Quorvane",
    properties = Map("displayName" -> "Alda Quorvane"),
    provenance = prov(RecordKind.GraphNode, SourceType.Scholarchain, r1)
  )

  val graphEdge: GraphEdge = GraphEdge(
    edgeId =
      GraphEdgeId.of(EdgeType.CoauthoredWith, r2, r1, "graph-v1", Vector(edge.edgeId)).orFail,
    fromId = edge.researcherA,
    edgeType = EdgeType.CoauthoredWith,
    toId = edge.researcherB,
    properties = Map(
      "jointPublicationCount" -> "2",
      "firstCollaborationYear" -> "2019",
      "lastCollaborationYear" -> "2022"
    ),
    policyVersion = "graph-v1",
    sourceEvidenceIds = Vector(edge.edgeId),
    provenance = prov(RecordKind.GraphEdge, SourceType.Scholarchain, edge.edgeId, Some("graph-v1"))
  )

  val chunkText = "A synthetic abstract about coauthorship ledgers."
  val chunkId: String =
    ChunkId.of(w1, snapshot, "abstract", Some(0), ContentHash.of(chunkText)).orFail

  val metricEvidence: EvidenceItem = EvidenceItem(
    evidenceId =
      EvidenceId.of(EvidenceType.Metric, s"$r1@${window.key}", "metrics-v1", None).orFail,
    evidenceType = EvidenceType.Metric,
    workId = None,
    subjectIds = Vector(r1),
    sourceUri = "metrics:researcher/" + r1,
    chunkId = None,
    graphPath = None,
    score = None,
    text = None,
    textHash = None,
    attributes = Map("metric" -> "DISTINCT_COAUTHOR_COUNT", "value" -> "3"),
    provenance = prov(RecordKind.Evidence, SourceType.Scholarchain, r1, Some("graph-v1"))
  )

  val chunkEvidence: EvidenceItem = EvidenceItem(
    evidenceId =
      EvidenceId.of(
        EvidenceType.TextChunk,
        chunkId,
        snapshot,
        Some(ContentHash.of(chunkText))
      ).orFail,
    evidenceType = EvidenceType.TextChunk,
    workId = Some(w1),
    subjectIds = Vector(r1),
    sourceUri = "s3vectors:abstracts/" + chunkId,
    chunkId = Some(chunkId),
    graphPath = None,
    score = Some(0.842),
    text = Some(chunkText),
    textHash = Some(ContentHash.of(chunkText)),
    attributes = Map.empty,
    provenance =
      prov(RecordKind.Evidence, SourceType.Scholarchain, chunkId, model = Some("embed-test-v1"))
  )

  val queryId = "qry-synthetic-1"

  val bundle: EvidenceBundle = EvidenceBundle(
    bundleId =
      BundleId.of(queryId, Vector(metricEvidence.evidenceId, chunkEvidence.evidenceId)).orFail,
    queryId = queryId,
    researcherIds = Vector(r1),
    graphEvidence = Vector(metricEvidence),
    semanticContext = Vector(chunkEvidence),
    provenance = prov(RecordKind.EvidenceBundle, SourceType.Scholarchain, queryId)
  )

  val queryPlan: QueryPlan = QueryPlan(
    queryId = queryId,
    question = "Who has the most distinct coauthors since 2015?",
    operations = Vector(QueryOperation.ResearcherRanking, QueryOperation.BridgeRanking),
    researcherNames = Vector.empty,
    window = Some(window),
    topics = Vector("synthetic collaboration networks"),
    institutions = Vector.empty,
    venues = Vector.empty,
    rankingMetric = Some(CollaborationMetric.DistinctCoauthorCount),
    limits = QueryLimits(graphLimit = 100, vectorLimit = 30, maxPathDepth = 6),
    planVersion = "plan-v1",
    provenance = prov(
      RecordKind.QueryPlan,
      SourceType.Scholarchain,
      queryId,
      prompt = Some("planner-v1"),
      model = Some("model-test-v1")
    )
  )

  val claim: AnswerClaim = AnswerClaim(
    claimId = "claim-1",
    text = "Alda Quorvane has 3 distinct coauthors in the 2015 to 2026 window.",
    evidenceIds = Vector(metricEvidence.evidenceId),
    verificationStatus = VerificationStatus.Verified,
    uncertainty = Some("Depends on the identity-resolution policy and dataset snapshots."),
    provenance = prov(
      RecordKind.AnswerClaim,
      SourceType.Scholarchain,
      queryId,
      prompt = Some("synth-v1"),
      model = Some("model-test-v1")
    )
  )

  val answer: AnswerResponse = AnswerResponse(
    queryId = queryId,
    summary = "Alda Quorvane has the broadest collaboration in the synthetic sample.",
    claims = Vector(claim),
    evidenceBundleId = bundle.bundleId,
    verificationStatus = VerificationStatus.Verified,
    provenance = prov(
      RecordKind.AnswerResponse,
      SourceType.Scholarchain,
      queryId,
      prompt = Some("synth-v1"),
      model = Some("model-test-v1")
    )
  )
