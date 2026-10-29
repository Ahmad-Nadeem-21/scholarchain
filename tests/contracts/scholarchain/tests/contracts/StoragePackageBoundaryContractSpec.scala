package scholarchain.tests.contracts

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.tests.support.MrFixture

/** Phase 7 review S3 m6 (decisions D-32 item 3, D-33): `private[storage]` is a package boundary,
  * not a module boundary. A rag or services file that declared `package scholarchain.storage.x`
  * would see the package-private writer credentials and raw graph queries. Two rules follow:
  *
  *   - (a) no module other than storage, and nothing under `tests/`, declares a package at or below
  *     `scholarchain.storage`. The scan covers main AND test sources of every other module and
  *     every directory of `tests/` (build output excluded); storage's own tree is excluded.
  *   - (b) no main source tree of any module other than storage (every module of the expected list)
  *     names the in-memory fakes `InMemoryGraphTarget`, `InMemoryGraphQueryExecutor` or
  *     `InMemoryDynamoStore`, or the test-only ledger `NoLedgerForTests` (D-35 m2), as a whole word
  *     (any occurrence counts, including a comment: drift in the same direction is reported, not
  *     interpreted).
  *
  * A package clause is recognised at the start of a line. Chained clauses (`package scholarchain`
  * then `package storage`) and nested ones are accumulated, so the split form is caught too.
  *
  * Non-vacuity, as in AwsSdkConfinementContractSpec: every expected module must have a `src`
  * directory (a missing one FAILS; an existing one with no source is allowed and reported), the
  * services main root must exist, the detectors are checked on planted text, and the positive
  * control shows the package detector does find storage's own declarations. Needles are assembled
  * at run time so that this file never declares or names them in a way the scan could trip on.
  */
