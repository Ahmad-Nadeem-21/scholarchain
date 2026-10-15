package scholarchain.spark

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardOpenOption}

import org.apache.spark.sql.functions.col

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.MatchOutcome
import scholarchain.spark.config.EffectiveConfig
import scholarchain.spark.io.Decoders
import scholarchain.spark.testkit.{Fixture, LocalSpark}
import scholarchain.spark.testkit.Fixture.*

/** Unknown ER `matchPath` values (Phase 6 repair-06), end to end in local Spark mode.
  *
  * The Fixture is extended in its own directory: one ACCEPTED decision joins the Alice and Bob
  * clusters into one 8-mention cluster (28 pairs, 8 already decided by the Fixture, 1 by the join),
  * one valid UNRESOLVED decision on LLM_ADJUDICATED lies inside it, and each of the remaining 18
  * in-cluster pairs gets a non-ACCEPTED decision with its own distinct unknown `matchPath`. Without
  * the decoder check those 18 values would reach `identity.internal_disagreements.<outcome>.<path>`
  * (21 collected groups, more than the documented bound of 3 outcomes x 4 paths = 12).
  */
class MatchPathRejectSpec extends AnyFunSuite:
  private lazy val spark = LocalSpark.session
  private lazy val root: Path = LocalSpark.tempDir("matchpath")
  private lazy val written = Fixture.write(root.resolve("in"), root.resolve("out"))

  private val alice = Vector(m(W1, 1), m(W1o, 1), m(W2, 1), m(W6, 1))
  private val bob = Vector(m(W1, 2), m(W1o, 2), m(W2, 2), m(W3, 1))
  private def key(x: String, y: String) = if x < y then (x, y) else (y, x)
  private val join = (m(W2, 1), m(W2, 2))
  private val valid = (m(W1, 1), m(W6, 1))
  // Pairs the Fixture already decides inside the two clusters.
  private val decided = Set(
    (m(W1, 1), m(W1o, 1)),
    (m(W1, 1), m(W2, 1)),
    (m(W2, 1), m(W6, 1)),
    (m(W1o, 1), m(W6, 1)),
    (m(W1, 2), m(W1o, 2)),
    (m(W1, 2), m(W2, 2)),
    (m(W2, 2), m(W3, 1)),
    (m(W1, 2), m(W3, 1)),
    join,
    valid
  ).map(key.tupled)
  private val all = alice ++ bob
  private val free: Vector[(String, String)] =
    (for i <- all.indices; j <- (i + 1) until all.size yield key(all(i), all(j)))
      .filterNot(decided).toVector
  private val outcomes =
    Vector(MatchOutcome.Rejected, MatchOutcome.Unresolved, MatchOutcome.Conflict)
  // Distinct unknown values, some shaped like counter-name segments.
  private val bogus: Vector[String] = free.indices.toVector.map(i =>
    if i % 3 == 0 then s"BOGUS_PATH_$i"
    else if i % 3 == 1 then s"evil.counter.$i" else s"exact_id_$i"
  )

  private lazy val outcome: RunOutcome =
    val extra = Vector(
      decision("MENTION_MENTION", join._1, join._2, MatchOutcome.Accepted, "PROBABILISTIC"),
      decision("MENTION_MENTION", valid._1, valid._2, MatchOutcome.Unresolved, "LLM_ADJUDICATED")
    ) ++ free.zip(bogus).zipWithIndex.map { case (((x, y), p), i) =>
      decision("MENTION_MENTION", x, y, outcomes(i % 3), p)
    }
    Files.write(
      Path.of(written.settings.inputs.erDecisions.head),
      extra.map(_ + "\n").mkString.getBytes(UTF_8),
      StandardOpenOption.APPEND
    )
    val cfg = EffectiveConfig.of(written.settings, written.config).toOption.get
    SparkAnalytics.run(spark, cfg)

  private val disagreementPrefix = "identity.internal_disagreements."
  private val knownPerPath: Set[String] = (for
    o <- outcomes
    p <- Decoders.ErMatchPaths
  yield s"$disagreementPrefix${o.wire}.$p").toSet

  test("fixture shape: 18 distinct unknown values on 18 free in-cluster pairs") {
    assert(free.size == 18 && bogus.distinct.size == 18)
    assert(bogus.forall(b => !Decoders.ErMatchPaths.contains(b)))
    assert(knownPerPath.size == 12)
  }

  test("unknown matchPath lines are decode_failed rejects carrying the raw value and provenance") {
    val rejects = spark.read.parquet(s"${outcome.outputDir}/rejects")
      .where(col("stage") === "input" && col("reason") === "decode_failed" &&
        col("recordKind") === Decoders.ErDecisions)
      .collect()
    // 18 unknown values + the Fixture's er-decision-v1 line.
    assert(rejects.length == 19)
    assert(outcome.counters("rejected.input.er-decisions.decode_failed") == 19L)
    val details = rejects.map(_.getAs[String]("detail"))
    bogus.foreach(b =>
      assert(details.exists(d => d.contains(s"unknown matchPath '$b'") && d.contains(b)), b)
    )
    rejects.foreach { r =>
      assert(r.getAs[String]("source") != null)
      assert(r.getAs[String]("runId") == outcome.runId)
      val p = r.getAs[org.apache.spark.sql.Row]("provenance")
      assert(p != null && p.getAs[String]("runId") == outcome.runId)
      assert(p.getAs[String]("sourceRecordId") != null)
    }
  }

  test("valid matchPath values flow through; unknown ones never reach identity outputs") {
    val rows = spark.read.parquet(s"${outcome.outputDir}/identity/internal_disagreements")
      .select("outcome", "matchPath").collect().map(r => (r.getString(0), r.getString(1))).toSet
    assert(rows == Set(
      ("REJECTED", "PROBABILISTIC"),
      ("UNRESOLVED", "PROBABILISTIC"),
      ("UNRESOLVED", "LLM_ADJUDICATED")
    ))
    assert(outcome.counters(s"${disagreementPrefix}UNRESOLVED.LLM_ADJUDICATED") == 1L)
    assert(outcome.invariants("identity_er_decision_unknown_match_path") == 0L)
  }

  test("the per-path driver collection stays within 3 x 4 = 12 rows; counter names are fixed") {
    val perPath = outcome.counters.keySet.filter(_.startsWith(disagreementPrefix))
    // Each collected (outcome, matchPath) row becomes exactly one such counter.
    assert(perPath.size <= 12)
    assert(perPath.subsetOf(knownPerPath), perPath -- knownPerPath)
    val metrics = ujson.read(
      new String(
        Files.readAllBytes(Path.of(outcome.outputDir).resolve("run/run-metrics.json")),
        UTF_8
      )
    )
    val names = metrics("counters").obj.keySet.toSet ++ metrics("invariants").obj.keySet.toSet
    val fromFile = names.filter(_.startsWith(disagreementPrefix))
    assert(fromFile.size <= 12 && fromFile.subsetOf(knownPerPath), fromFile -- knownPerPath)
    bogus.foreach(b => assert(!names.exists(_.contains(b)), b))
    assert(!names.exists(n => n.contains("BOGUS") || n.contains("evil")))
  }
