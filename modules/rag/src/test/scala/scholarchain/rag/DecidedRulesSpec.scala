package scholarchain.rag

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{
  CollaborationMetric as CM,
  EvidenceItem,
  EvidenceType,
  QueryOperation as Op,
  VerificationStatus as VS,
  YearWindow
}
import scholarchain.rag.answer.AnswerFx.*
import scholarchain.rag.answer.{
  Abstentions,
  AnswerAssembler,
  BundleFacts,
  ClaimType,
  IdentityStance
}
import scholarchain.rag.evidence.EvidenceFx.{Alda, Sered, Third, W1}
import scholarchain.rag.evidence.{EvidenceChecks, EvidenceFx, OperationStatus}
import scholarchain.rag.graph.{
  GraphEvidence,
  GraphFake,
  PerWindowResult,
  RankingOutcome,
  RankingResult,
  ResearcherMetricsResult,
  ShortestPathResult,
  WindowExpansion
}
import scholarchain.rag.pipeline.PromptReading.*
import scholarchain.rag.pipeline.{PipelineResult, RunContext, Rig, RuntimeLimits}
import scholarchain.rag.plan.PlannerTestSupport
import scholarchain.rag.plan.PlannerTestSupport.{reply as planReply, target as planTarget}
import scholarchain.rag.resolve.{
  AmbiguityReason,
  FakeGraph,
  IdentityConfidence,
  NameOutcome,
  ResearcherResolverAgent
}
import scholarchain.rag.verify.{ClaimVerifier, MetricGuard}
import scholarchain.storage.neptune.read.NameCandidate

/** The human decisions of D-03 as feature tests: Q-R1 (a lone single-mention identity resolves with
  * low confidence and the answer says so), Q-R2 (the "no publications in the window" item is exempt
  * from the metric-version rule, and supports only P = 0 in its window), Q-W1 (no window means the
  * served windows, capped, and the answer says which). Each rule lives in one function:
  *
  *   - Q-R1: `ResearcherResolverAgent.confidenceOf`;
  *   - Q-R2: `EvidenceChecks.metricVersionRule`;
  *   - Q-W1: `DeterministicRetrieval.execute` (`WindowExpansion`).
  */