class StoragePackageBoundaryContractSpec extends AnyFunSuite:
  private val repo: Path = MrFixture.repoRoot

  private val StoragePackage: String = Vector("scholarchain", "storage").mkString(".")
  private val Fakes: Vector[String] =
    Vector(
      "InMemory" + "GraphTarget",
      "InMemory" + "GraphQueryExecutor",
      "InMemory" + "DynamoStore",
      "NoLedger" + "ForTests"
    )

  private val TableModules =
    Vector("core", "hadoop", "entity-resolution", "spark", "storage", "rag", "services")
  private val BuildModule = """project\s+in\s+file\(\s*"modules/([^"/]+)"\s*\)""".r
  private val TestTrees = Vector("contracts", "integration", "adversarial")
  private val PackageClause = """^\s*package\s+(?!object\b)([A-Za-z_`][A-Za-z0-9_`.]*)""".r

  private lazy val buildModules: Vector[String] =
    val src = new String(Files.readAllBytes(repo.resolve("build.sbt")), UTF_8)
    BuildModule.findAllMatchIn(src).map(_.group(1)).toVector.distinct.sorted

  private lazy val fsModules: Vector[String] =
    val s = Files.list(repo.resolve("modules"))
    try s.iterator.asScala.filter(Files.isDirectory(_)).map(_.getFileName.toString).toVector.sorted
    finally s.close()

  /** Build layout, filesystem and the CLAUDE.md table, minus storage. */
  private lazy val ExpectedModules: Vector[String] =
    (buildModules ++ fsModules ++ TableModules).distinct.filterNot(_ == "storage").sorted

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

  private def rel(p: Path): String = repo.relativize(p).toString.replace('\\', '/')
  private def read(p: Path): String = new String(Files.readAllBytes(p), UTF_8)

  /** `None` when `<m>/src` is not a directory (a missing root, which fails), else the source count.
    */
  def srcStatus(modulesRoot: Path, ms: Vector[String]): Vector[(String, Option[Int])] =
    ms.map { m =>
      val src = modulesRoot.resolve(m).resolve("src")
      m -> (if Files.isDirectory(src) then Some(sources(src).size) else None)
    }

  /** The package of each clause in `src`, accumulated: after `package a` a later `package b` names
    * `a.b`. Returns (1-based line, effective package) for every clause.
    */
  def packages(src: String): Vector[(Int, String)] =
    var acc = ""
    src.split("\n", -1).toVector.zipWithIndex.flatMap { (line, i) =>
      PackageClause.findFirstMatchIn(line).map { m =>
        val name = m.group(1).replace("`", "")
        acc = if acc.isEmpty then name else s"$acc.$name"
        (i + 1, acc)
      }
    }

  def inStoragePackage(pkg: String): Boolean =
    pkg == StoragePackage || pkg.startsWith(StoragePackage + ".")

  /** Lines of `src` that declare a package at or below `scholarchain.storage`. */
  def storageDeclarations(src: String): Vector[Int] =
    // a clause is also tested on its own: `package scholarchain.storage` after unrelated clauses
    val own = src.split("\n", -1).toVector.zipWithIndex.collect {
      case (line, i)
          if PackageClause.findFirstMatchIn(line).exists(m => inStoragePackage(m.group(1))) =>
        i + 1
    }
    (packages(src).collect { case (l, p) if inStoragePackage(p) => l } ++ own).distinct.sorted

  /** Lines of `src` that name one of the in-memory fakes as a whole word. */
  def fakeReferences(src: String): Vector[(Int, String)] =
    src.split("\n", -1).toVector.zipWithIndex.flatMap { (line, i) =>
      Fakes.filter(f => s"""\\b$f\\b""".r.findFirstIn(line).isDefined).map(f => (i + 1, f))
    }

  /** The sources under `<modulesRoot>/<m>/src/main` for each module in `ms`. */
  def mainSources(modulesRoot: Path, ms: Vector[String]): Vector[Path] =
    ms.flatMap(m => sources(modulesRoot.resolve(m).resolve("src").resolve("main")))

  /** `path:line fake` for every fake reference in the main sources of `ms` (rule (b)). */
  def fakeViolations(modulesRoot: Path, ms: Vector[String]): Vector[String] =
    mainSources(modulesRoot, ms).flatMap { p =>
      fakeReferences(read(p)).map((l, f) => s"${modulesRoot.relativize(p)}:$l $f")
    }

  /** Every scan root outside storage: each module's `src` (main and test) and each `tests/` dir. */
  private lazy val roots: Vector[(String, Vector[Path])] =
    val moduleRoots = ExpectedModules
      .filter(m => Files.isDirectory(repo.resolve("modules").resolve(m).resolve("src")))
      .map(m => s"modules/$m/src" -> sources(repo.resolve("modules").resolve(m).resolve("src")))
    val testDirs =
      val s = Files.list(repo.resolve("tests"))
      try
        s.iterator.asScala
          .filter(Files.isDirectory(_))
          .filterNot(_.getFileName.toString == "target")
          .toVector
          .sortBy(_.toString)
      finally s.close()
    moduleRoots ++ testDirs.map(d => rel(d) -> sources(d))

  // ------------------------------------------------------------------ detectors

  test("the package detector finds storage declarations, split clauses and ignores near misses") {
    val dotted = s"package $StoragePackage.probe\n\nobject X\n"
    assert(storageDeclarations(dotted) == Vector(1))
    val exact = s"package $StoragePackage\nobject X\n"
    assert(storageDeclarations(exact) == Vector(1))
    val split = "package scholarchain\npackage storage\nobject X\n"
    assert(storageDeclarations(split) == Vector(2))
    val splitDeep = "package scholarchain\npackage storage.read\nobject X\n"
    assert(storageDeclarations(splitDeep) == Vector(2))
    val indented = s"  package $StoragePackage.nested {\n  }\n"
    assert(storageDeclarations(indented) == Vector(1))
    // near misses: other packages, a longer first segment, package objects, imports, prose
    assert(storageDeclarations("package scholarchain.storagex\nobject X\n").isEmpty)
    assert(storageDeclarations("package scholarchain.rag\nobject X\n").isEmpty)
    assert(storageDeclarations("package scholarchain.tests.storage\nobject X\n").isEmpty)
    assert(storageDeclarations(s"import $StoragePackage.neptune.GraphScope\n").isEmpty)
    assert(storageDeclarations(
      s"package scholarchain.rag\nimport $StoragePackage.StorageError\n"
    ).isEmpty)
    assert(storageDeclarations(s"// package $StoragePackage.probe\n").isEmpty)
    assert(storageDeclarations(s"package object $StoragePackage\n").isEmpty)
  }

  test("the fake detector finds each in-memory fake as a whole word and ignores near misses") {
    Fakes.foreach { f =>
      assert(fakeReferences(s"import x.$f\nval t = new $f()\n") == Vector((1, f), (2, f)), f)
    }
    assert(
      fakeReferences("val x = InMemoryObjectStore\nclass MyInMemory" + "GraphTargetX\n").isEmpty
    )
    assert(fakeReferences("// " + Fakes.head + " in a comment\n") == Vector((1, Fakes.head)))
  }

  test(
    "rule (b) detector: a planted main file in any module naming a fake or NoLedgerForTests fails"
  ) {
    val t = MrFixture.tempDir("storage-fake-scan")
    def plant(m: String, tree: String, text: String): Unit =
      val dir = t.resolve(m).resolve("src").resolve(tree).resolve("scala")
      Files.createDirectories(dir)
      Files.write(dir.resolve("P.scala"), text.getBytes(UTF_8))
    val ledger = "NoLedger" + "ForTests"
    // clean modules, and a test tree that is allowed to name the fakes
    plant("rag", "main", "object P\n")
    plant("spark", "test", s"object P { val l = $ledger }\n")
    assert(fakeViolations(t, Vector("rag", "spark", "services")).isEmpty)
    // the planted references, in a module that is not services
    plant("hadoop", "main", s"object P:\n  val l = GraphLoadLedger.$ledger\n")
    plant("services", "main", s"object P { val t = new ${Fakes.head}() }\n")
    val found = fakeViolations(t, Vector("rag", "spark", "hadoop", "services"))
    assert(found.size == 2, found)
    assert(found.exists(f => f.endsWith(s":2 $ledger") && f.startsWith("hadoop")), found)
    assert(found.exists(f => f.endsWith(s":1 ${Fakes.head}") && f.startsWith("services")), found)
    // a module outside the list is not scanned; whole-word only
    plant("storage", "main", s"object P { val l = $ledger }\n")
    plant("core", "main", s"object P { val l = ${ledger}X + My$ledger }\n")
    assert(fakeViolations(t, Vector("core", "rag")).isEmpty)
    assert(fakeViolations(t, Vector("storage")).size == 1)
  }

  test("the missing-src detector fails a module without src and allows an empty src") {
    val t = MrFixture.tempDir("storage-package-boundary")
    val scala = t.resolve("has-src").resolve("src").resolve("main").resolve("scala")
    Files.createDirectories(scala)
    Files.write(scala.resolve("A.scala"), "object A\n".getBytes(UTF_8))
    Files.createDirectories(t.resolve("empty-src").resolve("src").resolve("main"))
    Files.createDirectories(t.resolve("no-src").resolve("main"))
    val st = srcStatus(t, Vector("has-src", "empty-src", "no-src", "absent"))
    assert(
      st == Vector(
        "has-src" -> Some(1),
        "empty-src" -> Some(0),
        "no-src" -> None,
        "absent" -> None
      ),
      st
    )
  }

  // ------------------------------------------------------------------ non-vacuity

  test("every expected module has a src directory and services has a main source root") {
    assert(TableModules.forall(buildModules.contains), s"build.sbt modules: $buildModules")
    assert(ExpectedModules.size >= 6 && !ExpectedModules.contains("storage"), ExpectedModules)
    assert(ExpectedModules.contains("services") && ExpectedModules.contains("rag"))
    val st = srcStatus(repo.resolve("modules"), ExpectedModules)
    info(st.map((m, n) => s"modules/$m/src " + n.fold("MISSING")(c => s"files=$c")).mkString("; "))
    val missing = st.collect { case (m, None) => s"modules/$m/src" }
    assert(missing.isEmpty, s"module source roots missing: ${missing.mkString(", ")}")
    assert(
      Files.isDirectory(repo.resolve("modules").resolve("services").resolve("src").resolve("main")),
      "modules/services/src/main is missing: rule (b) would scan nothing"
    )
  }

  test("the scan is not vacuous: it sees every module root outside storage and the tests trees") {
    val names = roots.map(_._1).toSet
    ExpectedModules.foreach(m => assert(names.contains(s"modules/$m/src"), s"$m not scanned"))
    TestTrees.foreach(t => assert(names.contains(s"tests/$t"), s"tests/$t not scanned"))
    assert(!names.exists(_.startsWith("modules/storage")))
    info(roots.map((r, fs) => s"$r files=${fs.size}").mkString("; "))
    assert(roots.map(_._2.size).sum >= 100, "fewer sources than the repository holds")
    assert(roots.filter(_._1.startsWith("tests/")).map(_._2.size).sum >= 20)
    assert(
      roots.flatMap(_._2).exists(p =>
        rel(
          p
        ) == "tests/contracts/scholarchain/tests/contracts/StoragePackageBoundaryContractSpec.scala"
      ),
      "this spec's own file is in the scan"
    )
    val empty = roots.filter(_._2.isEmpty).map(_._1)
    info(s"scan roots with no .scala/.java source: ${empty.mkString(", ")}")
  }

  test("positive control: the package detector finds storage's own declarations") {
    val storage = sources(repo.resolve("modules").resolve("storage").resolve("src"))
    val declaring = storage.filter(p => storageDeclarations(read(p)).nonEmpty)
    info(
      s"storage sources=${storage.size}, declaring a scholarchain.storage package=${declaring.size}"
    )
    assert(storage.size >= 20, s"storage sources: ${storage.size}")
    // storage's tests include a consumer in another package on purpose (WindowNotServedConsumerSpec)
    assert(
      declaring.size >= 20 && declaring.size >= storage.size - 5,
      (declaring.size, storage.size)
    )
    assert(
      declaring.exists(p => rel(p).startsWith("modules/storage/src/main/")),
      "no storage main source declares the storage package"
    )
  }

  test("positive control: the fake detector finds each fake and NoLedgerForTests in storage main") {
    val storageMain = sources(
      repo.resolve("modules").resolve("storage").resolve("src").resolve("main")
    )
    assert(storageMain.size >= 20, s"storage main sources: ${storageMain.size}")
    val named = storageMain.flatMap(p => fakeReferences(read(p)).map(_._2)).toSet
    assert(named == Fakes.toSet, s"storage main names ${named.toVector.sorted}, expected $Fakes")
    assert(Fakes.size == 4 && Fakes.contains("NoLedger" + "ForTests"))
  }

  // ------------------------------------------------------------------ the two rules

  test("(a) no module other than storage, and nothing under tests/, declares a storage package") {
    val found = roots.flatMap(_._2).flatMap { p =>
      storageDeclarations(read(p)).map(l => s"${rel(p)}:$l")
    }
    info(s"scholarchain.storage package declarations outside modules/storage: ${found.size}")
    assert(found.isEmpty, found.mkString("; "))
  }

  test("(b) no main source outside storage names an in-memory fake or the test-only ledger") {
    val main = mainSources(repo.resolve("modules"), ExpectedModules)
    info(
      "main files scanned per module: " + ExpectedModules
        .map(m => s"$m=${main.count(p => rel(p).startsWith(s"modules/$m/"))}").mkString(", ")
    )
    assert(
      main.size >= 50,
      s"fewer main sources than the repository holds (rule would be near-vacuous): ${main.size}"
    )
    assert(!main.exists(p => rel(p).startsWith("modules/storage/")))
    val found = fakeViolations(repo.resolve("modules"), ExpectedModules)
    assert(found.isEmpty, found.mkString("; "))
  }
