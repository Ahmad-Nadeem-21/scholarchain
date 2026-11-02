package scholarchain.tests.contracts

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.tests.support.MrFixture

/** Phase 10 decisions D-01 and D-02 and the human's constraint "an architecture test that services
  * never reference the in-memory fakes": no main source in the `modules/services` tree may name an
  * in-process fake or test double, of any module. The runtime composition uses real ports only.
  *
  * The forbidden set is the union of
  *   - an explicit list (storage, core, rag and test-only doubles, and the test-tree provider of
  *     this repository), and
  *   - every class, object, trait or enum DECLARED in a main or test tree of any other module or of
  *     `tests/` whose name starts with `InMemory`, `Fake`, `Stub`, `Scripted` or `Deterministic`
  *     followed by an upper-case letter (so a fake added later is caught without editing this
  *     file),
  *
  * minus [[Allowed]], a short list of production names that match the pattern.
  *
  * Separately, any identifier in a services main source that itself matches the pattern is a
  * violation unless allowed, even when no module declares it (a fake declared inside services).
  * Matching is by whole identifier on every line, comments included: drift in the same direction is
  * reported, not interpreted. The scan passes on an empty services root. Needles are assembled at
  * run time so that this file's own text is not a reference.
  */
class ServicesFakeReferenceContractSpec extends AnyFunSuite:
  private val repo: Path = MrFixture.repoRoot
  private val modulesRoot: Path = repo.resolve("modules")

  private val Explicit: Vector[String] =
    Vector(
      // storage
      "InMemory" + "GraphTarget",
      "InMemory" + "GraphQueryExecutor",
      "InMemory" + "DynamoStore",
      "InMemory" + "ObjectStore",
      "InMemory" + "VectorStore",
      "InMemory" + "VectorQueryExecutor",
      "InMemory" + "VectorIndexAdmin",
      "InMemory" + "EmbeddingWorkQueue",
      "InMemory" + "GraphRowSource",
      "NoLedger" + "ForTests",
      // core
      "Deterministic" + "TextEmbedder",
      "Deterministic" + "Llm",
      // rag, and test-only
      "Hashing" + "TextEmbedder",
      "Fixed" + "GraphPortProvider",
      "AlwaysSame" + "GraphPortProvider"
    )

  /** Production names that match the pattern, each with the reason it is not a fake. */
  private val Allowed: Map[String, String] = Map(
    ("Deterministic" + "Retrieval") ->
      "rag production stage: deterministic graph retrieval over the real read port",
    ("Deterministic" + "Policy") ->
      "entity-resolution production match policy (rule-based scoring, not a test double)"
  )

  private val Prefixed = """(?:InMemory|Fake|Stub|Scripted|Deterministic)[A-Z][A-Za-z0-9_]*""".r
  private val Declared =
    """\b(?:class|object|trait|enum)\s+((?:InMemory|Fake|Stub|Scripted|Deterministic)[A-Z][A-Za-z0-9_]*)""".r
  private val Ident = """[A-Za-z_][A-Za-z0-9_]*""".r

  private def rel(p: Path): String = repo.relativize(p).toString.replace('\\', '/')
  private def read(p: Path): String = new String(Files.readAllBytes(p), UTF_8)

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

  /** Names declared in `src` that match the pattern. */
  def declaredFakes(src: String): Set[String] =
    Declared.findAllMatchIn(src).map(_.group(1)).toSet

  /** (1-based line, identifier) of each violation of `src` against `forb`, skipping `allowed`. */
  def references(src: String, forb: Set[String], allowed: Set[String]): Vector[(Int, String)] =
    src.split("\n", -1).toVector.zipWithIndex.flatMap { (line, i) =>
      Ident.findAllIn(line).toVector
        .filterNot(allowed.contains)
        .filter(id => forb.contains(id) || Prefixed.pattern.matcher(id).matches())
        .map(id => (i + 1, id))
    }

  /** Names declared outside services (main and test of every module, and `tests/`). */
  def derivedFakes(mods: Path, testsRoot: Path): Set[String] =
    val mdirs =
      if !Files.isDirectory(mods) then Vector.empty[Path]
      else
        val s = Files.list(mods)
        try
          s.iterator.asScala.filter(Files.isDirectory(_))
            .filterNot(_.getFileName.toString == "services").toVector
        finally s.close()
    val all = mdirs.flatMap(d => sources(d.resolve("src"))) ++ sources(testsRoot)
    all.flatMap(p => declaredFakes(read(p))).toSet

  private def forbidden(derivedNames: Set[String]): Set[String] =
    (Explicit.toSet ++ derivedNames) -- Allowed.keySet

  /** `path:line name` for each violation in the services main root under `mods`. */
  def servicesViolations(mods: Path, forb: Set[String]): Vector[String] =
    val root = mods.resolve("services").resolve("src").resolve("main")
    sources(root).flatMap { p =>
      references(read(p), forb, Allowed.keySet).map((l, id) => s"${mods.relativize(p)}:$l $id")
    }

  private lazy val derived: Set[String] = derivedFakes(modulesRoot, repo.resolve("tests"))

  private def write(dir: Path, name: String, text: String): Unit =
    Files.createDirectories(dir)
    Files.write(dir.resolve(name), text.getBytes(UTF_8))

  // ------------------------------------------------------------------ detector

  test("the detector finds every explicit fake as a whole identifier, comments included") {
    val forb = forbidden(Set.empty)
    Explicit.foreach { f =>
      assert(
        references(s"import x.$f\nval t = new $f()\n// $f\n", forb, Allowed.keySet) ==
          Vector((1, f), (2, f), (3, f)),
        f
      )
    }
    assert(Explicit.size == Explicit.distinct.size)
    assert(Explicit.size == 15)
  }

  test("the detector catches an unlisted name by its prefix, and ignores near misses") {
    val forb = forbidden(Set.empty)
    val unlisted = Vector("InMemory", "Fake", "Stub", "Scripted", "Deterministic").map(_ + "Widget")
    unlisted.foreach { n =>
      assert(references(s"val x = new $n()\n", forb, Allowed.keySet) == Vector((1, n)), n)
    }
    val near = Vector(
      "val a = My" + "InMemoryObjectStore\n", // longer first segment: a different identifier
      "val b = Deterministically(1)\n", // prefix not followed by an upper-case letter
      "val c = fakeClock\n",
      "val d = stubbed\n",
      "val e = inMemoryStore\n",
      "// Deterministic metrics come from the graph\n",
      "val f = InMemory\n", // bare prefix, not a name
      "val g = Fake\n"
    )
    near.foreach(l => assert(references(l, forb, Allowed.keySet).isEmpty, l))
  }

  test("every allowlisted production name is skipped, and each one is declared in a main source") {
    val forb = forbidden(Set.empty)
    Allowed.foreach { (name, reason) =>
      assert(reason.nonEmpty)
      assert(references(s"new $name()\n", forb, Allowed.keySet).isEmpty, name)
      // without the allowlist the prefix rule would flag it, so the entry is needed
      assert(references(s"new $name()\n", forb, Set.empty) == Vector((1, name)), name)
    }
    val mainText = sources(modulesRoot).filter(p => rel(p).contains("/src/main/")).map(read)
    Allowed.keys.foreach { n =>
      assert(
        mainText.exists(t => declaredFakes(t).contains(n)),
        s"allowlist entry $n is declared by no main source: remove the stale entry"
      )
    }
  }

  test("services scan: a missing or empty root passes, planted references fail") {
    val forb = forbidden(Set.empty)
    val t = MrFixture.tempDir("services-fake-scan")
    assert(servicesViolations(t, forb).isEmpty, "missing services root")
    val dir = t.resolve("services").resolve("src").resolve("main").resolve("scala")
    Files.createDirectories(dir)
    assert(servicesViolations(t, forb).isEmpty, "empty services root")
    write(dir, "Clean.scala", "object Clean { val r = new " + "Deterministic" + "Retrieval() }\n")
    assert(servicesViolations(t, forb).isEmpty)
    write(dir, "A.scala", s"object A { val s = new ${Explicit.head}() }\n")
    write(dir, "B.scala", "object B\n  val p = " + "AlwaysSame" + "GraphPortProvider(null)\n")
    write(dir, "C.scala", "final class " + "Fake" + "Clock\n")
    write(dir, "D.scala", "import scholarchain.storage.s3." + "InMemory" + "ObjectStore\n")
    val found = servicesViolations(t, forb)
    assert(found.size == 4, found)
    assert(found.exists(f => f.endsWith("A.scala:1 " + Explicit.head)), found)
    assert(found.exists(f => f.endsWith("B.scala:2 AlwaysSameGraphPortProvider")), found)
    assert(found.exists(f => f.endsWith("C.scala:1 FakeClock")), found)
    assert(found.exists(f => f.endsWith("D.scala:1 InMemoryObjectStore")), found)
    // a main source of another module is not part of the services scan
    val other = t.resolve("rag").resolve("src").resolve("main").resolve("scala")
    write(other, "R.scala", "object R { " + "Hashing" + "TextEmbedder }\n")
    assert(servicesViolations(t, forb).size == 4)
    // a services TEST tree may use doubles
    val tst = t.resolve("services").resolve("src").resolve("test").resolve("scala")
    write(tst, "T.scala", "object T { " + "Fake" + "Thing }\n")
    assert(servicesViolations(t, forb).size == 4)
  }

  test("derivation: a fake declared in another module or in tests/ is forbidden automatically") {
    val t = MrFixture.tempDir("services-fake-derive")
    val mods = t.resolve("modules")
    val rag = mods.resolve("rag").resolve("src").resolve("main").resolve("scala")
    write(
      rag,
      "N.scala",
      "final class " + "Scripted" + "WidgetQueue\nobject " + "Stub" + "Gizmo\ntrait " + "Fake" + "Sink\n"
    )
    val svc = mods.resolve("services").resolve("src").resolve("main").resolve("scala")
    write(svc, "S.scala", "object S { val q = new " + "Scripted" + "WidgetQueue() }\n")
    write(svc, "Own.scala", "object " + "Stub" + "InsideServices\n")
    write(t.resolve("tests").resolve("x"), "U.scala", "object " + "InMemory" + "LedgerDouble\n")
    val d = derivedFakes(mods, t.resolve("tests"))
    assert(
      d == Set("ScriptedWidgetQueue", "StubGizmo", "FakeSink", "InMemoryLedgerDouble"),
      d
    )
    // the fake declared inside services is not derived, but the prefix rule still catches it
    val found = servicesViolations(mods, forbidden(d))
    assert(found.size == 2, found)
    assert(found.exists(_.endsWith("S.scala:1 ScriptedWidgetQueue")), found)
    assert(found.exists(_.endsWith("Own.scala:1 StubInsideServices")), found)
  }

  // ------------------------------------------------------------------ positive controls

  test("positive control: the derivation finds the real fakes of this repository") {
    info(s"derived fake and double names: ${derived.toVector.sorted.mkString(", ")}")
    val declaredByPattern = Explicit.filter(n => Prefixed.pattern.matcher(n).matches())
    val missing = declaredByPattern.filterNot(derived.contains)
    assert(missing.isEmpty, s"declared by no source, rename drift: ${missing.mkString(", ")}")
    assert(
      derived.contains("InMemory" + "AdjudicationCache"),
      "entity-resolution's cache is a fake"
    )
    assert(
      derived.contains("Deterministic" + "Retrieval"),
      "the pattern sees the allowlisted names"
    )
    assert(derived.size >= 15, derived.size)
  }

  test("positive control: the explicit test-only names are declared where they are said to be") {
    val text = (sources(modulesRoot) ++ sources(repo.resolve("tests"))).map(read)
    Vector(
      "Hashing" + "TextEmbedder",
      "Fixed" + "GraphPortProvider",
      "AlwaysSame" + "GraphPortProvider"
    )
      .foreach { n =>
        assert(
          text.exists(t => s"""\\b(?:class|object)\\s+$n\\b""".r.findFirstIn(t).isDefined),
          s"$n is declared nowhere: the explicit list is stale"
        )
      }
    val ledger = "NoLedger" + "ForTests"
    assert(text.exists(_.contains(ledger)), s"$ledger appears nowhere: the explicit list is stale")
  }

  // ------------------------------------------------------------------ the rule

  test("no main source under modules/services names an in-process fake or test double") {
    val svcMain = modulesRoot.resolve("services").resolve("src").resolve("main")
    assert(Files.isDirectory(svcMain), "modules/services/src/main is missing")
    info(s"modules/services/src/main files scanned: ${sources(svcMain).size}")
    val forb = forbidden(derived)
    assert(forb.size >= Explicit.size, forb.size)
    val found = servicesViolations(modulesRoot, forb)
    assert(found.isEmpty, found.mkString("; "))
  }
