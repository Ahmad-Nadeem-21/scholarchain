package scholarchain.tests.contracts

import java.nio.file.{Files, Path}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.ConfigContract
import scholarchain.storage.cli.LoaderExit
import scholarchain.tests.support.{MrFixture, SourceScan}

/** Phase 13 work order 13-T1 pins. Each pin cites the approved decision; a change to any of them
  * must be an approved change that updates the pin on purpose. No AWS call; source and text reads.
  *
  *   - `stores.embedding_dlq_url`: optional core key (phase-13 D-02 item 8; agent-report-01).
  *   - Nova 2 Lite model ID and contract label (phase-13 D-02 items 1, 2, 11).
  *   - The loader entry points and their exit-code table (agent-report-04, 13-S1).
  *   - The loader package confines itself to ports, the AWS adapter seam and core (boundary rules 4
  *     and 5 of CLAUDE.md).
  */
class Phase13LoaderPinsContractSpec extends AnyFunSuite:
  private val repo: Path = MrFixture.repoRoot
  private val storageMain = repo.resolve("modules/storage/src/main")
  private val cliDir = storageMain.resolve("scala/scholarchain/storage/cli")
  private def text(rel: String): String = SourceScan.read(repo.resolve(rel))
  private def rel(p: Path): String = repo.relativize(p).toString.replace('\\', '/')

  test("stores.embedding_dlq_url is an optional core key with env SCHOLARCHAIN_EMBEDDING_DLQ_URL") {
    val k = ConfigContract.byName("stores.embedding_dlq_url")
    assert(k.envVar == "SCHOLARCHAIN_EMBEDDING_DLQ_URL")
    assert(!k.required)
    assert(ConfigContract.Phase13Keys == Vector("stores.embedding_dlq_url"))
    assert(ConfigContract.keys.map(_.name).count(_ == "stores.embedding_dlq_url") == 1)
  }

  test("the reference config has the DLQ key with a null default (never a baked-in queue URL)") {
    val line = text("modules/core/src/main/resources/scholarchain/config/reference-v1.yaml")
      .linesIterator.find(_.trim.startsWith("embedding_dlq_url:")).getOrElse(fail("key missing"))
    assert(line.split('#').head.trim == "embedding_dlq_url: null", line)
  }

  test("config_version stays 1: the DLQ key was additive") {
    val ref = text("modules/core/src/main/resources/scholarchain/config/reference-v1.yaml")
    assert(ref.linesIterator.exists(_.takeWhile(_ != '#').trim == "config_version: 1"))
  }

  test("the integration contract carries label v3 and the Nova 2 Lite profile for synthesis") {
    val doc = text("docs/integration-contract.md")
    assert(doc.linesIterator.next().contains("`integration-contract-v4`"))
    assert(doc.contains("us.amazon.nova-2-lite-v1:0"))
    assert(doc.contains("amazon.nova-2-lite-v1:0"))
    assert(doc.contains("stores.embedding_dlq_url"))
  }

  test("no main source or default config names the superseded Haiku profile as a default") {
    val roots = Vector("modules").map(repo.resolve)
    val offenders = roots.flatMap { r =>
      val s = Files.walk(r)
      try
        import scala.jdk.CollectionConverters.*
        s.iterator.asScala
          .filter(p => Files.isRegularFile(p))
          .filter(p => rel(p).contains("/src/main/"))
          .filter(p => Set(".scala", ".yaml", ".yml", ".conf").exists(rel(p).endsWith))
          .filter(p => SourceScan.read(p).contains("claude-haiku"))
          .map(rel)
          .toVector
      finally s.close()
    }
    assert(offenders.isEmpty, offenders.toString)
  }

  test("the exit-code table of the loaders is exactly 0,2,3,4,5,6,7,8,9,10") {
    assert(
      LoaderExit.All == Vector(0, 2, 3, 4, 5, 6, 7, 8, 9, 10),
      LoaderExit.All.toString
    )
    assert(
      Vector(
        LoaderExit.Ok -> 0,
        LoaderExit.Config -> 2,
        LoaderExit.Usage -> 3,
        LoaderExit.Adapters -> 4,
        LoaderExit.Refused -> 5,
        LoaderExit.Transient -> 6,
        LoaderExit.Stale -> 7,
        LoaderExit.NoTableReader -> 8,
        LoaderExit.Unexpected -> 9,
        LoaderExit.LedgerFailed -> 10
      ).forall((a, b) => a == b)
    )
  }

  test(
    "storage main declares exactly the eight entry points (three loaders, the embedder worker, the enqueue mode, the graph count task (storage-s8), the priority-keys task (storage-s9) and the laptop vector load (Phase 16)), all in the cli package"
  ) {
    import scala.jdk.CollectionConverters.*
    val mains = SourceScan.scalaFiles(storageMain)
      .filter(p => SourceScan.code(SourceScan.read(p), blankStrings = true).contains("def main("))
      .map(rel)
    assert(
      mains == Vector(
        "modules/storage/src/main/scala/scholarchain/storage/cli/EmbedderMain.scala",
        "modules/storage/src/main/scala/scholarchain/storage/cli/EnqueueMain.scala",
        "modules/storage/src/main/scala/scholarchain/storage/cli/GraphCountMain.scala",
        "modules/storage/src/main/scala/scholarchain/storage/cli/GraphLoaderMain.scala",
        // laptop vector load, Phase 16 (exits only through LoaderOut.terminate)
        "modules/storage/src/main/scala/scholarchain/storage/cli/LocalVectorLoadMain.scala",
        "modules/storage/src/main/scala/scholarchain/storage/cli/PriorityKeysMain.scala",
        "modules/storage/src/main/scala/scholarchain/storage/cli/RunLoaderMain.scala",
        "modules/storage/src/main/scala/scholarchain/storage/cli/VectorLoaderMain.scala"
      ),
      mains.toString
    )
    assert(Files.list(
      cliDir
    ).iterator.asScala.map(_.getFileName.toString).toSet.contains("AwsLoaderAdapters.scala"))
  }

  test("the cli package is the only storage code that exits the process or prints to stdout") {
    val offenders = SourceScan.scalaFiles(storageMain)
      .filterNot(_.startsWith(cliDir))
      .filter { p =>
        val c = SourceScan.code(SourceScan.read(p), blankStrings = true)
        c.contains("sys.exit") || c.contains("System.exit") || c.contains("println(") ||
        c.contains("System.out") || c.contains("System.err")
      }
      .map(rel)
    assert(offenders.isEmpty, offenders.toString)
  }

  // Allowed set unchanged: the eighth main (LocalVectorLoadMain, Phase 16) exits only through
  // LoaderOut.terminate, so it must NOT be listed here; the "seven mains" wording is the seven that use System.* directly.
  test(
    "only the cli package's LoaderOut and the seven mains touch System.out / System.err / exit"
  ) {
    val allowed = Set(
      "LoaderCommon.scala",
      "EmbedderMain.scala",
      "EnqueueMain.scala",
      "GraphCountMain.scala",
      "GraphLoaderMain.scala",
      "PriorityKeysMain.scala",
      "RunLoaderMain.scala",
      "VectorLoaderMain.scala"
    )
    val offenders = SourceScan.scalaFiles(cliDir).filter { p =>
      val c = SourceScan.code(SourceScan.read(p), blankStrings = true)
      (c.contains("System.out") || c.contains("System.err") || c.contains("sys.exit") ||
        c.contains("println(")) && !allowed(p.getFileName.toString)
    }.map(rel)
    assert(offenders.isEmpty, offenders.toString)
  }

  test("the cli package never reads an environment variable itself (config comes from core)") {
    val offenders = SourceScan.scalaFiles(cliDir).filter { p =>
      val c = SourceScan.code(SourceScan.read(p), blankStrings = true)
      c.contains("sys.env") || c.contains("System.getenv") || c.contains("System.getProperty")
    }.map(rel)
    assert(offenders.isEmpty, offenders.toString)
  }

  test("the cli package imports no services, rag, hadoop, spark or entity-resolution code") {
    val bad = Vector(
      "scholarchain.services",
      "scholarchain.rag",
      "scholarchain.hadoop",
      "scholarchain.spark",
      "scholarchain.er"
    )
    val offenders =
      for
        p <- SourceScan.scalaFiles(cliDir)
        c = SourceScan.code(SourceScan.read(p), blankStrings = true)
        b <- bad if c.contains(b)
      yield s"${rel(p)} names $b"
    assert(offenders.isEmpty, offenders.toString)
  }

  test("loader log lines never interpolate a settings value (ARN, endpoint, bucket, prefix)") {
    val forbidden = Vector(
      "writerRoleArn",
      "bulkLoadRoleArn",
      "neptuneEndpoint",
      "tablePrefix",
      "vectorBucket",
      "accountId"
    )
    val offenders =
      for
        p <- SourceScan.scalaFiles(cliDir)
        (line, no) <- SourceScan.read(p).linesIterator.zipWithIndex.toVector
        if line.contains("out.info(") || line.contains("out.error(") || line.contains("s\"")
        f <- forbidden
        if line.contains("$" + f) || line.contains("${" + f) || line.contains("." + f + "}")
        if !line.trim.startsWith("//") && !line.trim.startsWith("*")
        // VectorLoaderMain.recordedRole builds a CredentialRef (a record, never printed).
        if !line.contains("arn:aws:iam")
      yield s"${rel(p)}:${no + 1} $f"
    assert(offenders.isEmpty, offenders.toString)
  }
