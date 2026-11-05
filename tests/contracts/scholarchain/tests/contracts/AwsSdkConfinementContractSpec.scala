package scholarchain.tests.contracts

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.tests.support.MrFixture

/** CLAUDE.md boundary rule 4 (raised in Phase 7 repair-18-build.md, test-engineer): store clients
  * live only in `storage`, behind ports. Now that the AWS SDK is on the storage classpath, no main
  * or test source outside the `modules/storage` tree may import or name an AWS SDK v2 package.
  *
  * The scan covers every `.scala` and `.java` file below `modules/<m>/src` for every module except
  * storage, and below every directory of `tests/` except build output (`target`). Any occurrence of
  * the package prefix counts (import, fully qualified name, or a comment naming it): a reference in
  * prose is drift in the same direction and is reported, not interpreted. The prefix is assembled
  * at run time, so this file never contains it.
  *
  * Non-vacuity: the scan must see every expected module root (including `modules/rag/src` and
  * `modules/services/src`) and report its file count; the detector is checked on a planted line.
  *
  * Expected modules (review-report-05 n4, decision D-15): the union of (a) every
  * `project in file("modules/<m>")` declared in `build.sbt`, (b) every directory directly below
  * `modules/`, and (c) the seven sbt module roots of the CLAUDE.md module table, minus storage. A
  * module whose `src` directory is missing FAILS the scan (it is not counted as scanned); a `src`
  * that exists but holds no `.scala`/`.java` source is allowed and reported.
  */
