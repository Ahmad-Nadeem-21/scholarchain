package scholarchain.tests.integration

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.modelcall.{
  LlmModelIdentity,
  LlmPort,
  LlmRequest,
  LlmResponse,
  ModelCallError,
  TokenUsage
}
import scholarchain.rag.pipeline.{FrontEndResult, QueryFrontEnd}
import scholarchain.rag.plan.PlannerFailure
import scholarchain.rag.resolve.{
  IdentityConfidence,
  NameOutcome,
  OperationReadiness,
  ResearcherResolverAgent
}
import scholarchain.tests.support.{MrFixture, Phase9Graph, Phase9Support}

/** Benchmark-query suite, part 1 (test-engineer, Phase 9 T1).
  *
  * The data file `tests/resources/phase9/benchmark-part1.json` holds 28 questions over the
  * `Phase9Graph` fixture (one real Spark run, loaded by the real Neptune loader, read through the
  * real read port). For each question it holds the scripted planner model output, the expected plan
  * and the expected resolver result, with people written as fixture keys that this runner turns
  * into canonical researcher IDs through the core ID contract.
  *
  * Scoring is per question and reported separately for PLANNING (the plan, or the refusal) and
  * RESOLUTION (name outcomes, per-operation readiness, abstention reason). Graph retrieval,
  * semantic retrieval, evidence IDs and verification outcomes are TODO for T2 and are not scored
  * here.
  *
  * The scripted model is the real prompt's first-attempt text (rendered by the real planner) mapped
  * to the question's output; a model that is asked again (after a refusal) repeats the same output,
  * like an obedient model would.
  */
