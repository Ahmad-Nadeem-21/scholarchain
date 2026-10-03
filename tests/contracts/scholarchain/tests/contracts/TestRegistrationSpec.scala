package scholarchain.tests.contracts

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.Suite
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.tests.support.MrFixture

/** Phase 4 repair-05, review finding #9: every `test(...)` in the tests/ tree is registered.
  *
  * In Scala 3 a body brace on the line after `test("name")` is not the call's argument: the block
  * runs once in the constructor and the test is never registered, so it silently never runs. This
  * spec fails when (a) a `test(` call's closing parenthesis is not followed by `{` on the same
  * line, (b) a suite does not register a test whose literal name its source declares, (c) a suite
  * whose calls all have literal names registers a different number of tests than it declares, (d) a
  * suite with interpolated names (tests registered in a loop) registers fewer tests than it
  * declares calls, or registers no test starting with the static prefix of an interpolated name, or
  * (e) a source uses `ignore(`. Declared and registered counts are reported per spec.
  *
  * Modeled on modules/hadoop's and modules/core's TestRegistrationSpec (which cover their own test
  * trees only).
  */
class TestRegistrationSpec extends AnyFunSuite:

  private val treeNames = Vector("contracts", "integration", "adversarial")
  private def trees: Vector[Path] = treeNames.map(MrFixture.repoRoot.resolve("tests").resolve(_))

  private val TestCall = """(?m)^[ \t]*test\(""".r
  private val IgnoreCall = """(?m)^[ \t]*ignore\(""".r
  private val LiteralName = """(?m)^[ \t]*test\(\s*"((?:[^"\\]|\\.)*)"\s*\)""".r
  private val Interpolated = """(?m)^[ \t]*test\(\s*s"((?:[^"\\$]|\\.)*)""".r
  private val Package = """(?m)^package\s+([\w.]+)""".r
  private val SuiteClass = """(?m)^class\s+(\w+)\s+extends\s+AnyFunSuite""".r

  private def specs: Vector[(Path, String)] =
    trees.filter(Files.isDirectory(_)).flatMap { t =>
      val files = Files.walk(t)
      try
        files.iterator.asScala
          .filter(_.toString.endsWith(".scala"))
          .map(p => p -> new String(Files.readAllBytes(p), UTF_8))
          .filter((_, src) => SuiteClass.findFirstIn(src).isDefined)
          .toVector
      finally files.close()
    }.sortBy(_._1.toString)

  private def rel(p: Path): String =
    MrFixture.repoRoot.relativize(p).toString.replace('\\', '/')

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

  private def registered(src: String): Vector[String] =
    val fqn = Package.findFirstMatchIn(src).map(_.group(1) + ".").getOrElse("") +
      SuiteClass.findFirstMatchIn(src).get.group(1)
    Class.forName(fqn).getDeclaredConstructor().newInstance().asInstanceOf[Suite].testNames.toVector

  /** Problems of one spec source given the names its suite registered (empty when it is sound). */
  def problems(src: String, names: Vector[String]): Vector[String] =
    val declared = TestCall.findAllMatchIn(src).size
    val literal =
      LiteralName.findAllMatchIn(src).map(m => StringContext.processEscapes(m.group(1))).toVector
    val prefixes = Interpolated.findAllMatchIn(src).map(_.group(1)).toVector
    val looped = declared - literal.size
    val missing = literal.filterNot(names.contains).map(n => s"missing '$n'")
    val count =
      if looped == 0 && names.size != declared then
        Vector(s"declared=$declared registered=${names.size}")
      else if looped > 0 && names.size < declared then
        Vector(s"declared=$declared (looped=$looped) registered=${names.size}")
      else Vector.empty
    val unmatched = prefixes.filterNot(p => names.exists(_.startsWith(p)))
      .map(p => s"no registered test starts with interpolated prefix '$p'")
    val detached = detachedBodies(src).map(l => s"detached body at line $l")
    val ignored = IgnoreCall.findAllMatchIn(src).map(m =>
      s"ignore( at line ${src.substring(0, m.start).count(_ == '\n') + 1}"
    ).toVector
    missing ++ count ++ unmatched ++ detached ++ ignored

  test("the checker flags a detached body, a lost literal test, a short loop, and ignore(") {
    val detached = "class A extends AnyFunSuite:\n  test(\"a (b) \\\" c\")\n  {\n  }\n"
    val attached = "class A extends AnyFunSuite:\n  test(\"a (b)\" +\n    \"c\") {\n  }\n"
    assert(detachedBodies(detached) == Vector(2))
    assert(detachedBodies(attached).isEmpty)
    val two = "class A extends AnyFunSuite:\n  test(\"x\") {\n  }\n  test(\"y\") {\n  }\n"
    assert(problems(two, Vector("x", "y")).isEmpty)
    assert(problems(two, Vector("x")) == Vector("missing 'y'", "declared=2 registered=1"))
    val loop = "class A extends AnyFunSuite:\n  xs.foreach { x =>\n    test(s\"case $x\") {\n" +
      "    }\n  }\n  test(\"z\") {\n  }\n"
    assert(problems(loop, Vector("case 1", "case 2", "z")).isEmpty)
    assert(problems(loop, Vector("z")) ==
      Vector(
        "declared=2 (looped=1) registered=1",
        "no registered test starts with interpolated prefix 'case '"
      ))
    val ig = "class A extends AnyFunSuite:\n  ignore(\"q\") {\n  }\n"
    assert(problems(ig, Vector.empty) == Vector("ignore( at line 2"))
  }

  test("every suite under tests/** registers every test its source declares") {
    val found = specs
    assert(found.size >= 20, s"only ${found.size} specs found under ${trees.mkString(", ")}")
    val report = found.map { (p, src) =>
      val names = registered(src)
      (rel(p), TestCall.findAllMatchIn(src).size, names.size, problems(src, names))
    }
    info(
      report.map((f, d, r, _) => s"$f declared=$d registered=$r").mkString("; ") +
        s"; TOTAL declared=${report.map(_._2).sum} registered=${report.map(_._3).sum}"
    )
    val bad = report.filter(_._4.nonEmpty).map((f, _, _, ps) => s"$f: ${ps.mkString(", ")}")
    assert(bad.isEmpty, bad.mkString("; "))
  }
