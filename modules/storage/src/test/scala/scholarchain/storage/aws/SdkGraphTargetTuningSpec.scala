package scholarchain.storage.aws

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.{NodeType, RunScope}
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.*
import scholarchain.storage.neptune.PropValue.*
import scholarchain.storage.s3.S3Location

/** The bulk-load adapter under the Phase 15 tuning: request parallelism, the timeout that grows
  * with the batch, per-job statistics, and the optional skip of per-batch lookups. FIXTURE (a model
  * of the data API, no network).
  */
class SdkGraphTargetTuningSpec extends AnyFunSuite:
  import SdkNeptuneFixtures.*

  private val Scope = GraphScope(DeploymentEnvironment.Dev, RunScope.Bounded)

  private def topic(i: Int) =
    GraphNodeRecord(
      NodeType.Topic,
      s"openalex:T-tune-$i",
      GraphProps.of(Seq("name" -> Text(s"topic $i"))).toOption.get
    )
  private def batch(n: Int) = GraphWriteBatch((1 to n).map(topic).toVector, Vector.empty)

  private final class Rig(tuning: Option[GraphLoadTuning], poll: LoadPollPolicy):
    val store = SdkNeptuneFixtures.store()
    val observed = new GraphLoadMetrics
    val wire = new NeptuneModelWire(new InMemoryGraphTarget(), store)
    var ticks = 0L
    val target = new SdkGraphTarget(
      wire,
      writerConnection,
      BulkStaging(store, S3Location(Bucket, Prefix), tuning, observed),
      bulkRole,
      "us-east-1",
      poll = poll,
      nanoClock = () =>
        ticks += 1000000L
        ticks
    )
    assert(target.claimScope(Scope).isRight)

  test("the request carries the tuned parallelism; the default stays MEDIUM") {
    val tuned = new Rig(
      Some(GraphLoadTuning.Default.copy(parallelism = LoaderParallelism.Low)),
      LoadPollPolicy.NoWait
    )
    assert(tuned.target.upsert(Scope, batch(3)).isRight)
    assert(tuned.wire.loaderStarts.head.parallelismAsString == "LOW")
    val plain = new Rig(None, LoadPollPolicy.NoWait)
    assert(plain.target.upsert(Scope, batch(3)).isRight)
    assert(plain.wire.loaderStarts.head.parallelismAsString == "MEDIUM")
  }

  test("the wait bound grows with the batch size (job timeout scaled to records)") {
    val tuning = GraphLoadTuning.Default.copy(
      jobTimeoutBaseSeconds = 60,
      jobTimeoutSecondsPerThousandRecords = 60,
      pollIntervalMillis = 1000L
    )
    def polls(records: Int): Int =
      val slept = mutable.ArrayBuffer.empty[Long]
      val rig = new Rig(Some(tuning), LoadPollPolicy(5, 1000L, ms => slept += ms))
      rig.wire.statuses = List.fill(100000)("LOAD_IN_PROGRESS")
      val r = rig.target.upsert(Scope, batch(records))
      assert(r.left.toOption.exists(_.message.contains("still running")), r.toString)
      rig.wire.statusCalls
    val small = polls(10) // 60 + 60 s = 120 polls
    val big = polls(1500) // 60 + 1500 s... capped by 2 thousands = 60 + 120 = 180 s
    assert(small == tuning.maxPollsFor(10) && big == tuning.maxPollsFor(1500))
    assert(big > small && small > 5, "the fixed bound of the policy no longer applies")
  }

  test("without a tuning the fixed poll bound still applies (unchanged behaviour)") {
    val rig = new Rig(None, LoadPollPolicy(4, 1000L, _ => ()))
    rig.wire.statuses = List.fill(50)("LOAD_IN_PROGRESS")
    assert(rig.target.upsert(Scope, batch(5)).isLeft)
    assert(rig.wire.statusCalls == 4)
  }

  test("every job is reported: batch, records per label, polls, duration, outcome") {
    val rig = new Rig(Some(GraphLoadTuning.Default), LoadPollPolicy(50, 1000L, _ => ()))
    rig.wire.statuses = List("LOAD_IN_PROGRESS", "LOAD_COMPLETED")
    assert(rig.target.upsert(Scope, batch(4)).isRight)
    val jobs = rig.observed.jobs
    assert(jobs.size == 1)
    val j = jobs.head
    assert(j.succeeded && j.nodes == Map("Topic" -> 4) && j.edges.isEmpty && j.records == 4)
    assert(j.polls == 2 && j.loadId == "load-1" && j.durationMillis > 0 && j.batchId.length == 32)
    // a failed job is reported too
    val bad = new Rig(Some(GraphLoadTuning.Default), LoadPollPolicy.NoWait)
    bad.wire.failLoad = true
    assert(bad.target.upsert(Scope, batch(2)).isLeft)
    assert(
      bad.observed.jobs.head.outcome.startsWith("failed: ") && !bad.observed.jobs.head.succeeded
    )
    val json = bad.observed.jobsJson
    assert(json("failedJobs").num == 1 && json("jobCount").num == 1)
  }

  test("verifyBatches=false skips the per-batch lookups; true (default) keeps them") {
    val on = new Rig(Some(GraphLoadTuning.Default), LoadPollPolicy.NoWait)
    val before = on.wire.queryCalls
    on.target.upsert(Scope, batch(250))
    val withLookups = on.wire.queryCalls - before
    val off =
      new Rig(Some(GraphLoadTuning.Default.copy(verifyBatches = false)), LoadPollPolicy.NoWait)
    val b2 = off.wire.queryCalls
    val r = off.target.upsert(Scope, batch(250))
    val without = off.wire.queryCalls - b2
    assert(r.exists(_.nodesCreated == 250))
    assert(
      withLookups >= 3 + 1 && without == 1,
      s"$withLookups vs $without: only the scope guard remains"
    )
    // a replay of the same batch is a merge by ID: still 250 nodes, no duplicate
    assert(off.target.upsert(Scope, batch(250)).isRight)
    assert(off.wire.graph.nodeCount == 250)
  }

  test("an observer that throws never changes the load result") {
    val store = SdkNeptuneFixtures.store()
    val wire = new NeptuneModelWire(new InMemoryGraphTarget(), store)
    val target = new SdkGraphTarget(
      wire,
      writerConnection,
      BulkStaging(store, S3Location(Bucket, Prefix), None, _ => throw new RuntimeException("x")),
      bulkRole,
      "us-east-1",
      poll = LoadPollPolicy.NoWait
    )
    assert(target.claimScope(Scope).isRight)
    val r: Either[StorageError, GraphWriteResult] = target.upsert(Scope, batch(2))
    assert(r.isRight)
  }
