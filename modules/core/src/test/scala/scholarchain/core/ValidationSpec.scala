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
    assert(codes(queryAudit).isEmpty)
    assert(codes(runManifest).isEmpty)
    assert(codes(openAlexWork).isEmpty && codes(s2Work).isEmpty && codes(oaMention1).isEmpty)
    assert(codes(mentionTeam).isEmpty && codes(repeatedAuthorPair).isEmpty)
    assert(codes(matchCandidate).isEmpty)
    assert(codes(openAlexProfile).isEmpty && codes(s2Profile).isEmpty)
  }

  // ------------------------------------------------------------ Phase 4 repair-01 contracts

  test("new records without provenance are rejected") {
    rejectsWith(mentionTeam.copy(provenance = null), ErrorCode.MissingProvenance)
    rejectsWith(matchCandidate.copy(provenance = null), ErrorCode.MissingProvenance)
    rejectsWith(openAlexProfile.copy(provenance = null), ErrorCode.MissingProvenance)
    rejectsWith(repeatedAuthorPair.copy(provenance = null), ErrorCode.MissingProvenance)
  }

  test("work v2: optional and empty-able fields keep sources without them valid") {
    val bare = work.copy(
      recordType = None,
      venueId = None,
      venueName = None,
      eeLinks = Vector.empty,
      urls = Vector.empty,
      externalIds = Map.empty,
      topicIds = Vector.empty
    )
    assert(codes(bare).isEmpty)
    assert(codes(work.copy(venueId = None)).isEmpty) // venue name without a venue ID
  }

  test("work v2: blank record type, venue name, links, and URLs are rejected") {
    rejectsWith(work.copy(recordType = Some(" ")), ErrorCode.BlankField)
    rejectsWith(work.copy(venueName = Some("")), ErrorCode.BlankField)
    rejectsWith(work.copy(eeLinks = Vector("")), ErrorCode.BlankField)
    rejectsWith(work.copy(urls = Vector(" ")), ErrorCode.BlankField)
    rejectsWith(work.copy(eeLinks = null), ErrorCode.BlankField)
  }

  test("work v2: externalIds keys are namespaces; doi and arxiv keys are not allowed") {
    rejectsWith(s2Work.copy(externalIds = Map("DBLP" -> "x/y")), ErrorCode.MalformedId)
    rejectsWith(
      s2Work.copy(externalIds = Map("doi" -> "10.99999/scholarchain-synthetic.0002")),
      ErrorCode.Inconsistent
    )
    rejectsWith(s2Work.copy(externalIds = Map("arxiv" -> "9999.00001")), ErrorCode.Inconsistent)
    rejectsWith(s2Work.copy(externalIds = Map("mag" -> " 123")), ErrorCode.MalformedId)
    rejectsWith(s2Work.copy(externalIds = Map("mag" -> "")), ErrorCode.BlankField)
    assert(codes(s2Work.copy(externalIds = Map("mag" -> "123"))).isEmpty)
  }

  test("work v2: externalIds under dblp, openalex, s2 must be WorkId-normalized") {
    rejectsWith(s2Work.copy(externalIds = Map("dblp" -> "has space")), ErrorCode.MalformedId)
    rejectsWith(
      s2Work.copy(externalIds = Map("openalex" -> "https://openalex.org/W1")),
      ErrorCode.MalformedId
    )
    rejectsWith(s2Work.copy(externalIds = Map("s2" -> "9-9")), ErrorCode.MalformedId)
    assert(codes(s2Work.copy(externalIds = Map("openalex" -> "W0000000001"))).isEmpty)
  }

  test("work v2: topic IDs are namespaced and distinct") {
    rejectsWith(openAlexWork.copy(topicIds = Vector("T0000000001")), ErrorCode.MalformedId)
    rejectsWith(
      openAlexWork.copy(topicIds = Vector("openalex:T0000000001", "openalex:T0000000001")),
      ErrorCode.DuplicateId
    )
  }

  test("work v2: authors must be listed in position order 1..n") {
    rejectsWith(work.copy(authors = Vector(mention2, mention1, mention3)), ErrorCode.Inconsistent)
    rejectsWith(work.copy(authors = Vector(mention1, mention3)), ErrorCode.Inconsistent)
  }

  test("work v2: venue ID must be a VenueId") {
    rejectsWith(work.copy(venueId = Some("dblp:journals/scsynth")), ErrorCode.MalformedId)
    rejectsWith(work.copy(venueId = Some("openalex:I0000000001")), ErrorCode.MalformedId)
    rejectsWith(venue.copy(venueId = "venue:x"), ErrorCode.MalformedId)
    assert(codes(venue.copy(venueId = "dblp-venue:journals/scsynth")).isEmpty)
  }

  test("author mention v2: affiliation IDs are namespaced and distinct; empty is valid") {
    rejectsWith(oaMention1.copy(affiliationIds = Vector("I0000000001")), ErrorCode.MalformedId)
    rejectsWith(
      oaMention1.copy(affiliationIds = Vector("openalex:I0000000001", "openalex:I0000000001")),
      ErrorCode.DuplicateId
    )
    assert(codes(oaMention1.copy(affiliationIds = Vector.empty)).isEmpty)
  }

  test("mention team: team size equals the mention count") {
    rejectsWith(mentionTeam.copy(teamSize = 2), ErrorCode.Inconsistent)
    rejectsWith(mentionTeam.copy(mentionIds = Vector.empty, teamSize = 0), ErrorCode.NegativeValue)
  }

  test("mention team: mentions must be in position order") {
    val swapped = Vector(mention2.mentionId, mention1.mentionId, mention3.mentionId)
    rejectsWith(mentionTeam.copy(mentionIds = swapped), ErrorCode.IdMismatch)
    rejectsWith(
      mentionTeam.copy(mentionIds = Vector(mention1.mentionId, mention3.mentionId), teamSize = 2),
      ErrorCode.IdMismatch
    )
    rejectsWith(
      mentionTeam.copy(mentionIds = Vector(oaMention1.mentionId), teamSize = 1),
      ErrorCode.IdMismatch
    )
    rejectsWith(
      mentionTeam.copy(mentionIds = Vector("mnt:v1:bad", mention2.mentionId, mention3.mentionId)),
      ErrorCode.MalformedId
    )
  }

  test("pair candidate v2: positions must derive the pair's mention IDs") {
    rejectsWith(
      pairCandidate.copy(positionA = pairCandidate.positionB, positionB = pairCandidate.positionA),
      ErrorCode.IdMismatch
    )
    rejectsWith(pairCandidate.copy(positionA = 3), ErrorCode.IdMismatch)
    rejectsWith(pairCandidate.copy(positionB = 0), ErrorCode.NegativeValue)
    rejectsWith(pairCandidate.copy(positionA = 4), ErrorCode.Inconsistent)
  }

  test("pair candidate v2: position order follows canonical mention order, not position order") {
    // In the fixture, mention 2 sorts before mention 1, so positionA > positionB is valid.
    assert(pairCandidate.positionA == 2 && pairCandidate.positionB == 1)
    assert(codes(pairCandidate).isEmpty)
  }

  test("pair candidate v2: a same-source-author pair is valid and carries its flag") {
    assert(repeatedAuthorPair.sameSourceAuthor)
    assert(codes(repeatedAuthorPair).isEmpty)
    assert(codes(repeatedAuthorPair.copy(sameSourceAuthor = false)).isEmpty)
  }

  test("match candidate: non-finite features are rejected") {
    for bad <- Seq(Double.NaN, Double.PositiveInfinity, Double.NegativeInfinity) do
      rejectsWith(
        matchCandidate.copy(features = matchCandidate.features.updated("name_exact", bad)),
        ErrorCode.NonFiniteNumber
      )
    rejectsWith(matchCandidate.copy(features = Map("bad name" -> 1.0)), ErrorCode.MalformedId)
    assert(codes(matchCandidate.copy(features = Map.empty)).isEmpty)
  }

  test("match candidate: non-canonical order and self-pairs are rejected") {
    rejectsWith(
      matchCandidate.copy(leftId = matchCandidate.rightId, rightId = matchCandidate.leftId),
      ErrorCode.InvalidPairOrder
    )
    rejectsWith(matchCandidate.copy(rightId = matchCandidate.leftId), ErrorCode.SelfPair)
  }

  test("match candidate: members must match the candidate type; ID must match its formula") {
    rejectsWith(
      matchCandidate.copy(candidateType = MatchCandidateType.WorkWork),
      ErrorCode.MalformedId
    )
    rejectsWith(matchCandidate.copy(blockingKey = "alda q"), ErrorCode.IdMismatch)
    rejectsWith(matchCandidate.copy(featureVersion = "features-v2"), ErrorCode.IdMismatch)
    rejectsWith(matchCandidate.copy(candidateId = "mc-1"), ErrorCode.MalformedId)
    rejectsWith(matchCandidate.copy(blockingFamily = "has space"), ErrorCode.MalformedId)
    rejectsWith(matchCandidate.copy(blockingKey = " "), ErrorCode.BlankField)
    val works = matchCandidate.copy(
      candidateType = MatchCandidateType.WorkWork,
      leftId = CanonicalOrder.pair(w1, oaW1).orFail._1,
      rightId = CanonicalOrder.pair(w1, oaW1).orFail._2,
      candidateId = MatchCandidateId.of(
        MatchCandidateType.WorkWork,
        w1,
        oaW1,
        "work-normalized-title-year",
        "synthetic coauthorship ledgers for collaboration studies|2019",
        "features-v1"
      ).orFail,
      blockingFamily = "work-normalized-title-year",
      blockingKey = "synthetic coauthorship ledgers for collaboration studies|2019"
    )
    assert(codes(works).isEmpty)
  }

  test("source author profile: key, namespace, and normalized source ID agree") {
    rejectsWith(
      openAlexProfile.copy(profileKey = "openalex:A0000000001"),
      ErrorCode.MalformedId
    )
    rejectsWith(
      openAlexProfile.copy(profileKey = "openalex-author:A0000000002"),
      ErrorCode.IdMismatch
    )
    rejectsWith(
      openAlexProfile.copy(sourceAuthorId = "https://openalex.org/A0000000001"),
      ErrorCode.MalformedId
    )
    rejectsWith(
      openAlexProfile.copy(namespace = SourceAuthorNamespace.SemanticScholar),
      ErrorCode.IdMismatch
    )
  }

  test("source author profile: provenance source must match the namespace") {
    rejectsWith(
      openAlexProfile.copy(provenance =
        openAlexProfile.provenance.copy(sourceDataset =
          SourceType.Dblp
        )
      ),
      ErrorCode.Inconsistent
    )
  }

  test("source author profile: external IDs are validated; ORCID values must be valid iDs") {
    rejectsWith(
      s2Profile.copy(externalIds = Map("orcid" -> Vector("0000-0000-0000-0011"))),
      ErrorCode.MalformedId
    )
    rejectsWith(s2Profile.copy(externalIds = Map("dblp" -> Vector.empty)), ErrorCode.BlankField)
    rejectsWith(
      s2Profile.copy(externalIds = Map("dblp" -> Vector("A", "A"))),
      ErrorCode.DuplicateId
    )
    rejectsWith(s2Profile.copy(externalIds = Map("ORCID" -> Vector("x"))), ErrorCode.MalformedId)
    rejectsWith(s2Profile.copy(displayName = " "), ErrorCode.BlankField)
    rejectsWith(s2Profile.copy(affiliationIds = Vector("I1")), ErrorCode.MalformedId)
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
      work.copy(provenance = work.provenance.copy(schemaVersion = "work-v1")),
      ErrorCode.UnsupportedSchemaVersion
    )
    rejectsWith(
      work.copy(provenance = work.provenance.copy(schemaVersion = "work-v3")),
      ErrorCode.UnsupportedSchemaVersion
    )
    assert(RecordKind.Work.current == "work-v2")
    assert(RecordKind.AuthorMention.current == "author-mention-v2")
    assert(RecordKind.CoauthorPairCandidate.current == "coauthor-pair-candidate-v2")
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
    rejectsWith(queryPlan.copy(windows = Vector(bad, window)), ErrorCode.InvalidTimeWindow)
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

  // Phase 6 repair-01: the scheme-v2 singleton identity (ResearcherId.unlinked) is also accepted.
  test("authorship: UNRESOLVED with the mention's own scr:v2 unlinked identity is valid") {
    val own = ResearcherId.unlinked("er-v1", authorship.mentionId).orFail
    assert(own.startsWith("scr:v2:"))
    assert(codes(authorship.copy(matchOutcome = MatchOutcome.Unresolved, researcherId = own))
      .isEmpty)
  }

  test("authorship: UNRESOLVED with another mention's or a key-anchored scr:v2 ID is rejected") {
    val other = ResearcherId.unlinked("er-v1", mention2.mentionId).orFail
    rejectsWith(
      authorship.copy(matchOutcome = MatchOutcome.Unresolved, researcherId = other),
      ErrorCode.IdMismatch
    )
    val keyed = ResearcherId.anchored(
      "er-v1",
      ResearcherAnchor(AnchorKind.PersonKey, "dblp-person:Alda Quorvane")
    ).orFail
    rejectsWith(
      authorship.copy(matchOutcome = MatchOutcome.Unresolved, researcherId = keyed),
      ErrorCode.IdMismatch
    )
    val otherPolicy = ResearcherId.unlinked("er-v2", authorship.mentionId).orFail
    rejectsWith(
      authorship.copy(matchOutcome = MatchOutcome.Unresolved, researcherId = otherPolicy),
      ErrorCode.IdMismatch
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

  // Phase 6 repair-02 (review-02 m2, human decision: enforce the ID syntax in metrics-v2).
  test("researcher-metrics-v2: component and community IDs must be core cmp:v1 / cmty:v1 IDs") {
    assert(codes(metrics).isEmpty)
    assert(codes(metrics.copy(communityId = None)).isEmpty)
    for bad <- Seq("cc:1", "", "  ", "cmp:v1:short", "cmp:v2:" + "0" * 32, "cmty:v1:" + "0" * 32)
    do rejectsWith(metrics.copy(componentId = bad), ErrorCode.MalformedId)
    rejectsWith(metrics.copy(componentId = null), ErrorCode.MalformedId)
    for bad <- Seq("community:17", "", "cmty:v1:ABC", "cmp:v1:" + "0" * 32) do
      rejectsWith(metrics.copy(communityId = Some(bad)), ErrorCode.MalformedId)
  }

  test("researcher-metrics-v1 stays readable with its original rule: IDs only non-blank") {
    assert(codes(metricsV1).isEmpty)
    assert(codes(metricsV1.copy(componentId = metrics.componentId)).isEmpty)
    rejectsWith(metricsV1.copy(componentId = " "), ErrorCode.BlankField)
    rejectsWith(metricsV1.copy(communityId = Some("")), ErrorCode.BlankField)
    assert(!codes(metricsV1.copy(componentId = "anything")).contains(ErrorCode.MalformedId))
    val v0 = metricsV1.provenance.copy(schemaVersion = "researcher-metrics-v0")
    rejectsWith(metricsV1.copy(provenance = v0), ErrorCode.UnsupportedSchemaVersion)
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
