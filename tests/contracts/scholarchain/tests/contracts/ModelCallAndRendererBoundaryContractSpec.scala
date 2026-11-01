package scholarchain.tests.contracts

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.tests.support.MrFixture

/** Phase 8 step 4, task 5: three architecture rules as source scans.
  * `AwsSdkConfinementContractSpec` (any AWS SDK package outside storage) is untouched and stays the
  * general rule; these checks add:
  *
  *   1. D-03: no MAIN source outside `modules/storage` references an AWS model client (Bedrock).
  *      The model-call port lives in core and the real adapter is a storage adapter.
  *   2. `modules/rag/src/main` references no storage in-memory fake (`InMemory*`) and no
  *      no-ledger-for-tests object, and does not depend on Spark: rag uses storage PORTS only.
  *   3. D-04 Q1 (one renderer): `modules/rag/src/main` renders no summary text. Spark's `Summaries`
  *      is the only renderer; rag holds the grammar (regex, every special character escaped) and
  *      the goldens. The guard looks for Spark's formatting calls and for the fixed sentence
  *      fragments of the five document types written as plain (unescaped) text, which is how a
  *      renderer would have to write them.
  *
  * Every needle is assembled at run time where it would otherwise appear in this file, and every
  * detector has a positive control: a planted source, and the real Spark renderer (which must be
  * found by the renderer detector, or the detector is blind).
  */
