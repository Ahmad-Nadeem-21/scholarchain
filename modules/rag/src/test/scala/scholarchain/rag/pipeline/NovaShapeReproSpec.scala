package scholarchain.rag.pipeline

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{VerificationStatus as VS, YearWindow}
import scholarchain.core.modelcall.LlmRequest
import scholarchain.rag.TestSupport
import scholarchain.rag.graph.GraphFake
import scholarchain.rag.pipeline.PromptReading.*
import scholarchain.rag.resolve.FakeGraph

/** D-07 (phase 15, work order rag-r1): the model replies that failed on Nova 2 Lite in spike
  * attempt 6, replayed through the whole pipeline.
  *
  * FIXTURE. The Nova replies below are RECONSTRUCTED from the logged failure shapes
  * (`typeReturnedByPath`: `$.targets` returned as a string; `planInvalidByPathCode`; and
  * `$.claims[n]:required` for claims that carried only a few of their ~15 required fields). The
  * spike stored no reply text, so no reply here is a verbatim Nova output.
  *
  * Smoke question and graph fixture: the smoke deploy's synthetic data (Alma Testfixture and her
  * coauthors in 2020-2021 and 2022-2023). The graph is a fake and the resolver has exactly one
  * candidate for "alma testfixture".
  */
class NovaShapeReproSpec extends AnyFunSuite:

  private val Question =
    "Who are the coauthors of Alma Testfixture and which joint publications support that?"

  private val W20 = YearWindow(2020, 2021)
  private val W22 = YearWindow(2022, 2023)
  private val Alma = FakeGraph.rid(1)

  /** Alma's coauthors: Boris (2 joint), Cleo, Dario in 2020-2021; Elin (2 joint), Farid and "D.
    * Testfixture" in 2022-2023.
    */
  private def smokeGraph(): GraphFake =
    val g = new GraphFake(TestSupport.RunId, Vector(W20, W22))
    g.addResearcher(
      1,
      "Alma Testfixture",
      Vector(GraphFake.metrics(W20), GraphFake.metrics(W22))
    )
    Vector(
      2 -> "Boris",
      3 -> "Cleo",
      4 -> "Dario",
      5 -> "Elin",
      6 -> "Farid",
      7 -> "D. Testfixture"
    )
      .foreach((n, name) => g.addResearcher(n, name, Vector(GraphFake.metrics(W20))))
    g.addEdge(1, 2, W20, 2)
    g.addEdge(1, 3, W20, 1)
    g.addEdge(1, 4, W20, 1)
    g.addEdge(1, 5, W22, 2)
    g.addEdge(1, 6, W22, 1)
    g.addEdge(1, 7, W22, 1)
    g

  private def names: FakeGraph =
    val f = new FakeGraph
    f.candidatesByKey =
      Map("alma testfixture" -> Vector(FakeGraph.candidate(1, "Alma Testfixture")))
    f

  // ---------------------------------------------------------------- planner replies

  /** A query-planner-output-v2 reply: flat, windows as strings. */
  private val PlanV2: String =
    """{"schemaVersion":"query-planner-output-v2","operations":["DIRECT_COAUTHORS"],""" +
      """"researcherNames":["Alma Testfixture"],"rankingMetric":null,"resultLimit":null,""" +
      """"windows":[],"topics":[],"institutions":[],"venues":[]}"""

  /** Reconstructed Nova 2 Lite shape: v1 with `targets` serialized into a string. */
  private val PlanV1StringTargets: String =
    """{"schemaVersion":"query-planner-output-v1","operations":["DIRECT_COAUTHORS"],""" +
      """"targets":"[{\"operation\":\"DIRECT_COAUTHORS\",\"researcherNames\":[\"Alma Testfixture\"],""" +
      """\"rankingMetric\":null,\"resultLimit\":null}]","researcherNames":["Alma Testfixture"],""" +
      """"windows":[],"topics":[],"institutions":[],"venues":[]}"""

  /** The same string-valued targets under the current schema version: still refused. */
  private val PlanV2WithStringTargets: String =
    PlanV2.replace(""""rankingMetric":null""", """"targets":"[]","rankingMetric":null""")

  private def plannerRejected(planText: String): Unit =
    val rig = new Rig(
      Question,
      ujson.Obj(),
      _ => fail("synthesis must not run"),
      graph = smokeGraph(),
      names = names,
      planText = Some(planText)
    )
    rig.pipeline.run(rig.request()) match
      case a: PipelineResult.Abstained =>
        assert(a.abstention.reasonCode == "PLANNER_OUTPUT_REJECTED", a.abstention.toString)
      case other => fail(other.toString)
    assert(rig.synthLlm.calls == 0)

  test(
    "reconstructed Nova shape: v1 with targets as a string is ABSTAINED, PLANNER_OUTPUT_REJECTED"
  ) {
    plannerRejected(PlanV1StringTargets)
  }

  test("a targets key under v2 is refused: the plan is flat") {
    plannerRejected(PlanV2WithStringTargets)
  }

  test("strictness: a v2 reply whose arrays are stringified is still refused, never coerced") {
    Seq(
      PlanV2.replace(
        """"researcherNames":["Alma Testfixture"]""",
        """"researcherNames":"[\"Alma Testfixture\"]""""
      ),
      PlanV2.replace(
        """"researcherNames":["Alma Testfixture"]""",
        """"researcherNames":"Alma Testfixture""""
      ),
      PlanV2.replace(
        """"operations":["DIRECT_COAUTHORS"]""",
        """"operations":"[\"DIRECT_COAUTHORS\"]""""
      ),
      PlanV2.replace(""""windows":[]""", """"windows":"2020-2021""""),
      PlanV2.replace(""""windows":[]""", """"windows":["2020-2021"]""").replace(
        """"windows":["2020-2021"]""",
        """"windows":[{"startYear":2020,"endYear":2021}]"""
      )
    ).foreach(plannerRejected)
  }

  // ---------------------------------------------------------------- synthesis replies

  private def edgeLines(req: LlmRequest): Vector[ujson.Value] =
    graphLines(req.prompt).filter(_("evidenceKind").str == "COAUTHOR_EDGE")

  /** A query-answer-synthesis-output-v3 reply: one coauthorClaims entry per stored edge. */
  private def synthV3(req: LlmRequest): String =
    val claims = edgeLines(req).map { l =>
      val t = l("text").obj
      val w = t("window").obj
      ujson.Obj(
        "evidenceIds" -> ujson.Arr(l("evidenceId").str),
        "researcherIds" -> ujson.Arr(t("researcherA").str, t("researcherB").str),
        "window" -> s"${w("startYear").num.toInt}-${w("endYear").num.toInt}",
        "jointCount" -> t("jointPublicationCount").num.toInt
      )
    }
    ujson.write(
      ujson.Obj(
        "schemaVersion" -> "answer-synthesis-output-v3",
        "coauthorClaims" -> ujson.Arr.from(claims)
      )
    )

  private def run(synth: LlmRequest => String, plan: String = PlanV2) =
    val rig = new Rig(
      Question,
      ujson.Obj(),
      synth,
      graph = smokeGraph(),
      names = names,
      planText = Some(plan)
    )
    (rig, rig.pipeline.run(rig.request()))

  test("v2 plan and v3 claims: ANSWERED, six coauthor claims, each citing a stored evidence item") {
    val (rig, result) = run(synthV3)
    val a = result match
      case x: PipelineResult.Answered => x
      case other => fail(other.toString)
    assert(rig.plannerLlm.calls == 1 && rig.synthLlm.calls == 1)
    // six model claims plus the system's own statement that the no-window plan used the served windows
    val modelClaims = a.answer.claims.filter(_.claimId.startsWith("claim-"))
    assert(modelClaims.size == 6 && a.answer.claims.size == 7, a.answer.claims.toString)
    assert(a.answer.claims.forall(_.verificationStatus == VS.Verified))
    assert(a.answer.claims.forall(_.evidenceIds.nonEmpty))
    val shown = graphLines(rig.synthLlm.requests.head.prompt).map(_("evidenceId").str).toSet
    assert(a.answer.claims.flatMap(_.evidenceIds).forall(shown.contains))
    assert(a.answer.verificationStatus == VS.Verified)
    // the numbers in the answer come from the stored edges, not from the model
    val summary = a.answer.summary
    assert(summary.contains("2020-2021") && summary.contains("2022-2023"), summary)
    assert(a.answer.provenance.promptVersion.contains("answer-synthesis-v5"))
  }

  test("the fixture graph has exactly the six coauthors the smoke deploy has") {
    val g = smokeGraph()
    assert(g.edges.size == 6)
    assert(g.edges.count(_.link.window == W20) == 3 && g.edges.count(_.link.window == W22) == 3)
    assert(g.edges.map(_.link.jointPublicationCount).sorted == Vector(1L, 1L, 1L, 1L, 2L, 2L))
    assert(g.edges.forall(e => e.a == Alma || e.b == Alma))
    assert(names.candidatesByKey("alma testfixture").size == 1, "exactly one resolver candidate")
  }

  test(
    "reconstructed Nova shape: a claim with only claimType, evidenceIds, researcherIds is refused"
  ) {
    val sparse: LlmRequest => String = req =>
      val l = edgeLines(req).head
      val t = l("text").obj
      ujson.write(
        ujson.Obj(
          "schemaVersion" -> "answer-synthesis-output-v2",
          "claims" -> ujson.Arr(
            ujson.Obj(
              "claimType" -> "COAUTHOR",
              "evidenceIds" -> ujson.Arr(l("evidenceId").str),
              "researcherIds" -> ujson.Arr(t("researcherA").str, t("researcherB").str)
            )
          )
        )
      )
    val (rig, result) = run(sparse)
    result match
      case ab: PipelineResult.Abstained =>
        assert(ab.abstention.reasonCode == "SYNTHESIS_OUTPUT_REJECTED", ab.abstention.toString)
      case other => fail(other.toString)
    assert(rig.synthLlm.calls == 3, "bounded by structured_output_max_attempts")
  }

  test("strictness: a v3 claim that omits a required field is refused, never filled in") {
    val missing: LlmRequest => String = req =>
      val root = ujson.read(synthV3(req))
      root("coauthorClaims").arr.foreach(_.obj.remove("jointCount"))
      ujson.write(root)
    val (_, result) = run(missing)
    result match
      case ab: PipelineResult.Abstained =>
        assert(ab.abstention.reasonCode == "SYNTHESIS_OUTPUT_REJECTED")
      case other => fail(other.toString)
  }

  test(
    "strictness: windows as objects, nulls for not-applicable fields and stringified arrays are refused"
  ) {
    def mutate(f: ujson.Value => Unit): LlmRequest => String = req =>
      val root = ujson.read(synthV3(req))
      f(root)
      ujson.write(root)
    val bad = Vector(
      mutate(r =>
        r("coauthorClaims")(0)("window") = ujson.Obj("startYear" -> 2020, "endYear" -> 2021)
      ),
      mutate(r => r("coauthorClaims")(0)("hopCount") = ujson.Null),
      mutate(r => r("coauthorClaims")(0)("shortest") = ujson.Null),
      mutate(r => r("coauthorClaims") = ujson.Str("[]")),
      mutate(r => r("coauthorClaims")(0)("evidenceIds") = ujson.Str("[\"ev\"]"))
    )
    bad.foreach { synth =>
      run(synth)._2 match
        case ab: PipelineResult.Abstained =>
          assert(ab.abstention.reasonCode == "SYNTHESIS_OUTPUT_REJECTED")
        case other => fail(other.toString)
    }
  }

  test("a fabricated evidence ID is still caught by the verifier, in the v3 shape") {
    val fake = "ev:v1:" + "f" * 32
    val mixed: LlmRequest => String = req =>
      val root = ujson.read(synthV3(req))
      // claim 0 cites its real item and a fabricated one; claim 1 cites only a fabricated one
      val c0 = root("coauthorClaims")(0)
      c0("evidenceIds").arr.append(ujson.Str(fake))
      root("coauthorClaims")(1)("evidenceIds") = ujson.Arr(fake)
      ujson.write(root)
    val (_, result) = run(mixed)
    val a = result match
      case x: PipelineResult.Answered => x
      case other => fail(other.toString)
    val statuses = a.answer.claims.map(_.verificationStatus)
    assert(statuses.head == VS.PartiallySupported, statuses.toString)
    assert(statuses(1) == VS.Unsupported, statuses.toString)
    assert(statuses.drop(2).forall(_ == VS.Verified))
    val verdictCodes = a.verification.get.verdicts.map(_.codes)
    assert(verdictCodes.head.contains("FABRICATED_EVIDENCE_ID"))
    assert(a.answer.claims(
      1
    ).text.startsWith(scholarchain.rag.answer.AnswerAssembler.WithheldPlaceholder))
  }

  test(
    "a coauthor claim with a wrong joint count is CONFLICTING and withheld, not stated as fact"
  ) {
    val wrong: LlmRequest => String = req =>
      val root = ujson.read(synthV3(req))
      root("coauthorClaims")(0)("jointCount") = 9
      ujson.write(root)
    val a = run(wrong)._2 match
      case x: PipelineResult.Answered => x
      case other => fail(other.toString)
    assert(a.answer.claims.head.verificationStatus == VS.Conflicting)
    assert(!a.answer.summary.contains("9 joint"))
  }
end NovaShapeReproSpec
