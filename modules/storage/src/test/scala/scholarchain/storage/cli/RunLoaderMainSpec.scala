package scholarchain.storage.cli

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.Fixtures
import scholarchain.storage.cli.LoaderTestKit.{Capture, FakeAdapters}
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.vectors.VectorFixtures
import scholarchain.storage.vectors.VectorFixtures.VectorRun

/** The run loader entry point (S3 run record, then the DynamoDB run record) over the fakes. */
class RunLoaderMainSpec extends AnyFunSuite:

  private def run(
      outputRoot: String,
      ad: FakeAdapters,
      cap: Capture,
      extra: Seq[String] = Seq.empty,
      config: Either[
        Vector[scholarchain.core.config.ConfigError],
        scholarchain.core.config.ConfigValues
      ] =
        LoaderTestKit.config()
  ): Int =
    RunLoaderMain.run(
      Seq("--output-root", outputRoot) ++ extra,
      config,
      () => ad,
      cap.out,
      RetryPolicy.NoWait
    )

  private def plain(): (scholarchain.storage.Fixtures.SparkRun, FakeAdapters) =
    val r = Fixtures.sparkRun()
    (r, new FakeAdapters(LoaderTestKit.combinedStore(r)))

  private def withTexts(): (VectorRun, FakeAdapters) =
    val v = VectorFixtures.vectorRun()
    (v, new FakeAdapters(LoaderTestKit.combinedStore(v.run), rows = Right(v.source)))

  test("a first load writes the S3 run record and the DynamoDB run record, and exits 0") {
    val (r, ad) = plain()
    val cap = new Capture
    assert(run(r.outputRoot, ad, cap) == LoaderExit.Ok, cap.all)
    assert(cap.stdout.contains("s3 loaded run=" + r.runId), cap.stdout)
    assert(cap.stdout.contains("dynamodb loaded run=" + r.runId + " "), cap.stdout)
    assert(cap.stdout.contains("outcome=Created"), cap.stdout)
    assert(cap.stdout.contains("summaryTexts=skipped"), cap.stdout)
    assert(ad.objectStore.keys(
      Fixtures.ArtifactBucket
    ).exists(_.startsWith("runs/env=dev/scope=bounded/")))
    assert(ad.closed == 1)
  }

  test("a rerun writes nothing and exits 0") {
    val (r, ad) = plain()
    assert(run(r.outputRoot, ad, new Capture) == LoaderExit.Ok)
    val objects = ad.objectStore.writeCount
    val items = ad.dynamoStore match
      case s: scholarchain.storage.dynamodb.InMemoryDynamoStore => s.writeCount
      case _ => -1
    val cap = new Capture
    assert(run(r.outputRoot, ad, cap) == LoaderExit.Ok, cap.all)
    assert(ad.objectStore.writeCount == objects, "no object is written twice")
    ad.dynamoStore match
      case s: scholarchain.storage.dynamodb.InMemoryDynamoStore =>
        assert(s.writeCount == items, "no item is written twice")
      case _ => fail("expected the in-memory store")
    assert(cap.stdout.contains("outcome=Unchanged"), cap.stdout)
  }

  test("--with-summary-texts writes each text once, and a rerun writes none") {
    val (v, ad) = withTexts()
    val cap = new Capture
    assert(run(v.run.outputRoot, ad, cap, Seq("--with-summary-texts")) == LoaderExit.Ok, cap.all)
    assert(
      cap.stdout.contains(s"summaryTexts=total:${v.rows.size}/created:${v.rows.size}"),
      cap.stdout
    )
    assert(
      ad.objectStore.keys(Fixtures.CuratedBucket).count(_.contains("/summaries/")) == v.rows.size
    )
    val writes = ad.objectStore.writeCount
    val again = new Capture
    assert(
      run(v.run.outputRoot, ad, again, Seq("--with-summary-texts")) == LoaderExit.Ok,
      again.all
    )
    assert(ad.objectStore.writeCount == writes)
    assert(again.stdout.contains(s"created:0/unchanged:${v.rows.size}"), again.stdout)
    // the text itself is never printed
    assert(!again.all.contains("Researcher profile text"))
  }

  test("--with-summary-texts without a table reader exits 8 before anything is read or written") {
    val (r, ad) = plain()
    val seeded = ad.objectStore.writeCount // the fixture's own copy of the Spark output
    val cap = new Capture
    assert(run(r.outputRoot, ad, cap, Seq("--with-summary-texts")) == LoaderExit.NoTableReader)
    assert(ad.built == 0 && ad.objectStore.writeCount == seeded)
  }

  test("the run view needs no Neptune key: a configuration without them still loads") {
    val (r, ad) = plain()
    val cfg = LoaderTestKit.config(without =
      Set(
        "stores.neptune_endpoint",
        "stores.neptune_writer_role_arn",
        "stores.neptune_bulk_load_role_arn"
      )
    )
    assert(run(r.outputRoot, ad, new Capture, config = cfg) == LoaderExit.Ok)
  }

  test("a configuration error exits 2 by key and builds nothing") {
    val (r, ad) = plain()
    val cap = new Capture
    val cfg = LoaderTestKit.config(without = Set("storage.artifact_bucket"))
    assert(run(r.outputRoot, ad, cap, config = cfg) == LoaderExit.Config, cap.all)
    assert(cap.stderr.contains("storage.artifact_bucket") && ad.built == 0)
  }

  test("an unloadable run is refused with exit 5 before the DynamoDB record is written") {
    val r = Fixtures.sparkRun(status = "COMPLETED_WITH_INVARIANT_FAILURES", loadable = false)
    val ad = new FakeAdapters(LoaderTestKit.combinedStore(r))
    val cap = new Capture
    assert(run(r.outputRoot, ad, cap) == LoaderExit.Refused, cap.all)
    assert(!cap.stdout.contains("dynamodb loaded"))
  }

  test("a transient object-store fault that outlasts the bound exits 6 and a rerun succeeds") {
    val (r, ad) = plain()
    ad.objectStore.injectTransientFaults(1000)
    val cap = new Capture
    assert(run(r.outputRoot, ad, cap) == LoaderExit.Transient, cap.all)
    ad.objectStore.injectTransientFaults(0)
    assert(run(r.outputRoot, ad, new Capture) == LoaderExit.Ok)
  }

  test("a usage error exits 3") {
    val (r, ad) = plain()
    assert(
      RunLoaderMain.run(Seq.empty, LoaderTestKit.config(), () => ad, new Capture().out) ==
        LoaderExit.Usage
    )
    assert(ad.built == 0)
  }
