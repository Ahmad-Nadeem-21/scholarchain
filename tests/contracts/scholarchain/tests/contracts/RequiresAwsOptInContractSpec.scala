package scholarchain.tests.contracts

import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.tests.support.{MrFixture, SourceScan}

/** Phase 12 app track, A7 item 5. No `RequiresAws`-tagged suite may be reachable without its
  * explicit opt-in environment variable. Two layers keep the live specs inert in `sbt check`:
  *   - the tag is excluded by `-l scholarchain.RequiresAws` in `build.sbt` (checked here), and
  *   - every live spec also refuses to run (cancels) unless its own opt-in variable is exactly `1`.
  *
  * The scan reads every `.scala` file below `tests/` and `modules/<m>/src/test/`, strips comments
  * and string literals, and treats a file as a live spec when it uses the `RequiresAws` identifier
  * in code (an import or the tag's own definition does not count). Each live spec must call one of
  * the known opt-in gates ([[Gates]]). The opt-in variables are DECLARED in code as
  * `val ...OptIn... = "SCHOLARCHAIN_..."`; the declared set must equal [[KnownOptIns]], so a new
  * live spec (or a new opt-in variable) fails here until it is added deliberately. Each declared
  * variable must be tested for exactly `"1"` in its own file.
  *
  * Needles that this file's text could match are assembled at run time; its strings and comments
  * are also stripped by the scanner.
  */
