package scholarchain.rag.verify

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{QueryOperation as Op, VerificationStatus as VS}
import scholarchain.rag.answer.AnswerFx.*
import scholarchain.rag.answer.{
  AnswerAssembler,
  Assembled,
  BundleFacts,
  ClaimType as CT,
  LimitationCode,
  SynthClaim
}
import scholarchain.rag.evidence.EvidenceFx
import scholarchain.rag.evidence.EvidenceFx.{Alda, W1}
import scholarchain.rag.graph.{GraphFake, WindowExpansion}

/** Review m4 (decision D-06): no LIMITATION code is accepted automatically. Each code is checked
  * against the bundle or against what the run recorded, and a code with no backing is
  * LIMITATION_NOT_IN_EVIDENCE (UNSUPPORTED). For every code there is a backed and an unbacked case.
  */
class LimitationBackingSpec extends AnyFunSuite:

  private lazy val com = community()
  private lazy val sem = semanticExplanation()
  private lazy val bounded = path(Map("SCHOLARCHAIN_RUNTIME_PATH_SEARCH_MAX_DEPTH" -> "1"))

  private def limitation(code: LimitationCode, ids: Vector[String] = Vector.empty): SynthClaim =
    claim(CT.Limitation, ids, limitation = Some(code))

  private def verify(s: Scn, c: SynthClaim, backing: LimitationBacking = LimitationBacking.Empty) =
    new ClaimVerifier(s.bundle, backing).verifyOne(0, c)

  private def notBacked(v: ClaimVerdict) =
    v.status == VS.Unsupported && v.codes == Vector("LIMITATION_NOT_IN_EVIDENCE")

  // ---------------------------------------------------------------- WINDOW_NOT_SERVED

  private lazy val unservedRanking = new Scn(
    Vector(Op.ResearcherRanking),
    Vector(target(
      Op.ResearcherRanking,
      metric = Some(scholarchain.core.model.CollaborationMetric.PublicationCount),
      limit = Some(3)
    )),
    queryId = scholarchain.rag.TestSupport.queryId("N"),
    windows = Vector(GraphFake.W3)
  )

  test("WINDOW_NOT_SERVED: refused when nothing says a window is not served") {
    val c = limitation(LimitationCode.WindowNotServed)
    assert(notBacked(verify(com, c)))
    // a plan window the evidence is about is not an unserved window
    assert(notBacked(verify(com, c, LimitationBacking(planWindows = Vector(W1.key)))))
  }

  test("WINDOW_NOT_SERVED: backed by a plan window that no evidence is about") {
    val c = limitation(LimitationCode.WindowNotServed)
    val v = verify(com, c, LimitationBacking(planWindows = Vector("2000-2001")))
    assert(v.status == VS.Verified, v.findings.toString)
  }

  test("WINDOW_NOT_SERVED: backed by the retrieval's NotServed outcome") {
    val s = unservedRanking
    val backing = LimitationBacking.of(s.build, Some(s.rep), Vector(GraphFake.W3.key))
    assert(backing.windowNotServed)
    val v = verify(s, limitation(LimitationCode.WindowNotServed), backing)
    assert(v.status == VS.Verified, v.findings.toString)
    // a run without such an outcome gives no backing
    val served = LimitationBacking.of(com.build, Some(com.rep), Vector(W1.key))
    assert(!served.windowNotServed)
  }

  // ---------------------------------------------------------------- EVIDENCE_INCOMPLETE

  private lazy val truncatedRanking = new Scn(
    Vector(Op.ResearcherRanking),
    Vector(target(
      Op.ResearcherRanking,
      metric = Some(scholarchain.core.model.CollaborationMetric.PublicationCount),
      limit = Some(1)
    )),
    queryId = scholarchain.rag.TestSupport.queryId("I")
  )

  test("EVIDENCE_INCOMPLETE: refused when nothing records a cut") {
    val c = limitation(LimitationCode.EvidenceIncomplete)
    assert(notBacked(verify(com, c)))
    val none = LimitationBacking.of(com.build, Some(com.rep), Vector(W1.key))
    assert(!none.incomplete)
    assert(notBacked(verify(com, c, none)))
  }

  test("EVIDENCE_INCOMPLETE: backed by a truncated list recorded in the bundle and in the report") {
    val c = limitation(LimitationCode.EvidenceIncomplete)
    val item = ofKind(truncatedRanking.build, "RANKING").head
    assert(item.attributes.get("truncated").contains("true"))
    // the bundle alone records the cut
    assert(verify(truncatedRanking, c).status == VS.Verified)
    // and so does the retrieval report
    assert(LimitationBacking.of(
      truncatedRanking.build,
      Some(truncatedRanking.rep),
      Vector.empty
    ).incomplete)
  }

  test("EVIDENCE_INCOMPLETE: backed by a search that hit a cap") {
    val item = ofKind(bounded.build, "PATH_SEARCH_BOUNDS").head
    assert(item.attributes.get("capsHit").exists(_.nonEmpty), item.attributes.toString)
    assert(verify(bounded, limitation(LimitationCode.EvidenceIncomplete)).status == VS.Verified)
  }

  test("EVIDENCE_INCOMPLETE: backed by a value the store did not compute") {
    val g = EvidenceFx.graph()
    g.addResearcher(
      1,
      "Alda Quorvane",
      Vector(GraphFake.metrics(W1, bridge = None, bridgeMethod = None, coreness = None))
    )
    val s = new Scn(
      Vector(Op.CommunityComparison),
      Vector(target(Op.CommunityComparison, Both)),
      graph = g
    )
    assert(verify(s, limitation(LimitationCode.EvidenceIncomplete)).status == VS.Verified)
    val notComputed = limitation(
      LimitationCode.ValueNotComputed,
      Vector(metricOf(s.build, "structure", Alda, W1.key).evidenceId)
    )
    assert(verify(s, notComputed).status == VS.Verified)
  }

  test(
    "EVIDENCE_INCOMPLETE: backed by what the build recorded (withheld items, uncovered windows)"
  ) {
    val c = limitation(LimitationCode.EvidenceIncomplete)
    val withheld = LimitationBacking.of(com.build.copy(withheld = 2), Some(com.rep), Vector(W1.key))
    assert(withheld.incomplete && verify(com, c, withheld).status == VS.Verified)
    val limited = WindowExpansion(
      Vector(W1.key),
      1,
      Vector(W1),
      Vector.empty,
      Vector(Op.ResearcherRanking),
      budgetLimited = Vector(W1.key)
    )
    val b =
      LimitationBacking.of(com.build.copy(windowExpansion = Some(limited)), None, Vector.empty)
    assert(b.incomplete)
    val notCovered = limited.copy(budgetLimited = Vector.empty, notCovered = Vector("2030-2034"))
    assert(
      LimitationBacking.of(
        com.build.copy(windowExpansion = Some(notCovered)),
        None,
        Vector.empty
      ).incomplete
    )
    // an expansion with nothing cut is no backing
    val clean = limited.copy(budgetLimited = Vector.empty)
    assert(
      !LimitationBacking.of(
        com.build.copy(windowExpansion = Some(clean)),
        None,
        Vector.empty
      ).incomplete
    )
  }

  // ---------------------------------------------------------------- CONTEXT_NOT_FACT

  test("CONTEXT_NOT_FACT: refused unless the claim cites a semantic item") {
    val none = verify(sem, limitation(LimitationCode.ContextNotFact))
    assert(notBacked(none))
    val graphOnly = verify(
      com,
      limitation(
        LimitationCode.ContextNotFact,
        Vector(metricOf(com.build, "collaboration", Alda, W1.key).evidenceId)
      )
    )
    assert(notBacked(graphOnly))
  }

  test("CONTEXT_NOT_FACT: backed by a cited semantic item") {
    val profile = sem.bundle.semanticContext.find(_.subjectIds.contains(Alda)).get
    val v = verify(sem, limitation(LimitationCode.ContextNotFact, Vector(profile.evidenceId)))
    assert(v.status == VS.Verified, v.findings.toString)
  }

  // ---------------------------------------------------------------- the other codes keep their checks

  test("WINDOW_COVERAGE, VALUE_NOT_COMPUTED and SEARCH_HIT_BOUND keep their checks") {
    val coverage = claim(
      CT.Limitation,
      Vector.empty,
      window = Some(W1),
      limitation = Some(LimitationCode.WindowCoverage)
    )
    assert(verify(com, coverage).status == VS.Verified)
    assert(verify(
      com,
      coverage.copy(window = Some(W2))
    ).codes == Vector("LIMITATION_WINDOW_NOT_IN_EVIDENCE"))
    assert(notBacked(verify(com, limitation(LimitationCode.ValueNotComputed))))
    assert(notBacked(verify(com, limitation(LimitationCode.SearchHitBound))))
    val hit = limitation(
      LimitationCode.SearchHitBound,
      Vector(ofKind(bounded.build, "PATH_SEARCH_BOUNDS").head.evidenceId)
    )
    assert(verify(bounded, hit).status == VS.Verified)
  }

  // ---------------------------------------------------------------- display

  test("an unbacked limitation is not displayed and is counted; a backed one shows its phrase") {
    def assemble(s: Scn, backing: LimitationBacking, c: SynthClaim): Assembled =
      AnswerAssembler.assemble(
        scholarchain.rag.TestSupport.queryId("L"),
        s.bundle.bundleId,
        Snap,
        RunId,
        "answer-synthesis-v5",
        "v1",
        Some(new ClaimVerifier(s.bundle, backing).verify(Vector(c))),
        Vector.empty,
        new BundleFacts(s.bundle)
      )
    val c = limitation(LimitationCode.EvidenceIncomplete)
    val refused = assemble(com, LimitationBacking.Empty, c)
    assert(refused.statementsWithheld == 1)
    assert(!refused.response.summary.contains("does not cover everything the question asks"))
    val shown = assemble(com, LimitationBacking(incomplete = true), c)
    assert(shown.statementsWithheld == 0)
    assert(shown.response.summary.contains(
      "Limitation: the evidence does not cover everything the question asks."
    ))
  }
end LimitationBackingSpec
