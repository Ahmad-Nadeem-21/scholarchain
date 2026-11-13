package scholarchain.rag.answer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{CollaborationMetric as CM, YearWindow}
import scholarchain.rag.json.SchemaCheck
import scholarchain.rag.plan.{PlannerTestSupport, RejectionCode}
import scholarchain.rag.verify.ClaimVerifier

/** FIXTURE. answer-synthesis-output-v3 decodes into the same typed [[SynthClaim]] records the
  * verifier already takes (phase 15, D-07): one claim array per claim type, only the fields a type
  * uses. rag-r2: the schema must allow nothing the verifier refuses for its shape, and require
  * everything the verifier needs; the consistency tests at the end compare the two.
  */
class SynthesisOutputDecodeSpec extends AnyFunSuite:

  private val schema = PlannerTestSupport.library.get("answer-synthesis").get

  private val Ev = "ev:v1:" + "a" * 32
  private val Ev2 = "ev:v1:" + "b" * 32
  private val R1 = "scr:v2:" + "1" * 32
  private val R2 = "scr:v2:" + "2" * 32

  private val multi: ujson.Value = ujson.read(
    s"""{
      "schemaVersion":"answer-synthesis-output-v3",
      "identityClaims":[{"evidenceIds":["$Ev"],"researcherId":"$R1","identityStance":"CERTAIN"}],
      "metricClaims":[{"evidenceIds":["$Ev"],"researcherId":"$R1","metric":"DISTINCT_COAUTHOR_COUNT","value":"3","window":"2020-2021","metricVersion":"metrics-v1"}],
      "teamSizeClaims":[{"evidenceIds":["$Ev"],"researcherId":"$R1","metric":"MAXIMUM_COAUTHORS_ON_ONE_PAPER","value":"4","window":"2020-2021"}],
      "componentClaims":[{"evidenceIds":["$Ev"],"researcherId":"$R1","value":"cmp:v1:abc","window":"2020-2021"}],
      "communityClaims":[{"evidenceIds":["$Ev"],"researcherId":"$R1","value":"12","window":"2020-2021"}],
      "bridgeClaims":[{"evidenceIds":["$Ev"],"researcherId":"$R1","value":"0.2500","window":"2020-2021"}],
      "kcoreClaims":[{"evidenceIds":["$Ev2"],"researcherId":"$R2","value":"4","window":"2022-2023"}],
      "rankingClaims":[{"evidenceIds":["$Ev"],"metric":"PUBLICATION_COUNT","window":"2020-2021","researcherIds":["$R1","$R2"],"rankPositions":[1,2],"value":"7"}],
      "temporalClaims":[{"evidenceIds":["$Ev","$Ev2"],"researcherId":"$R1","metric":"PUBLICATION_COUNT","window":"2022-2023","baseWindow":"2020-2021","value":"2"}],
      "coauthorClaims":[{"evidenceIds":["$Ev"],"researcherIds":["$R1","$R2"],"window":"2020-2021","jointCount":2}],
      "pathClaims":[{"evidenceIds":["$Ev"],"pathNodes":["$R1","$R2"],"hopCount":1,"window":"2020-2021","shortest":true}],
      "noPathWithinBoundsClaims":[{"evidenceIds":["$Ev"],"pathNodes":["$R1","$R2"],"window":"2022-2023"}],
      "noPathExistsClaims":[{"evidenceIds":["$Ev"],"pathNodes":["$R1","$R2"],"window":"2022-2023"}],
      "contextClaims":[{"evidenceIds":["$Ev2"]}],
      "windowCoverageClaims":[{"window":"2020-2021"}],
      "limitationClaims":[{"limitationCode":"CONTEXT_NOT_FACT","evidenceIds":["$Ev2"]}]
    }"""
  )

  private def valid(j: ujson.Value): Unit =
    val vs = SchemaCheck.check(schema.compiledSchema, j)
    assert(vs.isEmpty, vs.toString)

  private def refused(j: ujson.Value, why: String): Unit =
    assert(SchemaCheck.check(schema.compiledSchema, j).nonEmpty, why + ": " + ujson.write(j))

  private def withClaims(array: String, claim: String): ujson.Value =
    ujson.read(s"""{"schemaVersion":"answer-synthesis-output-v3","$array":[$claim]}""")

  test("a reply with every claim type passes the schema and decodes in the fixed array order") {
    valid(multi)
    val out = SynthesisOutput.decode(multi).toOption.get.claims
    assert(
      out.map(_.claimType) == Vector(
        ClaimType.Identity,
        ClaimType.Metric,
        ClaimType.TeamSize,
        ClaimType.Component,
        ClaimType.Community,
        ClaimType.Bridge,
        ClaimType.KCore,
        ClaimType.Ranking,
        ClaimType.Temporal,
        ClaimType.Coauthor,
        ClaimType.Path,
        ClaimType.NoPathWithinBounds,
        ClaimType.NoPathExists,
        ClaimType.Context,
        ClaimType.Limitation,
        ClaimType.Limitation
      )
    )
    assert(SynthesisOutput.Kinds.map(_.claimType).toSet == ClaimType.values.toSet)
  }

  test("each type maps into the slots the verifier reads, and leaves the others empty") {
    val c = SynthesisOutput.decode(multi).toOption.get.claims
    val identity = c(0)
    assert(identity.researcherIds == Vector(
      R1
    ) && identity.identityStance.contains(IdentityStance.Certain))
    assert(identity.metric.isEmpty && identity.window.isEmpty && identity.value.isEmpty)
    val metric = c(1)
    assert(metric.researcherIds == Vector(R1) && metric.metric.contains(CM.DistinctCoauthorCount))
    assert(metric.value.contains("3") && metric.window.contains(YearWindow(2020, 2021)))
    assert(metric.metricVersion.contains("metrics-v1") && c(2).metricVersion.isEmpty)
    // the metric of a one-measure array is implied by the array
    assert(c(3).metric.contains(CM.ConnectedComponent) && c(4).metric.contains(CM.Community))
    assert(c(5).metric.contains(CM.Bridge) && c(6).metric.contains(CM.KCore))
    val ranking = c(7)
    assert(ranking.researcherIds == Vector(R1, R2) && ranking.rankPositions == Vector(1, 2))
    assert(ranking.value.contains("7") && ranking.metric.contains(CM.PublicationCount))
    val temporal = c(8)
    assert(temporal.window.contains(YearWindow(2022, 2023)) && temporal.metricVersion.isEmpty)
    assert(temporal.baseWindow.contains(YearWindow(2020, 2021)) && temporal.evidenceIds == Vector(
      Ev,
      Ev2
    ))
    val coauthor = c(9)
    assert(coauthor.researcherIds == Vector(R1, R2) && coauthor.jointCount.contains(2))
    val path = c(10)
    assert(path.pathNodes == Vector(
      R1,
      R2
    ) && path.hopCount.contains(1) && path.shortest.contains(true))
    assert(c(11).pathNodes == Vector(R1, R2) && c(11).hopCount.isEmpty && c(11).shortest.isEmpty)
    assert(c(12).claimType == ClaimType.NoPathExists)
    assert(c(13).evidenceIds == Vector(Ev2) && c(13).metric.isEmpty && c(13).researcherIds.isEmpty)
    val coverage = c(14)
    assert(coverage.limitationCode.contains(
      LimitationCode.WindowCoverage
    ) && coverage.evidenceIds.isEmpty)
    assert(coverage.window.contains(YearWindow(2020, 2021)))
    val limitation = c(15)
    assert(limitation.limitationCode.contains(LimitationCode.ContextNotFact))
    assert(limitation.evidenceIds == Vector(Ev2) && limitation.window.isEmpty)
  }

  test("a minimal claim of each type is enough: a type requires only the fields it uses") {
    val minimal = ujson.read(
      s"""{"schemaVersion":"answer-synthesis-output-v3",
         |"contextClaims":[{"evidenceIds":["$Ev"]}],
         |"windowCoverageClaims":[{"window":"2020-2021"}],
         |"limitationClaims":[{"limitationCode":"EVIDENCE_INCOMPLETE"}]}""".stripMargin
    )
    valid(minimal)
    assert(SynthesisOutput.decode(minimal).toOption.get.claims.size == 3)
  }

  test("a reply with no claim at all is refused, never answered with nothing") {
    val none = ujson.read("""{"schemaVersion":"answer-synthesis-output-v3"}""")
    valid(none)
    assert(
      SynthesisOutput.decode(none).left.exists(_.forall(_.code == RejectionCode.SchemaViolation))
    )
    val empty = ujson.read("""{"schemaVersion":"answer-synthesis-output-v3","metricClaims":[]}""")
    assert(SynthesisOutput.decode(empty).isLeft)
  }

  test("the schema refuses a missing field, a null, a window object and a field of another type") {
    refused(
      withClaims(
        "coauthorClaims",
        s"""{"evidenceIds":["$Ev"],"researcherIds":["$R1","$R2"],"window":"2020-2021"}"""
      ),
      "coauthor needs its joint count"
    )
    refused(withClaims("contextClaims", s"""{"evidenceIds":["$Ev"],"metric":null}"""), "null")
    refused(
      withClaims(
        "coauthorClaims",
        s"""{"evidenceIds":["$Ev"],"researcherIds":["$R1","$R2"],"window":{"startYear":2020,"endYear":2021},"jointCount":1}"""
      ),
      "window object"
    )
    refused(
      withClaims("contextClaims", s"""{"evidenceIds":["$Ev"],"claimType":"CONTEXT"}"""),
      "claimType"
    )
    refused(
      withClaims(
        "limitationClaims",
        """{"limitationCode":"SEARCH_HIT_BOUND","window":"2020 to 2021"}"""
      ),
      "window format"
    )
  }

  // ---------------------------------------------------------------- rag-r2: M2, minors 9 and 10

  test("M2: a temporal claim has no metricVersion; with one the schema refuses the reply") {
    val base =
      s""""evidenceIds":["$Ev","$Ev2"],"researcherId":"$R1","metric":"PUBLICATION_COUNT","window":"2022-2023","baseWindow":"2020-2021","value":"2""""
    valid(withClaims("temporalClaims", "{" + base + "}"))
    refused(
      withClaims("temporalClaims", "{" + base + ""","metricVersion":"metrics-v1"}"""),
      "temporal metricVersion"
    )
    // the verifier's slots for TEMPORAL have no metricVersion either: the two agree
    assert(!ClaimVerifier.SlotsOf(ClaimType.Temporal).contains("metricVersion"))
    // the other measures keep it (and the verifier takes it)
    assert(ClaimVerifier.SlotsOf(ClaimType.Metric).contains("metricVersion"))
    assert(ClaimVerifier.SlotsOf(ClaimType.Ranking).contains("metricVersion"))
  }

  test("minor 9: a window belongs to windowCoverageClaims only, where it is required") {
    refused(
      withClaims(
        "limitationClaims",
        """{"limitationCode":"EVIDENCE_INCOMPLETE","window":"2020-2021"}"""
      ),
      "window on a limitation"
    )
    refused(
      withClaims("windowCoverageClaims", s"""{"evidenceIds":["$Ev"]}"""),
      "coverage without a window"
    )
    refused(
      withClaims("limitationClaims", """{"limitationCode":"WINDOW_COVERAGE"}"""),
      "coverage code in limitationClaims"
    )
    valid(withClaims("windowCoverageClaims", """{"window":"2020-2021"}"""))
  }

  test(
    "minor 9: COAUTHOR needs two different researchers, a path two nodes, a no-path its two ends"
  ) {
    refused(
      withClaims(
        "coauthorClaims",
        s"""{"evidenceIds":["$Ev"],"researcherIds":["$R1"],"window":"2020-2021","jointCount":1}"""
      ),
      "one researcher"
    )
    refused(
      withClaims(
        "coauthorClaims",
        s"""{"evidenceIds":["$Ev"],"researcherIds":["$R1","$R1"],"window":"2020-2021","jointCount":1}"""
      ),
      "same researcher twice"
    )
    refused(
      withClaims(
        "coauthorClaims",
        s"""{"evidenceIds":["$Ev"],"researcherIds":["$R1","$R2","scr:v2:${"3" * 32}"],"window":"2020-2021","jointCount":1}"""
      ),
      "three researchers"
    )
    refused(
      withClaims(
        "pathClaims",
        s"""{"evidenceIds":["$Ev"],"pathNodes":["$R1"],"hopCount":0,"window":"2020-2021","shortest":true}"""
      ),
      "one-node path"
    )
    refused(
      withClaims(
        "noPathWithinBoundsClaims",
        s"""{"evidenceIds":["$Ev"],"pathNodes":["$R1"],"window":"2020-2021"}"""
      ),
      "one end"
    )
    refused(
      withClaims(
        "noPathExistsClaims",
        s"""{"evidenceIds":["$Ev"],"pathNodes":["$R1","$R2","scr:v2:${"3" * 32}"],"window":"2020-2021"}"""
      ),
      "three ends"
    )
  }

  test(
    "minor 9: a claim other than a limitation must cite evidence; a ranking names researchers once"
  ) {
    refused(withClaims("contextClaims", """{"evidenceIds":[]}"""), "context without evidence")
    refused(
      withClaims(
        "metricClaims",
        s"""{"evidenceIds":[],"researcherId":"$R1","metric":"PUBLICATION_COUNT","value":"1","window":"2020-2021"}"""
      ),
      "metric without evidence"
    )
    valid(withClaims(
      "limitationClaims",
      """{"limitationCode":"EVIDENCE_INCOMPLETE","evidenceIds":[]}"""
    ))
    refused(
      withClaims(
        "rankingClaims",
        s"""{"evidenceIds":["$Ev"],"metric":"PUBLICATION_COUNT","window":"2020-2021","researcherIds":[],"rankPositions":[],"value":"1"}"""
      ),
      "ranking without researchers"
    )
    refused(
      withClaims(
        "rankingClaims",
        s"""{"evidenceIds":["$Ev"],"metric":"PUBLICATION_COUNT","window":"2020-2021","researcherIds":["$R1","$R1"],"rankPositions":[1,2],"value":"1"}"""
      ),
      "ranking with a repeated researcher"
    )
  }

  test("minor 9: each array allows only the metrics the verifier accepts for its type") {
    def one(array: String, metric: String) =
      withClaims(
        array,
        s"""{"evidenceIds":["$Ev"],"researcherId":"$R1","metric":"$metric","value":"1","window":"2020-2021"}"""
      )
    Seq("BRIDGE", "K_CORE", "COMMUNITY", "CONNECTED_COMPONENT", "SHORTEST_PATH").foreach(m =>
      refused(one("metricClaims", m), s"metricClaims with $m")
    )
    Seq("PUBLICATION_COUNT", "WEIGHTED_DEGREE", "K_CORE").foreach(m =>
      refused(one("teamSizeClaims", m), s"teamSizeClaims with $m")
    )
    def temporal(m: String) =
      withClaims(
        "temporalClaims",
        s"""{"evidenceIds":["$Ev"],"researcherId":"$R1","metric":"$m","window":"2022-2023","baseWindow":"2020-2021","value":"1"}"""
      )
    // decision D-02: the bridge score and the coreness are stored per window, so they may be differenced
    Seq("BRIDGE", "K_CORE", "PUBLICATION_COUNT", "WEIGHTED_DEGREE").foreach(m =>
      valid(temporal(m))
    )
    Seq("CONNECTED_COMPONENT", "COMMUNITY", "SHORTEST_PATH").foreach(m =>
      refused(temporal(m), s"temporalClaims with $m")
    )
    Seq("COMMUNITY", "CONNECTED_COMPONENT", "SHORTEST_PATH").foreach(m =>
      refused(
        withClaims(
          "rankingClaims",
          s"""{"evidenceIds":["$Ev"],"metric":"$m","window":"2020-2021","researcherIds":["$R1"],"rankPositions":[1],"value":"1"}"""
        ),
        s"rankingClaims with $m"
      )
    )
    // the one-measure arrays take no metric: it is implied
    refused(one("bridgeClaims", "BRIDGE"), "bridgeClaims writes no metric")
    valid(one("metricClaims", "PUBLICATION_COUNT"))
    valid(one("teamSizeClaims", "AVERAGE_COAUTHORS_PER_PAPER"))
  }

  test("minor 10: identityClaims allow one claim per researcher the planner can name (16)") {
    def identities(n: Int) =
      ujson.Obj(
        "schemaVersion" -> "answer-synthesis-output-v3",
        "identityClaims" -> ujson.Arr.from((1 to n).map(i =>
          ujson.Obj(
            "evidenceIds" -> ujson.Arr(Ev),
            "researcherId" -> f"scr:v2:$i%032x",
            "identityStance" -> "CERTAIN"
          )
        ))
      )
    valid(identities(16))
    refused(identities(17), "17 identity claims")
    val plannerMax = PlannerTestSupport.library.get("query-planner").get.outputSchema
      .obj("properties").obj("researcherNames").obj("maxItems").num.toInt
    val identityMax =
      schema.outputSchema.obj("properties").obj("identityClaims").obj("maxItems").num.toInt
    assert(identityMax >= plannerMax, "one identity claim per researcher a plan can name")
    // the other caps hold at least one claim per name, per window or per ranking window
    val caps = schema.outputSchema.obj("properties").obj
    def cap(a: String) = caps(a).obj("maxItems").num.toInt
    assert(cap("rankingClaims") >= 8, "one ranking per window (a plan has up to 8 windows)")
    assert(cap("temporalClaims") >= plannerMax && cap("pathClaims") >= plannerMax)
    assert(cap("bridgeClaims") >= plannerMax && cap("kcoreClaims") >= plannerMax)
  }

  test("the decoder refuses a window or wire value the build does not know") {
    val bad = ujson.read(
      s"""{"schemaVersion":"answer-synthesis-output-v3","coauthorClaims":[{"evidenceIds":["$Ev"],"researcherIds":["$R1","$R2"],"window":"soon","jointCount":1}]}"""
    )
    assert(SynthesisOutput.decode(bad).isLeft)
  }

  // ---------------------------------------------------------------- schema against the verifier

  /** A valid sample for a property schema; `all` fills every optional property too. */
  private def sample(s: ujson.Value, name: String, n: Int): ujson.Value =
    val o = s.obj
    o.get("enum").map(_.arr.find(_ != ujson.Null).get).getOrElse {
      o("type") match
        case ujson.Str("string") =>
          if o.get("pattern").exists(_.str.contains("[1-9][0-9]{3}-")) then
            ujson.Str(if name == "baseWindow" then "2020-2021" else "2022-2023")
          else if name == "value" then ujson.Str("3")
          else ujson.Str(f"x:$n%d")
        case ujson.Str("integer") => ujson.Num(o.get("minimum").map(_.num).getOrElse(1.0))
        case ujson.Str("boolean") => ujson.True
        case ujson.Str("array") =>
          val items = o("items")
          val count = o.get("minItems").map(_.num.toInt).getOrElse(1)
          ujson.Arr.from((1 to math.max(count, 1)).map { i =>
            if items.obj.get("type").contains(ujson.Str("integer")) then ujson.Num(i.toDouble)
            else sample(items, name, n * 10 + i)
          })
        case other => fail(s"no sample for $other")
    }

  private def example(array: String, all: Boolean): ujson.Value =
    val item = schema.outputSchema.obj("properties").obj(array).obj("items").obj
    val required = item("required").arr.map(_.str).toSet
    val claim = ujson.Obj()
    item("properties").obj.foreach((k, v) =>
      if all || required.contains(k) then claim.value(k) = sample(v, k, k.length)
    )
    ujson.Obj("schemaVersion" -> "answer-synthesis-output-v3", array -> ujson.Arr(claim))

  private def usedSlots(c: SynthClaim): Set[String] =
    Set(
      "metric" -> c.metric.isDefined,
      "metricVersion" -> c.metricVersion.isDefined,
      "value" -> c.value.isDefined,
      "window" -> c.window.isDefined,
      "baseWindow" -> c.baseWindow.isDefined,
      "researcherIds" -> c.researcherIds.nonEmpty,
      "pathNodes" -> c.pathNodes.nonEmpty,
      "rankPositions" -> c.rankPositions.nonEmpty,
      "hopCount" -> c.hopCount.isDefined,
      "jointCount" -> c.jointCount.isDefined,
      "shortest" -> c.shortest.isDefined,
      "limitationCode" -> c.limitationCode.isDefined,
      "identityStance" -> c.identityStance.isDefined
    ).collect { case (k, true) => k }.toSet

  /** What ClaimVerifier requires of a claim of each type (its `missing(...)` lists), as pins. */
  private val VerifierRequires: Map[ClaimType, Set[String]] = {
    val one = Set("metric", "value", "window", "researcherIds")
    Map(
      ClaimType.Metric -> one,
      ClaimType.TeamSize -> one,
      ClaimType.Component -> one,
      ClaimType.Community -> one,
      ClaimType.Bridge -> one,
      ClaimType.KCore -> one,
      ClaimType.Ranking -> Set("metric", "window", "researcherIds"),
      ClaimType.Temporal -> Set("metric", "value", "researcherIds", "window", "baseWindow"),
      ClaimType.Path -> Set("pathNodes", "hopCount", "window"),
      ClaimType.NoPathWithinBounds -> Set("pathNodes", "window"),
      ClaimType.NoPathExists -> Set("pathNodes", "window"),
      ClaimType.Coauthor -> Set("window", "researcherIds", "jointCount"),
      ClaimType.Identity -> Set("researcherIds", "identityStance"),
      ClaimType.Context -> Set.empty,
      ClaimType.Limitation -> Set("limitationCode")
    )
  }

  test("consistency: with every field filled, no array carries a slot the verifier refuses") {
    SynthesisOutput.Kinds.foreach { k =>
      val json = example(k.array, all = true)
      valid(json)
      val c = SynthesisOutput.decode(json).toOption.get.claims.head
      val allowed = ClaimVerifier.SlotsOf(k.claimType)
      assert(usedSlots(c).subsetOf(allowed), s"${k.array}: ${usedSlots(c) -- allowed}")
    }
  }

  test("consistency: with only the required fields, every slot the verifier requires is filled") {
    SynthesisOutput.Kinds.foreach { k =>
      val json = example(k.array, all = false)
      valid(json)
      val c = SynthesisOutput.decode(json).toOption.get.claims.head
      val need = VerifierRequires(k.claimType) ++
        Option.when(k.array == "windowCoverageClaims")("window")
      assert(need.subsetOf(usedSlots(c)), s"${k.array}: ${need -- usedSlots(c)}")
      if k.claimType != ClaimType.Limitation && k.claimType != ClaimType.Context then
        assert(c.evidenceIds.nonEmpty, s"${k.array} cites evidence")
    }
  }

  test("consistency: list lengths the verifier fixes are fixed in the schema") {
    def item(a: String) =
      schema.outputSchema.obj("properties").obj(a).obj("items").obj("properties").obj
    def len(a: String, f: String) = item(a)(f).obj
    assert(len("coauthorClaims", "researcherIds")("minItems").num == 2 && len(
      "coauthorClaims",
      "researcherIds"
    )("maxItems").num == 2)
    assert(len("pathClaims", "pathNodes")("minItems").num == 2)
    Seq("noPathWithinBoundsClaims", "noPathExistsClaims").foreach(a =>
      assert(len(a, "pathNodes")("minItems").num == 2 && len(a, "pathNodes")("maxItems").num == 2)
    )
    assert(len("rankingClaims", "researcherIds")("minItems").num == 1)
    assert(len("rankingClaims", "researcherIds").get("uniqueItems").contains(ujson.True))
  }
end SynthesisOutputDecodeSpec
