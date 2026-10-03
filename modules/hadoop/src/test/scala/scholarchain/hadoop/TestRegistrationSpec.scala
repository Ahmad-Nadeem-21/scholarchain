package scholarchain.hadoop

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.Suite
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.hadoop.testkit.PipelineFixture

/** Phase 4 repair-04 (D15): every `test(...)` in this module's test tree is registered.
  *
  * In Scala 3 a body brace on the line after `test("name")` is not the call's argument: the block
  * runs once in the constructor and the test is never registered, so it silently never runs. This
  * spec fails when (a) any `test(` call's closing parenthesis is not followed by `{` on the same
  * line, or (b) a suite registers fewer or more tests than its source declares.
  */
class TestRegistrationSpec extends AnyFunSuite:

  private val testRoot: Path =
    PipelineFixture.repoRoot.resolve("modules/hadoop/src/test/scala")

  private val TestCall = """(?m)^[ \t]*test\(""".r
  private val Package = """(?m)^package\s+([\w.]+)""".r
  private val SuiteClass = """(?m)^class\s+(\w+)\s+extends\s+AnyFunSuite""".r

  private def specs: Vector[(Path, String)] =
    val files = Files.walk(testRoot)
    try
      files.iterator.asScala
        .filter(p => p.toString.endsWith(".scala"))
        .map(p => p -> new String(Files.readAllBytes(p), UTF_8))
        .filter((_, src) => SuiteClass.findFirstIn(src).isDefined)
        .toVector
        .sortBy(_._1.toString)
    finally files.close()

  /** Line numbers of `test(` calls whose closing `)` is not followed by `{` on the same line. */
  def detachedBodies(src: String): Vector[Int] =
    TestCall.findAllMatchIn(src).toVector.flatMap { m =>
      val close = closingParen(src, m.end)
      val rest = if close < 0 then "" else src.substring(close + 1).takeWhile(_ != '\n').trim
      if rest.startsWith("{") then None
      else Some(src.substring(0, m.start).count(_ == '\n') + 1)
    }

  /** Index of the `)` matching the `(` just before `from`, skipping string literals; -1 if none. */
  private def closingParen(s: String, from: Int): Int =
    var i = from
    var depth = 1
    var result = -1
    while result < 0 && i < s.length do
      if s.startsWith("\"\"\"", i) then
        val j = s.indexOf("\"\"\"", i + 3)
        i = if j < 0 then s.length else j + 3
      else if s.charAt(i) == '"' then
        i += 1
        while i < s.length && s.charAt(i) != '"' do
          i += (if s.charAt(i) == '\\' then 2 else 1)
        i += 1
      else
        if s.charAt(i) == '(' then depth += 1
        else if s.charAt(i) == ')' then
          depth -= 1
          if depth == 0 then result = i
        i += 1
    result

  test("the checker recognises a detached body and accepts an attached one") {
    val detached = "class A extends AnyFunSuite:\n  test(\"a (b) \\\" c\")\n  {\n  }\n"
    val attached = "class A extends AnyFunSuite:\n  test(\"a (b)\" +\n    \"c\") {\n  }\n"
    assert(detachedBodies(detached) == Vector(2))
    assert(detachedBodies(attached).isEmpty)
  }

  test("every test( call in modules/hadoop/src/test keeps its body brace on the same line") {
    val found = specs
    assert(found.size >= 15, s"only ${found.size} specs found under $testRoot")
    val bad =
      found.flatMap((p, src) => detachedBodies(src).map(l => s"${testRoot.relativize(p)}:$l"))
    assert(bad.isEmpty, s"test bodies not attached to test(...): ${bad.mkString(", ")}")
  }

  test("every suite registers exactly the tests its source declares") {
    val mismatches = specs.flatMap { (p, src) =>
      val fqn = Package.findFirstMatchIn(src).map(_.group(1) + ".").getOrElse("") +
        SuiteClass.findFirstMatchIn(src).get.group(1)
      val declared = TestCall.findAllMatchIn(src).size
      val registered =
        Class.forName(fqn).getDeclaredConstructor().newInstance().asInstanceOf[Suite].testNames.size
      if declared == registered then None
      else Some(s"$fqn declared=$declared registered=$registered")
    }
    assert(mismatches.isEmpty, mismatches.mkString("; "))
  }