class DecidedRulesSpec extends AnyFunSuite:

  private val lim: RuntimeLimits = PlannerTestSupport.limits()
  private val Name = "Alda Quorvane"
  private val Key = "alda quorvane"

  private def noCandidate(n: Int = 1): NameCandidate = FakeGraph.candidate(
    n,
    Name,
    identityStatus = "NO_CANDIDATE",
    statuses = Vector("NO_CANDIDATE"),
    outcomes = Vector("UNRESOLVED"),
    nameMentions = 1,
    totalMentions = 1
  )

  private def rejectedOnly(n: Int = 1): NameCandidate = FakeGraph.candidate(
    n,
    Name,
    identityStatus = "REJECTED_ONLY",
    statuses = Vector("REJECTED_ONLY"),
    outcomes = Vector("UNRESOLVED"),
    nameMentions = 1,
    totalMentions = 1
  )

  private def graphOf(cs: NameCandidate*): FakeGraph =
    val g = new FakeGraph
    g.candidatesByKey = Map(Key -> cs.toVector)
    g

  private def resolve(g: FakeGraph, l: RuntimeLimits = lim): NameOutcome =
    new ResearcherResolverAgent(g, l).resolveName(Name, None)

  /** The usual name graph with Alda as a lone NO_CANDIDATE author. */
  private def lowNames(): FakeGraph =
    val f = EvidenceFx.names
    f.candidatesByKey = f.candidatesByKey.updated(Key, Vector(noCandidate()))
    f

  private def lowScn(): Scn =
    new Scn(
      Vector(Op.CommunityComparison),
      Vector(target(Op.CommunityComparison, Both)),
      nameGraph = lowNames()
    )

  private def codes(v: scholarchain.rag.verify.ClaimVerdict): Set[String] = v.codes.toSet

  // ================================================================== Q-R1

  test("Q-R1 decided: a lone NO_CANDIDATE candidate resolves, flagged LOW with its reason") {
    val c = noCandidate()
    assert(!ResearcherResolverAgent.isAcceptedLinked(c))
    assert(ResearcherResolverAgent.isLowConfidenceSingleMention(c))
    resolve(graphOf(c)) match
      case r: NameOutcome.Resolved =>
        assert(r.researcherId == FakeGraph.rid(1))
        assert(r.confidence == IdentityConfidence.Low("NO_CANDIDATE"))
        assert(r.confidence.level == "LOW" && r.confidence.basis.contains("NO_CANDIDATE"))
        assert(r.confidence.basis.contains("single uncorroborated mention"))
      case other => fail(other.toString)
  }

  test("Q-R1 decided: a lone REJECTED_ONLY candidate resolves, flagged LOW with its reason") {
    val c = rejectedOnly()
    assert(!ResearcherResolverAgent.isAcceptedLinked(c))
    assert(ResearcherResolverAgent.isLowConfidenceSingleMention(c))
    resolve(graphOf(c)) match
      case r: NameOutcome.Resolved =>
        assert(r.confidence == IdentityConfidence.Low("REJECTED_ONLY"))
        assert(r.confidence.basis.contains("REJECTED_ONLY"))
      case other => fail(other.toString)
  }

  test("Q-R1 decided: the accepted-linked candidate stays Resolved, with confidence HIGH") {
    val linked = FakeGraph.candidate(1, Name)
    assert(ResearcherResolverAgent.isAcceptedLinked(linked))
    assert(!ResearcherResolverAgent.isLowConfidenceSingleMention(linked))
    resolve(graphOf(linked)) match
      case r: NameOutcome.Resolved =>
        assert(r.confidence == IdentityConfidence.High && r.confidence.level == "HIGH")
      case other => fail(other.toString)
  }

  // ---- repair R-C D1: the real Spark contract (Identity.scala:168-176, 412-414)

  test("Q-R1 spark contract: REJECTED_ONLY with matchOutcome UNRESOLVED resolves Low") {
    // Rex Rook as Spark writes him: identityStatus REJECTED_ONLY, mention status REJECTED_ONLY,
    // matchOutcome UNRESOLVED (never REJECTED).
    val rex = FakeGraph.candidate(
      3,
      "Rex Rook",
      identityStatus = "REJECTED_ONLY",
      statuses = Vector("REJECTED_ONLY"),
      outcomes = Vector("UNRESOLVED"),
      nameMentions = 1,
      totalMentions = 1
    )
    assert(ResearcherResolverAgent.isLowConfidenceSingleMention(rex))
    val g = new FakeGraph
    g.candidatesByKey = Map("rex rook" -> Vector(rex))
    new ResearcherResolverAgent(g, lim).resolveName("Rex Rook", None) match
      case r: NameOutcome.Resolved =>
        assert(r.confidence == IdentityConfidence.Low("REJECTED_ONLY"))
      case other => fail(other.toString)
  }

  test("Q-R1 spark contract: only Spark's exact combinations are low-confidence") {
    def cand(status: String, ss: Vector[String], os: Vector[String], mentions: Long = 1) =
      FakeGraph.candidate(
        1,
        Name,
        identityStatus = status,
        statuses = ss,
        outcomes = os,
        nameMentions = 1,
        totalMentions = mentions
      )
    def low(c: NameCandidate) = ResearcherResolverAgent.isLowConfidenceSingleMention(c)
    // accepted: exactly (S, S, UNRESOLVED) with one mention, S in {NO_CANDIDATE, REJECTED_ONLY}
    Vector("NO_CANDIDATE", "REJECTED_ONLY").foreach(st =>
      assert(low(cand(st, Vector(st), Vector("UNRESOLVED"))), st)
    )
    // refused: the old REJECTED outcome, ACCEPTED/CONFLICT outcomes, mixed outcomes, mixed or
    // other statuses, no mention facts, and a researcher of several mentions
    Vector("NO_CANDIDATE", "REJECTED_ONLY").foreach { st =>
      assert(!low(cand(st, Vector(st), Vector("REJECTED"))), st)
      assert(!low(cand(st, Vector(st), Vector("ACCEPTED"))), st)
      assert(!low(cand(st, Vector(st), Vector("CONFLICT"))), st)
      assert(!low(cand(st, Vector(st), Vector("UNRESOLVED", "REJECTED"))), st)
      assert(!low(cand(st, Vector(st, "LINKED"), Vector("UNRESOLVED"))), st)
      assert(!low(cand(st, Vector("CONFLICT_CANDIDATE"), Vector("UNRESOLVED"))), st)
      assert(!low(cand(st, Vector.empty, Vector("UNRESOLVED"))), st)
      assert(!low(cand(st, Vector(st), Vector.empty)), st)
      assert(!low(cand(st, Vector(st), Vector("UNRESOLVED"), mentions = 2)), st)
    }
    Vector(
      "UNRESOLVED_CANDIDATE",
      "CONFLICT_CANDIDATE",
      "LINKED",
      "LINKED_WITH_INTERNAL_DISAGREEMENT"
    )
      .foreach(st => assert(!low(cand(st, Vector(st), Vector("UNRESOLVED"))), st))
  }

  test("Q-R1 spark contract: the exact-ID path applies the same predicate (status, one mention)") {
    val g = new FakeGraph
    g.researchers = Map(
      FakeGraph.rid(5) -> FakeGraph.view(5, status = "REJECTED_ONLY").copy(mentionCount = 1L),
      FakeGraph.rid(6) -> FakeGraph.view(6, status = "REJECTED_ONLY").copy(mentionCount = 4L),
      FakeGraph.rid(7) -> FakeGraph.view(7, status = "NO_CANDIDATE").copy(mentionCount = 0L)
    )
    val agent = new ResearcherResolverAgent(g, lim)
    def out(n: Int) = agent.resolveName(FakeGraph.rid(n), None)
    out(5) match
      case r: NameOutcome.Resolved =>
        assert(r.confidence == IdentityConfidence.Low("REJECTED_ONLY"))
      case other => fail(other.toString)
    assert(out(6).isInstanceOf[NameOutcome.IdentityUncertain])
    assert(out(7).isInstanceOf[NameOutcome.IdentityUncertain])
  }

  test("Q-R1 decided: an exact researcher-ID lookup follows the same three-way rule") {
    val g = new FakeGraph
    g.researchers = Map(
      FakeGraph.rid(5) -> FakeGraph.view(5, status = "NO_CANDIDATE").copy(mentionCount = 1L),
      FakeGraph.rid(6) -> FakeGraph.view(6, status = "REJECTED_ONLY").copy(mentionCount = 1L),
      FakeGraph.rid(7) -> FakeGraph.view(7, status = "LINKED"),
      FakeGraph.rid(8) -> FakeGraph.view(8, status = "CONFLICT_CANDIDATE"),
      FakeGraph.rid(9) -> FakeGraph.view(9, status = "UNRESOLVED_CANDIDATE"),
      FakeGraph.rid(10) -> FakeGraph.view(10, status = "LINKED_WITH_INTERNAL_DISAGREEMENT")
    )
    val agent = new ResearcherResolverAgent(g, lim)
    def conf(n: Int) = agent.resolveName(FakeGraph.rid(n), None) match
      case r: NameOutcome.Resolved => Some(r.confidence.level)
      case _ => None
    assert(conf(5).contains("LOW") && conf(6).contains("LOW") && conf(7).contains("HIGH"))
    assert(conf(8).isEmpty && conf(9).isEmpty && conf(10).isEmpty)
  }

  test(
    "Q-R1 decided: conflict, unresolved, internal disagreement and mixed statuses stay uncertain"
  ) {
    val uncertain: Vector[(String, NameCandidate)] = Vector(
      "conflict" -> FakeGraph.candidate(
        1,
        Name,
        identityStatus = "CONFLICT_CANDIDATE",
        statuses = Vector("CONFLICT_CANDIDATE"),
        outcomes = Vector("CONFLICT"),
        nameMentions = 1,
        totalMentions = 1
      ),
      "unresolved" -> FakeGraph.candidate(
        1,
        Name,
        identityStatus = "UNRESOLVED_CANDIDATE",
        statuses = Vector("UNRESOLVED_CANDIDATE"),
        outcomes = Vector("UNRESOLVED"),
        nameMentions = 1,
        totalMentions = 1
      ),
      "internal disagreement" -> FakeGraph.candidate(
        1,
        Name,
        identityStatus = "LINKED_WITH_INTERNAL_DISAGREEMENT"
      ),
      "linked with a rejected mention" -> FakeGraph.candidate(
        1,
        Name,
        statuses = Vector("LINKED", "REJECTED_ONLY"),
        outcomes = Vector("ACCEPTED", "REJECTED")
      ),
      "no-candidate identity, conflict mention" -> FakeGraph.candidate(
        1,
        Name,
        identityStatus = "NO_CANDIDATE",
        statuses = Vector("NO_CANDIDATE", "CONFLICT_CANDIDATE"),
        outcomes = Vector("UNRESOLVED")
      ),
      "rejected identity, accepted outcome" -> FakeGraph.candidate(
        1,
        Name,
        identityStatus = "REJECTED_ONLY",
        statuses = Vector("REJECTED_ONLY"),
        outcomes = Vector("ACCEPTED")
      ),
      "no-candidate identity, no mention status" -> FakeGraph.candidate(
        1,
        Name,
        identityStatus = "NO_CANDIDATE",
        statuses = Vector.empty,
        outcomes = Vector.empty
      )
    )
    uncertain.foreach { (label, c) =>
      resolve(graphOf(c)) match
        case u: NameOutcome.IdentityUncertain => assert(u.statuses.nonEmpty, label)
        case other => fail(s"$label: $other")
    }
  }

  test("Q-R1 decided: ambiguity is unchanged: two low-confidence candidates, or a cut list") {
    resolve(graphOf(noCandidate(1), noCandidate(2))) match
      case a: NameOutcome.Ambiguous =>
        assert(a.reason == AmbiguityReason.MultipleCandidates && a.candidates.size == 2)
        assert(a.candidates.forall(_.identityConfidence.isEmpty), "nothing is resolved or chosen")
      case other => fail(other.toString)
    val one = PlannerTestSupport.limits(Map("SCHOLARCHAIN_RUNTIME_RESOLVER_MAX_CANDIDATES" -> "1"))
    resolve(graphOf(noCandidate(1), noCandidate(2)), one) match
      case a: NameOutcome.Ambiguous => assert(a.reason == AmbiguityReason.ListTruncated)
      case other => fail(other.toString)
    resolve(graphOf(noCandidate(1), FakeGraph.candidate(2, Name))) match
      case _: NameOutcome.Ambiguous => ()
      case other => fail(s"a low-confidence candidate next to a linked one: $other")
  }

  test("Q-R1 decided: IDENTITY_MATCH evidence records the confidence level and its basis") {
    val p = FakeGraph.plan(
      Vector(Name),
      Vector(FakeGraph.opTarget(Op.DirectCoauthors, Vector(Name))),
      Vector(Op.DirectCoauthors)
    )
    def evidenceOf(c: NameCandidate): EvidenceItem =
      new ResearcherResolverAgent(graphOf(c), lim).resolve(p, PlannerTestSupport.Run).evidence.head
    val low = evidenceOf(noCandidate())
    assert(low.attributes("resolutionOutcome") == "RESOLVED")
    assert(low.attributes("identityConfidence") == "LOW")
    assert(low.attributes("identityConfidenceBasis").contains("NO_CANDIDATE"))
    val text = ujson.read(low.text.get)
    assert(text("candidate")("identityConfidence").str == "LOW")
    assert(text("candidate")("identityConfidenceBasis").str.contains("single uncorroborated"))
    val high = evidenceOf(FakeGraph.candidate(1, Name))
    assert(high.attributes("identityConfidence") == "HIGH")
    assert(high.attributes("identityConfidenceBasis").contains("LINKED"))
    assert(EvidenceChecks.problems(low, expectSemantic = false).isEmpty)
    assert(EvidenceChecks.problems(high, expectSemantic = false).isEmpty)
    assert(low.evidenceId != high.evidenceId)
    // an uncertain or ambiguous identity records no confidence: nothing was accepted
    val conflict = FakeGraph.candidate(
      1,
      Name,
      identityStatus = "CONFLICT_CANDIDATE",
      statuses = Vector("CONFLICT_CANDIDATE"),
      outcomes = Vector("CONFLICT")
    )
    assert(!evidenceOf(conflict).attributes.contains("identityConfidence"))
  }

  test("Q-R1 decided: the answer states a low identity confidence in a code-composed sentence") {
    val s = lowScn()
    val stated = Abstentions.identityConfidenceStatements(s.build)
    assert(stated.size == 1)
    val st = stated.head
    assert(st.code == Abstentions.IdentityLowConfidence && !st.abstains)
    assert(
      st.text == s"Identity of $Alda rests on a single uncorroborated mention (low confidence)."
    )
    val identity = s.bundle.graphEvidence.find(e =>
      e.evidenceType == EvidenceType.IdentityMatch && e.subjectIds.contains(Alda)
    ).get
    assert(st.evidenceIds == Vector(identity.evidenceId))
    // it is part of every statement list, and it reaches the summary as a VERIFIED system claim
    val all = Abstentions.statements(s.build)
    assert(all.contains(st))
    val a = AnswerAssembler.assemble(
      TestSupport.queryId("A"),
      s.bundle.bundleId,
      Snap,
      RunId,
      "answer-synthesis-v3",
      "v1",
      None,
      all,
      new BundleFacts(s.bundle)
    )
    assert(a.response.summary.contains(st.text))
    assert(a.response.claims.exists(c =>
      c.text == st.text && c.verificationStatus == VS.Verified && c.evidenceIds == st.evidenceIds
    ))
  }

  test("Q-R1 decided: no confidence sentence for a high-confidence identity") {
    val s = community()
    assert(Abstentions.identityConfidenceStatements(s.build).isEmpty)
    assert(!Abstentions.statements(s.build).exists(_.code == Abstentions.IdentityLowConfidence))
  }

  test("Q-R1 decided: a low-confidence identity never turns an abstention into an answer") {
    // Sered is ambiguous: the community comparison abstains, Alda is not stated
    val names = lowNames()
    names.candidatesByKey = names.candidatesByKey.updated(
      "sered vask",
      Vector(FakeGraph.candidate(2, "Sered Vask"), FakeGraph.candidate(4, "Sered Vask"))
    )
    val s = new Scn(
      Vector(Op.CommunityComparison),
      Vector(target(Op.CommunityComparison, Both)),
      nameGraph = names
    )
    assert(!s.build.operations.head.answerable)
    assert(Abstentions.identityConfidenceStatements(s.build).isEmpty)
  }

  test(
    "Q-R1 decided: a CERTAIN stance for a low-confidence identity is refused (typed, not worded)"
  ) {
    val s = lowScn()
    val idItem = s.bundle.graphEvidence.find(e =>
      e.evidenceType == EvidenceType.IdentityMatch && e.subjectIds.contains(Alda)
    ).get
    def id(stance: IdentityStance) = claim(
      ClaimType.Identity,
      Vector(idItem.evidenceId),
      researchers = Vector(Alda),
      stance = Some(stance)
    )
    val v = new ClaimVerifier(s.bundle)
    val sure = v.verifyOne(0, id(IdentityStance.Certain))
    assert(sure.status == VS.Unsupported && codes(sure).contains("IDENTITY_CERTAINTY_OVERCLAIM"))
    // the honest stance is weakened and labelled, never plain
    val hedged = v.verifyOne(0, id(IdentityStance.LowConfidence))
    assert(hedged.status == VS.PartiallySupported && hedged.stands)
    assert(codes(hedged) == Set("IDENTITY_LOW_CONFIDENCE"))
    // the same stance about a high-confidence identity is not this rule's concern
    val high = community()
    val hid = high.bundle.graphEvidence.find(e =>
      e.evidenceType == EvidenceType.IdentityMatch && e.subjectIds.contains(Alda)
    ).get
    val ok = new ClaimVerifier(high.bundle).verifyOne(
      0,
      claim(
        ClaimType.Identity,
        Vector(hid.evidenceId),
        researchers = Vector(Alda),
        stance = Some(IdentityStance.Certain)
      )
    )
    assert(ok.status == VS.Verified && codes(ok).isEmpty, ok.findings.toString)
  }

  test(
    "Q-R1 decided: a metric claim about a low-confidence researcher stands; the answer states the confidence"
  ) {
    val s = lowScn()
    val collab = metricOf(s.build, "collaboration", Alda, "2015-2019").evidenceId
    val c = claim(
      ClaimType.Metric,
      Vector(collab),
      Some(CM.DistinctCoauthorCount),
      Some("3"),
      Some(W1),
      Vector(Alda)
    )
    val r = new ClaimVerifier(s.bundle).verifyOne(0, c)
    assert(r.status == VS.Verified, r.findings.toString)
  }

  test("Q-R1 decided (end to end): a low-confidence identity resolves, is answered and is stated") {
    val rig = new Rig(
      "Compare the communities of Alda Quorvane and Sered Vask.",
      planReply(
        Seq("COMMUNITY_COMPARISON"),
        Seq(planTarget("COMMUNITY_COMPARISON", Seq("Alda Quorvane", "Sered Vask"))),
        Seq("Alda Quorvane", "Sered Vask")
      ),
      req =>
        val l = graphLines(req.prompt)
        jreply(
          jclaim(
            "METRIC",
            Vector(metricId(l, "collaboration", Alda, 2015)),
            Some("DISTINCT_COAUTHOR_COUNT"),
            Some("3"),
            Some((2015, 2019)),
            Vector(Alda)
          ),
          jclaim(
            "METRIC",
            Vector(metricId(l, "collaboration", Sered, 2015)),
            Some("DISTINCT_COAUTHOR_COUNT"),
            Some("9"),
            Some((2015, 2019)),
            Vector(Sered)
          )
        )
      ,
      names = lowNames()
    )
    rig.pipeline.run(rig.request()) match
      case a: PipelineResult.Answered =>
        assert(a.answer.summary.contains(
          s"Identity of $Alda rests on a single uncorroborated mention (low confidence)."
        ))
        assert(a.answer.summary.contains("distinct coauthor count (C, collaboration breadth) is 3"))
        assert(a.answer.claims.exists(_.text.contains("is 3")))
      case other => fail(other.toString)
  }

  test(
    "Q-R1 decided (end to end): a CERTAIN identity claim about a low-confidence one is withheld"
  ) {
    val rig = new Rig(
      "Compare the communities of Alda Quorvane and Sered Vask.",
      planReply(
        Seq("COMMUNITY_COMPARISON"),
        Seq(planTarget("COMMUNITY_COMPARISON", Seq("Alda Quorvane", "Sered Vask"))),
        Seq("Alda Quorvane", "Sered Vask")
      ),
      req =>
        val l = graphLines(req.prompt)
        val idItem = l.find(x =>
          x("evidenceType").str == "IDENTITY_MATCH" && x("subjectIds").arr.map(_.str).contains(Alda)
        ).get("evidenceId").str
        jreply(
          jclaim(
            "IDENTITY",
            Vector(idItem),
            researchers = Vector(Alda),
            stance = Some("CERTAIN")
          )
        )
      ,
      names = lowNames()
    )
    rig.pipeline.run(rig.request()) match
      case a: PipelineResult.Answered =>
        val model = a.answer.claims.filter(_.claimId.startsWith("claim-"))
        assert(model.size == 1 && model.head.verificationStatus == VS.Unsupported)
        assert(a.answer.summary.contains("low confidence"), "the confidence is still stated")
        assert(a.answer.summary.contains("(IDENTITY) is UNSUPPORTED"))
        assert(!a.answer.summary.contains("resolved to a stored researcher record"))
      case other => fail(other.toString)
  }

  // ================================================================== Q-R2

  private def zeroItem(): EvidenceItem =
    GraphEvidence.zeroPublications(RunContext(TestSupport.RunId, Snap), Alda, W1)

  test(
    "Q-R2 decided: the zero-publications item has no metricVersion and is accepted by the rule"
  ) {
    val zero = zeroItem()
    assert(zero.attributes.get("evidenceKind").contains("ZERO_PUBLICATIONS"))
    assert(!zero.attributes.contains("metricVersion"))
    assert(
      zero.attributes("graphRunId") == TestSupport.RunId && zero.attributes("window") == "2015-2019"
    )
    assert(zero.attributes("publicationCount") == "0")
    assert(EvidenceChecks.metricVersionRule(zero).isEmpty)
    assert(EvidenceChecks.problems(zero, expectSemantic = false).isEmpty)
  }

  test(
    "Q-R2 decided: the exemption is keyed on the evidence kind and needs run, window and P = 0"
  ) {
    val zero = zeroItem()
    def refused(i: EvidenceItem) = EvidenceChecks.metricVersionRule(i).nonEmpty
    assert(refused(zero.copy(attributes = zero.attributes - "graphRunId")))
    assert(refused(zero.copy(attributes =
      zero.attributes.updated("graphRunId", "run:v1:" + "f" * 32)
    )))
    assert(refused(zero.copy(attributes = zero.attributes - "window")))
    assert(refused(zero.copy(attributes = zero.attributes.updated("window", "recently"))))
    assert(refused(zero.copy(attributes = zero.attributes - "publicationCount")))
    assert(refused(zero.copy(attributes = zero.attributes.updated("publicationCount", "1"))))
    // a missing attribute never exempts: no kind, or another kind, and no version is refused
    assert(refused(zero.copy(attributes = zero.attributes - "evidenceKind")))
    assert(refused(zero.copy(attributes = zero.attributes.updated("evidenceKind", "GRAPH_METRIC"))))
    // another METRIC item without a version is refused as before
    val m = metricOf(community().build, "collaboration", Alda, "2015-2019")
    assert(EvidenceChecks.metricVersionRule(m).isEmpty)
    assert(refused(m.copy(attributes = m.attributes - "metricVersion")))
    assert(refused(m.copy(attributes = m.attributes.updated("metricVersion", "  "))))
  }

  test(
    "Q-R2 decided: an operation whose cell is a P = 0 statement is answered with that evidence"
  ) {
    // Tamar has metrics in 2015-2019 only; the served window 2020-2024 gives a P = 0 statement
    val s = new Scn(
      Vector(Op.TemporalComparison),
      Vector(target(Op.TemporalComparison, Vector("Tamar Quill"))),
      names = Vector("Tamar Quill"),
      windows = Vector(W1, W2)
    )
    assert(s.build.operations.head.status == OperationStatus.Evidenced)
    val zero = ofKind(s.build, "ZERO_PUBLICATIONS")
    assert(zero.size == 1)
    assert(
      zero.head.attributes("window") == "2020-2024" && zero.head.attributes("researcherId") == Third
    )
    assert(zero.head.attributes("graphRunId") == s.run.runId)
    assert(s.build.operations.head.graphIds.contains(zero.head.evidenceId))
    assert(s.build.bundle.graphEvidence.contains(zero.head))
  }

  test("Q-R2 decided: the P = 0 item supports only the claim that P is 0 in its window") {
    val s = new Scn(
      Vector(Op.TemporalComparison),
      Vector(target(Op.TemporalComparison, Vector("Tamar Quill"))),
      names = Vector("Tamar Quill"),
      windows = Vector(W1, W2)
    )
    val zeroId = ofKind(s.build, "ZERO_PUBLICATIONS").head.evidenceId
    def p(
        metric: CM,
        value: String,
        window: YearWindow,
        version: Option[String] = None
    ) = claim(
      ClaimType.Metric,
      Vector(zeroId),
      Some(metric),
      Some(value),
      Some(window),
      Vector(Third),
      version = version
    )
    val v = new ClaimVerifier(s.bundle)
    val ok = v.verifyOne(0, p(CM.PublicationCount, "0", W2))
    assert(ok.status == VS.Verified, ok.findings.toString)
    // another value is a conflict, another window is a conflict
    val wrongValue = v.verifyOne(0, p(CM.PublicationCount, "1", W2))
    assert(wrongValue.status == VS.Conflicting)
    val wrongWindow = v.verifyOne(0, p(CM.PublicationCount, "0", W1))
    assert(wrongWindow.status == VS.Conflicting && codes(wrongWindow).contains("WINDOW_MISMATCH"))
    // no other measure: C, T, A, M and W are not supported by it, even at the value 0
    Vector(
      CM.DistinctCoauthorCount,
      CM.TotalCoauthorOccurrences,
      CM.AverageCoauthorsPerPaper,
      CM.MaximumCoauthorsOnOnePaper,
      CM.WeightedDegree
    ).foreach { metric =>
      val r = v.verifyOne(0, p(metric, "0", W2))
      assert(r.status != VS.Verified && !r.stands, metric.wire)
    }
    // it carries no metric version, so a claim that declares one is not matched
    val withVersion = v.verifyOne(0, p(CM.PublicationCount, "0", W2, Some("metrics-test-v1")))
    assert(withVersion.status != VS.Verified)
  }

  test(
    "Q-R2 decided: the metric guard accepts the P = 0 item for P only, and a forged one for nothing"
  ) {
    val s = new Scn(
      Vector(Op.TemporalComparison),
      Vector(target(Op.TemporalComparison, Vector("Tamar Quill"))),
      names = Vector("Tamar Quill"),
      windows = Vector(W1, W2)
    )
    val zero = ofKind(s.build, "ZERO_PUBLICATIONS").head
    val b = s.bundle
    import MetricGuard.EvidenceClass.*
    assert(MetricGuard.classify(b, zero.evidenceId, CM.PublicationCount) == Deterministic)
    Vector(
      CM.DistinctCoauthorCount,
      CM.TotalCoauthorOccurrences,
      CM.AverageCoauthorsPerPaper,
      CM.MaximumCoauthorsOnOnePaper,
      CM.WeightedDegree,
      CM.Bridge,
      CM.KCore,
      CM.ConnectedComponent,
      CM.Community
    ).foreach(m => assert(MetricGuard.classify(b, zero.evidenceId, m) != Deterministic, m.wire))
    // the same item without its run attribute is not the exempt item
    val forged = zero.copy(
      evidenceId = "evi:v1:" + "9" * 32,
      attributes = zero.attributes - "graphRunId"
    )
    val fb = b.copy(graphEvidence = b.graphEvidence :+ forged)
    assert(MetricGuard.classify(fb, forged.evidenceId, CM.PublicationCount) == Unfit)
  }

  test(
    "Q-R2 repair: the guard and the builder share one P = 0 test (window must be a year range)"
  ) {
    val s = new Scn(
      Vector(Op.TemporalComparison),
      Vector(target(Op.TemporalComparison, Vector("Tamar Quill"))),
      names = Vector("Tamar Quill"),
      windows = Vector(W1, W2)
    )
    val zero = ofKind(s.build, "ZERO_PUBLICATIONS").head
    val b = s.bundle
    assert(EvidenceChecks.isZeroPublicationsItem(zero))
    Vector("recently", "2015", "2015-", "x2015-2019", " ", "2015-2019 ").foreach { w =>
      val bad = zero.copy(
        evidenceId = "evi:v1:" + "8" * 32,
        attributes = zero.attributes.updated("window", w)
      )
      assert(!EvidenceChecks.isZeroPublicationsItem(bad), w)
      assert(EvidenceChecks.metricVersionRule(bad).nonEmpty, w)
      val fb = b.copy(graphEvidence = b.graphEvidence :+ bad)
      assert(
        MetricGuard.classify(fb, bad.evidenceId, CM.PublicationCount) ==
          MetricGuard.EvidenceClass.Unfit,
        w
      )
    }
  }

  // ================================================================== Q-W1

  private val NoWindowCap = "SCHOLARCHAIN_RUNTIME_NO_WINDOW_MAX_WINDOWS"
  private val W3 = GraphFake.W3

  /** Three served windows, listed out of order; Alda has metrics in all of them. */
  private def threeWindowGraph(): GraphFake =
    val g = new GraphFake(TestSupport.RunId, Vector(GraphFake.W2, GraphFake.W3, GraphFake.W1))
    g.addResearcher(
      1,
      "Alda Quorvane",
      Vector(
        GraphFake.metrics(W1),
        GraphFake.metrics(GraphFake.W2, p = 8),
        GraphFake.metrics(W3, p = 3)
      )
    )
    g.addResearcher(2, "Sered Vask", Vector(GraphFake.metrics(W1, c = 9)))
    g.addEdge(1, 2)
    g

  private def ranking(
      env: Map[String, String] = Map.empty,
      g: GraphFake = EvidenceFx.graph(),
      windows: Vector[YearWindow] = Vector.empty
  ): Scn =
    new Scn(
      Vector(Op.ResearcherRanking),
      Vector(target(Op.ResearcherRanking, metric = Some(CM.PublicationCount), limit = Some(3))),
      names = Vector.empty,
      windows = windows,
      graph = g,
      env = env
    )

  test("Q-W1 decided: no window means all served windows, sorted, read side by side") {
    val s = ranking(g = threeWindowGraph())
    val x = s.rep.windowExpansion.get
    assert(x.windows == Vector(W3, W1, GraphFake.W2), "sorted by start year, not as served")
    assert(x.servedWindows == Vector("2010-2014", "2015-2019", "2020-2024"))
    assert(x.notCovered.isEmpty && x.budgetLimited.isEmpty && x.cap == 8)
    val per = s.rep.results.head.asInstanceOf[PerWindowResult]
    assert(per.perWindow.map(_._1) == x.windows && per.skipped.isEmpty)
    assert(per.perWindow.forall(
      _._2.asInstanceOf[RankingResult].outcome.isInstanceOf[RankingOutcome.Ranked]
    ))
    val windows = s.build.bundle.graphEvidence.flatMap(_.attributes.get("window")).distinct.sorted
    assert(windows == Vector("2010-2014", "2015-2019", "2020-2024"))
    assert(s.build.operations.head.status == OperationStatus.Evidenced)
    assert(s.build.windowExpansion.contains(x))
  }

  test(
    "Q-W1 decided: the cap is runtime.no_window_max_windows; the rest are listed as not covered"
  ) {
    val s = ranking(Map(NoWindowCap -> "2"), threeWindowGraph())
    val x = s.rep.windowExpansion.get
    assert(x.cap == 2 && x.windows == Vector(W3, W1))
    assert(x.notCovered == Vector("2020-2024"), "the window beyond the cap is listed, not dropped")
    val windows = s.build.bundle.graphEvidence.flatMap(_.attributes.get("window")).distinct.sorted
    assert(windows == Vector("2010-2014", "2015-2019"), "no read was made for the uncovered window")
    assert(s.graph.rankQueries.map(_.window.key).toSet == Set("2010-2014", "2015-2019"))
  }

  test("Q-W1 decided: the answer states, by code, that no window was given and which were used") {
    val s = ranking(Map(NoWindowCap -> "2"), threeWindowGraph())
    val st = Abstentions.windowStatement(s.build).get
    assert(st.code == Abstentions.WindowsFromServed && !st.abstains)
    assert(
      st.text == "You gave no time window, so the windows this graph run serves were used, up to the limit of 2: 2010-2014, 2015-2019. " +
        "Not covered (beyond the limit of 2 windows): 2020-2024."
    )
    val ids = s.bundle.graphEvidence.map(_.evidenceId).toSet
    assert(st.evidenceIds.nonEmpty && st.evidenceIds.forall(ids.contains))
    assert(Abstentions.statements(s.build).contains(st))
    val a = AnswerAssembler.assemble(
      TestSupport.queryId("A"),
      s.bundle.bundleId,
      Snap,
      RunId,
      "answer-synthesis-v3",
      "v1",
      None,
      Abstentions.statements(s.build),
      new BundleFacts(s.bundle)
    )
    assert(a.response.summary.contains(st.text))
  }

  test("Q-W1 decided: with every served window used there is no 'not covered' part") {
    val st = Abstentions.windowStatement(ranking().build).get
    assert(
      st.text == "You gave no time window, so the windows this graph run serves were used, up to the limit of 8: 2015-2019, 2020-2024."
    )
  }

  test(
    "Q-W1 decided: a TEMPORAL_COMPARISON without a window reads the served windows as its list"
  ) {
    val g = threeWindowGraph()
    val s = new Scn(
      Vector(Op.TemporalComparison),
      Vector(target(Op.TemporalComparison, Vector("Alda Quorvane"))),
      names = Vector("Alda Quorvane"),
      windows = Vector.empty,
      graph = g,
      env = Map(NoWindowCap -> "2")
    )
    val r = s.rep.results.head.asInstanceOf[ResearcherMetricsResult]
    assert(r.windows == Vector(W3, W1), "the plan stays windowless; retrieval supplies the list")
    assert(s.rep.windowExpansion.get.notCovered == Vector("2020-2024"))
    assert(s.planned.planned.plan.windows.isEmpty)
    assert(Abstentions.windowStatement(s.build).exists(_.text.contains("2010-2014, 2015-2019")))
  }

  test(
    "Q-W1 decided: a shortest-path query is read per window, and each window's path is evidence"
  ) {
    val g = threeWindowGraph()
    val s = new Scn(
      Vector(Op.ShortestPath),
      Vector(target(Op.ShortestPath, Both)),
      windows = Vector.empty,
      graph = g
    )
    val per = s.rep.results.head.asInstanceOf[PerWindowResult]
    assert(per.perWindow.size == 3)
    val outcomes = per.perWindow.map((w, r) => w.key -> r.asInstanceOf[ShortestPathResult].outcome)
    assert(outcomes.exists((k, o) =>
      k == "2015-2019" && o.isInstanceOf[scholarchain.rag.graph.PathOutcome.Found]
    ))
    assert(outcomes.count((_, o) =>
      o.isInstanceOf[scholarchain.rag.graph.PathOutcome.NoPathExists]
    ) == 2)
    assert(s.build.operations.head.status == OperationStatus.Evidenced)
  }

  test("Q-W1 decided: a path search that finds no path in any window is stated for every window") {
    val g = threeWindowGraph()
    val s = new Scn(
      Vector(Op.ShortestPath),
      Vector(target(Op.ShortestPath, Vector("Alda Quorvane", "Tamar Quill"))),
      names = Vector("Alda Quorvane", "Tamar Quill"),
      windows = Vector.empty,
      graph = {
        g.addResearcher(3, "Tamar Quill", Vector(GraphFake.metrics(W1, p = 2)))
        g
      }
    )
    val states = Abstentions.statements(s.build).filter(_.operation == Op.ShortestPath)
    val path = states.find(_.code == Abstentions.NoPathExists).get
    assert(path.text.contains("2010-2014") && path.text.contains("2015-2019") && path.text.contains(
      "2020-2024"
    ))
    assert(path.evidenceIds.size == 3)
    assert(states.exists(_.code == Abstentions.WindowsFromServed))
  }

  test(
    "Q-W1 decided: a window the user NAMED but the run does not serve stays a typed 'not served'"
  ) {
    val s = ranking(windows = Vector(YearWindow(1990, 1994)))
    assert(s.rep.windowExpansion.isEmpty, "a named window is never replaced")
    val r = s.rep.results.head.asInstanceOf[RankingResult]
    assert(r.outcome.isInstanceOf[RankingOutcome.NotServed])
    assert(Abstentions.windowStatement(s.build).isEmpty)
  }

  test("Q-W1 decided: a named window is used as given, with no expansion and no sentence") {
    val s = ranking(windows = Vector(W1))
    assert(s.rep.windowExpansion.isEmpty)
    assert(s.rep.results.head.isInstanceOf[RankingResult])
    assert(Abstentions.windowStatement(s.build).isEmpty)
  }

  test(
    "Q-W1 decided: when the evidence bound is reached, fewer windows are covered and it says so"
  ) {
    // one evidence item fits: the first window is read, the others are not read and are listed
    val s = ranking(Map("SCHOLARCHAIN_RUNTIME_MAX_GRAPH_EVIDENCE_ITEMS" -> "1"), threeWindowGraph())
    val x = s.rep.windowExpansion.get
    assert(x.windows == Vector(W3, W1, GraphFake.W2))
    assert(x.budgetLimited == Vector("2015-2019", "2020-2024"))
    val per = s.rep.results.head.asInstanceOf[PerWindowResult]
    assert(per.perWindow.size == 1 && per.skipped == Vector(W1, GraphFake.W2))
    assert(s.rep.evidence.size == 1)
    val st = Abstentions.windowStatement(s.build).get
    assert(
      st.text == "You gave no time window, so the windows this graph run serves were used, up to the limit of 8: 2010-2014. " +
        "Incomplete or not read because of the evidence bound: 2015-2019, 2020-2024."
    )
  }

  test("Q-W1 decided: a run that serves no window reads nothing and states no window") {
    val g = new GraphFake(TestSupport.RunId, Vector.empty)
    g.addResearcher(1, "Alda Quorvane", Vector(GraphFake.metrics(W1)))
    val s = ranking(g = g)
    val x = s.rep.windowExpansion.get
    assert(x.windows.isEmpty && x.notCovered.isEmpty)
    assert(s.rep.evidence.isEmpty && g.calls == 0)
    assert(!s.build.operations.head.answerable)
    assert(Abstentions.windowStatement(s.build).isEmpty)
  }

  test("Q-W1 decided: the expansion keys are parsed, sorted and capped deterministically") {
    val x = WindowExpansion.of(
      Vector("2020-2024", "bad key", "2010-2014", "2015-2019", "2015-2019"),
      2,
      Vector(Op.ResearcherRanking)
    )
    assert(x.windows == Vector(W3, W1))
    assert(x.servedWindows == Vector("2010-2014", "2015-2019", "2020-2024", "bad key"))
    assert(
      x.notCovered == Vector("2020-2024", "bad key"),
      "an unreadable key is listed, not hidden"
    )
    assert(WindowExpansion.of(Vector.empty, 8, Vector.empty).windows.isEmpty)
    assert(WindowExpansion.parse("2015-2019").contains(W1) && WindowExpansion.parse("x").isEmpty)
  }

  test("Q-W1 decided (end to end): a windowless question is answered over the served windows") {
    val rig = new Rig(
      "Compare the communities of Alda Quorvane and Sered Vask.",
      planReply(
        Seq("COMMUNITY_COMPARISON"),
        Seq(planTarget("COMMUNITY_COMPARISON", Seq("Alda Quorvane", "Sered Vask"))),
        Seq("Alda Quorvane", "Sered Vask")
      ),
      req =>
        val l = graphLines(req.prompt)
        jreply(
          jclaim(
            "METRIC",
            Vector(metricId(l, "collaboration", Alda, 2015)),
            Some("DISTINCT_COAUTHOR_COUNT"),
            Some("3"),
            Some((2015, 2019)),
            Vector(Alda)
          ),
          jclaim(
            "METRIC",
            Vector(metricId(l, "collaboration", Alda, 2020)),
            Some("PUBLICATION_COUNT"),
            Some("8"),
            Some((2020, 2024)),
            Vector(Alda)
          )
        )
    )
    rig.pipeline.run(rig.request()) match
      case a: PipelineResult.Answered =>
        assert(
          a.answer.summary.contains(
            "You gave no time window, so the windows this graph run serves were used, up to the limit of 8: 2015-2019, 2020-2024."
          ),
          a.answer.summary
        )
        val model = a.answer.claims.filter(_.claimId.startsWith("claim-"))
        assert(model.size == 2 && model.forall(_.verificationStatus == VS.Verified))
        assert(a.answer.claims.exists(c =>
          c.claimId.startsWith("system-") && c.text.contains("no time window")
        ))
        assert(a.build.windowExpansion.exists(_.windows.size == 2))
      case other => fail(other.toString)
  }
end DecidedRulesSpec
