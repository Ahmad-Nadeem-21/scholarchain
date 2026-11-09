package scholarchain.rag.prompt

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.util.regex.Matcher

import scholarchain.core.ids.{ContentHash, IdSyntax}
import scholarchain.rag.json.{SchemaCheck, StrictJson}

/** One versioned runtime prompt: system text, user template, and the output schema the model output
  * is validated against. Built only by [[PromptLibrary.load]], which has checked every hash against
  * the manifest, so a changed prompt or schema that kept its old version or hash is refused at
  * load.
  *
  * @param promptSha256
  *   the manifest's combined hash over system, user and schema (see
  *   `prompts/runtime/manifest.json`)
  */
final class PromptSpec private[prompt] (
    val id: String,
    val version: String,
    val system: String,
    val userTemplate: String,
    val systemSha256: String,
    val userSha256: String,
    val outputSchemaVersion: String,
    val outputSchemaSha256: String,
    val outputSchema: ujson.Value,
    val outputSchemaText: String,
    val compiledSchema: SchemaCheck.Compiled,
    val promptSha256: String,
    val placeholders: Set[String]
):
  /** The user text with every `{{NAME}}` replaced in one pass over the template. A value is never
    * scanned again, so a value that contains `{{NAME}}` stays literal. The set of names must equal
    * the template's placeholders exactly.
    */
  def renderUser(values: Map[String, String]): Either[String, String] =
    if values.keySet != placeholders then
      Left(
        s"prompt $version takes placeholders ${placeholders.toVector.sorted.mkString(", ")}, " +
          s"got ${values.keySet.toVector.sorted.mkString(", ")}"
      )
    else
      val m = PromptLibrary.Placeholder.pattern.matcher(userTemplate)
      val out = new StringBuffer
      while m.find() do m.appendReplacement(out, Matcher.quoteReplacement(values(m.group(1))))
      m.appendTail(out)
      Right(out.toString)

/** The runtime prompts under `prompts/runtime/`, loaded and verified against `manifest.json`.
  *
  * Load checks (every problem is reported; a library with any problem is not created):
  *   - the manifest is strict JSON with exactly the documented keys, a supported `manifestVersion`,
  *     distinct prompt IDs and versions that are version tokens;
  *   - each file is read as UTF-8 with CR LF turned into LF (so a Windows checkout hashes the same
  *     as a Linux one), and its sha256 equals the manifest's;
  *   - the combined `promptSha256` equals the recomputed one;
  *   - the schema parses as strict JSON, compiles under [[SchemaCheck.compile]], and its
  *     `x-schemaVersion` equals the manifest's schema version;
  *   - file names stay inside `prompts/` (no path escape);
  *   - the system text has no placeholder, and the user template's placeholders are well formed.
  */
final class PromptLibrary private (private val byId: Map[String, PromptSpec]):
  def get(id: String): Option[PromptSpec] = byId.get(id)
  def ids: Vector[String] = byId.keys.toVector.sorted

