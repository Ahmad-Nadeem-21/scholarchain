package scholarchain.storage.cli

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.Fixtures
import scholarchain.storage.cli.LoaderTestKit.{Capture, FakeAdapters}
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.manifest.{DynamoManifestReader, LoadManifestReader}
import scholarchain.storage.neptune.NeptuneManifestReader
import scholarchain.storage.s3.{InMemoryObjectStore, S3Location}
import scholarchain.storage.vectors.S3VectorsManifestReader

/** The REAL Spark export committed by spark-engineer for the Phase 14 smoke deploy
  * (`modules/spark/src/test/resources/smoke-fixture/`) against the real loader code.
  *
  * What it can prove without a Parquet reader: all four load manifests parse with the strict
  * readers, and the RUN loader entry point (S3 run record, then DynamoDB run record) accepts the
  * real run manifest, run metrics and completion marker, and is idempotent on them. The Parquet
  * tables are not read here: reading the committed Parquet fixture from storage tests is
  * cross-module data (test-engineer, 14-P1d). A reader is linked now; see
  * [[scholarchain.storage.tables.ParquetGraphRowSource]].
  *
  * The test is cancelled, not failed, when the fixture directory is absent (the module may be built
  * without the spark sources).
  */
class SmokeFixtureLoadSpec extends AnyFunSuite:

  private def fixtureRunDir: Path =
    val base = Vector(
      "modules/spark/src/test/resources/smoke-fixture",
      "../spark/src/test/resources/smoke-fixture"
    ).map(Paths.get(_)).find(Files.isDirectory(_))
    assume(base.isDefined, "smoke fixture directory not found")
    val s = Files.list(base.get)
    try
      s.iterator().asScala.find(p =>
        Files.isDirectory(p) && p.getFileName.toString.startsWith("run=")
      ).getOrElse(
        fail("the smoke fixture has no run= directory")
      )
    finally s.close()

  private def text(dir: Path, rel: String): String =
    new String(Files.readAllBytes(dir.resolve(rel)), UTF_8)

  test("the four load manifests of the real Spark export parse with the strict readers") {
    val dir = fixtureRunDir
    assert(LoadManifestReader.parseS3(text(dir, "load-manifests/s3.json")).isRight)
    assert(DynamoManifestReader.parse(text(dir, "load-manifests/dynamodb.json")).isRight)
    val n = NeptuneManifestReader.parse(text(dir, "load-manifests/neptune.json"))
    assert(n.isRight, n.left.map(_.message).toString)
    val v = S3VectorsManifestReader.parse(text(dir, "load-manifests/s3vectors.json"))
    assert(v.isRight, v.left.map(_.message).toString)
  }

  test("the run loader entry point loads the real run record and a rerun writes nothing") {
    val dir = fixtureRunDir
    val root = S3Location.parse(
      ujson.read(text(dir, "load-manifests/s3.json"))("outputRoot").str
    ).toOption.get
    val store = new InMemoryObjectStore(
      Set(Fixtures.RawBucket, Fixtures.CuratedBucket, Fixtures.ArtifactBucket, root.bucket)
    )
    // the small text files the run loader reads; the Parquet tables are not needed
    Vector(
      "load-manifests/s3.json",
      "load-manifests/dynamodb.json",
      "run/run-manifest.json",
      "run/run-metrics.json",
      "_RUN_SUCCESS"
    ).foreach { rel =>
      val ref = root.child(rel).toOption.get
      store.putIfAbsent(ref, Files.readAllBytes(dir.resolve(rel)), "application/json", Map.empty)
        .fold(e => fail(e.message), identity)
    }
    val ad = new FakeAdapters(store)
    val first = new Capture
    val code = RunLoaderMain.run(
      Seq("--output-root", root.uri),
      LoaderTestKit.config(),
      () => ad,
      first.out,
      RetryPolicy.NoWait
    )
    assert(code == LoaderExit.Ok, first.all)
    assert(first.stdout.contains("outcome=Created"), first.stdout)
    val writes = store.writeCount
    val again = new Capture
    assert(
      RunLoaderMain.run(
        Seq("--output-root", root.uri),
        LoaderTestKit.config(),
        () => ad,
        again.out,
        RetryPolicy.NoWait
      ) == LoaderExit.Ok,
      again.all
    )
    assert(store.writeCount == writes)
    assert(again.stdout.contains("outcome=Unchanged"), again.stdout)
  }
