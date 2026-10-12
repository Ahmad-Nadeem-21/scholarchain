package scholarchain.er

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.CanonicalOrder
import scholarchain.core.model.*
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given
import scholarchain.er.ErFixtures.*
import scholarchain.er.model.{EntityKind, ErContext, ErDecision, MatchPath, PairKey}
import scholarchain.er.policy.{Band, MatchPolicy, Scorer}

/** Resolver behavior on hand-built SYNTHETIC records. */
class ResolverSpec extends AnyFunSuite:

  private def pairOf(t: MatchCandidateType, a: String, b: String): PairKey =
    val (x, y) = CanonicalOrder.pair(a, b).fold(sys.error, identity)
    PairKey(t, x, y)

  private def decide(
      c: ErContext,
      t: MatchCandidateType,
      a: String,
      b: String,
      p: MatchPolicy = policy
  ): ErDecision =
    resolver(c, p = p).resolve(pairOf(t, a, b), Vector.empty).fold(e => fail(e.reason), identity)

  private val W = MatchCandidateType.WorkWork
  private val M = MatchCandidateType.MentionMention

  private def crossref(
      doi: String,
      title: String,
      year: Int,
      authors: Vector[A],
      venue: Option[String] = None
  ) =
    work(
      s"doi:$doi",
      SourceType.Crossref,
      title,
      Some(year),
      authors,
      doi = Some(doi),
      venueName = venue
    )

  // ------------------------------------------------------------------ exact identifiers

  test("works sharing a DOI with no disagreement are ACCEPTED on the EXACT_ID path") {
    val a = work(
      "dblp:conf/x/A21",
      SourceType.Dblp,
      "Alpha",
      Some(2021),
      Vector(A("X Y")),
      doi = Some("10.99999/a")
    )
    val b = work(
      "openalex:W7",
      SourceType.OpenAlex,
      "Alpha",
      Some(2021),
      Vector(A("X Y")),
      doi = Some("10.99999/a")
    )
    val d = decide(ctx(Vector(a, b)), W, a.workId, b.workId)
    assert(d.decision.decision == MatchOutcome.Accepted && d.matchPath == MatchPath.ExactId)
    assert(d.decision.confidence == policy.exactIdConfidence)
    assert(d.decision.reasonCodes.contains("id-agree:doi"))
    assert(d.decision.rulesFired.head == "path:EXACT_ID")
    assert(d.decision.targetId.contains(d.pair.rightId))
  }

  test("agreeing and disagreeing authoritative identifiers give CONFLICT, never a merge") {
    val a = work(
      "dblp:conf/x/A21",
      SourceType.Dblp,
      "Alpha",
      Some(2021),
      Vector(A("X Y")),
      doi = Some("10.99999/a"),
      arxiv = Some("9999.00001")
    )
    val b = work(
      "s2:77",
      SourceType.SemanticScholar,
      "Alpha",
      Some(2021),
      Vector(A("X Y")),
      doi = Some("10.99999/a"),
      arxiv = Some("9999.00002")
    )
    val d = decide(ctx(Vector(a, b)), W, a.workId, b.workId)
    assert(d.decision.decision == MatchOutcome.Conflict)
    assert(d.decision.targetId.isEmpty && d.decision.confidence == 0.0)
    assert(d.decision.reasonCodes.containsSlice(Vector("id-conflict", "id-agree:doi")))
    assert(d.decision.reasonCodes.contains("id-disagree:arxiv"))
    assert(d.decision.candidateIds.distinct.size == 2)
  }

  test("disagreeing identifiers with strong same-entity evidence give CONFLICT") {
    val authors = Vector(A("Alda Quorvane"), A("Bexley Tamarind"))
    val a = crossref("10.99999/one", "Synthetic Ledgers", 2019, authors, Some("Synth J"))
    val b = crossref("10.99999/two", "Synthetic Ledgers", 2019, authors, Some("Synth J"))
    val d = decide(ctx(Vector(a, b)), W, a.workId, b.workId)
    assert(d.decision.decision == MatchOutcome.Conflict && d.matchPath == MatchPath.ExactId)
    assert(d.decision.reasonCodes.head == "id-disagree-vs-evidence")
  }

  test("disagreeing identifiers with weak evidence are REJECTED on the EXACT_ID path") {
    val a = crossref("10.99999/one", "Synthetic Ledgers", 2019, Vector(A("Alda Quorvane")))
    val b = crossref("10.99999/two", "Unrelated Topic", 2015, Vector(A("Pell Ruskin")))
    val d = decide(ctx(Vector(a, b)), W, a.workId, b.workId)
    assert(d.decision.decision == MatchOutcome.Rejected && d.matchPath == MatchPath.ExactId)
    assert(d.decision.reasonCodes == Vector("id-disagree:doi"))
  }

  test("researcher conflict: ORCID agrees while the asserted DBLP person disagrees") {
    val oa = work(
      "openalex:W5",
      SourceType.OpenAlex,
      "T1",
      Some(2021),
      Vector(A("Pell Ruskin", Some("A9"), orcid = Some("0000-0000-0000-001X")))
    )
    val db = work(
      "dblp:conf/x/R21",
      SourceType.Dblp,
      "T2",
      Some(2021),
      Vector(A("Pell Ruskin 0002", Some("Pell Ruskin 0002"), orcid = Some("0000-0000-0000-001X")))
    )
    val p = profile(
      SourceAuthorNamespace.OpenAlex,
      "A9",
      "Pell Ruskin",
      Map("dblp" -> Vector("Pell Ruskin 0001"))
    )
    val c = ctx(Vector(oa, db), Vector(p))
    // v2: the asserted DBLP person is a feature; its disagreement still blocks the ORCID accept.
    val d = decide(c, M, mention(oa, 1), mention(db, 1))
    assert(d.decision.decision == MatchOutcome.Conflict && d.decision.targetId.isEmpty)
    assert(d.decision.reasonCodes.contains("id-agree:orcid"))
    assert(d.decision.reasonCodes.contains("asserted-id-disagree"))
    // v1 (frozen baseline): the asserted value was authoritative.
    val v1 = decide(c, M, mention(oa, 1), mention(db, 1), policyV1)
    assert(v1.decision.decision == MatchOutcome.Conflict)
    assert(v1.decision.reasonCodes.contains("id-disagree:dblp-person"))
  }

  test("DBLP homonym keys disagree: Pell Ruskin 0001 and 0002 are never accepted") {
    val a = work(
      "dblp:conf/x/Q21",
      SourceType.Dblp,
      "Bounded Blocking",
      Some(2021),
      Vector(
        A("Alda Quorvane", Some("Alda Quorvane")),
        A("Pell Ruskin 0001", Some("Pell Ruskin 0001"))
      ),
      venueId = Some("dblp-venue:conf/x")
    )
    val b = work(
      "dblp:conf/x/R21",
      SourceType.Dblp,
      "A Second Pell Ruskin",
      Some(2021),
      Vector(
        A("Pell Ruskin 0002", Some("Pell Ruskin 0002")),
        A("Bexley Tamarind", Some("Bexley Tamarind"))
      ),
      venueId = Some("dblp-venue:conf/x")
    )
    val d = decide(ctx(Vector(a, b)), M, mention(a, 2), mention(b, 1))
    assert(d.decision.decision != MatchOutcome.Accepted)
    assert(d.decision.reasonCodes.contains("id-disagree:dblp-person"))
  }

  // ------------------------------------------------------------------ deterministic rules

  private val dblpW = work(
    "dblp:journals/x/Q19",
    SourceType.Dblp,
    "Synthetic Ledgers.",
    Some(2019),
    Vector(A("Alda Quorvane"), A("Bexley Tamarind")),
    doi = Some("10.99999/l")
  )
  private val oaW = work(
    "openalex:W1",
    SourceType.OpenAlex,
    "Synthetic ledgers",
    Some(2019),
    Vector(A("A. Quorvane"), A("B. Tamarind")),
    doi = Some("10.99999/l")
  )

  test("researcher deterministic rule: same work across sources, unique compatible name") {
    val d = decide(ctx(Vector(dblpW, oaW)), M, mention(dblpW, 1), mention(oaW, 1))
    assert(d.decision.decision == MatchOutcome.Accepted)
    assert(d.matchPath == MatchPath.DeterministicBibliographic)
    assert(d.decision.rulesFired.contains("det:linked-work-unique-compatible-name"))
    assert(d.decision.confidence == policy.deterministicConfidence)
  }

  test("deterministic rule does not fire when the name is not unique on the other record") {
    val dup = work(
      "openalex:W2",
      SourceType.OpenAlex,
      "Synthetic ledgers",
      Some(2019),
      Vector(A("A. Quorvane"), A("Alda Quorvane")),
      doi = Some("10.99999/l")
    )
    val d = decide(ctx(Vector(dblpW, dup)), M, mention(dblpW, 1), mention(dup, 1))
    assert(!d.decision.rulesFired.contains("det:linked-work-unique-compatible-name"))
    // Minor 12: assert the outcome, not only the path.
    assert(d.decision.decision == MatchOutcome.Unresolved, d.decision.reasonCodes)
    assert(d.decision.reasonCodes == Vector("ambiguous-linked-name"))
  }

  test("two author slots of one work are REJECTED unless an identifier links them") {
    val w = work(
      "dblp:conf/x/T22",
      SourceType.Dblp,
      "Repeated",
      Some(2022),
      Vector(A("Bexley Tamarind"), A("Bexley Tamarind"), A("Alda Quorvane"))
    )
    val d = decide(ctx(Vector(w)), M, mention(w, 1), mention(w, 2))
    assert(d.decision.decision == MatchOutcome.Rejected)
    assert(d.decision.rulesFired.contains("det:same-work-distinct-slots"))
    val keyed = work(
      "dblp:conf/x/T23",
      SourceType.Dblp,
      "Repeated",
      Some(2022),
      Vector(
        A("Bexley Tamarind", Some("Bexley Tamarind")),
        A("Bexley Tamarind", Some("Bexley Tamarind"))
      )
    )
    val k = decide(ctx(Vector(keyed)), M, mention(keyed, 1), mention(keyed, 2))
    assert(k.decision.decision == MatchOutcome.Accepted && k.matchPath == MatchPath.ExactId)
    assert(k.decision.reasonCodes.contains("same-work-repeated-identifier"))
  }

  test("work deterministic rule: equal title and year, same authors, compatible venue") {
    val a = work(
      "dblp:conf/x/A21",
      SourceType.Dblp,
      "On <i>k</i>-Cores.",
      Some(2021),
      Vector(A("Alda Quorvane"), A("Pell Ruskin")),
      venueName = Some("Proc. SCSYNTHCONF")
    )
    val b = work(
      "scw:v1:0123456789abcdef0123456789abcdef",
      SourceType.Crossref,
      "On k-cores",
      Some(2021),
      Vector(A("A. Quorvane"), A("P. Ruskin")),
      venueName = Some("SCSYNTHCONF 2021")
    )
    val d = decide(ctx(Vector(a, b)), W, a.workId, b.workId)
    assert(d.decision.decision == MatchOutcome.Accepted)
    assert(d.matchPath == MatchPath.DeterministicBibliographic)
  }

  // ------------------------------------------------------------------ probabilistic policy

  test("separate thresholds: accept, reject, and unresolved are distinct regions") {
    val a = crossref("10.99999/p1", "Alpha", 2019, Vector(A("Bexley Tamarind")))
    val b = crossref("10.99999/p2", "Beta", 2020, Vector(A("Bexley Tamarind")))
    val c = ctx(Vector(a, b))
    // Test-only policy isolating the three score regions: no weights, so also no qualifying
    // accept features (the review A2 rule is tested in PolicyV2Spec).
    def withBias(bias: Double) =
      policy.copy(researcher =
        policy.researcher.copy(
          bias = bias,
          weights = Map.empty,
          llmBand = Band(0.6, 0.6),
          acceptRequiresAnyOf = Vector.empty
        )
      )
    def at(bias: Double) = decide(c, M, mention(a, 1), mention(b, 1), withBias(bias))
    assert(at(50).decision.decision == MatchOutcome.Accepted)
    assert(at(-50).decision.decision == MatchOutcome.Rejected)
    val mid = at(0)
    assert(mid.decision.decision == MatchOutcome.Unresolved && mid.score.contains(0.5))
    assert(mid.decision.reasonCodes == Vector("score-in-unresolved-band"))
    assert(mid.decision.targetId.isEmpty && mid.decision.confidence == 0.0)
    assert(mid.decision.features("score.match") == 0.5)
  }

  test("P1: an equal name alone (no coauthors, no identifiers) never reaches ACCEPTED") {
    val a =
      crossref("10.99999/p1", "Alpha Graphs", 2019, Vector(A("Bexley Tamarind")), Some("J One"))
    val b = crossref("10.99999/p2", "Beta Trees", 2020, Vector(A("Bexley Tamarind")), Some("J Two"))
    val d = decide(ctx(Vector(a, b)), M, mention(a, 1), mention(b, 1))
    assert(d.decision.decision == MatchOutcome.Unresolved)
    assert(d.score.exists(s => s < policy.researcher.acceptThreshold))
  }

  test("P2: an equal name with full coauthor overlap is ACCEPTED probabilistically") {
    val co = Vector(A("Alda Quorvane"), A("Zoe Voel"))
    val a = crossref("10.99999/p1", "Alpha Graphs", 2019, A("Bexley Tamarind") +: co)
    val b = crossref("10.99999/p2", "Beta Trees", 2020, A("Bexley Tamarind") +: co)
    val d = decide(ctx(Vector(a, b)), M, mention(a, 1), mention(b, 1))
    assert(d.decision.decision == MatchOutcome.Accepted && d.matchPath == MatchPath.Probabilistic)
  }

  test("P3: incompatible given names are REJECTED") {
    val a = crossref("10.99999/p1", "Alpha", 2019, Vector(A("Paul Ruskin")))
    val b = crossref("10.99999/p2", "Beta", 2020, Vector(A("Pell Ruskin")))
    val d = decide(ctx(Vector(a, b)), M, mention(a, 1), mention(b, 1))
    assert(d.decision.decision == MatchOutcome.Rejected)
  }

  test(
    "P4: compatible names (initial only) with different coauthors stay UNRESOLVED, not REJECTED"
  ) {
    val a = crossref(
      "10.99999/p1",
      "Alpha Graphs",
      2019,
      Vector(A("B. Tamarind"), A("Alda Quorvane"), A("Zoe Voel"))
    )
    val b =
      crossref("10.99999/p2", "Beta Trees", 2020, Vector(A("Bexley Tamarind"), A("Pell Ruskin")))
    val d = decide(ctx(Vector(a, b)), M, mention(a, 1), mention(b, 1))
    assert(d.decision.decision == MatchOutcome.Unresolved, d.score)
  }

  test("source reliability shrinks the score toward 0.5") {
    assert(math.abs(Scorer.shrink(1.0, 0.9) - 0.95) < 1e-12)
    assert(math.abs(Scorer.shrink(0.0, 0.9) - 0.05) < 1e-12)
    assert(Scorer.shrink(0.7, 1.0) == 0.7)
  }

  // ------------------------------------------------------------------ outputs

  test("every decision validates in core and carries provenance and the match path") {
    val c = ctx(Vector(dblpW, oaW))
    val d = decide(c, M, mention(dblpW, 2), mention(oaW, 2))
    assert(Validation.validate(d.decision).isRight)
    val p = d.decision.provenance
    assert(p.sourceDataset == SourceType.Scholarchain && p.runId == ErRunId)
    assert(p.sourceRecordId == d.pair.leftId && p.snapshot == "synthetic-sample")
    assert(p.policyVersion.contains(policy.policyVersion) && p.contentHash.isDefined)
    assert(p.schemaVersion == RecordKind.MatchDecision.current)
    assert(d.entityKind == EntityKind.Researcher && d.schemaVersion == ErVersions.DecisionEnvelope)
    assert(Set(d.left.sourceDataset, d.right.sourceDataset) == Set(
      SourceType.Dblp,
      SourceType.OpenAlex
    ))
    assert(Set(d.left.sourceRecordId, d.right.sourceRecordId) == Set("journals/x/Q19", "W1"))
    assert(d.left.runId == RunId && d.decision.rulesFired.head == s"path:${d.matchPath.wire}")
    assert(d.decision.decidedAt == DecidedAt)
  }

  test("minor 13: a missing content hash is encoded explicitly in the input digest, never as ''") {
    val noHash = oaW.copy(provenance = oaW.provenance.copy(contentHash = None))
    val c = ctx(Vector(dblpW, noHash))
    val p = pairOf(W, dblpW.workId, noHash.workId)
    val d = resolver(c).resolve(p, Vector.empty).fold(e => fail(e.reason), identity)
    val hashOf = Map(
      dblpW.workId -> dblpW.provenance.contentHash.get,
      noHash.workId -> "content-hash-absent"
    )
    val expected = scholarchain.core.ids.ContentHash.of(
      Vector(
        p.id,
        policy.policyVersion,
        policy.featureVersion,
        hashOf(p.leftId),
        hashOf(p.rightId)
      ).mkString("\n")
    )
    assert(d.decision.provenance.contentHash.contains(expected))
  }

  test("a missing member record is an error, not a decision") {
    val c = ctx(Vector(dblpW))
    val r = resolver(c).resolve(pairOf(W, dblpW.workId, "dblp:conf/x/Missing"), Vector.empty)
    assert(r.left.exists(_.reason.startsWith("member-not-found")))
  }

  test("resolution is deterministic and does not modify the source records") {
    val c = ctx(Vector(dblpW, oaW))
    val before = c.works
    val p = pairOf(M, mention(dblpW, 1), mention(oaW, 1))
    val x = resolver(c).resolve(p, Vector.empty)
    val y = resolver(c).resolve(p, Vector.empty)
    assert(x == y && c.works == before)
  }

  test("records failing core validation are refused by the context builder") {
    val bad = dblpW.copy(provenance = null)
    assert(ErContext.build(Vector(bad), Vector.empty).isLeft)
  }
