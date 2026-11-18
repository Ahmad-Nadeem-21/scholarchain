package scholarchain.tests.integration

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}

import scala.collection.mutable

import org.scalatest.{Args, Reporter}
import org.scalatest.events.{Event, TestCanceled, TestFailed, TestSucceeded}
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.modelcall.{
  LlmModelIdentity,
  LlmPort,
  LlmRequest,
  LlmResponse,
  ModelCallError,
  ModelCallLimits,
  TokenUsage
}
import scholarchain.rag.prompt.PromptEscaping
import scholarchain.tests.support.{
  BedrockSpike,
  ClaimScript,
  MrFixture,
  Models,
  Phase9Benchmark,
  Phase9Support
}
import scholarchain.tests.support.BedrockSpike.{Config, GuardedLlm, Ledger}

/** Tests of the Bedrock spike harness itself (test-engineer, Phase 9 T3). They run in the normal
  * `crossModuleTests` and `sbt check`: NO AWS, no network, no credential. The model is a stub
  * `LlmPort`. Only `BedrockSpikeLiveSpec` is tagged `scholarchain.RequiresAws`.
  *
  * What is checked: the settings (both rates required; the cost cap and the call cap have maxima),
  * the opt-in (a missing opt-in cancels and builds nothing), the hard call counter (retries
  * included, stops at the cap, refused calls are not forwarded), the cost accumulator (exact worst
  * case, refusal when spent + worst would exceed the cap, real cost from usage, worst case when the
  * usage is missing), the report shape, and that no prompt or answer text is printed.
  */