class RequiresAwsOptInContractSpec extends AnyFunSuite:
  private val repo: Path = MrFixture.repoRoot
  private val tag = "Requires" + "Aws"

  /** The opt-in variables of the known live specs (storage live specs, Bedrock spike, fault). */
  private val KnownOptIns: Set[String] = Set(
    "SCHOLARCHAIN_LIVE_" + "DYNAMO",
    "SCHOLARCHAIN_LIVE_" + "S3",
    "SCHOLARCHAIN_LIVE_" + "VECTORS",
    "SCHOLARCHAIN_LIVE_" + "NEPTUNE",
    "SCHOLARCHAIN_LIVE_" + "SQS",
    "SCHOLARCHAIN_LIVE_" + "TITAN",
    "SCHOLARCHAIN_LIVE_" + "SECRETS",
    "SCHOLARCHAIN_BEDROCK_" + "SPIKE",
    "SCHOLARCHAIN_FAULT_" + "LIVE"
  )

  /** A call that gates a live spec, with the opt-in variable it enforces. */
  private val Gates: Vector[(String, scala.util.matching.Regex, String)] = Vector(
    ("LiveAwsConfig.s3", """\bLiveAwsConfig\s*\.\s*s3\s*\(""".r, "SCHOLARCHAIN_LIVE_" + "S3"),
    (
      "LiveAwsConfig.vectors",
      """\bLiveAwsConfig\s*\.\s*vectors\s*\(""".r,
      "SCHOLARCHAIN_LIVE_" + "VECTORS"
    ),
    (
      "LiveVectors.require",
      """\bLiveVectors\s*\.\s*require\b""".r,
      "SCHOLARCHAIN_LIVE_" + "VECTORS"
    ),
    (
      "LiveAwsConfig.neptune",
      """\bLiveAwsConfig\s*\.\s*neptune\s*\(""".r,
      "SCHOLARCHAIN_LIVE_" + "NEPTUNE"
    ),
    (
      "LiveNeptune.require",
      """\bLiveNeptune\s*\.\s*require\b""".r,
      "SCHOLARCHAIN_LIVE_" + "NEPTUNE"
    ),
    ("LiveAwsConfig.sqs", """\bLiveAwsConfig\s*\.\s*sqs\s*\(""".r, "SCHOLARCHAIN_LIVE_" + "SQS"),
    (
      "LiveAwsConfig.titan",
      """\bLiveAwsConfig\s*\.\s*titan\s*\(""".r,
      "SCHOLARCHAIN_LIVE_" + "TITAN"
    ),
    (
      "LiveAwsConfig.secrets",
      """\bLiveAwsConfig\s*\.\s*secrets\s*\(""".r,
      "SCHOLARCHAIN_LIVE_" + "SECRETS"
    ),
    (
      "LiveDynamoConfig.load",
      """\bLiveDynamoConfig\s*\.\s*load\s*\(""".r,
      "SCHOLARCHAIN_LIVE_" + "DYNAMO"
    ),
    (
      "BedrockSpike.optedIn",
      """\bBedrockSpike\s*\.\s*optedIn\b""".r,
      "SCHOLARCHAIN_BEDROCK_" + "SPIKE"
    ),
    (
      "LiveAdapters.optedIn",
      """\bLiveAdapters\s*\.\s*optedIn\b""".r,
      "SCHOLARCHAIN_FAULT_" + "LIVE"
    )
  )

  private val DeclRe = """\bval\s+(\w*OptIn\w*)\s*=\s*"([^"\n]*)"""".r

  private def rel(p: Path): String = repo.relativize(p).toString.replace('\\', '/')

  /** Every test source: all of `tests/` and every `modules/<m>/src/test`. */
  private lazy val testFiles: Vector[Path] =
    val mods = Files.list(repo.resolve("modules"))
    val moduleTests =
      try
        mods.iterator.asScala.filter(Files.isDirectory(_)).toVector.sortBy(_.toString)
          .flatMap(m => SourceScan.scalaFiles(m.resolve("src").resolve("test")))
      finally mods.close()
    (SourceScan.scalaFiles(repo.resolve("tests")) ++ moduleTests).distinct

  private lazy val sources: Vector[(String, String)] =
    testFiles.map(p => rel(p) -> SourceScan.read(p))

  /** Does `src` use the tag identifier in code (not in an import, comment or string)? */
  def usesTag(src: String): Boolean =
    val code = SourceScan.code(src, blankStrings = true)
    val id = ("""\b""" + tag + """\b""").r
    code.split("\n", -1).exists { line =>
      val t = line.trim
      !t.startsWith("import ") && !t.matches("""object\s+""" + tag + """\b.*""") &&
      id.findFirstIn(line).isDefined
    }

  /** The declared opt-in variables of `src` (name, value), comments stripped, strings kept. */
  def optInDecls(src: String): Vector[(String, String)] =
    DeclRe.findAllMatchIn(SourceScan.code(src, blankStrings = false))
      .map(m => m.group(1) -> m.group(2)).toVector

  /** The gate names `src` calls in code. */
  def gatesCalled(src: String): Vector[String] =
    val code = SourceScan.code(src, blankStrings = true)
    Gates.collect { case (n, re, _) if re.findFirstIn(code).isDefined => n }

  test("the tag and opt-in detectors work on planted sources") {
    val live = "import x.RequiresAws\nclass A { test(\"a\", " + tag + ") { } }\n"
    assert(usesTag(live))
    assert(!usesTag("import x." + tag + "\nobject " + tag + " extends Tag(\"t\")\n"))
    assert(!usesTag("// " + tag + " in a comment\nval s = \"" + tag + "\"\n"))
    val decl =
      "val " + "S3OptIn = \"SCHOLARCHAIN_LIVE_X\"\n// val " + "BOptIn = \"SCHOLARCHAIN_Y\"\n"
    assert(optInDecls(decl) == Vector("S3OptIn" -> "SCHOLARCHAIN_LIVE_X"))
    assert(gatesCalled("val c = LiveAwsConfig.s3(sys.env.get)").nonEmpty)
    assert(gatesCalled("// LiveAwsConfig.s3(env)\n").isEmpty)
    assert(gatesCalled("val c = Other.load(env)").isEmpty)
  }

  test("the scan reads a non-trivial set of test sources from tests/ and modules/*/src/test") {
    assert(testFiles.size >= 150, s"test sources seen: ${testFiles.size}")
    assert(testFiles.exists(p => rel(p).startsWith("tests/")))
    assert(testFiles.exists(p => rel(p).startsWith("modules/storage/src/test/")))
    assert(testFiles.exists(p => rel(p).startsWith("modules/services/src/test/")))
  }

  test("build.sbt excludes the RequiresAws tag from every project's tests") {
    val src = SourceScan.read(repo.resolve("build.sbt"))
    assert(src.contains("lazy val requiresAwsTag = \"scholarchain." + tag + "\""), "tag value")
    val exclusion =
      """Test\s*/\s*testOptions\s*\+=\s*Tests\.Argument\(\s*TestFrameworks\.ScalaTest\s*,\s*"-l"\s*,\s*requiresAwsTag""".r
    assert(exclusion.findFirstIn(src).isDefined, "no `-l requiresAwsTag` test option")
    // It sits in commonSettings, which every module and the cross-module project use.
    val common = src.substring(src.indexOf("lazy val commonSettings"))
    assert(exclusion.findFirstIn(common.take(common.indexOf("lazy val jvmModuleOpens"))).isDefined)
    val uses = """\.settings\(\s*commonSettings""".r.findAllIn(src).size
    assert(uses >= 7, s"projects using commonSettings: $uses")
  }

  test("every file that uses the RequiresAws tag calls a known opt-in gate") {
    val live = sources.filter((_, s) => usesTag(s))
    info(s"live (tagged) sources: ${live.map(_._1.split('/').last).mkString(", ")}")
    val names = live.map(_._1.split('/').last).toSet
    val expected = Set(
      "DynamoStoreLiveSpec.scala",
      "S3ObjectStoreLiveSpec.scala",
      "S3VectorsLiveSpec.scala",
      "NeptuneLiveSpec.scala",
      "SqsWorkQueueLiveSpec.scala",
      "TitanLiveSpec.scala",
      "SecretsLiveSpec.scala",
      "BedrockSpikeLiveSpec.scala",
      "FaultInjectionLiveSpec.scala"
    )
    assert(
      expected.subsetOf(names),
      s"live specs not found: ${(expected -- names).toVector.sorted}"
    )
    val ungated = live.collect { case (f, s) if gatesCalled(s).isEmpty => f }
    assert(ungated.isEmpty, s"tagged without a known opt-in gate: ${ungated.mkString("; ")}")
  }

  test("the declared opt-in variables are exactly the known ones (a new one fails here)") {
    val decls = sources.flatMap((f, s) => optInDecls(s).map((n, v) => (f, n, v)))
    info(decls.map((f, n, v) => s"${f.split('/').last}:$n=$v").mkString("; "))
    val values = decls.map(_._3).toSet
    assert(
      values == KnownOptIns,
      s"unknown: ${(values -- KnownOptIns).toVector.sorted}; " +
        s"missing: ${(KnownOptIns -- values).toVector.sorted}"
    )
  }

  test("every gate named by a live spec enforces a declared, known variable") {
    val declared = sources.flatMap((_, s) => optInDecls(s).map(_._2)).toSet
    Gates.foreach { (name, _, v) =>
      assert(KnownOptIns.contains(v), s"$name enforces an unknown variable $v")
      assert(declared.contains(v), s"$name enforces $v, which no source declares")
    }
    val live = sources.filter((_, s) => usesTag(s))
    val enforced = live.flatMap((_, s) => gatesCalled(s)).toSet
    assert(enforced.nonEmpty)
  }

  test("each declared opt-in variable is compared with exactly \"1\" in its own file") {
    val problems =
      for
        (f, s) <- sources
        (n, v) <- optInDecls(s)
        code = SourceScan.code(s, blankStrings = false)
        checked = code.split("\n", -1).exists(l =>
          ("""\b""" + n + """\b""").r.findFirstIn(l).isDefined && l.contains(".contains(\"1\")")
        )
        if !checked
      yield s"$f: $n ($v) is never tested with .contains(\"1\")"
    assert(problems.isEmpty, problems.mkString("; "))
  }
