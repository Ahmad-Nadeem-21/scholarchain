package scholarchain.storage.neptune

import org.scalatest.funsuite.AnyFunSuite

/** The Phase 15 load tuning: defaults, validation against the documented limits, precedence, and
  * the timeout that grows with the job. FIXTURE (no network, no AWS).
  */
class GraphLoadTuningSpec extends AnyFunSuite:

  import GraphLoadKeys.*

  private def resolve(kv: (String, String)*) = GraphLoadTuning.resolve(kv.toMap.get)

  test("the defaults are valid, safe and within the documented limits") {
    val d = GraphLoadTuning.Default
    assert(GraphLoadTuning.problems(d).isEmpty)
    assert(d.recordsPerJob == 100000 && d.rowsPerFile == 100000)
    assert(d.parallelism == LoaderParallelism.Medium, "HIGH can deadlock on openCypher data")
    assert(d.inventory == InventoryMode.Auto && d.verifyBatches)
    assert(d.scope == LoadScope.Full, "the reduced scope is never the default")
    assert(resolve() == Right(d), "no key set gives the defaults")
  }

  test(
    "records per job: zero, negative and over the ceiling are rejected, the bounds are accepted"
  ) {
    Vector("0", "-1", "999", "1000001", "abc", "", "1.5").foreach { v =>
      val r = resolve(RecordsPerJob -> v)
      assert(r.isLeft, v)
      assert(r.left.toOption.get.exists(_.contains(RecordsPerJob)), v)
    }
    assert(resolve(RecordsPerJob -> "1000").exists(_.recordsPerJob == 1000))
    assert(resolve(RecordsPerJob -> "1000000").exists(_.recordsPerJob == 1000000))
    assert(resolve(RecordsPerJob -> "250000").exists(_.recordsPerJob == 250000))
  }

  test("the run must fit Neptune's 1,024 tracked bulk-load jobs") {
    val t = GraphLoadTuning.Default.copy(recordsPerJob = 1000)
    assert(GraphLoadTuning.runProblems(t, 1024L * 1000).isEmpty, "exactly 1,024 jobs is allowed")
    val over = GraphLoadTuning.runProblems(t, 1024L * 1000 + 1)
    assert(over.size == 1 && over.head.contains("1025") && over.head.contains("1024"), over)
    assert(GraphLoadTuning.runProblems(GraphLoadTuning.Default, 5000000L).isEmpty)
  }

  test("jobs for 4.5M records at the default and at the old 5,000-record batch") {
    assert(GraphLoadTuning.Default.jobsFor(4500000L) == 45L)
    assert(GraphLoadTuning.Default.jobsFor(100000L) == 1L && GraphLoadTuning.Default.jobsFor(
      100001L
    ) == 2L)
    assert(GraphLoadTuning.Default.copy(recordsPerJob = 5000).jobsFor(4500000L) == 900L)
  }

  test("parallelism takes LOW, MEDIUM, HIGH; OVERSUBSCRIBE and lower case are rejected") {
    Vector("LOW", "MEDIUM", "HIGH").foreach(v =>
      assert(resolve(Parallelism -> v).exists(_.parallelism.wire == v), v)
    )
    Vector("OVERSUBSCRIBE", "medium", "", "2").foreach(v =>
      assert(resolve(Parallelism -> v).isLeft, v)
    )
  }

  test("the job timeout grows with the batch: base + seconds per 1,000 records") {
    val t = GraphLoadTuning.Default
    assert(t.jobTimeoutSeconds(0) == 600L)
    assert(t.jobTimeoutSeconds(1) == 606L, "a started thousand counts")
    assert(t.jobTimeoutSeconds(100000) == 1200L)
    assert(t.jobTimeoutSeconds(250000) == 2100L)
    assert(t.maxPollsFor(100000) == 240, "1200 s at one status read per 5 s")
    assert(t.maxPollsFor(5000) == (630L * 1000 / 5000).toInt)
    assert(t.maxPollsFor(250000) > t.maxPollsFor(100000))
    val slow = t.copy(
      jobTimeoutBaseSeconds = 7200,
      jobTimeoutSecondsPerThousandRecords = 600,
      pollIntervalMillis = 1000L
    )
    assert(slow.maxPollsFor(1000000) == 100000, "capped at the policy's own limit")
  }

  test("timeout, poll and file-size keys are range checked") {
    assert(resolve(JobTimeoutBase -> "59").isLeft && resolve(JobTimeoutBase -> "7201").isLeft)
    assert(resolve(JobTimeoutPerThousand -> "-1").isLeft && resolve(
      JobTimeoutPerThousand -> "601"
    ).isLeft)
    assert(resolve(PollInterval -> "999").isLeft && resolve(PollInterval -> "60001").isLeft)
    assert(resolve(RowsPerFile -> "0").isLeft && resolve(RowsPerFile -> "1000001").isLeft)
    assert(resolve(InMemoryRowLimit -> "-1").isLeft)
    assert(resolve(JobTimeoutBase -> "60", PollInterval -> "1000").isRight)
  }

  test("inventory, verify and scope words are exact; a bad value names its key only") {
    assert(resolve(Inventory -> "lazy").exists(_.inventory == InventoryMode.Lazy))
    assert(resolve(Inventory -> "LAZY").isLeft && resolve(Inventory -> "none").isLeft)
    assert(resolve(VerifyBatches -> "false").exists(!_.verifyBatches))
    assert(resolve(VerifyBatches -> "no").isLeft)
    assert(resolve(Scope -> "reduced").exists(_.scope.isReduced))
    val bad = resolve(Scope -> "SECRET-LOOKING-VALUE")
    assert(bad.left.toOption.get.exists(_.contains(Scope)))
    assert(
      !bad.left.toOption.get.exists(_.contains("SECRET-LOOKING-VALUE")),
      "the value is not echoed"
    )
  }

  test("the reduced window must look like a window and needs the reduced scope") {
    assert(resolve(Scope -> "reduced", ReducedWindow -> "2015-2019").exists(
      _.scope == LoadScope(LoadScopeMode.Reduced, Some("2015-2019"))
    ))
    assert(resolve(Scope -> "reduced").exists(_.scope.reducedWindow.isEmpty), "default: latest")
    assert(resolve(Scope -> "reduced", ReducedWindow -> "2015").isLeft)
    assert(resolve(Scope -> "reduced", ReducedWindow -> "2015-19").isLeft)
    assert(
      resolve(ReducedWindow -> "2015-2019").isLeft,
      "a window with the full scope is a mistake"
    )
  }

  test("every problem is reported, not only the first") {
    val r = resolve(RecordsPerJob -> "x", Parallelism -> "no", Scope -> "wide")
    assert(r.left.toOption.get.size == 3, r)
  }

  test("the command-line flags map to the configuration keys, and every key is listed once") {
    assert(Flags.values.forall(All.contains))
    assert(All.distinct.size == All.size && All.forall(_.startsWith("storage.graph_load_")))
    assert(Flags("--load-scope") == Scope && Flags("--records-per-job") == RecordsPerJob)
  }

  test("the scope description says what was written") {
    assert(LoadScope.Full.describe == "full")
    assert(LoadScope(LoadScopeMode.Reduced, None).describe == "reduced(window=latest)")
    assert(LoadScope(
      LoadScopeMode.Reduced,
      Some("2015-2019")
    ).describe == "reduced(window=2015-2019)")
  }