class ModelCallAndRendererBoundaryContractSpec extends AnyFunSuite:
  private val repo: Path = MrFixture.repoRoot

  private def sources(root: Path): Vector[Path] =
    if !Files.isDirectory(root) then Vector.empty
    else
      val s = Files.walk(root)
      try
        s.iterator.asScala
          .filter(Files.isRegularFile(_))
          .filter(p => p.toString.endsWith(".scala") || p.toString.endsWith(".java"))
          .filterNot(p => root.relativize(p).iterator.asScala.exists(_.toString == "target"))
          .toVector
          .sortBy(_.toString)
      finally s.close()

  private def read(p: Path): String = new String(Files.readAllBytes(p), UTF_8)
  private def rel(p: Path): String = repo.relativize(p).toString.replace('\\', '/')

  private def mainRoot(module: String): Path =
    repo.resolve("modules").resolve(module).resolve("src").resolve("main")

  private lazy val modules: Vector[String] =
    val s = Files.list(repo.resolve("modules"))
    try s.iterator.asScala.filter(Files.isDirectory(_)).map(_.getFileName.toString).toVector.sorted
    finally s.close()

  /** (line number, line) of every line of `src` that a pattern matches. */
  private def lineHits(src: String, patterns: Vector[scala.util.matching.Regex]): Vector[Int] =
    src.split("\n", -1).toVector.zipWithIndex.collect {
      case (line, i) if patterns.exists(_.findFirstIn(line).isDefined) => i + 1
    }

  // ------------------------------------------------------------------ 1. no model client outside storage

  private val Aws: String = Vector("software", "amazon").mkString(".")
  private val Bedrock: String = "bedrock"

  /** A line that names an AWS package together with "bedrock", or a Bedrock client / invoke type.
    */
  private val ModelClientPatterns: Vector[scala.util.matching.Regex] = Vector(
    ("(?i)" + java.util.regex.Pattern.quote(Aws) + ".*" + Bedrock).r,
    ("(?i)" + Bedrock + ".*" + java.util.regex.Pattern.quote(Aws)).r,
    ("\\b[A-Za-z]*" + Bedrock.capitalize + "[A-Za-z]*(Client|AsyncClient)\\b").r,
    "\\bInvokeModel(WithResponseStream)?(Request|Response)\\b".r
  )

  test("p8 model client detector: finds a planted Bedrock import and client, ignores near misses") {
    val planted = "import " + Aws + ".awssdk.services." + Bedrock + "runtime.BedrockRuntimeClient\n"
    assert(lineHits(planted, ModelClientPatterns) == Vector(1))
    assert(lineHits("val c = new Bedrock" + "RuntimeClient()\n", ModelClientPatterns) == Vector(1))
    assert(lineHits("val r: InvokeModel" + "Request = x\n", ModelClientPatterns) == Vector(1))
    // near misses: the core port, an embedder, a comment about the adapter step
    assert(lineHits("trait TextEmbedder\n", ModelClientPatterns).isEmpty)
    assert(lineHits(
      "// the real adapter is built in the adapter step\n",
      ModelClientPatterns
    ).isEmpty)
    assert(lineHits(
      "import scholarchain.core.modelcall.TextEmbedder\n",
      ModelClientPatterns
    ).isEmpty)
  }

  test("p8 no main source outside modules/storage references an AWS model client (D-03)") {
    val scanned = modules.filterNot(_ == "storage").map(m => m -> sources(mainRoot(m)))
    // non-vacuous: core (home of the model-call port) and rag are scanned and hold sources
    val byName = scanned.toMap
    assert(byName("core").exists(p => rel(p).endsWith("core/modelcall/ModelCall.scala")))
    assert(byName("rag").size >= 8, byName("rag").map(rel))
    assert(
      scanned.map(_._2.size).sum >= 60,
      "fewer main sources than the repository holds (86 at Phase 8 step 4)"
    )
    info(scanned.map((m, fs) => s"$m main files=${fs.size}").mkString("; "))
    val found = scanned.flatMap(_._2).flatMap { p =>
      lineHits(read(p), ModelClientPatterns).map(n => s"${rel(p)}:$n")
    }
    assert(found.isEmpty, found.mkString("; "))
  }

  test("p8 the model-call port is in core, not storage, and storage main uses it") {
    val port = mainRoot("core").resolve("scala/scholarchain/core/modelcall/ModelCall.scala")
    assert(Files.isRegularFile(port), rel(port))
    val src = read(port)
    assert(src.contains("trait TextEmbedder") && src.contains("trait LlmPort"))
    // storage no longer defines the port; it only uses core's
    val storageDefs = sources(mainRoot("storage")).filter { p =>
      val s = read(p)
      "(?m)^\\s*(final )?(trait|class|object) (TextEmbedder|DeterministicTextEmbedder)\\b".r
        .findFirstIn(s).isDefined || "(?m)^\\s*(final )?case class EmbeddingModelIdentity\\b".r
        .findFirstIn(s).isDefined
    }
    assert(storageDefs.isEmpty, storageDefs.map(rel))
  }

  // ------------------------------------------------------------------ 2. rag main uses ports only

  private val FakePatterns: Vector[scala.util.matching.Regex] = Vector(
    "\\bInMemory[A-Z][A-Za-z0-9]*".r,
    "\\bNo[A-Za-z]*Ledger[A-Za-z]*ForTests\\b".r,
    ("\\bNo" + "LedgerForTests\\b").r
  )

  test("p8 fake detector: finds InMemory and no-ledger objects, ignores a port name") {
    assert(lineHits("val s = new InMemory" + "ObjectStore(Set())\n", FakePatterns) == Vector(1))
    assert(lineHits(
      "val l = VectorLoadLedger.NoVector" + "LedgerForTests\n",
      FakePatterns
    ) == Vector(1))
    assert(lineHits("val l = DynamoLedger.No" + "LedgerForTests\n", FakePatterns) == Vector(1))
    assert(lineHits(
      "val q: VectorQueryPort = port\nval t: EmbeddingTextSource = s\n",
      FakePatterns
    ).isEmpty)
  }

  test(
    "p8 modules/rag/src/main references no storage InMemory fake, no NoLedgerForTests, no Spark"
  ) {
    val files = sources(mainRoot("rag"))
    assert(files.size >= 8, files.map(rel))
    // it does use storage PORTS (so the scan reads the files that matter)
    val all = files.map(read).mkString("\n")
    assert(all.contains("scholarchain.storage.vectors"), "rag main should import storage ports")
    assert(all.contains("VectorQueryPort") && all.contains("EmbeddingTextSource"))
    val fakes = files.flatMap(p => lineHits(read(p), FakePatterns).map(n => s"${rel(p)}:$n"))
    assert(fakes.isEmpty, fakes.mkString("; "))
    val spark = files.flatMap(p =>
      lineHits(
        read(p).linesIterator
          .map(l => if l.trim.startsWith("*") || l.trim.startsWith("//") then "" else l)
          .mkString("\n"),
        Vector("\\bscholarchain\\.spark\\b".r, "\\borg\\.apache\\.spark\\b".r)
      ).map(n => s"${rel(p)}:$n")
    )
    assert(spark.isEmpty, spark.mkString("; "))
  }

  // ------------------------------------------------------------------ 3. one renderer

  /** Spark's formatting calls, and Java/Scala formatting used to build text. */
  private val FormatPatterns: Vector[scala.util.matching.Regex] = Vector(
    "\\bformat_string\\b".r,
    "\\bconcat_ws\\b".r,
    "\\bString\\.format\\(".r,
    "\\.formatted\\(".r,
    "\\bnew java\\.util\\.Formatter\\b|\\bnew Formatter\\b".r,
    // an f-interpolator, except one that is only an optional backslash-u prefix and one zero-padded
    // hex number (character escaping, e.g. f"\\u${c.toInt}%04x"; no other text) and a
    // backslash-f escape inside a string ("\\f")
    "(?<![\\\\\\w])f\"(?!(?:\\\\\\\\u)?\\$(?:\\{[^}\"]*\\}|\\w+)%0\\d+x\")".r
  )

  /** Fixed sentence fragments of the five document types, as plain text. A grammar escapes the dot
    * and the parentheses (`\\.`, `\\(P\\)`), so none of these appears contiguously in it.
    */
  private val Fragments: Vector[String] = Vector(
    "Researcher profile. ",
    "(P): ",
    "(C): ",
    "(T): ",
    "(A): ",
    "(M): ",
    "(W): ",
    "not defined (no coauthor edges",
    "canonical works. ",
    "are not counted). ",
    "Hops: none (same researcher)",
    "deterministic tie-breaking)."
  )

  private val FragmentPatterns: Vector[scala.util.matching.Regex] =
    Fragments.map(f => java.util.regex.Pattern.quote(f).r)

  private val RenderPatterns: Vector[scala.util.matching.Regex] = FormatPatterns ++ FragmentPatterns

  test("p8 renderer detector: finds Spark's real Summaries.scala (positive control)") {
    val spark = mainRoot("spark").resolve("scala/scholarchain/spark/pipeline/Summaries.scala")
    assert(Files.isRegularFile(spark), rel(spark))
    val src = read(spark)
    val formatHits = lineHits(src, FormatPatterns)
    val fragmentHits = lineHits(src, FragmentPatterns)
    assert(formatHits.size >= 10, s"format hits in Spark's renderer: $formatHits")
    // every fragment appears in the only renderer, or the list is stale and the guard is blind
    val missing = Fragments.filterNot(f => src.contains(f))
    // Spark builds some sentences from pieces; at least most fragments must be visible there
    assert(
      fragmentHits.size >= 5,
      s"fragment hits in Spark's renderer: $fragmentHits; missing $missing"
    )
  }

  test("p8 renderer detector: finds a planted rag renderer, ignores the grammar style") {
    val plantedFormat = "def render(p: Int) = \"Pub: %d\".format" + "ted(p)\n"
    assert(lineHits(plantedFormat, RenderPatterns) == Vector(1))
    val plantedSpark = "val t = concat" + "_ws(\" \", col(\"x\"))\n"
    assert(lineHits(plantedSpark, RenderPatterns) == Vector(1))
    val plantedSentence = "def r(p: Int) = s\"Publications (P" + "): $p. \"\n"
    assert(lineHits(plantedSentence, RenderPatterns) == Vector(1))
    val plantedFInterp = "val s = f\"" + "%.3f$x\"\n"
    assert(lineHits(plantedFInterp, RenderPatterns) == Vector(1))
    // character escaping is not a renderer: a hex-only f-interpolator and a backslash-f escape
    val hexEscape = "val e = f\"" + "\\\\u${c.toInt}%04x\"\n"
    assert(lineHits(hexEscape, RenderPatterns).isEmpty, hexEscape)
    val formFeed = "else if cp == 0x0c then sb ++= \"\\\\f\"\n"
    assert(lineHits(formFeed, RenderPatterns).isEmpty, formFeed)
    // but an f-interpolator that mixes text with a number format still is one
    val textAndHex = "val s = f\"" + "Publications: ${p}%04d and %04x\"\n"
    assert(lineHits(textAndHex, RenderPatterns) == Vector(1))
    // text around a hex-only format is summary text: it is still found
    val textBeforeHex = "val s = f\"" + "Publications: ${p}%04x\"\n"
    assert(lineHits(textBeforeHex, RenderPatterns) == Vector(1), textBeforeHex)
    val textAfterHex = "val s = f\"" + "${p}%04x papers\"\n"
    assert(lineHits(textAfterHex, RenderPatterns) == Vector(1), textAfterHex)
    val shortName = "val s = f\"" + "Count $p%04x\"\n"
    assert(lineHits(shortName, RenderPatterns) == Vector(1), shortName)
    // a decimal or a float format is never escaping
    val decimal = "val s = f\"" + "${p}%04d\"\n"
    assert(lineHits(decimal, RenderPatterns) == Vector(1), decimal)
    val floatFormat = "val s = f\"" + "$x%.3f\"\n"
    assert(lineHits(floatFormat, RenderPatterns) == Vector(1), floatFormat)
    // the two real escaping lines of rag main are still not reported
    val realEscapes = "cut.flatMap(c => if ok then c.toString else f\"" +
      "\\\\u${c.toInt}%04x\")\n" + "sb ++= f\"" + "${c.toInt}%04x\"\n"
    assert(lineHits(realEscapes, RenderPatterns).isEmpty, realEscapes)
    // the grammar style (escaped) is not a renderer
    val grammar =
      "\"^Researcher profile\\\\. Name: \" + \"Publications \\\\(P\\\\): (\\\\d+)\\\\. \"\n"
    assert(lineHits(grammar, RenderPatterns).isEmpty, grammar)
  }

  test("p8 modules/rag/src/main renders no summary text (one-renderer rule, D-04 Q1)") {
    val files = sources(mainRoot("rag"))
    assert(files.exists(p => rel(p).endsWith("rag/templates/SummaryTemplate.scala")))
    assert(files.exists(p => rel(p).endsWith("rag/templates/SummaryGoldens.scala")))
    val found = files.flatMap(p => lineHits(read(p), RenderPatterns).map(n => s"${rel(p)}:$n"))
    assert(found.isEmpty, "possible summary rendering in rag main: " + found.mkString("; "))
  }

  test("p8 the golden texts and the grammar stay in rag resources, not Scala string literals") {
    // The goldens are resource files; no rag main source embeds a golden text.
    val dir =
      mainRoot("rag").resolve("resources/scholarchain/rag/templates/spark-summary-format-v1/texts")
    val texts = Files.list(dir).iterator.asScala.toVector.filter(_.toString.endsWith(".txt"))
    assert(texts.size == 24, texts.map(rel))
    val code = sources(mainRoot("rag")).map(read).mkString("\n")
    texts.foreach { t =>
      val golden = read(t)
      assert(!code.contains(golden), s"${rel(t)} is embedded in rag main source")
    }
  }
