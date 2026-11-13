package scholarchain.rag.pipeline

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{
  CollaborationMetric as CM,
  QueryOperation as Op,
  VerificationStatus as VS,
  YearWindow
}
import scholarchain.rag.answer.AnswerFx.*
import scholarchain.rag.answer.{ClaimType as CT, SynthClaim}
import scholarchain.rag.evidence.EvidenceFx
import scholarchain.rag.evidence.EvidenceFx.{Alda, Sered, W1}
import scholarchain.rag.graph.GraphFake
import scholarchain.rag.pipeline.PromptReading.*
import scholarchain.rag.plan.PlannerTestSupport.{reply as planReply, target as planTarget}
import scholarchain.rag.verify.ClaimVerifier
import scholarchain.storage.neptune.read.WindowMetricsView

/** Decision D-02 (FIXTURE tests): a temporal claim may name the bridge score (and the coreness),
  * because the spec requires showing which researchers became bridges over time. The difference is
  * computed by code from the two stored values at the metric's fixed places (D-06); the model's
  * number is only checked against it.
  */
class TemporalBridgeSpec extends AnyFunSuite:

  private def m(w: YearWindow, bridge: Option[Double], core: Option[Long]): WindowMetricsView =
    GraphFake.metrics(w, bridge = bridge, coreness = core)

  /** Alda over the two stored windows: bridge 0.25 -> 0.7125 (difference 0.4625), coreness 3 -> 5.
    */
  private def over(
      b1: Option[Double] = Some(0.25),
      b2: Option[Double] = Some(0.7125),
      c1: Option[Long] = Some(3),
      c2: Option[Long] = Some(5)
  ): GraphFake =
    val g = EvidenceFx.graph()
    g.addResearcher(1, "Alda Quorvane", Vector(m(W1, b1, c1), m(W2, b2, c2)))
    g

  private def scn(g: GraphFake): Scn = new Scn(
    Vector(Op.TemporalComparison),
    Vector(target(Op.TemporalComparison, Vector("Alda Quorvane"))),
    queryId = scholarchain.rag.TestSupport.queryId("T"),
    names = Vector("Alda Quorvane"),
    windows = Vector(W1, W2),
    graph = g
  )

  private def structure(s: Scn, w: YearWindow) =
    metricOf(s.build, "structure", Alda, w.key).evidenceId

  private def temporal(
      s: Scn,
      metric: CM,
      value: String,
      ids: Option[Vector[String]] = None
  ): SynthClaim = claim(
    CT.Temporal,
    ids.getOrElse(Vector(structure(s, W1), structure(s, W2))),
    Some(metric),
    Some(value),
    Some(W2),
    Vector(Alda),
    baseWindow = Some(W1)
  )

  private def verify(s: Scn, c: SynthClaim) = new ClaimVerifier(s.bundle).verifyOne(0, c)

  // ---------------------------------------------------------------- verifier

  test("FIXTURE: a temporal BRIDGE claim with the code-computed difference is VERIFIED and shown") {
    val s = scn(over())
    val v = verify(s, temporal(s, CM.Bridge, "0.4625"))
    assert(v.status == VS.Verified, v.findings.toString)
    assert(v.findings.exists(_.code == "DERIVED_DIFFERENCE"))
    assert(v.shown.map(_.text).contains("0.4625"))
    // the stored values are not rounded to fewer places than the metric's: 4 places, not 2
    assert(verify(s, temporal(s, CM.Bridge, "0.46")).status == VS.Conflicting)
  }

  test("FIXTURE: a falling bridge score is a negative difference at 4 places") {
    val s = scn(over(b1 = Some(0.7125), b2 = Some(0.25)))
    assert(verify(s, temporal(s, CM.Bridge, "-0.4625")).status == VS.Verified)
    assert(verify(s, temporal(s, CM.Bridge, "0.4625")).status == VS.Conflicting)
  }

  test("FIXTURE: a wrong bridge difference is CONFLICTING (VALUE_MISMATCH), never shown") {
    val s = scn(over())
    Vector("0.5", "0.4626", "0", "0.7125", "-0.4625").foreach { d =>
      val v = verify(s, temporal(s, CM.Bridge, d))
      assert(v.status == VS.Conflicting && v.codes.contains("VALUE_MISMATCH"), d)
      assert(v.shown.isEmpty, d)
    }
  }

  test("FIXTURE: one window only is TEMPORAL_NEEDS_TWO_WINDOWS") {
    val s = scn(over())
    val one = temporal(s, CM.Bridge, "0.4625", Some(Vector(structure(s, W1))))
    val v = verify(s, one)
    assert(v.status != VS.Verified && v.codes.contains("TEMPORAL_NEEDS_TWO_WINDOWS"))
    // the collaboration items state no bridge score: they are not two bridge windows either
    val wrongGroup = temporal(
      s,
      CM.Bridge,
      "0.4625",
      Some(Vector(
        metricOf(s.build, "collaboration", Alda, W1.key).evidenceId,
        metricOf(s.build, "collaboration", Alda, W2.key).evidenceId
      ))
    )
    assert(verify(s, wrongGroup).codes.contains("TEMPORAL_NEEDS_TWO_WINDOWS"))
  }

  test("FIXTURE: a window not computed (NULL bridge score) in one window cannot be differenced") {
    val s = scn(over(b2 = None))
    val v = verify(s, temporal(s, CM.Bridge, "0.4625"))
    assert(v.status != VS.Verified && v.codes.contains("TEMPORAL_NEEDS_TWO_WINDOWS"))
  }

  test("FIXTURE: swapped windows are a WINDOW_MISMATCH") {
    val s = scn(over())
    val swapped = temporal(s, CM.Bridge, "0.4625").copy(window = Some(W1), baseWindow = Some(W2))
    val v = verify(s, swapped)
    assert(v.status == VS.Conflicting && v.codes == Vector("WINDOW_MISMATCH"))
    assert(verify(s, temporal(s, CM.Bridge, "0.4625").copy(baseWindow = None)).codes
      .contains("MISSING_DECLARATION"))
  }

  test("FIXTURE: another researcher's bridge items do not back the declared researcher") {
    val s = scn(over())
    val v = verify(s, temporal(s, CM.Bridge, "0.4625").copy(researcherIds = Vector(Sered)))
    assert(v.status != VS.Verified)
  }

  test("FIXTURE: a temporal claim carries no metric version (slot rule unchanged)") {
    val s = scn(over())
    val v =
      verify(s, temporal(s, CM.Bridge, "0.4625").copy(metricVersion = Some("metrics-test-v1")))
    assert(v.status == VS.Unsupported && v.codes.contains("DECLARATION_INCONSISTENT"))
  }

  test("FIXTURE: K_CORE follows the same path with a whole-number difference") {
    val s = scn(over())
    val ok = verify(s, temporal(s, CM.KCore, "2"))
    assert(ok.status == VS.Verified, ok.findings.toString)
    Vector("3", "2.0", "-2", "5").foreach(d =>
      assert(verify(s, temporal(s, CM.KCore, d)).status == VS.Conflicting, d)
    )
  }

  test("FIXTURE: a component or community is still not a temporal metric") {
    val s = scn(over())
    Vector(CM.ConnectedComponent, CM.Community, CM.ShortestPath).foreach { metric =>
      val v = verify(s, temporal(s, metric, "1"))
      assert(
        v.status == VS.Unsupported && v.codes.contains("DECLARATION_INCONSISTENT"),
        metric.wire
      )
    }
  }

  // ---------------------------------------------------------------- pipeline

  private val QBridge =
    "Which researchers became bridges between 2015-2019 and 2020-2024? Alda Quorvane?"
  private val bridgePlan = planReply(
    Seq("TEMPORAL_COMPARISON"),
    Seq(planTarget("TEMPORAL_COMPARISON", Seq("Alda Quorvane"))),
    Seq("Alda Quorvane"),
    windows = Seq((2015, 2019), (2020, 2024))
  )
  private val Early = Some((2015, 2019))
  private val Late = Some((2020, 2024))

  private def run(value: String, g: GraphFake = over()) =
    val rig = new Rig(
      QBridge,
      bridgePlan,
      req =>
        val l = graphLines(req.prompt)
        jreply(
          jclaim(
            "TEMPORAL",
            Vector(
              metricId(l, "structure", Alda, 2015),
              metricId(l, "structure", Alda, 2020)
            ),
            Some("BRIDGE"),
            Some(value),
            Late,
            Vector(Alda),
            baseWindow = Early
          )
        )
      ,
      graph = g
    )
    rig.pipeline.run(rig.request()) match
      case a: PipelineResult.Answered => a
      case other => fail(other.toString)

  test(
    "FIXTURE: pipeline - 'who became a bridge' is answered with a verified temporal BRIDGE claim"
  ) {
    val a = run("0.4625")
    val claim = a.answer.claims.find(_.claimId.startsWith("claim-")).get
    assert(claim.verificationStatus == VS.Verified, a.answer.summary)
    assert(claim.evidenceIds.size == 2 && claim.evidenceIds.distinct.size == 2)
    assert(a.answer.summary.contains(
      "bridge score changed by 0.4625 from window 2015-2019 to window 2020-2024"
    ))
    assert(claim.evidenceIds.forall(id => a.answer.summary.contains(id)), a.answer.summary)
    assert(a.answer.summary.contains("later minus earlier; derived from two stored values"))
    assert(a.answer.summary.contains("Note: a bridge score is a stored measure"))
  }

  test("FIXTURE: pipeline - a wrong bridge difference is withheld, the number is not displayed") {
    val a = run("0.9")
    val claim = a.answer.claims.find(_.claimId.startsWith("claim-")).get
    assert(claim.verificationStatus == VS.Conflicting)
    assert(!a.answer.summary.contains("changed by 0.9"))
    assert(!a.answer.summary.contains("changed by 0.4625"))
    assert(a.answer.summary.contains("VALUE_MISMATCH"))
  }
end TemporalBridgeSpec
