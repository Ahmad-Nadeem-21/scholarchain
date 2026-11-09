import java.io.File
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit

import sbt.io.IO
import sbt.librarymanagement.ModuleID

// Build policy helpers used by build.sbt. Owner: build-engineer.
// Build checks and the test marker only; no application logic. Scala 2.12 (sbt meta-build).
object BuildPolicy {

  // ---------------------------------------------------------------- test marker

  /** Repository test marker, written only by markTestRun after every check passed. */
  val markerPath = ".claude/.last-test-run"

  // Same pruned names as list_sources in .claude/hooks/verify-tests-ran.sh.
  private val prunedNames =
    Set(".git", "target", ".bsp", ".metals", ".bloop", ".idea", "node_modules")

  /** The sources the Stop hook watches, as ("./relative/path", file) pairs. */
  def markerSources(root: File): Seq[(String, File)] = {
    def walk(dir: File, rel: String): Seq[(String, File)] = {
      val children = Option(dir.listFiles).map(_.toSeq).getOrElse(Nil)
      children.flatMap { f =>
        val path = rel + "/" + f.getName
        if (prunedNames(f.getName) || Files.isSymbolicLink(f.toPath)) Nil
        else if (f.isDirectory) {
          if (path == "./project/project") Nil else walk(f, path)
        } else if (f.isFile && isWatched(path)) Seq(path -> f)
        else Nil
      }
    }
    walk(root, ".")
  }

  private def isWatched(path: String): Boolean =
    path.endsWith(".scala") || path.endsWith(".sbt") || path.startsWith("./project/")

  /** Digest input: one "<sha256 of file bytes>  <path>\n" line per source, byte-sorted. */
  def digestInput(root: File): Seq[String] =
    markerSources(root)
      .sortWith((a, b) => compareBytes(a._1.getBytes(UTF_8), b._1.getBytes(UTF_8)) < 0)
      .map { case (path, file) =>
        sha256Hex(Files.readAllBytes(file.toPath)) + "  " + path + "\n"
      }

  /** Writes the marker. Callers must invoke this only after every check succeeded. */
  def writeMarker(root: File): File = {
    val lines = digestInput(root)
    val marker = new File(root, markerPath)
    val text =
      "scholarchain-test-marker: 1\n" +
        "completed-utc: " + Instant.now().truncatedTo(ChronoUnit.SECONDS) + "\n" +
        "source-files: " + lines.size + "\n" +
        "source-digest-sha256: " + sha256Hex(lines.mkString.getBytes(UTF_8)) + "\n"
    IO.write(marker, text, UTF_8)
    marker
  }

  // ---------------------------------------------------------------- source coverage

  /** Watched `*.scala` files that `sbt check` does not compile, as "./relative/path" strings.
    * `compiled` holds the unmanaged sources of every project that check compiles and tests. Build
    * definitions (`*.sbt`, `project/`) are loaded by sbt itself and are exempt. Any other watched
    * Scala file must be compiled, or the marker would certify code nothing checked.
    */
  def uncompiledSources(root: File, compiled: Seq[File]): Seq[String] = {
    val known = compiled.map(canonical).toSet
    markerSources(root).collect {
      case (path, file)
          if path.endsWith(".scala") && !path.startsWith("./project/") &&
            !known(canonical(file)) =>
        path
    }.sorted
  }

  private def canonical(f: File): String = {
    val p = f.getCanonicalPath
    if (File.separatorChar == '\\') p.toLowerCase(java.util.Locale.ROOT) else p
  }

  // ---------------------------------------------------------------- version literals

  /** A quoted literal in a build definition: 1-based line, literal segments, line prefix. */
  final case class Literal(line: Int, segments: Seq[String], prefix: String)