class AwsSdkConfinementContractSpec extends AnyFunSuite:
  private val Needle: String = Vector("software", "amazon", "awssdk").mkString(".")
  private val repo: Path = MrFixture.repoRoot

  /** The sbt module roots of the CLAUDE.md module table (a floor, not the whole list). */
  private val TableModules =
    Vector("core", "hadoop", "entity-resolution", "spark", "storage", "rag", "services")
  private val BuildModule = """project\s+in\s+file\(\s*"modules/([^"/]+)"\s*\)""".r

  /** Module directory names declared in `build.sbt` as `project in file("modules/<m>")`. */
  private lazy val buildModules: Vector[String] =
    val src = new String(Files.readAllBytes(repo.resolve("build.sbt")), UTF_8)
    BuildModule.findAllMatchIn(src).map(_.group(1)).toVector.distinct.sorted

  /** Directory names directly below `modules/`. */
  private lazy val fsModules: Vector[String] =
    val s = Files.list(repo.resolve("modules"))
    try s.iterator.asScala.filter(Files.isDirectory(_)).map(_.getFileName.toString).toVector.sorted
    finally s.close()

  /** Every module the scan must cover: build layout, filesystem, and the CLAUDE.md table, minus
    * storage.
    */
  private lazy val ExpectedModules: Vector[String] =
    (buildModules ++ fsModules ++ TableModules).distinct.filterNot(_ == "storage").sorted

  /** For each module name below `modulesRoot`: `None` when `<m>/src` is not a directory (a missing
    * root, which fails), else `Some(n)` with its `.scala`/`.java` source count (0 is allowed).
    */
  def srcStatus(modulesRoot: Path, names: Vector[String]): Vector[(String, Option[Int])] =
    names.map { m =>
      val src = modulesRoot.resolve(m).resolve("src")
      m -> (if Files.isDirectory(src) then Some(sources(src).size) else None)
    }
  private val TestTrees = Vector("contracts", "integration", "adversarial")

  /** 1-based line numbers of `src` that contain the AWS SDK package prefix. */
  def hits(src: String): Vector[Int] =
    src.split("\n", -1).toVector.zipWithIndex.collect {
      case (line, i) if line.contains(Needle) => i + 1
    }

  private def sources(root: Path): Vector[Path] =
    if !Files.isDirectory(root) then Vector.empty
    else
      val s = Files.walk(root)
      try
        s.iterator.asScala
          .filter(Files.isRegularFile(_))
          .filter(p => p.toString.endsWith(".scala") || p.toString.endsWith(".java"))
          // Build output below the scan root (relative to the root, so a root that itself sits
          // under a target directory, as the detector's temp tree does, is still walked).
          .filterNot(p => root.relativize(p).iterator.asScala.exists(_.toString == "target"))
          .toVector
          .sortBy(_.toString)
      finally s.close()

  private def rel(p: Path): String = repo.relativize(p).toString.replace('\\', '/')

  /** Every scan root outside storage with its sources. */
  private lazy val roots: Vector[(String, Vector[Path])] =
    val moduleDirs =
      val s = Files.list(repo.resolve("modules"))
      try s.iterator.asScala.filter(Files.isDirectory(_)).toVector.sortBy(_.toString)
      finally s.close()
    // Only an existing `src` counts as a scan root; a missing one is a failure (test below).
    val modules = moduleDirs
      .filterNot(_.getFileName.toString == "storage")
      .filter(d => Files.isDirectory(d.resolve("src")))
      .map(d => rel(d.resolve("src")) -> sources(d.resolve("src")))
    // Every directory directly below tests/ (not only the named trees), except build output.
    val testDirs =
      val s = Files.list(repo.resolve("tests"))
      try
        s.iterator.asScala
          .filter(Files.isDirectory(_))
          .filterNot(_.getFileName.toString == "target")
          .toVector
          .sortBy(_.toString)
      finally s.close()
    val tests = testDirs.map(d => rel(d) -> sources(d))
    modules ++ tests

  test("the detector finds a planted AWS SDK import and ignores near misses") {
    val planted = "package x\n\nimport " + Needle + ".services.s3.S3Client\nobject Y\n"
    assert(hits(planted) == Vector(3))
    val fq = "val c = " + Needle + ".regions.Region.EU_WEST_1"
    assert(hits(fq) == Vector(1))
    assert(hits("import software.amazon.aws.Other\n// software amazon awssdk\n").isEmpty)
    assert(!Needle.isEmpty && Needle.count(_ == '.') == 2)
  }

  test("the missing-src detector fails a module without src and allows an empty src") {
    val t = MrFixture.tempDir("aws-confinement-n4")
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

  test("every expected module has a src directory (missing fails; empty is reported)") {
    assert(TableModules.forall(buildModules.contains), s"build.sbt modules: $buildModules")
    assert(ExpectedModules.size >= 6 && !ExpectedModules.contains("storage"), ExpectedModules)
    val st = srcStatus(repo.resolve("modules"), ExpectedModules)
    info(st.map((m, n) => s"modules/$m/src " + n.fold("MISSING")(c => s"files=$c")).mkString("; "))
    val empty = st.collect { case (m, Some(0)) => m }
    info(s"expected modules whose src holds no .scala/.java source: ${empty.mkString(", ")}")
    val missing = st.collect { case (m, None) => s"modules/$m/src" }
    assert(missing.isEmpty, s"module source roots missing: ${missing.mkString(", ")}")
  }

  test("the scan is not vacuous: it sees every module root outside storage and the tests trees") {
    val names = roots.map(_._1).toSet
    ExpectedModules.foreach(m => assert(names.contains(s"modules/$m/src"), s"$m not scanned"))
    TestTrees.foreach(t => assert(names.contains(s"tests/$t"), s"tests/$t not scanned"))
    assert(!names.exists(_.startsWith("modules/storage")))
    info(roots.map((r, fs) => s"$r files=${fs.size}").mkString("; ") +
      s"; TOTAL files=${roots.map(_._2.size).sum}")
    assert(roots.map(_._2.size).sum >= 100, "fewer sources than the repository holds")
    assert(roots.filter(_._1.startsWith("tests/")).map(_._2.size).sum >= 20)
    // This spec's own file is in the scan, so the self-exclusion is by construction (the needle is
    // assembled at run time), not by skipping the file.
    assert(
      roots.flatMap(_._2).exists(p =>
        rel(p) == "tests/contracts/scholarchain/tests/contracts/AwsSdkConfinementContractSpec.scala"
      )
    )
    // Module roots that exist but hold no source yet (rag and services before Phase 8-10) are
    // reported, so an empty root is visible, not silently counted as clean.
    val empty = roots.filter(_._2.isEmpty).map(_._1)
    info(s"scan roots with no .scala/.java source: ${empty.mkString(", ")}")
  }

  test("no source outside modules/storage names the AWS SDK (CLAUDE.md boundary rule 4)") {
    val found = roots.flatMap(_._2).flatMap { p =>
      val src = new String(Files.readAllBytes(p), UTF_8)
      hits(src).map(l => s"${rel(p)}:$l")
    }
    info(s"AWS SDK references outside modules/storage: ${found.size}")
    assert(found.isEmpty, found.mkString("; "))
  }

  // ---- Phase 12 A0 (decision D-02 item 6): the SQS and Secrets Manager packages, explicitly.
  // The whole-prefix scan above already covers them; these tests name the two packages so the
  // intent survives a change to the scan, and they pin the build wiring to storage alone.

  private val NewPackages: Vector[String] =
    Vector("sqs", "secretsmanager").map(s => Needle + ".services." + s)

  test("the SQS and Secrets Manager package needles are detected when planted") {
    NewPackages.foreach { pkg =>
      val line = "import " + pkg + ".Client"
      assert(hits("package x\n\n" + line + "\n") == Vector(3), pkg)
      assert(hits("val c = " + pkg + ".model.Foo") == Vector(1), pkg)
    }
    // A sibling service package is not one of the two, but the whole-prefix scan still flags it.
    assert(hits("import " + Needle + ".services.sts.StsClient").nonEmpty)
  }

  test("no source outside modules/storage names the SQS or Secrets Manager SDK package") {
    val found =
      for
        (r, files) <- roots
        p <- files
        src = new String(Files.readAllBytes(p), UTF_8)
        pkg <- NewPackages
        if src.contains(pkg)
      yield s"${rel(p)} names $pkg"
    assert(found.isEmpty, found.mkString("; "))
    assert(roots.nonEmpty && roots.map(_._2.size).sum >= 100, "scan roots are vacuous")
  }

  test("build.sbt wires the sqs and secretsmanager artifacts into the storage project only") {
    val src = new String(Files.readAllBytes(repo.resolve("build.sbt")), UTF_8)
    // Split into project blocks at each `lazy val x = (project in file(...))` header.
    val Header = """(?m)^lazy val (\w+) = \(project in file\("([^"]*)"\)\)""".r
    val heads = Header.findAllMatchIn(src).toVector
    assert(heads.size >= 8, s"project blocks found: ${heads.map(_.group(1))}")
    val blocks = heads.zipWithIndex.map { (m, i) =>
      val end = if i + 1 < heads.size then heads(i + 1).start else src.length
      m.group(1) -> src.substring(m.start, end)
    }.toMap
    val artifacts = Vector("awsSqs", "awsSecretsManager")
    val storage = blocks.getOrElse("storage", fail("no storage project block in build.sbt"))
    artifacts.foreach(a =>
      assert(storage.matches("(?s).*\\b" + a + "\\b.*"), s"storage does not wire $a")
    )
    val leaks =
      for
        (name, text) <- blocks.toVector
        if name != "storage"
        a <- artifacts
        if text.matches("(?s).*\\b" + a + "\\b.*") || text.contains("\"sqs\"") ||
          text.contains("\"secretsmanager\"")
      yield s"project $name references $a"
    assert(leaks.isEmpty, leaks.mkString("; "))
  }
