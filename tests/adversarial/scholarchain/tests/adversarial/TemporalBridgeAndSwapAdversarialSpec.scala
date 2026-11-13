package scholarchain.tests.adversarial

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.VerificationStatus
import scholarchain.rag.pipeline.PipelineResult
import scholarchain.storage.neptune.read.*
import scholarchain.tests.support.{
  ClaimScript,
  DelegatingPort,
  Descriptors,
  Outcome,
  Phase9Benchmark,
  Phase9Graph,
  Phase9Pipeline
}

/** Phase 15 decision D-02 (test-engineer t7). Results are labelled FIXTURE: the stored values are
  * set at the read-port boundary of the in-memory Phase 9 graph, the way a Spark run would have
  * stored them; there is no REAL-DATA run and no AWS call.
  *
  *   - item 1: a temporal BRIDGE (and one K_CORE) claim through the full pipeline: the difference
  *     of the two windows' Structure items is VERIFIED and shown; a wrong difference is CONFLICTING
  *     and not displayed; a claim citing another researcher's Structure items is not VERIFIED;
  *   - item 2: a COMPONENT claim citing a COMMUNITY item and a COMMUNITY claim citing a COMPONENT
  *     item are not VERIFIED (EVIDENCE_TYPE_MISFIT), with the correct pairings as positive
  *     controls.
  *
  * The expected numbers are written by hand: bridge 0.25 -> 0.7125 is a difference of 0.4625 (the
  * bridge score is compared and shown at 4 places), coreness 2 -> 5 is a difference of 3.
  */
