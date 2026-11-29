package scholarchain.services.offline

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

/** Services-side mirror of the storage loader rule (Phase13LoaderPinsContractSpec, "loader log
  * lines never interpolate a settings value"). Scope: every Scala main source under
  * `services/offline/` plus `services/wiring/AwsWiring.scala`. Those are the files Phase 16 v2
  * added or touched for the offline local path; other services main files do not interpolate these
  * settings fields (verified by the same scan being clean when widened, but they are not asserted
  * here).
  */
final class LogLineSettingsRuleSpec extends AnyFunSuite:

  private val forbidden =
    Vector(
      "writerRoleArn",
      "bulkLoadRoleArn",
      "neptuneEndpoint",
      "tablePrefix",
      "vectorBucket",
      "accountId"
    )

  private def isLogLine(line: String): Boolean =
    line.contains("println(") || line.contains("log(") || line.contains("logger.") ||
      line.contains("out.info(") || line.contains("out.error(") || line.contains("s\"")

  /** Offending (lineNumber, field) pairs in `source`. */
  private def offenders(source: String): Vector[(Int, String)] =
    for
      (line, no) <- source.linesIterator.zipWithIndex.toVector
      if isLogLine(line)
      f <- forbidden
      if line.contains("$" + f) || line.contains("${" + f) || line.contains("." + f + "}")
      if !line.trim.startsWith("//") && !line.trim.startsWith("*")
      // a CredentialRef record is built from the account ID and never printed
      if !line.contains("arn:aws:iam")
    yield (no + 1, f)

  private def serviceRoot: Path =
    val a = Paths.get("modules/services/src/main/scala/scholarchain/services")
    if Files.isDirectory(a) then a else Paths.get("src/main/scala/scholarchain/services")

  private def scoped: Vector[Path] =
    val root = serviceRoot
    val offline = root.resolve("offline")
    val files =
      Files.walk(offline).iterator().asScala.toVector.filter(_.toString.endsWith(".scala"))
    files :+ root.resolve("wiring/AwsWiring.scala")

  test("planted control: an interpolated vectorBucket in a log line is reported") {
    val planted =
      """log(s"region=x vectorBucket=${s.vectorBucket} environment=dev")
        |println(s"endpoint $neptuneEndpoint")
        |val ok = "vector bucket: from SCHOLARCHAIN_VECTOR_BUCKET (set)"
        |""".stripMargin
    assert(offenders(planted).map(_._2) == Vector("vectorBucket", "neptuneEndpoint"))
  }

  test("offline main sources and AwsWiring never interpolate a settings value into a log line") {
    val files = scoped
    assert(files.exists(_.getFileName.toString == "OfflineRetrievalServiceMain.scala"))
    assert(files.exists(_.getFileName.toString == "AwsWiring.scala"))
    val found =
      for
        p <- files
        (no, f) <- offenders(new String(Files.readAllBytes(p), UTF_8))
      yield s"${p.getFileName}:$no $f"
    assert(found.isEmpty, found.toString)
  }
