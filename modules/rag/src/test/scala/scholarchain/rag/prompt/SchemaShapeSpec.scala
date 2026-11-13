package scholarchain.rag.prompt

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.plan.PlannerTestSupport

/** FIXTURE. Phase 15 D-07: the shapes the model is asked to fill must be shallow. These pins read
  * the API-sent copy of each schema (what the model's tool actually carries).
  *
  * Depth counts object levels: the root object is level 1. Arrays of strings, integers and enums
  * add no level.
  */
class SchemaShapeSpec extends AnyFunSuite:

  private val planner = PlannerTestSupport.library.get("query-planner").get
  private val synthesis = PlannerTestSupport.library.get("answer-synthesis").get

  private def apiCopy(p: PromptSpec): ujson.Value = ujson.read(StructuredOutputs.apiSchemaText(p))

  private def isObject(s: ujson.Value): Boolean =
    s.objOpt.exists(_.get("type").exists {
      case ujson.Str(t) => t == "object"
      case ujson.Arr(ts) => ts.contains(ujson.Str("object"))
      case _ => false
    })

  private def isArrayOfObjects(s: ujson.Value): Boolean =
    s.objOpt.exists(o =>
      o.get("type").contains(ujson.Str("array")) && o.get("items").exists(isObject)
    )

  /** Deepest chain of object schemas through `properties` and array `items`. */
  private def objectDepth(s: ujson.Value): Int =
    s.objOpt match
      case None => 0
      case Some(o) =>
        val below = o.get(
          "properties"
        ).flatMap(_.objOpt).map(_.value.values.map(objectDepth).maxOption.getOrElse(0))
          .getOrElse(0)
        val items = o.get("items").map(objectDepth).getOrElse(0)
        (if isObject(s) then 1 else 0) + math.max(below, items)

  private def allSchemas(s: ujson.Value): Vector[ujson.Value] =
    s.objOpt match
      case None => Vector.empty
      case Some(o) =>
        val props = o.get("properties").flatMap(_.objOpt).toVector.flatMap(_.value.values.toVector)
        val items = o.get("items").toVector
        (s +: (props ++ items)).flatMap(x => if x eq s then Vector(s) else allSchemas(x))

  private def keysDeep(v: ujson.Value): Set[String] = v match
    case o: ujson.Obj => o.value.keySet.toSet ++ o.value.values.flatMap(keysDeep)
    case a: ujson.Arr => a.value.flatMap(keysDeep).toSet
    case _ => Set.empty

  test("planner API copy: one object level, no array of objects, no window objects") {
    val copy = apiCopy(planner)
    assert(objectDepth(copy) == 1)
    assert(!allSchemas(copy).exists(isArrayOfObjects))
    assert(!copy("properties").obj.contains("targets"))
    assert(copy("properties")("windows")("items")("type") == ujson.Str("string"))
  }

  test("synthesis API copy: depth 2, claim arrays only at the root, no nested object in a claim") {
    val copy = apiCopy(synthesis)
    assert(objectDepth(copy) <= 2)
    val rootProps = copy("properties").obj
    val claimArrays = rootProps.filter((_, v) => isArrayOfObjects(v))
    assert(claimArrays.keySet == scholarchain.rag.answer.SynthesisOutput.ClaimArrays.toSet)
    claimArrays.values.foreach { arr =>
      val claim = arr("items")
      assert(!claim("properties").obj.values.exists(p => isObject(p) || isArrayOfObjects(p)))
      assert(claim("properties").obj.values.forall(p => objectDepth(p) == 0))
    }
    // a window is a plain string in every claim kind
    claimArrays.values.flatMap(_("items")("properties").obj.get("window")).foreach(w =>
      assert(w("type") == ujson.Str("string"))
    )
  }

  test("the API copies drop pattern; the full schemas keep it and enforce the window format") {
    Seq(planner, synthesis).foreach { p =>
      assert(keysDeep(ujson.read(p.outputSchemaText)).contains("pattern"))
      assert(!keysDeep(apiCopy(p)).contains("pattern"))
    }
    assert(StructuredOutputs.DroppedKeywords.contains("pattern"))
  }

  test("the full schemas are closed at every object level") {
    Seq(planner, synthesis).foreach { p =>
      allSchemas(p.outputSchema).filter(isObject).foreach(o =>
        assert(o.obj.get("additionalProperties").contains(ujson.False))
      )
    }
  }
end SchemaShapeSpec
