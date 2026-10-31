package scholarchain.rag.verify

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{
  AnswerClaim,
  CollaborationMetric,
  EvidenceBundle,
  EvidenceItem,
  EvidenceType,
  VerificationStatus
}
import scholarchain.rag.TestSupport.{evidence, provenance}
import scholarchain.rag.templates.SummaryGoldens
import scholarchain.rag.verify.MetricGuard.{EvidenceClass, Outcome}

/** Metrics come only from graph and metric evidence (D-04 Q2). The vector texts used here are the
  * golden Spark summaries, which DO print the very numbers the claims state (coreness, component
  * size, bridge score, publication count); the guard must still reject a claim that rests on them.
  */
class MetricGuardSpec extends AnyFunSuite:
  private lazy val goldens = SummaryGoldens.load().fold(p => fail(p.mkString("; ")), identity)
  private lazy val aliceText =
    goldens.documents.find(_.entry.name == "profile-alice-early").get.text
  private lazy val pathText = goldens.documents.find(_.entry.name == "path-alice-frank").get.text

  private val M = "metricVersion" -> "metrics-v1"

  // Deterministic evidence (graph and metric stores).
  private val gMetric = evidence("ev:g-metric", EvidenceType.Metric, attributes = Map(M))
  private val gEdge = evidence("ev:g-edge", EvidenceType.CoauthorEdge)
  private val gCommunity = evidence("ev:g-community", EvidenceType.Community)
  private val gPath = evidence(
    "ev:g-path",
    EvidenceType.GraphPath,
    graphPath = Some(Vector("scr:v2:alice", "scr:v2:bob", "scr:v2:frank"))
  )

  // Semantic context: descriptive text that repeats the numbers.
  private lazy val sProfile = evidence("ev:s-profile", EvidenceType.Profile, text = Some(aliceText))
  private lazy val sChunk = evidence("ev:s-chunk", EvidenceType.TextChunk, text = Some(pathText))

  private lazy val bundle = EvidenceBundle(
    "evb:v1:" + "0" * 32,
    "query-1",
    Vector("scr:v2:alice"),
    Vector(gMetric, gEdge, gCommunity, gPath),
    Vector(sProfile, sChunk),
    provenance()
  )

  private def claim(text: String, ids: String*): AnswerClaim =
    AnswerClaim("claim-1", text, ids.toVector, VerificationStatus.Verified, None, provenance())

  private def check(
      text: String,
      ids: Seq[String],
      declared: Set[CollaborationMetric] = Set.empty,
      b: EvidenceBundle = bundle
  ) =
    MetricGuard.check(claim(text, ids*), declared, b)

  test("the vector text really contains the numbers the claims below state") {
    assert(aliceText.contains("Coreness: 2."))
    assert(aliceText.contains("Publications (P): 2."))
    assert(aliceText.contains("of size 5"))
    assert(aliceText.contains("Bridge measure participation-coefficient-v1: 0.000"))
    assert(pathText.contains("of length 2"))
  }

  test(
    "a metric claim supported only by a vector hit is rejected, even when its text has the number"
  ) {
    val cases = Seq(
      "Alice has coreness 2." -> Set(CollaborationMetric.KCore),
      "Alice has 2 publications (P) in 2020-2021." -> Set(CollaborationMetric.PublicationCount),
      "Alice is in a connected component of size 5." -> Set(CollaborationMetric.ConnectedComponent),
      "Alice's bridge score is 0.000." -> Set(CollaborationMetric.Bridge),
      "The shortest path from Alice to Frank has length 2." -> Set(
        CollaborationMetric.ShortestPath
      ),
      "Alice has 2 distinct coauthors (C)." -> Set(CollaborationMetric.DistinctCoauthorCount),
      "Alice is in a community of size 3." -> Set(CollaborationMetric.Community)
    )
    cases.foreach { (text, metrics) =>
      val c = claim(text, "ev:s-profile", "ev:s-chunk")
      MetricGuard.check(c, Set.empty, bundle) match
        case Outcome.Rejected(unsupported, semantic, unknown, reason) =>
          assert(metrics.subsetOf(unsupported.toSet), text)
          assert(semantic == Vector("ev:s-profile", "ev:s-chunk") && unknown.isEmpty, text)
          assert(reason.contains("never evidence for an exact metric"))
        case other => fail(s"$text -> $other")
      val enforced = MetricGuard.enforce(c, Set.empty, bundle)
      assert(enforced.verificationStatus == VerificationStatus.Unsupported, text)
      assert(enforced.uncertainty.exists(_.contains("no graph or metric evidence")), text)
      assert(enforced.evidenceIds == c.evidenceIds && enforced.text == c.text)
    }
  }

  test("the same claims are accepted when graph or metric evidence supports them") {
    val ok = Seq(
      ("Alice has coreness 2.", "ev:g-metric", CollaborationMetric.KCore),
      ("Alice has 2 publications (P).", "ev:g-metric", CollaborationMetric.PublicationCount),
      (
        "Alice has 2 distinct coauthors (C).",
        "ev:g-edge",
        CollaborationMetric.DistinctCoauthorCount
      ),
      (
        "Alice is in a connected component of size 5.",
        "ev:g-community",
        CollaborationMetric.ConnectedComponent
      ),
      ("Alice's bridge score is 0.000.", "ev:g-metric", CollaborationMetric.Bridge),
      ("Alice is in a community of size 3.", "ev:g-community", CollaborationMetric.Community),
      (
        "The shortest path from Alice to Frank has length 2.",
        "ev:g-path",
        CollaborationMetric.ShortestPath
      )
    )
    ok.foreach { (text, id, metric) =>
      MetricGuard.check(claim(text, id), Set.empty, bundle) match
        case Outcome.Accepted(sup) => assert(sup(metric) == Vector(id), text)
        case other => fail(s"$text -> $other")
      val c = claim(text, id)
      assert(MetricGuard.enforce(c, Set.empty, bundle) == c, text)
    }
  }

  test("mixed support: the graph item carries the claim, the vector item is not counted") {
    check("Alice has coreness 2.", Seq("ev:s-profile", "ev:g-metric")) match
      case Outcome.Accepted(sup) =>
        assert(sup == Map(CollaborationMetric.KCore -> Vector("ev:g-metric")))
      case other => fail(other.toString)
  }

  test("a fabricated evidence ID supports nothing and is reported") {
    check("Alice has coreness 2.", Seq("ev:made-up")) match
      case Outcome.Rejected(_, semantic, unknown, _) =>
        assert(unknown == Vector("ev:made-up") && semantic.isEmpty)
      case other => fail(other.toString)
    assert(check("Alice has coreness 2.", Seq.empty).isInstanceOf[Outcome.Rejected])
  }

  test("every metric needs its own support: a count does not support a component claim") {
    check(
      "Alice has 3 coauthors and is in the largest connected component.",
      Seq("ev:g-edge")
    ) match
      case Outcome.Rejected(unsupported, _, _, _) =>
        assert(unsupported == Vector(CollaborationMetric.ConnectedComponent))
      case other => fail(other.toString)
  }

  test("the type must fit the metric, and the metric version, run ID and path must be present") {
    // A metric item cannot support a path; a path item cannot support coreness.
    assert(check(
      "The shortest path has length 2.",
      Seq("ev:g-metric")
    ).isInstanceOf[Outcome.Rejected])
    assert(check("Alice has coreness 2.", Seq("ev:g-path")).isInstanceOf[Outcome.Rejected])
    val noVersion = evidence("ev:g-nov", EvidenceType.Metric)
    val blankRun = evidence("ev:g-run", EvidenceType.Metric, attributes = Map(M), runId = " ")
    val emptyPath = evidence("ev:g-empty", EvidenceType.GraphPath, graphPath = Some(Vector.empty))
    val noPath = evidence("ev:g-nopath", EvidenceType.GraphPath)
    val b = bundle.copy(graphEvidence =
      bundle.graphEvidence ++ Vector(noVersion, blankRun, emptyPath, noPath)
    )
    Seq("ev:g-nov", "ev:g-run").foreach(id =>
      assert(check("Alice has coreness 2.", Seq(id), b = b).isInstanceOf[Outcome.Rejected], id)
    )
    Seq("ev:g-empty", "ev:g-nopath").foreach(id =>
      assert(
        check("The shortest path has length 2.", Seq(id), b = b).isInstanceOf[Outcome.Rejected],
        id
      )
    )
    assert(MetricGuard.classify(b, "ev:g-nov", CollaborationMetric.KCore) == EvidenceClass.Unfit)
  }

  test(
    "placement cannot launder evidence: semantic items in the graph list, same ID in both lists"
  ) {
    val laundered = bundle.copy(graphEvidence = bundle.graphEvidence :+ sProfile)
    assert(check(
      "Alice has coreness 2.",
      Seq("ev:s-profile"),
      b = laundered
    ).isInstanceOf[Outcome.Rejected])
    assert(MetricGuard.separationViolations(
      laundered
    ).exists(_.contains("semantic evidence ev:s-profile")))
    // A deterministic item filed under semantic context does not count either.
    val moved = bundle.copy(
      graphEvidence = bundle.graphEvidence.filterNot(_.evidenceId == "ev:g-metric"),
      semanticContext = bundle.semanticContext :+ gMetric
    )
    assert(check(
      "Alice has coreness 2.",
      Seq("ev:g-metric"),
      b = moved
    ).isInstanceOf[Outcome.Rejected])
    assert(MetricGuard.separationViolations(
      moved
    ).exists(_.contains("deterministic evidence ev:g-metric")))
    // The same ID in both lists is treated as semantic.
    val both = bundle.copy(semanticContext = bundle.semanticContext :+ gMetric)
    assert(check(
      "Alice has coreness 2.",
      Seq("ev:g-metric"),
      b = both
    ).isInstanceOf[Outcome.Rejected])
    assert(MetricGuard.separationViolations(both).exists(_.contains("both")))
    assert(MetricGuard.separationViolations(bundle).isEmpty)
  }

  test(
    "a claim cannot avoid the rule by leaving its metric undeclared or by omitting the keyword"
  ) {
    // Declared metric, no keyword in the text.
    val text = "Alice sits at the 2-shell."
    assert(MetricClaimDetector.detect(text).isEmpty)
    assert(check(text, Seq("ev:s-profile")).isInstanceOf[Outcome.NotAMetricClaim.type])
    assert(
      check(
        text,
        Seq("ev:s-profile"),
        Set(CollaborationMetric.KCore)
      ).isInstanceOf[Outcome.Rejected]
    )
    assert(
      check(text, Seq("ev:g-metric"), Set(CollaborationMetric.KCore)).isInstanceOf[Outcome.Accepted]
    )
  }

  test("a claim that states no metric is left alone") {
    val c = claim("Alice works on streaming and graph mining.", "ev:s-profile")
    assert(MetricGuard.check(c, Set.empty, bundle) == Outcome.NotAMetricClaim)
    assert(MetricGuard.enforce(c, Set.empty, bundle) == c)
  }

  test(
    "enforce never upgrades: an unsupported claim stays unsupported, a verified one stays as given"
  ) {
    val c = claim("Alice has coreness 2.", "ev:g-metric").copy(
      verificationStatus = VerificationStatus.Conflicting,
      uncertainty = Some("sources disagree")
    )
    assert(MetricGuard.enforce(c, Set.empty, bundle) == c)
    val r = claim("Alice has coreness 2.", "ev:s-profile")
      .copy(verificationStatus = VerificationStatus.PartiallySupported)
    assert(MetricGuard.enforce(
      r,
      Set.empty,
      bundle
    ).verificationStatus == VerificationStatus.Unsupported)
  }

  test("for every metric and every semantic evidence type, semantic-only support is rejected") {
    val semanticTypes = EvidenceType.values.filter(_.isSemantic)
    assert(semanticTypes.nonEmpty)
    CollaborationMetric.values.foreach { m =>
      semanticTypes.foreach { t =>
        val item = evidence(s"ev:sem-${t.wire}", t, text = Some(aliceText))
        val b = bundle.copy(semanticContext = Vector(item))
        val out = MetricGuard.check(claim("neutral wording", item.evidenceId), Set(m), b)
        assert(out.isInstanceOf[Outcome.Rejected], s"$m with ${t.wire}")
      }
      // Some deterministic evidence type fits each metric, so the rule is satisfiable.
      assert(
        MetricGuard.acceptedTypes(m).nonEmpty && MetricGuard.acceptedTypes(m).forall(!_.isSemantic)
      )
    }
  }

  test("the detector is conservative: structural terms alone, counts only with a number") {
    import CollaborationMetric as CM
    val cases: Seq[(String, Set[CM])] = Seq(
      "Alice is a bridge between two communities." -> Set(CM.Bridge, CM.Community),
      "They are in the same connected component." -> Set(CM.ConnectedComponent),
      "Alice and Bob are two hops apart." -> Set(CM.ShortestPath),
      "Alice has a k-core value of 2." -> Set(CM.KCore),
      "Alice published 7 papers." -> Set(CM.PublicationCount),
      "Alice published many papers." -> Set.empty,
      "Alice's weighted degree is 4." -> Set(CM.WeightedDegree),
      "The average is 1.5 coauthors per paper." ->
        Set(CM.AverageCoauthorsPerPaper, CM.DistinctCoauthorCount, CM.PublicationCount),
      "She works on community detection." -> Set.empty,
      "" -> Set.empty
    )
    cases.foreach((text, want) => assert(MetricClaimDetector.detect(text) == want, text))
    assert(MetricClaimDetector.detect(null).isEmpty)
  }

  test("evidence items are only read by class: removing the vector text changes nothing") {
    val bare: EvidenceItem = sProfile.copy(text = None, textHash = None)
    val b = bundle.copy(semanticContext = Vector(bare))
    assert(check(
      "Alice has coreness 2.",
      Seq("ev:s-profile"),
      b = b
    ).isInstanceOf[Outcome.Rejected])
  }
end MetricGuardSpec