object PromptLibrary:
  val ManifestVersion: String = "prompt-manifest-v1"
  val ManifestFile: String = "manifest.json"

  object Placeholder:
    val pattern: java.util.regex.Pattern = java.util.regex.Pattern.compile("\\{\\{([A-Z_]+)\\}\\}")

  private val ManifestKeys = Set("manifestVersion", "note", "prompts")
  private val PromptKeys =
    Set("id", "version", "system", "user", "outputSchema", "promptSha256")
  private val FileKeys = Set("file", "sha256")
  private val SchemaKeys = Set("version", "file", "sha256")

  private def readText(p: Path): Either[String, String] =
    try Right(new String(Files.readAllBytes(p), UTF_8).replace("\r\n", "\n"))
    catch case e: Exception => Left(s"cannot read ${p.getFileName}: ${e.getClass.getSimpleName}")

  /** The combined hash a manifest entry must carry. */
  def combinedHash(systemSha: String, userSha: String, schemaSha: String): String =
    ContentHash.of(s"system:$systemSha\nuser:$userSha\nschema:$schemaSha")

  private type Fields = upickle.core.LinkedHashMap[String, ujson.Value]

  private def countOf(text: String, part: String): Long =
    Iterator.iterate(
      text.indexOf(part)
    )(i => text.indexOf(part, i + 1)).takeWhile(_ >= 0).size.toLong

  private def placeholdersOf(text: String): Set[String] =
    val m = Placeholder.pattern.matcher(text)
    val names = Set.newBuilder[String]
    while m.find() do names += m.group(1)
    names.result()

  /** Loads and verifies `<runtimeDir>/manifest.json` and everything it names. */
  def load(runtimeDir: Path): Either[Vector[String], PromptLibrary] =
    loadFrom(runtimeDir.toAbsolutePath.normalize, readText)

  /** The classpath resource root the build packages the prompts under (build-engineer, Phase 10
    * 10-0b): `scholarchain/prompts/runtime/manifest.json`, `.../runtime/<file>` and
    * `.../schemas/<file>`. They are generated from the files of `prompts/runtime` and
    * `prompts/schemas`, so the classpath is identical to the repository directory (checked by a
    * test).
    */
  val ClasspathRoot: String = "scholarchain/prompts"

  /** Loads the same library from the classpath resources of `loader` (the jar of a service has no
    * `prompts/` directory). Every check of [[load]] applies, with the same results: the manifest
    * names files relative to `runtime/`, and a name that leaves `prompts/` is refused.
    */
  def loadFromClasspath(
      loader: ClassLoader = classOf[PromptLibrary].getClassLoader
  ): Either[Vector[String], PromptLibrary] =
    // a virtual path: never touches the file system, only resolves and compares names
    val promptsRoot = Paths.get("/" + ClasspathRoot)
    def read(p: Path): Either[String, String] =
      val name = ClasspathRoot + "/" + promptsRoot.relativize(p).toString.replace('\\', '/')
      try
        Option(loader.getResourceAsStream(name)) match
          case None => Left(s"cannot read ${p.getFileName}: not on the classpath")
          case Some(in) =>
            try Right(new String(in.readAllBytes(), UTF_8).replace("\r\n", "\n"))
            finally in.close()
      catch case e: Exception => Left(s"cannot read ${p.getFileName}: ${e.getClass.getSimpleName}")
    loadFrom(promptsRoot.resolve("runtime").normalize, read)

  private def loadFrom(
      root: Path,
      read: Path => Either[String, String]
  ): Either[Vector[String], PromptLibrary] =
    val promptsRoot = Option(root.getParent).getOrElse(root)
    val problems = Vector.newBuilder[String]
    val built = scala.collection.mutable.LinkedHashMap.empty[String, PromptSpec]

    def fields(o: ujson.Value, allowed: Set[String], what: String): Option[Fields] = o match
      case ujson.Obj(f) =>
        f.keySet.toSet.diff(allowed).foreach(k =>
          problems += s"$what: unknown key '${SchemaCheck.show(k)}'"
        )
        (allowed - "note").diff(f.keySet.toSet).foreach(k => problems += s"$what: missing key '$k'")
        Some(f)
      case _ =>
        problems += s"$what: must be an object"
        None

    def str(f: Fields, k: String): String = f.get(k) match
      case Some(ujson.Str(s)) => s
      case _ => ""

    /** A (path, sha256) pair from a `{file, sha256}` object, or None after reporting. */
    def fileRef(f: Fields, k: String, what: String, keyset: Set[String]): Option[(Path, String)] =
      f.get(k).flatMap(fields(_, keyset, s"$what.$k")).flatMap { o =>
        val name = str(o, "file")
        val sha = str(o, "sha256")
        val path = root.resolve(name).normalize
        if name.isEmpty || !path.startsWith(promptsRoot) then
          problems += s"$what.$k: file '${SchemaCheck.show(name)}' is empty or outside prompts/"
          None
        else if !ContentHash.isValid(sha) then
          problems += s"$what.$k: sha256 is not sha256:<64 hex>"
          None
        else Some((path, sha))
      }

    def entry(f: Fields, what: String): Unit =
      val id = str(f, "id")
      val version = str(f, "version")
      if id.isEmpty then problems += s"$what: id is empty"
      if !IdSyntax.isVersionToken(version) then
        problems += s"$what: version '${SchemaCheck.show(version)}' is not a version token"
      if built.contains(id) then problems += s"$what: duplicate prompt id '${SchemaCheck.show(id)}'"
      val sys = fileRef(f, "system", what, FileKeys)
      val user = fileRef(f, "user", what, FileKeys)
      val schemaFields = f.get("outputSchema").flatMap(fields(_, SchemaKeys, s"$what.outputSchema"))
      val schema = schemaFields.flatMap { o =>
        val name = str(o, "file")
        val sha = str(o, "sha256")
        val path = root.resolve(name).normalize
        if name.isEmpty || !path.startsWith(promptsRoot) || !ContentHash.isValid(sha) then
          problems += s"$what.outputSchema: file is empty or outside prompts/, or sha256 is malformed"
          None
        else Some((str(o, "version"), path, sha))
      }
      (sys, user, schema) match
        case (
              Some((sysPath, sysSha)),
              Some((userPath, userSha)),
              Some((schVersion, schPath, schSha))
            ) =>
          val texts =
            for
              s <- read(sysPath)
              u <- read(userPath)
              o <- read(schPath)
            yield (s, u, o)
          texts match
            case Left(m) => problems += s"$what: $m"
            case Right((sysText, userText, schemaText)) =>
              Vector(
                ("system", ContentHash.of(sysText), sysSha),
                ("user", ContentHash.of(userText), userSha),
                ("outputSchema", ContentHash.of(schemaText), schSha)
              ).filter(a => a._2 != a._3).foreach(a =>
                problems += s"$what.${a._1}: text hash ${a._2} differs from the manifest's " +
                  s"${a._3}; a changed prompt needs a new version and manifest"
              )
              val combined = combinedHash(sysSha, userSha, schSha)
              if combined != str(f, "promptSha256") then
                problems += s"$what: promptSha256 is not the combined hash $combined"
              val placeholders = placeholdersOf(userText)
              if placeholdersOf(sysText).nonEmpty then
                problems += s"$what.system: the system text must have no placeholder"
              if countOf(userText, "{{") != Placeholder.pattern.matcher(userText).results().count()
              then problems += s"$what.user: malformed placeholder"
              StrictJson.parse(schemaText) match
                case Left(e) => problems += s"$what.outputSchema: ${e.code}: ${e.message}"
                case Right(schema) =>
                  val declared = schema match
                    case ujson.Obj(o) => o.get("x-schemaVersion")
                    case _ => None
                  if !declared.contains(ujson.Str(schVersion)) then
                    problems += s"$what.outputSchema: x-schemaVersion is not $schVersion"
                  SchemaCheck.compile(schema) match
                    case Left(ps) => problems ++= ps.map(p => s"$what.outputSchema: $p")
                    case Right(compiled) =>
                      built(id) = new PromptSpec(
                        id,
                        version,
                        sysText,
                        userText,
                        sysSha,
                        userSha,
                        schVersion,
                        schSha,
                        schema,
                        schemaText,
                        compiled,
                        str(f, "promptSha256"),
                        placeholders
                      )
        case _ => () // fileRef reported the problem

    val manifest =
      for
        text <- read(root.resolve(ManifestFile))
        json <- StrictJson.parse(text).left.map(e => s"$ManifestFile: ${e.code}: ${e.message}")
      yield json
    manifest match
      case Left(m) => problems += m
      case Right(json) =>
        fields(json, ManifestKeys, ManifestFile).foreach { top =>
          if str(top, "manifestVersion") != ManifestVersion then
            problems += s"$ManifestFile: manifestVersion must be $ManifestVersion"
          top.get("prompts") match
            case Some(ujson.Arr(entries)) =>
              entries.zipWithIndex.foreach((e, i) =>
                fields(e, PromptKeys, s"prompts[$i]").foreach(entry(_, s"prompts[$i]"))
              )
            case _ => problems += s"$ManifestFile: prompts must be a list"
        }
    val ps = problems.result()
    if ps.isEmpty then Right(new PromptLibrary(built.toMap)) else Left(ps)
end PromptLibrary
