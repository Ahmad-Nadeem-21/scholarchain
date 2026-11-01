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
      affiliationIds = Vector.empty,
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
    recordType = Some("article"),
    title = "Synthetic Coauthorship Ledgers for Collaboration Studies.",
    normalizedTitle = "synthetic coauthorship ledgers for collaboration studies",
    year = Some(2019),
    venueId = Some(VenueId.fromDblpKey("journals/scsynth/QuorvaneTA19").orFail),
    venueName = Some("Synth. J. Collab. Stud."),
    doi = Some(WorkId.normalizeDoi("https://doi.org/10.99999/scholarchain-synthetic.0001").orFail),
    arxivId = None,
    eeLinks = Vector("https://doi.org/10.99999/scholarchain-synthetic.0001"),
    urls = Vector("db/journals/scsynth/scsynth7.html#QuorvaneTA19"),
    externalIds = Map.empty,
    authors = Vector(mention1, mention2, mention3),
    topicIds = Vector.empty,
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

  val mentionTeam: PublicationMentionTeam = PublicationMentionTeam(
    workId = w1,
    year = Some(2019),
    mentionIds = Vector(mention1.mentionId, mention2.mentionId, mention3.mentionId),
    teamSize = 3,
    provenance =
      prov(RecordKind.PublicationMentionTeam, SourceType.Dblp, "journals/scsynth/QuorvaneTA19")
  )

  /** Canonical order follows mention IDs, not positions: here mention 2 sorts before mention 1. */
  val pairCandidate: CoauthorPairCandidate =
    val (a, b) = CanonicalOrder.pair(mention1.mentionId, mention2.mentionId).orFail
    val (pa, pb) = if a == mention1.mentionId then (1, 2) else (2, 1)
    CoauthorPairCandidate(
      workId = w1,
      year = Some(2019),
      mentionA = a,
      mentionB = b,
      positionA = pa,
      positionB = pb,
      teamSize = 3,
      sameSourceAuthor = false,
      provenance =
        prov(RecordKind.CoauthorPairCandidate, SourceType.Dblp, "journals/scsynth/QuorvaneTA19")
    )

  /** W5 lists "Bexley Tamarind" at positions 1 and 2: the pair is emitted and flagged. */
  val repeatedAuthorPair: CoauthorPairCandidate =
    val m1 = MentionId.of(w5, 1).orFail
    val m2 = MentionId.of(w5, 2).orFail
    val (a, b) = CanonicalOrder.pair(m1, m2).orFail
    val (pa, pb) = if a == m1 then (1, 2) else (2, 1)
    CoauthorPairCandidate(
      workId = w5,
      year = Some(2022),
      mentionA = a,
      mentionB = b,
      positionA = pa,
      positionB = pb,
      teamSize = 3,
      sameSourceAuthor = true,
      provenance =
        prov(RecordKind.CoauthorPairCandidate, SourceType.Dblp, "conf/scsynthconf/TamarindTQ22")
    )

  // ------------------------------------------------------------ enrichment works
  val oaW1: String =
    WorkId.fromSource(WorkNamespace.OpenAlex, "https://openalex.org/W0000000001").orFail

  val oaMention1: AuthorMention = AuthorMention(
    mentionId = MentionId.of(oaW1, 1).orFail,
    workId = oaW1,
    position = 1,
    rawName = "Alda Quorvane",
    normalizedName = "alda quorvane",
    sourceAuthorId = Some("https://openalex.org/A0000000001"),
    orcid = Some("0000-0000-0000-001X"),
    affiliationNames = Vector("Synthetic Institute of Graph Studies"),
    affiliationIds = Vector("openalex:I0000000001"),
    provenance =
      prov(RecordKind.AuthorMention, SourceType.OpenAlex, "https://openalex.org/W0000000001")
  )

  val openAlexWork: WorkRecord = WorkRecord(
    workId = oaW1,
    source = SourceType.OpenAlex,
    sourceRecordId = "https://openalex.org/W0000000001",
    recordType = Some("article"),
    title = "Synthetic Coauthorship Ledgers for Collaboration Studies",
    normalizedTitle = "synthetic coauthorship ledgers for collaboration studies",
    year = Some(2019),
    venueId = Some(
      VenueId.fromSource(VenueNamespace.OpenAlex, "https://openalex.org/S0000000001").orFail
    ),
    venueName = Some("Synthetic Journal of Collaboration Studies"),
    doi = Some("10.99999/scholarchain-synthetic.0001"),
    arxivId = None,
    eeLinks = Vector.empty,
    urls = Vector.empty,
    externalIds = Map.empty,
    authors = Vector(oaMention1),
    topicIds = Vector("openalex:T0000000001"),
    abstractTextRef = None,
    provenance = prov(RecordKind.Work, SourceType.OpenAlex, "https://openalex.org/W0000000001")
  )

  val s2W2: String = WorkId.fromSource(WorkNamespace.SemanticScholar, "900000002").orFail

  val s2Work: WorkRecord =
    def m(pos: Int, name: String, norm: String, authorId: String) = AuthorMention(
      mentionId = MentionId.of(s2W2, pos).orFail,
      workId = s2W2,
      position = pos,
      rawName = name,
      normalizedName = norm,
      sourceAuthorId = Some(authorId),
      orcid = None,
      affiliationNames = Vector.empty,
      affiliationIds = Vector.empty,
      provenance = prov(RecordKind.AuthorMention, SourceType.SemanticScholar, "900000002")
    )
    WorkRecord(
      workId = s2W2,
      source = SourceType.SemanticScholar,
      sourceRecordId = "900000002",
      recordType = None,
      title = "A Second Pell Ruskin: Homonyms Without Identifiers",
      normalizedTitle = "a second pell ruskin homonyms without identifiers",
      year = Some(2021),
      venueId = None,
      venueName = Some("SCSYNTHCONF"),
      doi = None,
      arxivId = Some("9999.00001"),
      eeLinks = Vector.empty,
      urls = Vector.empty,
      externalIds = Map("dblp" -> "conf/scsynthconf/RuskinT21"),
      authors = Vector(
        m(1, "Pell Ruskin", "pell ruskin", "900000104"),
        m(2, "Bexley Tamarind", "bexley tamarind", "900000102")
      ),
      topicIds = Vector.empty,
      abstractTextRef = None,
      provenance = prov(RecordKind.Work, SourceType.SemanticScholar, "900000002")
    )

  // ------------------------------------------------------------ source author profiles
  val openAlexProfile: SourceAuthorProfile = SourceAuthorProfile(
    profileKey = SourceAuthorKey
      .of(SourceAuthorNamespace.OpenAlex, "https://openalex.org/A0000000001")
      .orFail,
    namespace = SourceAuthorNamespace.OpenAlex,
    sourceAuthorId = "A0000000001",
    displayName = "Alda Quorvane",
    nameVariants = Vector("A. Quorvane"),
    externalIds = Map("orcid" -> Vector("0000-0000-0000-001X")),
    affiliationIds = Vector("openalex:I0000000001"),
    affiliationNames = Vector("Synthetic Institute of Graph Studies"),
    provenance = prov(
      RecordKind.SourceAuthorProfile,
      SourceType.OpenAlex,
      "https://openalex.org/A0000000001"
    )
  )

  val s2Profile: SourceAuthorProfile = SourceAuthorProfile(
    profileKey = SourceAuthorKey.of(SourceAuthorNamespace.SemanticScholar, "900000101").orFail,
    namespace = SourceAuthorNamespace.SemanticScholar,
    sourceAuthorId = "900000101",
    displayName = "Alda Quorvane",
    nameVariants = Vector("A. Quorvane"),
    externalIds =
      Map("orcid" -> Vector("0000-0000-0000-001X"), "dblp" -> Vector("Alda Quorvane")),
    affiliationIds = Vector.empty,
    affiliationNames = Vector.empty,
    provenance = prov(RecordKind.SourceAuthorProfile, SourceType.SemanticScholar, "900000101")
  )

  // ------------------------------------------------------------ match candidates
  /** DBLP mention 1 of W1 against OpenAlex mention 1 of W0000000001, from one name block. */
  val matchCandidate: MatchCandidate =
    val sources = Map(
      mention1.mentionId -> SourceType.Dblp,
      oaMention1.mentionId -> SourceType.OpenAlex
    )
    val (l, r) = CanonicalOrder.pair(mention1.mentionId, oaMention1.mentionId).orFail
    MatchCandidate(
      candidateId = MatchCandidateId.of(
        MatchCandidateType.MentionMention,
        mention1.mentionId,
        oaMention1.mentionId,
        "mention-normalized-name",
        "alda quorvane",
        "features-v1"
      ).orFail,
      candidateType = MatchCandidateType.MentionMention,
      leftId = l,
      rightId = r,
      leftSource = sources(l),
      rightSource = sources(r),
      blockingFamily = "mention-normalized-name",
      blockingKey = "alda quorvane",
      features = Map("name_exact" -> 1.0, "year_difference" -> 0.0),
      featureVersion = "features-v1",
      provenance = prov(RecordKind.MatchCandidate, SourceType.Scholarchain, l)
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
    // researcher-metrics-v2: real core IDs, computed (never hand-typed). r1's component holds
    // r1, r2, r3 (seed = smallest by CanonicalOrder); r1 labels its community.
    componentId = ComponentId.ofMembers(window, "graph-v1", Vector(r1, r2, r3)).orFail,
    communityId = Some(CommunityId.of(window, "graph-v1", "metrics-v1", r1).orFail),
    bridgeScore = Some(0.125),
    bridgeMethod = Some("approx-betweenness"),
    coreness = Some(2),
    metricVersion = "metrics-v1",
    provenance = prov(RecordKind.ResearcherMetrics, SourceType.Scholarchain, r1, Some("graph-v1"))
  )

  /** The superseded `researcher-metrics-v1` form (still readable): free-form, non-blank component
    * and community IDs. Matches the historical frozen example wire/v1/researcher-metrics.json.
    */
  val metricsV1: ResearcherMetrics = metrics.copy(
    componentId = "cc:1",
    communityId = Some("community:17"),
    provenance = metrics.provenance.copy(schemaVersion = SchemaVersions.ResearcherMetricsV1)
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

  val earlyWindow: YearWindow = YearWindow(2005, 2014)

  val queryPlan: QueryPlan = QueryPlan(
    queryId = queryId,
    question = "Who has the most distinct coauthors since 2015, how is Alda Quorvane connected " +
      "to Pell Ruskin, and how did Alda Quorvane's collaboration change since 2005-2014?",
    operations = Vector(
      QueryOperation.ResearcherRanking,
      QueryOperation.ShortestPath,
      QueryOperation.TemporalComparison
    ),
    targets = Vector(
      OperationTarget(
        QueryOperation.ResearcherRanking,
        Vector.empty,
        Some(CollaborationMetric.DistinctCoauthorCount),
        Some(10)
      ),
      OperationTarget(
        QueryOperation.ShortestPath,
        Vector("Alda Quorvane", "Pell Ruskin"),
        None,
        None
      ),
      OperationTarget(QueryOperation.TemporalComparison, Vector("Alda Quorvane"), None, None)
    ),
    researcherNames = Vector("Alda Quorvane", "Pell Ruskin"),
    windows = Vector(earlyWindow, window),
    topics = Vector("synthetic collaboration networks"),
    institutions = Vector.empty,
    venues = Vector.empty,
    limits = QueryLimits(graphLimit = 100, vectorLimit = 30, maxPathDepth = 6),
    planVersion = SchemaVersions.QueryPlanVersion,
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

  val sessionId = "qs:v1:0123456789abcdef0123456789abcdef"

  val queryAudit: QueryAudit = QueryAudit(
    queryId = queryId,
    sessionId = Some(sessionId),
    planHash = ContentHash.of(scholarchain.core.json.WireCodec.encode(queryPlan)),
    researcherIds = Vector(r1, r2),
    evidenceBundleId = Some(bundle.bundleId),
    evidenceIds = Vector(metricEvidence.evidenceId, chunkEvidence.evidenceId),
    metricVersions = Vector("metrics-v1", "graph-v1"),
    graphRunId = Some(runId),
    stages = Vector(
      StageAudit(QueryStage.Resolve, 12, 0, None, None, None, None, None, None),
      StageAudit(
        QueryStage.Plan,
        850,
        1,
        Some(412),
        Some(96),
        Some("model-test-planner"),
        Some("2024-05"),
        Some("planner-v1"),
        Some("query-plan-schema-v2")
      ),
      StageAudit(QueryStage.Retrieve, 140, 0, None, None, None, None, None, None),
      StageAudit(
        QueryStage.Synthesize,
        2100,
        0,
        Some(2210),
        None,
        Some("model-test-synth"),
        Some("2024-05"),
        Some("synth-v1"),
        Some("answer-schema-v1")
      ),
      StageAudit(QueryStage.Verify, 9, 0, None, None, None, None, None, None)
    ),
    totalLatencyMs = 3140,
    verificationStatus = Some(VerificationStatus.Verified),
    verificationCounts = VerificationCounts(1, 0, 0, 0),
    answerHash = Some(ContentHash.of(scholarchain.core.json.WireCodec.encode(answer))),
    abstentionReason = None,
    provenance = prov(RecordKind.QueryAudit, SourceType.Scholarchain, queryId)
  )
