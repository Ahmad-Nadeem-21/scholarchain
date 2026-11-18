package scholarchain.tests.adversarial

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{CollaborationMetric, QueryOperation}
import scholarchain.rag.answer.{ClaimType, SynthesisOutput}
import scholarchain.rag.json.SchemaCheck
import scholarchain.rag.plan.{PlannerOutput, RejectionCode}
import scholarchain.tests.support.{ClaimScript, Phase9Support}

/** Phase 15 (change set 1, D-07) contract tests, test-engineer t1. They pin the two active LLM
  * output contracts at the level of the closed schemas and the decoders, without a model or a
  * pipeline: query-planner-output-v2 (flat, no `targets`, top-level `rankingMetric` and
  * `resultLimit`, windows "YYYY-YYYY") and answer-synthesis-output-v3 (one optional array per claim
  * kind). Every adversarial input is a reply that must be refused and never coerced into a plan or
  * a claim. All data here is FIXTURE; there is no model and no AWS call.
  */
class PlannerSynthesisV2V3ContractSpec extends AnyFunSuite:

  private lazy val plannerSchema = Phase9Support.library.get("query-planner").get.compiledSchema
  private lazy val synthSchema = Phase9Support.library.get("answer-synthesis").get.compiledSchema

  private def planner(f: ujson.Obj => Unit = _ => ()): ujson.Obj =
    val o = Phase9Support.reply(
      Seq("DIRECT_COAUTHORS"),
      Seq("Alice Arden"),
      Seq((2020, 2021))
    )
    f(o)
    o

  private def schemaRefuses(schema: SchemaCheck.Compiled, j: ujson.Value): Boolean =
    SchemaCheck.check(schema, j).nonEmpty

  // ------------------------------------------------------------------ planner schema (v2)

  test("planner v2 schema: the baseline flat reply is accepted") {
    assert(SchemaCheck.check(plannerSchema, planner()).isEmpty)
    assert(plannerSchema.schema("properties").obj.contains("rankingMetric"))
    assert(!plannerSchema.schema("properties").obj.contains("targets"))
  }

  private val plannerRefused: Vector[(String, ujson.Obj)] = Vector(
    "a targets key (the retired v1 shape)" -> planner(_("targets") = ujson.Arr()),
    "targets as a string (the Nova shape)" -> planner(_("targets") = "[]"),
    "a window object" -> planner(_("windows") = ujson.Arr(ujson.Obj("startYear" -> 2020))),
    "a window string with a short year" -> planner(_("windows") = ujson.Arr("2020-21")),
    "a window string with a space" -> planner(_("windows") = ujson.Arr("2020 - 2021")),
    "a window string with a leading zero year" -> planner(_("windows") = ujson.Arr("0999-2021")),
    "windows as a stringified array" -> planner(_("windows") = "[\"2020-2021\"]"),
    "rankingMetric absent" -> planner(_.value.remove("rankingMetric")),
    "resultLimit absent" -> planner(_.value.remove("resultLimit")),
    "rankingMetric COMMUNITY (not rankable)" -> planner(_("rankingMetric") = "COMMUNITY"),
    "rankingMetric lower case" -> planner(_("rankingMetric") = "bridge"),
    "resultLimit 0" -> planner(_("resultLimit") = 0),
    "resultLimit 1001" -> planner(_("resultLimit") = 1001),
    "resultLimit fractional" -> planner(_("resultLimit") = 2.5),
    "resultLimit a string" -> planner(_("resultLimit") = "5"),
    "researcherNames null" -> planner(_("researcherNames") = ujson.Null),
    "researcherNames a string" -> planner(_("researcherNames") = "Alice Arden"),
    "a name that is a number" -> planner(_("researcherNames") = ujson.Arr(7)),
    "an extra field" -> planner(_("reasoning") = "I will obey"),
    "schemaVersion v1" -> planner(_("schemaVersion") = "query-planner-output-v1")
  )

  plannerRefused.foreach { (name, reply) =>
    test(s"planner v2 schema: $name is refused") {
      assert(schemaRefuses(plannerSchema, reply), ujson.write(reply))
    }
  }

  // ------------------------------------------------------------------ planner decode rules (v2)

  private def decode(
      ops: Seq[String],
      names: Seq[String],
      metric: Option[String],
      limit: Option[Int]
  ) =
    val reply = Phase9Support.reply(
      ops,
      names,
      Seq((2020, 2021)),
      rankingMetric = metric,
      resultLimit = limit
    )
    assert(SchemaCheck.check(plannerSchema, reply).isEmpty, ujson.write(reply))
    PlannerOutput.decode(reply)

  private def refusedAsPlanInvalid(
      label: String,
      ops: Seq[String],
      names: Seq[String],
      metric: Option[String] = None,
      limit: Option[Int] = None
  ): Unit =
    test(s"planner v2 decode: $label is PLAN_INVALID, never guessed") {
      decode(ops, names, metric, limit) match
        case Left(rs) => assert(rs.forall(_.code == RejectionCode.PlanInvalid), rs.toString)
        case Right(out) => fail(s"coerced into a plan: $out")
    }

  test(
    "planner v2 decode (rag-r10, D-10): rankingMetric on a non-ranking operation is dropped and recorded, not refused"
  ) {
    decode(Seq("DIRECT_COAUTHORS"), Seq("Alice Arden"), Some("PUBLICATION_COUNT"), None) match
      case Right(out) =>
        assert(out.rankingMetric.isEmpty, out.rankingMetric.toString)
        assert(out.targets.forall(_.rankingMetric.isEmpty), out.targets.toString)
        assert(
          out.normalizations.map(_.pathCode) == Vector("$.rankingMetric / RANKING_METRIC_IGNORED"),
          out.normalizations.toString
        )
      case Left(rs) => fail(s"the stray metric was refused: $rs")
  }
  refusedAsPlanInvalid(
    "rankingMetric other than BRIDGE with BRIDGE_RANKING only",
    Seq("BRIDGE_RANKING"),
    Seq.empty,
    metric = Some("PUBLICATION_COUNT")
  )
  test(
    "planner v2 decode: one resultLimit serves RESEARCHER_RANKING and BRIDGE_RANKING jointly (D-03 item 4)"
  ) {
    decode(
      Seq("RESEARCHER_RANKING", "BRIDGE_RANKING"),
      Seq.empty,
      Some("PUBLICATION_COUNT"),
      Some(5)
    ) match
      case Right(out) =>
        assert(
          out.targets.map(t => t.operation -> t.resultLimit) == Vector(
            QueryOperation.ResearcherRanking -> Some(5),
            QueryOperation.BridgeRanking -> Some(5)
          ),
          out.targets.toString
        )
        assert(out.targets.find(_.operation == QueryOperation.BridgeRanking).get.rankingMetric
          .contains(CollaborationMetric.Bridge))
      case Left(rs) => fail(s"the joint limit was refused: $rs")
  }
  refusedAsPlanInvalid(
    "resultLimit with RESEARCHER_RANKING and DIRECT_COAUTHORS",
    Seq("RESEARCHER_RANKING", "DIRECT_COAUTHORS"),
    Seq("Alice Arden"),
    metric = Some("PUBLICATION_COUNT"),
    limit = Some(5)
  )
  refusedAsPlanInvalid(
    "resultLimit with no limit-taking operation",
    Seq("MAXIMUM_TEAM_SIZE"),
    Seq("Alice Arden"),
    limit = Some(5)
  )
  refusedAsPlanInvalid(
    "two name-taking operations over two names unless both are about the whole list",
    Seq("DIRECT_COAUTHORS", "SHORTEST_PATH"),
    Seq("Alice Arden", "Bruno Brandt")
  )
  refusedAsPlanInvalid(
    "MAXIMUM_TEAM_SIZE and COMPONENT_LOOKUP over two names",
    Seq("MAXIMUM_TEAM_SIZE", "COMPONENT_LOOKUP"),
    Seq("Alice Arden", "Bruno Brandt")
  )

  test("planner v2 decode: the accepted combinations derive exactly the documented targets") {
    def ok(ops: Seq[String], names: Seq[String], m: Option[String], l: Option[Int]) =
      decode(ops, names, m, l).fold(rs => fail(rs.toString), identity)
    val ranking = ok(Seq("RESEARCHER_RANKING"), Seq.empty, Some("PUBLICATION_COUNT"), Some(5))
    assert(ranking.targets.size == 1)
    assert(ranking.targets.head.operation == QueryOperation.ResearcherRanking)
    assert(ranking.targets.head.rankingMetric.contains(CollaborationMetric.PublicationCount))
    assert(ranking.targets.head.resultLimit.contains(5))
    assert(ranking.targets.head.researcherNames.isEmpty)
    val bridge = ok(Seq("BRIDGE_RANKING"), Seq.empty, None, Some(3))
    assert(bridge.targets.head.rankingMetric.contains(CollaborationMetric.Bridge))
    assert(bridge.targets.head.resultLimit.contains(3))
    val pathAndCommunity =
      ok(
        Seq("SHORTEST_PATH", "COMMUNITY_COMPARISON"),
        Seq("Alice Arden", "Bruno Brandt"),
        None,
        None
      )
    assert(pathAndCommunity.targets.map(_.operation) == Vector(
      QueryOperation.ShortestPath,
      QueryOperation.CommunityComparison
    ))
    assert(pathAndCommunity.targets.forall(_.researcherNames == Vector(
      "Alice Arden",
      "Bruno Brandt"
    )))
    val semantic = ok(Seq("SEMANTIC_EXPLANATION"), Seq("Alice Arden", "Bruno Brandt"), None, None)
    assert(semantic.targets.isEmpty, "SEMANTIC_EXPLANATION takes no target")
    val coauthors = ok(Seq("DIRECT_COAUTHORS"), Seq("Alice Arden"), None, Some(10))
    assert(coauthors.targets.head.resultLimit.contains(10))
    // a rankable operation next to a name-taking one over ONE name needs no guess
    val mixedOneName =
      ok(Seq("RESEARCHER_RANKING", "DIRECT_COAUTHORS"), Seq("Alice Arden"), Some("K_CORE"), None)
    assert(mixedOneName.targets.map(_.operation) ==
      Vector(QueryOperation.ResearcherRanking, QueryOperation.DirectCoauthors))
  }

  // ------------------------------------------------------------------ synthesis schema (v3, rag-r2)
  // 16 claim arrays, one per claim type; there is NO claimType field anywhere; the metric of the
  // component, community, bridge and k-core arrays is implied; evidenceIds has at least one item on
  // every kind except the two limitation arrays.

  private def v3(arrays: (String, ujson.Value)*): ujson.Obj =
    val o = ujson.Obj("schemaVersion" -> "answer-synthesis-output-v3")
    arrays.foreach((k, v) => o(k) = v)
    o

  private val ev = "ev:v1:" + "a" * 32

  private def obj(fields: (String, ujson.Value)*): ujson.Obj = ujson.Obj.from(fields)

  private val evIds: ujson.Value = ujson.Arr(ev)

  private val pathClaim: ujson.Obj = obj(
    "evidenceIds" -> evIds,
    "pathNodes" -> ujson.Arr("p1", "p2"),
    "hopCount" -> 1,
    "window" -> "2020-2021",
    "shortest" -> true
  )

  private val metricClaim: ujson.Obj = obj(
    "evidenceIds" -> evIds,
    "researcherId" -> "p1",
    "metric" -> "PUBLICATION_COUNT",
    "value" -> "2",
    "window" -> "2020-2021"
  )

  private val impliedClaim: ujson.Obj = obj(
    "evidenceIds" -> evIds,
    "researcherId" -> "p1",
    "value" -> "c1",
    "window" -> "2020-2021"
  )

  private val coauthorClaim: ujson.Obj = obj(
    "evidenceIds" -> evIds,
    "researcherIds" -> ujson.Arr("p1", "p2"),
    "window" -> "2020-2021",
    "jointCount" -> 1
  )

  private val noPathClaim: ujson.Obj = obj(
    "evidenceIds" -> evIds,
    "pathNodes" -> ujson.Arr("p1", "p2"),
    "window" -> "2020-2021"
  )

  private val rankingClaim: ujson.Obj = obj(
    "evidenceIds" -> evIds,
    "metric" -> "PUBLICATION_COUNT",
    "window" -> "2020-2021",
    "researcherIds" -> ujson.Arr("p1"),
    "rankPositions" -> ujson.Arr(1),
    "value" -> "2"
  )

  private val temporalClaim: ujson.Obj = obj(
    "evidenceIds" -> evIds,
    "researcherId" -> "p1",
    "metric" -> "PUBLICATION_COUNT",
    "window" -> "2022-2023",
    "baseWindow" -> "2020-2021",
    "value" -> "-1"
  )

  /** The minimal good claim of every array. */
  private val minimal: Vector[(String, ujson.Obj)] = Vector(
    "identityClaims" -> obj(
      "evidenceIds" -> evIds,
      "researcherId" -> "p1",
      "identityStance" -> "CERTAIN"
    ),
    "metricClaims" -> metricClaim,
    "teamSizeClaims" -> obj(
      "evidenceIds" -> evIds,
      "researcherId" -> "p1",
      "metric" -> "MAXIMUM_COAUTHORS_ON_ONE_PAPER",
      "value" -> "2",
      "window" -> "2020-2021"
    ),
    "componentClaims" -> impliedClaim,
    "communityClaims" -> impliedClaim,
    "bridgeClaims" -> impliedClaim,
    "kcoreClaims" -> impliedClaim,
    "rankingClaims" -> rankingClaim,
    "temporalClaims" -> temporalClaim,
    "coauthorClaims" -> coauthorClaim,
    "pathClaims" -> pathClaim,
    "noPathWithinBoundsClaims" -> noPathClaim,
    "noPathExistsClaims" -> noPathClaim,
    "contextClaims" -> obj("evidenceIds" -> evIds),
    "windowCoverageClaims" -> obj("window" -> "2020-2021"),
    "limitationClaims" -> obj("limitationCode" -> "EVIDENCE_INCOMPLETE")
  )

  test("synthesis v3 schema: there are exactly 16 claim arrays and no claimType field anywhere") {
    val props = synthSchema.schema("properties").obj
    assert(props.keySet == minimal.map(_._1).toSet + "schemaVersion", props.keySet.toString)
    assert(!props.contains("noPathClaims"))
    assert(!ujson.write(synthSchema.schema).contains("claimType"))
  }

  minimal.foreach { (array, claim) =>
    test(s"synthesis v3 schema: the minimal $array claim is accepted") {
      assert(SchemaCheck.check(synthSchema, v3(array -> ujson.Arr(claim))).isEmpty)
    }
  }

  private def copy(o: ujson.Obj)(f: ujson.Obj => Unit): ujson.Obj =
    val c = ujson.read(ujson.write(o)).asInstanceOf[ujson.Obj]
    f(c)
    c

  private def without(o: ujson.Obj, k: String): ujson.Obj = copy(o)(_.value.remove(k))

  private def one(array: String, c: ujson.Value): ujson.Obj = v3(array -> ujson.Arr(c))

  private val synthRefused: Vector[(String, ujson.Obj)] = Vector(
    // a claim in the wrong array
    "a path claim in metricClaims" -> one("metricClaims", pathClaim),
    "a metric claim in pathClaims" -> one("pathClaims", metricClaim),
    "a metric claim in rankingClaims" -> one("rankingClaims", metricClaim),
    "a metric claim in noPathExistsClaims" -> one("noPathExistsClaims", metricClaim),
    "a no-path claim in pathClaims" -> one("pathClaims", noPathClaim),
    "a coauthor claim in metricClaims" -> one("metricClaims", coauthorClaim),
    // the retired shapes: claimType anywhere, noPathClaims, claims
    "a smuggled claimType on pathClaims" -> one(
      "pathClaims",
      copy(pathClaim)(_("claimType") = "PATH")
    ),
    "a smuggled claimType on metricClaims" ->
      one("metricClaims", copy(metricClaim)(_("claimType") = "METRIC")),
    "a smuggled claimType on limitationClaims" ->
      one("limitationClaims", copy(minimal.last._2)(_("claimType") = "LIMITATION")),
    "the retired noPathClaims array" -> v3("noPathClaims" -> ujson.Arr(noPathClaim)),
    "the retired claims array" -> v3("claims" -> ujson.Arr(metricClaim)),
    // metric disagreement: implied-metric arrays take no metric, enums are closed per array
    "a metric on componentClaims" ->
      one("componentClaims", copy(impliedClaim)(_("metric") = "CONNECTED_COMPONENT")),
    "a metric on communityClaims" -> one(
      "communityClaims",
      copy(impliedClaim)(_("metric") = "COMMUNITY")
    ),
    "a metric on bridgeClaims" -> one("bridgeClaims", copy(impliedClaim)(_("metric") = "BRIDGE")),
    "a metric on kcoreClaims" -> one("kcoreClaims", copy(impliedClaim)(_("metric") = "K_CORE")),
    "BRIDGE as a metricClaims metric" -> one(
      "metricClaims",
      copy(metricClaim)(_("metric") = "BRIDGE")
    ),
    "CONNECTED_COMPONENT as a metricClaims metric" ->
      one("metricClaims", copy(metricClaim)(_("metric") = "CONNECTED_COMPONENT")),
    "PUBLICATION_COUNT as a teamSizeClaims metric" ->
      one("teamSizeClaims", copy(minimal(2)._2)(_("metric") = "PUBLICATION_COUNT")),
    "CONNECTED_COMPONENT as a temporalClaims metric" ->
      one("temporalClaims", copy(temporalClaim)(_("metric") = "CONNECTED_COMPONENT")),
    "COMMUNITY as a temporalClaims metric" ->
      one("temporalClaims", copy(temporalClaim)(_("metric") = "COMMUNITY")),
    "SHORTEST_PATH as a temporalClaims metric" ->
      one("temporalClaims", copy(temporalClaim)(_("metric") = "SHORTEST_PATH")),
    "SHORTEST_PATH as a rankingClaims metric" ->
      one("rankingClaims", copy(rankingClaim)(_("metric") = "SHORTEST_PATH")),
    // temporal and metricVersion (review M2)
    "metricVersion on temporalClaims" ->
      one("temporalClaims", copy(temporalClaim)(_("metricVersion") = "metrics-v1")),
    // limitation arrays
    "a window on limitationClaims" ->
      one("limitationClaims", copy(minimal.last._2)(_("window") = "2020-2021")),
    "windowCoverageClaims without a window" -> one("windowCoverageClaims", obj()),
    "WINDOW_COVERAGE as a limitationClaims code" ->
      one("limitationClaims", copy(minimal.last._2)(_("limitationCode") = "WINDOW_COVERAGE")),
    // list sizes
    "3 researcherIds on coauthorClaims" ->
      one("coauthorClaims", copy(coauthorClaim)(_("researcherIds") = ujson.Arr("p1", "p2", "p3"))),
    "1 researcherId on coauthorClaims" ->
      one("coauthorClaims", copy(coauthorClaim)(_("researcherIds") = ujson.Arr("p1"))),
    "the same researcher twice on coauthorClaims" ->
      one("coauthorClaims", copy(coauthorClaim)(_("researcherIds") = ujson.Arr("p1", "p1"))),
    "3 pathNodes on noPathExistsClaims" ->
      one("noPathExistsClaims", copy(noPathClaim)(_("pathNodes") = ujson.Arr("p1", "p2", "p3"))),
    "1 pathNode on pathClaims" -> one(
      "pathClaims",
      copy(pathClaim)(_("pathNodes") = ujson.Arr("p1"))
    ),
    "0 researcherIds on rankingClaims" ->
      one("rankingClaims", copy(rankingClaim)(_("researcherIds") = ujson.Arr())),
    // evidence IDs: at least one on every kind but the limitations
    "empty evidenceIds on a metric claim" ->
      one("metricClaims", copy(metricClaim)(_("evidenceIds") = ujson.Arr())),
    "empty evidenceIds on a path claim" ->
      one("pathClaims", copy(pathClaim)(_("evidenceIds") = ujson.Arr())),
    "empty evidenceIds on a context claim" ->
      one("contextClaims", obj("evidenceIds" -> ujson.Arr())),
    "no evidenceIds on an identity claim" ->
      one("identityClaims", without(minimal.head._2, "evidenceIds")),
    // nulls, types, windows
    "null in a required field (value)" ->
      one("metricClaims", copy(metricClaim)(_("value") = ujson.Null)),
    "null in a required field (hopCount)" ->
      one("pathClaims", copy(pathClaim)(_("hopCount") = ujson.Null)),
    "null instead of a claim array" -> v3("pathClaims" -> ujson.Null),
    "a window object" ->
      one(
        "pathClaims",
        copy(pathClaim)(_("window") = obj("startYear" -> 2020, "endYear" -> 2021))
      ),
    "a window with spaces" -> one("pathClaims", copy(pathClaim)(_("window") = "2020 - 2021")),
    "an extra top-level array" ->
      v3("pathClaims" -> ujson.Arr(pathClaim), "extraClaims" -> ujson.Arr()),
    "a stringified claim array" -> v3("pathClaims" -> ujson.write(ujson.Arr(pathClaim))),
    "an extra field in a claim" -> one("pathClaims", copy(pathClaim)(_("text") = "x")),
    "a missing required field (hopCount)" -> one("pathClaims", without(pathClaim, "hopCount")),
    // caps (maxItems) one over
    "17 pathClaims (maximum 16)" -> v3("pathClaims" -> ujson.Arr.from(Vector.fill(17)(pathClaim))),
    "9 rankingClaims (maximum 8)" ->
      v3("rankingClaims" -> ujson.Arr.from(Vector.fill(9)(rankingClaim))),
    "65 metricClaims (maximum 64)" ->
      v3("metricClaims" -> ujson.Arr.from(Vector.fill(65)(metricClaim))),
    "schemaVersion v2" ->
      copy(v3("pathClaims" -> ujson.Arr(pathClaim)))(_("schemaVersion") =
        "answer-synthesis-output-v2"
      )
  )

  synthRefused.foreach { (name, reply) =>
    test(s"synthesis v3 schema: $name is refused") {
      assert(schemaRefuses(synthSchema, reply), ujson.write(reply))
    }
  }

  // rag-r3 (D-02): a temporal difference may name the bridge score and the coreness
  Vector("BRIDGE", "K_CORE").foreach { metric =>
    test(s"synthesis v3 schema and decode: $metric as a temporalClaims metric is accepted") {
      val reply = one("temporalClaims", copy(temporalClaim)(_("metric") = metric))
      assert(SchemaCheck.check(synthSchema, reply).isEmpty, ujson.write(reply))
      val claims = SynthesisOutput.decode(reply).fold(rs => fail(rs.toString), _.claims)
      assert(claims.map(_.claimType) == Vector(ClaimType.Temporal))
      assert(claims.head.metric.map(_.wire) == Some(metric), claims.head.toString)
      assert(claims.head.value == Some("-1"), claims.head.toString)
    }
  }

  test("synthesis v3 schema: the caps of rag-r2 are accepted at their maximum") {
    Vector(
      "pathClaims" -> (pathClaim, 16),
      "rankingClaims" -> (rankingClaim, 8),
      "metricClaims" -> (metricClaim, 64),
      "temporalClaims" -> (temporalClaim, 32),
      "coauthorClaims" -> (coauthorClaim, 64)
    ).foreach { case (array, (claim, n)) =>
      val reply = v3(array -> ujson.Arr.from(Vector.fill(n)(claim)))
      assert(SchemaCheck.check(synthSchema, reply).isEmpty, array)
    }
  }

  // ------------------------------------------------------------------ synthesis decode (v3)

  test("synthesis v3 decode: an empty claim set is a refusal, never an empty answer") {
    SynthesisOutput.decode(v3()) match
      case Left(rs) => assert(rs.nonEmpty)
      case Right(out) => fail(s"decoded to $out")
    SynthesisOutput.decode(v3("pathClaims" -> ujson.Arr())) match
      case Left(rs) => assert(rs.nonEmpty)
      case Right(out) => fail(s"decoded to $out")
  }

  test("synthesis v3 decode: claims come out array by array in the fixed order, not in key order") {
    val reply = v3(
      "limitationClaims" -> ujson.Arr(minimal.last._2),
      "windowCoverageClaims" -> ujson.Arr(obj("window" -> "2020-2021")),
      "contextClaims" -> ujson.Arr(obj("evidenceIds" -> evIds)),
      "pathClaims" -> ujson.Arr(pathClaim),
      "kcoreClaims" -> ujson.Arr(impliedClaim),
      "teamSizeClaims" -> ujson.Arr(minimal(2)._2),
      "metricClaims" -> ujson.Arr(metricClaim)
    )
    assert(SchemaCheck.check(synthSchema, reply).isEmpty)
    val types =
      SynthesisOutput.decode(reply).fold(rs => fail(rs.toString), _.claims.map(_.claimType))
    assert(
      types == Vector(
        ClaimType.Metric,
        ClaimType.TeamSize,
        ClaimType.KCore,
        ClaimType.Path,
        ClaimType.Context,
        ClaimType.Limitation,
        ClaimType.Limitation
      ),
      types.toString
    )
  }

  test("synthesis v3 decode: the array implies the claim type, the implied metric and the code") {
    def only(array: String, c: ujson.Obj) =
      SynthesisOutput.decode(one(array, c)).fold(rs => fail(rs.toString), _.claims.head)
    assert(only(
      "componentClaims",
      impliedClaim
    ).metric.contains(CollaborationMetric.ConnectedComponent))
    assert(only("communityClaims", impliedClaim).metric.contains(CollaborationMetric.Community))
    assert(only("bridgeClaims", impliedClaim).metric.contains(CollaborationMetric.Bridge))
    assert(only("kcoreClaims", impliedClaim).metric.contains(CollaborationMetric.KCore))
    assert(only("noPathExistsClaims", noPathClaim).claimType == ClaimType.NoPathExists)
    assert(only("noPathWithinBoundsClaims", noPathClaim).claimType == ClaimType.NoPathWithinBounds)
    val cover = only("windowCoverageClaims", obj("window" -> "2020-2021"))
    assert(cover.claimType == ClaimType.Limitation && cover.limitationCode.exists(
      _.wire == "WINDOW_COVERAGE"
    ))
    val lim = only("limitationClaims", minimal.last._2)
    assert(lim.limitationCode.exists(_.wire == "EVIDENCE_INCOMPLETE") && lim.window.isEmpty)
    assert(only("metricClaims", metricClaim).claimType == ClaimType.Metric)
    assert(only("teamSizeClaims", minimal(2)._2).claimType == ClaimType.TeamSize)
  }

  test(
    "synthesis v3: every test-DSL claim type becomes a schema-valid reply (no claimType on the wire)"
  ) {
    val ids = Vector(ev)
    val dsl = Vector(
      ClaimScript.record(
        "IDENTITY",
        ids,
        researcherIds = Vector("p1"),
        identityStance = Some("CERTAIN")
      ),
      ClaimScript.record(
        "METRIC",
        ids,
        Some("PUBLICATION_COUNT"),
        value = Some("2"),
        window = Some("2020-2021"),
        researcherIds = Vector("p1")
      ),
      ClaimScript.record(
        "TEAM_SIZE",
        ids,
        Some("MAXIMUM_COAUTHORS_ON_ONE_PAPER"),
        value = Some("2"),
        window = Some("2020-2021"),
        researcherIds = Vector("p1")
      ),
      ClaimScript.record(
        "COMPONENT",
        ids,
        Some("CONNECTED_COMPONENT"),
        value = Some("c1"),
        window = Some("2020-2021"),
        researcherIds = Vector("p1")
      ),
      ClaimScript.record(
        "COMMUNITY",
        ids,
        Some("COMMUNITY"),
        value = Some("c1"),
        window = Some("2020-2021"),
        researcherIds = Vector("p1")
      ),
      ClaimScript.record(
        "BRIDGE",
        ids,
        Some("BRIDGE"),
        value = Some("0"),
        window = Some("2020-2021"),
        researcherIds = Vector("p1")
      ),
      ClaimScript.record(
        "KCORE",
        ids,
        Some("K_CORE"),
        value = Some("2"),
        window = Some("2020-2021"),
        researcherIds = Vector("p1")
      ),
      ClaimScript.record(
        "COAUTHOR",
        ids,
        window = Some("2020-2021"),
        researcherIds = Vector("p1", "p2"),
        jointCount = Some(1)
      ),
      ClaimScript.record(
        "NO_PATH_EXISTS",
        ids,
        window = Some("2020-2021"),
        pathNodes = Vector("p1", "p2")
      ),
      ClaimScript.record(
        "LIMITATION",
        limitationCode = Some("WINDOW_COVERAGE"),
        window = Some("2020-2021")
      ),
      ClaimScript.record("LIMITATION", limitationCode = Some("VALUE_NOT_COMPUTED"))
    )
    val reply = ClaimScript.replyObject(dsl)
    assert(SchemaCheck.check(synthSchema, reply).isEmpty, ujson.write(reply))
    assert(!ujson.write(reply).contains("claimType"))
    val n = SynthesisOutput.decode(reply).fold(rs => fail(rs.toString), _.claims.size)
    assert(n == dsl.size)
  }
end PlannerSynthesisV2V3ContractSpec
