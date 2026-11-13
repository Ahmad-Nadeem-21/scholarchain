package scholarchain.storage.cli

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.ConfigValues
import scholarchain.storage.Fixtures
import scholarchain.storage.cli.LoaderTestKit.{
  Capture,
  FakeAdapters,
  StaleOnAdvance,
  WriteFailingDynamo
}
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.neptune.NeptuneFixtures
import scholarchain.storage.neptune.NeptuneFixtures.NeptuneRun

/** The graph loader entry point over the fakes: arguments, configuration refusal, a first load, an
  * idempotent rerun, refusals and bounded failure. No AWS call, no SDK client.
  */
class GraphLoaderMainSpec extends AnyFunSuite:

  private def adapters(r: NeptuneRun, rows: Boolean = true): FakeAdapters =
    new FakeAdapters(
      LoaderTestKit.combinedStore(r.run),
      rows = if rows then Right(r.rows) else Left("no table reader in this test")
    )

  private def run(
      r: NeptuneRun,
      ad: FakeAdapters,
      cap: Capture,
      args: Option[Seq[String]] = None,
      config: Either[Vector[scholarchain.core.config.ConfigError], ConfigValues] =
        LoaderTestKit.config()
  ): Int =
    GraphLoaderMain.run(
      args.getOrElse(Seq("--output-root", r.run.outputRoot)),
      config,
      () => ad,
      cap.out,
      RetryPolicy.NoWait
    )

  test("a first load exits 0, loads the graph and passes the configured bulk-load role") {
    val nr = NeptuneFixtures.neptuneRun()
    val ad = adapters(nr)
    val cap = new Capture
    assert(run(nr, ad, cap) == LoaderExit.Ok, cap.all)
    assert(ad.graphTarget.nodeCount > 0 && ad.graphTarget.edgeCount > 0)
    assert(ad.graphTarget.currentPointer.toOption.flatten.exists(_.runId == nr.run.runId))
    // the bulk-load role reaches the target from stores.neptune_bulk_load_role_arn, and it is not
    // the loader's own (writer) role
    assert(ad.bulkRole.exists(_.reference == LoaderTestKit.BulkArn))
    assert(ad.graphConnection.exists(_.credential.ref.reference == LoaderTestKit.WriterArn))
    // staging is the Terraform prefix inside the curated bucket
    assert(
      ad.staging.exists(_.prefix.uri == "s3://sc-test-curated/graph/env=dev/scope=bounded/staging")
    )
    assert(cap.stdout.contains(s"run=${nr.run.runId}"), cap.all)
    assert(!cap.all.contains(LoaderTestKit.BulkArn) && !cap.all.contains(LoaderTestKit.WriterArn))
    assert(ad.closed == 1)
  }

  test("a rerun of the same run writes nothing, moves no pointer and exits 0") {
    val nr = NeptuneFixtures.neptuneRun()
    val ad = adapters(nr)
    assert(run(nr, ad, new Capture) == LoaderExit.Ok)
    val graphWrites = ad.graphTarget.writeCalls
    val objectWrites = ad.objectStore.writeCount
    val pointer = ad.graphTarget.currentPointer.toOption.flatten
    val cap = new Capture
    assert(run(nr, ad, cap) == LoaderExit.Ok, cap.all)
    assert(ad.graphTarget.writeCalls == graphWrites, "no claim, upsert or pointer call")
    assert(ad.objectStore.writeCount == objectWrites)
    assert(ad.graphTarget.currentPointer.toOption.flatten == pointer)
    assert(cap.stdout.contains("nodes(created=0 updated=0"), cap.stdout)
    assert(cap.stdout.contains("edges(created=0 updated=0"), cap.stdout)
    assert(cap.stdout.contains("pointerStep=AlreadyCurrent"), cap.stdout)
  }

  test("a different run loads over the first and moves the pointer forward") {
    val first = NeptuneFixtures.neptuneRun()
    val ad = adapters(first)
    assert(run(first, ad, new Capture) == LoaderExit.Ok)
    val second = NeptuneFixtures.neptuneRun(attempt = 2)
    val ad2 = new FakeAdapters(
      LoaderTestKit.combinedStore(second.run),
      graphTarget = ad.graphTarget,
      rows = Right(second.rows)
    )
    assert(run(second, ad2, new Capture) == LoaderExit.Ok)
    assert(ad.graphTarget.currentPointer.toOption.flatten.exists(_.runId == second.run.runId))
  }

  test(
    "--load-scope reduced selects the reduced scope, reaches the adapters and the evidence (FIXTURE)"
  ) {
    val nr = NeptuneFixtures.neptuneRun()
    val ad = adapters(nr)
    val cap = new Capture
    val args =
      Seq("--output-root", nr.run.outputRoot, "--load-scope", "reduced", "--records-per-job=2000")
    assert(run(nr, ad, cap, args = Some(args)) == LoaderExit.Ok, cap.all)
    assert(ad.staging.exists(_.tuning.exists(t => t.scope.isReduced && t.recordsPerJob == 2000)))
    assert(cap.stdout.contains("loadScope=reduced(window=latest)"), cap.stdout)
    assert(cap.stdout.contains("\"event\":\"graph-load-metrics\""), cap.stdout)
    assert(cap.stdout.contains("\"scopeReduced\":true"), cap.stdout)
    val reports =
      ad.objectStore.keys("sc-test-curated").filter(_.contains("/staging/load-reports/"))
    assert(reports.size == 1 && reports.head.contains(nr.run.runId), reports.toString)
  }

  test("a default load is FULL and a bad tuning flag exits 2 naming the key, building nothing") {
    val nr = NeptuneFixtures.neptuneRun()
    val ok = adapters(nr)
    val cap = new Capture
    assert(run(nr, ok, cap) == LoaderExit.Ok, cap.all)
    assert(ok.staging.exists(_.tuning.exists(!_.scope.isReduced)))
    assert(cap.stdout.contains("loadScope=full"), cap.stdout)
    val ad = adapters(nr)
    val bad = new Capture
    val args = Seq("--output-root", nr.run.outputRoot, "--records-per-job", "50")
    assert(run(nr, ad, bad, args = Some(args)) == LoaderExit.Config, bad.all)
    assert(bad.stderr.contains("storage.graph_load_records_per_job"), bad.stderr)
    assert(ad.built == 0 && ad.graphTarget.writeCalls == 0)
    val twice =
      Seq("--output-root", nr.run.outputRoot, "--load-scope", "full", "--load-scope", "reduced")
    assert(run(nr, adapters(nr), new Capture, args = Some(twice)) == LoaderExit.Usage)
  }

  test("a usage error exits 3 before any adapter is built") {
    val nr = NeptuneFixtures.neptuneRun()
    val ad = adapters(nr)
    assert(run(nr, ad, new Capture, args = Some(Seq("--output-root"))) == LoaderExit.Usage)
    assert(ad.built == 0 && ad.graphTarget.writeCalls == 0)
  }

  test("an invalid configuration exits 2, names the keys only and builds nothing") {
    val nr = NeptuneFixtures.neptuneRun()
    val ad = adapters(nr)
    val cap = new Capture
    val cfg = LoaderTestKit.config(without = Set("stores.neptune_bulk_load_role_arn"))
    assert(run(nr, ad, cap, config = cfg) == LoaderExit.Config, cap.all)
    assert(cap.stderr.contains("stores.neptune_bulk_load_role_arn"), cap.stderr)
    assert(!cap.all.contains(LoaderTestKit.WriterArn) && !cap.all.contains("000000000000"))
    assert(ad.built == 0)
  }

  test("an endpoint the graph adapter refuses exits 2 and is not echoed") {
    val nr = NeptuneFixtures.neptuneRun()
    val ad = adapters(nr)
    val cap = new Capture
    val cfg = LoaderTestKit.config(extra = Map("stores.neptune_endpoint" -> "NEPTUNE.EXAMPLE"))
    assert(run(nr, ad, cap, config = cfg) == LoaderExit.Config, cap.all)
    assert(cap.stderr.contains("stores.neptune_endpoint") && !cap.all.contains("NEPTUNE.EXAMPLE"))
    assert(ad.built == 0 && ad.graphTarget.writeCalls == 0)
  }

  test("no table reader exits 8 and reads and writes nothing") {
    val nr = NeptuneFixtures.neptuneRun()
    val ad = adapters(nr, rows = false)
    val cap = new Capture
    assert(run(nr, ad, cap) == LoaderExit.NoTableReader, cap.all)
    assert(ad.built == 0 && ad.graphTarget.writeCalls == 0 && ad.graphTarget.readCalls == 0)
    assert(ad.closed == 1)
  }

  test("adapter problems exit 4 and are released") {
    val nr = NeptuneFixtures.neptuneRun()
    val ad = new FakeAdapters(
      LoaderTestKit.combinedStore(nr.run),
      rows = Right(nr.rows),
      objectsProblem = Some(Vector("aws.region is missing"))
    )
    val cap = new Capture
    assert(run(nr, ad, cap) == LoaderExit.Adapters, cap.all)
    assert(ad.graphTarget.writeCalls == 0 && ad.closed == 1)
  }

  test("a run of another scope is refused with exit 5 and nothing is written") {
    val nr = NeptuneFixtures.neptuneRun(scope = "full")
    val ad = adapters(nr)
    val cap = new Capture
    assert(run(nr, ad, cap) == LoaderExit.Refused, cap.all)
    assert(ad.graphTarget.writeCalls == 0)
  }

  test("a run without its completion marker is refused with exit 5") {
    val nr = NeptuneFixtures.neptuneRun(withMarker = false)
    val ad = adapters(nr)
    val cap = new Capture
    assert(run(nr, ad, cap) == LoaderExit.Refused, cap.all)
    assert(ad.graphTarget.writeCalls == 0)
  }

  test("a transient fault that outlasts the retry bound exits 6, and a rerun then succeeds") {
    val nr = NeptuneFixtures.neptuneRun()
    val ad = adapters(nr)
    ad.graphTarget.failNext(1000)
    val cap = new Capture
    assert(run(nr, ad, cap) == LoaderExit.Transient, cap.all)
    assert(ad.graphTarget.nodeCount == 0, "nothing is written while the target is unavailable")
    ad.graphTarget.failNext(0)
    assert(run(nr, ad, new Capture) == LoaderExit.Ok)
    assert(ad.graphTarget.nodeCount > 0)
  }

  test("a pointer that another load moved first exits 7 and is not overwritten") {
    val nr = NeptuneFixtures.neptuneRun()
    val inner = new scholarchain.storage.neptune.InMemoryGraphTarget()
    val ad = new FakeAdapters(
      LoaderTestKit.combinedStore(nr.run),
      graphTarget = inner,
      graphOverride = Some(new StaleOnAdvance(inner)),
      rows = Right(nr.rows)
    )
    val cap = new Capture
    assert(run(nr, ad, cap) == LoaderExit.Stale, cap.all)
    assert(inner.currentPointer.toOption.flatten.isEmpty, "the pointer stays where it was")
  }

  test("a ledger that cannot be written exits 10 after a load that succeeded") {
    val nr = NeptuneFixtures.neptuneRun()
    val ad = new FakeAdapters(
      LoaderTestKit.combinedStore(nr.run),
      dynamoStore = new WriteFailingDynamo(Fixtures.ledgerStore()),
      rows = Right(nr.rows)
    )
    val cap = new Capture
    assert(run(nr, ad, cap) == LoaderExit.LedgerFailed, cap.all)
    assert(ad.graphTarget.currentPointer.toOption.flatten.exists(_.runId == nr.run.runId))
    assert(cap.stderr.contains("rerun is safe"), cap.stderr)
  }

  test("an unexpected exception exits 9 with the class name only") {
    val nr = NeptuneFixtures.neptuneRun()
    val cap = new Capture
    val code = GraphLoaderMain.run(
      Seq("--output-root", nr.run.outputRoot),
      LoaderTestKit.config(),
      () => throw new IllegalStateException("secret-text-9f3"),
      cap.out,
      RetryPolicy.NoWait
    )
    assert(code == LoaderExit.Unexpected)
    assert(cap.stderr.contains("IllegalStateException") && !cap.all.contains("secret-text-9f3"))
  }

  private def runThrowing(t: => Throwable, cap: Capture): Int =
    val nr = NeptuneFixtures.neptuneRun()
    GraphLoaderMain.run(
      Seq("--output-root", nr.run.outputRoot),
      LoaderTestKit.config(),
      () => throw t,
      cap.out,
      RetryPolicy.NoWait
    )

  test("an UnsatisfiedLinkError exits 9 with the class name only (14-INC-01)") {
    val cap = new Capture
    val code = runThrowing(new UnsatisfiedLinkError("no snappyjava"), cap)
    assert(code == LoaderExit.Unexpected)
    assert(cap.stderr.contains("UnsatisfiedLinkError") && !cap.all.contains("snappyjava"))
  }

  test("a NoClassDefFoundError exits 9 with the class name only") {
    val cap = new Capture
    val code = runThrowing(new NoClassDefFoundError("org/secret/Missing"), cap)
    assert(code == LoaderExit.Unexpected)
    assert(cap.stderr.contains("NoClassDefFoundError") && !cap.all.contains("secret"))
  }

  test("a VirtualMachineError is not swallowed") {
    final class FakeVmError extends VirtualMachineError("vm")
    val cap = new Capture
    intercept[FakeVmError](runThrowing(new FakeVmError, cap))
  }

  test("the staging prefix is the Terraform one") {
    assert(
      GraphLoaderMain.stagingPrefix(Fixtures.layout()) == "graph/env=dev/scope=bounded/staging"
    )
  }
