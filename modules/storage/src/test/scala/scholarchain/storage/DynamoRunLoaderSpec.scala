package scholarchain.storage

import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable.ArrayBuffer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.RunScope
import scholarchain.storage.dynamodb.*
import scholarchain.storage.dynamodb.AttrValue.*
import scholarchain.storage.s3.ObjectHash

/** The RunLedger loader end to end against an in-memory source store and an in-memory DynamoDB. */
class DynamoRunLoaderSpec extends AnyFunSuite:
  import Fixtures.*

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private def loader(
      run: SparkRun,
      ledger: DynamoStore,
      l: LedgerLayout = ledgerLayout(),
      retry: RetryPolicy = RetryPolicy.NoWait
  ) = new DynamoRunLoader(run.store, ledger, l, retry)

  private def record(s: DynamoStore, l: LedgerLayout, runId: String): Option[RunRecord] =
    ok(RunLedger.get(s, l, runId))

  /** Records every port call, so a test can say exactly what the loader did. */
  private final class RecordingDynamo(inner: InMemoryDynamoStore) extends DynamoStore:
    val ops: ArrayBuffer[String] = ArrayBuffer.empty
    val puts: ArrayBuffer[(DynamoItem, Condition)] = ArrayBuffer.empty
    def limits: DynamoLimits = inner.limits
    def put(t: TableDef, i: DynamoItem, c: Condition) =
      ops += "put"
      puts += (i -> c)
      inner.put(t, i, c)
    def get(t: TableDef, k: ItemKey) =
      ops += "get"
      inner.get(t, k)
    def update(t: TableDef, k: ItemKey, set: Map[String, AttrValue], c: Condition) =
      ops += "update"
      inner.update(t, k, set, c)
    def query(t: TableDef, p: String, s: Option[SortCondition], n: Int, a: Option[ItemKey]) =
      ops += "query"
      inner.query(t, p, s, n, a)

  // ------------------------------------------------------------------ the happy path

  test("a complete bounded run writes the scope item and the run record into the bounded table") {
    val run = sparkRun()
    val s = ledgerStore()
    val l = ledgerLayout()
    val report = ok(loader(run, s, l).load(run.outputRoot))
    assert(report.runId == run.runId && report.table == "sc-test-dev-bounded-run-ledger")
    assert(report.targetScope == LedgerScope.Result.Claimed)
    assert(report.outcome == DynamoLoadOutcome.Created && report.retries == 0)
    assert(s.items(ledgerTable(l)).size == 2, "the scope item and the run record")
    assert(
      RunScope.values.forall(sc =>
        DeploymentEnvironment.values.forall(e =>
          sc == RunScope.Bounded && e == DeploymentEnvironment.Dev ||
            s.items(ledgerTable(ledgerLayout(sc, e))).isEmpty
        )
      ),
      "no other table is touched"
    )
    assert(s.writeCount == 2)
  }

  test("the run record carries the run's provenance and the hashes of what it was loaded from") {
    val run = sparkRun()
    val s = ledgerStore()
    val l = ledgerLayout()
    ok(loader(run, s, l).load(run.outputRoot))
    val r = record(s, l, run.runId).get
    val m = runManifest()
    assert(r.stage == "spark-analytics" && r.status == "COMPLETE")
    assert(r.runScope == RunScope.Bounded && r.environment == DeploymentEnvironment.Dev)
    assert(r.codeVersion == m.codeVersion && r.configDigest == m.configDigest)
    assert(r.graphPolicyVersion == GraphPolicy && r.attempt == 1 && r.invariantFailures == 0)
    assert(r.snapshot == Snapshot, "validated with the core SnapshotLabel")
    assert(r.outputRoot == run.outputRoot)
    assert(r.runManifestHash == ObjectHash.ofText(run.runManifestJson))
    assert(r.runMetricsHash == ObjectHash.ofText(run.runMetricsJson))
    assert(r.loadManifestUri == run.outputRoot + "/load-manifests/dynamodb.json")
    val manifestBytes =
      ok(run.store.get(run.key("load-manifests/dynamodb.json"), 1 << 20)).get.bytes
    assert(r.loadManifestHash == ObjectHash.of(manifestBytes))
    assert(new String(manifestBytes, UTF_8).contains("attribute_not_exists(runId)"))
  }

  test(
    "the loader uses only get and put, and the run record is put with attribute_not_exists(runId)"
  ) {
    val run = sparkRun()
    val rec = new RecordingDynamo(ledgerStore())
    ok(loader(run, rec).load(run.outputRoot))
    assert(rec.ops.toSet == Set("get", "put"), rec.ops.toString)
    val runPut = rec.puts.find(_._1.str("sk").contains("run-record")).get
    assert(runPut._2 == Condition.AttributeNotExists("runId"))
    val scopePut = rec.puts.find(_._1.str("sk").contains("scope")).get
    assert(scopePut._2 == Condition.AttributeNotExists("runId"))
    assert(rec.puts.size == 2)
  }

  test("bounded and full runs use different tables and never see each other") {
    val s = ledgerStore()
    val bounded = sparkRun(scope = "bounded")
    val full = sparkRun(scope = "full")
    ok(loader(bounded, s, ledgerLayout(RunScope.Bounded)).load(bounded.outputRoot))
    ok(loader(full, s, ledgerLayout(RunScope.Full)).load(full.outputRoot))
    val b = ledgerTable(ledgerLayout(RunScope.Bounded))
    val f = ledgerTable(ledgerLayout(RunScope.Full))
    assert(b.name != f.name)
    assert(record(
      s,
      ledgerLayout(RunScope.Bounded),
      bounded.runId
    ).get.runScope == RunScope.Bounded)
    assert(record(s, ledgerLayout(RunScope.Full), full.runId).get.runScope == RunScope.Full)
  }

  // ------------------------------------------------------------------ idempotency and conflicts

  test("a rerun of the same run is a no-op: identical record, zero new writes") {
    val run = sparkRun()
    val s = ledgerStore()
    val l = ledgerLayout()
    ok(loader(run, s, l).load(run.outputRoot))
    val writes = s.writeCount
    val before = s.items(ledgerTable(l))
    val second = ok(loader(run, s, l).load(run.outputRoot))
    assert(second.outcome == DynamoLoadOutcome.Unchanged)
    assert(second.targetScope == LedgerScope.Result.Verified)
    assert(s.writeCount == writes, "a rerun must not write")
    assert(s.items(ledgerTable(l)) == before)
  }

  test("same run ID but different content is refused and the stored record is not overwritten") {
    val run = sparkRun()
    val s = ledgerStore()
    val l = ledgerLayout()
    // an earlier load of the same run from a differently worded load manifest
    val other = sparkRun(dynamoEdit = m => m("loadRule") = "a different but harmless rule text")
    assert(other.runId == run.runId)
    ok(loader(other, s, l).load(other.outputRoot))
    val stored = s.items(ledgerTable(l))
    val writes = s.writeCount
    err(loader(run, s, l).load(run.outputRoot)) match
      case c: StorageError.ConflictingContent =>
        assert(c.uri.contains(run.runId) && c.existingHash != c.attemptedHash)
      case x => fail(s"wrong error: $x")
    assert(s.items(ledgerTable(l)) == stored, "the original record must be intact")
    assert(s.writeCount == writes)
  }

  test("a record seeded with other values is not replaced by the loader") {
    val run = sparkRun()
    val s = ledgerStore()
    val l = ledgerLayout()
    val t = ledgerTable(l)
    ok(LedgerScope.verifyOrClaim(s, l))
    val seeded = DynamoItem(
      Map(
        "runId" -> S(run.runId),
        "sk" -> S("run-record"),
        "note" -> S("written by someone else")
      )
    )
    ok(s.put(t, seeded, Condition.AttributeNotExists("runId")))
    val writes = s.writeCount
    assert(err(loader(
      run,
      s,
      l
    ).load(run.outputRoot)).isInstanceOf[StorageError.ConflictingContent])
    assert(ok(s.get(t, RunLedger.key(run.runId))).contains(seeded))
    assert(s.writeCount == writes)
  }

  test("two loaders of the same run at once: one creates, the other sees an identical record") {
    val run = sparkRun()
    val s = ledgerStore()
    val l = ledgerLayout()
    val start = new java.util.concurrent.CountDownLatch(1)
    val pool = java.util.concurrent.Executors.newFixedThreadPool(6)
    try
      val fs = (1 to 6).toList.map(_ =>
        pool.submit(new java.util.concurrent.Callable[Either[StorageError, DynamoLoadReport]]:
          def call() =
            start.await()
            loader(run, s, l).load(run.outputRoot))
      )
      start.countDown()
      val results = fs.map(_.get()).map(ok)
      assert(results.count(_.outcome == DynamoLoadOutcome.Created) == 1)
      assert(results.count(_.outcome == DynamoLoadOutcome.Unchanged) == 5)
      assert(s.writeCount == 2)
    finally pool.shutdown()
  }

  // ------------------------------------------------------------------ manifest gating

  test("a run that is not COMPLETE or not loadable is refused before the ledger is touched") {
    val s = new RecordingDynamo(ledgerStore())
    val bad = sparkRun(status = "COMPLETED_WITH_INVARIANT_FAILURES", loadable = false)
    assert(err(loader(bad, s).load(bad.outputRoot)).isInstanceOf[StorageError.NotLoadable])
    assert(s.ops.isEmpty, "the ledger must not even be read")
  }

  test("a missing completion marker is refused before the ledger is touched") {
    val s = new RecordingDynamo(ledgerStore())
    val run = sparkRun(withMarker = false)
    assert(err(loader(run, s).load(run.outputRoot)).isInstanceOf[StorageError.NotLoadable])
    assert(s.ops.isEmpty)
  }

  test(
    "a loadable flag that disagrees with the status, or a waived or renamed marker, is refused"
  ) {
    List[ujson.Obj => Unit](
      (m: ujson.Obj) => m("loadable") = false,
      (m: ujson.Obj) => m("requiresCompletionMarker") = false,
      (m: ujson.Obj) => m("completionMarker") = "DONE",
      (m: ujson.Obj) => m("runScopeRule") = "no sentence"
    ).foreach { e =>
      val s = new RecordingDynamo(ledgerStore())
      val run = sparkRun(dynamoEdit = e)
      assert(err(loader(run, s).load(run.outputRoot)).isInstanceOf[StorageError.Invalid])
      assert(s.ops.isEmpty)
    }
  }

  test("a manifest that is missing, has an unknown field or is in the wrong place is refused") {
    val s = new RecordingDynamo(ledgerStore())
    val unknown = sparkRun(dynamoEdit = m => m("extra") = 1)
    assert(err(loader(unknown, s).load(unknown.outputRoot)).isInstanceOf[StorageError.Invalid])
    val wrongDir = sparkRun(dirName = Some("run=run_v1_" + "0" * 64))
    assert(err(loader(wrongDir, s).load(wrongDir.outputRoot)).isInstanceOf[
      StorageError.IntegrityFailure
    ])
    val copied = sparkRun(dynamoEdit = m => m("outputRoot") = "s3://sc-test-spark-out/elsewhere")
    assert(err(loader(copied, s).load(copied.outputRoot)).isInstanceOf[
      StorageError.IntegrityFailure
    ])
    val empty = sparkRun()
    val noManifest = new DynamoRunLoader(sourceStore(), s, ledgerLayout(), RetryPolicy.NoWait)
    assert(err(noManifest.load(empty.outputRoot)).isInstanceOf[StorageError.NotFound])
    assert(s.ops.isEmpty)
  }

  // ------------------------------------------------------------------ scope (D-05)

  test(
    "a manifest whose runScope differs from the loader's is refused with zero writes and calls"
  ) {
    List(("full", RunScope.Bounded), ("bounded", RunScope.Full)).foreach {
      (manifestScope, loaderScope) =>
        val s = ledgerStore()
        val rec = new RecordingDynamo(s)
        val run = sparkRun(scope = manifestScope)
        err(loader(run, rec, ledgerLayout(loaderScope)).load(run.outputRoot)) match
          case StorageError.ScopeMismatch(_, expected, recorded) =>
            assert(expected == loaderScope.wire && recorded == manifestScope)
          case x => fail(s"wrong error: $x")
        assert(s.writeCount == 0 && rec.ops.isEmpty)
    }
  }

  test("a table that records another scope is refused with zero new writes") {
    List((RunScope.Full, RunScope.Bounded), (RunScope.Bounded, RunScope.Full)).foreach {
      (recordedScope, loaderScope) =>
        val s = ledgerStore()
        val l = ledgerLayout(loaderScope)
        // the table of this deployment already holds the other scope's claim
        ok(s.put(
          ledgerTable(l),
          LedgerScope.itemFor(DeploymentEnvironment.Dev, recordedScope),
          Condition.AttributeNotExists("runId")
        ))
        val writes = s.writeCount
        val run = sparkRun(scope = loaderScope.wire)
        err(loader(run, s, l).load(run.outputRoot)) match
          case StorageError.ScopeMismatch(where, expected, recorded) =>
            assert(where.contains(
              "runScope"
            ) && expected == loaderScope.wire && recorded == recordedScope.wire)
          case x => fail(s"wrong error: $x")
        assert(s.writeCount == writes, "no run record and no claim may be written")
        assert(record(s, l, run.runId).isEmpty)
    }
  }

  test("a table that records another environment is refused with zero new writes") {
    val s = ledgerStore()
    val l = ledgerLayout(RunScope.Bounded, DeploymentEnvironment.Staging)
    ok(s.put(
      ledgerTable(l),
      LedgerScope.itemFor(DeploymentEnvironment.Dev, RunScope.Bounded),
      Condition.AttributeNotExists("runId")
    ))
    val writes = s.writeCount
    val run = sparkRun()
    err(loader(run, s, l).load(run.outputRoot)) match
      case StorageError.ScopeMismatch(where, _, recorded) =>
        assert(where.contains("environment") && recorded == "dev")
      case x => fail(s"wrong error: $x")
    assert(s.writeCount == writes && record(s, l, run.runId).isEmpty)
  }

  test("a malformed scope item stops the load; nothing is written or replaced") {
    val s = ledgerStore()
    val l = ledgerLayout()
    val t = ledgerTable(l)
    val bad = DynamoItem(LedgerScope.itemFor(l).attributes + ("runScope" -> S("both")))
    ok(s.put(t, bad, Condition.AttributeNotExists("runId")))
    val run = sparkRun()
    assert(err(loader(run, s, l).load(run.outputRoot)).isInstanceOf[StorageError.Invalid])
    assert(s.items(t) == Vector(bad) && s.writeCount == 1)
  }

  // ------------------------------------------------------------------ run files versus manifest

  test("a run record whose attributes disagree with the run files is refused before any write") {
    val edits: List[(String, ujson.Obj => Unit)] = List(
      "codeVersion" -> (m => m("items")(0)("attributes")("codeVersion") = "f" * 40),
      "configDigest" -> (m => m("items")(0)("attributes")("configDigest") = "sha256:" + "a" * 64),
      "attempt" -> (m => m("items")(0)("attributes")("attempt") = 2),
      "stage" -> (m => m("items")(0)("attributes")("stage") = "other-stage"),
      "graphPolicyVersion" -> (m =>
        m("items")(0)("attributes")("graphPolicyVersion") = "graph-other-v9"
      ),
      "invariantFailures" -> (m => m("items")(0)("attributes")("invariantFailures") = 3)
    )
    edits.foreach { (what, e) =>
      val s = new RecordingDynamo(ledgerStore())
      val run = sparkRun(dynamoEdit = e)
      val r = err(loader(run, s).load(run.outputRoot))
      assert(r.isInstanceOf[StorageError.IntegrityFailure], s"$what: $r")
      assert(r.message.contains(what), r.message)
      assert(!s.ops.contains("put"), s"$what: nothing may be written")
    }
  }

  test("snapshot labels are validated with the core rules") {
    List("a+b", "bad label", "-x", "").foreach { snap =>
      val s = ledgerStore()
      val run = sparkRun(metricsSnapshot = snap)
      assert(err(loader(run, s).load(run.outputRoot)).isInstanceOf[StorageError.Invalid], snap)
      assert(s.writeCount == 0)
    }
    // inputs that are not <label>#<kind>
    List("2024-06-01", "a+b#works", "2024-06-01#nonsense", "x#y#z").foreach { bad =>
      val s = ledgerStore()
      val run = sparkRun(inputSnapshots = Vector(bad))
      assert(err(loader(run, s).load(run.outputRoot)).isInstanceOf[StorageError.Invalid], bad)
      assert(s.writeCount == 0)
    }
    // a valid label that is not the one the metrics carry
    val s = ledgerStore()
    val run = sparkRun(metricsSnapshot = "2024-06-02")
    err(loader(run, s).load(run.outputRoot)) match
      case StorageError.Invalid(_, ps) => assert(ps.exists(_.contains("does not carry")))
      case x => fail(s"wrong error: $x")
    assert(s.writeCount == 0)
  }

  test("a hostile snapshot label is refused, and the message does not echo it (D-C4)") {
    val hostile = "x" + new String(Character.toChars(0x202e)) + new String(Character.toChars(0xe9))
    val s = ledgerStore()
    val run = sparkRun(metricsSnapshot = hostile)
    val e = err(loader(run, s).load(run.outputRoot))
    assert(e.message.forall(c => c >= ' ' && c <= '~'), e.message)
    assert(!e.message.contains(hostile), e.message)
    assert(!e.message.contains("\\u202E") && !e.message.contains("\\u00E9"), e.message)
    assert(!e.message.contains("x\\u"), e.message)
  }

  // ------------------------------------------------------------------ transient faults

  test(
    "transient faults are retried within the bound, counted in the report, and the load completes"
  ) {
    val run = sparkRun()
    val s = ledgerStore()
    s.injectTransientFaults(2)
    val report = ok(loader(run, s).load(run.outputRoot))
    assert(report.retries == 2 && report.outcome == DynamoLoadOutcome.Created)
    assert(record(s, ledgerLayout(), run.runId).isDefined)
  }

  test("a fault that outlasts the retry bound is surfaced as Transient and nothing is written") {
    val run = sparkRun()
    val s = ledgerStore()
    s.injectTransientFaults(100)
    val e = err(loader(run, s).load(run.outputRoot))
    assert(e.isInstanceOf[StorageError.Transient] && e.transient)
    assert(s.writeCount == 0)
    assert(s.callCount == RetryPolicy.NoWait.maxAttempts, "bounded: exactly maxAttempts calls")
  }

  test("a failure after the scope claim leaves no run record, and a rerun completes the load") {
    val run = sparkRun()
    val inner = ledgerStore()
    val l = ledgerLayout()
    val flaky = new DynamoStore:
      def limits = inner.limits
      def get(t: TableDef, k: ItemKey) = inner.get(t, k)
      def update(t: TableDef, k: ItemKey, set: Map[String, AttrValue], c: Condition) =
        inner.update(t, k, set, c)
      def query(t: TableDef, p: String, s: Option[SortCondition], n: Int, a: Option[ItemKey]) =
        inner.query(t, p, s, n, a)
      def put(t: TableDef, i: DynamoItem, c: Condition): Either[StorageError, WriteResult] =
        if i.str("sk").contains("run-record") then Left(StorageError.Transient("down"))
        else inner.put(t, i, c)
    assert(err(loader(run, flaky, l).load(run.outputRoot)).isInstanceOf[StorageError.Transient])
    assert(inner.items(ledgerTable(l)).size == 1, "only the scope claim was written")
    assert(record(inner, l, run.runId).isEmpty)
    val again = ok(loader(run, inner, l).load(run.outputRoot))
    assert(
      again.outcome == DynamoLoadOutcome.Created && again.targetScope == LedgerScope.Result.Verified
    )
  }

  test("a write that did succeed before a transient error is recognised as identical on retry") {
    val run = sparkRun()
    val inner = ledgerStore()
    val l = ledgerLayout()
    var failedOnce = false
    val ackLost = new DynamoStore:
      def limits = inner.limits
      def get(t: TableDef, k: ItemKey) = inner.get(t, k)
      def update(t: TableDef, k: ItemKey, set: Map[String, AttrValue], c: Condition) =
        inner.update(t, k, set, c)
      def query(t: TableDef, p: String, s: Option[SortCondition], n: Int, a: Option[ItemKey]) =
        inner.query(t, p, s, n, a)
      def put(t: TableDef, i: DynamoItem, c: Condition): Either[StorageError, WriteResult] =
        val r = inner.put(t, i, c)
        if i.str("sk").contains("run-record") && !failedOnce then
          failedOnce = true
          Left(StorageError.Transient("5xx after the write was applied"))
        else r
    val report = ok(loader(run, ackLost, l).load(run.outputRoot))
    assert(report.retries == 1)
    assert(report.outcome == DynamoLoadOutcome.Unchanged, "the retry found its own record")
    assert(record(inner, l, run.runId).isDefined && inner.writeCount == 2)
  }
