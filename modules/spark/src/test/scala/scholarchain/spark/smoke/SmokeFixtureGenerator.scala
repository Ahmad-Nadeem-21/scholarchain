package scholarchain.spark.smoke

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.security.MessageDigest

import scala.jdk.CollectionConverters.*

import org.apache.spark.sql.SparkSession

import scholarchain.spark.{RunOutcome, SparkAnalytics}
import scholarchain.spark.config.EffectiveConfig

/** Generates the Phase 14 smoke fixture by running the REAL Spark job (SparkAnalytics.run: the same
  * stages, exports, load manifests and completion marker production writes) over the tiny synthetic
  * inputs of SmokeFixture, then copies the run directory to `dest` with four deterministic
  * normalizations that change no record:
  *
  *   1. Hadoop checksum files (`.crc`) are not copied (local filesystem artifacts).
  *   2. Parquet part files lose the random job UUID in their name
  *      (`part-00000-<uuid>-c000.snappy.parquet` becomes `part-00000-c000.snappy.parquet`). Loaders
  *      read table directories, never part names.
  *   3. The generation-time output directory in manifests is replaced by the placeholder S3 run
  *      location `PlaceholderRoot/run=<run id>` (the storage loaders require a manifest to name the
  *      S3 location it is read from; `retarget` rewrites it to the real location).
  *   4. The absolute working directory in the plan text files becomes `<WORKDIR>`.
  */
object SmokeFixtureGenerator:
  val PlaceholderRoot = "s3://scholarchain-smoke-fixture/smoke"

  final case class Generated(runDir: String, outcome: RunOutcome)

  private def deleteTree(p: Path): Unit =
    if Files.exists(p) then
      val s = Files.walk(p)
      try s.iterator.asScala.toVector.reverse.foreach(Files.delete(_))
      finally s.close()

  private def files(dir: Path): Vector[Path] =
    val s = Files.walk(dir)
    try s.iterator.asScala.filter(Files.isRegularFile(_)).toVector.sortBy(rel(dir, _))
    finally s.close()

  def rel(dir: Path, p: Path): String = dir.relativize(p).toString.replace('\\', '/')

  private val Crc = "(^|.*/)\\..*\\.crc$".r
  private val Part = "^(part-\\d{5})-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}([-.]c\\d{3}.*)$".r

  /** Normalized relative name of a generated file, or None when it is not copied. */
  def normalizedName(relative: String): Option[String] =
    if Crc.matches(relative) || relative.endsWith(".crc") then None
    else
      val i = relative.lastIndexOf('/') + 1
      Some(relative.take(i) + (relative.drop(i) match
        case Part(a, b) => a + b
        case other => other))

  private def isText(name: String): Boolean = name.endsWith(".json") || name.endsWith(".txt") ||
    name == SparkAnalytics.CompletionMarker

  private def workdirForms: Vector[String] =
    val abs = Path.of("").toAbsolutePath.toString
    Vector(abs.replace('\\', '/'), abs).distinct

  def run(spark: SparkSession): (Path, RunOutcome, EffectiveConfig) =
    val work = Path.of(SmokeFixture.WorkDir)
    deleteTree(work)
    val settings = SmokeFixture.writeInputs(SmokeFixture.WorkDir)
    val cfg = EffectiveConfig.of(settings, SmokeFixture.coreConfig).fold(
      es => throw new IllegalStateException(es.mkString("; ")),
      identity
    )
    val outcome = SparkAnalytics.run(spark, cfg)
    require(outcome.status == "COMPLETE", s"smoke run not complete: $outcome")
    (Path.of(outcome.outputDir), outcome, cfg)

  /** Runs the job and writes the normalized run directory under `dest` (which must not hold it
    * yet). Returns the run directory name (`run=<run id with ':' as '_'>`).
    */
  def generate(spark: SparkSession, dest: Path): Generated =
    val (runPath, outcome, _) = run(spark)
    val runDirName = runPath.getFileName.toString
    val target = dest.resolve(runDirName)
    require(!Files.exists(target), s"refusing to overwrite $target")
    val generatedRoot = outcome.outputDir
    val placeholder = s"$PlaceholderRoot/$runDirName"
    files(runPath).foreach { f =>
      normalizedName(rel(runPath, f)).foreach { name =>
        val out = target.resolve(name)
        Files.createDirectories(out.getParent)
        if isText(f.getFileName.toString) then
          val text = new String(Files.readAllBytes(f), UTF_8)
          val fixed = workdirForms.foldLeft(text.replace(generatedRoot, placeholder))((t, w) =>
            t.replace(w, "<WORKDIR>")
          )
          Files.write(out, fixed.getBytes(UTF_8))
        else Files.copy(f, out)
      }
    }
    Generated(runDirName, outcome)

  /** Copy of a committed fixture directory with the placeholder S3 root replaced by `s3Root`
    * (`s3://<bucket>/<prefix>`, no trailing slash). Text files only; Parquet is copied unchanged.
    */
  def retarget(src: Path, dst: Path, s3Root: String): Unit =
    require(
      s3Root.matches("s3://[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](/[A-Za-z0-9._=/-]*[A-Za-z0-9._=-])?"),
      "s3Root must look like s3://bucket/prefix (no trailing slash)"
    )
    files(src).foreach { f =>
      val name = rel(src, f)
      val out = dst.resolve(name)
      Files.createDirectories(out.getParent)
      if isText(f.getFileName.toString) then
        val text = new String(Files.readAllBytes(f), UTF_8)
        Files.write(out, text.replace(PlaceholderRoot, s3Root).getBytes(UTF_8))
      else Files.copy(f, out)
    }

  def sha256(p: Path): String =
    MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p))
      .map(b => f"${b & 0xff}%02x").mkString

  /** `<sha256>  <relative path>` lines of every file under `dir` (sorted), excluding the two
    * generated documents themselves.
    */
  def checksumLines(dir: Path): Vector[String] =
    files(dir).filterNot(f => Set("README.md", "SHA256SUMS").contains(rel(dir, f)))
      .map(f => s"${sha256(f)}  ${rel(dir, f)}")

  /** Total bytes of every file under `dir`. */
  def totalBytes(dir: Path): Long = files(dir).map(Files.size(_)).sum

  def allFiles(dir: Path): Vector[Path] = files(dir)
