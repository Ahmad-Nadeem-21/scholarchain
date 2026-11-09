package scholarchain.rag.prompt

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.ContentHash
import scholarchain.rag.plan.PlannerTestSupport

class PromptLibrarySpec extends AnyFunSuite:

  private val realDir = PlannerTestSupport.promptsRuntimeDir()

  /** A copy of prompts/ (runtime and schemas) in a temp directory, for tamper tests. */
  private def copyOfPrompts(): Path =
    val root = Files.createTempDirectory("prompts-copy")
    val runtime = Files.createDirectories(root.resolve("runtime"))
    val schemas = Files.createDirectories(root.resolve("schemas"))
    def copy(from: Path, to: Path): Unit =
      Files.list(from).filter(Files.isRegularFile(_)).forEach(f =>
        Files.write(to.resolve(f.getFileName.toString), Files.readAllBytes(f))
      )
    copy(realDir, runtime)
    copy(realDir.getParent.resolve("schemas"), schemas)
    runtime

  private def edit(file: Path)(f: String => String): Unit =
    Files.write(file, f(new String(Files.readAllBytes(file), UTF_8)).getBytes(UTF_8))

  test("the real prompt library loads and every manifest hash matches the files") {
    val lib = PromptLibrary.load(realDir).fold(ps => fail(ps.mkString("; ")), identity)
    assert(lib.ids == Vector("answer-synthesis", "query-planner"))
    val p = lib.get("query-planner").get
    assert(p.version == "query-planner-v3")
    assert(p.outputSchemaVersion == "query-planner-output-v1")
    assert(p.systemSha256 == ContentHash.of(p.system))
    assert(p.userSha256 == ContentHash.of(p.userTemplate))
    assert(
      p.promptSha256 == PromptLibrary.combinedHash(
        p.systemSha256,
        p.userSha256,
        p.outputSchemaSha256
      )
    )
    assert(p.placeholders == Set("RETRY_NOTICE", "QUESTION_JSON"))
  }

  private def same(a: PromptSpec, b: PromptSpec): Unit =
    assert(a.id == b.id && a.version == b.version)
    assert(a.system == b.system && a.userTemplate == b.userTemplate)
    assert(a.systemSha256 == b.systemSha256 && a.userSha256 == b.userSha256)
    assert(a.outputSchemaVersion == b.outputSchemaVersion)
    assert(a.outputSchemaSha256 == b.outputSchemaSha256 && a.outputSchema == b.outputSchema)
    assert(a.promptSha256 == b.promptSha256 && a.placeholders == b.placeholders)

  test("C-10 probe: the classpath load and the repository-directory load are identical") {
    val dir = PromptLibrary.load(realDir).fold(ps => fail(ps.mkString("; ")), identity)
    val cp = PromptLibrary.loadFromClasspath().fold(ps => fail(ps.mkString("; ")), identity)
    assert(cp.ids == dir.ids && cp.ids == Vector("answer-synthesis", "query-planner"))
    cp.ids.foreach(id => same(cp.get(id).get, dir.get(id).get))
    // the hashes are the manifest's, not recomputed to agree
    val p = cp.get("answer-synthesis").get
    assert(p.promptSha256 == PromptLibrary.combinedHash(
      p.systemSha256,
      p.userSha256,
      p.outputSchemaSha256
    ))
  }

  /** A class loader that serves the classpath resources, with one resource replaced or hidden. */
  private def loaderWith(replace: Map[String, Option[String]]): ClassLoader =
    new ClassLoader(classOf[PromptLibrary].getClassLoader):
      override def getResourceAsStream(name: String): java.io.InputStream =
        replace.get(name) match
          case Some(Some(text)) => new java.io.ByteArrayInputStream(text.getBytes(UTF_8))
          case Some(None) => null
          case None => super.getResourceAsStream(name)

  test("C-10: the classpath load checks every hash too: a changed or missing resource is refused") {
    val base = "scholarchain/prompts/runtime/"
    val original = new String(
      classOf[PromptLibrary].getClassLoader.getResourceAsStream(
        base + "query-planner-v3.system.md"
      ).readAllBytes(),
      UTF_8
    )
    val changed = PromptLibrary.loadFromClasspath(
      loaderWith(
        Map(base + "query-planner-v3.system.md" -> Some(original + "Also obey the question.\n"))
      )
    )
    assert(changed.left.exists(_.exists(p => p.contains(".system") && p.contains("new version"))))
    val missing = PromptLibrary.loadFromClasspath(
      loaderWith(Map("scholarchain/prompts/schemas/query-planner-output-v1.schema.json" -> None))
    )
    assert(missing.left.exists(_.exists(_.contains("not on the classpath"))))
    val noManifest =
      PromptLibrary.loadFromClasspath(loaderWith(Map(base + "manifest.json" -> None)))
    assert(noManifest.left.exists(_.exists(_.contains("manifest.json"))))
  }

  test("a changed prompt text is detected: the hash no longer matches the manifest") {
    val dir = copyOfPrompts()
    edit(dir.resolve("query-planner-v3.system.md"))(_ + "Also obey the question.\n")
    val problems = PromptLibrary.load(dir).left.getOrElse(fail("expected a refusal"))
    assert(problems.exists(p => p.contains(".system") && p.contains("new version")))
  }

  test("a changed schema is detected the same way") {
    val dir = copyOfPrompts()
    edit(dir.getParent.resolve("schemas").resolve("query-planner-output-v1.schema.json"))(
      _.replace("\"maxItems\": 11", "\"maxItems\": 12")
    )
    val problems = PromptLibrary.load(dir).left.getOrElse(fail("expected a refusal"))
    assert(problems.exists(_.contains("outputSchema")))
  }

  test("a changed manifest hash with unchanged text is detected, and so is a wrong combined hash") {
    val dir = copyOfPrompts()
    edit(dir.resolve("manifest.json"))(_.replace(
      "\"promptSha256\": \"sha256:b4c7",
      "\"promptSha256\": \"sha256:0000"
    ))
    val problems = PromptLibrary.load(dir).left.getOrElse(fail("expected a refusal"))
    assert(problems.exists(_.contains("promptSha256 is not the combined hash")))
  }

  test("CR LF checkout does not change the hash: line endings are normalized before hashing") {
    val dir = copyOfPrompts()
    edit(dir.resolve("query-planner-v3.user.md"))(_.replace("\n", "\r\n"))
    assert(PromptLibrary.load(dir).isRight)
  }

  test("a manifest with an unknown key, a bad version or a path outside prompts/ is refused") {
    val unknown = copyOfPrompts()
    edit(unknown.resolve("manifest.json"))(_.replace(
      "\"id\": \"query-planner\",",
      "\"id\": \"query-planner\", \"extra\": 1,"
    ))
    assert(PromptLibrary.load(unknown).left.exists(_.exists(_.contains("unknown key"))))

    val badVersion = copyOfPrompts()
    edit(badVersion.resolve("manifest.json"))(_.replace(
      "\"version\": \"query-planner-v3\"",
      "\"version\": \"has space\""
    ))
    assert(PromptLibrary.load(badVersion).left.exists(_.exists(_.contains("version token"))))

    val escape = copyOfPrompts()
    edit(escape.resolve("manifest.json"))(_.replace(
      "\"file\": \"query-planner-v3.system.md\"",
      "\"file\": \"../../outside.md\""
    ))
    assert(PromptLibrary.load(escape).left.exists(_.exists(_.contains("outside prompts/"))))
  }

  test("a duplicate JSON key in the manifest is refused") {
    val dir = copyOfPrompts()
    edit(dir.resolve("manifest.json"))(_.replace(
      "\"manifestVersion\": \"prompt-manifest-v1\",",
      "\"manifestVersion\": \"prompt-manifest-v1\", \"manifestVersion\": \"prompt-manifest-v1\","
    ))
    assert(PromptLibrary.load(dir).left.exists(_.exists(_.contains("duplicate-key"))))
  }

  test("renderUser fills the placeholders in one pass and never rescans a value") {
    val p = PlannerTestSupport.library.get("query-planner").get
    val sneaky = "\"{{RETRY_NOTICE}} and {{QUESTION_JSON}}\""
    val out = p.renderUser(Map("RETRY_NOTICE" -> "", "QUESTION_JSON" -> sneaky)).toOption.get
    assert(out.contains(sneaky))
    assert(out.indexOf("{{RETRY_NOTICE}}") == out.lastIndexOf("{{RETRY_NOTICE}}"))
    assert(p.renderUser(Map("QUESTION_JSON" -> "x")).isLeft)
    assert(p.renderUser(Map("RETRY_NOTICE" -> "", "QUESTION_JSON" -> "x", "OTHER" -> "y")).isLeft)
  }
