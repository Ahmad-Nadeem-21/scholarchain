package scholarchain.er

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.er.ErFixtures.sampleDir
import scholarchain.er.cli.{LabelPathGuard, QueueCli, ResolveCli}

/** Guards against label leakage.
  *
  * Structural: gold labels may be read only by the evaluation package and the gold-evaluation
  * command. Matching logic, features, normalization, blocking, policy, adjudication, and the queue
  * generator never reference labels, by token or by a `labels` path segment (however it is built),
  * so no threshold, weight, or feature can be derived from them inside the code. The one exception,
  * LabelPathGuard, names the segment only to refuse such paths and never touches the file system.
  *
  * Behavioral: every ER tool refuses an input, policy, or output path inside a label directory.
  *
  * Procedural (not testable in code): the queue's calibration / hold-out split is fixed before
  * labeling, and gold results are reported on the hold-out partition only.
  */
class NoLabelLeakageSpec extends AnyFunSuite:
  private lazy val moduleRoot: Path =
    Iterator.iterate(Paths.get("").toAbsolutePath)(_.getParent).takeWhile(_ != null)
      .map(p =>
        if p.resolve("modules/entity-resolution/src/main").toFile.isDirectory then
          p.resolve("modules/entity-resolution")
        else p
      )
      .find(p => p.resolve("src/main/scala/scholarchain/er").toFile.isDirectory)
      .getOrElse(fail("entity-resolution module root not found"))

  private def files(sub: String): Vector[Path] =
    val s = Files.walk(moduleRoot.resolve(sub))
    try s.iterator.asScala.filter(Files.isRegularFile(_)).toVector
    finally s.close()

  private def unix(p: Path) = p.toString.replace('\\', '/')

  /** Number of entries directly in `dir`; the directory stream is closed (review-04 n3). */
  private def entryCount(dir: Path): Long =
    val s = Files.list(dir)
    try s.count()
    finally s.close()

  /** Deletes the tree under `root`, deepest paths first; a link is deleted, never followed. */
  private def deleteTree(root: Path): Unit =
    val s = Files.walk(root)
    val all =
      try s.iterator.asScala.toVector
      finally s.close()
    all.sortBy(-_.getNameCount).foreach(p => Files.deleteIfExists(p))

  /** Runs `body` with a fresh temporary directory and deletes that directory tree afterwards, also
    * when the body fails (review-04 n3). A cleanup failure never masks the body's failure
    * (review-05 n1-r04): if the body threw, that exception is rethrown with the cleanup exception
    * attached as suppressed; only when the body succeeded does a cleanup failure propagate.
    */
  private def withTempDir[T](prefix: String, cleanup: Path => Unit = deleteTree)(
      body: Path => T
  ): T =
    val root = Files.createTempDirectory(prefix)
    val result =
      try body(root)
      catch
        case bodyFailure: Throwable =>
          try cleanup(root)
          catch case cleanupFailure: Throwable => bodyFailure.addSuppressed(cleanupFailure)
          throw bodyFailure
    cleanup(root)
    result

  private val Allowed: Path => Boolean = p =>
    val u = unix(p)
    u.contains("/scholarchain/er/eval/") || u.endsWith("/scholarchain/er/cli/GoldEvalCli.scala")

  private val GuardFile = "/scholarchain/er/cli/LabelPathGuard.scala"

  private val Forbidden = Vector(
    "scholarchain.er.eval",
    "gold/labels",
    "GoldLabels",
    "GoldLabelValue",
    "import scholarchain.er.eval"
  )

  /** A `labels` path segment in any spelling a source could use to build a path. */
  private val SegmentPattern = """(?i)["/\\]labels["/\\]""".r

  test("no main source outside eval/ and GoldEvalCli references labels or the eval package") {
    val main = files("src/main/scala")
    assert(main.nonEmpty)
    val offenders =
      for
        f <- main if !Allowed(f)
        text = new String(Files.readAllBytes(f), UTF_8)
        token <- Forbidden if text.contains(token)
      yield s"$f: $token"
    assert(offenders.isEmpty, offenders.mkString("\n"))
  }

  test(
    "no main source outside eval/, GoldEvalCli, and LabelPathGuard names a labels path segment"
  ) {
    val offenders =
      files("src/main/scala").filterNot(f => Allowed(f) || unix(f).endsWith(GuardFile))
        .filter(f => SegmentPattern.findFirstIn(new String(Files.readAllBytes(f), UTF_8)).isDefined)
    assert(offenders.isEmpty, offenders.mkString("\n"))
    // Self-test of the pattern on the spellings the review named.
    Vector("Paths.get(\"gold\", \"labels\")", "\"gold/labels/x\"", "\"gold\\\\labels\\\\x\"")
      .foreach(s => assert(SegmentPattern.findFirstIn(s).isDefined, s))
  }

  test("LabelPathGuard inspects names and resolves links; it never opens, lists, or reads files") {
    val f = files("src/main/scala").find(f => unix(f).endsWith(GuardFile)).get
    val t = new String(Files.readAllBytes(f), UTF_8)
    Vector("Files", "FileInputStream", "readAll", "newBufferedReader", "Source.from")
      .foreach(tok => assert(!t.contains(tok), tok))
  }

  test("policy and prompt resources do not reference labels") {
    val res = files("src/main/resources")
    assert(res.nonEmpty)
    res.foreach { f =>
      val t = new String(Files.readAllBytes(f), UTF_8)
      assert(!t.contains("gold/labels") && !t.toLowerCase.contains("label"), f.toString)
    }
  }

  test("the ER tools refuse inputs, a policy file, or an output inside a labels directory") {
    assert(LabelPathGuard.isLabelPath(Paths.get("modules/entity-resolution/gold/labels/x.jsonl")))
    assert(LabelPathGuard.isLabelPath(Paths.get("gold", "LABELS")))
    assert(!LabelPathGuard.isLabelPath(Paths.get("gold/queue/er-review-queue-v2.jsonl")))
    withTempDir("er-leak")(refusesLabelPaths)
  }

  private def refusesLabelPaths(tmp: Path): Unit =
    val dir = tmp.resolve("labels")
    Files.createDirectories(dir)
    val policyCopy = dir.resolve("p.json")
    val in = getClass.getClassLoader.getResourceAsStream(
      "scholarchain/entity-resolution/policy/er-policy-v2.json"
    )
    try Files.write(policyCopy, in.readAllBytes())
    finally in.close()
    def args(works: String, extra: String*) = Array(
      "--works",
      works,
      "--profiles",
      sampleDir.resolve("profiles.jsonl").toString,
      "--candidates",
      sampleDir.resolve("match-candidates.jsonl").toString,
      "--snapshot",
      "synthetic-sample",
      "--code-version",
      "test",
      "--decided-at",
      "2026-10-03T00:00:00Z"
    ) ++ extra
    val works = sampleDir.resolve("works.jsonl").toString
    val out = Files.createDirectories(tmp.resolve("out")).toString
    val viaPolicy =
      ResolveCli.run(args(works, "--policy-file", policyCopy.toString, "--output", out))
    assert(viaPolicy._1 == 1 && viaPolicy._2.contains("gold-label directory"), viaPolicy._2)
    val viaInput = ResolveCli.run(
      args(dir.resolve("w.jsonl").toString, "--policy", "er-policy-v2", "--output", out)
    )
    assert(viaInput._1 == 1 && viaInput._2.contains("--works"), viaInput._2)
    val viaOutput = QueueCli.run(args(works, "--policy", "er-policy-v2", "--output", dir.toString))
    assert(viaOutput._1 == 1 && viaOutput._2.contains("--output"), viaOutput._2)
    assert(entryCount(dir) == 1, "nothing was written into the labels directory")

  test("review A7: the real path, not only the name, is checked (resolver substituted)") {
    val innocent = Paths.get("innocent", "x.jsonl").toAbsolutePath
    val real = Paths.get("gold", "labels", "x.jsonl").toAbsolutePath
    // What a link `innocent -> gold/labels` resolves to; the name alone has no labels segment.
    assert(!LabelPathGuard.isLabelPath(innocent, _ => None))
    assert(LabelPathGuard.isLabelPath(innocent, p => Option.when(p == innocent)(real)))
    assert(!LabelPathGuard.isLabelPath(
      innocent,
      _ => Some(Paths.get("gold", "queue").toAbsolutePath)
    ))
  }

  test("review-03 N4: realPath resolves the nearest existing ancestor and keeps the missing tail") {
    // Runs on every account: no symbolic link is needed. The temporary directory is the existing
    // anchor; nothing below it exists. The directory is deleted afterwards (review-04 n3).
    withTempDir("er-realpath")(realPathCases)
  }

  private def realPathCases(root: Path): Unit =
    val realRoot = root.toRealPath()
    // An existing directory resolves to its own real path.
    assert(LabelPathGuard.realPath(root).contains(realRoot))
    // A not-yet-existing tail of several segments is joined to the anchor's real path.
    val tail = root.resolve("a").resolve("b").resolve("c.jsonl")
    assert(
      LabelPathGuard.realPath(tail).contains(realRoot.resolve("a").resolve("b").resolve("c.jsonl"))
    )
    // `..` is normalized before the anchor is searched, so it cannot escape the resolution.
    val dotted = root.resolve("a").resolve("..").resolve("d.jsonl")
    assert(LabelPathGuard.realPath(dotted).contains(realRoot.resolve("d.jsonl")))
    // A labels segment in the missing tail is found through the real-path branch as well, and the
    // guard's default resolver is this function.
    val inTail = root.resolve("gold").resolve("labels").resolve("x.jsonl")
    assert(LabelPathGuard.realPath(inTail).exists(p =>
      p.iterator.asScala.exists(_.toString == "labels")
    ))
    assert(LabelPathGuard.isLabelPath(inTail, _ => None), "lexical branch")
    assert(!LabelPathGuard.isLabelPath(root.resolve("x"), _ => None))
    assert(
      LabelPathGuard.isLabelPath(
        root.resolve("x"),
        p =>
          LabelPathGuard.realPath(p).map(
            _.resolveSibling("labels")
          )
      ),
      "real-path branch decides when the lexical name is clean"
    )
    assert(!LabelPathGuard.isLabelPath(tail))
    // A relative path is resolved against the working directory, never left relative.
    assert(LabelPathGuard.realPath(Paths.get("not-existing-er-file.jsonl")).exists(_.isAbsolute))
    // Nothing was created by any of these checks.
    assert(entryCount(root) == 0)

  test("review A7: a symbolic link into a labels directory is refused (real path resolved)") {
    withTempDir("er-leak-link")(linkCases)
  }

  private def linkCases(root: Path): Unit =
    val target = Files.createDirectories(root.resolve("gold").resolve("labels"))
    Files.write(target.resolve("x.jsonl"), Array[Byte]())
    val link = root.resolve("innocent")
    val created = scala.util.Try(Files.createSymbolicLink(link, target)).isSuccess
    assume(created, "this file system or account cannot create symbolic links")
    // No labels segment in the name; only the real path reveals it.
    assert(!LabelPathGuard.isLabelPath(Paths.get("innocent", "x.jsonl")))
    assert(LabelPathGuard.isLabelPath(link.resolve("x.jsonl")))
    assert(LabelPathGuard.isLabelPath(link.resolve("not-yet-written.jsonl")))
    assert(!LabelPathGuard.isLabelPath(root.resolve("gold").resolve("queue.jsonl")))

  test("review-04 n3: the temporary-directory helper deletes its tree, also after a failure") {
    var seen: Option[Path] = None
    val r = scala.util.Try(withTempDir("er-cleanup") { root =>
      seen = Some(root)
      Files.write(
        Files.createDirectories(root.resolve("a").resolve("b")).resolve("x"),
        Array[Byte]()
      )
      assert(entryCount(root) == 1)
      sys.error("body failed")
    })
    assert(r.isFailure)
    assert(seen.exists(p => !Files.exists(p)), "temporary tree removed")
  }

  test("review-05 n1-r04: a cleanup failure does not mask the body's failure") {
    val roots = Vector.newBuilder[Path]
    def failingCleanup(root: Path): Unit =
      deleteTree(root)
      throw java.io.IOException("cleanup failed")
    // The body fails: its own exception surfaces, with the cleanup exception suppressed onto it.
    val bodyFailure = IllegalStateException("body failed")
    val r1 = scala.util.Try(withTempDir("er-cleanup-mask", failingCleanup) { root =>
      roots += root
      throw bodyFailure
    })
    assert(r1.failed.toOption.contains(bodyFailure), r1)
    assert(bodyFailure.getSuppressed.toVector.map(_.getMessage) == Vector("cleanup failed"))
    // The body succeeds: the cleanup failure is reported, not swallowed.
    val r2 = scala.util.Try(withTempDir("er-cleanup-mask", failingCleanup) { root =>
      roots += root
      42
    })
    assert(r2.failed.toOption.exists(_.getMessage == "cleanup failed"), r2)
    // Both bodies ran and the real cleanup still removed both trees.
    val rs = roots.result()
    assert(rs.size == 2 && rs.forall(p => !Files.exists(p)))
    // Success with a working cleanup returns the body's value.
    assert(withTempDir("er-cleanup-mask")(_ => 7) == 7)
  }
