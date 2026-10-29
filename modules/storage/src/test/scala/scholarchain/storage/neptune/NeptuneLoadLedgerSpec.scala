package scholarchain.storage.neptune

import java.time.Instant

import scala.collection.mutable.ArrayBuffer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.RunScope
import scholarchain.storage.Fixtures
import scholarchain.storage.{PointerBounds, StorageError}
import scholarchain.storage.dynamodb.{
  AttrValue,
  GraphLastAttempt,
  PointerSnapshot,
  Condition,
  DynamoStore,
  ItemKey,
  SortCondition,
  TableDef,
  DynamoGraphLoadLedger,
  DynamoItem,
  GraphLoadFailure,
  GraphLoadLedger,
  GraphLoadRecord,
  GraphLoadSuccess,
  InMemoryDynamoStore,
  LedgerOutcome,
  LedgerResult,
  LedgerScope,
  LedgerWrite,
  RetryPolicy,
  RunLedger
}
import scholarchain.storage.neptune.NeptuneFixtures.*
import scholarchain.storage.neptune.read.ResearcherLookup
import scholarchain.storage.neptune.read.ReadFixtures.{executorOver, openPort}

/** D-33 item 1: a failed Neptune load is recorded in the RunLedger, so the "previous run or
  * nothing" state it can leave behind is visible. Everything goes through the real loader, the
  * in-memory graph and the in-memory DynamoDB fake, behind the `GraphLoadLedger` port.
  */
