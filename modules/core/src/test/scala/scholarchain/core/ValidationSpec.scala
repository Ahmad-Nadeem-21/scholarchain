package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.validation.*
import scholarchain.core.validation.Validators.given

class ValidationSpec extends AnyFunSuite:
  import Fixtures.*

  private def codes[A: Validator](a: A): Set[ErrorCode] =
    Validation.validate(a).left.toOption.toVector.flatten.map(_.code).toSet

  private def rejectsWith[A: Validator](a: A, code: ErrorCode): Unit =
    val cs = codes(a)
    assert(cs.contains(code), s"expected $code, got $cs")

  test("every representative fixture validates") {
    assert(codes(work).isEmpty)
    assert(codes(researcher).isEmpty)
    assert(codes(authorship).isEmpty)
    assert(codes(team).isEmpty)
    assert(codes(pairCandidate).isEmpty)
    assert(codes(edge).isEmpty)
    assert(codes(metrics).isEmpty)
    assert(codes(venue).isEmpty && codes(institution).isEmpty && codes(topic).isEmpty)
    assert(codes(matchDecision).isEmpty && codes(unresolvedDecision).isEmpty)
    assert(codes(graphNode).isEmpty && codes(graphEdge).isEmpty)
    assert(codes(chunkEvidence).isEmpty && codes(metricEvidence).isEmpty && codes(bundle).isEmpty)
    assert(codes(queryPlan).isEmpty && codes(claim).isEmpty && codes(answer).isEmpty)
    assert(codes(runManifest).isEmpty)
  }

  // ------------------------------------------------------------ provenance

  test("missing provenance is rejected, never defaulted") {
    rejectsWith(work.copy(provenance = null), ErrorCode.MissingProvenance)
    rejectsWith(edge.copy(provenance = null), ErrorCode.MissingProvenance)
    rejectsWith(metrics.copy(provenance = null), ErrorCode.MissingProvenance)
    rejectsWith(claim.copy(provenance = null), ErrorCode.MissingProvenance)
    rejectsWith(
      work.copy(authors = Vector(mention1.copy(provenance = null))),
      ErrorCode.MissingProvenance
    )
    rejectsWith(
      work.copy(provenance = work.provenance.copy(sourceDataset = null)),
      ErrorCode.MissingProvenance
    )
  }

  test("incomplete provenance is rejected: blank record ID, blank snapshot, malformed run ID") {
    rejectsWith(
      work.copy(provenance = work.provenance.copy(sourceRecordId = " ")),
      ErrorCode.BlankField
    )
    rejectsWith(work.copy(provenance = work.provenance.copy(snapshot = "")), ErrorCode.BlankField)
    rejectsWith(
      work.copy(provenance = work.provenance.copy(runId = "run-2024-06-01T00:00Z")),
      ErrorCode.MalformedId
    )
    rejectsWith(
      work.copy(provenance = work.provenance.copy(contentHash = Some("abc"))),
      ErrorCode.MalformedId
    )
  }

  test("answers without prompt and model versions are rejected") {
    rejectsWith(
      answer.copy(provenance = answer.provenance.copy(modelVersion = None)),
      ErrorCode.MissingProvenance
    )
  }

  test("a run manifest without inputs is rejected (it is the provenance root)") {
    rejectsWith(runManifest.copy(inputs = Vector.empty), ErrorCode.MissingProvenance)
    rejectsWith(runManifest.copy(configDigest = "abc"), ErrorCode.MalformedId)
  }

  // ------------------------------------------------------------ schema versions

  test("unsupported schema versions are rejected, including another record's version") {
    rejectsWith(
      work.copy(provenance = work.provenance.copy(schemaVersion = "work-v2")),
      ErrorCode.UnsupportedSchemaVersion
    )
    rejectsWith(
      work.copy(provenance = work.provenance.copy(schemaVersion = "evidence-v1")),
      ErrorCode.UnsupportedSchemaVersion
    )
    rejectsWith(
      edge.copy(provenance = edge.provenance.copy(schemaVersion = null)),
      ErrorCode.UnsupportedSchemaVersion
    )
  }

  test("schema versions are distinct per record kind") {
    val all = RecordKind.values.map(_.current)
    assert(all.distinct.length == all.length)
    assert(RecordKind.Evidence.current == "evidence-v1") // matches the spec's evidence example
  }

  // ------------------------------------------------------------ confidence

  test("confidence must lie in [0, 1]; NaN is rejected; both bounds are accepted") {
    rejectsWith(authorship.copy(confidence = 1.0000001), ErrorCode.ConfidenceOutOfRange)
    rejectsWith(authorship.copy(confidence = -0.01), ErrorCode.ConfidenceOutOfRange)
    rejectsWith(authorship.copy(confidence = Double.NaN), ErrorCode.ConfidenceOutOfRange)
    rejectsWith(matchDecision.copy(confidence = 2.0), ErrorCode.ConfidenceOutOfRange)
    assert(codes(authorship.copy(confidence = 0.0)).isEmpty)
    assert(codes(authorship.copy(confidence = 1.0)).isEmpty)
  }

  // ------------------------------------------------------------ stable IDs

  test("malformed stable IDs are rejected") {
    rejectsWith(work.copy(workId = "QuorvaneTA19"), ErrorCode.MalformedId)
    rejectsWith(researcher.copy(researcherId = "orcid:0000-0000-0000-0011"), ErrorCode.MalformedId)
    rejectsWith(team.copy(researcherIds = Vector(r1, "Alda Quorvane", r3)), ErrorCode.MalformedId)
    rejectsWith(chunkEvidence.copy(evidenceId = "ev-work-33"), ErrorCode.MalformedId)
    rejectsWith(pairCandidate.copy(mentionA = "mnt:v1:short"), ErrorCode.MalformedId)
    rejectsWith(answer.copy(evidenceBundleId = "bundle-1"), ErrorCode.MalformedId)
  }

  test("derived IDs that do not match their formula are rejected") {
    rejectsWith(edge.copy(edgeId = "cae:v1:" + "0" * 32), ErrorCode.IdMismatch)
    rejectsWith(edge.copy(policyVersion = "graph-v2"), ErrorCode.IdMismatch)
    rejectsWith(
      graphEdge.copy(sourceEvidenceIds = Vector("cae:v1:" + "1" * 32)),
      ErrorCode.IdMismatch
    )
    rejectsWith(mention1.copy(position = 2), ErrorCode.IdMismatch)
    rejectsWith(bundle.copy(graphEvidence = Vector.empty), ErrorCode.IdMismatch)
  }

  // ------------------------------------------------------------ pair ordering

  test("undirected pairs in non-canonical order are rejected") {
    rejectsWith(
      edge.copy(researcherA = edge.researcherB, researcherB = edge.researcherA),
      ErrorCode.InvalidPairOrder
    )
    rejectsWith(
      pairCandidate.copy(mentionA = pairCandidate.mentionB, mentionB = pairCandidate.mentionA),
      ErrorCode.InvalidPairOrder
    )
    rejectsWith(
      graphEdge.copy(fromId = graphEdge.toId, toId = graphEdge.fromId),
      ErrorCode.InvalidPairOrder
    )
  }

  test("self-pairs are rejected (repeated-author fixture must not create one)") {
    rejectsWith(edge.copy(researcherB = edge.researcherA), ErrorCode.SelfPair)
    rejectsWith(pairCandidate.copy(mentionB = pairCandidate.mentionA), ErrorCode.SelfPair)
  }

  test("directed graph edges keep their direction and reject self-loops") {
    val authored = GraphEdge(
      edgeId =
        GraphEdgeId.of(EdgeType.Authored, r1, w1, "graph-v1", Vector(authorship.mentionId)).orFail,
      fromId = r1,
      edgeType = EdgeType.Authored,
      toId = w1,
      properties = Map.empty,
      policyVersion = "graph-v1",
      sourceEvidenceIds = Vector(authorship.mentionId),
      provenance = graphEdge.provenance
    )
    assert(
      codes(authored).isEmpty
    ) // "orcid:..." sorts after "dblp:...", yet a directed edge is valid
    rejectsWith(authored.copy(toId = r1), ErrorCode.SelfPair)
  }

  test("a team listing the same researcher twice is rejected") {
    rejectsWith(team.copy(researcherIds = Vector(r1, r1, r2)), ErrorCode.DuplicateId)
  }

  // ------------------------------------------------------------ time windows

  test("time windows with start year after end year are rejected everywhere") {
    val bad = YearWindow(2026, 2015)
    rejectsWith(bad, ErrorCode.InvalidTimeWindow)
    rejectsWith(edge.copy(window = bad), ErrorCode.InvalidTimeWindow)
    rejectsWith(metrics.copy(window = bad), ErrorCode.InvalidTimeWindow)
    rejectsWith(queryPlan.copy(window = Some(bad)), ErrorCode.InvalidTimeWindow)
    assert(codes(YearWindow(2019, 2019)).isEmpty)
  }

  test("collaboration years must be ordered and inside the edge window") {
    rejectsWith(edge.copy(firstCollaborationYear = 2023), ErrorCode.InvalidTimeWindow)
    rejectsWith(edge.copy(firstCollaborationYear = 2010), ErrorCode.InvalidTimeWindow)
    rejectsWith(YearWindow(15, 2026), ErrorCode.InvalidTimeWindow)
  }

  test("a work with no year (undated DBLP fixture) is valid but carries no year") {
    val undated = work.copy(year = None)
    assert(codes(undated).isEmpty)
  }

  // ------------------------------------------------------------ outcomes and metrics

  test("all four match outcomes are representable and their constraints hold") {
    assert(MatchOutcome.values.map(_.wire).toSet == Set(
      "ACCEPTED",
      "REJECTED",
      "UNRESOLVED",
      "CONFLICT"
    ))
    rejectsWith(matchDecision.copy(targetId = None), ErrorCode.Inconsistent)
    rejectsWith(
      matchDecision.copy(decision = MatchOutcome.Conflict, targetId = None),
      ErrorCode.Inconsistent
    )
    val conflict = unresolvedDecision.copy(decision = MatchOutcome.Conflict)
    assert(codes(conflict).isEmpty)
    val rejected = matchDecision.copy(decision = MatchOutcome.Rejected, confidence = 0.1)
    assert(codes(rejected).isEmpty)
    rejectsWith(matchDecision.copy(decidedAt = "yesterday"), ErrorCode.BlankField)
    rejectsWith(matchDecision.copy(features = Map("x" -> Double.NaN)), ErrorCode.NonFiniteNumber)
    rejectsWith(authorship.copy(matchOutcome = MatchOutcome.Rejected), ErrorCode.Inconsistent)
  }

  // Finding 1 (Phase 3 repair-01): provisional policy, open to revision in Phase 5.
  private val ownProvisional: String =
    ResearcherId.provisional("er-v1", authorship.mentionId).orFail
  private val otherMentionProvisional: String =
    ResearcherId.provisional("er-v1", mention2.mentionId).orFail

  test("authorship: CONFLICT is rejected with an external ID") {
    rejectsWith(authorship.copy(matchOutcome = MatchOutcome.Conflict), ErrorCode.Inconsistent)
  }

  test("authorship: CONFLICT is rejected even with the mention's own provisional scr: ID") {
    rejectsWith(
      authorship.copy(matchOutcome = MatchOutcome.Conflict, researcherId = ownProvisional),
      ErrorCode.Inconsistent
    )
  }

  test("authorship: UNRESOLVED attached to an orcid: ID is rejected") {
    assert(r1.startsWith("orcid:"))
    rejectsWith(
      authorship.copy(matchOutcome = MatchOutcome.Unresolved, researcherId = r1),
      ErrorCode.IdMismatch
    )
  }

  test("authorship: UNRESOLVED attached to an openalex: ID is rejected") {
    assert(r2.startsWith("openalex:"))
    rejectsWith(
      authorship.copy(matchOutcome = MatchOutcome.Unresolved, researcherId = r2),
      ErrorCode.IdMismatch
    )
  }

  test("authorship: UNRESOLVED attached to another scr: identity is rejected") {
    rejectsWith(
      authorship.copy(matchOutcome = MatchOutcome.Unresolved, researcherId = r5),
      ErrorCode.IdMismatch
    )
    val other = otherMentionProvisional
    rejectsWith(
      authorship.copy(matchOutcome = MatchOutcome.Unresolved, researcherId = other),
      ErrorCode.IdMismatch
    )
  }

  test("authorship: UNRESOLVED without a policy version cannot derive its identity") {
    rejectsWith(
      authorship.copy(
        matchOutcome = MatchOutcome.Unresolved,
        researcherId = ownProvisional,
        provenance = authorship.provenance.copy(policyVersion = None)
      ),
      ErrorCode.Inconsistent
    )
  }

  test("authorship: UNRESOLVED with the mention's own provisional identity is valid") {
    val ok = authorship.copy(matchOutcome = MatchOutcome.Unresolved, researcherId = ownProvisional)
    assert(codes(ok).isEmpty)
    rejectsWith(
      authorship.copy(matchOutcome = MatchOutcome.Rejected, researcherId = ownProvisional),
      ErrorCode.Inconsistent
    )
  }

  // Finding 3 (Phase 3 repair-01): spec line 664 properties on COAUTHORED_WITH.
  test("COAUTHORED_WITH edges need every required property") {
    for key <- Seq("jointPublicationCount", "firstCollaborationYear", "lastCollaborationYear") do
      val e = graphEdge.copy(properties = graphEdge.properties - key)
      val es = Validation.validate(e).left.toOption.toVector.flatten
      assert(
        es.exists(x => x.code == ErrorCode.BlankField && x.path == s"$$.properties.$key"),
        s"missing $key: got $es"
      )
    rejectsWith(graphEdge.copy(properties = Map.empty), ErrorCode.BlankField)
  }

  test("COAUTHORED_WITH edges reject reversed collaboration years") {
    def withYears(first: String, last: String): GraphEdge =
      val years = Map("firstCollaborationYear" -> first, "lastCollaborationYear" -> last)
      graphEdge.copy(properties = graphEdge.properties ++ years)
    rejectsWith(withYears("2022", "2019"), ErrorCode.InvalidTimeWindow)
    assert(codes(withYears("2022", "2022")).isEmpty)
  }

  test("COAUTHORED_WITH properties must be well-formed numbers") {
    rejectsWith(
      graphEdge.copy(properties = graphEdge.properties.updated("jointPublicationCount", "two")),
      ErrorCode.Inconsistent
    )
    rejectsWith(
      graphEdge.copy(properties = graphEdge.properties.updated("jointPublicationCount", "0")),
      ErrorCode.NegativeValue
    )
    rejectsWith(
      graphEdge.copy(properties = graphEdge.properties.updated("firstCollaborationYear", "19")),
      ErrorCode.InvalidTimeWindow
    )
  }

  test(
    "metric invariants: C <= T, M <= T, A = T / P, bridge score with method, non-negative counts"
  ) {
    rejectsWith(metrics.copy(distinctCoauthorCount = 5), ErrorCode.Inconsistent)
    rejectsWith(metrics.copy(maximumCoauthorsOnOnePaper = 9), ErrorCode.Inconsistent)
    rejectsWith(metrics.copy(averageCoauthorsPerPaper = 1.5), ErrorCode.Inconsistent)
    rejectsWith(metrics.copy(bridgeMethod = None), ErrorCode.Inconsistent)
    rejectsWith(metrics.copy(publicationCount = -1), ErrorCode.NegativeValue)
    rejectsWith(metrics.copy(weightedDegree = Double.PositiveInfinity), ErrorCode.NonFiniteNumber)
  }

  // ------------------------------------------------------------ evidence and answers

  test("evidence text must carry a matching content hash") {
    rejectsWith(chunkEvidence.copy(textHash = None), ErrorCode.BlankField)
    rejectsWith(chunkEvidence.copy(text = Some("tampered")), ErrorCode.IdMismatch)
    rejectsWith(chunkEvidence.copy(chunkId = None), ErrorCode.Inconsistent)
  }

  test("bundles keep graph evidence and semantic context apart") {
    val mixed = bundle.copy(
      graphEvidence = Vector(metricEvidence, chunkEvidence),
      semanticContext = Vector.empty
    )
    rejectsWith(mixed, ErrorCode.Inconsistent)
  }

  test("claims: supported claims cite evidence, unsupported claims state uncertainty") {
    rejectsWith(claim.copy(evidenceIds = Vector.empty), ErrorCode.Inconsistent)
    rejectsWith(
      claim.copy(verificationStatus = VerificationStatus.Unsupported, uncertainty = None),
      ErrorCode.Inconsistent
    )
    val unsupported = claim.copy(verificationStatus = VerificationStatus.Unsupported)
    rejectsWith(answer.copy(claims = Vector(unsupported)), ErrorCode.Inconsistent)
  }

  // Finding 2 (Phase 3 repair-01).
  test("an answer with no claims cannot be VERIFIED") {
    rejectsWith(answer.copy(claims = Vector.empty), ErrorCode.Inconsistent)
    assert(
      codes(answer.copy(claims = Vector.empty, verificationStatus = VerificationStatus.Unsupported))
        .isEmpty
    )
  }

  test("query plans need operations and positive limits; configured bounds are enforced") {
    rejectsWith(queryPlan.copy(operations = Vector.empty), ErrorCode.BlankField)
    rejectsWith(queryPlan.copy(limits = QueryLimits(0, 30, 6)), ErrorCode.NegativeValue)
    assert(Validators.withinBounds(queryPlan, 100, 30, 6).isEmpty)
    assert(Validators.withinBounds(
      queryPlan,
      100,
      30,
      3
    ).map(_.path) == Vector("$.limits.maxPathDepth"))
  }

  test("validation reports every error, not only the first") {
    val bad =
      edge.copy(researcherB = edge.researcherA, window = YearWindow(2026, 2015), provenance = null)
    val cs = codes(bad)
    assert(Set(
      ErrorCode.SelfPair,
      ErrorCode.InvalidTimeWindow,
      ErrorCode.MissingProvenance
    ).subsetOf(cs))
  }
