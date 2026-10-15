package scholarchain.tests.integration

import java.nio.file.{Files, Path}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{MatchCandidateType, MatchOutcome}
import scholarchain.er.model.MatchPath
import scholarchain.spark.{RunOutcome, SparkAnalytics}
import scholarchain.spark.config.EffectiveConfig
import scholarchain.tests.support.{MrFixture, SparkLocal, SparkPipelineFixture}
import scholarchain.tests.support.SparkPipelineFixture.*

/** Phase 6 follow-up (test-engineer): entity resolution hands Spark an inconsistent cluster (two
  * ACCEPTED links that chain M's three mentions together, plus a CONFLICT between two of them).
  * Spark must not split or merge on its own: the run reports an invariant failure, exits 3, writes
  * no completion marker, and a rerun refuses the partial output instead of overwriting it. The
  * configuration also has no benchmark path query at all (a legal, empty query set).
  */
class SparkInvariantRunSpec extends AnyFunSuite:
  private lazy val spark = SparkLocal.session
  private lazy val root: Path = MrFixture.tempDir("spark-invariant")

  private val T1 = "dblp:conf/inv/T1"
  private val T2 = "dblp:conf/inv/T2"
  private val T3 = "dblp:conf/inv/T3"
  private val MM = MatchCandidateType.MentionMention

  private def lines: Lines =
    val mo = Slot("Mo Moss", "Mo Moss")
    val ws = Vector(
      work(T1, Some(2020), Vector(mo, Slot("Ned Nash", "Ned Nash"))),
      work(T2, Some(2021), Vector(mo, Slot("Oz Orr", "Oz Orr"))),
      work(T3, Some(2020), Vector(mo, Slot("Pat Poe", "Pat Poe")))
    )
    val j = ws.map(job6(_, 10))
    Lines(
      works = ws.map(x => scholarchain.core.json.WireCodec.encode(x)),
      teams = j.flatMap(_.teams),
      pairs = j.flatMap(_.pairs),
      oversize = Vector.empty,
      venues = Vector(venueLine),
      decisions = Vector(
        decision(MM, m(T1, 1), m(T2, 1), MatchOutcome.Accepted, MatchPath.Probabilistic),
        decision(MM, m(T2, 1), m(T3, 1), MatchOutcome.Accepted, MatchPath.Probabilistic),
        decision(MM, m(T1, 1), m(T3, 1), MatchOutcome.Conflict, MatchPath.ExactId)
      ).map(decisionLine)
    )

  private lazy val cfg: EffectiveConfig =
    val s = SparkPipelineFixture.write(root.resolve("in"), root.resolve("out"), lines, Vector.empty)
    EffectiveConfig.of(s, coreConfig("2020-2021", 2)).toOption.get
  private lazy val run: RunOutcome = SparkAnalytics.run(spark, cfg)

  test("a CONFLICT pair inside an accepted cluster fails the run visibly with exit code 3") {
    assert(run.status == "COMPLETED_WITH_INVARIANT_FAILURES")
    assert(run.exitCode == 3)
    assert(run.invariants("identity_cluster_contains_conflicting_pair") == 1L)
    assert(
      run.invariants.filter(_._2 > 0).keySet == Set("identity_cluster_contains_conflicting_pair")
    )
    val dir = Path.of(run.outputDir)
    assert(!Files.exists(dir.resolve(SparkAnalytics.CompletionMarker)))
    val metrics = ujson.read(Files.readString(dir.resolve("run/run-metrics.json")))
    assert(metrics("invariantFailures").num == 1.0)
    val rejects = spark.read.parquet(s"${run.outputDir}/rejects")
      .where(org.apache.spark.sql.functions.col("reason") === "cluster_contains_conflicting_pair")
      .count()
    assert(rejects == 1L)
  }

  test("with no benchmark query the path tables are empty, not missing") {
    assert(spark.read.parquet(s"${run.outputDir}/paths/results").count() == 0L)
    assert(spark.read.parquet(s"${run.outputDir}/paths/hops").count() == 0L)
  }

  test("a rerun over output without the completion marker is refused and changes nothing") {
    val dir = Path.of(run.outputDir)
    val before = fileStates(dir)
    val again = SparkAnalytics.run(spark, cfg)
    assert(again.status == "REFUSED_PARTIAL_OUTPUT" && again.exitCode == 2)
    assert(again.runId == run.runId)
    assert(fileStates(dir) == before)
  }