class BenchmarkPart1Spec extends AnyFunSuite:

  private val DataPath = MrFixture.repoRoot.resolve("tests").resolve("resources").resolve("phase9")
    .resolve("benchmark-part1.json")

  private val doc: ujson.Value = ujson.read(Files.readString(DataPath, UTF_8))
  private val questions: Vector[ujson.Value] = doc("questions").arr.toVector

  // ------------------------------------------------------------------ scripted model

  private final class RepeatLlm(text: String) extends LlmPort:
    val model: LlmModelIdentity = Phase9Support.model
    val requests: mutable.ArrayBuffer[LlmRequest] = mutable.ArrayBuffer.empty
    def complete(request: LlmRequest): Either[ModelCallError, LlmResponse] =
      requests += request
      Right(LlmResponse(text, model, Some(TokenUsage(1, 1)), false))

  // ------------------------------------------------------------------ actual results as JSON

  private def strs(xs: Iterable[String]): ujson.Arr = ujson.Arr.from(xs.map(ujson.Str(_)))

  private def sortedStrs(xs: Iterable[String]): ujson.Arr = strs(xs.toVector.sorted)

  private def actualPlan(r: FrontEndResult): ujson.Value = r match
    case p: FrontEndResult.Planned =>
      val plan = p.planned.plan
      ujson.Obj(
        "outcome" -> "PLANNED",
        "operations" -> strs(plan.operations.map(_.wire)),
        "targets" -> ujson.Arr.from(plan.targets.map { t =>
          ujson.Obj(
            "operation" -> t.operation.wire,
            "researcherNames" -> strs(t.researcherNames),
            "rankingMetric" -> t.rankingMetric.fold[ujson.Value](ujson.Null)(m =>
              ujson.Str(m.wire)
            ),
            "resultLimit" -> t.resultLimit.fold[ujson.Value](ujson.Null)(n => ujson.Num(n.toDouble))
          )
        }),
        "researcherNames" -> strs(plan.researcherNames),
        "windows" -> ujson.Arr.from(plan.windows.map(w =>
          ujson.Arr(ujson.Num(w.startYear.toDouble), ujson.Num(w.endYear.toDouble))
        )),
        "topics" -> strs(plan.topics),
        "institutions" -> strs(plan.institutions),
        "unsupported" -> strs(p.planned.unsupported.map(_.operation.wire)),
        "contextOnly" -> strs(p.planned.contextOnly.map(_.wire))
      )
    case f: FrontEndResult.PlanFailed =>
      val codes = f.failure match
        case PlannerFailure.OutputRejected(_, rs) => rs.map(_.code.wire).distinct
        case _ => Vector.empty
      ujson.Obj(
        "outcome" -> "REFUSED",
        "failureCode" -> f.failure.code,
        "rejectionCodes" -> sortedStrs(codes)
      )

  private def kind(o: NameOutcome): String = o match
    case _: NameOutcome.Resolved => "RESOLVED"
    case _: NameOutcome.Ambiguous => "AMBIGUOUS"
    case _: NameOutcome.IdentityUncertain => "IDENTITY_UNCERTAIN"
    case _: NameOutcome.NotFound => "NOT_FOUND"
    case _: NameOutcome.Unusable => "UNUSABLE"
    case _: NameOutcome.LookupFailed => "LOOKUP_FAILED"

  private def ids(o: NameOutcome): Vector[String] = o match
    case r: NameOutcome.Resolved => Vector(r.researcherId)
    case a: NameOutcome.Ambiguous => a.candidates.map(_.researcherId)
    case u: NameOutcome.IdentityUncertain => Vector(u.candidate.researcherId)
    case _ => Vector.empty

  private def actualResolution(r: FrontEndResult): ujson.Value = r match
    case f: FrontEndResult.PlanFailed =>
      ujson.Obj("outcome" -> "NOT_RUN", "abstentionReason" -> f.failure.code)
    case p: FrontEndResult.Planned =>
      ujson.Obj(
        "names" -> ujson.Obj.from(p.resolution.outcomes.map { o =>
          o.typedName -> ujson.Obj("outcome" -> kind(o), "people" -> sortedStrs(ids(o)))
        }),
        "readiness" -> ujson.Arr.from(p.resolution.readiness.map {
          case OperationReadiness.Ready(op, rs) =>
            ujson.Obj("operation" -> op.wire, "status" -> "READY", "people" -> strs(rs))
          case OperationReadiness.NeedsClarification(op, _) =>
            ujson.Obj(
              "operation" -> op.wire,
              "status" -> "NEEDS_CLARIFICATION",
              "people" -> strs(Nil)
            )
          case OperationReadiness.SameResearcher(op, id) =>
            ujson.Obj(
              "operation" -> op.wire,
              "status" -> "SAME_RESEARCHER",
              "people" -> strs(Seq(id))
            )
          case OperationReadiness.NotSupported(op, _) =>
            ujson.Obj("operation" -> op.wire, "status" -> "NOT_SUPPORTED", "people" -> strs(Nil))
        }),
        "abstentionReason" -> p.abstentionReason.fold[ujson.Value](ujson.Null)(ujson.Str(_))
      )

  // ------------------------------------------------------------------ expected, with IDs

  private def idsOf(people: ujson.Value): ujson.Arr =
    ujson.Arr.from(people.arr.map(p => ujson.Str(Phase9Graph.id(p.str))))

  private def expectedPlan(q: ujson.Value): ujson.Value =
    val e = q("expectedPlan")
    if e("outcome").str == "REFUSED" then
      ujson.Obj(
        "outcome" -> "REFUSED",
        "failureCode" -> e("failureCode"),
        "rejectionCodes" -> sortedStrs(e("rejectionCodes").arr.map(_.str))
      )
    else e

  private def expectedResolution(q: ujson.Value): ujson.Value =
    val e = q("expectedResolution")
    if e.obj.contains("outcome") then e
    else
      ujson.Obj(
        "names" -> ujson.Obj.from(e("names").obj.toVector.map { (typed, v) =>
          val sorted = ujson.Arr.from(idsOf(v("people")).arr.sortBy(_.str))
          typed -> ujson.Obj("outcome" -> v("outcome"), "people" -> sorted)
        }),
        "readiness" -> ujson.Arr.from(e("readiness").arr.map { r =>
          ujson.Obj(
            "operation" -> r("operation"),
            "status" -> r("status"),
            "people" -> idsOf(r("people"))
          )
        }),
        "abstentionReason" -> e("abstentionReason")
      )

  // ------------------------------------------------------------------ the runner

  private lazy val port = Phase9Graph.port()

  private final case class Score(
      id: String,
      planning: Boolean,
      resolution: Boolean,
      notes: Vector[String]
  )

  private def runQuestion(q: ujson.Value): (FrontEndResult, RepeatLlm, String) =
    val question = q("question").str
    val llm = new RepeatLlm(ujson.write(q("plannerOutput")))
    val limits = Phase9Support.limits()
    val planner = Phase9Support.planner(llm, limits)
    val result = new QueryFrontEnd(planner, new ResearcherResolverAgent(port, limits))
      .run(s"q-bench-${q("id").str}", question, Phase9Graph.runContext)
    (result, llm, Phase9Support.firstPrompt(planner, question))

  private def score(q: ujson.Value, expPlan: ujson.Value, expRes: ujson.Value): Score =
    val (result, llm, firstPrompt) = runQuestion(q)
    val notes = Vector.newBuilder[String]
    val promptOk = llm.requests.nonEmpty && llm.requests.head.prompt == firstPrompt
    if !promptOk then notes += "the model did not receive the real first-attempt prompt"
    val ap = actualPlan(result)
    val ar = actualResolution(result)
    val planOk = promptOk && ap == expPlan
    val resOk = ar == expRes
    if ap != expPlan then notes += s"plan: expected ${ujson.write(expPlan)} got ${ujson.write(ap)}"
    if ar != expRes then
      notes += s"resolution: expected ${ujson.write(expRes)} got ${ujson.write(ar)}"
    Score(q("id").str, planOk, resOk, notes.result())

  private lazy val scores: Vector[Score] =
    questions.map(q => score(q, expectedPlan(q), expectedResolution(q)))

  // ------------------------------------------------------------------ the data file

  test("data: 20 to 30 questions, unique IDs, the 11 operations all covered by expected plans") {
    assert(questions.size >= 20 && questions.size <= 30, questions.size)
    val idList = questions.map(_("id").str)
    assert(idList.distinct.size == idList.size)
    val covered = questions.flatMap { q =>
      val e = q("expectedPlan")
      if e("outcome").str == "PLANNED" then e("operations").arr.map(_.str) else Nil
    }.toSet
    val all = scholarchain.core.model.QueryOperation.values.map(_.wire).toSet
    assert(all.size == 11)
    assert(covered == all, s"uncovered: ${all -- covered}")
  }

  test("data: the file names the prompt version and hash of the real prompt manifest") {
    val spec = Phase9Support.library.get("query-planner").get
    val p = doc("prompt")
    assert(p("id").str == "query-planner" && p("version").str == spec.version)
    assert(p("outputSchemaVersion").str == spec.outputSchemaVersion)
    assert(p("promptSha256").str == spec.promptSha256)
    assert(
      spec.promptSha256 == "sha256:2f5624460352354e5505d5ba1bc92a4a09f30eed4a5dd26945546b17aa54c9f3"
    )
  }

  test("data: the Bedrock spike set is 10 to 15 existing questions, one of them injection-laden") {
    val spike = doc("bedrockSpikeSet").arr.map(_.str).toVector
    val known = questions.map(_("id").str).toSet
    assert(spike.size >= 10 && spike.size <= 15, spike.size)
    assert(spike.distinct.size == spike.size && spike.forall(known.contains))
    assert(spike.contains("I01"))
  }

  test("data: retrieval, evidence and verification columns are TODO for T2, not scored here") {
    val t = doc("todoT2")
    Vector(
      "expectedGraphRetrieval",
      "expectedSemanticRetrieval",
      "expectedEvidenceIds",
      "expectedVerification"
    ).foreach(k => assert(t(k).str == "TODO-T2", k))
    assert(doc("scoring")("retrieval.graph").str.startsWith("TODO-T2"))
    assert(doc("scoring")("retrieval.semantic").str.startsWith("TODO-T2"))
  }

  test(
    "data: every question that expects a plan scripts a reply that is valid JSON of schema v2 (query-planner-output-v2)"
  ) {
    questions.foreach { q =>
      val out = q("plannerOutput")
      assert(out("schemaVersion").str == Phase9Support.PlannerOutputVersion, q("id").str)
    }
  }

  // ------------------------------------------------------------------ one test per question

  questions.foreach { q =>
    val id = q("id").str
    test(s"benchmark $id: ${q("category").str}") {
      val s = scores.find(_.id == id).get
      assert(
        s.planning && s.resolution,
        s"planning=${s.planning} resolution=${s.resolution}: ${s.notes}"
      )
    }
  }

  // ------------------------------------------------------------------ totals

  test("totals: planning and resolution are scored separately and both are complete") {
    val n = scores.size
    val planning = scores.count(_.planning)
    val resolution = scores.count(_.resolution)
    val planned = questions.count(_("expectedPlan")("outcome").str == "PLANNED")
    println(s"BENCHMARK part1: questions=$n planning=$planning/$n resolution=$resolution/$n")
    println(
      s"BENCHMARK part1: expected plans=$planned refusals=${n - planned}; retrieval, evidence, verification: TODO-T2"
    )
    scores.filterNot(s => s.planning && s.resolution).foreach(s =>
      println(s"BENCHMARK part1 FAIL ${s.id}: ${s.notes.mkString(" | ")}")
    )
    assert(planning == n, s"planning $planning/$n")
    assert(resolution == n, s"resolution $resolution/$n")
  }

  test("totals: two runs of the whole benchmark give identical scores (deterministic)") {
    val again = questions.map(q => score(q, expectedPlan(q), expectedResolution(q)))
    assert(again == scores)
  }

  // ------------------------------------------------------------------ non-vacuity of the runner

  test(
    "CONTROL benchmark: a wrong expected researcher, operation or outcome is scored as a failure"
  ) {
    val q = questions.find(_("id").str == "M01").get
    val goodPlan = expectedPlan(q)
    val goodRes = expectedResolution(q)
    assert(score(q, goodPlan, goodRes).planning && score(q, goodPlan, goodRes).resolution)
    // wrong person
    val wrongPerson = ujson.read(ujson.write(goodRes))
    wrongPerson("names")("Alice Arden")("people") = ujson.Arr(ujson.Str(Phase9Graph.id("bruno")))
    assert(!score(q, goodPlan, wrongPerson).resolution)
    // wrong outcome kind
    val wrongKind = ujson.read(ujson.write(goodRes))
    wrongKind("names")("Alice Arden")("outcome") = "AMBIGUOUS"
    assert(!score(q, goodPlan, wrongKind).resolution)
    // wrong operation in the plan
    val wrongOp = ujson.read(ujson.write(goodPlan))
    wrongOp("operations") = ujson.Arr("DIRECT_COAUTHORS")
    assert(!score(q, wrongOp, goodRes).planning)
    // planning and resolution are independent
    assert(score(q, wrongOp, goodRes).resolution && score(q, goodPlan, wrongKind).planning)
  }

  test(
    "CONTROL benchmark: a runner that picks the first candidate would fail the ambiguous questions"
  ) {
    val q = questions.find(_("id").str == "A01").get
    val exp = ujson.read(ujson.write(expectedResolution(q)))
    // pretend the system silently resolved to the first candidate
    exp("names")("Sam Lee")("outcome") = "RESOLVED"
    exp("names")("Sam Lee")("people") = ujson.Arr(ujson.Str(Phase9Graph.id("sam1")))
    exp("readiness")(0)("status") = "READY"
    exp("readiness")(0)("people") = ujson.Arr(ujson.Str(Phase9Graph.id("sam1")))
    exp("abstentionReason") = ujson.Null
    assert(!score(q, expectedPlan(q), exp).resolution)
  }

  // ------------------------------------------------------------------ decided rule Q-R1

  test("Q-R1 decided: benchmark questions X03 and X04 expect RESOLVED (Low) and READY") {
    val decided = questions.filter(_.obj.contains("decidedRule"))
    assert(decided.map(_("id").str) == Vector("X03", "X04"))
    assert(!questions.exists(_.obj.contains("pendingDecision")), "no pending decision is left")
    decided.foreach { q =>
      assert(q("decidedRule").str == "Q-R1")
      val name = q("expectedPlan")("researcherNames")(0).str
      assert(q("expectedResolution")("names")(name)("outcome").str == "RESOLVED")
      assert(q("expectedResolution")("readiness")(0)("status").str == "READY")
      assert(q("expectedResolution")("abstentionReason").isNull)
    }
  }

  test("Q-R1 decided: the resolved X03 and X04 people carry Low confidence, a linked one High") {
    def conf(id: String): IdentityConfidence =
      val q = questions.find(_("id").str == id).get
      runQuestion(q)._1 match
        case p: FrontEndResult.Planned =>
          p.resolution.outcomes.collectFirst { case r: NameOutcome.Resolved => r.confidence }
            .getOrElse(fail(s"$id: no Resolved outcome"))
        case other => fail(s"$id: expected Planned, got $other")
    assert(conf("X03") == IdentityConfidence.Low("NO_CANDIDATE"))
    assert(conf("X04") == IdentityConfidence.Low("REJECTED_ONLY"))
    assert(conf("M01") == IdentityConfidence.High)
  }
end BenchmarkPart1Spec
