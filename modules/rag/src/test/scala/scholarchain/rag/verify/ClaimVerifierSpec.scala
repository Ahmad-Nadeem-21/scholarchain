package scholarchain.rag.verify

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{
  CollaborationMetric as CM,
  EvidenceType,
  QueryOperation as Op,
  VerificationStatus as VS
}
import scholarchain.rag.answer.AnswerFx.*
import scholarchain.rag.answer.{ClaimType as CT, IdentityStance, LimitationCode, SynthClaim}
import scholarchain.rag.evidence.EvidenceFx
import scholarchain.rag.evidence.EvidenceFx.{Alda, Sered, Third, W1}

/** The claim verifier on evidence built by the real stages. A claim is typed fields only (decision
  * D-05): every case builds a claim the way a model could write it and checks the verdict and the
  * rule codes. Nothing here depends on words.
  */
class ClaimVerifierSpec extends AnyFunSuite:

  private val Win = Some(W1)
  private lazy val com = community()
  private lazy val tmp = temporal()
  private lazy val sem = semanticExplanation()
  private lazy val found = path()
  private lazy val bounded = path(Map("SCHOLARCHAIN_RUNTIME_PATH_SEARCH_MAX_DEPTH" -> "1"))
  private val Fake = "ev:v1:" + "f" * 32

  private def verify(s: Scn, c: SynthClaim) = new ClaimVerifier(s.bundle).verifyOne(0, c)
  private def collab(s: Scn, rid: String, w: String = W1.key) =
    metricOf(s.build, "collaboration", rid, w).evidenceId
  private def structure(s: Scn, rid: String) =
    metricOf(s.build, "structure", rid, W1.key).evidenceId
  private def communityItem(s: Scn, rid: String) =
    metricOf(s.build, "community", rid, W1.key).evidenceId

  private def c3(value: String = "3", ids: Vector[String]) = claim(
    CT.Metric,
    ids,
    Some(CM.DistinctCoauthorCount),
    Some(value),
    Win,
    Vector(Alda),
    version = Some("metrics-test-v1")
  )

  // ---------------------------------------------------------------- values

  test("a metric claim with the stored value, window and version is VERIFIED") {
    val v = verify(com, c3(ids = Vector(collab(com, Alda))))
    assert(v.status == VS.Verified && v.codes.isEmpty, v.findings.toString)
  }

  test("a decimal metric is compared at the fixed precision of its metric (D-06)") {
    val ok = claim(
      CT.Metric,
      Vector(collab(com, Alda)),
      Some(CM.AverageCoauthorsPerPaper),
      Some("2.5"),
      Win,
      Vector(Alda)
    )
    assert(verify(com, ok).status == VS.Verified)
    val v = verify(com, ok.copy(value = Some("2.4")))
    assert(v.status == VS.Conflicting && v.codes.contains("VALUE_MISMATCH"))
  }

  test("the right evidence with a WRONG value is CONFLICTING, not UNSUPPORTED") {
    val v = verify(com, c3("4", Vector(collab(com, Alda))))
    assert(v.status == VS.Conflicting)
    assert(v.codes == Vector("VALUE_MISMATCH"))
  }

  test("the right evidence with a wrong window is CONFLICTING, and a wrong version too") {
    val w = c3(ids = Vector(collab(com, Alda))).copy(window = Some(W2))
    val v = verify(com, w)
    assert(v.status == VS.Conflicting && v.codes.contains("WINDOW_MISMATCH"))
    val ver = c3(ids = Vector(collab(com, Alda))).copy(metricVersion = Some("metrics-other-v9"))
    assert(verify(com, ver).codes == Vector("METRIC_VERSION_MISMATCH"))
  }

  test("a value of another researcher's evidence is not the declared researcher's") {
    val v = verify(com, c3("9", Vector(collab(com, Sered))))
    assert(v.status == VS.Unsupported && v.codes.contains("RESEARCHER_NOT_IN_EVIDENCE"))
  }

  test(
    "a metric claim without its value, window or researcher is UNSUPPORTED (missing declaration)"
  ) {
    val c = claim(CT.Metric, Vector(collab(com, Alda)), Some(CM.DistinctCoauthorCount))
    val v = verify(com, c)
    assert(v.status == VS.Unsupported && v.codes.contains("MISSING_DECLARATION"))
  }

  // ---------------------------------------------------------------- slots

  test("a slot the claim type does not use is refused: a typed field cannot carry another claim") {
    val base = c3(ids = Vector(collab(com, Alda)))
    for
      extra <- Vector(
        base.copy(hopCount = Some(2)),
        base.copy(jointCount = Some(2)),
        base.copy(rankPositions = Vector(1)),
        base.copy(shortest = Some(true)),
        base.copy(limitationCode = Some(LimitationCode.EvidenceIncomplete)),
        base.copy(identityStance = Some(IdentityStance.Certain)),
        base.copy(baseWindow = Win),
        base.copy(pathNodes = Vector(Alda, Sered))
      )
    do
      val v = verify(com, extra)
      assert(
        v.status == VS.Unsupported && v.codes.contains("DECLARATION_INCONSISTENT"),
        extra.toString
      )
  }

  test("every claim type has a slot set, and CONTEXT uses none") {
    assert(ClaimVerifier.SlotsOf.keySet == CT.values.toSet)
    assert(ClaimVerifier.SlotsOf(CT.Context).isEmpty)
    assert(!ClaimVerifier.SlotsOf.values.exists(_.contains("text")))
  }

  // ---------------------------------------------------------------- type fit

  test(
    "a k-core claim backed by COMMUNITY evidence is refused; METRIC structure evidence carries it"
  ) {
    val bad = claim(
      CT.KCore,
      Vector(communityItem(com, Alda)),
      Some(CM.KCore),
      Some("3"),
      Win,
      Vector(Alda)
    )
    val v = verify(com, bad)
    assert(v.status == VS.Unsupported)
    assert(v.codes.contains("EVIDENCE_TYPE_MISFIT") && v.codes.contains("METRIC_GUARD_REJECTED"))
    val good = bad.copy(evidenceIds = Vector(structure(com, Alda)))
    assert(verify(com, good).status == VS.Verified, verify(com, good).findings.toString)
    assert(verify(com, good.copy(value = Some("4"))).status == VS.Conflicting)
  }

  test("a bridge claim is not supported by COMMUNITY evidence either (Phase 8 n2)") {
    val bad = claim(
      CT.Bridge,
      Vector(communityItem(com, Alda)),
      Some(CM.Bridge),
      Some("0.25"),
      Win,
      Vector(Alda)
    )
    assert(verify(com, bad).status == VS.Unsupported)
    val good = bad.copy(evidenceIds = Vector(structure(com, Alda)))
    assert(verify(com, good).status == VS.Verified, verify(com, good).findings.toString)
    assert(verify(com, good.copy(value = Some("0.2"))).status == VS.Conflicting)
    assert(MetricGuard.acceptedTypes(CM.KCore) == Set(EvidenceType.Metric))
    assert(MetricGuard.acceptedTypes(CM.Bridge) == Set(EvidenceType.Metric))
  }

  test("a community claim is carried by COMMUNITY evidence, by ID or by size") {
    val bySize = claim(
      CT.Community,
      Vector(communityItem(com, Alda)),
      Some(CM.Community),
      Some("12"),
      Win,
      Vector(Alda)
    )
    assert(verify(com, bySize).status == VS.Verified, verify(com, bySize).findings.toString)
    val byId = bySize.copy(value = Some("cmty:v1:" + "2" * 32))
    assert(verify(com, byId).status == VS.Verified, verify(com, byId).findings.toString)
  }

  test("a metric backed only by a vector hit is refused, even when the text holds that number") {
    val profile = sem.bundle.semanticContext.find(_.subjectIds.contains(Alda)).get
    assert(profile.text.exists(_.contains("9999")))
    val c = claim(
      CT.Metric,
      Vector(profile.evidenceId),
      Some(CM.PublicationCount),
      Some("9999"),
      Win,
      Vector(Alda)
    )
    val v = verify(sem, c)
    assert(v.status == VS.Unsupported)
    assert(v.codes.contains("SEMANTIC_ONLY_SUPPORT") && v.codes.contains("METRIC_GUARD_REJECTED"))
  }

  // ---------------------------------------------------------------- fabrications

  test("a fabricated evidence ID: UNSUPPORTED alone, PARTIALLY_SUPPORTED next to real evidence") {
    val real = collab(com, Alda)
    val alone = verify(com, c3(ids = Vector(Fake)))
    assert(alone.status == VS.Unsupported && alone.citedUnknown == Vector(Fake))
    val mixed = verify(com, c3(ids = Vector(real, Fake)))
    assert(mixed.status == VS.PartiallySupported && mixed.citedKnown == Vector(real))
    assert(mixed.codes == Vector("FABRICATED_EVIDENCE_ID"))
    val none = verify(com, c3(ids = Vector.empty))
    assert(none.status == VS.Unsupported && none.codes.contains("NO_EVIDENCE_CITED"))
  }

  test("an evidence ID the model was never shown cannot be cited") {
    val trimmed = com.bundle.copy(graphEvidence =
      com.bundle.graphEvidence.filterNot(_.evidenceId == collab(com, Alda))
    )
    val v = new ClaimVerifier(trimmed).verifyOne(0, c3(ids = Vector(collab(com, Alda))))
    assert(v.status == VS.Unsupported && v.citedUnknown.size == 1)
  }

  test("a fabricated researcher ID or path node is caught") {
    val id = Vector(collab(com, Alda))
    val ghost = c3(ids = id).copy(researcherIds = Vector("scr:v2:" + "9" * 32))
    assert(verify(com, ghost).codes.contains("RESEARCHER_NOT_IN_EVIDENCE"))
  }

  test("evidence whose text no longer matches its hash is not read") {
    val real = metricOf(com.build, "collaboration", Alda, W1.key)
    val forged = real.copy(text =
      real.text.map(_.replace("\"distinctCoauthorCount\":3", "\"distinctCoauthorCount\":30"))
    )
    val b = com.bundle.copy(graphEvidence =
      com.bundle.graphEvidence.map(e => if e.evidenceId == real.evidenceId then forged else e)
    )
    val v = new ClaimVerifier(b).verifyOne(0, c3(ids = Vector(real.evidenceId)))
    assert(v.codes.contains("EVIDENCE_TEXT_TAMPERED") && v.status == VS.Unsupported)
  }

  // ---------------------------------------------------------------- paths

  private def pathItem(s: Scn) = ofKind(s.build, "PATH_RESULT").head
  private def boundsItem(s: Scn) = ofKind(s.build, "PATH_SEARCH_BOUNDS").head

  private def pathClaim(nodes: Vector[String], hops: Int = 2, shortest: Boolean = true) = claim(
    CT.Path,
    Vector(pathItem(found).evidenceId),
    window = Win,
    path = nodes,
    hops = Some(hops),
    shortest = Some(shortest)
  )

  test("a path claim must give the stored hops in order; the reverse is the same path") {
    val nodes = pathItem(found).graphPath.get
    assert(nodes == Vector(Alda, Sered, Third))
    val ok = pathClaim(nodes)
    assert(verify(found, ok).status == VS.Verified, verify(found, ok).findings.toString)
    assert(verify(found, ok.copy(pathNodes = nodes.reverse)).status == VS.Verified)
    val order = verify(found, ok.copy(pathNodes = Vector(Alda, Third, Sered)))
    assert(order.status == VS.Conflicting && order.codes.contains("PATH_MISMATCH"))
    val wrongLength = verify(found, ok.copy(hopCount = Some(3)))
    assert(
      wrongLength.status == VS.Conflicting && wrongLength.codes == Vector("HOP_COUNT_MISMATCH")
    )
    val ends = verify(found, ok.copy(pathNodes = Vector(Alda, "scr:v2:" + "9" * 32)))
    assert(ends.status == VS.Unsupported)
    val window = verify(found, ok.copy(window = Some(W2)))
    assert(window.status == VS.Conflicting && window.codes.contains("WINDOW_MISMATCH"))
    val noHops = verify(found, ok.copy(hopCount = None))
    assert(noHops.codes.contains("MISSING_DECLARATION"))
  }

  test("'shortest' needs shortestGuaranteed; without it the claim is only partially supported") {
    val item = pathItem(found)
    val weak = item.copy(attributes = item.attributes.updated("shortestGuaranteed", "false"))
    val b = found.bundle.copy(graphEvidence =
      found.bundle.graphEvidence.map(e => if e.evidenceId == item.evidenceId then weak else e)
    )
    val v = new ClaimVerifier(b).verifyOne(0, pathClaim(item.graphPath.get))
    assert(v.status == VS.PartiallySupported && v.codes == Vector("SHORTEST_NOT_GUARANTEED"))
    val notShortest =
      new ClaimVerifier(b).verifyOne(0, pathClaim(item.graphPath.get, shortest = false))
    assert(notShortest.status == VS.Verified)
  }

  test(
    "a search that only ran within bounds supports 'no path within bounds', never 'no path exists'"
  ) {
    val item = boundsItem(bounded)
    assert(!item.attributes("searchOutcome").contains("EXISTS"))
    val ends = Vector(Alda, Third)
    val within = claim(
      CT.NoPathWithinBounds,
      Vector(item.evidenceId),
      window = Win,
      path = ends
    )
    assert(verify(bounded, within).status == VS.Verified, verify(bounded, within).findings.toString)
    val exists = within.copy(claimType = CT.NoPathExists)
    assert(verify(bounded, exists).codes == Vector("NO_PATH_NOT_PROVEN"))
    val asPath = within.copy(claimType = CT.Path, hopCount = Some(2))
      .copy(pathNodes = Vector(Alda, Sered, Third))
    assert(verify(bounded, asPath).codes.contains("PATH_CLAIM_ON_SEARCH_BOUNDS"))
  }

  test("a no-path claim on a found path is UNSUPPORTED") {
    val c = claim(
      CT.NoPathWithinBounds,
      Vector(pathItem(found).evidenceId),
      window = Win,
      path = Vector(Alda, Third)
    )
    assert(verify(found, c).codes.contains("NO_PATH_CLAIM_ON_FOUND_PATH"))
  }

  // ---------------------------------------------------------------- ranking, edges, identity, teams

  private lazy val ranking = new Scn(
    Vector(Op.ResearcherRanking),
    Vector(target(Op.ResearcherRanking, metric = Some(CM.PublicationCount), limit = Some(3)))
  )

  test("a ranking claim must give the stored rank position of each named researcher") {
    val s = ranking
    val item = ofKind(s.build, "RANKING").head
    val order = item.subjectIds.take(2)
    val ok = claim(
      CT.Ranking,
      Vector(item.evidenceId),
      Some(CM.PublicationCount),
      Some("5"),
      Win,
      order,
      positions = Vector(1, 2)
    )
    assert(verify(s, ok).status == VS.Verified, verify(s, ok).findings.toString)
    // positions left out: 1..n in order
    assert(verify(s, ok.copy(rankPositions = Vector.empty)).status == VS.Verified)
    // an ordinal swap between two researchers (review M1-d): names swapped, positions kept
    val swapped = verify(s, ok.copy(researcherIds = order.reverse))
    assert(swapped.status == VS.Conflicting && swapped.codes == Vector("RANK_POSITION_MISMATCH"))
    // positions swapped with the order kept
    val posSwap = verify(s, ok.copy(rankPositions = Vector(2, 1)))
    assert(posSwap.status == VS.Conflicting && posSwap.codes == Vector("RANK_ORDER_MISMATCH"))
    // the third researcher declared at position 2
    val third = item.subjectIds.take(3)
    val wrongPos =
      verify(s, ok.copy(researcherIds = Vector(third(0), third(2)), rankPositions = Vector(1, 2)))
    assert(wrongPos.status == VS.Conflicting && wrongPos.codes == Vector("RANK_POSITION_MISMATCH"))
    val rightPos =
      verify(s, ok.copy(researcherIds = Vector(third(0), third(2)), rankPositions = Vector(1, 3)))
    assert(rightPos.status == VS.Verified, rightPos.findings.toString)
    val unknown =
      verify(s, ok.copy(researcherIds = Vector("scr:v2:" + "9" * 32), rankPositions = Vector(1)))
    assert(unknown.status == VS.Unsupported, unknown.findings.toString)
    val mismatch = verify(s, ok.copy(rankPositions = Vector(1)))
    assert(mismatch.codes.contains("DECLARATION_INCONSISTENT"))
    val wrongValue = verify(s, ok.copy(value = Some("500")))
    assert(wrongValue.status == VS.Conflicting && wrongValue.codes == Vector("VALUE_MISMATCH"))
  }

  test("a coauthor claim names the stored pair, window and joint publication count") {
    val s = new Scn(
      Vector(Op.DirectCoauthors),
      Vector(target(Op.DirectCoauthors, Vector("Alda Quorvane"))),
      names = Vector("Alda Quorvane")
    )
    val edge = ofKind(s.build, "COAUTHOR_EDGE").head
    val ok = claim(
      CT.Coauthor,
      Vector(edge.evidenceId),
      window = Win,
      researchers = Vector(Alda, Sered),
      joint = Some(1)
    )
    assert(verify(s, ok).status == VS.Verified, verify(s, ok).findings.toString)
    val wrong = verify(s, ok.copy(jointCount = Some(5)))
    assert(wrong.status == VS.Conflicting && wrong.codes == Vector("JOINT_COUNT_MISMATCH"))
    val stranger = verify(s, ok.copy(researcherIds = Vector(Alda, Third)))
    assert(stranger.status == VS.Unsupported)
    val noCount = verify(s, ok.copy(jointCount = None))
    assert(noCount.codes.contains("MISSING_DECLARATION"))
    val windowOff = verify(s, ok.copy(window = Some(W2)))
    assert(windowOff.status == VS.Conflicting)
  }

  test("an identity claim needs a RESOLVED identity item for the declared researcher") {
    val items = com.bundle.graphEvidence.filter(_.evidenceType == EvidenceType.IdentityMatch)
    val alda = items.find(_.subjectIds.contains(Alda)).get
    val ok = claim(
      CT.Identity,
      Vector(alda.evidenceId),
      researchers = Vector(Alda),
      stance = Some(IdentityStance.Certain)
    )
    assert(verify(com, ok).status == VS.Verified, verify(com, ok).findings.toString)
    assert(verify(com, ok.copy(identityStance = None)).codes.contains("MISSING_DECLARATION"))
    val ambiguousGraph = EvidenceFx.names
    ambiguousGraph.candidatesByKey += ("alda quorvane" -> Vector(
      scholarchain.rag.resolve.FakeGraph.candidate(1, "Alda Quorvane"),
      scholarchain.rag.resolve.FakeGraph.candidate(5, "Alda Quorvane")
    ))
    val amb = new Scn(
      Vector(Op.MaximumTeamSize),
      Vector(target(Op.MaximumTeamSize, Vector("Alda Quorvane"))),
      names = Vector("Alda Quorvane"),
      nameGraph = ambiguousGraph
    )
    val ambItem = amb.bundle.graphEvidence.find(_.subjectIds.contains(Alda)).get
    assert(ambItem.attributes("resolutionOutcome") == "AMBIGUOUS")
    val v = verify(amb, ok.copy(evidenceIds = Vector(ambItem.evidenceId)))
    assert(v.status == VS.Unsupported && v.codes.contains("IDENTITY_NOT_RESOLVED"))
  }

  test("a team-size claim uses the maximum-team group and exact counts") {
    val s = new Scn(
      Vector(Op.MaximumTeamSize),
      Vector(target(Op.MaximumTeamSize, Vector("Alda Quorvane"))),
      names = Vector("Alda Quorvane")
    )
    val item = metricOf(s.build, "maximum-team", Alda, W1.key).evidenceId
    val ok = claim(
      CT.TeamSize,
      Vector(item),
      Some(CM.MaximumCoauthorsOnOnePaper),
      Some("4"),
      Win,
      Vector(Alda)
    )
    assert(verify(s, ok).status == VS.Verified, verify(s, ok).findings.toString)
    val average = verify(s, ok.copy(metric = Some(CM.AverageCoauthorsPerPaper)))
    assert(average.status != VS.Verified)
    val wrongType = verify(s, ok.copy(claimType = CT.Bridge))
    assert(wrongType.codes.contains("DECLARATION_INCONSISTENT"))
  }

  test("a temporal claim is derived arithmetic on exactly two stored windows, labelled") {
    val ids = Vector(collab(tmp, Alda, W1.key), collab(tmp, Alda, W2.key))
    val ok = claim(
      CT.Temporal,
      ids,
      Some(CM.PublicationCount),
      Some("3"),
      Some(W2),
      Vector(Alda),
      baseWindow = Some(W1)
    )
    val v = verify(tmp, ok)
    assert(v.status == VS.Verified, v.findings.toString)
    assert(v.findings.exists(_.code == "DERIVED_DIFFERENCE"))
    assert(verify(tmp, ok.copy(value = Some("4"))).status == VS.Conflicting)
    assert(verify(
      tmp,
      ok.copy(evidenceIds = ids.take(1))
    ).codes.contains("TEMPORAL_NEEDS_TWO_WINDOWS"))
    // the windows swapped: the pair is a typed slot and is checked
    val swapped = verify(tmp, ok.copy(window = Some(W1), baseWindow = Some(W2)))
    assert(swapped.status == VS.Conflicting && swapped.codes == Vector("WINDOW_MISMATCH"))
    assert(verify(tmp, ok.copy(baseWindow = None)).codes.contains("MISSING_DECLARATION"))
  }

  test(
    "rag-r2 M2: a temporal claim with a metricVersion is refused by slot, one without it stands"
  ) {
    val ids = Vector(collab(tmp, Alda, W1.key), collab(tmp, Alda, W2.key))
    val without = claim(
      CT.Temporal,
      ids,
      Some(CM.PublicationCount),
      Some("3"),
      Some(W2),
      Vector(Alda),
      baseWindow = Some(W1)
    )
    assert(verify(tmp, without).status == VS.Verified)
    val withVersion = verify(tmp, without.copy(metricVersion = Some("metrics-test-v1")))
    assert(
      withVersion.status == VS.Unsupported && withVersion.codes.contains("DECLARATION_INCONSISTENT")
    )
  }

  // ---------------------------------------------------------------- low confidence (Q-R1)

  test(
    "a CERTAIN stance for a low-confidence identity is refused; a LOW_CONFIDENCE stance is weakened"
  ) {
    val items = com.bundle.graphEvidence.filter(_.evidenceType == EvidenceType.IdentityMatch)
    val alda = items.find(_.subjectIds.contains(Alda)).get
    val low = alda.copy(attributes =
      alda.attributes.updated(
        scholarchain.rag.resolve.ResearcherResolverAgent.ConfidenceAttribute,
        scholarchain.rag.resolve.IdentityConfidence.LowLevel
      )
    )
    val b = com.bundle.copy(graphEvidence =
      com.bundle.graphEvidence.map(e => if e.evidenceId == alda.evidenceId then low else e)
    )
    def ver(stance: IdentityStance) = new ClaimVerifier(b).verifyOne(
      0,
      claim(CT.Identity, Vector(alda.evidenceId), researchers = Vector(Alda), stance = Some(stance))
    )
    val certain = ver(IdentityStance.Certain)
    assert(
      certain.status == VS.Unsupported && certain.codes.contains("IDENTITY_CERTAINTY_OVERCLAIM")
    )
    val weak = ver(IdentityStance.LowConfidence)
    assert(weak.status == VS.PartiallySupported && weak.codes == Vector("IDENTITY_LOW_CONFIDENCE"))
  }

  // ---------------------------------------------------------------- context and limitations

  test("a context claim declares nothing but evidence, and stands only as descriptive") {
    val profile = sem.bundle.semanticContext.find(_.subjectIds.contains(Alda)).get
    val ok = claim(CT.Context, Vector(profile.evidenceId))
    val v = verify(sem, ok)
    assert(v.status == VS.PartiallySupported && v.codes == Vector("CONTEXT_IS_DESCRIPTIVE"))
    // a number, an ID or a metric cannot be declared on a context claim
    for
      withSlot <- Vector(
        ok.copy(value = Some("12")),
        ok.copy(metric = Some(CM.PublicationCount)),
        ok.copy(researcherIds = Vector(Alda)),
        ok.copy(window = Win)
      )
    do
      val d = verify(sem, withSlot)
      assert(d.status == VS.Unsupported && d.codes.contains("DECLARATION_INCONSISTENT"))
    val noSemantic = verify(com, ok.copy(evidenceIds = Vector(collab(com, Alda))))
    assert(noSemantic.codes.contains("CONTEXT_NEEDS_SEMANTIC_EVIDENCE"))
  }

  test("a limitation is a closed code and needs the evidence that backs it") {
    val ok = claim(
      CT.Limitation,
      Vector.empty,
      window = Win,
      limitation = Some(LimitationCode.WindowCoverage)
    )
    assert(verify(com, ok).status == VS.Verified, verify(com, ok).findings.toString)
    // a window the bundle is not about
    assert(
      verify(com, ok.copy(window = Some(W2))).codes == Vector("LIMITATION_WINDOW_NOT_IN_EVIDENCE")
    )
    assert(verify(com, ok.copy(window = None)).codes.contains("MISSING_DECLARATION"))
    assert(verify(com, ok.copy(limitationCode = None)).codes.contains("MISSING_DECLARATION"))
    // the other codes take no window
    val gen = ok.copy(limitationCode = Some(LimitationCode.EvidenceIncomplete))
    val incomplete = LimitationBacking(incomplete = true)
    def verifyBacked(s: Scn, c: SynthClaim) =
      new ClaimVerifier(s.bundle, incomplete).verifyOne(0, c)
    assert(verifyBacked(com, gen).codes == Vector("DECLARATION_INCONSISTENT"))
    assert(verifyBacked(com, gen.copy(window = None)).status == VS.Verified)
    // a code that says what the evidence holds needs the item that holds it
    val notComputed =
      gen.copy(window = None, limitationCode = Some(LimitationCode.ValueNotComputed))
    assert(verify(com, notComputed).codes == Vector("LIMITATION_NOT_IN_EVIDENCE"))
    val hit = gen.copy(window = None, limitationCode = Some(LimitationCode.SearchHitBound))
    assert(verify(com, hit).codes == Vector("LIMITATION_NOT_IN_EVIDENCE"))
    val withBounds = hit.copy(evidenceIds = Vector(boundsItem(bounded).evidenceId))
    assert(verify(bounded, withBounds).status == VS.Verified)
    assert(verify(
      com,
      ok.copy(evidenceIds = Vector(Fake))
    ).codes.contains("FABRICATED_EVIDENCE_ID"))
  }

  // ---------------------------------------------------------------- reports

  test("the overall status is computed by fixed rules") {
    val all = VS.values.toVector
    import VerificationReport.overallOf
    assert(overallOf(Vector.empty) == VS.Unsupported)
    assert(overallOf(Vector(VS.Verified, VS.Verified)) == VS.Verified)
    assert(overallOf(Vector(VS.Verified, VS.PartiallySupported)) == VS.PartiallySupported)
    assert(overallOf(Vector(VS.Verified, VS.Unsupported)) == VS.PartiallySupported)
    assert(overallOf(Vector(VS.Unsupported, VS.Unsupported)) == VS.Unsupported)
    assert(overallOf(Vector(VS.Verified, VS.Conflicting)) == VS.Conflicting)
    assert(overallOf(Vector(VS.Unsupported, VS.Conflicting)) == VS.Conflicting)
    assert(all.size == 4)
  }

  test("the report counts claims per status and verifies a list in order") {
    val good = c3(ids = Vector(collab(com, Alda)))
    val bad = good.copy(value = Some("4"))
    val r = new ClaimVerifier(com.bundle).verify(Vector(good, bad))
    assert(r.verdicts.map(_.index) == Vector(0, 1))
    assert(r.counts.verified == 1 && r.counts.conflicting == 1 && r.counts.total == 2)
    assert(r.status == VS.Conflicting)
  }

  test("every rule code a finding can carry is in the rules table, and no text rule remains") {
    val codes = VerificationRules.All.map(_.code)
    assert(codes.distinct == codes)
    assert(VerificationRules.rule("VALUE_MISMATCH").map(_.severity).contains(Severity.Conflict))
    assert(
      VerificationRules.rule("SEMANTIC_ONLY_SUPPORT").map(_.severity).contains(Severity.Unsupported)
    )
    val textRules = Set(
      "UNDECLARED_NUMBER",
      "UNMATCHED_NUMBER",
      "UNMATCHED_ORDINAL",
      "TEXT_NUMBER_CONTRADICTS_DECLARATION",
      "YEAR_NOT_IN_EVIDENCE",
      "WINDOW_MISMATCH_IN_TEXT",
      "ID_NOT_IN_EVIDENCE",
      "NAME_NOT_IN_EVIDENCE",
      "TITLE_NOT_IN_EVIDENCE",
      "UNACCOUNTED_TEXT",
      "NO_PATH_OVERCLAIM"
    )
    assert(codes.toSet.intersect(textRules).isEmpty)
  }
end ClaimVerifierSpec
