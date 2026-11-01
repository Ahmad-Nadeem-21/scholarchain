package scholarchain.rag.json

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.plan.PlannerTestSupport

class SchemaCheckSpec extends AnyFunSuite:

  private def compiled(s: String) =
    SchemaCheck.compile(ujson.read(s)).fold(ps => fail(ps.mkString("; ")), identity)

  private def keywords(schema: String, value: String): Vector[String] =
    SchemaCheck.check(compiled(schema), ujson.read(value)).map(_.keyword)

  test("a schema with an unsupported keyword is refused, not silently weakened") {
    val r = SchemaCheck.compile(ujson.read("""{"type":"string","format":"email","oneOf":[]}"""))
    assert(r.left.exists(_.exists(_.contains("unsupported schema keyword"))))
  }

  test("an object schema that is not closed is refused") {
    val open = SchemaCheck.compile(ujson.read("""{"type":"object","properties":{}}"""))
    assert(open.left.exists(_.exists(_.contains("additionalProperties"))))
    val nested = SchemaCheck.compile(
      ujson.read(
        """{"type":"object","additionalProperties":false,"properties":{"a":{"type":"object"}}}"""
      )
    )
    assert(nested.isLeft)
    val allowsExtra =
      SchemaCheck.compile(ujson.read("""{"type":"object","additionalProperties":true}"""))
    assert(allowsExtra.isLeft)
  }

  private val schema =
    """{"type":"object","additionalProperties":false,"required":["a","n"],
      |"properties":{
      |  "a":{"type":"array","minItems":1,"maxItems":2,"uniqueItems":true,"items":{"enum":["X","Y",null]}},
      |  "n":{"type":["integer","null"],"minimum":1,"maximum":9},
      |  "s":{"type":"string","minLength":2,"maxLength":4,"pattern":"^[a-z]+$"},
      |  "c":{"const":"k"}}}""".stripMargin

  test("a valid value has no violation") {
    assert(keywords(schema, """{"a":["X",null],"n":null,"s":"ab","c":"k"}""").isEmpty)
  }

  test("each keyword reports its own violation") {
    assert(keywords(schema, """{"n":1}""") == Vector("required"))
    assert(keywords(schema, """{"a":["X"],"n":1,"z":1}""") == Vector("additionalProperties"))
    assert(keywords(schema, """{"a":[],"n":1}""") == Vector("minItems"))
    assert(keywords(schema, """{"a":["X","Y","X"],"n":1}""").contains("maxItems"))
    assert(keywords(schema, """{"a":["X","X"],"n":1}""") == Vector("uniqueItems"))
    assert(keywords(schema, """{"a":["Z"],"n":1}""") == Vector("enum"))
    assert(keywords(schema, """{"a":["X"],"n":1.5}""") == Vector("type"))
    assert(keywords(schema, """{"a":["X"],"n":0}""") == Vector("minimum"))
    assert(keywords(schema, """{"a":["X"],"n":10}""") == Vector("maximum"))
    assert(keywords(schema, """{"a":["X"],"n":1,"s":"a"}""") == Vector("minLength"))
    assert(keywords(schema, """{"a":["X"],"n":1,"s":"abcde"}""") == Vector("maxLength"))
    assert(keywords(schema, """{"a":["X"],"n":1,"s":"A1"}""") == Vector("pattern"))
    assert(keywords(schema, """{"a":["X"],"n":1,"c":"j"}""") == Vector("const"))
  }

  test("a control or line-separator character in a string value or key is a violation") {
    val tab = ujson.Obj("a" -> ujson.Arr("X"), "n" -> 1, "s" -> "a\tb")
    assert(SchemaCheck.check(compiled(schema), tab).map(_.keyword).contains("control-character"))
    val sep =
      ujson.Obj("a" -> ujson.Arr("X"), "n" -> 1, "s" -> ("ab" + new String(Array(0x2028), 0, 1)))
    assert(SchemaCheck.check(compiled(schema), sep).map(_.keyword).contains("control-character"))
  }

  test("violation paths from model-chosen keys are escaped and cut") {
    val long = "k" * 100 + new String(Array(0x07), 0, 1)
    val vs =
      SchemaCheck.check(compiled(schema), ujson.Obj("a" -> ujson.Arr("X"), "n" -> 1, long -> 1))
    val path = vs.find(_.keyword == "additionalProperties").get.path
    assert(path.length < 80 && path.endsWith("..."))
    assert(path.forall(c => c >= ' ' && c <= '~'))
  }

  test("the shipped planner schema compiles and is closed everywhere") {
    val spec = PlannerTestSupport.library.get("query-planner").get
    assert(SchemaCheck.compile(spec.outputSchema).isRight)
    assert(spec.outputSchema("additionalProperties") == ujson.False)
  }
