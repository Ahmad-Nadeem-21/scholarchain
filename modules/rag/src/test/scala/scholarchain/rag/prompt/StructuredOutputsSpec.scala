package scholarchain.rag.prompt

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.modelcall.{ModelCallLimits, StructuredOutputSpec}
import scholarchain.rag.json.SchemaCheck
import scholarchain.rag.plan.PlannerTestSupport

/** Phase 14 D-06 item 1: the API-sent schema copy drops keywords the API does not support and gives
  * a null-bearing typeless enum a `type`; the full schema and the local check are untouched.
  */
class StructuredOutputsSpec extends AnyFunSuite:

  private val planner = PlannerTestSupport.library.get("query-planner").get
  private val synthesis = PlannerTestSupport.library.get("answer-synthesis").get

  private val Dropped = StructuredOutputs.DroppedKeywords

  private val Ops =
    """["RESEARCHER_RANKING","MAXIMUM_TEAM_SIZE","DIRECT_COAUTHORS","SHORTEST_PATH","COMPONENT_LOOKUP","COMMUNITY_COMPARISON","BRIDGE_RANKING","TEMPORAL_COMPARISON","TOPIC_FILTER","INSTITUTION_FILTER","SEMANTIC_EXPLANATION"]"""

  private val ExpectedPlanner: String =
    s"""{
      "$$schema":"https://json-schema.org/draft/2020-12/schema",
      "$$id":"scholarchain:prompts/schemas/query-planner-output-v2",
      "title":"QueryPlanner model output (query-planner-output-v2)",
      "description":${ujson.write(ujson.read(planner.outputSchemaText)("description"))},
      "x-schemaVersion":"query-planner-output-v2",
      "type":"object",
      "additionalProperties":false,
      "required":["schemaVersion","operations","researcherNames","rankingMetric","resultLimit","windows","topics","institutions","venues"],
      "properties":{
        "schemaVersion":{"const":"query-planner-output-v2"},
        "operations":{"type":"array","minItems":1,"items":{"enum":$Ops}},
        "researcherNames":{"type":"array","items":{"type":"string"}},
        "rankingMetric":{"type":["string","null"],"enum":["PUBLICATION_COUNT","DISTINCT_COAUTHOR_COUNT","TOTAL_COAUTHOR_OCCURRENCES","AVERAGE_COAUTHORS_PER_PAPER","MAXIMUM_COAUTHORS_ON_ONE_PAPER","WEIGHTED_DEGREE","BRIDGE","K_CORE",null]},
        "resultLimit":{"type":["integer","null"]},
        "windows":{"type":"array","items":{"type":"string"}},
        "topics":{"type":"array","items":{"type":"string"}},
        "institutions":{"type":"array","items":{"type":"string"}},
        "venues":{"type":"array","items":{"type":"string"}}}}"""

  private def keysDeep(v: ujson.Value): Set[String] = v match
    case o: ujson.Obj => o.value.keySet.toSet ++ o.value.values.flatMap(keysDeep)
    case a: ujson.Arr => a.value.flatMap(keysDeep).toSet
    case _ => Set.empty

  /** Strips the dropped keywords from a full-schema tree (test-side reference, schema positions
    * only) so the copy can be compared to "the same structure minus those keywords".
    */
  private def stripped(v: ujson.Value, inProps: Boolean = false): ujson.Value = v match
    case o: ujson.Obj =>
      val m = ujson.Obj()
      o.value.foreach { (k, x) =>
        if inProps || !Dropped.contains(k) then
          m.value(k) = stripped(x, inProps = !inProps && k == "properties")
      }
      m
    case a: ujson.Arr => ujson.Arr.from(a.value.map(stripped(_)))
    case other => other

  private def withoutAddedTypes(copy: ujson.Value, full: ujson.Value): ujson.Value =
    (copy, full) match
      case (c: ujson.Obj, f: ujson.Obj) =>
        val m = ujson.Obj()
        c.value.foreach { (k, x) =>
          if !(k == "type" && !f.value.contains("type")) then
            m.value(k) = withoutAddedTypes(x, f.value.getOrElse(k, ujson.Null))
        }
        m
      case (c: ujson.Arr, f: ujson.Arr) if c.value.size == f.value.size =>
        ujson.Arr.from(c.value.zip(f.value).map((x, y) => withoutAddedTypes(x, y)))
      case (c, _) => c

  test(
    "the planner copy is exactly the full schema minus the dropped keywords, with the enum typed"
  ) {
    val copy = ujson.read(StructuredOutputs.apiSchemaText(planner))
    assert(copy == ujson.read(ExpectedPlanner))
    assert(keysDeep(copy).intersect(Dropped).isEmpty)
    assert(copy("properties")("rankingMetric")("type") == ujson.Arr("string", "null"))
  }

  test("the synthesis copy has the same structure minus the dropped keywords") {
    val full = ujson.read(synthesis.outputSchemaText)
    val copy = ujson.read(StructuredOutputs.apiSchemaText(synthesis))
    assert(keysDeep(copy).intersect(Dropped).isEmpty)
    // "pattern" is dropped from the copy too (phase 15); "const", "enum" and "required" stay.
    assert(keysDeep(copy).contains("enum") && keysDeep(copy).contains("required"))
    assert(keysDeep(ujson.read(synthesis.outputSchemaText)).contains("pattern"))
    assert(withoutAddedTypes(copy, stripped(full)) == stripped(full))
    val metric = copy("properties")("metricClaims")("items")("properties")
    assert(metric("metric").obj.get("type").isEmpty) // no null member in v3: left alone
    assert(metric("window")("type") == ujson.Str("string")) // a window is a plain string
    val path = copy("properties")("pathClaims")("items")("properties")
    assert(path("hopCount")("type") == ujson.Str("integer"))
  }

  test("deterministic: the same input gives the same text, and the full schema text is untouched") {
    assert(StructuredOutputs.apiSchemaText(planner) == StructuredOutputs.apiSchemaText(planner))
    assert(planner.outputSchemaText.contains("\"maxLength\": 200"))
    assert(planner.outputSchemaText.contains("\"minimum\": 1"))
    assert(StructuredOutputs.apiSchemaText(planner) != planner.outputSchemaText)
  }

  test("the copy is a JSON object that passes the StructuredOutputSpec bounds") {
    Seq(
      (planner, StructuredOutputs.PlannerToolName, StructuredOutputs.PlannerToolDescription),
      (synthesis, StructuredOutputs.SynthesisToolName, StructuredOutputs.SynthesisToolDescription)
    ).foreach { (p, name, desc) =>
      val text = StructuredOutputs.apiSchemaText(p)
      assert(ujson.read(text).isInstanceOf[ujson.Obj])
      val budget = PlannerTestSupport.limits().runtime.promptBudgetChars
      val cl = ModelCallLimits.of(1, budget, budget, 1000).fold(p => fail(p.mkString), identity)
      val r = StructuredOutputs.specFor(p, name, desc, cl)
      assert(text.length <= budget && r.isRight)
      r.foreach(s => assert(s.schemaJson == text))
    }
    assert(
      StructuredOutputSpec.MaxDescriptionChars >= StructuredOutputs.PlannerToolDescription.length
    )
  }

  test("the full planner schema still rejects what the copy no longer constrains") {
    def plan(mod: ujson.Value => Unit): ujson.Value =
      val v = ujson.read(
        """{"schemaVersion":"query-planner-output-v2","operations":["DIRECT_COAUTHORS"],
          |"researcherNames":["Alda Quorvane"],"rankingMetric":null,"resultLimit":3,
          |"windows":[],"topics":[],"institutions":[],"venues":[]}""".stripMargin
      )
      mod(v)
      v
    def violations(v: ujson.Value) = SchemaCheck.check(planner.compiledSchema, v)
    assert(violations(plan(_ => ())).isEmpty)
    assert(violations(plan(_("resultLimit") = 0)).nonEmpty)
    assert(violations(plan(_("resultLimit") = 1001)).nonEmpty)
    assert(violations(plan(_("researcherNames") =
      ujson.Arr("Alda Quorvane", "Alda Quorvane")
    )).nonEmpty)
    assert(violations(plan(_("researcherNames") = ujson.Arr("a" * 201))).nonEmpty)
    assert(violations(plan(_("researcherNames") = ujson.Arr(""))).nonEmpty)
    // the window pattern is enforced locally even though the API copy no longer carries it
    Seq("999-2000", "2020", "2020-21", "2020 - 2021", "2020-2021 ", "[\"2020-2021\"]").foreach {
      w =>
        assert(violations(plan(_("windows") = ujson.Arr(w))).nonEmpty, w)
    }
    assert(violations(plan(_("windows") = ujson.Arr("2020-2021"))).isEmpty)
    assert(violations(plan(_("windows") = ujson.Arr(ujson.Obj("startYear" -> 2020)))).nonEmpty)
    assert(violations(plan(_("windows") = ujson.Str("not an array"))).nonEmpty)
  }
