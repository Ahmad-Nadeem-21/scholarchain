package scholarchain.rag.resolve

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{EvidenceType, QueryOperation as Op, QueryStage, YearWindow}
import scholarchain.core.text.{NameNormalization, NameNormalizationGolden}
import scholarchain.core.validation.{Validation, Validators}
import scholarchain.rag.plan.PlannerTestSupport
import scholarchain.rag.resolve.FakeGraph.*
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.read.NameCandidate

class ResearcherResolverSpec extends AnyFunSuite:

  private val run = PlannerTestSupport.Run
  private val lim = PlannerTestSupport.limits()
  private val Pell = "Pell Ruskin"
  private val PellKey = "pell ruskin"
  private val w1 = YearWindow(2015, 2019)

  private def cp(codePoints: Int*): String = new String(codePoints.toArray, 0, codePoints.length)

  private def resolver(g: FakeGraph, l: scholarchain.rag.pipeline.RuntimeLimits = lim) =
    new ResearcherResolverAgent(g, l, PlannerTestSupport.stepClock())

  private def one(g: FakeGraph, name: String, window: Option[YearWindow] = None): NameOutcome =
    resolver(g).resolveName(name, window)

  private def graph(cs: NameCandidate*): FakeGraph =
    val g = new FakeGraph
    g.candidatesByKey = Map(PellKey -> cs.toVector)
    g

  // ---------------------------------------------------------------- resolved

  test("one accepted-linked candidate resolves, after exactly one lookup by the normalized key") {
    val g = graph(candidate(1))
    val o = one(g, "  Pell   RUSKIN ")
    o match
      case r: NameOutcome.Resolved =>
        assert(r.researcherId == rid(1) && r.lookupKey == PellKey)
      case other => fail(s"unexpected $other")
    assert(g.nameQueries.map(q => (q.normalizedName, q.limit)) == Vector((PellKey, 5)))
    assert(g.coauthorQueries.isEmpty && g.researcherQueries.isEmpty && g.otherCalls.isEmpty)
  }

  test("the candidate limit comes from configuration") {
    val g = graph(candidate(1))
    val l = PlannerTestSupport.limits(Map("SCHOLARCHAIN_RUNTIME_RESOLVER_MAX_CANDIDATES" -> "2"))
    resolver(g, l).resolveName(Pell, None)
    assert(g.nameQueries.head.limit == 2)
  }

  // ---------------------------------------------------------------- ambiguity

  private val common = Vector(
    candidate(
      1,
      nameMentions = 9,
      totalMentions = 12,
      minConfidence = 0.99,
      maxConfidence = 0.99,
      authors = ids("dblp:Pell Ruskin 0001"),
      orcids = ids("orcid:0000-0000-0000-001X"),
      affiliations = ids("openalex:I1")
    ),
    candidate(
      2,
      nameMentions = 2,
      authors = ids("dblp:Pell Ruskin 0002"),
      affiliations = ids("openalex:I2")
    ),
    candidate(3, nameMentions = 1, totalMentions = 1, minConfidence = 0.4, maxConfidence = 0.6)
  )

  test("a common name returns every candidate with its identifying facts and chooses none") {
    val g = graph(common*)
    g.coauthorsOf = Map(
      rid(1) -> Right(Vector(coauthor(10, "Alda Quorvane", 4), coauthor(11, "Sered Vask", 7))),
      rid(2) -> Right(Vector(coauthor(12, "Tamar Quill", 1)))
    )
    val o = one(g, Pell, Some(w1))
    o match
      case a: NameOutcome.Ambiguous =>
        assert(a.reason == AmbiguityReason.MultipleCandidates)
        assert(a.candidates.map(_.researcherId) == Vector(rid(1), rid(2), rid(3)))
        val c1 = a.candidates.head
        assert(c1.sourceAuthorIds.values == Vector("dblp:Pell Ruskin 0001"))
        assert(c1.orcids.values == Vector("orcid:0000-0000-0000-001X"))
        assert(c1.affiliationIds.values == Vector("openalex:I1"))
        assert(c1.researcherMentionCount == 12 && c1.nameMentionCount == Some(9L))
        assert(c1.resolution.exists(r => r.minConfidence == 0.99 && r.statuses == Vector("LINKED")))
        assert(c1.identityStatus == "LINKED" && c1.identityPolicyVersion == "identity-test-v1")
        // coauthor context, strongest collaboration first, with the window it was read for
        c1.coauthors match
          case CoauthorContext.Available(w, sample, _) =>
            assert(w == w1 && sample.map(_.coauthorName) == Vector("Sered Vask", "Alda Quorvane"))
          case other => fail(s"unexpected $other")
        assert(a.candidates(2).coauthors.isInstanceOf[CoauthorContext.Available])
      case other => fail(s"expected Ambiguous, got $other")
    // one name lookup, then one bounded coauthor read per candidate
    assert(g.nameQueries.size == 1 && g.coauthorQueries.size == 3)
    assert(g.coauthorQueries.forall(q =>
      q.window == w1 && q.limit == lim.runtime.resolverMaxCandidates
    ))
  }

  test("an ambiguous name without a known window gets no coauthor context and no extra read") {
    val g = graph(common*)
    val o = one(g, Pell, None).asInstanceOf[NameOutcome.Ambiguous]
    assert(o.candidates.forall(_.coauthors == CoauthorContext.NotRequested))
    assert(g.coauthorQueries.isEmpty)
  }

  test("a window the run does not serve leaves the candidate listed, with the reason") {
    val g = graph(common.take(2)*)
    g.coauthorsOf = Map(rid(1) -> Left(StorageError.WindowNotServed(
      "2015-2019",
      "run:v1:x",
      Vector("2010-2014")
    )))
    val o = one(g, Pell, Some(w1)).asInstanceOf[NameOutcome.Ambiguous]
    assert(o.candidates.size == 2)
    assert(o.candidates.head.coauthors.isInstanceOf[CoauthorContext.Unavailable])
  }

  test("a cut list is ambiguous even when one candidate is shown") {
    val g = graph(candidate(1, nameMentions = 5), candidate(2, nameMentions = 1))
    val l = PlannerTestSupport.limits(Map("SCHOLARCHAIN_RUNTIME_RESOLVER_MAX_CANDIDATES" -> "1"))
    val o = resolver(g, l).resolveName(Pell, None)
    o match
      case a: NameOutcome.Ambiguous =>
        assert(a.reason == AmbiguityReason.ListTruncated && a.candidates.size == 1)
      case other => fail(s"unexpected $other")
  }

  test("a list longer than the limit is cut at the limit and reported ambiguous") {
    val g = graph((1 to 7).map(i => candidate(i, nameMentions = 10L - i))*)
    val o = one(g, Pell, None).asInstanceOf[NameOutcome.Ambiguous]
    assert(o.reason == AmbiguityReason.ListTruncated && o.candidates.size == 5)
  }

  test("no spread of mention counts or confidences makes an ambiguous name resolve") {
    for
      n <- 2 to 6
      dominant <- Seq(1L, 50L, 1000L)
    do
      val cs = (1 to n).map(i =>
        candidate(
          i,
          nameMentions = if i == 1 then dominant else 1,
          totalMentions = dominant + 1,
          minConfidence = if i == 1 then 1.0 else 0.5,
          maxConfidence = if i == 1 then 1.0 else 0.5
        )
      )
      val o = one(graph(cs*), Pell, None)
      assert(!o.isInstanceOf[NameOutcome.Resolved], s"$n candidates, dominant $dominant")
      assert(o.isInstanceOf[NameOutcome.Ambiguous])
  }

  // ---------------------------------------------------------------- not found, uncertain

  test("no candidate is NotFound, with a NOT_FOUND identity evidence item") {
    val g = graph()
    val p = plan(
      Vector(Pell),
      Vector(opTarget(Op.DirectCoauthors, Vector(Pell))),
      Vector(Op.DirectCoauthors)
    )
    val r = resolver(g).resolve(p, run)
    assert(r.outcomes.head == NameOutcome.NotFound(Pell, PellKey))
    assert(r.evidence.size == 1 && r.evidence.head.attributes("resolutionOutcome") == "NOT_FOUND")
    assert(r.evidence.head.subjectIds.isEmpty)
    assert(r.readiness.head.isInstanceOf[OperationReadiness.NeedsClarification])
  }

  private val uncertain: Vector[(String, NameCandidate)] = Vector(
    "conflict" -> candidate(
      1,
      identityStatus = "CONFLICT_CANDIDATE",
      statuses = Vector("CONFLICT_CANDIDATE"),
      outcomes = Vector("CONFLICT"),
      nameMentions = 1,
      totalMentions = 1,
      minConfidence = 0.4,
      maxConfidence = 0.4
    ),
    "unresolved" -> candidate(
      1,
      identityStatus = "UNRESOLVED_CANDIDATE",
      statuses = Vector("UNRESOLVED_CANDIDATE"),
      outcomes = Vector("UNRESOLVED"),
      nameMentions = 1,
      totalMentions = 1
    ),
    // D-03 item 3 (Q-R1): a lone REJECTED_ONLY or NO_CANDIDATE researcher is no longer in this list;
    // it resolves with low confidence (DecidedRulesSpec). A mixed one stays uncertain:
    "single-mention status with a conflicting mention status" -> candidate(
      1,
      identityStatus = "NO_CANDIDATE",
      statuses = Vector("CONFLICT_CANDIDATE"),
      outcomes = Vector("UNRESOLVED"),
      nameMentions = 1,
      totalMentions = 1
    ),
    "rejected identity with an accepted match outcome" -> candidate(
      1,
      identityStatus = "REJECTED_ONLY",
      statuses = Vector("REJECTED_ONLY"),
      outcomes = Vector("ACCEPTED"),
      nameMentions = 1,
      totalMentions = 1
    ),
    "internal disagreement" -> candidate(1, identityStatus = "LINKED_WITH_INTERNAL_DISAGREEMENT"),
    "linked identity, one rejected mention" -> candidate(
      1,
      statuses = Vector("LINKED", "REJECTED_ONLY"),
      outcomes = Vector("ACCEPTED", "REJECTED")
    ),
    "linked status, unresolved outcome" -> candidate(1, outcomes = Vector("UNRESOLVED")),
    "linked identity, empty resolution" -> candidate(
      1,
      statuses = Vector.empty,
      outcomes = Vector.empty
    )
  )

  test("one candidate that is not accepted-linked is IdentityUncertain, never Resolved") {
    uncertain.foreach { (label, c) =>
      one(graph(c), Pell, None) match
        case u: NameOutcome.IdentityUncertain =>
          assert(u.candidate.researcherId == rid(1) && u.statuses.nonEmpty, label)
        case other => fail(s"$label: unexpected $other")
    }
  }

  test("an uncertain candidate still yields identity evidence that carries the statuses") {
    val g = graph(uncertain.head._2)
    val p = plan(
      Vector(Pell),
      Vector(opTarget(Op.DirectCoauthors, Vector(Pell))),
      Vector(Op.DirectCoauthors)
    )
    val r = resolver(g).resolve(p, run)
    val e = r.evidence.head.attributes
    assert(e("resolutionOutcome") == "IDENTITY_UNCERTAIN" && e(
      "resolutionStatuses"
    ) == "CONFLICT_CANDIDATE")
    assert(e("matchOutcomes") == "CONFLICT" && e("minConfidence") == "0.4")
  }

  // ---------------------------------------------------------------- canonical IDs

  test("a canonical researcher ID is looked up exactly, without a name lookup") {
    val g = new FakeGraph
    g.researchers = Map(rid(5) -> view(5))
    one(g, rid(5)) match
      case r: NameOutcome.Resolved => assert(r.researcherId == rid(5))
      case other => fail(s"unexpected $other")
    assert(g.nameQueries.isEmpty && g.researcherQueries.map(_.researcherId) == Vector(rid(5)))
    assert(g.researcherQueries.head.window.isEmpty)
  }

  test("an unknown canonical ID is NotFound and a non-linked one is IdentityUncertain") {
    val g = new FakeGraph
    g.researchers = Map(rid(6) -> view(6, status = "CONFLICT_CANDIDATE"))
    assert(one(g, rid(7)).isInstanceOf[NameOutcome.NotFound])
    assert(one(g, rid(6)).isInstanceOf[NameOutcome.IdentityUncertain])
  }

  test("text that only looks like an ID goes through the name path") {
    val g = new FakeGraph
    one(g, "scr:v1:" + "a" * 32)
    one(g, "scr:v2:xyz")
    assert(g.researcherQueries.isEmpty && g.nameQueries.size == 2)
  }

  // ---------------------------------------------------------------- unicode and normalization

  test("NFD and precomposed spellings of one name find the same researcher") {
    val key = NameNormalization.lookupKey("Jos" + cp(0xe9) + " Alvarez")
    assert(key == "jose alvarez")
    val g = new FakeGraph
    g.candidatesByKey = Map(key -> Vector(candidate(8, "Jos" + cp(0xe9) + " Alvarez")))
    val nfc = one(g, "Jos" + cp(0xe9) + " Alvarez")
    val nfd = one(g, "Jose" + cp(0x301) + " Alvarez")
    val upper = one(g, "JOS" + cp(0xc9) + " ALVAREZ")
    Seq(nfc, nfd, upper).foreach {
      case r: NameOutcome.Resolved => assert(r.researcherId == rid(8))
      case other => fail(s"unexpected $other")
    }
    assert(g.nameQueries.map(_.normalizedName).distinct == Vector("jose alvarez"))
  }

  test("every golden-corpus name is looked up under the key the hadoop normalizer stored") {
    var checked = 0
    NameNormalizationGolden.cases.foreach { row =>
      val g = new FakeGraph
      g.candidatesByKey = Map(row.other -> Vector(candidate(9, row.raw)))
      val o = one(g, row.raw)
      if row.other.isEmpty || row.other.length > 200 then
        assert(o.isInstanceOf[NameOutcome.Unusable], row.raw)
        assert(g.nameQueries.isEmpty)
      else
        checked += 1
        assert(g.nameQueries.map(_.normalizedName) == Vector(row.other), row.raw)
        assert(o.isInstanceOf[NameOutcome.Resolved], row.raw)
    }
    assert(checked > 30)
  }

  test("a name with no letters or digits, or an over-long one, is Unusable and costs no read") {
    val g = new FakeGraph
    assert(one(g, "---").isInstanceOf[NameOutcome.Unusable])
    assert(one(g, "   ").isInstanceOf[NameOutcome.Unusable])
    assert(one(g, "a" * 201).isInstanceOf[NameOutcome.Unusable])
    assert(g.totalCalls == 0)
  }

  // ---------------------------------------------------------------- storage errors

  test("storage errors become typed outcomes, not exceptions") {
    val g = graph(candidate(1))
    g.nameErrors = Map(PellKey -> StorageError.Transient("throttled"))
    one(g, Pell) match
      case NameOutcome.LookupFailed(_, _, ResolverError.Unavailable(m)) => assert(m == "throttled")
      case other => fail(s"unexpected $other")
    g.nameErrors = Map(PellKey -> StorageError.Invalid("graph query result", Vector("bad row")))
    assert(one(
      g,
      Pell
    ).asInstanceOf[NameOutcome.LookupFailed].error.isInstanceOf[ResolverError.Invalid])
    g.nameErrors =
      Map(PellKey -> StorageError.WindowNotServed("2015-2019", "run:v1:x", Vector.empty))
    assert(one(
      g,
      Pell
    ).asInstanceOf[NameOutcome.LookupFailed].error.isInstanceOf[ResolverError.WindowNotServed])
    g.nameErrors = Map.empty
    g.throwOnName = true
    assert(one(
      g,
      Pell
    ).asInstanceOf[NameOutcome.LookupFailed].error.isInstanceOf[ResolverError.Invalid])
  }

  test("a failed lookup blocks its operation and produces no identity evidence") {
    val g = graph(candidate(1))
    g.nameErrors = Map(PellKey -> StorageError.Transient("down"))
    val p = plan(
      Vector(Pell),
      Vector(opTarget(Op.DirectCoauthors, Vector(Pell))),
      Vector(Op.DirectCoauthors)
    )
    val r = resolver(g).resolve(p, run)
    assert(r.evidence.isEmpty)
    assert(r.readiness.head.isInstanceOf[OperationReadiness.NeedsClarification])
  }

  // ---------------------------------------------------------------- readiness per operation

  private val Alda = "Alda Quorvane"
  private val AldaKey = "alda quorvane"

  private def twoNames(a: Vector[NameCandidate], b: Vector[NameCandidate]): FakeGraph =
    val g = new FakeGraph
    g.candidatesByKey = Map(AldaKey -> a, PellKey -> b)
    g

  test("an operation is ready only when every name it needs is resolved, in target order") {
    val g = twoNames(Vector(candidate(1, Alda)), Vector(candidate(2, Pell)))
    val p = plan(
      Vector(Alda, Pell),
      Vector(opTarget(Op.ShortestPath, Vector(Pell, Alda))),
      Vector(Op.ShortestPath)
    )
    val r = resolver(g).resolve(p, run)
    assert(r.readiness == Vector(OperationReadiness.Ready(Op.ShortestPath, Vector(rid(2), rid(1)))))
  }

  test("one ambiguous name makes the operation abstain with that name's candidates") {
    val g = twoNames(Vector(candidate(1, Alda)), common)
    val p = plan(
      Vector(Alda, Pell),
      Vector(opTarget(Op.ShortestPath, Vector(Alda, Pell))),
      Vector(Op.ShortestPath)
    )
    val r = resolver(g).resolve(p, run)
    r.readiness.head match
      case OperationReadiness.NeedsClarification(Op.ShortestPath, blocked) =>
        assert(blocked.size == 1 && blocked.head.isInstanceOf[NameOutcome.Ambiguous])
        assert(blocked.head.typedName == Pell)
      case other => fail(s"unexpected $other")
    assert(r.ready.isEmpty && r.abstaining.size == 1)
  }

  test("two names that resolve to one researcher cannot be a path or a comparison") {
    val g = twoNames(Vector(candidate(1, Alda)), Vector(candidate(1, Pell)))
    val p = plan(
      Vector(Alda, Pell),
      Vector(
        opTarget(Op.ShortestPath, Vector(Alda, Pell)),
        opTarget(Op.CommunityComparison, Vector(Alda, Pell)),
        opTarget(Op.DirectCoauthors, Vector(Alda, Pell))
      ),
      Vector(Op.ShortestPath, Op.CommunityComparison, Op.DirectCoauthors)
    )
    val r = resolver(g).resolve(p, run)
    assert(r.readiness(0) == OperationReadiness.SameResearcher(Op.ShortestPath, rid(1)))
    assert(r.readiness(1) == OperationReadiness.SameResearcher(Op.CommunityComparison, rid(1)))
    assert(r.readiness(2).isInstanceOf[OperationReadiness.Ready])
  }

  test("operations without names are ready; INSTITUTION_FILTER is not supported") {
    val g = new FakeGraph
    val p = plan(
      Vector.empty,
      Vector.empty,
      Vector(Op.ResearcherRanking, Op.InstitutionFilter, Op.TopicFilter)
    )
    val r = resolver(g).resolve(p, run)
    assert(r.readiness(0) == OperationReadiness.Ready(Op.ResearcherRanking, Vector.empty))
    assert(r.readiness(1).isInstanceOf[OperationReadiness.NotSupported])
    assert(r.readiness(2) == OperationReadiness.Ready(Op.TopicFilter, Vector.empty))
    assert(g.totalCalls == 0)
  }

  test("abstaining operations do not stop the others") {
    val g = twoNames(Vector(candidate(1, Alda)), common)
    val p = plan(
      Vector(Alda, Pell),
      Vector(
        opTarget(Op.DirectCoauthors, Vector(Alda)),
        opTarget(Op.ComponentLookup, Vector(Pell))
      ),
      Vector(Op.DirectCoauthors, Op.ComponentLookup)
    )
    val r = resolver(g).resolve(p, run)
    assert(r.ready.map(_.operation) == Vector(Op.DirectCoauthors))
    assert(r.abstaining.map(_.operation) == Vector(Op.ComponentLookup))
  }

  // ---------------------------------------------------------------- evidence and audit

  test("identity evidence is deterministic, validated, and carries lookup key and normalization") {
    val g = graph(candidate(1, authors = ids("dblp:Pell Ruskin 0001")))
    val p = plan(
      Vector(Pell),
      Vector(opTarget(Op.DirectCoauthors, Vector(Pell))),
      Vector(Op.DirectCoauthors)
    )
    val first = resolver(g).resolve(p, run)
    val second = resolver(g).resolve(p, run)
    assert(first.evidence == second.evidence && first.evidence.size == 1)
    val e = first.evidence.head
    import Validators.given
    assert(Validation.validate(e).isRight, Validation.validate(e).left.map(_.mkString("; ")))
    assert(e.evidenceType == EvidenceType.IdentityMatch && !e.evidenceType.isSemantic)
    assert(e.subjectIds == Vector(rid(1)))
    assert(e.provenance.runId == run.runId && e.provenance.snapshot == run.snapshot)
    assert(e.provenance.policyVersion == Some("identity-test-v1"))
    assert(e.attributes("lookupKey") == PellKey)
    assert(e.attributes("normalizationVersion") == NameNormalization.normalizationVersion)
    assert(
      e.attributes("resolutionOutcome") == "RESOLVED" && e.attributes("graphRunId") == run.runId
    )
    val facts = ujson.read(e.text.get)
    assert(facts("typedName").str == Pell && facts("lookupKey").str == PellKey)
    assert(facts("normalizationVersion").str == "name-normalize-v1")
    assert(facts("candidate")("sourceAuthorIds")("values").arr.map(_.str).toVector == Vector(
      "dblp:Pell Ruskin 0001"
    ))
  }

  test("an ambiguous name yields one evidence item per candidate, with distinct IDs") {
    val g = graph(common*)
    val p = plan(
      Vector(Pell),
      Vector(opTarget(Op.DirectCoauthors, Vector(Pell))),
      Vector(Op.DirectCoauthors)
    )
    val r = resolver(g).resolve(p, run)
    assert(r.evidence.size == 3 && r.evidence.map(_.evidenceId).distinct.size == 3)
    assert(r.evidence.map(_.subjectIds.head) == Vector(rid(1), rid(2), rid(3)))
    assert(r.evidence.forall(_.attributes("resolutionOutcome") == "AMBIGUOUS"))
    assert(r.evidence.forall(_.attributes("candidateCount") == "3"))
  }

  test("the same facts read in another run give another evidence ID") {
    val g = graph(candidate(1))
    val p = plan(
      Vector(Pell),
      Vector(opTarget(Op.DirectCoauthors, Vector(Pell))),
      Vector(Op.DirectCoauthors)
    )
    val other = scholarchain.rag.pipeline.RunContext("run:v1:" + "b" * 32, run.snapshot)
    assert(resolver(g).resolve(p, run).evidence.head.evidenceId != resolver(g).resolve(
      p,
      other
    ).evidence.head.evidenceId)
  }

  test("the resolve stage audit has no model fields and counts the graph calls") {
    val g = twoNames(Vector(candidate(1, Alda)), common)
    val p = plan(
      Vector(Alda, Pell),
      Vector(
        opTarget(Op.DirectCoauthors, Vector(Alda)),
        opTarget(Op.ComponentLookup, Vector(Pell))
      ),
      Vector(Op.DirectCoauthors, Op.ComponentLookup),
      Vector(w1)
    )
    val r = resolver(g).resolve(p, run)
    val a = r.audit
    assert(a.stage == QueryStage.Resolve && a.retryCount == 0)
    assert(a.modelId.isEmpty && a.promptVersion.isEmpty && a.inputTokens.isEmpty)
    // Alda: 1 lookup; Pell: 1 lookup + 3 coauthor reads
    assert(r.graphCalls == 5 && g.totalCalls == 5)
    assert(g.nameQueries.size == 2 && g.coauthorQueries.size == 3)
  }

  test(
    "a name listed twice in different spellings is read once per spelling, never cached across names"
  ) {
    val g = graph(candidate(1))
    val p = plan(
      Vector("Pell Ruskin", "pell ruskin"),
      Vector(opTarget(Op.ShortestPath, Vector("Pell Ruskin", "pell ruskin"))),
      Vector(Op.ShortestPath)
    )
    val r = resolver(g).resolve(p, run)
    assert(r.outcomes.size == 2 && r.outcomes.forall(_.isInstanceOf[NameOutcome.Resolved]))
    assert(r.readiness.head == OperationReadiness.SameResearcher(Op.ShortestPath, rid(1)))
    assert(r.evidence.size == 2)
  }
end ResearcherResolverSpec
