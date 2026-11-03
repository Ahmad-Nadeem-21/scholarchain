package scholarchain.rag.answer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{
  CollaborationMetric as CM,
  QueryOperation as Op,
  VerificationStatus as VS,
  YearWindow
}
import scholarchain.rag.answer.AnswerFx.*
import scholarchain.rag.answer.{ClaimType as CT}
import scholarchain.rag.evidence.EvidenceFx
import scholarchain.rag.evidence.EvidenceFx.{Alda, Sered, W1}
import scholarchain.rag.graph.GraphFake
import scholarchain.rag.verify.ClaimVerifier
import scholarchain.storage.neptune.read.WindowMetricsView

/** Decision D-06 (Q-F1) and review m1. The displayed number is the STORED value, formatted by code
  * at a fixed precision per metric (A 2 places, W 3 places, bridge 4 places, counts whole); the
  * number the model declares is only an agreement check. The expected texts below are written out
  * from the stored values in the fixtures, not computed by the code under test.
  */
class DecimalDisplaySpec extends AnyFunSuite:

  private val Win = Some(W1)
  private def m(
      w: YearWindow = W1,
      p: Long = 5,
      a: Double = 2.5,
      wd: Double = 6.0,
      bridge: Option[Double] = Some(0.25)
  ): WindowMetricsView = GraphFake.metrics(w, p = p, a = a, w = wd, bridge = bridge)

  /** Alda with the given stored windows (and the default Sered), community comparison of both. */
  private def aldaWith(windows: WindowMetricsView*): Scn =
    val g = EvidenceFx.graph()
    g.addResearcher(1, "Alda Quorvane", windows.toVector)
    new Scn(Vector(Op.CommunityComparison), Vector(target(Op.CommunityComparison, Both)), graph = g)

  /** Temporal comparison of Alda over the two stored windows. */
  private def aldaOver(w1: WindowMetricsView, w2: WindowMetricsView): Scn =
    val g = EvidenceFx.graph()
    g.addResearcher(1, "Alda Quorvane", Vector(w1, w2))
    new Scn(
      Vector(Op.TemporalComparison),
      Vector(target(Op.TemporalComparison, Vector("Alda Quorvane"))),
      queryId = scholarchain.rag.TestSupport.queryId("T"),
      names = Vector("Alda Quorvane"),
      windows = Vector(W1, W2),
      graph = g
    )

  private def compose(s: Scn, claims: SynthClaim*): Assembled =
    val report = new ClaimVerifier(s.bundle).verify(claims.toVector)
    AnswerAssembler.assemble(
      scholarchain.rag.TestSupport.queryId("D"),
      s.bundle.bundleId,
      Snap,
      RunId,
      "answer-synthesis-v3",
      "v1",
      Some(report),
      Vector.empty,
      new BundleFacts(s.bundle)
    )

  private def lines(a: Assembled): Vector[String] = a.response.summary.split("\n").toVector
  private def collab(s: Scn, w: String = W1.key) =
    metricOf(s.build, "collaboration", Alda, w).evidenceId
  private def structure(s: Scn) = metricOf(s.build, "structure", Alda, W1.key).evidenceId

  private def metricClaim(s: Scn, metric: CM, declared: String) = claim(
    CT.Metric,
    Vector(collab(s)),
    Some(metric),
    Some(declared),
    Win,
    Vector(Alda)
  )

  private def bridgeClaim(s: Scn, declared: String) =
    claim(CT.Bridge, Vector(structure(s)), Some(CM.Bridge), Some(declared), Win, Vector(Alda))

  private val AldaName = s"Alda Quorvane ($Alda)"
  private val APhrase = "average coauthors per paper (A, team size)"

  // ---------------------------------------------------------------- F1: A, W, bridge

  test("a stored 0.04 declared 0.0 is a mismatch and 0.0 is never displayed") {
    val s = aldaWith(m(a = 0.04))
    val wrong = compose(s, metricClaim(s, CM.AverageCoauthorsPerPaper, "0.0"))
    assert(wrong.response.verificationStatus == VS.Conflicting)
    assert(lines(wrong).exists(_.contains("(rules: VALUE_MISMATCH)")))
    assert(
      !wrong.response.summary.contains("0.0 in window") && !wrong.response.summary.contains(" is 0")
    )
    val right = compose(s, metricClaim(s, CM.AverageCoauthorsPerPaper, "0.04"))
    assert(right.response.verificationStatus == VS.Verified)
    assert(lines(right).head.startsWith(s"$AldaName: $APhrase is 0.04 in window 2015-2019."))
  }

  test("a stored 0.96 declared 1.0 is a mismatch at 2 places; 0.96 is shown") {
    val s = aldaWith(m(a = 0.96))
    Vector("1.0", "1").foreach { d =>
      val a = compose(s, metricClaim(s, CM.AverageCoauthorsPerPaper, d))
      assert(a.response.verificationStatus == VS.Conflicting, d)
      assert(!a.response.summary.contains(" is 1"), d)
    }
    val ok = compose(s, metricClaim(s, CM.AverageCoauthorsPerPaper, "0.96"))
    assert(lines(ok).head.contains(s"$APhrase is 0.96 in window 2015-2019."))
  }

  test("a long stored double: the 2-place A and 3-place W are verifiable and shown") {
    val s = aldaWith(m(a = 2.3333333333333335, wd = 2.3333333333333335))
    val a = compose(
      s,
      metricClaim(s, CM.AverageCoauthorsPerPaper, "2.33"),
      metricClaim(s, CM.WeightedDegree, "2.333")
    )
    assert(a.response.verificationStatus == VS.Verified)
    assert(lines(a)(0).contains(s"$APhrase is 2.33 in window 2015-2019."))
    assert(lines(a)(1).contains("weighted degree (W, collaboration intensity) is 2.333 in window"))
    // a coarser value, and a near-miss long form, equal neither the rounded nor the exact value
    Vector("2.333333333333333", "2.33333333333333350", "2.3", "2.34").foreach { d =>
      val bad = compose(s, metricClaim(s, CM.AverageCoauthorsPerPaper, d))
      assert(bad.response.verificationStatus == VS.Conflicting, d)
      assert(!bad.response.summary.contains(" is 2."), d)
    }
  }

  test("D-07 Q1: the exact stored copy verifies and the display is the code-formatted value") {
    val s = aldaWith(m(a = 2.3333333333333335, wd = 2.3333333333333335))
    val a = compose(
      s,
      metricClaim(s, CM.AverageCoauthorsPerPaper, "2.3333333333333335"),
      metricClaim(s, CM.WeightedDegree, "2.3333333333333335")
    )
    assert(a.response.verificationStatus == VS.Verified, a.response.summary)
    assert(lines(a)(0).contains(s"$APhrase is 2.33 in window 2015-2019."))
    assert(lines(a)(1).contains("weighted degree (W, collaboration intensity) is 2.333 in window"))
    assert(!a.response.summary.contains("2.3333"))
  }

  test("D-07 Q1: a TEMPORAL difference is verified at the places and as the exact difference") {
    // 2.3333333333333335 - 1.1 (decimal subtraction of the two stored texts) = 1.2333333333333335
    val s = aldaOver(m(W1, a = 1.1), m(W2, a = 2.3333333333333335))
    Vector("1.23", "1.2333333333333335").foreach { d =>
      val ok = compose(s, temporalClaim(s, CM.AverageCoauthorsPerPaper, d))
      assert(ok.response.verificationStatus == VS.Verified, d)
      assert(lines(ok).head.contains(s"$APhrase changed by 1.23 from window 2015-2019"), d)
      assert(!ok.response.summary.contains("1.2333"), d)
    }
    Vector("1.233333333333333", "1.2333333333333336").foreach(d =>
      assert(
        compose(s, temporalClaim(s, CM.AverageCoauthorsPerPaper, d)).response.verificationStatus ==
          VS.Conflicting,
        d
      )
    )
  }

  test("the display is the code-formatted stored value whatever spelling the model wrote") {
    val s = aldaWith(m(a = 2.5, wd = 6.0, bridge = Some(0.25)))
    Vector("2.5", "2.50").foreach { d =>
      val a = compose(s, metricClaim(s, CM.AverageCoauthorsPerPaper, d))
      assert(a.response.verificationStatus == VS.Verified, d)
      assert(lines(a).head.contains(s"$APhrase is 2.50 in window"), d)
    }
    Vector("6", "6.0", "6.00", "6.000").foreach { d =>
      val a = compose(s, metricClaim(s, CM.WeightedDegree, d))
      assert(a.response.verificationStatus == VS.Verified, d)
      assert(lines(a).head.contains("weighted degree (W, collaboration intensity) is 6.000 in"), d)
    }
    Vector("0.25", "0.2500").foreach { d =>
      val a = compose(s, bridgeClaim(s, d))
      assert(lines(a).head.contains(": bridge score 0.2500 in window 2015-2019."), d)
    }
    // five places for a 4-place metric are not a spelling of the shown value
    assert(compose(s, bridgeClaim(s, "0.25000")).response.verificationStatus == VS.Conflicting)
  }

  test("a stored bridge score of 0.04 is not 0.0; a tiny nonzero bridge score is never zero") {
    val s = aldaWith(m(bridge = Some(0.04)))
    assert(compose(s, bridgeClaim(s, "0.0")).response.verificationStatus == VS.Conflicting)
    assert(lines(compose(s, bridgeClaim(s, "0.04"))).head.contains(": bridge score 0.0400 in"))
    // 0.00004 rounds to 0.0000 at 4 places: shown with 3 significant digits instead
    val tiny = aldaWith(m(bridge = Some(0.00004)))
    assert(compose(tiny, bridgeClaim(tiny, "0.0")).response.verificationStatus == VS.Conflicting)
    assert(compose(tiny, bridgeClaim(tiny, "0.0000")).response.verificationStatus == VS.Conflicting)
    val shown = compose(tiny, bridgeClaim(tiny, "0.00004"))
    assert(shown.response.verificationStatus == VS.Verified)
    assert(lines(shown).head.contains(": bridge score 0.00004 in window 2015-2019."))
  }

  // ---------------------------------------------------------------- F1: temporal and ranking

  private def temporalClaim(s: Scn, metric: CM, declared: String) = claim(
    CT.Temporal,
    Vector(collab(s, W1.key), collab(s, W2.key)),
    Some(metric),
    Some(declared),
    Some(W2),
    Vector(Alda),
    baseWindow = Some(W1)
  )

  test("a temporal difference near zero is shown with its significant digits, never as zero") {
    val s = aldaOver(m(W1, a = 2.0), m(W2, a = 2.0004))
    val zero = compose(s, temporalClaim(s, CM.AverageCoauthorsPerPaper, "0.0"))
    assert(zero.response.verificationStatus == VS.Conflicting)
    assert(!zero.response.summary.contains("changed by 0"))
    val ok = compose(s, temporalClaim(s, CM.AverageCoauthorsPerPaper, "0.0004"))
    assert(ok.response.verificationStatus == VS.Verified)
    assert(lines(ok).head.contains(
      s"$APhrase changed by 0.0004 from window 2015-2019 to window 2020-2024 (later minus earlier; derived from two stored values)."
    ))
  }

  test("a temporal difference of long doubles is computed by code and shown at the A places") {
    // stored 1.1 and 2.3333333333333335: the difference is 1.2333333333333335
    val s = aldaOver(m(W1, a = 1.1), m(W2, a = 2.3333333333333335))
    val ok = compose(s, temporalClaim(s, CM.AverageCoauthorsPerPaper, "1.23"))
    assert(ok.response.verificationStatus == VS.Verified)
    assert(lines(ok).head.contains(s"$APhrase changed by 1.23 from window 2015-2019"))
    val coarse = compose(s, temporalClaim(s, CM.AverageCoauthorsPerPaper, "1.2"))
    assert(coarse.response.verificationStatus == VS.Conflicting)
    // an equal pair of stored values: a difference of exactly zero is shown as zero
    val same = aldaOver(m(W1, a = 2.5), m(W2, a = 2.5))
    val zero = compose(same, temporalClaim(same, CM.AverageCoauthorsPerPaper, "0"))
    assert(lines(zero).head.contains(s"$APhrase changed by 0.00 from window"))
  }

  test("a temporal difference of a count is a whole number") {
    val s = aldaOver(m(W1, p = 5), m(W2, p = 8))
    val ok = compose(s, temporalClaim(s, CM.PublicationCount, "3"))
    assert(lines(ok).head.contains("publication count (P) changed by 3 from window"))
    assert(compose(s, temporalClaim(s, CM.PublicationCount, "3.0")).response.verificationStatus ==
      VS.Conflicting)
  }

  private def ranking(first: Double, second: Double): Scn =
    val g = EvidenceFx.graph()
    g.addResearcher(1, "Alda Quorvane", Vector(m(W1, a = second)))
    g.addResearcher(2, "Sered Vask", Vector(m(W1, a = first)))
    g.addResearcher(3, "Tamar Quill", Vector(m(W1, a = 0.5)))
    new Scn(
      Vector(Op.ResearcherRanking),
      Vector(target(
        Op.ResearcherRanking,
        metric = Some(CM.AverageCoauthorsPerPaper),
        limit = Some(3)
      )),
      queryId = scholarchain.rag.TestSupport.queryId("R"),
      graph = g
    )

  test("a ranking row value is the stored value at the places of the ranked metric") {
    val s = ranking(first = 2.3333333333333335, second = 1.0)
    val item = ofKind(s.build, "RANKING").head
    def rank(declared: String) = compose(
      s,
      claim(
        CT.Ranking,
        Vector(item.evidenceId),
        Some(CM.AverageCoauthorsPerPaper),
        Some(declared),
        Win,
        Vector(Sered, Alda),
        positions = Vector(1, 2)
      )
    )
    val ok = rank("2.33")
    assert(ok.response.verificationStatus == VS.Verified, ok.response.summary)
    assert(lines(ok).head.contains(s"; the first value is 2.33"))
    assert(!ok.response.summary.contains("2.3333"))
    // the stored value, not the model's spelling, at the fixed places
    val whole = ranking(first = 3.0, second = 1.0)
    val wi = ofKind(whole.build, "RANKING").head
    val three = compose(
      whole,
      claim(
        CT.Ranking,
        Vector(wi.evidenceId),
        Some(CM.AverageCoauthorsPerPaper),
        Some("3"),
        Win,
        Vector(Sered),
        positions = Vector(1)
      )
    )
    assert(lines(three).head.contains("; the first value is 3.00"))
    Vector("2.3", "2.34", "2.333333333333333").foreach(d =>
      assert(rank(d).response.verificationStatus == VS.Conflicting, d)
    )
    // D-07 Q1: the exact stored copy verifies and is shown code-formatted
    val exact = rank("2.3333333333333335")
    assert(exact.response.verificationStatus == VS.Verified, exact.response.summary)
    assert(lines(exact).head.contains("; the first value is 2.33"))
    assert(!exact.response.summary.contains("2.3333"))
  }

  // ---------------------------------------------------------------- m1: component and community

  private lazy val comp = new Scn(
    Vector(Op.ComponentLookup),
    Vector(target(Op.ComponentLookup, Vector("Alda Quorvane"))),
    queryId = scholarchain.rag.TestSupport.queryId("C"),
    names = Vector("Alda Quorvane")
  )
  private val ComponentId = "cmp:v1:" + "1" * 32
  private val CommunityId = "cmty:v1:" + "2" * 32

  private def componentClaim(declared: String) = claim(
    CT.Component,
    Vector(metricOf(comp.build, "component", Alda, W1.key).evidenceId),
    Some(CM.ConnectedComponent),
    Some(declared),
    Win,
    Vector(Alda)
  )

  test("COMPONENT: the matched key picks the template, an ID or a size") {
    val byId = compose(comp, componentClaim(ComponentId))
    assert(
      lines(
        byId
      ).head.startsWith(s"$AldaName: in connected component $ComponentId in window 2015-2019.")
    )
    val bySize = compose(comp, componentClaim("40"))
    assert(
      lines(
        bySize
      ).head.startsWith(s"$AldaName: in a connected component of size 40 in window 2015-2019.")
    )
    // a size is never shown as an ID
    assert(!bySize.response.summary.contains("in connected component 40"))
    assert(compose(comp, componentClaim("41")).response.verificationStatus == VS.Conflicting)
  }

  test("COMMUNITY: the matched key picks the template, an ID or a size") {
    val s = aldaWith(m())
    val item = metricOf(s.build, "community", Alda, W1.key).evidenceId
    def community(declared: String) = compose(
      s,
      claim(CT.Community, Vector(item), Some(CM.Community), Some(declared), Win, Vector(Alda))
    )
    assert(lines(community(CommunityId)).head.startsWith(
      s"$AldaName: in community $CommunityId in window 2015-2019."
    ))
    assert(lines(community("12")).head.startsWith(
      s"$AldaName: in a community of size 12 in window 2015-2019."
    ))
    assert(!community("12").response.summary.contains("in community 12"))
  }

  test("COMPONENT: a numeric value is the size, because the stored ID is a token") {
    val g = EvidenceFx.graph()
    g.addResearcher(
      1,
      "Alda Quorvane",
      Vector(GraphFake.metrics(W1, componentSize = 7, communitySize = Some(7)))
    )
    val s = new Scn(
      Vector(Op.ComponentLookup),
      Vector(target(Op.ComponentLookup, Vector("Alda Quorvane"))),
      names = Vector("Alda Quorvane"),
      graph = g
    )
    val a = compose(
      s,
      claim(
        CT.Component,
        Vector(metricOf(s.build, "component", Alda, W1.key).evidenceId),
        Some(CM.ConnectedComponent),
        Some("7"),
        Win,
        Vector(Alda)
      )
    )
    assert(lines(a).head.contains("in a connected component of size 7 in window"))
  }
end DecimalDisplaySpec
