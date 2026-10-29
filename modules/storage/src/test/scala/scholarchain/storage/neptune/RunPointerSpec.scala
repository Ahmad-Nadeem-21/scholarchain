package scholarchain.storage.neptune

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.RunScope
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy

/** The current-run pointer and its compare-and-set on the write port (D-32 item 1, D-34 item 2):
  * validation, the generation-based advance, the idempotent rerun, refusals that change nothing,
  * the ABA case, and the bounded retry. How the loader and the read port use it is in
  * `NeptuneRunPointerLoadSpec` and `RunPointerReadSpec`.
  */
class RunPointerSpec extends AnyFunSuite:

  private val Dev = GraphScope(DeploymentEnvironment.Dev, RunScope.Bounded)
  private val RunA = "run:v1:" + "a" * 32
  private val RunB = "run:v1:" + "b" * 32
  private val RunC = "run:v1:" + "c" * 32
  private val Hostile = 0x202e.toChar.toString

  private def token(run: String, generation: Long): String =
    s"token-$generation-${run.takeRight(4)}"

  /** A pointer of `run` at `generation`, with a token that differs per (run, generation). */
  private def pointer(run: String, generation: Long, windows: String*): RunPointer =
    RunPointer.of(run, windows.toVector, generation, token(run, generation))
      .fold(e => fail(e.message), identity)

  // the history used below: A (generation 1), then B (2), then C (3)
  private val A = pointer(RunA, 1, "2010-2014")
  private val B = pointer(RunB, 2, "2010-2014", "2015-2019")
  private val C = pointer(RunC, 3)

  private def claimed(): InMemoryGraphTarget =
    val t = new InMemoryGraphTarget()
    assert(t.claimScope(Dev).isRight)
    t

  private def stale(r: Either[StorageError, PointerStep]): StorageError.StaleState = r match
    case Left(e: StorageError.StaleState) => e
    case other => fail(s"expected StaleState, got $other")

  // ------------------------------------------------------------------ the value

  test("a pointer holds a valid run ID and a sorted window set of at most 32 windows") {
    assert(A.runId == RunA && A.windows == Vector("2010-2014"))
    assert(B.windows == Vector("2010-2014", "2015-2019"))
    assert(C.windows.isEmpty, "a run with no window is a valid pointer that serves none")
    assert(B.windowsJson == """["2010-2014","2015-2019"]""")
    assert(RunPointer.MaxWindows == GraphDecodeLimits.MaxMetricWindows)
    val wide = (0 until 32).map(i => s"${3000 + i}-${3000 + i}").toVector
    assert(RunPointer.of(RunA, wide, 1L, "token-wide-1").isRight)
  }

  test("a malformed pointer cannot be made: run ID, window keys, order, duplicates, size") {
    def refused(run: String, windows: Vector[String], needle: String): Unit =
      val r = RunPointer.of(run, windows, 1L, "token-1234")
      r match
        case Left(StorageError.Invalid(what, ps)) =>
          assert(ps.exists(_.contains(needle)), ps.toString)
          assert(r.left.exists(_.message.forall(c => c >= 0x20 && c <= 0x7e)))
        case other => fail(s"$run $windows: expected Invalid, got $other")
    refused("", Vector.empty, "is not a run ID")
    refused(null, Vector.empty, "is not a run ID")
    refused("run:v1:short", Vector.empty, "is not a run ID")
    refused("x" + RunA, Vector.empty, "is not a run ID")
    refused(RunA, Vector("2010"), "is not a window key")
    refused(RunA, Vector("2010-2014 "), "is not a window key")
    refused(RunA, Vector("2014-2010"), "is not a window key")
    refused(RunA, Vector("abcd-efgh"), "is not a window key")
    refused(RunA, Vector("2010-2014", null), "is not a window key")
    refused(RunA, Vector("2015-2019", "2010-2014"), "sorted and without duplicates")
    refused(RunA, Vector("2010-2014", "2010-2014"), "sorted and without duplicates")
    refused(
      RunA,
      (0 until 33).map(i => s"${3000 + i}-${3000 + i}").toVector,
      "over the limit of 32"
    )
    // hostile text never reaches the message unescaped
    refused(RunA, Vector("20" + Hostile + "10"), "is not a window key")
  }

  test("the generation and the load token are validated, and the generation grows by one") {
    def refused(generation: Long, tokenText: String, needle: String): Unit =
      RunPointer.of(RunA, Vector.empty, generation, tokenText) match
        case Left(StorageError.Invalid(_, ps)) => assert(ps.exists(_.contains(needle)), ps.toString)
        case other => fail(s"$generation $tokenText: expected Invalid, got $other")
    refused(0L, "token-1234", "generation 0")
    refused(-5L, "token-1234", "generation -5")
    refused(RunPointer.MaxGeneration + 1, "token-1234", "generation")
    refused(1L, null, "loadToken")
    refused(1L, "", "loadToken")
    refused(1L, "short", "loadToken")
    refused(1L, "has space in it", "loadToken")
    refused(1L, "x" * 65, "loadToken")
    refused(1L, "token" + Hostile + "1234", "loadToken")
    assert(RunPointer.of(RunA, Vector.empty, RunPointer.MaxGeneration, "token-1234").isRight)
    // next: generation + 1, or 1 for a graph without a pointer
    assert(RunPointer.next(None, RunA, Vector.empty, "token-1234").exists(_.generation == 1L))
    assert(RunPointer.next(Some(B), RunC, Vector.empty, "token-1234").exists(_.generation == 3L))
    val top = RunPointer.of(RunA, Vector.empty, RunPointer.MaxGeneration, "token-1234").toOption
    assert(
      RunPointer.next(top, RunB, Vector.empty, "token-5678").isLeft,
      "the counter stops at its maximum"
    )
    // fresh tokens are valid and differ
    val t1 = RunPointer.freshToken()
    assert(RunPointer.of(RunA, Vector.empty, 1L, t1).isRight && t1 != RunPointer.freshToken())
  }

  test("a pointer serves exactly the windows it holds") {
    import scholarchain.core.model.YearWindow
    assert(B.serves(YearWindow(2010, 2014)) && B.serves(YearWindow(2015, 2019)))
    assert(!B.serves(YearWindow(2010, 2019)) && !C.serves(YearWindow(2010, 2014)))
  }

  // ------------------------------------------------------------------ compare-and-set

  test(
    "a target with no pointer reads None; the first advance expects None and stores generation 1"
  ) {
    val t = claimed()
    assert(t.currentPointer == Right(None))
    assert(t.advancePointer(Dev, None, A) == Right(PointerStep.Advanced))
    assert(t.currentPointer == Right(Some(A)))
  }

  test("an advance succeeds only when the stored generation is the expected one") {
    val t = claimed()
    assert(t.advancePointer(Dev, None, A).isRight)
    assert(t.advancePointer(Dev, Some(A), B) == Right(PointerStep.Advanced))
    assert(t.currentPointer == Right(Some(B)))
  }

  test("the next pointer must be exactly one generation above the expected one") {
    val t = claimed()
    val skipped = pointer(RunB, 5, "2010-2014")
    val first = t.advancePointer(Dev, None, skipped)
    assert(first.left.exists(_.isInstanceOf[StorageError.InvalidArgument]), first.toString)
    assert(t.currentPointer == Right(None))
    assert(t.advancePointer(Dev, None, A).isRight)
    val same = t.advancePointer(Dev, Some(A), pointer(RunB, 1, "2010-2014"))
    assert(same.left.exists(_.isInstanceOf[StorageError.InvalidArgument]), same.toString)
    assert(t.currentPointer == Right(Some(A)))
  }

  test("a stale expected value is a typed conflict and changes nothing (no overwrite)") {
    val t = claimed()
    assert(t.advancePointer(Dev, None, A).isRight)
    // another loader already moved A to B; this one still thinks the pointer is A
    assert(t.advancePointer(Dev, Some(A), B).isRight)
    val e = stale(t.advancePointer(Dev, Some(A), pointer(RunC, 2)))
    assert(e.where == "neptune run pointer" && e.expected == A.describe && e.actual == B.describe)
    assert(e.message.forall(c => c >= 0x20 && c <= 0x7e), e.message)
    assert(t.currentPointer == Right(Some(B)), "the racing pointer is intact")
    // expecting None when a pointer exists
    val none = stale(t.advancePointer(Dev, None, pointer(RunC, 1)))
    assert(none.expected == "no pointer" && none.actual == B.describe)
    // expecting a pointer when there is none
    val fresh = claimed()
    val missing = stale(fresh.advancePointer(Dev, Some(A), B))
    assert(missing.expected == A.describe && missing.actual == "no pointer")
    assert(fresh.currentPointer == Right(None))
  }

  test(
    "ABA: X reads A (g), Y moves A to B, W moves B to A (g+2); X's advance fails, A (g+2) stays"
  ) {
    val t = claimed()
    val a1 = pointer(RunA, 1, "2010-2014")
    assert(t.advancePointer(Dev, None, a1).isRight)
    // X reads the pointer: run A, generation 1. It is about to load run C.
    val xRead = t.currentPointer.toOption.flatten
    assert(xRead.contains(a1))
    // Y moves A to B, then W reloads A and moves B to A. The pointer names run A again, with the
    // same run ID and window set as when X read it, but it is another pointer: generation 3.
    val b2 = pointer(RunB, 2, "2010-2014")
    val a3 = RunPointer.of(RunA, Vector("2010-2014"), 3L, "token-w-0003").fold(
      e => fail(e.message),
      identity
    )
    assert(t.advancePointer(Dev, Some(a1), b2) == Right(PointerStep.Advanced))
    assert(t.advancePointer(Dev, Some(b2), a3) == Right(PointerStep.Advanced))
    assert(a3.runId == a1.runId && a3.windows == a1.windows && a3 != a1)
    // X's compare-and-set still expects the pointer it read (A, generation 1)
    val xNext = pointer(RunC, 2, "2010-2014")
    val e = stale(t.advancePointer(Dev, xRead, xNext))
    assert(e.expected == a1.describe && e.actual == a3.describe, e.message)
    assert(t.currentPointer == Right(Some(a3)), "the pointer is still (A, generation 3)")
  }

  test("an advance to the pointer that is already stored is a no-op, whatever was expected") {
    val t = claimed()
    assert(t.advancePointer(Dev, None, A).isRight)
    // the rerun of a run that is already current re-asserts the pointer it read
    assert(t.advancePointer(Dev, Some(A), A) == Right(PointerStep.AlreadyCurrent))
    // a retry after a lost acknowledgement: the first attempt applied, the retry still expects A
    assert(t.advancePointer(Dev, Some(A), B).isRight)
    assert(t.advancePointer(Dev, Some(A), B) == Right(PointerStep.AlreadyCurrent))
    assert(t.currentPointer == Right(Some(B)))
  }

  test("a lost-acknowledgement retry is recognised by generation AND load token, never by run ID") {
    val t = claimed()
    assert(t.advancePointer(Dev, None, A).isRight)
    // a DIFFERENT load of the same run and windows (another token) is not "already current"
    val sameRunOtherLoad = RunPointer.of(RunB, B.windows, 2L, "token-other-load").toOption.get
    assert(t.advancePointer(Dev, Some(A), B).isRight)
    val r = stale(t.advancePointer(Dev, Some(A), sameRunOtherLoad))
    assert(r.actual == B.describe)
    assert(t.currentPointer == Right(Some(B)), "the first load's pointer is intact")
    // re-asserting a pointer that is no longer the stored one is a conflict, not a no-op
    val reassert = stale(t.advancePointer(Dev, Some(A), A))
    assert(reassert.actual == B.describe)
  }

  test("an advance is refused with no effect when the scope is absent or different") {
    val unclaimed = new InMemoryGraphTarget()
    assert(unclaimed.advancePointer(
      Dev,
      None,
      A
    ).left.exists(_.isInstanceOf[StorageError.TargetNotClaimed]))
    assert(unclaimed.currentPointer == Right(None))
    val t = claimed()
    val other = GraphScope(DeploymentEnvironment.Dev, RunScope.Full)
    assert(t.advancePointer(other, None, A).left.exists(_.isInstanceOf[StorageError.ScopeMismatch]))
    assert(t.currentPointer == Right(None))
  }

  test("a transient fault changes nothing, and the pointer is moved by no other method") {
    val t = claimed()
    t.failNext(1)
    assert(t.advancePointer(Dev, None, A).left.exists(_.transient))
    assert(t.currentPointer == Right(None))
    // claimScope, upsert and inventory leave the pointer alone
    assert(t.advancePointer(Dev, None, A).isRight)
    assert(t.claimScope(Dev) == Right(GraphClaim.Verified))
    assert(t.upsert(Dev, GraphWriteBatch(Vector.empty, Vector.empty)).isRight)
    assert(t.inventory.isRight)
    assert(t.currentPointer == Right(Some(A)))
  }

  test("calls are counted: a pointer call is a write call, a pointer read is a read") {
    val t = claimed()
    val writes = t.writeCalls
    val reads = t.readCalls
    t.advancePointer(Dev, None, A)
    t.advancePointer(Dev, None, pointer(RunB, 1, "2010-2014")) // refused, still a write call
    t.currentPointer
    assert(t.pointerCalls == 2 && t.writeCalls == writes + 2 && t.readCalls == reads + 1)
    assert(t.recordsChanged == 0L, "the pointer is not a record")
  }

  test("the write port can neither remove nor reset the pointer") {
    val names = classOf[GraphTarget].getMethods.map(_.getName.toLowerCase).toSet
    val bad =
      Set("delete", "remove", "clear", "truncate", "drop", "purge", "destroy", "wipe", "reset")
    assert(names.forall(n => !bad.exists(n.contains)), names.toString)
    assert(names.contains("advancepointer") && names.contains("currentpointer"))
  }

  // ------------------------------------------------------------------ bounded retry (law 7)

  test(
    "the retrying decorator retries a transient advance and reports a lost acknowledgement as such"
  ) {
    val inner = claimed()
    val retrying = new RetryingGraphTarget(inner, RetryPolicy.NoWait)
    inner.failNext(2)
    assert(retrying.advancePointer(Dev, None, A) == Right(PointerStep.Advanced))
    assert(retrying.retries == 2 && inner.pointerCalls == 3)
    // an acknowledgement lost after the write: the next attempt finds next already stored
    assert(retrying.advancePointer(Dev, None, A) == Right(PointerStep.AlreadyCurrent))
    // a conflict is final, never retried
    val before = retrying.retries
    assert(retrying.advancePointer(
      Dev,
      None,
      pointer(RunB, 1, "2010-2014")
    ).left.exists(_.isInstanceOf[StorageError.StaleState]))
    assert(retrying.retries == before)
    assert(inner.currentPointer == Right(Some(A)))
  }

  test("a fault that outlasts the bound is returned as Transient and the pointer is untouched") {
    val inner = claimed()
    val retrying = new RetryingGraphTarget(inner, RetryPolicy.NoWait)
    inner.failNext(100)
    val r = retrying.advancePointer(Dev, None, A)
    assert(r.left.exists(_.transient))
    assert(inner.pointerCalls == RetryPolicy.NoWait.maxAttempts && retrying.exhaustedCalls == 1)
    inner.failNext(0)
    assert(inner.currentPointer == Right(None))
  }