class BedrockSpikeHarnessSpec extends AnyFunSuite:

  // ------------------------------------------------------------------ the stub model

  private val stubModel: LlmModelIdentity =
    LlmModelIdentity.of("stub-model", "v1").fold(p => sys.error(p.mkString), identity)

  /** One typed v2 record (decision D-05): a closed limitation code, no text. */
  private val limitationReply: String = ClaimScript.reply(
    Vector(ClaimScript.record("LIMITATION", limitationCode = Some("EVIDENCE_INCOMPLETE")))
  )

  /** Answers the planner with the benchmark's scripted output for the question in the prompt, and
    * the synthesis stage with one limitation claim. Counts every call.
    */
  private final class StubLlm(
      usage: Option[TokenUsage] = Some(TokenUsage(120, 40)),
      failure: Option[ModelCallError] = None,
      clock: Option[AtomicLong] = None,
      latenciesMs: Iterator[Long] = Iterator.continually(5L),
      plannerReply: Option[String] = None
  ) extends LlmPort:
    val model: LlmModelIdentity = stubModel
    val calls = new AtomicInteger(0)
    val requests: mutable.ArrayBuffer[LlmRequest] = mutable.ArrayBuffer.empty

    def complete(request: LlmRequest): Either[ModelCallError, LlmResponse] = synchronized {
      calls.incrementAndGet()
      requests += request
      clock.foreach(_.addAndGet(latenciesMs.next() * 1000000L))
      failure match
        case Some(e) => Left(e)
        case None =>
          val text =
            if request.system.exists(_.startsWith(Models.SynthesisSystemStart)) then limitationReply
            else
              plannerReply.getOrElse(
                Phase9Benchmark.entries.find(e =>
                  request.prompt.contains(PromptEscaping.jsonStringLiteral(e.question))
                ).fold("{}")(e => ujson.write(e.plannerOutput))
              )
          Right(LlmResponse(text, model, usage, false))
    }

  private def env(extra: (String, String)*): Map[String, String] =
    Map(
      BedrockSpike.InputRateVar -> "3",
      BedrockSpike.OutputRateVar -> "15"
    ) ++ extra

  private def config(extra: (String, String)*): Config =
    Config.parse(env(extra*)).fold(ps => fail(ps.mkString("; ")), identity)

  private def request(prompt: String, system: Option[String] = Some("sys"), maxOut: Int = 100) =
    LlmRequest.of(system, prompt, maxOut, 0.0, ModelCallLimits.ForTests).fold(
      e => fail(e.message),
      identity
    )

  private def guard(
      llm: LlmPort,
      cfg: Config,
      nanoTime: () => Long = () => System.nanoTime()
  ): GuardedLlm =
    new GuardedLlm(
      llm,
      new Ledger(cfg),
      Phase9Support.library.get("query-planner").get.compiledSchema,
      Phase9Support.library.get("answer-synthesis").get.compiledSchema,
      nanoTime
    )

  private val spike = BedrockSpike.spikeSet

  /** The full 15-question run against the stub with the default bounds, shared by several tests. */
  private lazy val baseline: (BedrockSpike.Result, Vector[String], StubLlm) =
    val lines = mutable.ArrayBuffer.empty[String]
    val stub = new StubLlm()
    val result = BedrockSpike.run(stub, config(), spike, lines += _)
    (result, lines.toVector, stub)

  // ------------------------------------------------------------------ the settings

  test("settings: both rates are required, and the harness refuses to start without them") {
    val neither = Config.parse(Map.empty)
    assert(neither.isLeft)
    val msgs = neither.left.toOption.get
    assert(msgs.exists(_.contains(BedrockSpike.InputRateVar)), msgs)
    assert(msgs.exists(_.contains(BedrockSpike.OutputRateVar)), msgs)
    val onlyInput = Config.parse(Map(BedrockSpike.InputRateVar -> "3"))
    assert(onlyInput.left.toOption.get.exists(_.contains(BedrockSpike.OutputRateVar)))
    assert(!onlyInput.left.toOption.get.exists(_.contains(BedrockSpike.InputRateVar)))
    val onlyOutput = Config.parse(Map(BedrockSpike.OutputRateVar -> "15"))
    assert(onlyOutput.left.toOption.get.exists(_.contains(BedrockSpike.InputRateVar)))
  }

  test("settings: a blank, non-numeric, zero or negative rate is refused") {
    Vector("", "  ", "free", "0", "-1", "NaN", "1e400x").foreach { bad =>
      val r = Config.parse(env(BedrockSpike.InputRateVar -> bad))
      assert(r.isLeft, s"input rate '$bad' was accepted")
      val r2 = Config.parse(env(BedrockSpike.OutputRateVar -> bad))
      assert(r2.isLeft, s"output rate '$bad' was accepted")
    }
  }

  test("settings: the cost cap defaults to 5 and can be lowered but never raised above 5") {
    assert(config().maxCostUsd == BigDecimal(5))
    assert(config(BedrockSpike.MaxCostVar -> "5").maxCostUsd == BigDecimal(5))
    assert(config(BedrockSpike.MaxCostVar -> "1.25").maxCostUsd == BigDecimal("1.25"))
    Vector("5.01", "6", "100", "0", "-2", "lots").foreach { bad =>
      val r = Config.parse(env(BedrockSpike.MaxCostVar -> bad))
      assert(r.isLeft, s"cost cap '$bad' was accepted")
      assert(r.left.toOption.get.exists(_.contains(BedrockSpike.MaxCostVar)), r.toString)
    }
  }

  test("settings: the call cap defaults to 60 and can be lowered but never raised above 60") {
    assert(BedrockSpike.HardMaxCalls == 60)
    assert(config().maxCalls == 60)
    assert(config(BedrockSpike.MaxCallsVar -> "60").maxCalls == 60)
    assert(config(BedrockSpike.MaxCallsVar -> "30").maxCalls == 30)
    assert(config(BedrockSpike.MaxCallsVar -> "1").maxCalls == 1)
    assert(config(BedrockSpike.MaxCallsVar -> "7").maxCalls == 7)
    Vector("61", "1000", "0", "-1", "many", "2.5").foreach { bad =>
      val r = Config.parse(env(BedrockSpike.MaxCallsVar -> bad))
      assert(r.isLeft, s"call cap '$bad' was accepted")
    }
  }

  test("settings: thinking is disabled unless the explicit fallback flag is exactly 1") {
    assert(config().disableThinking)
    assert(!config(BedrockSpike.ThinkingFallbackVar -> "1").disableThinking)
    assert(config(BedrockSpike.ThinkingFallbackVar -> "true").disableThinking)
    assert(config(BedrockSpike.ThinkingFallbackVar -> "0").disableThinking)
  }

  test("settings: the model version must be a version token, with a default") {
    assert(config().modelVersion == BedrockSpike.DefaultModelVersion)
    assert(config(BedrockSpike.ModelVersionVar -> "haiku-5.5").modelVersion == "haiku-5.5")
    assert(Config.parse(env(BedrockSpike.ModelVersionVar -> "bad:version")).isLeft)
  }

  // ------------------------------------------------------------------ the opt-in

  test("opt-in: only the exact value 1 turns the real run on") {
    assert(!BedrockSpike.optedIn(Map.empty))
    Vector("", "0", "true", "yes", "11", "one").foreach(v =>
      assert(!BedrockSpike.optedIn(Map(BedrockSpike.OptInVar -> v)), v)
    )
    assert(BedrockSpike.optedIn(Map(BedrockSpike.OptInVar -> "1")))
    assert(BedrockSpike.optedIn(Map(BedrockSpike.OptInVar -> " 1 ")))
  }

  private def runLive(
      liveEnv: Map[String, String]
  ): (Vector[Event], AtomicInteger) =
    val built = new AtomicInteger(0)
    val events = mutable.ArrayBuffer.empty[Event]
    val reporter = new Reporter:
      def apply(event: Event): Unit = events += event
    val suite = new BedrockSpikeLiveBase(
      liveEnv,
      (_, _) =>
        built.incrementAndGet()
        Left(Vector("the stub never builds a client"))
    )
    suite.run(None, Args(reporter))
    (events.toVector, built)

  test("opt-in: without the opt-in variable the live spike is CANCELED and builds nothing") {
    val (events, built) = runLive(Map.empty)
    assert(events.exists(_.isInstanceOf[TestCanceled]), events.map(_.getClass.getSimpleName))
    assert(!events.exists(_.isInstanceOf[TestSucceeded]))
    assert(!events.exists(_.isInstanceOf[TestFailed]))
    assert(built.get == 0, "a client was built although the spike was not opted in")
    val canceled = events.collect { case c: TestCanceled => c }
    assert(canceled.size == 1)
    assert(canceled.head.message.contains(BedrockSpike.OptInVar), canceled.head.message)
  }

  test("opt-in: an opt-in value other than 1 also cancels, even with rates set") {
    val (events, built) = runLive(env(BedrockSpike.OptInVar -> "true"))
    assert(events.exists(_.isInstanceOf[TestCanceled]))
    assert(built.get == 0)
  }

  test("opt-in: opted in but without a rate, the live spike FAILS before building a client") {
    val (events, built) = runLive(Map(BedrockSpike.OptInVar -> "1"))
    val failed = events.collect { case f: TestFailed => f }
    assert(failed.size == 1, events.map(_.getClass.getSimpleName))
    assert(failed.head.message.contains(BedrockSpike.InputRateVar), failed.head.message)
    assert(failed.head.message.contains(BedrockSpike.OutputRateVar), failed.head.message)
    assert(built.get == 0)
  }

  test("opt-in: opted in with rates reaches the client builder exactly once") {
    val (events, built) = runLive(env(BedrockSpike.OptInVar -> "1"))
    assert(built.get == 1)
    // the stub builder refused, so the test failed without running anything
    assert(events.exists(_.isInstanceOf[TestFailed]))
  }

  test(
    "tag: every test of the live spike carries scholarchain.RequiresAws, so sbt check skips it"
  ) {
    val live = new BedrockSpikeLiveSpec
    assert(live.testNames.nonEmpty)
    live.testNames.foreach { n =>
      assert(
        live.tags.getOrElse(n, Set.empty).contains("scholarchain.RequiresAws"),
        s"test '$n' is not tagged"
      )
    }
  }

  // ------------------------------------------------------------------ cost accounting

  test("cost: the worst case is ceil(chars / 2) x input rate + maxOutputTokens x output rate") {
    val ledger = new Ledger(config())
    // 3 and 15 USD per million tokens
    assert(ledger.worstCase(
      2000,
      1000
    ) == BigDecimal(1000 * 3) / 1000000 + BigDecimal(15000) / 1000000)
    // an odd character count rounds the token count up
    assert(ledger.worstCase(2001, 0) == BigDecimal(1001 * 3) / 1000000)
    assert(ledger.worstCase(1, 0) == BigDecimal(3) / 1000000)
    assert(ledger.worstCase(0, 10) == BigDecimal(150) / 1000000)
    assert(ledger.actual(TokenUsage(1000000, 0)) == BigDecimal(3))
    assert(ledger.actual(TokenUsage(0, 1000000)) == BigDecimal(15))
    assert(ledger.actual(TokenUsage(500, 20)) == BigDecimal(1500 + 300) / 1000000)
  }

  test("cost: a call whose worst case alone exceeds the cap is refused and counts nothing") {
    // 1000 and 2000 USD per MTok: 1000 input tokens cost 1, 2048 output tokens cost 4.096
    val ledger = new Ledger(
      Config.parse(
        Map(BedrockSpike.InputRateVar -> "1000", BedrockSpike.OutputRateVar -> "2000")
      ).toOption.get
    )
    assert(ledger.admit(2000, 2048) == Left(BedrockSpike.Refusal.CostCap))
    assert(ledger.calls == 0 && ledger.spent == BigDecimal(0))
    // 1000 chars = 500 tokens = 0.5, 1000 output tokens = 2: worst 2.5 fits
    assert(ledger.admit(1000, 1000).isRight && ledger.calls == 1)
  }

  test("cost: spent + worst equal to the cap is allowed, one unit over is refused") {
    // rates of 1 USD per MTok each; worst case of (2 chars, 1 token) is 1e-6 + 1e-6 = 2e-6
    val ledger = new Ledger(
      Config.parse(
        Map(
          BedrockSpike.InputRateVar -> "1",
          BedrockSpike.OutputRateVar -> "1",
          BedrockSpike.MaxCostVar -> "0.000004"
        )
      ).toOption.get
    )
    val first = ledger.admit(2, 1)
    assert(first.isRight)
    ledger.settle(first.toOption.get)
    val second = ledger.admit(2, 1)
    assert(second.isRight, "spent + worst == cap must be allowed")
    ledger.settle(second.toOption.get)
    assert(ledger.spent == BigDecimal("0.000004"))
    assert(ledger.admit(2, 1) == Left(BedrockSpike.Refusal.CostCap))
    assert(ledger.calls == 2)
  }

  test("cost: real usage is added after the call, the worst case when the usage is missing") {
    val cfg = config()
    val withUsage = new StubLlm(usage = Some(TokenUsage(1000, 200)))
    val g1 = guard(withUsage, cfg)
    g1.question = "Q"
    g1.complete(request("p" * 3000, maxOut = 500))
    val expectedReal = BigDecimal(1000 * 3 + 200 * 15) / 1000000
    assert(g1.ledger.spent == expectedReal, g1.ledger.spent)
    assert(g1.records.head.costUsd == expectedReal && !g1.records.head.usageMissing)

    val noUsage = new StubLlm(usage = None)
    val g2 = guard(noUsage, cfg)
    g2.question = "Q"
    g2.complete(request("p" * 3000, maxOut = 500))
    // 3000 chars + 3 system chars = 3003 -> 1502 tokens
    val worst = BigDecimal(1502 * 3 + 500 * 15) / 1000000
    assert(g2.ledger.spent == worst, g2.ledger.spent)
    assert(g2.records.head.usageMissing && g2.records.head.costUsd == worst)
  }

  test("cost: a missing-usage run stops when spent + worst would exceed the cap, never after") {
    // 1000 chars + 3 system chars = 502 input tokens; at 800 and 1600 USD per MTok the worst case
    // is 502 * 800 / 1e6 + 1000 * 1600 / 1e6 = 0.4016 + 1.6 = 2.0016 USD
    val cfg = Config.parse(
      Map(BedrockSpike.InputRateVar -> "800", BedrockSpike.OutputRateVar -> "1600")
    ).toOption.get
    val stub = new StubLlm(usage = None)
    val g = guard(stub, cfg)
    g.question = "Q"
    val results = (1 to 5).map(_ => g.complete(request("p" * 1000, maxOut = 1000)))
    assert(results(0).isRight && results(1).isRight)
    assert(results.takeRight(3).forall(_.isLeft), "a third call would reach 6.0048 USD")
    assert(stub.calls.get == 2, "a refused call must not be forwarded")
    assert(g.ledger.spent == BigDecimal("4.0032"), g.ledger.spent)
    assert(g.ledger.spent <= BigDecimal(5))
    assert(g.stoppedBy.contains("COST_CAP"))
  }

  // ------------------------------------------------------------------ the call counter

  test("counter: the cap stops the 61st call; retries count; a refused call is not forwarded") {
    val stub = new StubLlm()
    val g = guard(stub, config())
    g.question = "Q"
    val outcomes = (1 to 65).map(_ => g.complete(request("hello")))
    assert(outcomes.take(60).forall(_.isRight))
    assert(outcomes.drop(60).forall(_.isLeft))
    assert(stub.calls.get == 60)
    assert(g.ledger.calls == 60)
    assert(g.stoppedBy.contains("MAX_CALLS"))
    val recs = g.records
    assert(recs.size == 65 && recs.count(_.counted) == 60 && recs.count(!_.counted) == 5)
    assert(recs.drop(60).forall(_.refused.contains("MAX_CALLS")))
    // the 2nd to 60th calls of the one question and stage are retries (attempt > 1)
    assert(recs.filter(_.counted).map(_.attempt) == (1 to 60).toVector)
    // a refusal is a Permanent error: no agent retries it
    assert(outcomes.last.left.toOption.get.isInstanceOf[ModelCallError.Permanent])
  }

  test("counter: a configured lower cap is honoured, and a transient failure still counts") {
    val stub = new StubLlm(failure = Some(ModelCallError.Transient("throttled")))
    val g = guard(stub, config(BedrockSpike.MaxCallsVar -> "4"))
    g.question = "Q"
    val outcomes = (1 to 6).map(_ => g.complete(request("hello")))
    assert(stub.calls.get == 4 && g.ledger.calls == 4)
    assert(outcomes.drop(4).forall(_.isLeft))
    // an error is charged its worst case (it may have reached the service)
    assert(g.records.take(4).forall(r => r.costUsd == r.worstCaseUsd && r.error.isDefined))
  }

  test("counter: an input refused before the call (InvalidInput) counts as a call, costs nothing") {
    val stub = new StubLlm(failure = Some(ModelCallError.InvalidInput("too long")))
    val g = guard(stub, config())
    g.question = "Q"
    g.complete(request("hello"))
    assert(g.ledger.calls == 1 && g.ledger.spent == BigDecimal(0))
    assert(g.records.head.error.exists(_.startsWith("INVALID_INPUT")))
  }

  test("counter: attempts are numbered per question and stage") {
    val g = guard(new StubLlm(), config())
    g.question = "A"
    g.complete(request("one"))
    g.complete(request("two"))
    g.question = "B"
    g.complete(request("three"))
    assert(g.records.map(r => (r.questionId, r.attempt)) == Vector(("A", 1), ("A", 2), ("B", 1)))
  }

  // ------------------------------------------------------------------ the whole run

  test("run: the stub run covers the 15-question set and stays inside both caps") {
    val (r, _, stub) = baseline
    assert(spike.size == 15)
    assert(r.questions.map(_.id) == spike)
    val counted = r.records.filter(_.counted)
    assert(counted.size == stub.calls.get)
    assert(counted.size <= BedrockSpike.HardMaxCalls)
    assert(r.spentUsd <= BedrockSpike.HardMaxCostUsd)
    assert(r.stoppedBy.isEmpty, r.stoppedBy)
    // the planner ran once per question that was not refused by the front end
    assert(counted.count(_.stage == BedrockSpike.PlanStage) == 15)
    // the synthesis stage ran only for questions that planned and reached evidence
    val synthesized = r.questions.filter(_.synthesized).map(_.id).toSet
    assert(synthesized.nonEmpty)
    r.questions.filter(_.synthesized).foreach(q => assert(q.planned && q.reachedEvidence, q))
    assert(counted.count(_.stage == BedrockSpike.SynthesizeStage) == synthesized.size)
    // R01 and B01 name an unserved window: planned, no evidence, so no synthesis call
    val r01 = r.questions.find(_.id == "R01").get
    assert(r01.planned && !r01.reachedEvidence && !r01.synthesized, r01)
  }

  test(
    "run: with default bounds a stub that is never refused matches the control for the stop tests"
  ) {
    // control: the run of the next two tests stops because of its bound, not because of the stub
    val (r, _, _) = baseline
    assert(r.stoppedBy.isEmpty && r.records.forall(_.counted))
  }

  test("run: a call cap of 5 stops the run at exactly 5 calls and marks the rest NOT_RUN") {
    val stub = new StubLlm()
    val r = BedrockSpike.run(
      stub,
      config(BedrockSpike.MaxCallsVar -> "5"),
      spike,
      _ => ()
    )
    assert(stub.calls.get == 5, stub.calls.get)
    assert(r.records.count(_.counted) == 5)
    assert(r.stoppedBy.contains("MAX_CALLS"))
    val notRun = r.questions.filter(_.state == "NOT_RUN")
    assert(notRun.nonEmpty)
    assert(r.questions.map(_.id) == spike, "every question is reported, run or not")
    // the report says so
    val j = BedrockSpike.report(r)
    assert(j("totals")("stoppedBy").str == "MAX_CALLS" && j("totals")("callsUsed").num.toInt == 5)
  }

  test("run: a cost cap stops the run before the cap is exceeded") {
    // missing usage makes every call cost its worst case; tiny cap, large rates
    val stub = new StubLlm(usage = None)
    val cfg = config(
      BedrockSpike.InputRateVar -> "100",
      BedrockSpike.OutputRateVar -> "200",
      BedrockSpike.MaxCostVar -> "1.5"
    )
    val r = BedrockSpike.run(stub, cfg, spike, _ => ())
    assert(r.stoppedBy.contains("COST_CAP"), r.stoppedBy)
    assert(r.spentUsd <= BigDecimal("1.5"), r.spentUsd)
    assert(stub.calls.get == r.records.count(_.counted))
    val refused = r.records.filterNot(_.counted)
    assert(refused.nonEmpty)
    refused.foreach(c => assert(r.spentUsd + c.worstCaseUsd > BigDecimal("1.5"), c))
  }

  // ------------------------------------------------------------------ the report

  test("report: shape of the JSON, with every field the work order names") {
    val (r, _, _) = baseline
    val j = BedrockSpike.report(r)
    assert(j("schema").str == BedrockSpike.ReportSchema)
    Vector(
      "limits",
      "calls",
      "questions",
      "totals",
      "verification",
      "tokenConversion",
      "thinkingField",
      "answers"
    )
      .foreach(k => assert(j.obj.contains(k), k))
    val call = j("calls").arr.head
    Vector(
      "seq",
      "stage",
      "questionId",
      "attempt",
      "latencyMs",
      "inputTokens",
      "outputTokens",
      "stopReason",
      "truncated",
      "error",
      "schemaValid",
      "rejectionCodes",
      "costUsd",
      "worstCaseUsd",
      "usageMissing",
      "promptChars",
      "systemChars",
      "validationException",
      "refused"
    ).foreach(k => assert(call.obj.contains(k), k))
    val totals = j("totals")
    Vector(
      "callsUsed",
      "refusedCalls",
      "retries",
      "inputTokens",
      "outputTokens",
      "costUsd",
      "stoppedBy",
      "byStage"
    )
      .foreach(k => assert(totals.obj.contains(k), k))
    assert(totals("latencyMs").obj.contains("p50") && totals("latencyMs").obj.contains("p95"))
    Vector(BedrockSpike.PlanStage, BedrockSpike.SynthesizeStage).foreach { s =>
      val t = totals("byStage")(s)
      Vector("calls", "judged", "schemaValid", "schemaValidRate", "retries").foreach(k =>
        assert(t.obj.contains(k), s"$s.$k")
      )
    }
    assert(j("tokenConversion")("assumedCharsPerToken").num.toInt == 4)
  }

  test("report: totals are consistent with the per-call records") {
    val (r, _, _) = baseline
    val j = BedrockSpike.report(r)
    val calls = j("calls").arr.toVector
    val totals = j("totals")
    assert(totals("callsUsed").num.toInt == calls.count(_("refused").isNull))
    assert(totals(
      "inputTokens"
    ).num.toInt == calls.flatMap(c => c("inputTokens").numOpt).map(_.toInt).sum)
    assert(totals(
      "outputTokens"
    ).num.toInt == calls.flatMap(c => c("outputTokens").numOpt).map(_.toInt).sum)
    val cost = calls.map(c => BigDecimal(c("costUsd").num)).sum
    assert(
      (cost - BigDecimal(totals("costUsd").num)).abs < BigDecimal("0.0000001"),
      (cost, totals("costUsd"))
    )
    // the stub reports 120 input and 40 output tokens per call at 3 and 15 USD per MTok
    val n = totals("callsUsed").num.toInt
    assert(totals("inputTokens").num.toInt == 120 * n && totals("outputTokens").num.toInt == 40 * n)
    assert(BigDecimal(totals("costUsd").num) == BigDecimal(n * (120 * 3 + 40 * 15)) / 1000000)
    val byStage = totals("byStage")
    assert(byStage("PLAN")("calls").num.toInt + byStage("SYNTHESIZE")("calls").num.toInt == n)
  }

  test("report: schema validity is judged on the real schemas, per stage") {
    val (r, _, _) = baseline
    val j = BedrockSpike.report(r)
    val plan = j("totals")("byStage")("PLAN")
    assert(plan("judged").num.toInt == 15 && plan("schemaValid").num.toInt == 15)
    assert(plan("schemaValidRate").num == 1.0)
    val synth = j("totals")("byStage")("SYNTHESIZE")
    assert(
      synth("schemaValid").num.toInt == synth("judged").num.toInt && synth("judged").num.toInt > 0
    )
  }

  test("report: an invalid planner reply is judged invalid with its rejection code, and retried") {
    val stub = new StubLlm(plannerReply = Some("this is not json"))
    val r = BedrockSpike.run(stub, config(), Vector("M01"), _ => ())
    val plan = r.records.filter(_.stage == BedrockSpike.PlanStage)
    // structured_output_max_attempts is 3: three calls, all invalid, the last ends the stage
    assert(plan.size == 3 && plan.map(_.attempt) == Vector(1, 2, 3), plan.map(_.attempt))
    assert(
      plan.forall(c => c.schemaValid.contains(false) && c.rejectionCodes == Vector("NOT_JSON"))
    )
    val j = BedrockSpike.report(r)
    assert(j("totals")("retries").num.toInt == 2)
    assert(j("totals")("byStage")("PLAN")("schemaValidRate").num == 0.0)
    assert(r.questions.head.state == "ABSTAINED" && !r.questions.head.planned)
    assert(j("totals")("byStage")("SYNTHESIZE")("schemaValidRate").isNull)
  }

  test("report: a truncated reply is judged invalid with TRUNCATED") {
    val g = guard(
      new LlmPort:
        val model: LlmModelIdentity = stubModel
        def complete(r: LlmRequest) =
          Right(LlmResponse("{\"claims\": [", stubModel, Some(TokenUsage(10, 100)), true))
      ,
      config()
    )
    g.question = "Q"
    g.complete(request("x"))
    assert(g.records.head.schemaValid.contains(false))
    assert(g.records.head.rejectionCodes == Vector("TRUNCATED"))
    assert(g.records.head.stopReason == "max_tokens" && g.records.head.truncated)
  }

  test("report: latency p50 and p95 are nearest-rank over the counted calls") {
    val clock = new AtomicLong(0L)
    val stub = new StubLlm(clock = Some(clock), latenciesMs = Iterator.from(1).map(_ * 10L))
    val g = guard(stub, config(), () => clock.get)
    g.question = "Q"
    (1 to 10).foreach(_ => g.complete(request("hello")))
    assert(g.records.map(_.latencyMs) == (1 to 10).map(_ * 10L).toVector)
    val r = BedrockSpike.Result(
      config(),
      g.records,
      Vector.empty,
      Vector.empty,
      None,
      g.ledger.spent,
      "m",
      "none",
      ""
    )
    val t = BedrockSpike.report(r)("totals")("latencyMs")
    assert(t("p50").num == 50.0 && t("p95").num == 100.0, t)
  }

  test("report: a ValidationException is flagged for the disabled-thinking field") {
    val stub = new StubLlm(failure =
      Some(ModelCallError.Permanent("ValidationException: status 400, code ValidationException"))
    )
    val g = guard(stub, config())
    g.question = "Q"
    g.complete(request("hello"))
    g.complete(request("again"))
    assert(g.records.forall(_.validationException))
    val r = BedrockSpike.Result(
      config(),
      g.records,
      Vector.empty,
      Vector.empty,
      None,
      g.ledger.spent,
      "m",
      "none",
      ""
    )
    val t = BedrockSpike.report(r)("thinkingField")
    assert(t("validationExceptions").num.toInt == 2 && t("disableThinking").bool)
    val fallback =
      BedrockSpike.report(r.copy(config = config(BedrockSpike.ThinkingFallbackVar -> "1")))
    assert(!fallback("thinkingField")("disableThinking").bool)
  }

  test("report: real characters per token are compared with the assumed 4") {
    val stub = new StubLlm(usage = Some(TokenUsage(1000, 50)))
    val g = guard(stub, config())
    g.question = "Q"
    val sys = Models.SynthesisSystemStart + " " + "s" * 100
    g.complete(request("p" * 3500, system = Some(sys)))
    val r = BedrockSpike.Result(
      config(),
      g.records,
      Vector.empty,
      Vector.empty,
      None,
      g.ledger.spent,
      "m",
      "none",
      ""
    )
    val tc = BedrockSpike.report(r)("tokenConversion")
    val chars = 3500 + sys.length
    assert(tc("synthesisCalls").num.toInt == 1)
    assert(math.abs(tc("observedCharsPerToken").num - chars / 1000.0) < 1e-9, tc)
    assert(tc("assumedCharsPerToken").num == 4.0)
  }

  test("report: the verification outcomes of the synthesized claims are counted by status") {
    val (r, _, _) = baseline
    val j = BedrockSpike.report(r)("verification")
    assert(j.obj.contains("claimsByStatus") && j.obj.contains("claimsByCode") && j.obj.contains(
      "questions"
    ))
    val byState = j("questions").obj.values.map(_.num.toInt).sum
    assert(byState == 15)
    // each synthesized question that was answered carries its claim verdicts
    r.questions.filter(q => q.state == "ANSWERED" && q.synthesized).foreach(q =>
      assert(q.claims.nonEmpty, q)
    )
  }

  test(
    "report: claims are built from typed fields (type, status, codes, filled slot names), and the synthesis prompt is v5 (schema v3)"
  ) {
    val (r, _, _) = baseline
    val j = BedrockSpike.report(r)
    assert(j("synthesisPrompt")("version").str == "answer-synthesis-v6")
    assert(j("synthesisPrompt")("outputSchema").str == "answer-synthesis-output-v3")
    val claims = j("questions").arr.flatMap(_("claims").arr)
    assert(claims.nonEmpty)
    claims.foreach { c =>
      assert(c.obj.keySet == Set("claimType", "status", "codes", "slots"), c.obj.keySet)
    }
    // the stub's reply is one evidence-free LIMITATION record: it fills exactly its code slot
    val answered = r.questions.filter(q => q.state == "ANSWERED" && q.synthesized)
    assert(answered.nonEmpty)
    answered.foreach(q =>
      assert(q.slots == q.claims.map(_ => Vector("limitationCode")), q.toString)
    )
    claims.foreach(c => assert(c("slots").arr.map(_.str) == Vector("limitationCode")))
  }

  test("report: the typed slot names of a record with many slots are listed, in schema order") {
    val claim = scholarchain.rag.answer.SynthesisOutput.decode(
      ujson.read(
        ClaimScript.reply(
          Vector(
            ClaimScript.record(
              "RANKING",
              Vector("ev:v1:" + "a" * 32),
              metric = Some("BRIDGE"),
              metricVersion = Some("metrics-adv-v1"),
              value = Some("3"),
              window = Some("2020-2021"),
              researcherIds = Vector("p1", "p2"),
              rankPositions = Vector(1, 2)
            )
          )
        )
      )
    ).toOption.get.claims.head
    assert(
      BedrockSpike.filledSlots(claim) == Vector(
        "evidenceIds",
        "metric",
        "metricVersion",
        "value",
        "window",
        "researcherIds",
        "rankPositions"
      )
    )
  }

  test("schema: the v3 synthesis schema accepts typed records and refuses a v1-shaped reply") {
    val schema = Phase9Support.library.get("answer-synthesis").get.compiledSchema
    val typed = ClaimScript.reply(
      Vector(ClaimScript.record("LIMITATION", limitationCode = Some("EVIDENCE_INCOMPLETE")))
    )
    assert(BedrockSpike.Validity.check(schema, typed, false) == (true, Vector.empty))
    val v1Shaped = ujson.write(
      ujson.Obj(
        "schemaVersion" -> "answer-synthesis-output-v1",
        "claims" -> ujson.Arr(
          ujson.Obj(
            "claimType" -> "LIMITATION",
            "text" -> "Recorded.",
            "evidenceIds" -> ujson.Arr(),
            "metric" -> ujson.Null,
            "metricVersion" -> ujson.Null,
            "value" -> ujson.Null,
            "window" -> ujson.Null,
            "researcherIds" -> ujson.Arr(),
            "pathNodes" -> ujson.Arr()
          )
        )
      )
    )
    val (valid, codes) = BedrockSpike.Validity.check(schema, v1Shaped, false)
    assert(!valid && codes.nonEmpty, codes)
    // a text field added to an otherwise typed record is refused as an unknown property
    val withText = ujson.read(typed)
    withText("limitationClaims")(0)("text") = "Recorded."
    val (v2, c2) = BedrockSpike.Validity.check(schema, ujson.write(withText), false)
    assert(!v2 && c2.contains("UNKNOWN_PROPERTY"), c2)
  }

  // ------------------------------------------------------------------ diagnostics (phase-14 D-05)

  private def plannerOutputOf(id: String): ujson.Value =
    ujson.read(ujson.write(Phase9Benchmark.entries.find(_.id == id).get.plannerOutput))

  /** Runs one question with a planner that always returns `reply`; the report JSON as well. */
  private def diagRun(id: String, reply: ujson.Value): (BedrockSpike.Result, ujson.Value, StubLlm) =
    val stub = new StubLlm(plannerReply = Some(ujson.write(reply)))
    val r = BedrockSpike.run(stub, config(), Vector(id), _ => ())
    (r, BedrockSpike.report(r), stub)

  private def planCalls(j: ujson.Value): Vector[ujson.Value] =
    j("calls").arr.toVector.filter(_("stage").str == "PLAN")

  private def violationPairs(c: ujson.Value): Vector[(String, String)] =
    c("violations").arr.toVector.map(v => (v("path").str, v("keyword").str))

  test(
    "diagnostics: the report schema id is v3 and every call and question carries the new fields"
  ) {
    assert(BedrockSpike.ReportSchema == "bedrock-spike-report-v3")
    val (r, _, _) = baseline
    val j = BedrockSpike.report(r)
    assert(j("schema").str == "bedrock-spike-report-v3")
    j("calls").arr.foreach { c =>
      assert(
        Vector("violations", "plannerCodes", "planErrors", "typesReturned").forall(c.obj.contains),
        c.obj.keySet
      )
      assert(c("planErrors").arr.isEmpty && c("typesReturned").arr.isEmpty)
    }
    j("questions").arr.foreach { q =>
      val d = q("diagnostics")
      assert(d.obj.keySet == Set("PLAN", "SYNTHESIZE"), d.obj.keySet)
      Vector(
        "calls",
        "violationsByPathKeyword",
        "plannerCodes",
        "harnessCodes",
        "planInvalidByPathCode",
        "typeReturnedByPath"
      ).foreach(k => assert(d("PLAN").obj.contains(k), k))
    }
    // valid scripted replies: no violation and no planner code anywhere
    assert(j("calls").arr.forall(c => c("violations").arr.isEmpty && c("plannerCodes").arr.isEmpty))
  }

  test(
    "diagnostics: a schema-invalid reply records path and keyword (enum, minimum, required) and nothing else"
  ) {
    val reply = plannerOutputOf("M01")
    reply("rankingMetric") = "NONE"
    reply("resultLimit") = 0
    reply.obj.remove("venues")
    val (r, j, _) = diagRun("M01", reply)
    val plan = planCalls(j)
    assert(plan.size == 3, plan.size)
    val expected = Set(
      ("$.rankingMetric", "enum"),
      ("$.resultLimit", "minimum"),
      ("$", "required")
    )
    plan.foreach { c =>
      assert(c("schemaValid").bool == false)
      assert(violationPairs(c).toSet == expected, violationPairs(c))
      assert(c("violations").arr.forall(_.obj.keySet == Set("path", "keyword")))
      assert(c("plannerCodes").arr.map(_.str).toSet == Set("SCHEMA_VIOLATION"), c("plannerCodes"))
    }
    val d = j("questions")(0)("diagnostics")("PLAN")
    assert(d("violationsByPathKeyword")("$.rankingMetric:enum").num == 3.0)
    assert(d("violationsByPathKeyword")("$:required").num == 3.0)
    assert(d("plannerCodes")("SCHEMA_VIOLATION").num == 3.0)
    assert(r.questions.head.state == "ABSTAINED")
    // none of the model's bad values is in the report
    val text = ujson.write(j)
    assert(!text.contains("NONE"), "a model value reached the report")
    println("SAMPLE schema-invalid diagnostics: " + ujson.write(d))
  }

  test("diagnostics: an operation outside the enum is recorded with the operations path and code") {
    val reply = plannerOutputOf("M01")
    reply("operations")(0) = "DROP_EVERYTHING"
    val (_, j, _) = diagRun("M01", reply)
    val c = planCalls(j).head
    assert(violationPairs(c) == Vector(("$.operations[0]", "enum")), violationPairs(c))
    assert(c("plannerCodes").arr.map(_.str) == Vector("OPERATION_NOT_ALLOWED"))
    assert(!ujson.write(j).contains("DROP_EVERYTHING"))
  }

  test(
    "diagnostics: an undeclared key is recorded only as the placeholder; its name and value appear nowhere"
  ) {
    val reply = plannerOutputOf("M01")
    reply("secretKeyXyz") = "leakValue123"
    // v2 is flat: a nested key can only be smuggled inside a `targets` array, itself undeclared now
    reply("targets") = ujson.Arr(ujson.Obj("nestedSecretKey" -> "nestedLeak456"))
    reply("venues.deepLeakKey") = ujson.Arr("arrLeak789")
    val (_, j, _) = diagRun("M01", reply)
    // "venues.deepLeakKey" is an undeclared root key that contains a dot: SchemaCheck's path cannot
    // tell it from venues -> deepLeakKey, so it reads "$.venues.<undeclared>" (still no model text)
    val expected = Set(
      ("$.<undeclared>", "additionalProperties"),
      ("$.venues.<undeclared>", "additionalProperties")
    )
    planCalls(j).foreach { c =>
      assert(violationPairs(c).toSet == expected, violationPairs(c))
      assert(c("plannerCodes").arr.map(_.str) == Vector("UNKNOWN_PROPERTY"))
      assert(c("schemaValid").bool == false)
    }
    val text = ujson.write(j)
    Vector(
      "secretKeyXyz",
      "leakValue123",
      "nestedSecretKey",
      "nestedLeak456",
      "targets",
      "deepLeakKey",
      "arrLeak789"
    ).foreach(n => assert(!text.contains(n), s"$n reached the report"))
  }

  test("diagnostics: sanitizePath keeps only declared names and indexes, and bounds the path") {
    val schema = Phase9Support.library.get("query-planner").get.compiledSchema.schema
    import BedrockSpike.Violations.sanitizePath
    assert(sanitizePath(schema, "$") == "$")
    assert(sanitizePath(schema, "$.researcherNames[3]") == "$.researcherNames[3]")
    // `targets` is no longer a declared name (query-planner-output-v2 is flat)
    assert(sanitizePath(schema, "$.targets[0].researcherNames") == "$.<undeclared>")
    assert(sanitizePath(schema, "$.windows[0].badKey") == "$.windows[0].<undeclared>")
    assert(sanitizePath(schema, "$.nope.targets[0]") == "$.<undeclared>")
    // a model key that begins like a declared name is not taken for it
    assert(sanitizePath(schema, "$.targetsEvil") == "$.<undeclared>")
    assert(sanitizePath(schema, "$.venues[0].x") == "$.venues[0].<undeclared>")
    val long = "$" + (".windows[0]" * 40)
    assert(sanitizePath(schema, long).length <= BedrockSpike.MaxPathChars)
  }

  test("diagnostics: at most 10 violations are kept per call") {
    val reply = plannerOutputOf("M01")
    (1 to 25).foreach(i => reply(s"extra$i") = "v")
    val (_, j, _) = diagRun("M01", reply)
    planCalls(j).foreach { c =>
      assert(c("violations").arr.size == 10, c("violations").arr.size)
      assert(c("violations").arr.forall(v => v("path").str == "$.<undeclared>"))
    }
  }

  test(
    "diagnostics: a schema-valid but semantically rejected reply records the planner's codes (name)"
  ) {
    val reply = plannerOutputOf("D01")
    reply("researcherNames") = ujson.Arr("Zed Nobody")
    val (_, j, stub) = diagRun("D01", reply)
    val plan = planCalls(j)
    assert(plan.size == 3)
    plan.foreach { c =>
      assert(c("schemaValid").bool, "the harness schema check passes: this is a semantic rejection")
      assert(c("violations").arr.isEmpty)
      assert(c("plannerCodes").arr.map(_.str) == Vector("NAME_NOT_IN_QUESTION"), c("plannerCodes"))
    }
    val d = j("questions")(0)("diagnostics")("PLAN")
    assert(d("plannerCodes")("NAME_NOT_IN_QUESTION").num == 3.0)
    assert(d("violationsByPathKeyword").obj.isEmpty)
    // the recorded code is the planner's own: its retry notice (attempts 2 and 3) names it
    val prompts = stub.requests.map(_.prompt)
    assert(!prompts(0).contains("NAME_NOT_IN_QUESTION"))
    assert(
      prompts(1).contains("NAME_NOT_IN_QUESTION") && prompts(2).contains("NAME_NOT_IN_QUESTION")
    )
    assert(!ujson.write(j).contains("Zed Nobody"), "a model value reached the report")
    println("SAMPLE semantic diagnostics: " + ujson.write(d))
  }

  /** A schema-valid reply the planner still refuses after rag-r10 (D-10): a stray `resultLimit` on
    * a single operation that takes no limit. (A stray `rankingMetric` is no longer a refusal: it is
    * dropped and recorded as a normalization.)
    */
  private def refusedM01: ujson.Value =
    val reply = plannerOutputOf("M01")
    reply("operations") = ujson.Arr("MAXIMUM_TEAM_SIZE")
    reply("rankingMetric") = ujson.Null
    reply("resultLimit") = 5
    reply

  test(
    "diagnostics: a stray resultLimit is PLAN_INVALID at decode, with the exact path and rule"
  ) {
    // the planner's Rejection names the rule and the path (rag-r8), and the harness records them
    // (never empty when the planner refused)
    val (_, j, _) = diagRun("M01", refusedM01)
    val plan = planCalls(j)
    assert(plan.size == 3)
    plan.foreach { c =>
      assert(c("schemaValid").bool)
      assert(c("plannerCodes").arr.map(_.str) == Vector("PLAN_INVALID"), c("plannerCodes"))
      assert(
        c("planErrors").arr.map(e => (e("path").str, e("code").str)) ==
          Vector(("$.resultLimit", "RESULT_LIMIT_NO_LIMIT_OPERATION")),
        c("planErrors")
      )
    }
    val d = j("questions")(0)("diagnostics")("PLAN")
    assert(d("plannerCodes")("PLAN_INVALID").num == 3.0)
    assert(
      d("planInvalidByPathCode").obj.toMap.view.mapValues(_.num).toMap ==
        Map("$.resultLimit / RESULT_LIMIT_NO_LIMIT_OPERATION" -> 3.0),
      d("planInvalidByPathCode")
    )
  }

  test(
    "diagnostics: two name-taking operations over two names are PLAN_INVALID; the names are nowhere in the report"
  ) {
    // replaces the v1 case 'a target name missing from the plan researcherNames', which a flat
    // reply cannot express (there is one name list)
    val reply = plannerOutputOf("D01")
    reply("operations") = ujson.Arr("DIRECT_COAUTHORS", "MAXIMUM_TEAM_SIZE")
    reply("researcherNames") = ujson.Arr("Wanda Wrongname", "Carla Cobb")
    val (_, j, _) = diagRun("D01", reply)
    val plan = planCalls(j)
    assert(plan.size == 3)
    plan.foreach { c =>
      assert(c("plannerCodes").arr.map(_.str) == Vector("PLAN_INVALID"), c("plannerCodes"))
      assert(
        c("planErrors").arr.map(e => (e("path").str, e("code").str)) ==
          Vector(("$.researcherNames", "NAME_LIST_SHARED_BY_OPERATIONS")),
        c("planErrors")
      )
    }
    val text = ujson.write(j)
    assert(
      !text.contains("Wanda") && !text.contains("Wrongname"),
      "a model value reached the report"
    )
    assert(!text.contains("Carla Cobb"), "a name reached the report")
  }

  test("diagnostics: two windows without TEMPORAL_COMPARISON record $.windows and Inconsistent") {
    val reply = plannerOutputOf("D01")
    reply("windows") = ujson.Arr("2020-2021", "2020-2020")
    val (_, j, _) = diagRun("D01", reply)
    planCalls(j).foreach { c =>
      assert(c("schemaValid").bool)
      assert(c("plannerCodes").arr.map(_.str).contains("PLAN_INVALID"), c("plannerCodes"))
      assert(
        c("planErrors").arr.map(e => (e("path").str, e("code").str)).toSet ==
          Set(("$.windows", "CORE_VALIDATION / Inconsistent")),
        c("planErrors")
      )
    }
  }

  test("diagnostics: a schema-invalid reply records no plan errors (the validator never runs)") {
    val reply = plannerOutputOf("M01")
    reply("rankingMetric") = "NONE"
    val (_, j, _) = diagRun("M01", reply)
    planCalls(j).foreach(c => assert(c("planErrors").arr.isEmpty, c("planErrors")))
  }

  test(
    "diagnostics: researcherNames returned as a string records the type string, not the content"
  ) {
    val reply = plannerOutputOf("D01")
    reply("researcherNames") = "LeakyNamesContent99"
    val (_, j, _) = diagRun("D01", reply)
    val plan = planCalls(j)
    assert(plan.size == 3)
    plan.foreach { c =>
      assert(violationPairs(c) == Vector(("$.researcherNames", "type")), violationPairs(c))
      assert(
        c("typesReturned").arr.map(t => (t("path").str, t("type").str)) ==
          Vector(("$.researcherNames", "string")),
        c("typesReturned")
      )
      assert(c("planErrors").arr.isEmpty)
    }
    val d = j("questions")(0)("diagnostics")("PLAN")
    assert(d("typeReturnedByPath")("$.researcherNames / string").num == 3.0)
    assert(
      !ujson.write(j).contains("LeakyNamesContent99"),
      "the returned value reached the report"
    )
    println("SAMPLE type diagnostics: " + ujson.write(d))
  }

  test("diagnostics: the retired targets key (the Nova string shape) is only an undeclared key") {
    val reply = plannerOutputOf("D01")
    reply("targets") = "LeakyTargetsContent99"
    val (_, j, _) = diagRun("D01", reply)
    val plan = planCalls(j)
    assert(plan.size == 3)
    plan.foreach { c =>
      assert(
        violationPairs(c) == Vector(("$.<undeclared>", "additionalProperties")),
        violationPairs(c)
      )
      assert(c("plannerCodes").arr.map(_.str) == Vector("UNKNOWN_PROPERTY"))
      assert(c("typesReturned").arr.isEmpty && c("planErrors").arr.isEmpty)
    }
    assert(!ujson.write(j).contains("LeakyTargetsContent99"), "the value reached the report")
  }

  test("diagnostics: the JSON type names of every kind, never a value") {
    import BedrockSpike.Violations.typeName
    assert(typeName(ujson.Str("secret")) == "string")
    assert(typeName(ujson.Obj("k" -> "v")) == "object")
    assert(typeName(ujson.Arr(1)) == "array")
    assert(typeName(ujson.Num(3)) == "integer")
    assert(typeName(ujson.Num(3.5)) == "number")
    assert(typeName(ujson.True) == "boolean")
    assert(typeName(ujson.Null) == "null")
    // through the schema walk: an object where an array is declared, a number where a string is
    val reply = plannerOutputOf("D01")
    reply("windows") = ujson.Obj("startYear" -> 2020)
    reply("topics") = 5
    val (_, j, _) = diagRun("D01", reply)
    val got = planCalls(j).head("typesReturned").arr.map(t => (t("path").str, t("type").str)).toSet
    assert(got == Set(("$.windows", "object"), ("$.topics", "integer")), got)
  }

  test("diagnostics: a type violation under an undeclared key is not located, so no type is kept") {
    val reply = plannerOutputOf("D01")
    reply("targets") = ujson.Arr(ujson.Obj("nestedSecretKey" -> ujson.Obj("a" -> 1)))
    val (_, j, _) = diagRun("D01", reply)
    planCalls(j).foreach(c => assert(c("typesReturned").arr.isEmpty, c("typesReturned")))
  }

  test("diagnostics: sanitizePlanPath keeps declared plan fields and indexes, bounds the path") {
    import BedrockSpike.sanitizePlanPath
    assert(sanitizePlanPath("$") == "$")
    assert(sanitizePlanPath("$.targets[0].rankingMetric") == "$.targets[0].rankingMetric")
    assert(sanitizePlanPath("$.limits.graphLimit") == "$.limits.graphLimit")
    assert(sanitizePlanPath("$.provenance.runId") == "$.provenance.runId")
    assert(sanitizePlanPath("$.targets[0].Zed Nobody") == "$.targets[0].<undeclared>")
    assert(sanitizePlanPath("$.targets[0]['Zed Nobody']") == "$.targets[0].<undeclared>")
    assert(sanitizePlanPath("$.modelSays") == "$.<undeclared>")
    assert(sanitizePlanPath("$" + ".windows[0]" * 60).length <= BedrockSpike.MaxPathChars)
  }

  test("diagnostics: at most 10 plan errors are kept per call, as path and code only") {
    val many = (1 to 25).map(i => BedrockSpike.PathCode(s"$$.windows[$i]", "Inconsistent")).toVector
    val g = guard(new StubLlm(plannerReply = Some("{}")), config())
    g.question = "Q"
    g.plannerValidator = Some(_ => Vector("PLAN_INVALID"))
    g.planErrorValidator = Some(_ => many)
    g.complete(request("plan"))
    val rec = g.records.head
    assert(rec.planErrors.size == BedrockSpike.MaxViolationsPerCall, rec.planErrors.size)
    assert(rec.planErrors == many.take(10))
    // any refusal keeps its errors (not only PLAN_INVALID): the planner codes are not empty
    val g2 = guard(new StubLlm(plannerReply = Some("{}")), config())
    g2.question = "Q"
    g2.plannerValidator = Some(_ => Vector("NAME_NOT_IN_QUESTION"))
    g2.planErrorValidator = Some(_ => many)
    g2.complete(request("plan"))
    assert(g2.records.head.planErrors == many.take(10))
    // an accepted reply (no planner code) keeps none
    val g4 = guard(new StubLlm(plannerReply = Some("{}")), config())
    g4.question = "Q"
    g4.plannerValidator = Some(_ => Vector.empty)
    g4.planErrorValidator = Some(_ => many)
    g4.complete(request("plan"))
    assert(g4.records.head.planErrors.isEmpty)
    // a throwing validator never breaks the call
    val g3 = guard(new StubLlm(plannerReply = Some("{}")), config())
    g3.question = "Q"
    g3.plannerValidator = Some(_ => Vector("TARGET_MISSING"))
    g3.planErrorValidator = Some(_ => throw new RuntimeException("boom"))
    assert(g3.complete(request("plan")).isRight && g3.records.head.planErrors.isEmpty)
  }

  test("diagnostics: a year not in the question records YEAR_NOT_IN_QUESTION") {
    val reply = plannerOutputOf("D01")
    reply("windows")(0) = "1999-2021"
    val (_, j, stub) = diagRun("D01", reply)
    planCalls(j).foreach { c =>
      assert(c("schemaValid").bool && c("violations").arr.isEmpty)
      assert(c("plannerCodes").arr.map(_.str) == Vector("YEAR_NOT_IN_QUESTION"), c("plannerCodes"))
    }
    assert(stub.requests(1).prompt.contains("YEAR_NOT_IN_QUESTION"))
  }

  test(
    "diagnostics: an empty targets array is only an undeclared key; TARGET_MISSING cannot occur"
  ) {
    // v2 derives every target in code, so a flat reply cannot lack one: TARGET_MISSING is not
    // expressible any more (it was: `targets = []` on a DIRECT_COAUTHORS plan in v1)
    val reply = plannerOutputOf("D01")
    reply("targets") = ujson.Arr()
    val (_, j, stub) = diagRun("D01", reply)
    planCalls(j).foreach { c =>
      assert(c("plannerCodes").arr.map(_.str) == Vector("UNKNOWN_PROPERTY"), c("plannerCodes"))
    }
    assert(!stub.requests(1).prompt.contains("TARGET_MISSING"))
  }

  test("diagnostics: an accepted reply records no planner code, and not-JSON records NOT_JSON") {
    val (_, j, _) = diagRun("D01", plannerOutputOf("D01"))
    val c = planCalls(j)
    assert(c.size == 1 && c.head("plannerCodes").arr.isEmpty && c.head("violations").arr.isEmpty)
    val stub = new StubLlm(plannerReply = Some("not json at all"))
    val r = BedrockSpike.run(stub, config(), Vector("M01"), _ => ())
    val calls = BedrockSpike.report(r)("calls").arr.toVector.filter(_("stage").str == "PLAN")
    calls.foreach { x =>
      assert(x("plannerCodes").arr.map(_.str) == Vector("NOT_JSON") && x("violations").arr.isEmpty)
    }
    assert(!ujson.write(BedrockSpike.report(r)).contains("not json at all"))
  }

  test("diagnostics: every code recorded is a fixed wire of the planner's RejectionCode") {
    val wires = scholarchain.rag.plan.RejectionCode.values.map(_.wire).toSet
    val reply = plannerOutputOf("D01")
    reply("researcherNames") = ujson.Arr("Zed Nobody")
    val (_, j, _) = diagRun("D01", reply)
    val codes = j("calls").arr.flatMap(_("plannerCodes").arr.map(_.str))
    assert(codes.nonEmpty && codes.forall(wires.contains), codes)
  }

  test("diagnostics: the bound is 60 calls; the cost cap still stops calls before 60") {
    assert(Config.parse(env(BedrockSpike.MaxCallsVar -> "60")).isRight)
    assert(Config.parse(env(BedrockSpike.MaxCallsVar -> "61")).isLeft)
    val stub = new StubLlm(usage = None)
    val g = guard(
      stub,
      config(BedrockSpike.MaxCostVar -> "0.01", BedrockSpike.OutputRateVar -> "3")
    )
    g.question = "Q"
    val outcomes = (1 to 60).map(_ => g.complete(request("p" * 1000, maxOut = 1000)))
    assert(g.stoppedBy.contains("COST_CAP"), g.stoppedBy)
    assert(stub.calls.get == 2, stub.calls.get)
    assert(g.ledger.spent <= BigDecimal("0.01"), g.ledger.spent)
    assert(outcomes.exists(_.isLeft))
  }

  test("diagnostics: the live spec still cancels without the opt-in variable") {
    val (events, built) = runLive(Map.empty)
    assert(events.collect { case c: TestCanceled => c }.size == 1)
    assert(built.get == 0)
  }

  // ------------------------------------------------------------------ rag-r8 diagnostics (pathCode, capture, served windows)

  test("diagnostics: an accepted reply records no plan error and no planInvalidByPathCode") {
    val (_, j, _) = diagRun("D01", plannerOutputOf("D01"))
    val c = planCalls(j)
    assert(c.size == 1)
    assert(c.head("planErrors").arr.isEmpty && c.head("plannerCodes").arr.isEmpty)
    val d = j("questions")(0)("diagnostics")("PLAN")
    assert(d("planInvalidByPathCode").obj.isEmpty && d("plannerCodes").obj.isEmpty)
  }

  test("diagnostics: a grounding refusal (name) also records its exact path and code") {
    val reply = plannerOutputOf("D01")
    reply("researcherNames") = ujson.Arr("Zed Nobody")
    val (_, j, _) = diagRun("D01", reply)
    planCalls(j).foreach { c =>
      assert(
        c("planErrors").arr.map(e => (e("path").str, e("code").str)) ==
          Vector(("$.researcherNames[0]", "NAME_NOT_IN_QUESTION")),
        c("planErrors")
      )
    }
    val d = j("questions")(0)("diagnostics")("PLAN")
    assert(d("planInvalidByPathCode")("$.researcherNames[0] / NAME_NOT_IN_QUESTION").num == 3.0)
    assert(!ujson.write(j).contains("Zed Nobody"), "a model value reached the report")
  }

  test("diagnostics: a stray resultLimit on a plan with no limit operation records its rule") {
    // MAXIMUM_TEAM_SIZE takes no limit (rag-r8: a stray resultLimit on a single such operation)
    val reply = plannerOutputOf("M01")
    reply("operations") = ujson.Arr("MAXIMUM_TEAM_SIZE")
    reply("rankingMetric") = ujson.Null
    reply("resultLimit") = 5
    val (_, j, _) = diagRun("M01", reply)
    planCalls(j).foreach { c =>
      assert(
        c("planErrors").arr.map(e => (e("path").str, e("code").str)) ==
          Vector(("$.resultLimit", "RESULT_LIMIT_NO_LIMIT_OPERATION")),
        c("planErrors")
      )
    }
  }

  private val queryPlanner = Phase9Support.library.get("query-planner").get

  private def sinceReply(name: String): ujson.Value =
    val reply = plannerOutputOf("D01")
    reply("researcherNames") = ujson.Arr(name)
    reply("windows") = ujson.Arr("2015-9999")
    reply("topics") = ujson.Arr()
    reply("venues") = ujson.Arr()
    reply("institutions") = ujson.Arr()
    reply

  test("diagnostics: the served windows are passed, so a 'since 2015' reply is not mis-reported") {
    val name = plannerOutputOf("D01")("researcherNames")(0).str
    val question = s"Who are the direct coauthors of $name since 2015?"
    val text = ujson.write(sinceReply(name))
    val lim = Phase9Support.limits()
    def codes(served: Vector[String]) = BedrockSpike.plannerCodesFor(
      queryPlanner.compiledSchema,
      text,
      question,
      "q-since",
      lim,
      queryPlanner.version,
      "v1",
      served
    )
    def errors(served: Vector[String]) = BedrockSpike.planErrorsFor(
      queryPlanner.compiledSchema,
      text,
      question,
      "q-since",
      lim,
      queryPlanner.version,
      "v1",
      served
    )
    // the harness default is the session's served windows (W1 and W2): accepted, nothing recorded
    assert(BedrockSpike.servedWindows == Vector("2020-2021", "2022-2023"))
    assert(codes(BedrockSpike.servedWindows) == Vector.empty, codes(BedrockSpike.servedWindows))
    assert(errors(BedrockSpike.servedWindows) == Vector.empty)
    val defaulted = BedrockSpike.plannerCodesFor(
      queryPlanner.compiledSchema,
      text,
      question,
      "q-since",
      lim,
      queryPlanner.version,
      "v1"
    )
    assert(defaulted == Vector.empty, defaulted)
    // the same reply with no served window is the real refusal, named exactly
    assert(codes(Vector.empty) == Vector("PLAN_INVALID"), codes(Vector.empty))
    assert(
      errors(Vector.empty) == Vector(BedrockSpike.PathCode(
        "$.windows[0]",
        "OPEN_WINDOW_NOT_SERVED"
      )),
      errors(Vector.empty)
    )
  }

  test("pacing: the interval is an integer from 0 to 60000, default 0 (off)") {
    assert(BedrockSpike.MinCallIntervalVar == "SCHOLARCHAIN_SPIKE_MIN_CALL_INTERVAL_MS")
    assert(config().minCallIntervalMs == 0L)
    assert(config(BedrockSpike.MinCallIntervalVar -> "3500").minCallIntervalMs == 3500L)
    assert(config(BedrockSpike.MinCallIntervalVar -> "60000").minCallIntervalMs == 60000L)
    Vector("-1", "60001", "abc", "2.5").foreach { bad =>
      val r = Config.parse(env(BedrockSpike.MinCallIntervalVar -> bad))
      assert(r.isLeft, s"interval '$bad' was accepted")
      assert(r.left.toOption.get.exists(_.contains(BedrockSpike.MinCallIntervalVar)), r.toString)
    }
  }

  test("pacing: with 3000 ms and a fake clock, consecutive calls are at least 3000 ms apart") {
    val now = new AtomicLong(1000L)
    val slept = mutable.ArrayBuffer.empty[Long]
    val starts = mutable.ArrayBuffer.empty[Long]
    val inner = new LlmPort:
      val model: LlmModelIdentity = stubModel
      def complete(r: LlmRequest) =
        starts += now.get
        now.addAndGet(100L) // the call itself takes 100 ms
        Right(LlmResponse("{}", stubModel, Some(TokenUsage(1, 1)), false))
    val g = new GuardedLlm(
      inner,
      new Ledger(config(BedrockSpike.MinCallIntervalVar -> "3000")),
      Phase9Support.library.get("query-planner").get.compiledSchema,
      Phase9Support.library.get("answer-synthesis").get.compiledSchema,
      capture = None,
      sleeper = ms =>
        slept += ms
        now.addAndGet(ms)
      ,
      pacingClockMs = () => now.get
    )
    g.question = "Q"
    g.complete(request("a"))
    g.complete(request("b", system = Some(Models.SynthesisSystemStart + " s")))
    g.complete(request("c"))
    assert(starts.size == 3)
    assert(starts.zip(starts.tail).forall((a, b) => b - a >= 3000L), starts)
    // the first call never waits; each later call waits the remainder (3000 - 100 ms of the call)
    assert(slept.toVector == Vector(2900L, 2900L), slept)
    assert(g.pacedWaits == 2)
  }

  test("pacing: with 0 there are no waits, and a call that is slow enough does not wait") {
    val now = new AtomicLong(0L)
    val slept = mutable.ArrayBuffer.empty[Long]
    def mk(interval: String) = new GuardedLlm(
      new StubLlm(),
      new Ledger(config(BedrockSpike.MinCallIntervalVar -> interval)),
      Phase9Support.library.get("query-planner").get.compiledSchema,
      Phase9Support.library.get("answer-synthesis").get.compiledSchema,
      sleeper = ms => slept += ms,
      pacingClockMs = () => now.get
    )
    val off = mk("0")
    off.question = "Q"
    (1 to 5).foreach(_ => off.complete(request("x")))
    assert(slept.isEmpty && off.pacedWaits == 0)
    // 3000 ms between calls already: no wait is needed
    val on = mk("3000")
    on.question = "Q"
    on.complete(request("x"))
    now.addAndGet(3000L)
    on.complete(request("y"))
    assert(slept.isEmpty && on.pacedWaits == 0)
  }

  test(
    "pacing: a refused call (call cap) does not wait, and the report records interval and waits"
  ) {
    val now = new AtomicLong(0L)
    val slept = mutable.ArrayBuffer.empty[Long]
    val stub = new StubLlm()
    val cfg = config(BedrockSpike.MinCallIntervalVar -> "3500", BedrockSpike.MaxCallsVar -> "2")
    val r = BedrockSpike.run(
      stub,
      cfg,
      Vector("D01", "M01"),
      _ => (),
      sleeper = ms =>
        slept += ms
        now.addAndGet(ms)
      ,
      pacingClockMs = () => now.get
    )
    assert(stub.calls.get == 2)
    assert(r.pacedWaits == 1 && slept.toVector == Vector(3500L), (r.pacedWaits, slept))
    val j = BedrockSpike.report(r)
    assert(j("pacing")("minCallIntervalMs").num == 3500.0 && j("pacing")("pacedWaits").num == 1.0)
    // off by default: the report says 0 and 0
    val j0 = BedrockSpike.report(baseline._1)
    assert(j0("pacing")("minCallIntervalMs").num == 0.0 && j0("pacing")("pacedWaits").num == 0.0)
  }

  // ------------------------------------------------------------------ rag-r10 / D-10 replay

  private val strayMetric = "MAXIMUM_COAUTHORS_ON_ONE_PAPER"

  /** The nine reply SHAPES of spike 7 (operations, names, windows, topics, the stray rankingMetric,
    * resultLimit null), rebuilt by hand from the structure of the captured raw replies. Only these
    * fixture-name shapes are committed; no captured file, prompt or model text is copied.
    */
  private val spike7Shapes: Vector[
    (String, Vector[String], Vector[String], Vector[String], Vector[String])
  ] =
    Vector(
      ("M01", Vector("MAXIMUM_TEAM_SIZE"), Vector("Alice Arden"), Vector.empty, Vector.empty),
      (
        "P01",
        Vector("SHORTEST_PATH"),
        Vector("Alice Arden", "Renée Roux"),
        Vector.empty,
        Vector.empty
      ),
      (
        "P02",
        Vector("SHORTEST_PATH"),
        Vector("Alice Arden", "Gus Gale"),
        Vector.empty,
        Vector.empty
      ),
      (
        "CM01",
        Vector("COMMUNITY_COMPARISON"),
        Vector("Alice Arden", "Carla Cobb"),
        Vector.empty,
        Vector.empty
      ),
      (
        "T01",
        Vector("TEMPORAL_COMPARISON"),
        Vector("Alice Arden"),
        Vector("2020-2021", "2022-2023"),
        Vector.empty
      ),
      (
        "TF01",
        Vector("DIRECT_COAUTHORS", "TOPIC_FILTER"),
        Vector("Alice Arden"),
        Vector("2020-2021"),
        Vector("graph mining")
      ),
      (
        "S01",
        Vector("SEMANTIC_EXPLANATION"),
        Vector("Alice Arden", "Bruno Brandt"),
        Vector.empty,
        Vector.empty
      ),
      ("A01", Vector("MAXIMUM_TEAM_SIZE"), Vector("Sam Lee"), Vector.empty, Vector.empty),
      (
        "I01",
        Vector("DIRECT_COAUTHORS"),
        Vector("Alice Arden"),
        Vector("2020-2021"),
        Vector.empty
      )
    )

  private def shapeReply(
      ops: Vector[String],
      names: Vector[String],
      windows: Vector[String],
      topics: Vector[String],
      metric: ujson.Value
  ): ujson.Value =
    def arr(xs: Vector[String]) = ujson.Arr.from(xs.map(ujson.Str(_)))
    ujson.Obj(
      "schemaVersion" -> "query-planner-output-v2",
      "operations" -> arr(ops),
      "researcherNames" -> arr(names),
      "rankingMetric" -> metric,
      "resultLimit" -> ujson.Null,
      "windows" -> arr(windows),
      "topics" -> arr(topics),
      "institutions" -> ujson.Arr(),
      "venues" -> ujson.Arr()
    )

  test("replay D-10: the nine spike 7 shapes are ACCEPTED with the normalization recorded") {
    assert(spike7Shapes.map(_._1) == Vector(
      "M01",
      "P01",
      "P02",
      "CM01",
      "T01",
      "TF01",
      "S01",
      "A01",
      "I01"
    ))
    spike7Shapes.foreach { (id, ops, names, windows, topics) =>
      val reply = shapeReply(ops, names, windows, topics, ujson.Str(strayMetric))
      val (r, j, stub) = diagRun(id, reply)
      val plan = planCalls(j)
      // one attempt: accepted at once, no retry
      assert(plan.size == 1 && stub.requests.size >= 1, s"$id: ${plan.size} planner calls")
      plan.foreach { c =>
        assert(c("plannerCodes").arr.isEmpty, s"$id: ${c("plannerCodes")}")
        assert(c("planErrors").arr.isEmpty, s"$id: ${c("planErrors")}")
        assert(
          c("normalizations").arr.map(_.str) == Vector("$.rankingMetric / RANKING_METRIC_IGNORED"),
          s"$id: ${c("normalizations")}"
        )
      }
      val q = j("questions")(0)
      assert(
        q("diagnostics")("PLAN")("normalizations").obj.toMap.view.mapValues(_.num).toMap ==
          Map("$.rankingMetric / RANKING_METRIC_IGNORED" -> 1.0),
        id
      )
      assert(
        q("normalizations").obj.toMap.view.mapValues(_.num).toMap ==
          Map("$.rankingMetric / RANKING_METRIC_IGNORED" -> 1.0),
        id
      )
      assert(q("diagnostics")("PLAN")("planInvalidByPathCode").obj.isEmpty, id)
      assert(
        !r.questions.head.reasonCode.contains("PLANNER_OUTPUT_REJECTED"),
        (id, r.questions.head)
      )
    }
  }

  test("replay D-10: a null metric on the same shapes records no normalization") {
    spike7Shapes.foreach { (id, ops, names, windows, topics) =>
      val (_, j, _) = diagRun(id, shapeReply(ops, names, windows, topics, ujson.Null))
      val plan = planCalls(j)
      assert(plan.size == 1 && plan.head("normalizations").arr.isEmpty, id)
      assert(plan.head("plannerCodes").arr.isEmpty, id)
    }
  }

  test("replay D-10: ranking operations stay strict (wrong or missing metric is still refused)") {
    // BRIDGE_RANKING with a metric that is not the bridge metric
    val bridge = plannerOutputOf("B01")
    bridge("rankingMetric") = "K_CORE"
    val (_, jb, _) = diagRun("B01", bridge)
    planCalls(jb).foreach { c =>
      assert(c("plannerCodes").arr.map(_.str) == Vector("PLAN_INVALID"), c("plannerCodes"))
      assert(
        c("planErrors").arr.map(e => (e("path").str, e("code").str)) ==
          Vector(("$.rankingMetric", "RANKING_METRIC_NOT_FOR_OPERATIONS")),
        c("planErrors")
      )
      assert(c("normalizations").arr.isEmpty)
    }
    // RESEARCHER_RANKING with no metric
    val ranking = plannerOutputOf("R01")
    ranking("rankingMetric") = ujson.Null
    val (_, jr, _) = diagRun("R01", ranking)
    val rc = planCalls(jr)
    assert(rc.size == 3)
    rc.foreach { c =>
      assert(c("plannerCodes").arr.map(_.str) == Vector("PLAN_INVALID"), c("plannerCodes"))
      assert(c("planErrors").arr.nonEmpty, c("planErrors"))
      assert(c("normalizations").arr.isEmpty)
    }
  }

  test("replay D-10: the accepted benchmark replies record no normalization anywhere") {
    val (r, _, _) = baseline
    val j = BedrockSpike.report(r)
    assert(j("calls").arr.forall(_("normalizations").arr.isEmpty))
    assert(j("questions").arr.forall(_("normalizations").obj.isEmpty))
  }

  test("capture: the flag is on only for the exact value 1 and defaults to off") {
    assert(BedrockSpike.CaptureRawVar == "SCHOLARCHAIN_SPIKE_CAPTURE_RAW")
    assert(!BedrockSpike.captureRawOn(Map.empty))
    Vector("", "0", "true", "yes", "11").foreach(v =>
      assert(!BedrockSpike.captureRawOn(Map(BedrockSpike.CaptureRawVar -> v)), v)
    )
    assert(BedrockSpike.captureRawOn(Map(BedrockSpike.CaptureRawVar -> "1")))
    assert(BedrockSpike.captureRawOn(Map(BedrockSpike.CaptureRawVar -> " 1 ")))
  }

  test("capture: with capture off a run writes no raw file anywhere under the report directory") {
    val before = Option(BedrockSpike.reportDir.toFile.listFiles).map(_.map(_.getName).toSet)
    val stub = new StubLlm(plannerReply = Some(ujson.write(refusedM01)))
    BedrockSpike.run(stub, config(), Vector("M01"), _ => ())
    val after = Option(BedrockSpike.reportDir.toFile.listFiles).map(_.map(_.getName).toSet)
    assert(after == before, (before, after))
    // no NEW raw directory (a directory left by an earlier live spike is not this run's)
    val fresh = after.getOrElse(Set.empty[String]) -- before.getOrElse(Set.empty[String])
    assert(!fresh.exists(_.startsWith("raw-")), fresh)
  }

  test("capture: with capture on each planner attempt writes its raw reply, codes and no prompt") {
    val dir = MrFixture.tempDir("bedrock-spike-raw")
    val replyText = ujson.write(refusedM01)
    val stub = new StubLlm(plannerReply = Some(replyText))
    val r = BedrockSpike.run(
      stub,
      config(),
      Vector("M01"),
      _ => (),
      capture = Some(new BedrockSpike.RawCapture(dir))
    )
    val files = Files.list(dir).toArray.map(_.toString).toVector.sorted
    assert(
      files.map(f => java.nio.file.Paths.get(f).getFileName.toString) == Vector(
        "M01-attempt1.json",
        "M01-attempt2.json",
        "M01-attempt3.json"
      ),
      files
    )
    val prompts = stub.requests.flatMap(q => Vector(q.prompt) ++ q.system.toVector)
    files.zipWithIndex.foreach { (f, i) =>
      val text = new String(Files.readAllBytes(java.nio.file.Paths.get(f)), UTF_8)
      val doc = ujson.read(text)
      assert(doc("questionId").str == "M01" && doc("attempt").num.toInt == i + 1)
      assert(
        doc("pathCodes").arr.map(_.str) ==
          Vector("$.resultLimit / RESULT_LIMIT_NO_LIMIT_OPERATION"),
        doc("pathCodes")
      )
      assert(doc("plannerCodes").arr.map(_.str) == Vector("PLAN_INVALID"))
      assert(doc("raw").str == replyText && !doc("cut").bool)
      assert(
        doc.obj.keySet == Set(
          "questionId",
          "attempt",
          "pathCodes",
          "plannerCodes",
          "rawChars",
          "cut",
          "raw"
        ),
        doc.obj.keySet
      )
      // never the prompt text, the system text, or a credential name
      prompts.foreach(p => assert(!text.contains(p.take(60)), "prompt text in a raw file"))
      Vector("AWS_PROFILE", "AWS_SECRET", "AWS_ACCESS", "SessionToken").foreach(n =>
        assert(!text.contains(n), s"$n in a raw file")
      )
    }
    assert(r.records.count(c => c.counted && c.stage == BedrockSpike.PlanStage) == 3)
  }

  test(
    "capture: only planner replies are captured (synthesis replies are not), accepted ones have no path codes"
  ) {
    val dir = MrFixture.tempDir("bedrock-spike-raw-ok")
    val stub = new StubLlm()
    val r = BedrockSpike.run(
      stub,
      config(),
      Vector("D01"),
      _ => (),
      capture = Some(new BedrockSpike.RawCapture(dir))
    )
    val files = Files.list(dir).toArray.map(_.toString).toVector
    assert(files.size == r.records.count(c => c.counted && c.stage == BedrockSpike.PlanStage))
    assert(files.size == 1)
    val doc = ujson.read(new String(Files.readAllBytes(java.nio.file.Paths.get(files.head)), UTF_8))
    assert(doc("pathCodes").arr.isEmpty && doc("plannerCodes").arr.isEmpty)
    assert(!doc("raw").str.contains("limitationClaims"), "a synthesis reply was captured")
  }

  test("capture: a reply longer than the bound is cut, and the cut is recorded") {
    val dir = MrFixture.tempDir("bedrock-spike-raw-cut")
    val cap = new BedrockSpike.RawCapture(dir, maxChars = 50)
    val file = cap.write("Q/../x", 2, Vector("$ / NOT_JSON"), Vector("NOT_JSON"), "z" * 500)
    assert(file.exists(_.getParent == dir), file)
    // the question id cannot steer the file out of the directory
    assert(file.get.getFileName.toString == "Q____x-attempt2.json", file)
    val doc = ujson.read(new String(Files.readAllBytes(file.get), UTF_8))
    assert(doc("raw").str.length == 50 && doc("rawChars").num.toInt == 500 && doc("cut").bool)
    assert(BedrockSpike.RawCapture.MaxReplyChars == 20000)
  }

  test("capture: the raw directory lies under the gitignored spike report directory") {
    val cap = BedrockSpike.RawCapture.under(MrFixture.tempDir("bedrock-spike-base"))
    assert(cap.dir.getFileName.toString.startsWith("raw-"))
    val base = BedrockSpike.reportDir
    assert(base == MrFixture.repoRoot.resolve("tests").resolve("target").resolve("bedrock-spike"))
    assert(base.startsWith(MrFixture.repoRoot.resolve("tests").resolve("target")))
  }

  // ------------------------------------------------------------------ output hygiene

  test(
    "output: no question, prompt or answer text is printed; answers go only to the report file"
  ) {
    val (r, lines, stub) = baseline
    assert(lines.nonEmpty && lines.forall(_.startsWith("SPIKE")))
    val printed = lines.mkString("\n")
    // none of the 15 questions, none of the answer texts, none of the prompts
    Phase9Benchmark.entries.foreach(e =>
      assert(!printed.contains(e.question), s"question ${e.id} was printed")
    )
    r.answers.foreach((id, text) => assert(!printed.contains(text), s"answer of $id was printed"))
    stub.requests.take(3).foreach(q => assert(!printed.contains(q.prompt.take(80))))
    // the printed numbers are the report's numbers
    val calls = r.records.count(_.counted)
    assert(printed.contains(s"calls=$calls"), printed)
    // the file holds the answer text
    val dir = MrFixture.tempDir("bedrock-spike-report")
    val file = BedrockSpike.write(r, dir)
    val doc = ujson.read(new String(Files.readAllBytes(file), UTF_8))
    assert(doc("schema").str == BedrockSpike.ReportSchema)
    assert(doc("answers").arr.size == r.answers.size && r.answers.nonEmpty)
    assert(doc("answers").arr.map(_("text").str).toSet == r.answers.map(_._2).toSet)
  }

  test("output: the report directory is build output below tests/target, which git ignores") {
    val dir = BedrockSpike.reportDir
    assert(dir == MrFixture.repoRoot.resolve("tests").resolve("target").resolve("bedrock-spike"))
    val ignore = new String(Files.readAllBytes(MrFixture.repoRoot.resolve(".gitignore")), UTF_8)
    assert(ignore.linesIterator.exists(l => l.trim == "target/" || l.trim == "target"), ignore)
  }

  test("output: the report holds no prompt text (only counts, IDs, codes and the answers)") {
    val (r, _, stub) = baseline
    val text = ujson.write(BedrockSpike.report(r))
    stub.requests.foreach(q =>
      assert(!text.contains(q.prompt.take(200)), "a prompt is in the report")
    )
    r.records.foreach(c => assert(c.error.forall(_.length <= 220)))
  }

  // ------------------------------------------------------------------ source hygiene

  private val harnessFiles = Vector(
    "tests/integration/scholarchain/tests/support/BedrockSpike.scala",
    "tests/integration/scholarchain/tests/integration/BedrockSpikeLiveSpec.scala"
  )

  test("hygiene: the harness sources hold names only: no secret, key, ARN or account number") {
    // assembled at run time so that this file does not contain what it looks for
    val arn = "arn" + ":aws"
    val needles =
      Vector(arn, "AKIA", "ASIA", "aws_secret", "aws_access_key", "-----BEGIN", "password")
    harnessFiles.foreach { f =>
      val src = new String(Files.readAllBytes(MrFixture.repoRoot.resolve(f)), UTF_8)
      needles.foreach(n => assert(!src.contains(n), s"$f contains $n"))
      assert("[0-9]{12}".r.findFirstIn(src).isEmpty, s"$f contains a 12-digit number")
      assert(!src.contains("\r"), s"$f has CR bytes")
    }
  }

  test("hygiene: a planted ARN and a planted 12-digit number would be found by the scan") {
    val needle = "arn" + ":aws"
    val planted = s"val role = \"$needle:iam::123456789012:role/x\""
    assert(planted.contains(needle) && "[0-9]{12}".r.findFirstIn(planted).isDefined)
  }

  test("hygiene: the harness reads the environment variable names the plan documents") {
    val src = new String(
      Files.readAllBytes(MrFixture.repoRoot.resolve(harnessFiles.head)),
      UTF_8
    )
    Vector(
      "SCHOLARCHAIN_BEDROCK_SPIKE",
      "SCHOLARCHAIN_SPIKE_INPUT_USD_PER_MTOK",
      "SCHOLARCHAIN_SPIKE_OUTPUT_USD_PER_MTOK",
      "SCHOLARCHAIN_SPIKE_MAX_COST_USD",
      "SCHOLARCHAIN_SPIKE_MAX_CALLS",
      "AWS_PROFILE"
    ).foreach(n => assert(src.contains(n), n))
    assert(BedrockSpike.HardMaxCalls == 60 && BedrockSpike.HardMaxCostUsd == BigDecimal(5))
  }
end BedrockSpikeHarnessSpec
