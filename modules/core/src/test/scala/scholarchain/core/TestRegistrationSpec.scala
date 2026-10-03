package scholarchain.core

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.Suite
import org.scalatest.funsuite.AnyFunSuite

/** Phase 4 repair-05 (#9): every `test(...)` in core's test tree is registered.
  *
  * In Scala 3 a body brace on the line after `test("name")` is not the call's argument: the block
  * runs once in the constructor and the test is never registered, so it silently never runs. This
  * spec fails when (a) any `test(` call's closing parenthesis is not followed by `{` on the same
  * line, or (b) a suite whose tests are all literal `test(` calls registers a different number of
  * tests than its source declares. Suites that register tests in a loop (`xs.foreach { e =>
  * test(...) }`) declare fewer calls than they register; for them the check is that every loop
  * registers at least one test per declared call and that no declared literal test name is missing.
  */
class TestRegistrationSpec extends AnyFunSuite:

  private val testRoot: Path = CoreSources.testScala

  private val TestCall = """(?m)^[ \t]*test\(""".r
  private val LiteralName = """(?m)^[ \t]*test\("((?:[^"\\]|\\.)*)"\)""".r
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

  private def unescape(s: String): String = StringContext.processEscapes(s)

  private def registered(src: String): Vector[String] =
    val fqn = Package.findFirstMatchIn(src).map(_.group(1) + ".").getOrElse("") +
      SuiteClass.findFirstMatchIn(src).get.group(1)
    Class.forName(fqn).getDeclaredConstructor().newInstance().asInstanceOf[Suite].testNames.toVector

  test("the checker recognises a detached body and accepts an attached one") {
    val detached = "class A extends AnyFunSuite:\n  test(\"a (b) \\\" c\")\n  {\n  }\n"
    val attached = "class A extends AnyFunSuite:\n  test(\"a (b)\" +\n    \"c\") {\n  }\n"
    assert(detachedBodies(detached) == Vector(2))
    assert(detachedBodies(attached).isEmpty)
  }

  test("every test( call in modules/core/src/test keeps its body brace on the same line") {
    val found = specs
    assert(found.size >= 7, s"only ${found.size} specs found under $testRoot")
    val bad =
      found.flatMap((p, src) => detachedBodies(src).map(l => s"${testRoot.relativize(p)}:$l"))
    assert(bad.isEmpty, s"test bodies not attached to test(...): ${bad.mkString(", ")}")
  }

  test("every suite registers every test its source declares") {
    val report = specs.map { (p, src) =>
      val declared = TestCall.findAllMatchIn(src).size
      val literal = LiteralName.findAllMatchIn(src).map(m => unescape(m.group(1))).toVector
      val names = registered(src)
      (testRoot.relativize(p).toString, declared, literal, names)
    }
    val problems = report.flatMap { (file, declared, literal, names) =>
      val missing = literal.filterNot(names.contains)
      val loops = declared - literal.size
      val countOk =
        if loops == 0 then names.size == declared else names.size >= declared
      Option.when(missing.nonEmpty || !countOk)(
        s"$file declared=$declared registered=${names.size} missing=${missing.mkString("|")}"
      )
    }
    info(
      report
        .map((f, d, _, n) => s"$f declared=$d registered=${n.size}")
        .mkString("; ")
    )
    assert(problems.isEmpty, problems.mkString("; "))
  }