class NeptuneLoadLedgerSpec extends AnyFunSuite:

  private val Dev = GraphScope(DeploymentEnvironment.Dev, RunScope.Bounded)
  private val T1 = Instant.parse("2026-10-26T10:00:00Z")
  private val T2 = Instant.parse("2026-10-26T11:00:00Z")
  private val T3 = Instant.parse("2026-10-26T12:00:00Z")

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private def small() = new InMemoryGraphTarget(GraphTargetLimits(2))

  /** Fails the n-th upsert, and can interfere before the advance. */
  private final class Spy(val inner: InMemoryGraphTarget) extends GraphTarget:
    val log: ArrayBuffer[String] = ArrayBuffer.empty
    var upserts = 0
    var failUpsertAt: Option[Int] = None
    var failClaim = false
    var beforeAdvance: () => Unit = () => ()
    def limits: GraphTargetLimits = inner.limits
    def recordedScope: Either[StorageError, Option[GraphScope]] = inner.recordedScope
    def claimScope(s: GraphScope): Either[StorageError, GraphClaim] =
      if failClaim then Left(StorageError.IntegrityFailure("injected claim fault"))
      else inner.claimScope(s)
    def inventory: Either[StorageError, GraphInventory] = inner.inventory
    def upsert(s: GraphScope, b: GraphWriteBatch): Either[StorageError, GraphWriteResult] =
      upserts += 1
      log += s"upsert#$upserts"
      if failUpsertAt.contains(upserts) then Left(StorageError.IntegrityFailure("injected fault"))
      else inner.upsert(s, b)
    def currentPointer: Either[StorageError, Option[RunPointer]] = inner.currentPointer
    def advancePointer(
        s: GraphScope,
        expected: Option[RunPointer],
        next: RunPointer
    ): Either[StorageError, PointerStep] =
      log += "advance"
      beforeAdvance()
      inner.advancePointer(s, expected, next)

  private final class Rig(clockAt: () => Instant = () => T1):
    val store: InMemoryDynamoStore = Fixtures.ledgerStore()
    val layout = Fixtures.ledgerLayout()
    val table = Fixtures.ledgerTable(layout)
    val ledger = new DynamoGraphLoadLedger(store, layout, RetryPolicy.NoWait)
    def loader(nr: NeptuneRun, target: GraphTarget, l: GraphLoadLedger = ledger) =
      new NeptuneRunLoader(
        nr.run.store,
        nr.rows,
        target,
        Fixtures.layout(),
        l,
        RetryPolicy.NoWait,
        clockAt
      )
    def status(nr: NeptuneRun): Option[GraphLoadRecord] =
      ok(GraphLoadLedger.get(store, layout, nr.run.runId))
    def items: Vector[DynamoItem] = store.items(table)

  private val A = neptuneRun(attempt = 1)
  private val B = neptuneRun(attempt = 2)

  // ------------------------------------------------------------------ a failed load is recorded

  test("a failure mid-load is recorded with the failed step and the previous pointer") {
    val rig = new Rig()
    val t = small()
    val ra = ok(rig.loader(A, t).load(A.run.outputRoot).result)
    assert(ra.ledger == LedgerOutcome.Recorded(
      GraphLoadRecord.Loaded,
      LedgerWrite.Created,
      LedgerWrite.Created
    ))

    val spy = new Spy(t)
    spy.failUpsertAt = Some(3)
    val attempt = rig.loader(B, spy).load(B.run.outputRoot)
    // the load's own error, unchanged
    assert(err(attempt.result) == StorageError.IntegrityFailure("injected fault"))
    assert(
      attempt.ledger ==
        LedgerOutcome.Recorded(GraphLoadRecord.Failed, LedgerWrite.Created, LedgerWrite.Updated)
    )
    // the pointer stayed on A
    assert(t.currentPointer == Right(Some(ra.pointer)))

    val rec = rig.status(B).getOrElse(fail("no ledger record for the failed run"))
    assert(rec.status == GraphLoadRecord.Failed && rec.target == "neptune")
    assert(rec.environment == DeploymentEnvironment.Dev && rec.runScope == RunScope.Bounded)
    assert(rec.version == 1 && rec.failureCount == 1 && rec.lastLoadedAt.isEmpty)
    val note = rec.lastFailure.getOrElse(fail("no failure note"))
    assert(note.step.startsWith("upsert-batch-3-of-"), note.step)
    assert(note.errorClass == "IntegrityFailure" && note.errorMessage == "injected fault")
    assert(note.at == T1.toString)
    assert(note.previousRunId.contains(A.run.runId) && note.previousWindows == ra.pointer.windows)
    // A's own record is untouched by B's failure
    assert(rig.status(A).exists(_.status == GraphLoadRecord.Loaded))
  }

  test("the first load of a graph that fails is recorded with no previous pointer") {
    val rig = new Rig()
    val spy = new Spy(small())
    spy.failUpsertAt = Some(1)
    val attempt = rig.loader(A, spy).load(A.run.outputRoot)
    err(attempt.result)
    assert(
      attempt.ledger ==
        LedgerOutcome.Recorded(GraphLoadRecord.Failed, LedgerWrite.Created, LedgerWrite.Created)
    )
    val note = rig.status(A).flatMap(_.lastFailure).getOrElse(fail("no failure note"))
    assert(note.step.startsWith("upsert-batch-1-of-"))
    assert(note.previousRunId.isEmpty && note.previousWindows.isEmpty)
    assert(spy.inner.currentPointer == Right(None))
  }

  test("a pointer conflict (CAS lost) is recorded at the advance step") {
    val rig = new Rig()
    val t = new InMemoryGraphTarget()
    val ra = ok(rig.loader(A, t).load(A.run.outputRoot).result)
    val racer = ok(
      RunPointer.of(
        "run:v1:" + "c" * 32,
        ra.pointer.windows,
        ra.pointer.generation + 1,
        "token-racer-2"
      )
    )
    val spy = new Spy(t)
    spy.beforeAdvance = () => assert(t.advancePointer(Dev, Some(ra.pointer), racer).isRight)
    val attempt = rig.loader(B, spy).load(B.run.outputRoot)
    assert(err(attempt.result).isInstanceOf[StorageError.StaleState])
    assert(
      attempt.ledger ==
        LedgerOutcome.Recorded(GraphLoadRecord.Failed, LedgerWrite.Created, LedgerWrite.Updated)
    )
    val note = rig.status(B).flatMap(_.lastFailure).getOrElse(fail("no failure note"))
    assert(note.step == "advance-pointer" && note.errorClass == "StaleState")
    assert(note.previousRunId.contains(A.run.runId), "the pointer the load had read")
    assert(t.currentPointer == Right(Some(racer)), "the racing load's pointer is intact")
  }

  test("a refusal before any data write is not recorded: nothing is hidden") {
    val rig = new Rig()
    // the run is bounded, this loader is full: refused at the gate
    val wrongScope = new NeptuneRunLoader(
      A.run.store,
      A.rows,
      new InMemoryGraphTarget(),
      Fixtures.layout(RunScope.Full),
      rig.ledger,
      RetryPolicy.NoWait,
      () => T1
    )
    val attempt = wrongScope.load(A.run.outputRoot)
    assert(err(attempt.result).isInstanceOf[StorageError.ScopeMismatch])
    assert(attempt.ledger.isInstanceOf[LedgerOutcome.NotRecorded], attempt.ledger.toString)
    // a missing completion marker is a refusal too
    val noMarker = neptuneRun(withMarker = false)
    val r2 = rig.loader(noMarker, new InMemoryGraphTarget()).load(noMarker.run.outputRoot)
    assert(r2.result.isLeft && r2.ledger.isInstanceOf[LedgerOutcome.NotRecorded])
    // and a failed claim, the first graph write, which holds no data
    val spy = new Spy(new InMemoryGraphTarget())
    spy.failClaim = true
    val r3 = rig.loader(A, spy).load(A.run.outputRoot)
    assert(r3.result.isLeft && r3.ledger.isInstanceOf[LedgerOutcome.NotRecorded])
    assert(spy.upserts == 0)
    assert(rig.store.callCount == 0 && rig.store.writeCount == 0, "the ledger was never called")
  }

  // ------------------------------------------------------------------ the ledger never masks

  test("a ledger fault on a failed load does not mask the load error; both are reported") {
    val rig = new Rig()
    val t = small()
    ok(rig.loader(A, t).load(A.run.outputRoot).result)
    val spy = new Spy(t)
    spy.failUpsertAt = Some(2)
    rig.store.injectTransientFaults(1000)
    val attempt = rig.loader(B, spy).load(B.run.outputRoot)
    assert(err(attempt.result) == StorageError.IntegrityFailure("injected fault"))
    attempt.ledger match
      case LedgerOutcome.Failed(e) => assert(e.transient, e.toString)
      case other => fail(s"expected a ledger failure, got $other")
    // the same load without the ledger fault returns the same error
    val plain = new Spy(small())
    ok(rig.loader(A, plain.inner).load(A.run.outputRoot).result)
    plain.failUpsertAt = Some(2)
    assert(
      err(rig.loader(B, plain, GraphLoadLedger.NoLedgerForTests).load(B.run.outputRoot).result) ==
        err(attempt.result)
    )
  }

  test("a ledger fault after a successful load leaves the load successful and says so") {
    val rig = new Rig()
    val t = new InMemoryGraphTarget()
    rig.store.injectTransientFaults(1000)
    val attempt = rig.loader(A, t).load(A.run.outputRoot)
    val report = ok(attempt.result)
    assert(report.ledger.isInstanceOf[LedgerOutcome.Failed] && report.ledger == attempt.ledger)
    assert(t.currentPointer == Right(Some(report.pointer)), "the pointer advanced")
  }

  test("a ledger that throws does not replace the load result") {
    val rig = new Rig()
    val boom = new GraphLoadLedger:
      def recordFailure(f: GraphLoadFailure) = throw new RuntimeException("boom")
      def recordLoaded(l: GraphLoadSuccess) = throw new RuntimeException("boom")
    val t = small()
    val spy = new Spy(t)
    spy.failUpsertAt = Some(1)
    val failed = rig.loader(A, spy, boom).load(A.run.outputRoot)
    assert(err(failed.result) == StorageError.IntegrityFailure("injected fault"))
    assert(failed.ledger.isInstanceOf[LedgerOutcome.Failed])
    val good = rig.loader(A, t, boom).load(A.run.outputRoot)
    assert(good.result.isRight && good.ledger.isInstanceOf[LedgerOutcome.Failed])
  }

  test("without a ledger the loader behaves as before and says it recorded nothing") {
    val rig = new Rig()
    val t = new InMemoryGraphTarget()
    val plain = new NeptuneRunLoader(
      A.run.store,
      A.rows,
      t,
      Fixtures.layout(),
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.NoWait
    )
    val r = ok(plain.load(A.run.outputRoot).result)
    assert(r.ledger == LedgerOutcome.NotConfigured)
    assert(rig.items.isEmpty && rig.store.writeCount == 0)
  }

  // ------------------------------------------------------------------ idempotency and retry

  test("a later success of the same run is visible, and keeps the failure history") {
    var now = T1
    val rig = new Rig(() => now)
    val t = small()
    ok(rig.loader(A, t).load(A.run.outputRoot).result)
    val spy = new Spy(t)
    spy.failUpsertAt = Some(4)
    err(rig.loader(B, spy).load(B.run.outputRoot).result)
    assert(rig.status(B).exists(r => r.status == GraphLoadRecord.Failed && r.version == 1))

    now = T2
    val again = ok(rig.loader(B, t).load(B.run.outputRoot).result)
    assert(
      again.ledger ==
        LedgerOutcome.Recorded(GraphLoadRecord.Loaded, LedgerWrite.Updated, LedgerWrite.Updated)
    )
    val rec = rig.status(B).getOrElse(fail("no record"))
    assert(rec.status == GraphLoadRecord.Loaded && rec.version == 2)
    assert(rec.failureCount == 1 && rec.lastFailure.exists(_.at == T1.toString))
    assert(rec.lastLoadedAt.contains(T2.toString))

    // an unchanged rerun records nothing new
    now = T3
    val before = rig.items
    val writes = rig.store.writeCount
    val third = ok(rig.loader(B, t).load(B.run.outputRoot).result)
    assert(
      third.ledger ==
        LedgerOutcome.Recorded(GraphLoadRecord.Loaded, LedgerWrite.Unchanged, LedgerWrite.Unchanged)
    )
    assert(rig.store.writeCount == writes && rig.items == before, "no ledger write")
  }

  test("the first successful load is recorded as LOADED with no failures") {
    val rig = new Rig()
    val r = ok(rig.loader(A, new InMemoryGraphTarget()).load(A.run.outputRoot).result)
    assert(
      r.ledger ==
        LedgerOutcome.Recorded(GraphLoadRecord.Loaded, LedgerWrite.Created, LedgerWrite.Created)
    )
    val rec = rig.status(A).getOrElse(fail("no record"))
    assert(rec.status == GraphLoadRecord.Loaded && rec.failureCount == 0 && rec.version == 1)
    assert(rec.lastFailure.isEmpty && rec.lastLoadedAt.contains(T1.toString))
  }

  test("each failed load of the run is counted once; a repeat bumps the version, not a duplicate") {
    val rig = new Rig()
    Vector(1, 2, 3).foreach { n =>
      val spy = new Spy(small())
      spy.failUpsertAt = Some(2)
      err(rig.loader(A, spy).load(A.run.outputRoot).result)
      val rec = rig.status(A).getOrElse(fail("no record"))
      assert(rec.failureCount == n && rec.version == n && rec.status == GraphLoadRecord.Failed)
    }
    // one status item, the scope item and the target's last-attempt item; no other kind appeared
    assert(rig.items.size == 3, rig.items.toString)
    assert(rig.items.count(_.str(RunLedger.PartitionKey).contains(RunLedger.TargetPartition)) == 2)
  }

  test("a lost acknowledgement does not double-count a failure (put and update)") {
    val rig = new Rig()
    ok(LedgerScope.verifyOrClaim(rig.store, rig.layout))
    val f = GraphLoadFailure(
      A.run.runId,
      DeploymentEnvironment.Dev,
      RunScope.Bounded,
      "upsert-batch-1-of-9",
      StorageError.Transient("x"),
      None,
      Vector.empty,
      T1,
      PointerSnapshot.Absent,
      PointerSnapshot.Absent
    )
    rig.store.injectLostAcknowledgements(2)
    assert(rig.ledger.recordFailure(f) == LedgerResult(
      Right(LedgerWrite.Created),
      Right(LedgerWrite.Created)
    ))
    assert(rig.status(A).exists(r => r.failureCount == 1 && r.version == 1))
    rig.store.injectLostAcknowledgements(2)
    assert(rig.ledger.recordFailure(f.copy(at = T2)) == LedgerResult(
      Right(LedgerWrite.Updated),
      Right(LedgerWrite.Updated)
    ))
    assert(rig.status(A).exists(r => r.failureCount == 2 && r.version == 2))
  }

  test("a racing writer is re-read; the ledger gives up with StaleState after the bound") {
    val rig = new Rig()
    val f = GraphLoadFailure(
      A.run.runId,
      DeploymentEnvironment.Dev,
      RunScope.Bounded,
      "advance-pointer",
      StorageError.StaleState("w", "a", "b"),
      None,
      Vector.empty,
      T1,
      PointerSnapshot.Absent,
      PointerSnapshot.Absent
    )
    assert(rig.ledger.recordFailure(f).run == Right(LedgerWrite.Created))
    // a store whose reads always show the old version: every conditional update loses
    val staleReads = new DynamoStore:
      private val frozen = rig.store.get(
        rig.table,
        ItemKey(
          A.run.runId,
          Some(GraphLoadLedger.SortKey)
        )
      )
      def limits = rig.store.limits
      def put(t: TableDef, i: DynamoItem, c: Condition) =
        rig.store.put(t, i, c)
      def get(t: TableDef, k: ItemKey) =
        if k.sort.contains(GraphLoadLedger.SortKey) then frozen else rig.store.get(t, k)
      def update(
          t: TableDef,
          k: ItemKey,
          s: Map[String, AttrValue],
          c: Condition
      ) = rig.store.update(t, k, s, c)
      def query(
          t: TableDef,
          p: String,
          s: Option[SortCondition],
          n: Int,
          a: Option[ItemKey]
      ) = rig.store.query(t, p, s, n, a)
    // bump the real item so the frozen read is stale
    assert(rig.ledger.recordFailure(f.copy(at = T2)).run == Right(LedgerWrite.Updated))
    val racing = new DynamoGraphLoadLedger(staleReads, rig.layout, RetryPolicy.NoWait)
    err(racing.recordFailure(f.copy(at = T3)).run) match
      case e: StorageError.StaleState => assert(e.message.contains("3 times"), e.message)
      case other => fail(s"expected StaleState, got $other")
    assert(rig.status(A).exists(r => r.failureCount == 2 && r.version == 2), "nothing was lost")
  }

  // ------------------------------------------------------------------ the record and the table

  test(
    "the status item is its own sort key in the run's partition and leaves the run record alone"
  ) {
    val rig = new Rig()
    val spy = new Spy(small())
    spy.failUpsertAt = Some(1)
    err(rig.loader(A, spy).load(A.run.outputRoot).result)
    val item = rig.items
      .find(_.str(RunLedger.SortKey).contains(GraphLoadLedger.SortKey))
      .getOrElse(fail("no status item"))
    assert(item.str(RunLedger.PartitionKey).contains(A.run.runId))
    // no run record was written by the graph loader, and RunLedger.get does not see the status
    assert(ok(RunLedger.get(rig.store, rig.layout, A.run.runId)).isEmpty)
    // no TTL or expiry attribute, and a strict round trip
    assert(item.attributes.keys.forall(k =>
      !k.toLowerCase.contains("ttl") && !k.contains("expire")
    ))
    assert(GraphLoadRecord.fromItem(item).map(_.toItem) == Right(item))
  }

  test("the stored error message is printable ASCII and bounded") {
    val rig = new Rig()
    val odd = Character.toString(0x202e)
    val long = "x" * 5000 + odd
    val f = GraphLoadFailure(
      A.run.runId,
      DeploymentEnvironment.Dev,
      RunScope.Bounded,
      "upsert-batch-1-of-2" + odd,
      StorageError.IntegrityFailure(odd + long),
      None,
      Vector.empty,
      T1,
      PointerSnapshot.Absent,
      PointerSnapshot.Absent
    )
    ok(rig.ledger.recordFailure(f).run)
    val note = rig.status(A).flatMap(_.lastFailure).getOrElse(fail("no note"))
    assert(note.errorMessage.length == GraphLoadRecord.MaxMessage)
    assert(note.errorMessage.forall(c => c >= 0x20 && c <= 0x7e))
    assert(note.errorMessage.startsWith("\\" + "u202E"), note.errorMessage.take(12))
    assert(note.step.forall(c => c >= 0x20 && c <= 0x7e))
  }

  test("the ledger refuses a record for another environment or scope, with no write") {
    val rig = new Rig()
    val f = GraphLoadFailure(
      A.run.runId,
      DeploymentEnvironment.Staging,
      RunScope.Bounded,
      "advance-pointer",
      StorageError.StaleState("w", "a", "b"),
      None,
      Vector.empty,
      T1,
      PointerSnapshot.Absent,
      PointerSnapshot.Absent
    )
    assert(err(rig.ledger.recordFailure(f).run).isInstanceOf[StorageError.ScopeMismatch])
    assert(err(rig.ledger.recordFailure(f).lastAttempt).isInstanceOf[StorageError.ScopeMismatch])
    val s = GraphLoadSuccess(
      A.run.runId,
      DeploymentEnvironment.Dev,
      RunScope.Full,
      None,
      Vector.empty,
      T1,
      PointerSnapshot.Absent,
      PointerSnapshot.Absent
    )
    assert(err(rig.ledger.recordLoaded(s).run).isInstanceOf[StorageError.ScopeMismatch])
    assert(rig.store.writeCount == 0)
    assert(err(rig.ledger.recordFailure(f.copy(
      environment = DeploymentEnvironment.Dev,
      runId = "not a run"
    )).run).isInstanceOf[StorageError.InvalidArgument])
  }

  // ------------------------------------------------------------------ the target's last attempt (Q2)

  private def last(rig: Rig): GraphLastAttempt =
    ok(rig.ledger.lastAttempt).getOrElse(fail("no last-attempt record"))

  private def known(p: RunPointer): PointerSnapshot =
    PointerSnapshot.Known(p.runId, p.generation, p.windows)

  private def lastItem(rig: Rig): DynamoItem =
    rig.items.find(_.str(RunLedger.SortKey).exists(_.startsWith("last-attempt#")))
      .getOrElse(fail("no last-attempt item"))

  test("Q2: a failed load is found from the target: the pointer names A, the last attempt says B") {
    val rig = new Rig()
    val t = small()
    val ra = ok(rig.loader(A, t).load(A.run.outputRoot).result)
    val afterA = last(rig)
    assert(afterA.outcome == GraphLastAttempt.Loaded && afterA.attemptRunId == A.run.runId)
    assert(afterA.pointerBefore == PointerSnapshot.Absent)
    assert(afterA.pointerAfter == known(ra.pointer) && ra.pointer.generation == 1L)
    assert(afterA.failedStep.isEmpty && afterA.errorClass.isEmpty && afterA.version == 1)

    val spy = new Spy(t)
    spy.failUpsertAt = Some(3)
    err(rig.loader(B, spy).load(B.run.outputRoot).result)
    // someone looks at the graph: the pointer names A ...
    val current = ok(t.currentPointer).getOrElse(fail("no pointer"))
    assert(current.runId == A.run.runId)
    // ... and the target's own record says that a later attempt, for B, failed
    val f = last(rig)
    assert(f.outcome == GraphLastAttempt.Failed && f.attemptRunId == B.run.runId && f.version == 2)
    assert(f.failedStep.exists(_.startsWith("upsert-batch-3-of-")), f.failedStep.toString)
    assert(f.errorClass.contains("IntegrityFailure") && f.at == T1.toString)
    assert(f.pointerBefore == known(ra.pointer) && f.pointerAfter == known(current))
    assert(f.environment == DeploymentEnvironment.Dev && f.runScope == RunScope.Bounded)
    // the per-run records are as before: A is LOADED, B is FAILED
    assert(rig.status(A).exists(_.status == GraphLoadRecord.Loaded))
    assert(rig.status(B).exists(_.status == GraphLoadRecord.Failed))
  }

  test("Q2: a lost pointer race is recorded with the pointer as the other load left it") {
    val rig = new Rig()
    val t = new InMemoryGraphTarget()
    val ra = ok(rig.loader(A, t).load(A.run.outputRoot).result)
    val racer =
      ok(RunPointer.of(
        "run:v1:" + "c" * 32,
        ra.pointer.windows,
        ra.pointer.generation + 1,
        "token-racer-2"
      ))
    val spy = new Spy(t)
    spy.beforeAdvance = () => assert(t.advancePointer(Dev, Some(ra.pointer), racer).isRight)
    val attempt = rig.loader(B, spy).load(B.run.outputRoot)
    assert(err(attempt.result).isInstanceOf[StorageError.StaleState])
    val l = last(rig)
    assert(l.failedStep.contains("advance-pointer") && l.errorClass.contains("StaleState"))
    assert(l.pointerBefore == known(ra.pointer), "the pointer the load had read: generation 1")
    assert(l.pointerAfter == known(racer), "the pointer as the other load left it: generation 2")
  }

  test("Q2: a later success replaces the record, with the pointer before and after") {
    var now = T1
    val rig = new Rig(() => now)
    val t = small()
    val ra = ok(rig.loader(A, t).load(A.run.outputRoot).result)
    val spy = new Spy(t)
    spy.failUpsertAt = Some(4)
    err(rig.loader(B, spy).load(B.run.outputRoot).result)
    assert(last(rig).outcome == GraphLastAttempt.Failed)
    now = T2
    val rb = ok(rig.loader(B, t).load(B.run.outputRoot).result)
    val l = last(rig)
    assert(l.outcome == GraphLastAttempt.Loaded && l.attemptRunId == B.run.runId)
    assert(l.version == 3 && l.at == T2.toString && l.failedStep.isEmpty && l.errorClass.isEmpty)
    assert(l.pointerBefore == known(ra.pointer) && l.pointerAfter == known(rb.pointer))
    assert(rb.pointer.generation == ra.pointer.generation + 1)
  }

  test("Q2: an unreadable pointer after a failure is recorded as unknown, never guessed") {
    val rig = new Rig()
    val t = small()
    val ra = ok(rig.loader(A, t).load(A.run.outputRoot).result)
    val blind = new GraphTarget:
      private var broken = false
      def limits = t.limits
      def recordedScope = t.recordedScope
      def claimScope(s: GraphScope) = t.claimScope(s)
      def inventory = t.inventory
      def upsert(s: GraphScope, b: GraphWriteBatch) =
        broken = true
        Left(StorageError.IntegrityFailure("injected fault"))
      def currentPointer =
        if broken then Left(StorageError.IntegrityFailure("pointer read fault"))
        else t.currentPointer
      def advancePointer(s: GraphScope, e: Option[RunPointer], n: RunPointer) =
        t.advancePointer(s, e, n)
    err(rig.loader(B, blind).load(B.run.outputRoot).result)
    val l = last(rig)
    assert(l.pointerBefore == known(ra.pointer) && l.pointerAfter == PointerSnapshot.Unknown)
  }

  test("Q2: recording the same attempt again is a no-op, and a lost acknowledgement counts once") {
    val rig = new Rig()
    ok(LedgerScope.verifyOrClaim(rig.store, rig.layout))
    val f = GraphLoadFailure(
      A.run.runId,
      DeploymentEnvironment.Dev,
      RunScope.Bounded,
      "upsert-batch-2-of-9",
      StorageError.IntegrityFailure("x"),
      None,
      Vector.empty,
      T1,
      PointerSnapshot.Absent,
      PointerSnapshot.Absent
    )
    // the put whose acknowledgement is lost (the run item's put is the first applied write)
    rig.store.injectLostAcknowledgements(2)
    assert(rig.ledger.recordFailure(f).lastAttempt == Right(LedgerWrite.Created))
    assert(last(rig).version == 1)
    // the very same attempt again changes nothing in the target's record
    val before = lastItem(rig)
    assert(rig.ledger.recordFailure(f).lastAttempt == Right(LedgerWrite.Unchanged))
    assert(lastItem(rig) == before)
    // a different attempt updates it, with a lost acknowledgement counted once
    rig.store.injectLostAcknowledgements(2)
    val g = f.copy(at = T2, failedStep = "advance-pointer")
    assert(rig.ledger.recordFailure(g).lastAttempt == Right(LedgerWrite.Updated))
    val l = last(rig)
    assert(l.version == 2 && l.at == T2.toString && l.failedStep.contains("advance-pointer"))
    // an older, different event is still a replacement: the record is the latest recorded call
    assert(rig.ledger.recordFailure(f).lastAttempt == Right(LedgerWrite.Updated))
    assert(last(rig).version == 3)
  }

  test("Q2: a racing writer is re-read; the last-attempt write gives up with StaleState") {
    val rig = new Rig()
    val f = GraphLoadFailure(
      A.run.runId,
      DeploymentEnvironment.Dev,
      RunScope.Bounded,
      "advance-pointer",
      StorageError.StaleState("w", "a", "b"),
      None,
      Vector.empty,
      T1,
      PointerSnapshot.Absent,
      PointerSnapshot.Absent
    )
    assert(rig.ledger.recordFailure(f).lastAttempt == Right(LedgerWrite.Created))
    val frozen = rig.store.get(
      rig.table,
      ItemKey(
        RunLedger.TargetPartition,
        Some(GraphLastAttempt.sortKey(Dev.environment, Dev.runScope))
      )
    )
    val staleReads = new DynamoStore:
      def limits = rig.store.limits
      def put(t: TableDef, i: DynamoItem, c: Condition) = rig.store.put(t, i, c)
      def get(t: TableDef, k: ItemKey) =
        if k.sort.exists(_.startsWith("last-attempt#")) then frozen else rig.store.get(t, k)
      def update(t: TableDef, k: ItemKey, s: Map[String, AttrValue], c: Condition) =
        rig.store.update(t, k, s, c)
      def query(t: TableDef, p: String, s: Option[SortCondition], n: Int, a: Option[ItemKey]) =
        rig.store.query(t, p, s, n, a)
    // bump the real item so the frozen read is stale
    assert(rig.ledger.recordFailure(f.copy(at = T2)).lastAttempt == Right(LedgerWrite.Updated))
    val racing = new DynamoGraphLoadLedger(staleReads, rig.layout, RetryPolicy.NoWait)
    err(racing.recordFailure(f.copy(at = T3)).lastAttempt) match
      case e: StorageError.StaleState => assert(e.message.contains("3 times"), e.message)
      case other => fail(s"expected StaleState, got $other")
    assert(last(rig).version == 2 && last(rig).at == T2.toString, "nothing was lost")
  }

  /** Refuses every write to the target's last-attempt item and nothing else. */
  private final class RefuseLastAttempt(inner: InMemoryDynamoStore) extends DynamoStore:
    private def isLast(sort: Option[String]) = sort.exists(_.startsWith("last-attempt#"))
    def limits = inner.limits
    def put(t: TableDef, i: DynamoItem, c: Condition) =
      if isLast(i.str(RunLedger.SortKey)) then Left(StorageError.Transient("injected fault"))
      else inner.put(t, i, c)
    def get(t: TableDef, k: ItemKey) = inner.get(t, k)
    def update(t: TableDef, k: ItemKey, s: Map[String, AttrValue], c: Condition) =
      if isLast(k.sort) then Left(StorageError.Transient("injected fault"))
      else inner.update(t, k, s, c)
    def query(t: TableDef, p: String, s: Option[SortCondition], n: Int, a: Option[ItemKey]) =
      inner.query(t, p, s, n, a)

  test("Q2: a ledger failure on the target's record never masks the load result") {
    val rig = new Rig()
    val ledger =
      new DynamoGraphLoadLedger(new RefuseLastAttempt(rig.store), rig.layout, RetryPolicy.NoWait)
    // a success stays a success, and the outcome says the record failed
    val t = small()
    val good = rig.loader(A, t, ledger).load(A.run.outputRoot)
    assert(good.result.isRight)
    good.ledger match
      case LedgerOutcome.Failed(e) => assert(e.transient, e.toString)
      case other => fail(s"expected a ledger failure, got $other")
    // the per-run item was still written, and the target's record was not
    assert(rig.status(A).exists(_.status == GraphLoadRecord.Loaded))
    assert(ok(rig.ledger.lastAttempt).isEmpty)
    // a failed load returns its own error unchanged
    val spy = new Spy(t)
    spy.failUpsertAt = Some(2)
    val bad = rig.loader(B, spy, ledger).load(B.run.outputRoot)
    assert(err(bad.result) == StorageError.IntegrityFailure("injected fault"))
    assert(bad.ledger.isInstanceOf[LedgerOutcome.Failed])
    assert(rig.status(B).exists(_.status == GraphLoadRecord.Failed))
  }

  test("Q2: a refusal before any data write leaves the target's record as it was") {
    val rig = new Rig()
    ok(rig.loader(A, new InMemoryGraphTarget()).load(A.run.outputRoot).result)
    val before = lastItem(rig)
    val noMarker = neptuneRun(withMarker = false)
    val refused = rig.loader(noMarker, new InMemoryGraphTarget()).load(noMarker.run.outputRoot)
    assert(refused.result.isLeft && refused.ledger.isInstanceOf[LedgerOutcome.NotRecorded])
    assert(lastItem(rig) == before)
  }

  test("Q2: the item is keyed by the target, additive, without a TTL, and reads back strictly") {
    val rig = new Rig()
    val spy = new Spy(small())
    spy.failUpsertAt = Some(2)
    err(rig.loader(A, spy).load(A.run.outputRoot).result)
    val item = lastItem(rig)
    assert(item.str(RunLedger.PartitionKey).contains(RunLedger.TargetPartition))
    assert(item.str(RunLedger.SortKey).contains("last-attempt#neptune#dev#bounded"))
    assert(GraphLastAttempt.sortKey(
      Dev.environment,
      Dev.runScope
    ) == "last-attempt#neptune#dev#bounded")
    assert(item.attributes.keys.forall(k =>
      !k.toLowerCase.contains("ttl") && !k.contains("expire")
    ))
    // one record per target, next to the run item and the scope item; the run record is untouched
    assert(rig.items.size == 3 && ok(RunLedger.get(rig.store, rig.layout, A.run.runId)).isEmpty)
    assert(GraphLastAttempt.fromItem(item).map(_.toItem) == Right(item))

    def edited(edit: Map[String, AttrValue] => Map[String, AttrValue]) =
      GraphLastAttempt.fromItem(DynamoItem(edit(item.attributes)))
    import AttrValue.{NullValue, S}
    assert(edited(_ + ("ttl" -> AttrValue.n(1))).isLeft)
    assert(edited(_ - "outcome").isLeft)
    assert(edited(_ + ("outcome" -> S("DONE"))).isLeft)
    assert(edited(_ + ("failedStep" -> NullValue)).isLeft, "FAILED needs a step")
    assert(edited(_ + ("attemptRunId" -> S("not a run"))).isLeft)
    assert(edited(_ + ("recordVersion" -> S("v0"))).isLeft)
    assert(edited(_ + (RunLedger.SortKey -> S("last-attempt#neptune#dev#full"))).isLeft)
    assert(edited(_ + (RunLedger.PartitionKey -> S("some-run"))).isLeft)
    assert(edited(_ + ("pointerAfterState" -> S("maybe"))).isLeft)
    assert(edited(_ + ("pointerBeforeRunId" -> S(A.run.runId))).isLeft, "none must keep null parts")
    assert(edited(_ + ("pointerAfterState" -> S("present"))).isLeft, "present needs its parts")
    assert(edited(_ - "pointerAfterWindows").isLeft)
    // a LOADED record carries no failure
    val okRig = new Rig()
    ok(okRig.loader(A, new InMemoryGraphTarget()).load(A.run.outputRoot).result)
    val loaded = lastItem(okRig)
    assert(GraphLastAttempt.fromItem(loaded).isRight)
    assert(
      GraphLastAttempt.fromItem(
        DynamoItem(loaded.attributes + ("failedStep" -> S("advance-pointer")))
      ).isLeft
    )
    val present = lastItem(okRig).attributes
    assert(
      GraphLastAttempt.fromItem(
        DynamoItem(present + ("pointerAfterGeneration" -> AttrValue.n(0)))
      ).isLeft
    )
  }

  test("n3: a pointer snapshot is read strictly: generation bounds and window keys") {
    val okRig = new Rig()
    ok(okRig.loader(A, new InMemoryGraphTarget()).load(A.run.outputRoot).result)
    val base = lastItem(okRig).attributes
    import AttrValue.{L, S}
    def withAfter(
        generation: AttrValue = base("pointerAfterGeneration"),
        windows: AttrValue = base("pointerAfterWindows")
    ) =
      GraphLastAttempt.fromItem(
        DynamoItem(
          base + ("pointerAfterGeneration" -> generation) + ("pointerAfterWindows" -> windows)
        )
      )
    def refused(r: Either[StorageError, GraphLastAttempt], part: String) =
      r.left.toOption match
        case Some(StorageError.Invalid(_, problems)) =>
          assert(problems.exists(_.contains(part)), problems.toString)
        case other => fail(s"expected a refusal naming $part, got $other")
    assert(withAfter().isRight, "control: the unedited record reads back")
    // generation: the same bounds as RunPointer
    val max = PointerBounds.MaxGeneration
    assert(max == RunPointer.MaxGeneration)
    assert(withAfter(generation = AttrValue.n(max)).isRight)
    refused(withAfter(generation = AttrValue.n(max + 1)), "pointerAfterGeneration")
    refused(withAfter(generation = AttrValue.n(Long.MaxValue)), "pointerAfterGeneration")
    refused(withAfter(generation = AttrValue.n(0)), "pointerAfterGeneration")
    // window keys: valid, sorted, unique, bounded
    def ws(keys: String*) = L(keys.toVector.map(S(_)))
    assert(withAfter(windows = ws("2010-2014", "2015-2019")).isRight)
    assert(withAfter(windows = ws()).isRight)
    refused(withAfter(windows = ws("2015-2019", "2010-2014")), "sorted")
    refused(withAfter(windows = ws("2010-2014", "2010-2014")), "sorted")
    refused(withAfter(windows = ws("nonsense")), "not a window key")
    refused(withAfter(windows = ws("2014-2010")), "not a window key")
    refused(withAfter(windows = ws("2010-2014 ")), "not a window key")
    val tooMany = (1 to PointerBounds.MaxWindows + 1).map(i => s"${2000 + i}-${2000 + i}")
    refused(withAfter(windows = ws(tooMany*)), "over the limit")
    assert(PointerBounds.MaxWindows == GraphDecodeLimits.MaxMetricWindows)
    assert(PointerBounds.MaxWindows == RunPointer.MaxWindows)
  }

  test("n3: a throwing clock is a ledger fault and never replaces the load result") {
    val rig = new Rig(() => throw new IllegalStateException("clock broke"))
    val t = small()
    // a success stays a success; the outcome says the ledger could not be written
    val good = rig.loader(A, t).load(A.run.outputRoot)
    assert(good.result.isRight, good.result.toString)
    good.ledger match
      case LedgerOutcome.Failed(e) => assert(e.message.contains("IllegalStateException"), e.message)
      case other => fail(s"expected a ledger failure, got $other")
    assert(ok(good.result).ledger == good.ledger)
    assert(rig.items.isEmpty, "no ledger record was written")
    // a failed load returns its own error unchanged
    val spy = new Spy(t)
    spy.failUpsertAt = Some(2)
    val bad = rig.loader(B, spy).load(B.run.outputRoot)
    assert(err(bad.result) == StorageError.IntegrityFailure("injected fault"))
    assert(bad.ledger.isInstanceOf[LedgerOutcome.Failed])
    assert(rig.items.isEmpty)
  }

  test("Q2: no last-attempt record exists before the first recorded attempt") {
    val rig = new Rig()
    assert(ok(rig.ledger.lastAttempt).isEmpty)
    // the ledger refuses a record for another environment or scope, with no write
    val f = GraphLoadSuccess(
      A.run.runId,
      DeploymentEnvironment.Dev,
      RunScope.Full,
      None,
      Vector.empty,
      T1,
      PointerSnapshot.Absent,
      PointerSnapshot.Absent
    )
    assert(err(rig.ledger.recordLoaded(f).lastAttempt).isInstanceOf[StorageError.ScopeMismatch])
    assert(rig.store.writeCount == 0)
  }

  // ------------------------------------------------------------------ D-35 m-1: lost advance acks

  /** Applies every advance, then loses the acknowledgement (always Transient); `applies = false`
    * loses the call before it does anything. After the advance, `currentPointer` can be broken.
    */
  private final class LossyAdvance(
      t: InMemoryGraphTarget,
      applies: Boolean,
      readBackFails: Boolean = false
  ) extends GraphTarget:
    private var advanced = false
    def limits = t.limits
    def recordedScope = t.recordedScope
    def claimScope(s: GraphScope) = t.claimScope(s)
    def inventory = t.inventory
    def upsert(s: GraphScope, b: GraphWriteBatch) = t.upsert(s, b)
    def currentPointer =
      if advanced && readBackFails then Left(StorageError.IntegrityFailure("pointer read fault"))
      else t.currentPointer
    def advancePointer(s: GraphScope, e: Option[RunPointer], n: RunPointer) =
      advanced = true
      if applies then t.advancePointer(s, e, n)
      Left(StorageError.Transient("acknowledgement lost"))

  test("m-1: an advance that applied but lost every acknowledgement is a success, LOADED") {
    val rig = new Rig()
    val t = new InMemoryGraphTarget()
    val ra = ok(rig.loader(A, t).load(A.run.outputRoot).result)
    val attempt = rig.loader(B, new LossyAdvance(t, applies = true)).load(B.run.outputRoot)
    val rb = ok(attempt.result)
    assert(rb.pointerStep == PointerStep.AlreadyCurrent)
    assert(rb.pointer.runId == B.run.runId && rb.pointer.generation == ra.pointer.generation + 1)
    assert(
      attempt.ledger ==
        LedgerOutcome.Recorded(GraphLoadRecord.Loaded, LedgerWrite.Created, LedgerWrite.Updated)
    )
    assert(t.currentPointer == Right(Some(rb.pointer)), "the pointer is this load's own")
    val rec = rig.status(B).getOrElse(fail("no ledger record"))
    assert(rec.status == GraphLoadRecord.Loaded && rec.lastFailure.isEmpty)
    val l = last(rig)
    assert(l.outcome == GraphLastAttempt.Loaded && l.attemptRunId == B.run.runId)
    assert(l.failedStep.isEmpty && l.errorClass.isEmpty)
    assert(l.pointerBefore == known(ra.pointer) && l.pointerAfter == known(rb.pointer))
    // readers are served B
    val served = openPort(executorOver(t)).researcher(ResearcherLookup(R1))
    assert(served.exists(_.isDefined), served.toString)
    assert(t.node(R1).get.properties("prov_runId").cell == B.run.runId)
  }

  test("m-1: an advance that was lost and not applied is still a recorded failure") {
    val rig = new Rig()
    val t = new InMemoryGraphTarget()
    val ra = ok(rig.loader(A, t).load(A.run.outputRoot).result)
    val attempt = rig.loader(B, new LossyAdvance(t, applies = false)).load(B.run.outputRoot)
    assert(err(attempt.result).isInstanceOf[StorageError.Transient])
    assert(
      attempt.ledger ==
        LedgerOutcome.Recorded(GraphLoadRecord.Failed, LedgerWrite.Created, LedgerWrite.Updated)
    )
    assert(t.currentPointer == Right(Some(ra.pointer)), "the pointer stayed on A")
    val l = last(rig)
    assert(l.outcome == GraphLastAttempt.Failed && l.failedStep.contains("advance-pointer"))
    assert(l.pointerBefore == known(ra.pointer) && l.pointerAfter == known(ra.pointer))
  }

  test("m-1: a failed read-back keeps the failure, with the pointer after it Unknown") {
    val rig = new Rig()
    val t = new InMemoryGraphTarget()
    val ra = ok(rig.loader(A, t).load(A.run.outputRoot).result)
    val target = new LossyAdvance(t, applies = true, readBackFails = true)
    val attempt = rig.loader(B, target).load(B.run.outputRoot)
    assert(err(attempt.result).isInstanceOf[StorageError.Transient])
    assert(
      attempt.ledger ==
        LedgerOutcome.Recorded(GraphLoadRecord.Failed, LedgerWrite.Created, LedgerWrite.Updated)
    )
    val l = last(rig)
    assert(l.outcome == GraphLastAttempt.Failed && l.failedStep.contains("advance-pointer"))
    assert(l.pointerBefore == known(ra.pointer) && l.pointerAfter == PointerSnapshot.Unknown)
  }

  test("a malformed or extended status item is refused when read") {
    val good = GraphLoadRecord(
      A.run.runId,
      "neptune",
      GraphLoadRecord.Loaded,
      DeploymentEnvironment.Dev,
      RunScope.Bounded,
      1,
      0,
      None,
      Some(T1.toString)
    ).toItem
    assert(GraphLoadRecord.fromItem(good).isRight)
    val extra = DynamoItem(good.attributes + ("ttl" -> AttrValue.n(1)))
    assert(GraphLoadRecord.fromItem(extra).isLeft)
    val noLoadedAt = DynamoItem(good.attributes - "lastLoadedAt")
    assert(GraphLoadRecord.fromItem(noLoadedAt).isLeft)
    val badStatus = DynamoItem(good.attributes + ("status" -> AttrValue.S("DONE")))
    assert(GraphLoadRecord.fromItem(badStatus).isLeft)
    val countWithoutFailure = DynamoItem(good.attributes + ("failureCount" -> AttrValue.n(2)))
    assert(GraphLoadRecord.fromItem(countWithoutFailure).isLeft)
  }
