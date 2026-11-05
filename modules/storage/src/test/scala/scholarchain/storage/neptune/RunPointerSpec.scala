package scholarchain.storage.neptune

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.StorageError

/** The current-run pointer value (D-32 item 1, D-34 item 2): validation, windows, generations and
  * tokens. Its compare-and-set on the write port (the generation-based advance, the idempotent
  * rerun, refusals that change nothing, the ABA case, and the bounded retry) is the reusable
  * `GraphTargetContract`, run by `InMemoryGraphTargetContractSpec`. How the loader and the read
  * port use it is in `NeptuneRunPointerLoadSpec` and `RunPointerReadSpec`.
  */
class RunPointerSpec extends AnyFunSuite:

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
