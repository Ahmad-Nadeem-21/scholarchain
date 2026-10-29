package scholarchain.storage

import java.util.concurrent.{Callable, CountDownLatch, Executors}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{DeploymentEnvironment, StoreSettings}
import scholarchain.core.ids.{ContentHash, RunId}
import scholarchain.core.model.RunScope
import scholarchain.storage.dynamodb.*
import scholarchain.storage.dynamodb.AttrValue.*

/** The RunLedger schema: table names, the run record's item form, and the target scope item (D-05).
  */
class RunLedgerSpec extends AnyFunSuite:
  import Fixtures.*

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private val RunIdText = RunId.of(runManifest())

  private def sample: RunRecord = RunRecord(
    runId = RunIdText,
    stage = "spark-analytics",
    status = "COMPLETE",
    runScope = RunScope.Bounded,
    environment = DeploymentEnvironment.Dev,
    codeVersion = "0000000000000000000000000000000000000000",
    configDigest = ContentHash.of("synthetic configuration"),
    graphPolicyVersion = GraphPolicy,
    attempt = 1,
    invariantFailures = 0,
    snapshot = Snapshot,
    outputRoot = "s3://sc-test-spark-out/outputs/run=" + RunIdText.replace(':', '_'),
    runManifest = "run/run-manifest.json",
    runMetrics = "run/run-metrics.json",
    runManifestHash = ContentHash.of("run manifest"),
    runMetricsHash = ContentHash.of("run metrics"),
    loadManifestUri = "s3://sc-test-spark-out/outputs/x/load-manifests/dynamodb.json",
    loadManifestHash = ContentHash.of("load manifest")
  )

  // ------------------------------------------------------------------ names and schema

  test("table names carry the prefix, the environment and the run scope") {
    assert(ledgerTable(ledgerLayout()).name == "sc-test-dev-bounded-run-ledger")
    assert(ledgerTable(ledgerLayout(RunScope.Full)).name == "sc-test-dev-full-run-ledger")
    assert(
      ledgerTable(ledgerLayout(RunScope.Bounded, DeploymentEnvironment.Staging)).name ==
        "sc-test-staging-bounded-run-ledger"
    )
    val names =
      for
        s <- RunScope.values.toVector
        e <- DeploymentEnvironment.values.toVector
      yield ledgerTable(ledgerLayout(s, e)).name
    assert(names.distinct.size == 4, "bounded and full never share a table")
  }

  test("the prefix comes from the store settings, never from a constant in the loader") {
    val stores = StoreSettings("neptune.example", "acme_1", "vec-bucket", None)
    val l = ok(LedgerLayout.from(stores, DeploymentEnvironment.Dev, RunScope.Full))
    assert(ok(l.runLedgerTable).name == "acme_1-dev-full-run-ledger")
    // a prefix that makes an illegal table name is refused, not repaired
    val bad = new LedgerLayout("bad prefix", DeploymentEnvironment.Dev, RunScope.Full)
    assert(err(bad.runLedgerTable).isInstanceOf[StorageError.InvalidArgument])
    val tooLong = new LedgerLayout("p" * 250, DeploymentEnvironment.Dev, RunScope.Full)
    assert(tooLong.runLedgerTable.isLeft)
  }

  test("the key schema is runId (partition) and sk (sort); the scope partition is not a run ID") {
    val t = ledgerTable(ledgerLayout())
    assert(t.schema == KeySchema("runId", Some("sk")))
    assert(!RunId.isValid(RunLedger.TargetPartition))
    assert(RunLedger.key(RunIdText) == ItemKey(RunIdText, Some("run-record")))
  }

  // ------------------------------------------------------------------ run record serialization

  test("a run record survives toItem and fromItem unchanged") {
    val r = sample
    assert(ok(RunRecord.fromItem(r.toItem)) == r)
    val item = r.toItem
    assert(item.str("runId").contains(RunIdText) && item.str("sk").contains("run-record"))
    assert(item.num("attempt").contains(BigDecimal(1)))
    assert(DynamoRules.itemSize(item, DynamoLimits.Default).toOption.get < 4096)
    assert(item.attributes.size == 20)
  }

  test("the item has no timestamp: building it twice gives the same hash") {
    assert(sample.toItem.contentHash == sample.toItem.contentHash)
    assert(sample.toItem.contentHash != sample.copy(attempt = 2).toItem.contentHash)
  }

  test("fromItem refuses a missing, extra or mistyped attribute") {
    val base = sample.toItem.attributes
    def bad(m: Map[String, AttrValue], needle: String) =
      RunRecord.fromItem(DynamoItem(m)) match
        case Left(StorageError.Invalid(_, ps)) =>
          assert(ps.exists(_.contains(needle)), ps.toString)
        case other => fail(s"wrong result for $needle: $other")
    base.keys.foreach(k => bad(base - k, s"$k: is missing"))
    bad(base + ("extra" -> S("x")), "unknown attribute")
    bad(base + ("attempt" -> S("1")), "attempt: must be")
    bad(base + ("attempt" -> N(BigDecimal("1.5"))), "attempt: must be")
    bad(base + ("invariantFailures" -> n(-1)), "invariantFailures: must be")
    bad(base + ("status" -> S("  ")), "status: is blank")
    bad(base + ("configDigest" -> S("sha256:short")), "configDigest")
    bad(base + ("runManifestHash" -> S("nothash")), "runManifestHash")
    bad(base + ("runScope" -> S("both")), "runScope")
    bad(base + ("environment" -> S("prod")), "environment")
    bad(base + ("snapshot" -> S("a+b")), "snapshot")
    bad(base + ("runManifest" -> S("../escape")), "runManifest")
    bad(base + ("sk" -> S("scope")), "sk")
    bad(base + ("recordVersion" -> S("dynamodb-run-record-v0")), "recordVersion")
    bad(base + ("runId" -> S("run:v1:nothex")), "runId")
  }

  test("a stored value is shown in an error only escaped, in printable ASCII") {
    val hostile = "x" + new String(Character.toChars(0x202e)) + new String(Character.toChars(0xe9))
    val item = DynamoItem(sample.toItem.attributes + (hostile -> S("v")))
    val e = err(RunRecord.fromItem(item))
    assert(e.message.forall(c => c >= ' ' && c <= '~'), e.message)
    assert(e.message.contains("\\u202E") && e.message.contains("\\u00E9"))
  }

  test("RunLedger.get returns None for a new run, the record after a put, and refuses a bad ID") {
    val s = ledgerStore()
    val l = ledgerLayout()
    assert(ok(RunLedger.get(s, l, RunIdText)).isEmpty)
    ok(s.put(ledgerTable(l), sample.toItem, Condition.AttributeNotExists("runId")))
    assert(ok(RunLedger.get(s, l, RunIdText)).contains(sample))
    assert(err(RunLedger.get(s, l, "not-a-run-id")).isInstanceOf[StorageError.InvalidArgument])
    // a malformed stored item is an error, never skipped
    val broken = DynamoItem(sample.toItem.attributes - "stage")
    val t = ledgerTable(l)
    val s2 = ledgerStore()
    ok(s2.put(t, broken, Condition.AttributeNotExists("runId")))
    assert(err(RunLedger.get(s2, l, RunIdText)).isInstanceOf[StorageError.Invalid])
  }

  test("no TTL attribute is part of the run record") {
    assert(!sample.toItem.attributes.keys.exists(_.toLowerCase.contains("ttl")))
    assert(!sample.toItem.attributes.keys.exists(_.toLowerCase.contains("expire")))
  }

  // ------------------------------------------------------------------ target scope

  private def scopeKey = ItemKey(RunLedger.TargetPartition, Some(RunLedger.ScopeSort))

  test("the first load claims an unclaimed table and writes the scope item once") {
    val s = ledgerStore()
    val l = ledgerLayout(RunScope.Bounded)
    assert(ok(LedgerScope.verifyOrClaim(s, l)) == LedgerScope.Result.Claimed)
    val item = ok(s.get(ledgerTable(l), scopeKey)).get
    assert(item.str("runScope").contains("bounded") && item.str("environment").contains("dev"))
    assert(item.str("recordVersion").contains(LedgerScope.Version))
    assert(item.attributes.keySet == Set("runId", "sk", "recordVersion", "environment", "runScope"))
    assert(s.writeCount == 1)
  }

  test("the same scope verifies on later loads and writes nothing more") {
    val s = ledgerStore()
    val l = ledgerLayout(RunScope.Full)
    ok(LedgerScope.verifyOrClaim(s, l))
    assert(ok(LedgerScope.verifyOrClaim(s, l)) == LedgerScope.Result.Verified)
    assert(s.writeCount == 1)
  }

  test("a table claimed by one scope refuses the other, in both directions, with no write") {
    List((RunScope.Full, RunScope.Bounded), (RunScope.Bounded, RunScope.Full)).foreach {
      (claimedBy, tryScope) =>
        val s = ledgerStore()
        // Both layouts name different tables, so copy the claim to the other scope's table: this
        // is the misconfiguration the scope item exists to catch.
        val claimed = ledgerLayout(claimedBy)
        ok(LedgerScope.verifyOrClaim(s, claimed))
        val item = ok(s.get(ledgerTable(claimed), scopeKey)).get
        val other = ledgerLayout(tryScope)
        ok(s.put(ledgerTable(other), item, Condition.AttributeNotExists("runId")))
        val writes = s.writeCount
        LedgerScope.verifyOrClaim(s, other) match
          case Left(StorageError.ScopeMismatch(where, expected, recorded)) =>
            assert(expected == tryScope.wire && recorded == claimedBy.wire)
            assert(where.contains("runScope"))
          case x => fail(s"wrong result: $x")
        assert(LedgerScope.verify(s, other).isLeft)
        assert(s.writeCount == writes, "a refusal must not write")
    }
  }

  test("an environment mismatch is refused with no write") {
    val s = ledgerStore()
    val dev = ledgerLayout(RunScope.Bounded, DeploymentEnvironment.Dev)
    val staging = ledgerLayout(RunScope.Bounded, DeploymentEnvironment.Staging)
    ok(LedgerScope.verifyOrClaim(s, dev))
    val devItem = ok(s.get(ledgerTable(dev), scopeKey)).get
    ok(s.put(ledgerTable(staging), devItem, Condition.AttributeNotExists("runId")))
    val writes = s.writeCount
    LedgerScope.verifyOrClaim(s, staging) match
      case Left(StorageError.ScopeMismatch(where, expected, recorded)) =>
        assert(where.contains("environment") && expected == "staging" && recorded == "dev")
      case x => fail(s"wrong result: $x")
    assert(s.writeCount == writes)
  }

  test("verify (read-only) refuses an unclaimed table and never writes") {
    val s = ledgerStore()
    assert(
      LedgerScope.verify(
        s,
        ledgerLayout()
      ).left.exists(_.isInstanceOf[StorageError.TargetNotClaimed])
    )
    assert(s.writeCount == 0)
  }

  test("a malformed scope item is Invalid and is never replaced") {
    val good = LedgerScope.itemFor(ledgerLayout()).attributes
    val bad = List(
      good - "runScope",
      good + ("runScope" -> S("both")),
      good + ("environment" -> S("prod")),
      good + ("recordVersion" -> S("dynamodb-target-scope-v0")),
      good + ("extra" -> S("1")),
      good + ("runScope" -> n(1))
    )
    bad.foreach { attrs =>
      val s = ledgerStore()
      val l = ledgerLayout()
      val t = ledgerTable(l)
      ok(s.put(t, DynamoItem(attrs), Condition.AttributeNotExists("runId")))
      val r = LedgerScope.verifyOrClaim(s, l)
      assert(r.left.exists(_.isInstanceOf[StorageError.Invalid]), attrs.toString)
      assert(ok(s.get(t, scopeKey)).contains(DynamoItem(attrs)), "the item must not be replaced")
      assert(s.writeCount == 1)
    }
  }

  test("two loaders claiming at once with different scopes: one wins, the other is refused") {
    // Same table on purpose: two deployments that point at one table name by mistake.
    val s = ledgerStore()
    val table = ledgerTable(ledgerLayout(RunScope.Bounded))
    val start = new CountDownLatch(1)
    val pool = Executors.newFixedThreadPool(2)
    try
      val fs = RunScope.values.toList.map(scope =>
        pool.submit(new Callable[Either[StorageError, LedgerScope.Result]]:
          def call() =
            start.await()
            LedgerScope.verifyOrClaimIn(s, table, DeploymentEnvironment.Dev, scope))
      )
      start.countDown()
      val results = fs.map(_.get())
      assert(results.count(_.isRight) == 1)
      assert(results.count(_.left.exists(_.isInstanceOf[StorageError.ScopeMismatch])) == 1)
      assert(s.writeCount == 1)
    finally pool.shutdown()
  }

  test("two loaders claiming at once with the same scope both succeed with one write") {
    val s = ledgerStore()
    val start = new CountDownLatch(1)
    val pool = Executors.newFixedThreadPool(4)
    try
      val fs = (1 to 4).toList.map(_ =>
        pool.submit(new Callable[Either[StorageError, LedgerScope.Result]]:
          def call() =
            start.await()
            LedgerScope.verifyOrClaim(s, ledgerLayout(RunScope.Full)))
      )
      start.countDown()
      assert(fs.map(_.get()).forall(_.isRight))
      assert(s.writeCount == 1)
    finally pool.shutdown()
  }
