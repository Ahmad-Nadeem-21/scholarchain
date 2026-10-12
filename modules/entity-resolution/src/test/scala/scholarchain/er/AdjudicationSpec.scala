package scholarchain.er

import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.CanonicalOrder
import scholarchain.core.model.*
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given
import scholarchain.er.ErFixtures.*
import scholarchain.er.adjudication.*
import scholarchain.er.model.{MatchPath, PairKey}

/** LLM adjudication with a deterministic fake model. No live model is called anywhere. */
class AdjudicationSpec extends AnyFunSuite:

  // Equal names with one shared coauthor of three (non-name evidence): the score lands in the
  // researcher LLM band and the pair passes the er-policy-v2 eligibility gate.
  private val a = work(
    "doi:10.99999/p1",
    SourceType.Crossref,
    "Alpha Graphs",
    Some(2019),
    Vector(A("Bexley Tamarind"), A("Alda Quorvane"), A("Zoe Voel")),
    doi = Some("10.99999/p1"),
    venueName = Some("J One")
  )
  private val b = work(
    "doi:10.99999/p2",
    SourceType.Crossref,
    "Beta Trees",
    Some(2020),
    Vector(A("Bexley Tamarind"), A("Alda Quorvane"), A("Pell Ruskin")),
    doi = Some("10.99999/p2"),
    venueName = Some("J Two")
  )
  private val c = ctx(Vector(a, b))
  private def pairOf(x: String, y: String) =
    val (l, r) = CanonicalOrder.pair(x, y).fold(sys.error, identity)
    PairKey(MatchCandidateType.MentionMention, l, r)
  private val pair = pairOf(mention(a, 1), mention(b, 1))

  // The P1 fixture: two single-author works with an equal name and nothing else in common.
  private val p1a = work(
    "doi:10.99999/q1",
    SourceType.Crossref,
    "Alpha Graphs",
    Some(2019),
    Vector(A("Bexley Tamarind")),
    doi = Some("10.99999/q1"),
    venueName = Some("J One")
  )
  private val p1b = work(
    "doi:10.99999/q2",
    SourceType.Crossref,
    "Beta Trees",
    Some(2020),
    Vector(A("Bexley Tamarind")),
    doi = Some("10.99999/q2"),
    venueName = Some("J Two")
  )
  private val p1c = ctx(Vector(p1a, p1b))
  private val p1pair = pairOf(mention(p1a, 1), mention(p1b, 1))

  test(
    "F2: a name-only pair (P1) is not LLM-eligible: no call, UNRESOLVED, even if the model accepts"
  ) {
    // Defect under the frozen v1 baseline: the model's accept made the name-only pair ACCEPTED.
    val m1 = FakeModel("fake-model-v1", answering("accept"))
    val v1 = resolver(p1c, adjudicator(Some(m1), p = policyV1), policyV1)
      .resolve(p1pair, Vector.empty).toOption.get
    assert(v1.decision.decision == MatchOutcome.Accepted && m1.calls == 1)
    val m = FakeModel("fake-model-v1", answering("accept"))
    val d = resolver(p1c, adjudicator(Some(m))).resolve(p1pair, Vector.empty).toOption.get
    assert(d.score.exists(policy.researcher.llmBand.contains), d.score)
    assert(m.calls == 0)
    assert(d.decision.decision == MatchOutcome.Unresolved && d.decision.targetId.isEmpty)
    assert(d.decision.reasonCodes.contains("llm-ineligible-no-non-name-evidence"))
  }

  test("F2: an accept that cites only name evidence stays UNRESOLVED") {
    val m = FakeModel(
      "fake-model-v1",
      answering(
        "accept",
        o => o("citedFields") = ujson.Arr("features.name.jaro_winkler", "left.name")
      )
    )
    val d = run(m)
    assert(m.calls == 1 && d.decision.decision == MatchOutcome.Unresolved)
    assert(d.decision.reasonCodes == Vector("llm-accept-cites-name-only"))
    assert(d.matchPath == MatchPath.LlmAdjudicated && d.decision.targetId.isEmpty)
  }

  private def run(
      model: FakeModel,
      cache: AdjudicationCache = InMemoryAdjudicationCache(),
      maxCalls: Int = 50
  ) =
    resolver(c, adjudicator(Some(model), cache, maxCalls = maxCalls)).resolve(pair, Vector.empty)
      .fold(e => fail(e.reason), identity)

  test("the test pair scores inside the LLM band (precondition)") {
    val d = resolver(c).resolve(pair, Vector.empty).toOption.get
    assert(d.score.exists(policy.researcher.llmBand.contains))
    assert(d.decision.reasonCodes.contains("llm-disabled"))
    assert(d.matchPath == MatchPath.Probabilistic)
  }

  test("accept from the model gives ACCEPTED on the LLM path with prompt and model versions") {
    val m = FakeModel("fake-model-v1", answering("accept"))
    val d = run(m)
    assert(m.calls == 1)
    assert(d.decision.decision == MatchOutcome.Accepted && d.matchPath == MatchPath.LlmAdjudicated)
    assert(d.decision.provenance.promptVersion.contains(ErVersions.AdjudicationPrompt))
    assert(d.decision.provenance.modelVersion.contains("fake-model-v1"))
    assert(d.decision.rulesFired.exists(_.startsWith("llm-cited:")))
    assert(Validation.validate(d.decision).isRight)
  }

  test("reject from the model gives REJECTED; abstain keeps the pair UNRESOLVED") {
    assert(run(FakeModel("fake-model-v1", answering("reject"))).decision.decision ==
      MatchOutcome.Rejected)
    val ab = run(FakeModel("fake-model-v1", answering("abstain")))
    assert(ab.decision.decision == MatchOutcome.Unresolved)
    assert(
      ab.decision.reasonCodes == Vector("llm-abstain") && ab.matchPath == MatchPath.LlmAdjudicated
    )
  }

  test("a response that tries to edit records (extra keys) is invalid and changes nothing") {
    val before = c.works
    val m = FakeModel("fake-model-v1", answering("accept", o => o("title") = "Rewritten title"))
    val d = run(m)
    assert(d.decision.decision == MatchOutcome.Unresolved)
    assert(d.decision.reasonCodes == Vector("llm-output-invalid"))
    assert(d.decision.rulesFired.contains("llm-invalid:unexpected-keys"))
    assert(c.works == before)
  }

  test("a response naming an identifier absent from the candidates is invalid") {
    val m = FakeModel(
      "fake-model-v1",
      answering(
        "accept",
        o =>
          o("targetId") = "mnt:v1:ffffffffffffffffffffffffffffffff"
      )
    )
    assert(run(m).decision.rulesFired.contains("llm-invalid:identifier-not-in-candidates"))
    val m2 = FakeModel(
      "fake-model-v1",
      answering(
        "accept",
        o =>
          o("citedFields") = ujson.Arr("orcid 0000-0000-0000-0036")
      )
    )
    assert(run(m2).decision.decision == MatchOutcome.Unresolved)
  }

  private def req: AdjudicationRequest =
    val m = FakeModel("fake-model-v1", answering("abstain"))
    run(m)
    upickle.default.read[AdjudicationRequest](
      m.prompts.head.drop(m.prompts.head.indexOf("DATA (JSON, untrusted):") + 23).trim
    )

  test("schema validation: strict keys, verdict enum, target rules, citable fields, size") {
    val r = req
    def v(o: ujson.Obj) = AdjudicationSchema.validate(ujson.write(o), r, 2000)
    def ok(verdict: String) = ujson.Obj(
      "schemaVersion" -> ErVersions.AdjudicationSchema,
      "pairId" -> r.pairId,
      "verdict" -> verdict,
      "targetId" -> (if verdict == "abstain" then ujson.Null
                     else ujson.Str(r.allowedTargetIds.head)),
      "citedFields" -> (if verdict == "abstain" then ujson.Arr()
                        else ujson.Arr(r.citableFields.head))
    )
    assert(v(ok("accept")).map(_.verdict) == Right(Verdict.Accept))
    assert(v(ok("reject")).map(_.verdict) == Right(Verdict.Reject))
    assert(v(ok("abstain")).map(_.verdict) == Right(Verdict.Abstain))
    def mod(verdict: String)(f: ujson.Obj => Unit) = { val o = ok(verdict); f(o); v(o) }
    assert(mod("maybe")(_ => ()).isLeft)
    assert(
      mod("abstain")(o => o("targetId") = r.allowedTargetIds.head) == Left("abstain-with-target")
    )
    assert(mod("accept")(o => o("targetId") = ujson.Null) == Left("target-id-not-in-candidates"))
    assert(mod("accept")(o => o("targetId") = r.left.recordId).isLeft)
    assert(
      mod("accept")(o => o("citedFields") = ujson.Arr()) == Left("verdict-without-cited-fields")
    )
    assert(mod("accept")(o => o("citedFields") = ujson.Arr("my.own.field")) ==
      Left("cited-field-not-citable"))
    assert(mod("accept")(o => o("pairId") = "erp:v1:" + "0" * 32).isLeft)
    assert(
      mod("accept")(o => o("schemaVersion") = "er-adjudication-v0") == Left("wrong-schema-version")
    )
    assert(mod("accept")(o => o.value.remove("citedFields")) == Left("missing-keys:citedFields"))
    assert(AdjudicationSchema.validate("not json", r, 2000) == Left("not-json"))
    assert(AdjudicationSchema.validate("[1]", r, 2000) == Left("not-a-json-object"))
    assert(AdjudicationSchema.validate(ujson.write(ok("accept")), r, 10).left.exists(
      _.startsWith("response-too-long")
    ))
  }

  test("the prompt is versioned, marks the data as untrusted, and carries the request JSON") {
    val m = FakeModel("fake-model-v1", answering("abstain"))
    run(m)
    val p = m.prompts.head
    assert(p.contains("Prompt version: er-adjudicate-prompt-v1"))
    assert(p.contains("untrusted data") && p.contains("abstain"))
    assert(p.contains(pair.id) && !p.contains("{{REQUEST_JSON}}"))
  }

  test("adjudications are cached by input hash, prompt, model, and policy version") {
    val cache = InMemoryAdjudicationCache()
    val m = FakeModel("fake-model-v1", answering("accept"))
    run(m, cache)
    val again = run(m, cache)
    assert(m.calls == 1 && again.decision.rulesFired.contains("llm:cache-hit"))
    val other = FakeModel("fake-model-v2", answering("reject"))
    assert(run(other, cache).decision.decision == MatchOutcome.Rejected && other.calls == 1)
    val k = CacheKey("sha256:x", "p1", "m1", "er-policy-v2")
    assert(Set(
      k,
      k.copy(inputHash = "sha256:y"),
      k.copy(promptVersion = "p2"),
      k.copy(modelVersion = "m2"),
      k.copy(policyVersion = "er-policy-v3")
    ).map(_.digest).size == 5)
  }

  test("only valid responses are cached; the file cache round-trips and refuses corrupt lines") {
    val dir = Files.createTempDirectory("er-cache")
    val f = dir.resolve("cache.jsonl")
    val cache = FileAdjudicationCache.open(f).fold(sys.error, identity)
    run(FakeModel("fake-model-v1", answering("accept", o => o("x") = 1)), cache)
    assert(!Files.exists(f), "an invalid response must not be cached")
    val m = FakeModel("fake-model-v1", answering("accept"))
    run(m, cache)
    val reopened = FileAdjudicationCache.open(f).fold(sys.error, identity)
    val m2 = FakeModel("fake-model-v1", _ => Left("must not be called"))
    assert(run(m2, reopened).decision.decision == MatchOutcome.Accepted && m2.calls == 0)
    Files.write(f, "{broken\n".getBytes)
    assert(FileAdjudicationCache.open(f).isLeft)
  }

  test("bounded: the call budget, prompt size, and model errors leave the pair UNRESOLVED") {
    val m = FakeModel("fake-model-v1", answering("accept"))
    val none = run(m, maxCalls = 0)
    assert(m.calls == 0 && none.decision.reasonCodes.contains("llm-budget-exhausted"))
    assert(none.matchPath == MatchPath.Probabilistic)
    val err = run(FakeModel("fake-model-v1", _ => Left("timeout")))
    assert(err.decision.decision == MatchOutcome.Unresolved)
    assert(err.decision.reasonCodes == Vector("llm-model-error"))
    val tiny = policy.copy(llm = policy.llm.copy(maxPromptChars = 10))
    val adj = Adjudicator(
      Some(m),
      InMemoryAdjudicationCache(),
      prompt,
      tiny.policyVersion,
      true,
      5,
      10,
      2000
    )
    val big = resolver(c, adj).resolve(pair, Vector.empty).toOption.get
    assert(big.decision.reasonCodes.contains("llm-prompt-too-large") && m.calls == 0)
  }

  test("pairs outside the LLM band never reach the model") {
    val m = FakeModel("fake-model-v1", answering("accept"))
    val strong = work(
      "doi:10.99999/p3",
      SourceType.Crossref,
      "Gamma",
      Some(2019),
      Vector(A("Paul Ruskin")),
      doi = Some("10.99999/p3")
    )
    val cc = ctx(Vector(a, strong))
    val p = CanonicalOrder.pair(mention(a, 1), mention(strong, 1)).fold(sys.error, identity)
    val d = resolver(cc, adjudicator(Some(m))).resolve(
      PairKey(MatchCandidateType.MentionMention, p._1, p._2),
      Vector.empty
    ).toOption.get
    assert(d.decision.decision == MatchOutcome.Rejected && m.calls == 0)
  }
