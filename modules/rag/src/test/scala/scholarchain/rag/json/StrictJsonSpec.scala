package scholarchain.rag.json

import org.scalatest.funsuite.AnyFunSuite

class StrictJsonSpec extends AnyFunSuite:

  private def code(text: String): String =
    StrictJson.parse(text).left.map(_.code).swap.getOrElse(fail(s"parsed: $text"))

  /** The six characters of a JSON unicode escape (backslash, u, four hex digits), built from parts
    * so that this source holds no unicode escape for the formatter to rewrite.
    */
  private def u(n: Int): String = "\\" + "u" + f"$n%04x"

  test("valid JSON parses, including nested values, escapes and surrogate pairs") {
    val text =
      """ {"a":[1,2.5,-3e2,true,false,null],"b":{"c":"x""" + "\\n" + "y" + u(0xe9) + u(0xd83d) +
        u(0xde00) + """"}} """
    val v = StrictJson.parse(text)
    assert(v.isRight)
    assert(v.toOption.get("a").arr.size == 6)
    assert(
      v.toOption.get("b")("c").str == "x" + "\n" + "y" + new String(Array(0xe9, 0x1f600), 0, 2)
    )
  }

  test("a duplicate key is refused, at any depth") {
    assert(code("""{"a":1,"a":2}""") == "duplicate-key")
    assert(code("""{"x":{"a":1,"b":2,"a":3}}""") == "duplicate-key")
  }

  test("text after the value, a code fence, a comment and a BOM are refused") {
    assert(code("""{"a":1} {"b":2}""") == "trailing-text")
    assert(code("```json\n{\"a\":1}\n```") == "not-json")
    assert(code("""{"a":1} // done""") == "trailing-text")
    assert(code(new String(Array(0xfeff), 0, 1) + """{"a":1}""") == "not-json")
    assert(code("Sure! {\"a\":1}") == "not-json")
  }

  test("a reply cut short is reported as truncated") {
    assert(code("""{"a":[1,2""") == "truncated")
    assert(code("""{"a":"abc""") == "truncated")
    assert(code("""{"a":tru""") == "truncated")
    assert(code("") == "truncated")
  }

  test("non-standard numbers, raw control characters and bad escapes are refused") {
    assert(code("""{"a":NaN}""") == "not-json")
    assert(code("""{"a":01}""") == "not-json")
    assert(code("""{"a":1.}""") == "not-json")
    assert(code("""{"a":+1}""") == "not-json")
    assert(code("""{"a":1e999}""") == "not-json")
    assert(code("{\"a\":\"x\ty\"}") == "not-json")
    assert(code("""{"a":"\q"}""") == "not-json")
    assert(code("""{"a":"""" + u(0xd800) + """"}""") == "not-json")
    assert(code("""{'a':1}""") == "not-json")
    assert(code("""{"a":1,}""") == "not-json")
  }

  test("nesting beyond the structural limit is refused") {
    assert(StrictJson.parse("[" * StrictJson.MaxDepth + "]" * StrictJson.MaxDepth).isRight)
    assert(code("[" * (StrictJson.MaxDepth + 2) + "]" * (StrictJson.MaxDepth + 2)) == "too-deep")
  }