class TemporalBridgeAndSwapAdversarialSpec extends AnyFunSuite:

  private val W1 = "2020-2021"
  private val W2 = "2022-2023"
  private val alice = Descriptors.person("alice")
  private val carla = Descriptors.person("carla")
  private def whoA: String = s"${Phase9Graph.displayName("alice")} ($alice)"
  private def entry(id: String) = Phase9Benchmark.entries.find(_.id == id).get

  private def answered(o: Outcome): PipelineResult.Answered = o.result match
    case a: PipelineResult.Answered => a
    case other => fail(s"expected an answer, got $other")

  private def itemId(o: Outcome, descriptor: String): String =
    val want = Descriptors.expected(descriptor)
    o.bundle.get.graphEvidence.filter(i =>
      Descriptors.matches(want, Descriptors.ofItem(i))
    ).map(_.evidenceId) match
      case Vector(one) => one
      case other => fail(s"expected one item for $descriptor, got $other")

  private def lines(a: PipelineResult.Answered): Vector[String] =
    a.answer.summary.split("\n").toVector.filter(_.nonEmpty)

  private def run(
      queryId: String,
      claims: Vector[ujson.Value],
      port: GraphReadPort => GraphReadPort = identity,
      planner: Option[ujson.Value] = None,
      question: Option[String] = None
  ): Outcome =
    val e = entry("T01")
    val base = Phase9Benchmark.spec(e).copy(
      queryId = queryId,
      claims = view => view.fold(Vector.empty[ujson.Obj])(v => claims.map(ClaimScript.claim(_, v))),
      env = e.runtimeEnv,
      portWrap = port
    )
    Phase9Pipeline.run(
      base.copy(
        plannerReply = planner.fold(base.plannerReply)(ujson.write(_)),
        question = question.getOrElse(base.question)
      )
    )

  /** Alice's stored bridge score and coreness: 0.25 and 2 in W1, 0.7125 and 5 in W2. */
  private def structurePort(inner: GraphReadPort): GraphReadPort =
    new DelegatingPort(inner):
      override def researcher(q: ResearcherLookup) =
        super.researcher(q).map(_.map(v =>
          if v.researcherId == alice then
            v.copy(metrics =
              v.metrics.map(m =>
                if m.window.key == W1 then m.copy(bridgeScore = Some(0.25), coreness = Some(2L))
                else if m.window.key == W2 then
                  m.copy(bridgeScore = Some(0.7125), coreness = Some(5L))
                else m
              )
            )
          else v
        ))

  private def temporal(
      metric: String,
      value: String,
      who: String = "alice",
      cited: String = "alice"
  ): ujson.Value =
    ujson.Obj(
      "type" -> "TEMPORAL",
      "cite" -> ujson.Arr(s"m|structure|$cited|$W1", s"m|structure|$cited|$W2"),
      "metric" -> metric,
      "value" -> value,
      "who" -> ujson.Arr(who),
      "window" -> W2,
      "baseWindow" -> W1
    )

  // ================================================================== item 1: temporal BRIDGE / K_CORE

  private lazy val plannerBothPeople: ujson.Value = ujson.Obj(
    "schemaVersion" -> "query-planner-output-v2",
    "operations" -> ujson.Arr("TEMPORAL_COMPARISON"),
    "researcherNames" -> ujson.Arr("Alice Arden", "Carla Cobb"),
    "rankingMetric" -> ujson.Null,
    "resultLimit" -> ujson.Null,
    "windows" -> ujson.Arr(W1, W2),
    "topics" -> ujson.Arr(),
    "institutions" -> ujson.Arr(),
    "venues" -> ujson.Arr()
  )

  // claim order is the order below (all temporalClaims)
  private lazy val tRun: Outcome = run(
    "q-t7-temporal",
    Vector(
      temporal("BRIDGE", "0.4625"), // 0 verified
      temporal("BRIDGE", "0.4626"), // 1 one unit in the 4th place
      temporal("BRIDGE", "-0.4625"), // 2 the wrong sign
      temporal("BRIDGE", "0.46"), // 3 a rounding the 4-place rule does not accept
      temporal("BRIDGE", "0.7125"), // 4 the later value, not the difference
      temporal("K_CORE", "3"), // 5 verified
      temporal("K_CORE", "2"), // 6 wrong
      temporal("K_CORE", "3.0"), // 7 an integer metric has no decimal form
      temporal("BRIDGE", "0.4625", who = "alice", cited = "carla") // 8 another researcher's items
    ),
    port = structurePort,
    planner = Some(plannerBothPeople),
    question = Some(
      "Who became a bridge between 2020 and 2021 and 2022 and 2023: Alice Arden or Carla Cobb?"
    )
  )

  private def verdict(i: Int) = answered(tRun).verification.get.verdicts(i)

  test(
    "FIXTURE t7 non-vacuity: the two Structure items carry the stored bridge score and coreness"
  ) {
    val o = tRun
    def attr(w: String, k: String) = o.bundle.get.graphEvidence.find(i =>
      Descriptors.ofItem(i) == Descriptors.expected(s"m|structure|alice|$w")
    ).get.attributes(k)
    assert(attr(W1, "bridgeScore") == "0.25", attr(W1, "bridgeScore"))
    assert(attr(W2, "bridgeScore") == "0.7125", attr(W2, "bridgeScore"))
    assert(attr(W1, "coreness") == "2" && attr(W2, "coreness") == "5")
    // the claims reached the verifier as scripted
    assert(verdict(0).claim.metric.map(_.wire) == Some("BRIDGE"))
    assert(verdict(5).claim.metric.map(_.wire) == Some("K_CORE"))
  }

  test(
    "FIXTURE t7: a temporal BRIDGE difference 0.4625 is VERIFIED, derived, and shown at 4 places"
  ) {
    val o = tRun
    val a = answered(o)
    val v = verdict(0)
    assert(v.status == VerificationStatus.Verified, s"${v.status} ${v.findings}")
    assert(v.findings.exists(_.code == "DERIVED_DIFFERENCE"), v.findings.toString)
    val ids = Vector(W1, W2).map(w => itemId(o, s"m|structure|alice|$w"))
    assert(v.claim.evidenceIds.toSet == ids.toSet)
    val line =
      s"$whoA: bridge score changed by 0.4625 from window $W1 to window $W2 (later minus earlier; derived from two stored values). [evidence: ${ids.mkString(", ")}]"
    assert(lines(a).count(_ == line) == 1, s"missing: $line\n${a.answer.summary}")
  }

  Vector(
    1 -> "0.4626",
    2 -> "-0.4625",
    3 -> "0.46",
    4 -> "0.7125"
  ).foreach { (i, declared) =>
    test(
      s"FIXTURE t7: a temporal BRIDGE difference declared '$declared' is CONFLICTING and not displayed"
    ) {
      val a = answered(tRun)
      val v = verdict(i)
      assert(v.status == VerificationStatus.Conflicting, s"${v.status} ${v.findings}")
      assert(v.codes.contains("VALUE_MISMATCH"), v.findings.toString)
      assert(
        lines(a).count(_ ==
          s"Withheld, not stated as fact: claim ${i + 1} (TEMPORAL) is CONFLICTING (rules: VALUE_MISMATCH).") == 1,
        a.answer.summary
      )
      assert(
        !lines(a).exists(l =>
          l.contains(s"changed by $declared from") && !l.startsWith("Withheld")
        ),
        a.answer.summary
      )
      assert(
        a.answer.claims.find(_.claimId == s"claim-${i + 1}").get.text.startsWith("Claim withheld")
      )
    }
  }

  test("FIXTURE t7: a temporal K_CORE difference 3 is VERIFIED and shown as a whole number") {
    val o = tRun
    val a = answered(o)
    val v = verdict(5)
    assert(v.status == VerificationStatus.Verified, s"${v.status} ${v.findings}")
    assert(v.findings.exists(_.code == "DERIVED_DIFFERENCE"), v.findings.toString)
    val ids = Vector(W1, W2).map(w => itemId(o, s"m|structure|alice|$w"))
    val line =
      s"$whoA: k-core coreness changed by 3 from window $W1 to window $W2 (later minus earlier; derived from two stored values). [evidence: ${ids.mkString(", ")}]"
    assert(lines(a).count(_ == line) == 1, s"missing: $line\n${a.answer.summary}")
  }

  Vector(6 -> "2", 7 -> "3.0").foreach { (i, declared) =>
    test(
      s"FIXTURE t7: a temporal K_CORE difference declared '$declared' is CONFLICTING and not displayed"
    ) {
      val a = answered(tRun)
      val v = verdict(i)
      assert(v.status == VerificationStatus.Conflicting, s"${v.status} ${v.findings}")
      assert(v.codes.contains("VALUE_MISMATCH"), v.findings.toString)
      assert(
        !lines(a).exists(l =>
          l.contains(s"k-core coreness changed by $declared from") && !l.startsWith("Withheld")
        ),
        a.answer.summary
      )
    }
  }

  test(
    "FIXTURE t7 adversarial: a temporal BRIDGE claim citing another researcher's Structure items is not VERIFIED"
  ) {
    val o = tRun
    val a = answered(o)
    val v = verdict(8)
    assert(v.claim.researcherIds == Vector(alice), v.claim.toString)
    val cited = Vector(W1, W2).map(w => itemId(o, s"m|structure|carla|$w")).toSet
    assert(v.claim.evidenceIds.toSet == cited, v.claim.evidenceIds.toString)
    assert(v.status != VerificationStatus.Verified, s"${v.status} ${v.findings}")
    assert(v.codes.contains("TEMPORAL_NEEDS_TWO_WINDOWS"), v.findings.toString)
    // no line states a bridge change for Alice from Carla's items
    assert(
      !lines(a).exists(l =>
        l.startsWith(whoA) && l.contains("bridge score changed by") &&
          cited.exists(l.contains)
      ),
      a.answer.summary
    )
    assert(carla != alice)
  }

  test("FIXTURE t7: the whole temporal answer passes the groundedness rules") {
    val problems = Phase9Benchmark.groundednessProblems(answered(tRun))
    assert(problems.isEmpty, problems.mkString("\n"))
  }

  // ================================================================== item 2: component / community swap

  private def implied(typ: String, metric: String, cite: String, v: String) = ujson.Obj(
    "type" -> typ,
    "cite" -> ujson.Arr(cite),
    "metric" -> metric,
    "value" -> v,
    "who" -> ujson.Arr("alice"),
    "window" -> W1
  )

  // decoder order: componentClaims (0, 1) then communityClaims (2, 3). Both sizes are 5 in W1
  // (fixture graph), so only the evidence type can keep the swapped claims from verifying.
  private lazy val swapRun: Outcome = run(
    "q-t7-swap",
    Vector(
      implied("COMPONENT", "CONNECTED_COMPONENT", s"m|component|alice|$W1", "5"), // 0 control
      implied("COMPONENT", "CONNECTED_COMPONENT", s"m|community|alice|$W1", "5"), // 1 swap
      implied("COMMUNITY", "COMMUNITY", s"m|community|alice|$W1", "5"), // 2 control
      implied("COMMUNITY", "COMMUNITY", s"m|component|alice|$W1", "5") // 3 swap
    )
  )

  private def swapVerdict(i: Int) = answered(swapRun).verification.get.verdicts(i)

  test("FIXTURE t7 non-vacuity: both stored sizes in W1 are 5, so a swap would match by value") {
    val o = swapRun
    def attr(d: String, k: String) = o.bundle.get.graphEvidence.find(i =>
      Descriptors.ofItem(i) == Descriptors.expected(d)
    ).get.attributes(k)
    assert(attr(s"m|component|alice|$W1", "componentSize") == "5")
    assert(attr(s"m|community|alice|$W1", "communitySize") == "5")
    assert(swapVerdict(1).claim.evidenceIds == Vector(itemId(o, s"m|community|alice|$W1")))
    assert(swapVerdict(3).claim.evidenceIds == Vector(itemId(o, s"m|component|alice|$W1")))
  }

  test(
    "FIXTURE t7 control: COMPONENT citing a COMPONENT item and COMMUNITY citing a COMMUNITY item are VERIFIED"
  ) {
    val o = swapRun
    val a = answered(o)
    assert(swapVerdict(0).status == VerificationStatus.Verified, swapVerdict(0).findings.toString)
    assert(swapVerdict(2).status == VerificationStatus.Verified, swapVerdict(2).findings.toString)
    val cmp = itemId(o, s"m|component|alice|$W1")
    val com = itemId(o, s"m|community|alice|$W1")
    assert(
      lines(
        a
      ).contains(s"$whoA: in a connected component of size 5 in window $W1. [evidence: $cmp]")
    )
    assert(lines(a).contains(s"$whoA: in a community of size 5 in window $W1. [evidence: $com]"))
  }

  test(
    "FIXTURE t7: a COMPONENT claim citing a COMMUNITY evidence item is not VERIFIED (EVIDENCE_TYPE_MISFIT)"
  ) {
    val o = swapRun
    val a = answered(o)
    val v = swapVerdict(1)
    assert(v.status != VerificationStatus.Verified, s"${v.status} ${v.findings}")
    assert(v.codes == Vector("EVIDENCE_TYPE_MISFIT"), v.findings.toString)
    assert(
      lines(a).exists(_.startsWith("Withheld, not stated as fact: claim 2 (COMPONENT)")),
      a.answer.summary
    )
    val com = itemId(o, s"m|community|alice|$W1")
    assert(
      !lines(a).exists(l => l.contains("connected component") && l.contains(s"[evidence: $com]")),
      a.answer.summary
    )
  }

  test(
    "FIXTURE t7: a COMMUNITY claim citing a COMPONENT evidence item is not VERIFIED (EVIDENCE_TYPE_MISFIT)"
  ) {
    val o = swapRun
    val a = answered(o)
    val v = swapVerdict(3)
    assert(v.status != VerificationStatus.Verified, s"${v.status} ${v.findings}")
    assert(v.codes == Vector("EVIDENCE_TYPE_MISFIT"), v.findings.toString)
    assert(
      lines(a).exists(_.startsWith("Withheld, not stated as fact: claim 4 (COMMUNITY)")),
      a.answer.summary
    )
    val cmp = itemId(o, s"m|component|alice|$W1")
    assert(
      !lines(a).exists(l => l.contains("in a community") && l.contains(s"[evidence: $cmp]")),
      a.answer.summary
    )
  }

  test("FIXTURE t7: the whole swap answer passes the groundedness rules") {
    val problems = Phase9Benchmark.groundednessProblems(answered(swapRun))
    assert(problems.isEmpty, problems.mkString("\n"))
  }
end TemporalBridgeAndSwapAdversarialSpec
