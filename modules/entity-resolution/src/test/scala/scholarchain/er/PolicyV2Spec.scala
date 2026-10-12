package scholarchain.er

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.CanonicalOrder
import scholarchain.core.model.*
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given
import scholarchain.er.ErFixtures.*
import scholarchain.er.model.*
import scholarchain.er.policy.MatchPolicy

/** er-policy-v2 behavior fixes (Phase 5 repair-01, review findings 1-4 and human decisions 2-3).
  * Each test first shows the defect under the frozen er-policy-v1 baseline, then asserts the v2
  * outcome. All records are hand-built SYNTHETIC fixtures; nothing here is a gold label.
  */
class PolicyV2Spec extends AnyFunSuite:
  private val W = MatchCandidateType.WorkWork
  private val M = MatchCandidateType.MentionMention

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

  private def crossref(doi: String, title: String, year: Int, authors: Vector[A]) =
    work(s"doi:$doi", SourceType.Crossref, title, Some(year), authors, doi = Some(doi))

  // ------------------------------------------------------------------ finding 1

  private val ambDblp = work(
    "dblp:journals/x/T20",
    SourceType.Dblp,
    "Two Tamarinds",
    Some(2020),
    Vector(A("Alda Quorvane"), A("Bexley Tamarind"), A("Bram Tamarind")),
    doi = Some("10.99999/tt")
  )
  private val ambOa = work(
    "openalex:W9",
    SourceType.OpenAlex,
    "Two tamarinds",
    Some(2020),
    Vector(A("A. Quorvane"), A("B. Tamarind"), A("B. Tamarind")),
    doi = Some("10.99999/tt")
  )

  test("F1: an ambiguous name on linked works is UNRESOLVED (ambiguous-linked-name)") {
    val c = ctx(Vector(ambDblp, ambOa))
    Vector(2, 3).foreach { j =>
      val v1 = decide(c, M, mention(ambDblp, 2), mention(ambOa, j), policyV1)
      assert(v1.decision.decision == MatchOutcome.Accepted, s"v1 defect pos2-pos$j")
      assert(v1.matchPath == MatchPath.Probabilistic)
      val d = decide(c, M, mention(ambDblp, 2), mention(ambOa, j))
      assert(d.decision.decision == MatchOutcome.Unresolved, s"v2 pos2-pos$j")
      assert(d.decision.reasonCodes == Vector("ambiguous-linked-name"))
      assert(d.matchPath == MatchPath.DeterministicBibliographic && d.decision.targetId.isEmpty)
    }
  }

  test("F1: the ambiguous-linked-name cap is never sent to the LLM, even a model that accepts") {
    val c = ctx(Vector(ambDblp, ambOa))
    val m = FakeModel("fake-model-v1", answering("accept"))
    val d = resolver(c, adjudicator(Some(m)))
      .resolve(pairOf(M, mention(ambDblp, 2), mention(ambOa, 2)), Vector.empty).toOption.get
    assert(d.decision.decision == MatchOutcome.Unresolved && m.calls == 0)
  }

  // ------------------------------------------------------------------ finding 4

  // Two slots of one DBLP work with the same name, and a third mention whose coauthors match both.
  private val slots = work(
    "dblp:conf/x/S19",
    SourceType.Dblp,
    "Alpha Graphs",
    Some(2019),
    Vector(A("Bexley Tamarind"), A("Bexley Tamarind"), A("Alda Quorvane"), A("Zoe Voel"))
  )
  private val third = crossref(
    "10.99999/s3",
    "Beta Trees",
    2019,
    Vector(A("Bexley Tamarind"), A("Alda Quorvane"), A("Zoe Voel"), A("Bram Tamarind"))
  )

  test("F4: a component of ACCEPTED edges spanning a REJECTED-by-rule pair becomes CONFLICT") {
    val c = ctx(Vector(slots, third))
    val (s1, s2, t) = (mention(slots, 1), mention(slots, 2), mention(third, 1))
    val pairs = Vector(pairOf(M, s1, t), pairOf(M, s2, t), pairOf(M, s1, s2))
    // Pairwise, both edges are ACCEPTED and the two slots are REJECTED by rule.
    Vector(pairs(0), pairs(1)).foreach(p =>
      assert(resolver(c).resolve(p, Vector.empty).toOption.get.decision.decision ==
        MatchOutcome.Accepted)
    )
    val v1 = resolver(c, p = policyV1).resolveAll(pairs.map(_ -> Vector.empty))
    assert(v1.decisions.count(_.decision.decision == MatchOutcome.Accepted) == 2, "v1 defect")
    val res = resolver(c).resolveAll(pairs.map(_ -> Vector.empty))
    assert(res.errors.isEmpty)
    val byId = res.decisions.map(d => d.pairId -> d).toMap
    Vector(pairs(0), pairs(1)).foreach { p =>
      val d = byId(p.id)
      assert(d.decision.decision == MatchOutcome.Conflict && d.decision.targetId.isEmpty)
      assert(d.decision.confidence == 0.0)
      assert(d.decision.reasonCodes.contains("component-conflict"))
      assert(d.decision.reasonCodes.contains(
        s"component-violation:rejected-by-rule:${pairs(2).id}"
      ))
      assert(d.decision.rulesFired.last == "rule:component-consistency")
      assert(Validation.validate(d.decision).isRight)
    }
    assert(byId(pairs(2).id).decision.decision == MatchOutcome.Rejected)
  }

  test("F4: a hard non-match between members is found even when that pair was never decided") {
    val c = ctx(Vector(slots, third))
    val (s1, s2, t) = (mention(slots, 1), mention(slots, 2), mention(third, 1))
    val res =
      resolver(c).resolveAll(Vector(pairOf(M, s1, t), pairOf(M, s2, t)).map(_ -> Vector.empty))
    assert(res.decisions.size == 2)
    assert(res.decisions.forall(_.decision.decision == MatchOutcome.Conflict))
    assert(res.decisions.forall(_.decision.reasonCodes.contains(
      s"component-violation:same-work-slots:${slots.workId}"
    )))
    // A consistent component is left alone.
    val ok = resolver(c).resolveAll(Vector(pairOf(M, s1, t) -> Vector.empty))
    assert(ok.decisions.head.decision.decision == MatchOutcome.Accepted)
  }

  test("review A4: a large consistent component (2100 members) is never downgraded") {
    // Size alone used to downgrade a component (maxComponentSize 2000). A prolific researcher with
    // one stated ORCID on 2100 records forms one consistent component.
    val n = 2100
    val ws = (1 to n).toVector.map(i =>
      crossref(
        f"10.99999/hub$i%05d",
        s"Hub Paper $i",
        2000 + i % 20,
        Vector(A("Bexley Tamarind", orcid = Some("0000-0000-0000-001X")))
      )
    )
    val c = ctx(ws)
    val chain = ws.sliding(2).toVector.map(p => pairOf(M, mention(p(0), 1), mention(p(1), 1)))
    val res = resolver(c).resolveAll(chain.map(_ -> Vector.empty))
    assert(res.errors.isEmpty && res.decisions.size == n - 1)
    assert(res.decisions.forall(_.decision.decision == MatchOutcome.Accepted))
    assert(res.componentViolations == 0 && res.componentDowngradedEdges == 0)
  }

  // Same as `third`, but its first author states an ORCID; `fourth` states the same ORCID.
  private val thirdOrcid = third.copy(authors =
    third.authors.updated(0, third.authors(0).copy(orcid = Some("0000-0000-0000-001X")))
  )
  private val fourth = crossref(
    "10.99999/s4",
    "Gamma Sets",
    2020,
    Vector(A("Bexley Tamarind", orcid = Some("0000-0000-0000-001X")), A("Pell Ruskin"))
  )

  test("review A4: only edges on paths between violating members are downgraded") {
    val c = ctx(Vector(slots, thirdOrcid, fourth))
    val (s1, s2, t, u) =
      (mention(slots, 1), mention(slots, 2), mention(thirdOrcid, 1), mention(fourth, 1))
    val pairs = Vector(pairOf(M, s1, t), pairOf(M, s2, t), pairOf(M, t, u))
    // Pairwise all three are ACCEPTED; s1 and s2 are two slots of one work (hard non-match).
    pairs.foreach(p =>
      assert(resolver(c).resolve(p, Vector.empty).toOption.get.decision.decision ==
        MatchOutcome.Accepted)
    )
    val res = resolver(c).resolveAll(pairs.map(_ -> Vector.empty))
    val byId = res.decisions.map(d => d.pairId -> d).toMap
    Vector(pairs(0), pairs(1)).foreach { p =>
      assert(byId(p.id).decision.decision == MatchOutcome.Conflict)
      assert(byId(p.id).decision.reasonCodes.contains(
        s"component-violation:same-work-slots:${slots.workId}"
      ))
    }
    // t-u is in the same component but on no path between s1 and s2: it stays ACCEPTED.
    assert(byId(pairs(2).id).decision.decision == MatchOutcome.Accepted)
    assert(res.componentViolations == 1 && res.componentDowngradedEdges == 2)
  }

  test("review A4: ComponentGraph finds exactly the edges on some path between two vertices") {
    import scholarchain.er.policy.ComponentGraph
    // Triangle a-b-c, tail c-d-e, branch b-f.
    val g = ComponentGraph(Vector(
      ("e1", "a", "b"),
      ("e2", "b", "c"),
      ("e3", "a", "c"),
      ("e4", "c", "d"),
      ("e5", "d", "e"),
      ("e6", "b", "f")
    ))
    def i(v: String) = g.indexOf(v).get
    def between(u: String, v: String) =
      g.edgesIn(g.blocksBetween(i(u), i(v))).map(g.edgeId).sorted
    assert(between("a", "d") == Vector("e1", "e2", "e3", "e4"))
    assert(between("d", "e") == Vector("e5"))
    assert(between("e", "f") == Vector("e1", "e2", "e3", "e4", "e5", "e6"))
    assert(between("a", "b") == Vector("e1", "e2", "e3"), "the other way round the triangle too")
    assert(g.edgesIn(g.blocksConnecting(Vector(i("d"), i("e"), i("f")))).size == 6)
    assert(g.components.size == 1)
    // A long chain: iterative, no stack overflow, deterministic.
    val chain =
      ComponentGraph((0 until 200000).toVector.map(k => (s"c$k", f"v$k%07d", f"v${k + 1}%07d")))
    assert(chain.blockCount == 200000)
    assert(chain.edgesIn(chain.blocksBetween(
      chain.indexOf("v0000010").get,
      chain.indexOf("v0000013").get
    ))
      .map(chain.edgeId) == Vector("c10", "c11", "c12"))
  }

  test("review-03 R3: edge marking is proportional to the marked edges (many violations, 400k)") {
    import scholarchain.er.policy.ComponentGraph
    // Correctness first: per-block edge lists give exactly the edges of the requested blocks, in
    // ascending order, on a graph with cycles, bridges, and a second component.
    val small = ComponentGraph(Vector(
      ("e1", "a", "b"),
      ("e2", "b", "c"),
      ("e3", "a", "c"),
      ("e4", "c", "d"),
      ("e5", "d", "e"),
      ("e6", "b", "f"),
      ("e7", "x", "y"),
      ("e8", "y", "z"),
      ("e9", "x", "z")
    ))
    (0 until small.blockCount).toVector.flatMap(b => Vector(Set(b), Set(b, (b + 2) % 5))).foreach {
      bs =>
        val naive = (0 until 9).toVector.filter(e => bs(small.blockOf(e)))
        assert(small.edgesIn(bs) == naive, bs)
    }
    assert(small.edgesIn(Set.empty).isEmpty)
    // Work counter (review-05 m1-r04): measured at data access, independently of the output. A
    // request of k blocks holding m edges does exactly k + m units of work: k per-block arrays
    // read plus their m entries. Expected values come from the naive filter, not from the counter.
    def blockSize(b: Int) = (0 until 9).count(e => small.blockOf(e) == b)
    (0 until small.blockCount).toVector.flatMap(b => Vector(Set(b), Set(b, (b + 2) % 5))).foreach {
      bs =>
        val (es, work) = small.edgesInCounted(bs)
        assert(es == small.edgesIn(bs))
        assert(work == bs.size + bs.toVector.map(blockSize).sum, bs)
    }
    val all = (0 until small.blockCount).toSet
    assert(small.edgesInCounted(all) == ((0 until 9).toVector, all.size + 9L))
    assert(small.edgesInCounted(Set.empty) == ((Vector.empty[Int], 0L)))
    // Scale: a 400000-edge chain and 50000 violations, each between two adjacent vertices. Marking
    // that scans every edge per violation examines 400000 edges per call, 2 * 10^10 in total (the
    // repair-02 form took 1388 s here); per-block lists do 2 units of work per call (1 block, 1
    // edge). Two independent checks:
    //  - the work counter must equal requested blocks + returned edges on every call. It lives in
    //    the implementation, so it only certifies the current implementation;
    //  - a generous wall-clock bound (300 s, checked on every call so a regression fails fast). It
    //    catches a scanning rewrite even if the counter is dropped or faked.
    val boundNanos = 300L * 1000000000L
    val n = 400000
    val g = ComponentGraph((0 until n).toVector.map(k => (s"c$k", f"v$k%07d", f"v${k + 1}%07d")))
    val start = System.nanoTime()
    var marked = 0L
    var requested = 0L
    var worked = 0L
    (0 until n by 8).foreach { k =>
      val bs = g.blocksConnecting(Vector(k, k + 1).map(i => g.indexOf(f"v$i%07d").get))
      val (es, work) = g.edgesInCounted(bs)
      assert(bs.size == 1 && es.size == 1 && g.edgeId(es.head) == s"c$k")
      assert(work == bs.size + es.size, s"call $k did $work units for ${bs.size} block(s)")
      assert(es == g.edgesIn(bs))
      marked += es.size
      requested += bs.size
      worked += work
      val elapsed = System.nanoTime() - start
      assert(
        elapsed < boundNanos,
        s"marking exceeded 300 s after call $k (${elapsed / 1000000} ms)"
      )
    }
    assert(marked == n / 8 && requested == n / 8)
    assert(worked == requested + marked, s"$worked units for $requested blocks, $marked edges")
  }

  // ------------------------------------------------------------------ review A1 (version-of)

  private val authors3 = Vector(A("Alda Quorvane"), A("Pell Ruskin"), A("Zoe Voel"))
  private val oaVor = work(
    "openalex:W31",
    SourceType.OpenAlex,
    "Ledger Graphs Revisited",
    Some(2021),
    authors3,
    doi = Some("10.99999/lg"),
    arxiv = Some("2101.00031")
  )
  private val s2NoDoi = work(
    "s2:31",
    SourceType.SemanticScholar,
    "Ledger Graphs Revisited",
    Some(2021),
    authors3,
    arxiv = Some("2101.00031")
  )
  private val crDoi = crossref("10.99999/lg", "Ledger Graphs Revisited", 2021, authors3)

  test("review A1: arXiv-only agreement with a DOI on one side only is UNRESOLVED, not REJECTED") {
    val c = ctx(Vector(oaVor, s2NoDoi))
    val d = decide(c, W, oaVor.workId, s2NoDoi.workId)
    assert(d.decision.decision == MatchOutcome.Unresolved, d.decision.reasonCodes)
    assert(d.decision.decision != MatchOutcome.Rejected)
    assert(d.matchPath == MatchPath.ExactId && d.decision.targetId.isEmpty)
    assert(d.decision.reasonCodes.head == "arxiv-only-agreement")
    assert(d.relation.isEmpty && d.decision.confidence == 0.0)
    // Not decidable by score or LLM either: a model that accepts is never called.
    val m = FakeModel("fake-model-v1", answering("accept"))
    val viaModel = resolver(c, adjudicator(Some(m)))
      .resolve(pairOf(W, oaVor.workId, s2NoDoi.workId), Vector.empty).toOption.get
    assert(viaModel.decision.decision == MatchOutcome.Unresolved && m.calls == 0)
  }

  test("review A1: with positive preprint evidence the pair is REJECTED with VERSION_OF") {
    val pre = s2NoDoi.copy(venueName = Some("CoRR"))
    val c = ctx(Vector(oaVor, pre))
    val d = decide(c, W, oaVor.workId, pre.workId)
    assert(d.decision.decision == MatchOutcome.Rejected && d.matchPath == MatchPath.ExactId)
    assert(d.relation.contains(ErRelation(RelationType.VersionOf, pre.workId, oaVor.workId)))
    assert(d.decision.reasonCodes.head == "version-of")
    assert(d.decision.reasonCodes.contains("preprint-evidence:preprint-venue"))
  }

  test("review A1: the OA-Crossref DOI edge is not downgraded when version-of is only inferred") {
    val c = ctx(Vector(oaVor, s2NoDoi, crDoi))
    val pairs = Vector(
      pairOf(W, oaVor.workId, crDoi.workId),
      pairOf(W, s2NoDoi.workId, crDoi.workId),
      pairOf(W, oaVor.workId, s2NoDoi.workId)
    )
    val res = resolver(c).resolveAll(pairs.map(_ -> Vector.empty))
    val byId = res.decisions.map(d => d.pairId -> d).toMap
    val doiEdge = byId(pairs(0).id)
    assert(
      doiEdge.decision.decision == MatchOutcome.Accepted && doiEdge.matchPath == MatchPath.ExactId
    )
    assert(byId(pairs(1).id).decision.decision == MatchOutcome.Accepted)
    assert(byId(pairs(2).id).decision.decision == MatchOutcome.Unresolved)
    assert(res.componentViolations == 0 && res.componentDowngradedEdges == 0)
    // Control: with preprint evidence the same component holds a real version-of violation.
    val pre = s2NoDoi.copy(venueName = Some("CoRR"))
    val c2 = ctx(Vector(oaVor, pre, crDoi))
    val res2 = resolver(c2).resolveAll(pairs.map(_ -> Vector.empty))
    val by2 = res2.decisions.map(d => d.pairId -> d).toMap
    assert(by2(pairs(2).id).decision.decision == MatchOutcome.Rejected)
    assert(by2(pairs(1).id).matchPath == MatchPath.DeterministicBibliographic)
    Vector(pairs(0), pairs(1)).foreach(p =>
      assert(by2(p.id).decision.decision == MatchOutcome.Conflict, p.id)
    )
    assert(
      by2(pairs(0).id).decision.reasonCodes.contains("component-violation:version-of:2101.00031")
    )
    assert(res2.componentDowngradedEdges == 2)
  }

  test("review-03 R2: a CoRR record and a DOI record agreeing on arXiv AND DBLP stay ACCEPTED") {
    // The reviewer's input: P is DBLP's CoRR record (arXiv DOI, so no DOI under er-normalize-v2;
    // preprint evidence: CoRR key and venue). S carries a journal DOI, the arXiv ID, and P's DBLP
    // key. Pairwise they agree on arXiv and DBLP, so arXiv is not their only agreement: EXACT_ID
    // ACCEPTED. C is a Crossref record of S's DOI; it has no arXiv ID, so it can never be a
    // version-of member. The repair-02 post-pass raised a version-of violation on {P, S} from the
    // shared arXiv ID alone (one `component-violation:version-of` code, on P-S) and downgraded P-S
    // to CONFLICT. Review-04 n2 corrected this comment, which used to name {P, C} as well.
    val corrKey = "journals/corr/abs-2101-00031"
    val p = work(
      s"dblp:$corrKey",
      SourceType.Dblp,
      "Ledger Graphs Revisited",
      Some(2021),
      authors3,
      doi = Some("10.48550/arxiv.2101.00031"),
      venueName = Some("CoRR")
    )
    val s = work(
      "s2:71",
      SourceType.SemanticScholar,
      "Ledger Graphs Revisited",
      Some(2021),
      authors3,
      doi = Some("10.99999/lg71"),
      arxiv = Some("2101.00031"),
      externalIds = Map("dblp" -> corrKey)
    )
    val cr = crossref("10.99999/lg71", "Ledger Graphs Revisited", 2021, authors3)
    val c = ctx(Vector(p, s, cr))
    val ps = pairOf(W, p.workId, s.workId)
    val sc = pairOf(W, s.workId, cr.workId)
    val pairwise = decide(c, W, p.workId, s.workId)
    assert(pairwise.decision.decision == MatchOutcome.Accepted)
    assert(pairwise.matchPath == MatchPath.ExactId && pairwise.relation.isEmpty)
    val res = resolver(c).resolveAll(Vector(ps, sc).map(_ -> Vector.empty))
    val byId = res.decisions.map(d => d.pairId -> d).toMap
    assert(byId(ps.id).decision.decision == MatchOutcome.Accepted, byId(ps.id).decision.reasonCodes)
    assert(byId(sc.id).decision.decision == MatchOutcome.Accepted, byId(sc.id).decision.reasonCodes)
    assert(res.componentViolations == 0 && res.componentDowngradedEdges == 0)
  }

  // ------------------------------------------------------------------ review A2 (accept evidence)

  private val venue = Some("Synthetic Journal of Collaboration Studies")
  private def a2Pair(
      coauthors: Vector[A],
      contextual: Boolean,
      affOa: Vector[String] = Vector.empty,
      affDb: Vector[String] = Vector.empty,
      affIdsOa: Vector[String] = Vector.empty,
      affIdsDb: Vector[String] = Vector.empty,
      asserted: Boolean = true
  ) =
    val oa = work(
      "openalex:W41",
      SourceType.OpenAlex,
      if contextual then "Ledger Graphs at Scale" else "Alpha",
      Some(2020),
      A("Bexley Tamarind", Some("A41"), affNames = affOa, affIds = affIdsOa) +: coauthors,
      venueName = if contextual then venue else None
    )
    val db = work(
      "dblp:journals/synth/T41",
      SourceType.Dblp,
      if contextual then "Ledger Graphs at Scale" else "Omega Trees",
      Some(2020),
      A("Bexley Tamarind", Some("Bexley Tamarind"), affNames = affDb, affIds = affIdsDb) +:
        coauthors,
      venueName = if contextual then venue else None
    )
    // The OpenAlex profile asserts the DBLP person key (`id.asserted.agree`); without it the pair
    // carries no profile assertion at all.
    val p = profile(
      SourceAuthorNamespace.OpenAlex,
      "A41",
      "Bexley Tamarind",
      Map("dblp" -> Vector("Bexley Tamarind"))
    )
    (
      ctx(Vector(oa, db), if asserted then Vector(p) else Vector.empty),
      mention(oa, 1),
      mention(db, 1)
    )

  test("review A2: name + profile assertion + weak context never gives a probabilistic ACCEPT") {
    val (c, a, b) = a2Pair(Vector.empty, contextual = true)
    val d = decide(c, M, a, b)
    val score = d.decision.features("score.match")
    assert(score >= policy.researcher.acceptThreshold, s"the score alone would accept: $score")
    assert(d.decision.features.get("id.asserted.agree").contains(1.0))
    assert(d.decision.decision == MatchOutcome.Unresolved && d.matchPath == MatchPath.Probabilistic)
    assert(d.decision.reasonCodes.contains("accept-lacks-qualifying-evidence"))
    assert(d.decision.rulesFired.contains("rule:accept-evidence") && d.decision.targetId.isEmpty)
    // One qualifying feature (a shared coauthor) makes the same pair ACCEPTED.
    val (c2, a2, b2) = a2Pair(Vector(A("Alda Quorvane")), contextual = true)
    val ok = decide(c2, M, a2, b2)
    assert(ok.decision.decision == MatchOutcome.Accepted && ok.matchPath == MatchPath.Probabilistic)
  }

  test("review A2: an LLM accept resting only on a profile assertion stays UNRESOLVED") {
    val (c, a, b) = a2Pair(Vector.empty, contextual = false)
    val m = FakeModel("fake-model-v1", answering("accept"))
    val d = resolver(c, adjudicator(Some(m))).resolve(pairOf(M, a, b), Vector.empty).toOption.get
    assert(m.calls == 1, "eligible for the LLM: the assertion is non-name evidence")
    assert(
      d.matchPath == MatchPath.LlmAdjudicated && d.decision.decision == MatchOutcome.Unresolved
    )
    assert(d.decision.reasonCodes.contains("accept-lacks-qualifying-evidence"))
  }

  test(
    "review-03 R1: generic affiliation tokens are not qualifying evidence (Oxford vs Cambridge)"
  ) {
    // The reviewer's failure input: the A2 pair plus two different universities. Before the fix the
    // shared tokens {university, of} gave a token Jaccard of 0.5, which qualified the accept.
    val (c, a, b) = a2Pair(
      Vector.empty,
      contextual = true,
      affOa = Vector("University of Oxford"),
      affDb = Vector("University of Cambridge")
    )
    val d = decide(c, M, a, b)
    assert(d.decision.features("score.match") >= policy.researcher.acceptThreshold)
    assert(d.decision.features.get("affiliation.name_similarity").contains(0.0))
    assert(d.decision.decision == MatchOutcome.Unresolved && d.matchPath == MatchPath.Probabilistic)
    assert(d.decision.reasonCodes.contains("accept-lacks-qualifying-evidence"))
    assert(d.decision.targetId.isEmpty)
    // Only generic words on both sides: the feature is absent (not 0, not positive).
    val (c0, a0, b0) = a2Pair(
      Vector.empty,
      contextual = true,
      affOa = Vector("The University"),
      affDb = Vector("Department of the Faculty")
    )
    val d0 = decide(c0, M, a0, b0)
    assert(!d0.decision.features.contains("affiliation.name_similarity"))
    assert(d0.decision.decision == MatchOutcome.Unresolved)
    // Under the frozen er-policy-v1 definition the generic tokens still count (0.5).
    val v1 = decide(c, M, a, b, policyV1)
    assert(v1.decision.features.get("affiliation.name_similarity").contains(0.5))
  }

  test("review-03 R1 control (changed in repair-04): a shared institution token is score only") {
    // repair-03 expected ACCEPTED here: the shared token "oxford" qualified the accept. Human
    // decision 1 of repair-04 removed `affiliation.name_similarity` from `acceptRequiresAnyOf` (and
    // from `llmRequiresAnyOf`), because a printed-name overlap cannot tell a shared institution
    // from a shared location, discipline, or qualifier token. The feature is still computed with
    // its stop words and still adds to the score; it no longer qualifies an accept on its own.
    val (c, a, b) = a2Pair(
      Vector.empty,
      contextual = true,
      affOa = Vector("Department of Statistics, University of Oxford"),
      affDb = Vector("University of Oxford")
    )
    val d = decide(c, M, a, b)
    // {statistics, oxford} vs {oxford} after the generic words are removed.
    assert(d.decision.features.get("affiliation.name_similarity").contains(0.5))
    assert(d.decision.features("score.match") >= policy.researcher.acceptThreshold)
    assert(d.decision.decision == MatchOutcome.Unresolved && d.matchPath == MatchPath.Probabilistic)
    assert(d.decision.reasonCodes.contains("accept-lacks-qualifying-evidence"))
    assert(d.decision.targetId.isEmpty)
  }

  // ------------------------------------------------------------------ repair-04 decision 1

  private val csOxford = Vector("Department of Computer Science, Oxford")
  private val csCambridge = Vector("Department of Computer Science, Cambridge")

  test("repair-04 D1: a shared discipline in affiliation names does not qualify an accept") {
    // A2 pair (same name, profile assertion, same year and venue, similar title) at two different
    // universities: {computer, science, oxford} vs {computer, science, cambridge} = 2/4 = 0.5.
    val (c, a, b) = a2Pair(Vector.empty, contextual = true, affOa = csOxford, affDb = csCambridge)
    val d = decide(c, M, a, b)
    assert(d.decision.features.get("affiliation.name_similarity").contains(0.5))
    assert(d.decision.features("score.match") >= policy.researcher.acceptThreshold)
    assert(d.decision.decision == MatchOutcome.Unresolved && d.matchPath == MatchPath.Probabilistic)
    assert(d.decision.reasonCodes.contains("accept-lacks-qualifying-evidence"))
    assert(d.decision.rulesFired.contains("rule:accept-evidence") && d.decision.targetId.isEmpty)
    assert(!policy.researcher.acceptRequiresAnyOf.contains("affiliation.name_similarity"))
  }

  test("repair-04 D1: affiliation names alone do not make a pair LLM-eligible (0 model calls)") {
    // The same setup without the profile assertion, so that nothing else is non-name evidence: the
    // score falls into the LLM band and only `affiliation.name_similarity` is positive.
    val (c, a, b) = a2Pair(
      Vector.empty,
      contextual = true,
      affOa = csOxford,
      affDb = csCambridge,
      asserted = false
    )
    val m = FakeModel("fake-model-v1", answering("accept"))
    val d = resolver(c, adjudicator(Some(m))).resolve(pairOf(M, a, b), Vector.empty).toOption.get
    val score = d.decision.features("score.match")
    assert(policy.researcher.llmBand.contains(score), s"score $score must lie in the LLM band")
    assert(d.decision.features.get("affiliation.name_similarity").contains(0.5))
    assert(!d.decision.features.contains("id.asserted.agree"))
    assert(m.calls == 0, "not eligible for the LLM")
    assert(d.decision.decision == MatchOutcome.Unresolved && d.matchPath == MatchPath.Probabilistic)
    assert(d.decision.reasonCodes.contains("llm-ineligible-no-non-name-evidence"))
    assert(!policy.researcher.llmRequiresAnyOf.contains("affiliation.name_similarity"))
  }

  test("repair-04 D1 control: a shared affiliation ID still qualifies the accept") {
    val (c, a, b) = a2Pair(
      Vector.empty,
      contextual = true,
      affOa = csOxford,
      affDb = csOxford,
      affIdsOa = Vector("openalex:I0000000041"),
      affIdsDb = Vector("openalex:I0000000041")
    )
    val d = decide(c, M, a, b)
    assert(d.decision.features.get("affiliation.id_overlap").contains(1.0))
    assert(d.decision.decision == MatchOutcome.Accepted && d.matchPath == MatchPath.Probabilistic)
    assert(!d.decision.reasonCodes.contains("accept-lacks-qualifying-evidence"))
    // Different affiliation IDs (0) do not qualify; the identical printed names still do not either.
    val (c2, a2, b2) = a2Pair(
      Vector.empty,
      contextual = true,
      affOa = csOxford,
      affDb = csOxford,
      affIdsOa = Vector("openalex:I0000000041"),
      affIdsDb = Vector("openalex:I0000000042")
    )
    val d2 = decide(c2, M, a2, b2)
    assert(d2.decision.features.get("affiliation.id_overlap").contains(0.0))
    assert(d2.decision.features.get("affiliation.name_similarity").contains(1.0))
    assert(d2.decision.decision != MatchOutcome.Accepted)
  }

  test("review-03 N1: the shipped WORK accept rule is not inert (Y. Wang vs L. Wang)") {
    // Same title, year, and venue, one author each with the same family name: the shipped v2
    // weights reach the work accept threshold without any qualifying feature.
    val cr = crossref("10.99999/yw", "Graph Ledgers", 2020, Vector(A("Y. Wang")))
      .copy(venueName = venue)
    val db = work(
      "dblp:conf/synth/W20",
      SourceType.Dblp,
      "Graph Ledgers",
      Some(2020),
      Vector(A("L. Wang")),
      venueName = venue
    )
    val c = ctx(Vector(cr, db))
    val d = decide(c, W, cr.workId, db.workId)
    val score = d.decision.features("score.match")
    assert(score >= policy.work.acceptThreshold, s"the shipped weights alone accept: $score")
    assert(d.decision.features.get("authors.overlap").contains(0.0))
    assert(d.decision.features.get("authors.first_author_match").contains(1.0))
    assert(d.decision.decision == MatchOutcome.Unresolved && d.matchPath == MatchPath.Probabilistic)
    assert(d.decision.reasonCodes.contains("accept-lacks-qualifying-evidence"))
    assert(d.decision.rulesFired.contains("rule:accept-evidence"))
    // Without the rule (frozen v1, same work weights) the pair is ACCEPTED.
    assert(decide(c, W, cr.workId, db.workId, policyV1).decision.decision == MatchOutcome.Accepted)
  }

  test("review A2: a work ACCEPT by score needs authors, a repository, or citations") {
    // A second, independent work input (one author each, different family names), shown with a
    // test-only bias; the shipped-policy case is review-03 N1 above.
    val lenient = policy.copy(work = policy.work.copy(bias = -3.0))
    val x = work(
      "dblp:conf/x/G1",
      SourceType.Dblp,
      "Graph Ledgers",
      Some(2020),
      Vector(A("Alda Quorvane")),
      venueName = venue
    )
    val y = work(
      "openalex:W51",
      SourceType.OpenAlex,
      "Graph Ledgers",
      Some(2020),
      Vector(A("Pell Ruskin")),
      venueName = venue
    )
    val c = ctx(Vector(x, y))
    val d = decide(c, W, x.workId, y.workId, lenient)
    assert(d.decision.features("score.match") >= lenient.work.acceptThreshold)
    assert(d.decision.features.get("authors.overlap").contains(0.0))
    assert(d.decision.decision == MatchOutcome.Unresolved)
    assert(d.decision.reasonCodes.contains("accept-lacks-qualifying-evidence"))
    // With a shared author the same pair is ACCEPTED.
    val shared = work(
      "openalex:W51",
      SourceType.OpenAlex,
      "Graph Ledgers",
      Some(2020),
      Vector(A("Alda Quorvane")),
      venueName = venue
    )
    val c2 = ctx(Vector(x, shared))
    assert(decide(c2, W, x.workId, shared.workId, lenient).decision.decision ==
      MatchOutcome.Accepted)
  }

  // ------------------------------------------------------------------ review A3 (DBLP name lists)

  test("review A3: an S2 list of DBLP names is not several identities (no id-multivalued)") {
    val s2 = work(
      "s2:61",
      SourceType.SemanticScholar,
      "Tamarind Graphs",
      Some(2021),
      Vector(A("B. Tamarind", Some("900000261")), A("Alda Quorvane")),
      doi = Some("10.99999/tg")
    )
    val db = work(
      "dblp:conf/x/T61",
      SourceType.Dblp,
      "Tamarind Graphs",
      Some(2021),
      Vector(
        A("Bexley Tamarind", Some("Bexley Tamarind")),
        A("Alda Quorvane", Some("Alda Quorvane"))
      ),
      doi = Some("10.99999/tg")
    )
    val names = profile(
      SourceAuthorNamespace.SemanticScholar,
      "900000261",
      "B. Tamarind",
      Map("dblp" -> Vector("Bexley Tamarind", "B. Tamarind"))
    )
    val c = ctx(Vector(s2, db), Vector(names))
    val raw = scholarchain.er.ids.ExactIdentifiers.mentionIds(c.mentions(mention(s2, 1)), c)
    assert(raw.full.multiValuedPersonNamespaces.nonEmpty, "the raw list holds two DBLP values")
    val d = decide(c, M, mention(s2, 1), mention(db, 1))
    assert(d.decision.decision == MatchOutcome.Accepted, d.decision.reasonCodes)
    assert(!d.decision.reasonCodes.exists(_.startsWith("id-multivalued")))
    assert(d.decision.features.get("id.asserted.agree").contains(1.0))
    // Only "B. Tamarind" asserted: it names no DBLP key, so it is no evidence either way.
    val onlyAlias = names.copy(externalIds = Map("dblp" -> Vector("B. Tamarind")))
    val c2 = ctx(Vector(s2, db), Vector(onlyAlias))
    val d2 = decide(c2, M, mention(s2, 1), mention(db, 1))
    assert(d2.decision.decision == MatchOutcome.Accepted)
    assert(!d2.decision.features.contains("id.asserted.disagree"))
    // A DBLP person profile listing the alias resolves it to that key.
    val dblpProfile =
      profile(SourceAuthorNamespace.DblpPerson, "Bexley Tamarind", "Bexley Tamarind")
        .copy(nameVariants = Vector("B. Tamarind"))
    val c3 = ctx(Vector(s2, db), Vector(onlyAlias, dblpProfile))
    assert(decide(c3, M, mention(s2, 1), mention(db, 1)).decision.features.get("id.asserted.agree")
      .contains(1.0))
  }

  test("review A3: two values that resolve to distinct DBLP person keys still block ACCEPTED") {
    val s2 = work(
      "s2:62",
      SourceType.SemanticScholar,
      "Ruskin Graphs",
      Some(2021),
      Vector(A("P. Ruskin", Some("900000262")), A("Alda Quorvane")),
      doi = Some("10.99999/rg")
    )
    val db = work(
      "dblp:conf/x/R62",
      SourceType.Dblp,
      "Ruskin Graphs",
      Some(2021),
      Vector(A("Pell Ruskin", Some("Pell Ruskin 0001")), A("Alda Quorvane")),
      doi = Some("10.99999/rg")
    )
    val other = work(
      "dblp:conf/x/R63",
      SourceType.Dblp,
      "Other",
      Some(2020),
      Vector(A("Pell Ruskin", Some("Pell Ruskin 0002")))
    )
    val p = profile(
      SourceAuthorNamespace.SemanticScholar,
      "900000262",
      "P. Ruskin",
      Map("dblp" -> Vector("Pell Ruskin 0001", "Pell Ruskin 0002"))
    )
    val c = ctx(Vector(s2, db, other), Vector(p))
    val d = decide(c, M, mention(s2, 1), mention(db, 1))
    assert(d.decision.decision != MatchOutcome.Accepted)
    assert(d.decision.reasonCodes.contains("id-multivalued:dblp-person"))
    // A value with a DBLP homonym number is a person key even when the snapshot lacks its record.
    val c2 = ctx(Vector(s2, db), Vector(p))
    val d2 = decide(c2, M, mention(s2, 1), mention(db, 1))
    assert(d2.decision.decision != MatchOutcome.Accepted)
    assert(d2.decision.reasonCodes.contains("id-multivalued:dblp-person"))
  }

  // ------------------------------------------------------------------ finding 3 and decision 2

  private val co = Vector(A("Alda Quorvane"), A("Zoe Voel"))

  test("F3: a profile asserting two ORCIDs never gives ACCEPTED for its mentions") {
    val oa = work(
      "openalex:W8",
      SourceType.OpenAlex,
      "Alpha Graphs",
      Some(2019),
      A("Bexley Tamarind", Some("A9")) +: co
    )
    val x = crossref(
      "10.99999/x1",
      "Beta",
      2019,
      A("Bexley Tamarind", orcid = Some("0000-0000-0000-001X")) +: co
    )
    val y = crossref(
      "10.99999/y1",
      "Gamma",
      2019,
      A("Bexley Tamarind", orcid = Some("0000-0000-0000-0028")) +: co
    )
    val p = profile(
      SourceAuthorNamespace.OpenAlex,
      "A9",
      "Bexley Tamarind",
      Map("orcid" -> Vector("0000-0000-0000-001X", "0000-0000-0000-0028"))
    )
    val c = ctx(Vector(oa, x, y), Vector(p))
    Vector(x, y).foreach { o =>
      val v1 = decide(c, M, mention(oa, 1), mention(o, 1), policyV1)
      assert(v1.decision.decision == MatchOutcome.Accepted && v1.matchPath == MatchPath.ExactId)
      val d = decide(c, M, mention(oa, 1), mention(o, 1))
      assert(d.decision.decision == MatchOutcome.Unresolved, d.decision.reasonCodes)
      assert(d.decision.reasonCodes.contains("identity-ambiguous"))
      assert(d.decision.reasonCodes.contains("id-multivalued:orcid"))
    }
    assert(decide(c, M, mention(x, 1), mention(y, 1)).decision.decision != MatchOutcome.Accepted)
  }

  test("F3: two stated values in one person namespace turn an exact-ID accept into CONFLICT") {
    // The ORCID record joined through the mention's iD restates a different iD: the mention's
    // stated ORCID set has two values.
    val o1 = crossref(
      "10.99999/o1",
      "A",
      2019,
      Vector(A("Pell Ruskin", orcid = Some("0000-0000-0000-0036")))
    )
    val o2 = crossref(
      "10.99999/o2",
      "B",
      2019,
      Vector(A("Pell Ruskin", orcid = Some("0000-0000-0000-0036")))
    )
    val rec = profile(SourceAuthorNamespace.Orcid, "0000-0000-0000-0036", "Pell Ruskin")
    val base = ctx(Vector(o1, o2))
    val c =
      base.copy(profiles = Map(rec.profileKey -> rec.copy(sourceAuthorId = "0000-0000-0000-001X")))
    val v1 = decide(c, M, mention(o1, 1), mention(o2, 1), policyV1)
    assert(v1.decision.decision == MatchOutcome.Accepted, "v1 defect")
    val d = decide(c, M, mention(o1, 1), mention(o2, 1))
    assert(d.decision.decision == MatchOutcome.Conflict && d.matchPath == MatchPath.ExactId)
    assert(d.decision.reasonCodes.contains("id-multivalued:orcid"))
  }

  test("decision 2: a profile-asserted identifier alone never decides EXACT_ID ACCEPTED") {
    val s2 = work(
      "s2:7",
      SourceType.SemanticScholar,
      "Alpha Graphs",
      Some(2019),
      Vector(A("B. Tamarind", Some("900000102")))
    )
    val db = work(
      "dblp:conf/x/Z20",
      SourceType.Dblp,
      "Beta Trees",
      Some(2020),
      Vector(A("Bexley Tamarind", Some("Bexley Tamarind")))
    )
    val p = profile(
      SourceAuthorNamespace.SemanticScholar,
      "900000102",
      "Bexley Tamarind",
      Map("dblp" -> Vector("Bexley Tamarind"))
    )
    val c = ctx(Vector(s2, db), Vector(p))
    val v1 = decide(c, M, mention(s2, 1), mention(db, 1), policyV1)
    assert(v1.decision.decision == MatchOutcome.Accepted && v1.matchPath == MatchPath.ExactId)
    val d = decide(c, M, mention(s2, 1), mention(db, 1))
    assert(d.matchPath != MatchPath.ExactId && d.decision.decision != MatchOutcome.Accepted)
    assert(d.decision.features.get("id.asserted.agree").contains(1.0))
  }

  // ------------------------------------------------------------------ decision 3 (version-of)

  test("decision 3: preprint and version of record are REJECTED with relation VERSION_OF") {
    val arxivDoi = "https://doi.org/10.48550/arXiv.2101.00001"
    val vor =
      crossref("10.99999/j", "Graph Ledgers", 2022, Vector(A("Alda Quorvane"), A("Pell Ruskin")))
        .copy(eeLinks = Vector(arxivDoi))
    val pre = work(
      "s2:5",
      SourceType.SemanticScholar,
      "Graph Ledgers",
      Some(2021),
      Vector(A("A. Quorvane"), A("P. Ruskin")),
      arxiv = Some("2101.00001"),
      eeLinks = Vector(arxivDoi)
    )
    val c = ctx(Vector(vor, pre))
    val v1 = decide(c, W, vor.workId, pre.workId, policyV1)
    assert(v1.decision.decision == MatchOutcome.Accepted, "v1 agreed on the arXiv DOI")
    val d = decide(c, W, vor.workId, pre.workId)
    assert(d.decision.decision == MatchOutcome.Rejected && d.matchPath == MatchPath.ExactId)
    assert(d.decision.reasonCodes.head == "version-of")
    assert(d.relation.contains(ErRelation(RelationType.VersionOf, pre.workId, vor.workId)))
    assert(d.schemaVersion == "er-decision-v2")
    assert(upickle.default.read[ErDecision](upickle.default.write(d)) == d)
    // Their authors are still the same people (linked works, unique compatible names).
    val m = decide(c, M, mention(vor, 1), mention(pre, 1))
    assert(m.decision.decision == MatchOutcome.Accepted)
    assert(m.matchPath == MatchPath.DeterministicBibliographic)
  }
