package scholarchain.storage

import scholarchain.core.ids.*
import scholarchain.core.model.*

/** Shared synthetic evidence, plans and answers for the QuerySession and EvidenceBundle specs. All
  * names are fictional placeholders.
  */
object EvidenceFixtures:
  private def orFail[A](e: Either[String, A]): A =
    e.fold(m => throw new AssertionError(m), identity)

  val Snap: String = Fixtures.Snapshot
  val RunIdText: String = RunId.of(Fixtures.runManifest())

  def prov(
      kind: RecordKind,
      recordId: String,
      policy: Option[String] = None,
      prompt: Option[String] = None,
      model: Option[String] = None
  ): Provenance =
    Provenance(
      SourceType.Scholarchain,
      recordId,
      Snap,
      RunIdText,
      kind.current,
      policy,
      prompt,
      model,
      None
    )

  val R1: String = orFail(ResearcherId.fromOrcid("https://orcid.org/0000-0000-0000-001X"))
  val R2: String = orFail(ResearcherId.fromOpenAlex("https://openalex.org/A0000000002"))
  val W1: String = orFail(WorkId.fromSource(WorkNamespace.Dblp, "journals/test/Alpha01"))

  private def eid(t: EvidenceType, basis: String, hash: Option[String] = None): String =
    orFail(EvidenceId.of(t, basis, Snap, hash))

  def metric(n: Int = 0, attributes: Map[String, String] = Map.empty): EvidenceItem =
    EvidenceItem(
      evidenceId = eid(EvidenceType.Metric, s"$R1@2015-2026#$n"),
      evidenceType = EvidenceType.Metric,
      workId = None,
      subjectIds = Vector(R1),
      sourceUri = "metrics:researcher/" + R1,
      chunkId = None,
      graphPath = None,
      score = None,
      text = None,
      textHash = None,
      attributes =
        if attributes.nonEmpty then attributes
        else Map("metric" -> "DISTINCT_COAUTHOR_COUNT", "value" -> "3"),
      provenance = prov(RecordKind.Evidence, R1, Some("graph-test-v1"))
    )

  def identityMatch(confidence: String = "0.93"): EvidenceItem =
    EvidenceItem(
      evidenceId = eid(EvidenceType.IdentityMatch, s"$R1|$R2"),
      evidenceType = EvidenceType.IdentityMatch,
      workId = Some(W1),
      subjectIds = Vector(R1, R2),
      sourceUri = "dynamodb:entity-link-cache/" + R1,
      chunkId = None,
      graphPath = None,
      score = Some(0.93),
      text = None,
      textHash = None,
      attributes = Map("decision" -> "ACCEPTED", "confidence" -> confidence),
      provenance = prov(RecordKind.Evidence, R1, Some("er-test-v1"))
    )

  def path(): EvidenceItem =
    EvidenceItem(
      evidenceId = eid(EvidenceType.GraphPath, s"$R1->$R2"),
      evidenceType = EvidenceType.GraphPath,
      workId = None,
      subjectIds = Vector(R1, R2),
      sourceUri = "neptune:path/" + R1,
      chunkId = None,
      graphPath = Some(Vector(R1, R2)),
      score = None,
      text = None,
      textHash = None,
      attributes = Map("hops" -> "1"),
      provenance = prov(RecordKind.Evidence, R1, Some("graph-test-v1"))
    )

  def chunk(text: String, n: Int = 0): EvidenceItem =
    val hash = ContentHash.of(text)
    val chunkId = orFail(ChunkId.of(W1, Snap, "abstract", Some(n), hash))
    EvidenceItem(
      evidenceId = eid(EvidenceType.TextChunk, chunkId, Some(hash)),
      evidenceType = EvidenceType.TextChunk,
      workId = Some(W1),
      subjectIds = Vector(R1),
      sourceUri = "s3vectors:abstracts/" + chunkId,
      chunkId = Some(chunkId),
      graphPath = None,
      score = Some(0.842),
      text = Some(text),
      textHash = Some(hash),
      attributes = Map.empty,
      provenance = prov(RecordKind.Evidence, chunkId, model = Some("embed-test-v1"))
    )

  def bundleOf(
      queryId: String,
      graph: Vector[EvidenceItem],
      semantic: Vector[EvidenceItem]
  ): EvidenceBundle =
    EvidenceBundle(
      bundleId = orFail(BundleId.of(queryId, (graph ++ semantic).map(_.evidenceId))),
      queryId = queryId,
      researcherIds = Vector(R1),
      graphEvidence = graph,
      semanticContext = semantic,
      provenance = prov(RecordKind.EvidenceBundle, queryId)
    )

  /** The session the specs start (principal `user-1`, key `key-1`) and the clock they start it at.
    */
  val StdSessionId: String = orFail(
    scholarchain.storage.dynamodb.QuerySessions.sessionIdFor("user-1", "key-1").left.map(_.message)
  )
  val StdCreatedAt: Long = 1_750_000_000L

  /** A core incarnation query ID (`qi:v1:...`) for a session incarnation. */
  def incarnationOf(sessionId: String, createdAt: Long): String =
    orFail(scholarchain.core.ids.QueryId.forIncarnation(sessionId, createdAt))

  /** The incarnation query ID of the standard session started at [[StdCreatedAt]]. */
  val QueryId: String = incarnationOf(StdSessionId, StdCreatedAt)

  /** Other valid, distinct query IDs (incarnations of the standard session at tiny clock values).
    */
  def qi(n: Long): String = incarnationOf(StdSessionId, n)

  val ChunkText = "A synthetic abstract about coauthorship ledgers."

  def standardBundle(queryId: String = QueryId, text: String = ChunkText): EvidenceBundle =
    bundleOf(queryId, Vector(metric(), identityMatch(), path()), Vector(chunk(text)))

  def plan(
      queryId: String = QueryId,
      graphLimit: Int = 100,
      question: String = "Who has the most distinct coauthors since 2015?"
  ): QueryPlan =
    QueryPlan(
      queryId = queryId,
      question = question,
      operations = Vector(QueryOperation.ResearcherRanking, QueryOperation.BridgeRanking),
      targets = Vector(
        OperationTarget(
          QueryOperation.ResearcherRanking,
          Vector.empty,
          Some(CollaborationMetric.DistinctCoauthorCount),
          None
        ),
        OperationTarget(QueryOperation.BridgeRanking, Vector.empty, None, None)
      ),
      researcherNames = Vector.empty,
      windows = Vector(YearWindow(2015, 2026)),
      topics = Vector("synthetic collaboration networks"),
      institutions = Vector.empty,
      venues = Vector.empty,
      limits = QueryLimits(graphLimit = graphLimit, vectorLimit = 30, maxPathDepth = 6),
      planVersion = SchemaVersions.QueryPlanVersion,
      provenance = prov(
        RecordKind.QueryPlan,
        queryId,
        prompt = Some("planner-v1"),
        model = Some("model-test-v1")
      )
    )

  def answer(
      bundle: EvidenceBundle,
      cites: Vector[String] = Vector.empty,
      prompt: Option[String] = Some("synth-v1"),
      model: Option[String] = Some("model-test-v1"),
      queryId: Option[String] = None
  ): AnswerResponse =
    val q = queryId.getOrElse(bundle.queryId)
    val ids =
      if cites.nonEmpty then cites else Vector(bundle.graphEvidence.head.evidenceId)
    AnswerResponse(
      queryId = q,
      summary = "Alda Quorvane has the broadest collaboration in the synthetic sample.",
      claims = Vector(
        AnswerClaim(
          claimId = "claim-1",
          text = "Alda Quorvane has 3 distinct coauthors in the window.",
          evidenceIds = ids,
          verificationStatus = VerificationStatus.Verified,
          uncertainty = Some("Depends on the identity-resolution policy."),
          provenance = prov(RecordKind.AnswerClaim, q, prompt = prompt, model = model)
        )
      ),
      evidenceBundleId = bundle.bundleId,
      verificationStatus = VerificationStatus.Verified,
      provenance = prov(RecordKind.AnswerResponse, q, prompt = prompt, model = model)
    )