  /** Quoted string literals in Scala or sbt source text, outside comments. Handles `//` and nested
    * block comments, triple quotes, escapes, char literals, and `$`/`${...}` splices in
    * interpolated strings (spliced code is scanned too; each splice splits the segments).
    */
  def stringLiterals(src: String): Seq[Literal] = {
    val out = scala.collection.mutable.ArrayBuffer.empty[Literal]
    val n = src.length
    var i = 0
    def at(k: Int): Char = if (k < n) src.charAt(k) else '\u0000'
    def isIdent(c: Char): Boolean = Character.isLetterOrDigit(c) || c == '_'

    def blockComment(): Unit = {
      var depth = 0
      do {
        if (at(i) == '/' && at(i + 1) == '*') { depth += 1; i += 2 }
        else if (at(i) == '*' && at(i + 1) == '/') { depth -= 1; i += 2 }
        else i += 1
      } while (depth > 0 && i < n)
    }

    def charLiteral(): Unit =
      if (at(i + 1) == '\\' && at(i + 2) == 'u' && at(i + 7) == '\'') i += 8
      else if (at(i + 1) == '\\' && at(i + 3) == '\'') i += 4
      else if (at(i + 1) != '\\' && at(i + 2) == '\'') i += 3
      else i += 1

    // Scans code until the end of input or, when nested, the `}` that closes a splice.
    def code(nested: Boolean): Unit = {
      var depth = 0
      var done = false
      while (!done && i < n) {
        val c = at(i)
        if (c == '/' && at(i + 1) == '/') { while (i < n && at(i) != '\n') i += 1 }
        else if (c == '/' && at(i + 1) == '*') blockComment()
        else if (c == '"') string()
        else if (c == '\'') charLiteral()
        else if (c == '{') { depth += 1; i += 1 }
        else if (c == '}') {
          i += 1
          if (nested && depth == 0) done = true else depth -= 1
        } else i += 1
      }
    }

    def string(): Unit = {
      val start = i
      val interpolated = start > 0 && isIdent(at(start - 1))
      val triple = at(i + 1) == '"' && at(i + 2) == '"'
      val prefix = src.substring(src.lastIndexOf('\n', start - 1) + 1, start)
      val line = src.substring(0, start).count(_ == '\n') + 1
      val segments = scala.collection.mutable.ArrayBuffer.empty[String]
      val text = new StringBuilder
      i += (if (triple) 3 else 1)
      var closed = false
      while (!closed && i < n) {
        val c = at(i)
        if (triple && c == '"' && at(i + 1) == '"' && at(i + 2) == '"') {
          var run = 0
          while (at(i + run) == '"') run += 1
          text ++= "\"" * (run - 3)
          i += run
          closed = true
        } else if (!triple && c == '"') { i += 1; closed = true }
        else if (!triple && c == '\n') closed = true
        else if (!triple && c == '\\') { text += c; text += at(i + 1); i += 2 }
        else if (interpolated && c == '$' && at(i + 1) == '$') { text += '$'; i += 2 }
        else if (interpolated && c == '$' && at(i + 1) == '{') {
          segments += text.toString; text.clear(); i += 2; code(nested = true)
        } else if (interpolated && c == '$' && isIdent(at(i + 1))) {
          segments += text.toString; text.clear(); i += 1
          while (isIdent(at(i))) i += 1
        } else { text += c; i += 1 }
      }
      segments += text.toString
      out += Literal(line, segments.toList, prefix)
    }

    code(nested = false)
    out.toList
  }

  // A literal segment that looks like a version: starts with a digit (optionally after a range
  // bracket), or is a `.N` continuation after a splice.
  private val versionShaped = """^[\[\]\(]?\d.*|^\.\d.*"""
  // The project's own release version, the one allowed literal: `ThisBuild / version := "x"`.
  private val ownVersionPrefix = """\s*ThisBuild\s*/\s*version\s*:=\s*"""

  /** Version-shaped literals in one build-definition file, as error messages. */
  def versionLiteralProblems(label: String, src: String): Seq[String] =
    stringLiterals(src).flatMap { lit =>
      val hits = lit.segments.filter(s => s.trim.matches(versionShaped))
      val ownVersion = lit.segments.size == 1 && lit.prefix.matches(ownVersionPrefix)
      if (hits.isEmpty || ownVersion) Nil
      else
        Seq(
          s"$label:${lit.line}: version-shaped literal '${hits.mkString("...")}'; " +
            "reference project/Versions.scala instead"
        )
    }

  /** The two files Metals regenerates ("auto-generated ... enables sbt-bloop") with its own tool
    * version. Gitignored; exempt from the literal scan by exact path only (decision D-08).
    */
  val metalsGeneratedFiles: Set[String] =
    Set("./project/metals.sbt", "./project/project/metals.sbt")

  /** Build definitions scanned for literals: every .sbt file, and project-level .scala files except
    * the ledger. The exact Metals-generated paths in `metalsGeneratedFiles` are skipped.
    */
  def buildDefinitionFiles(root: File): Seq[(String, File)] =
    markerSources(root).filter { case (path, _) =>
      !metalsGeneratedFiles(path) &&
      (path.endsWith(".sbt") ||
        (path.matches("""\./project/[^/]+\.scala""") && path != "./project/Versions.scala"))
    }

