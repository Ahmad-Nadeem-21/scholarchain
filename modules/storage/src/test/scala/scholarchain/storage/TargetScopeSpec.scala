package scholarchain.storage

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{Callable, CountDownLatch, Executors}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.RunScope
import scholarchain.storage.s3.*

/** How an S3 load target records its run scope (D-05) and refuses a different one. */
class TargetScopeSpec extends AnyFunSuite:
  import Fixtures.*

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def markerRef(l: KeyLayout): ObjectRef = ok(l.scopeMarker(StorageZone.Runs))

  test("the first load claims an unclaimed target and writes the marker once") {
    val t = targetStore()
    val l = layout(RunScope.Bounded)
    assert(ok(TargetScope.verifyOrClaim(t, l, StorageZone.Runs)) == TargetScope.Result.Claimed)
    val body = ok(t.get(markerRef(l), 4096)).get.text
    assert(body.contains("\"runScope\": \"bounded\"") && body.contains("\"environment\": \"dev\""))
    assert(body.contains(TargetScope.MarkerVersion))
    assert(t.writeCount == 1)
  }

  test("the same scope verifies on later loads and writes nothing more") {
    val t = targetStore()
    val l = layout(RunScope.Full)
    ok(TargetScope.verifyOrClaim(t, l, StorageZone.Runs))
    assert(ok(TargetScope.verifyOrClaim(t, l, StorageZone.Runs)) == TargetScope.Result.Verified)
    assert(t.writeCount == 1)
  }

  test("a bounded run is refused on a target claimed by full, and full on bounded") {
    List((RunScope.Full, RunScope.Bounded), (RunScope.Bounded, RunScope.Full)).foreach {
      (claimedBy, tryScope) =>
        val t = targetStore()
        ok(TargetScope.verifyOrClaim(t, layout(claimedBy), StorageZone.Runs))
        TargetScope.verifyOrClaim(t, layout(tryScope), StorageZone.Runs) match
          case Left(StorageError.ScopeMismatch(where, expected, recorded)) =>
            assert(expected == tryScope.wire && recorded == claimedBy.wire)
            assert(where.contains("runScope"))
          case other => fail(s"wrong result: $other")
        assert(TargetScope.verify(t, layout(tryScope), StorageZone.Runs).isLeft)
        assert(t.writeCount == 1, "a refusal must not write")
    }
  }

  test(
    "a different environment on the same bucket records separately; same environment is checked"
  ) {
    val t = targetStore()
    ok(TargetScope.verifyOrClaim(
      t,
      layout(RunScope.Bounded, DeploymentEnvironment.Dev),
      StorageZone.Runs
    ))
    // staging has its own marker key, so it may be claimed with another scope
    assert(
      TargetScope.verifyOrClaim(
        t,
        layout(RunScope.Full, DeploymentEnvironment.Staging),
        StorageZone.Runs
      )
        == Right(TargetScope.Result.Claimed)
    )
    // a dev marker copied to the staging key is refused: the environment inside it disagrees
    val dev = layout(RunScope.Bounded, DeploymentEnvironment.Dev)
    val staging = layout(RunScope.Bounded, DeploymentEnvironment.Staging)
    val u = targetStore()
    ok(TargetScope.verifyOrClaim(u, dev, StorageZone.Runs))
    val devBody = ok(u.get(markerRef(dev), 4096)).get.bytes
    ok(u.putIfAbsent(markerRef(staging), devBody, "application/json", Map.empty))
    TargetScope.verify(u, staging, StorageZone.Runs) match
      case Left(StorageError.ScopeMismatch(where, expected, recorded)) =>
        assert(where.contains("environment") && expected == "staging" && recorded == "dev")
      case other => fail(s"wrong result: $other")
  }

  test("verify (read-only) refuses an unclaimed target and never writes") {
    val t = targetStore()
    assert(
      TargetScope.verify(
        t,
        layout(),
        StorageZone.Runs
      ).left.exists(_.isInstanceOf[StorageError.TargetNotClaimed])
    )
    assert(t.writeCount == 0)
  }

  test(
    "a malformed, unknown-field or wrong-version marker is an Invalid error, never overwritten"
  ) {
    val bad = List(
      "not json",
      "{}",
      """{"markerVersion":"s3-target-scope-v1","environment":"dev","runScope":"both"}""",
      """{"markerVersion":"s3-target-scope-v0","environment":"dev","runScope":"bounded"}""",
      """{"markerVersion":"s3-target-scope-v1","environment":"dev","runScope":"bounded","extra":1}""",
      // D-12 m1: the environment must be a core deployment environment (dev or staging)
      """{"markerVersion":"s3-target-scope-v1","environment":"prod","runScope":"bounded"}""",
      """{"markerVersion":"s3-target-scope-v1","environment":"Dev","runScope":"bounded"}""",
      """{"markerVersion":"s3-target-scope-v1","environment":"","runScope":"bounded"}""",
      """{"markerVersion":"s3-target-scope-v1","environment":"dev ","runScope":"bounded"}"""
    )
    bad.foreach { text =>
      val t = targetStore()
      val l = layout()
      t.putIfAbsent(markerRef(l), text.getBytes(UTF_8), "application/json", Map.empty)
      val r = TargetScope.verifyOrClaim(t, l, StorageZone.Runs)
      assert(r.left.exists(_.isInstanceOf[StorageError.Invalid]), text)
      assert(ok(t.get(markerRef(l), 4096)).get.text == text, "the marker must not be replaced")
      assert(t.writeCount == 1)
    }
  }

  test("D-12 m1: an unknown marker environment is named in the Invalid message") {
    val t = targetStore()
    val l = layout()
    val text =
      """{"markerVersion":"s3-target-scope-v1","environment":"prod","runScope":"bounded"}"""
    t.putIfAbsent(markerRef(l), text.getBytes(UTF_8), "application/json", Map.empty)
    TargetScope.verifyOrClaim(t, l, StorageZone.Runs) match
      case Left(StorageError.Invalid(_, ps)) =>
        assert(ps.exists(p => p.contains("environment") && p.contains("\"prod\"")), ps.toString)
      case other => fail(s"wrong result: $other")
    assert(ok(t.get(markerRef(l), 4096)).get.text == text)
  }

  test("two loaders claiming at once with different scopes: one wins, the other is refused") {
    val t = targetStore()
    val results = concurrently(
      List(RunScope.Bounded, RunScope.Full).map(s =>
        () => TargetScope.verifyOrClaim(t, layout(s), StorageZone.Runs)
      )
    )
    assert(results.count(_.isRight) == 1)
    assert(results.count(_.left.exists(_.isInstanceOf[StorageError.ScopeMismatch])) == 1)
    assert(t.writeCount == 1)
  }

  test("two loaders claiming at once with the same scope both succeed with one write") {
    val t = targetStore()
    val results = concurrently(
      List.fill(4)(() => TargetScope.verifyOrClaim(t, layout(RunScope.Full), StorageZone.Runs))
    )
    assert(results.forall(_.isRight))
    assert(t.writeCount == 1)
  }

  /** Runs every task on its own thread, released together. */
  private def concurrently[A](tasks: List[() => A]): List[A] =
    val start = new CountDownLatch(1)
    val pool = Executors.newFixedThreadPool(tasks.size)
    try
      val futures = tasks.map(t =>
        pool.submit(new Callable[A]:
          def call(): A =
            start.await()
            t())
      )
      start.countDown()
      futures.map(_.get())
    finally pool.shutdown()