  private def sha256Hex(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString

  // Unsigned byte order, the same order as LC_ALL=C sort.
  private def compareBytes(a: Array[Byte], b: Array[Byte]): Int = {
    val n = math.min(a.length, b.length)
    var i = 0
    var result = 0
    while (result == 0 && i < n) {
      result = (a(i) & 0xff) - (b(i) & 0xff)
      i += 1
    }
    if (result != 0) result else a.length - b.length
  }

  // ---------------------------------------------------------------- version pins

  private val exactPin = """\d+(\.\d+)*(-[A-Za-z0-9.]+)?"""
  private val pinnedImage =
    """[a-z0-9][a-z0-9./_-]*:\d+(\.\d+)+[A-Za-z0-9._-]*(@sha256:[0-9a-f]{64})?"""

  def isExactPin(v: String): Boolean =
    v.matches(exactPin) && !v.toUpperCase.contains("SNAPSHOT")

  /** Every String constant in project/Versions.scala. */
  def ledgerValues: Set[String] =
    Versions.getClass.getDeclaredMethods.toSeq
      .filter(m => m.getParameterCount == 0 && m.getReturnType == classOf[String])
      .map(m => m.invoke(Versions).asInstanceOf[String])
      .toSet

  /** All violations of the single-ledger and exact-pin rules; empty when the build is clean. `deps`
    * pairs each module with the setting it came from (for example "dependencyOverrides").
    */
  def pinProblems(root: File, deps: Seq[(String, ModuleID)]): Seq[String] = {
    val ledger = ledgerValues
    val depProblems = deps.distinct.flatMap { case (setting, m) =>
      if (!isExactPin(m.revision))
        Seq(s"$setting $m: '${m.revision}' is not an exact version pin")
      else if (!ledger(m.revision))
        Seq(s"$setting $m: '${m.revision}' is not a value in Versions.scala")
      else Nil
    }
    val literalProblems = buildDefinitionFiles(root).flatMap { case (path, file) =>
      versionLiteralProblems(path, IO.read(file, UTF_8))
    }
    val sbtPin = propertyValue(new File(root, "project/build.properties"), "sbt.version")
    val fmtPin = propertyValue(new File(root, ".scalafmt.conf"), "version")
    val toolProblems = Seq(
      mismatch("project/build.properties sbt.version", sbtPin, Versions.sbtRelease),
      mismatch(".scalafmt.conf version", fmtPin, Versions.scalafmt)
    ).flatten
    val image = Versions.javaRuntimeImage
    val imageProblems =
      if (image.matches(pinnedImage) && !image.contains("latest")) Nil
      else Seq(s"Versions.javaRuntimeImage '$image' is not an exact image version pin")
    depProblems ++ literalProblems ++ toolProblems ++ imageProblems
  }

  // Reads `key = value` or `key=value` from a properties or HOCON file (quotes stripped).
  private def propertyValue(file: File, key: String): Option[String] =
    if (!file.isFile) None
    else
      IO.readLines(file, UTF_8)
        .map(_.trim)
        .filter(l => l.startsWith(key) && l.drop(key.length).trim.startsWith("="))
        .map(l => l.drop(key.length).trim.drop(1).trim.stripPrefix("\"").stripSuffix("\""))
        .headOption

  private def mismatch(what: String, found: Option[String], expected: String): Option[String] =
    if (found.contains(expected)) None
    else Some(s"$what is ${found.getOrElse("missing")}; the ledger pins $expected")

  // ---------------------------------------------------------------- prompt resources and jar checks

  /** Classpath root of the packaged prompts and schemas (integration contract C-10). */
  val promptResourceRoot = "scholarchain/prompts"

  /** Repository directories packaged under `promptResourceRoot`, as (repo-relative dir, subdir). */
  val promptSourceDirs: Seq[(String, String)] =
    Seq(("prompts/runtime", "runtime"), ("prompts/schemas", "schemas"))

  /** (resource path, repository file) for every prompt and schema file; the repo stays the source.
    */
  def promptResources(root: File): Seq[(String, File)] =
    promptSourceDirs.flatMap { case (dir, sub) =>
      val base = new File(root, dir)
      Option(base.listFiles).map(_.toSeq).getOrElse(Nil).filter(_.isFile).sortBy(_.getName).map {
        f => (s"$promptResourceRoot/$sub/${f.getName}", f)
      }
    }

  // Entries that must not be in a services jar, by prefix. Spark never ships in services. Hadoop
  // client classes are allowed since phase 14 (D-02 item 1): the Fargate runtime supplies no Hadoop,
  // and the storage loaders read Parquet through parquet-hadoop.
  private val forbiddenPrefixes = Seq("org/apache/spark/")

  /** Problems found in a built services fat jar; empty when the jar is as expected. */
  def servicesJarProblems(root: File, jar: File): Seq[String] = {
    val zip = new java.util.zip.ZipFile(jar)
    try {
      val names = scala.collection.JavaConverters
        .enumerationAsScalaIterator(zip.entries)
        .map(_.getName)
        .toList
      val nameSet = names.toSet
      def bytes(name: String): Option[Array[Byte]] =
        Option(zip.getEntry(name)).map(e => IO.readBytes(zip.getInputStream(e)))
      def lines(name: String): Seq[String] =
        bytes(name).toSeq.flatMap(b => new String(b, UTF_8).split("\r?\n").toSeq)

      val apache =
        if (nameSet("software/amazon/awssdk/http/apache/ApacheHttpClient.class")) Nil
        else Seq("apache-client classes are missing (ApacheHttpClient.class)")

      val serviceFiles = names.filter(n => n.startsWith("META-INF/services/") && !n.endsWith("/"))
      val interceptorFiles = names.filter(_.endsWith("execution.interceptors"))
      val dupes = (serviceFiles ++ interceptorFiles).flatMap { n =>
        val data = lines(n).map(_.trim).filter(l => l.nonEmpty && !l.startsWith("#"))
        data.diff(data.distinct).distinct.map(l => s"$n has a duplicate line '$l'")
      }
      val httpService =
        if (
          lines("META-INF/services/software.amazon.awssdk.http.SdkHttpService").exists(
            _.contains("ApacheSdkHttpService")
          )
        ) Nil
        else Seq("META-INF/services/software.amazon.awssdk.http.SdkHttpService lacks apache-client")
      // This SDK release ships no execution.interceptors files; if one appears, it must be merged
      // without duplicate lines (checked above), so absence is not an error.

      val prompts = promptResources(root)
      val manifest = s"$promptResourceRoot/runtime/manifest.json"
      val promptProblems =
        (if (prompts.exists(_._1 == manifest)) Nil
         else Seq(s"repository prompts/runtime/manifest.json is missing")) ++
          prompts.flatMap { case (resource, file) =>
            bytes(resource) match {
              case None => Seq(s"$resource is missing from the jar")
              case Some(b) if !java.util.Arrays.equals(b, IO.readBytes(file)) =>
                Seq(s"$resource differs from ${file.getName} in the repository")
              case _ => Nil
            }
          }

      val forbidden = names
        .filter(n => forbiddenPrefixes.exists(n.startsWith))
        .take(5)
        .map(n => s"forbidden Spark entry $n")
      // The Parquet reader and the Hadoop file systems it needs must be present, and the codecs
      // and modules that were refused (zstd-jni, parquet-avro) must be absent.
      val parquetNeeded = Seq(
        "org/apache/parquet/hadoop/ParquetFileReader.class" -> "parquet-hadoop",
        "org/apache/hadoop/fs/FileSystem.class" -> "hadoop-client-api",
        "org/xerial/snappy/Snappy.class" -> "snappy-java"
      ).collect { case (entry, lib) if !nameSet(entry) => s"$lib classes are missing ($entry)" }
      val fsService = lines("META-INF/services/org.apache.hadoop.fs.FileSystem")
      val fsProblem =
        if (fsService.exists(_.contains("org.apache.hadoop.fs.LocalFileSystem"))) Nil
        else Seq("META-INF/services/org.apache.hadoop.fs.FileSystem lacks LocalFileSystem")
      val refused = names
        .filter(n =>
          n.startsWith("com/github/luben/zstd/") || n.startsWith("org/apache/parquet/avro/")
        )
        .take(3)
        .map(n => s"refused codec or module entry $n (zstd-jni and parquet-avro are excluded)")
      val moduleInfo = names
        .filter(n =>
          n == "module-info.class" || n.matches("""META-INF/versions/.*/module-info\.class""")
        )
        .map(n => s"$n must be discarded")
      val signatures = names
        .filter(n => n.matches("""META-INF/[^/]+\.(SF|DSA|RSA|EC)"""))
        .map(n => s"$n is a signature file and must be discarded")

      apache ++ httpService ++ dupes ++ promptProblems ++ forbidden ++ parquetNeeded ++
        fsProblem ++ refused ++ moduleInfo ++ signatures
    } finally zip.close()
  }
}
