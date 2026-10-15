package scholarchain.spark.pipeline

import org.apache.spark.sql.{Column, DataFrame}
import org.apache.spark.sql.functions.{col, lit}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.spark.config.EffectiveConfig
import scholarchain.spark.io.{Decoders, Inputs}
import scholarchain.spark.testkit.{Fixture, LocalSpark}
import scholarchain.spark.testkit.Fixture.*

/** Review-report-04 NIT-1: `Identity.run` called directly with a hand-built decisions frame, so the
  * decoder's matchPath check is bypassed and Identity's own re-check is what is exercised.
  *
  * Input, by hand: the Fixture's decoded works and decisions, plus two non-ACCEPTED MENTION_MENTION
  * rows on pairs no Fixture decision covers, each inside one researcher cluster:
  *   - REJECTED, matchPath `BOGUS_PATH`, Alice (m(W1, 1), m(W6, 1));
  *   - UNRESOLVED, matchPath NULL, Bob (m(W1o, 2), m(W2, 2)).
  *
  * Expected: both become internal disagreements (Fixture has 2, so 4 in total), the per-path
  * counters stay exactly the Fixture's two known (outcome, path) groups because the
  * `isin(KnownPaths)` filter drops both rows before the driver collection, and the invariant
  * `identity_er_decision_unknown_match_path` is 2 (its non-zero branch).
  */
class IdentityUnknownMatchPathSpec extends AnyFunSuite:
  private lazy val spark = LocalSpark.session
  private lazy val root = LocalSpark.tempDir("identity-unknown-path")
  private lazy val written = Fixture.write(root.resolve("in"), root.resolve("out"))
  private lazy val cfg = EffectiveConfig.of(written.settings, written.config).toOption.get
  private lazy val checkpoints = root.resolve("checkpoints").toString

  private lazy val ctx: RunContext =
    spark.sparkContext.setCheckpointDir(checkpoints)
    RunContext(
      spark,
      cfg,
      "test-run-identity-unknown-path",
      root.resolve("out").toString,
      checkpoints,
      "ssv:test"
    )

  private val Prefix = "identity.internal_disagreements."

  private lazy val result: Identity.Result =
    val works = Inputs.load(ctx, Decoders.Works, cfg.job.inputs.works)
    val decoded = Inputs.load(ctx, Decoders.ErDecisions, cfg.job.inputs.erDecisions)
    // One decoded MENTION_MENTION row as a template, so every other column has a valid value.
    val template = decoded.where(col("candidateType") === "MENTION_MENTION").orderBy("pairId")
      .limit(1)
    def row(pairId: String, x: String, y: String, outcome: String, path: Column): DataFrame =
      template
        .withColumn("pairId", lit(pairId))
        .withColumn("leftId", lit(x))
        .withColumn("rightId", lit(y))
        .withColumn("outcome", lit(outcome))
        .withColumn("matchPath", path)
    val decisions = decoded
      .unionByName(row("nit1-bogus", m(W1, 1), m(W6, 1), "REJECTED", lit("BOGUS_PATH")))
      .unionByName(
        row("nit1-null", m(W1o, 2), m(W2, 2), "UNRESOLVED", lit(null).cast("string"))
      )
    Identity.run(ctx, works, decisions)

  test("hand-built rows bypass the decoder and reach the internal disagreements") {
    val ids = result.internalDisagreements.select("pairId", "matchPath").collect()
      .map(r => r.getString(0) -> Option(r.getString(1))).toMap
    assert(ids.get("nit1-bogus").contains(Some("BOGUS_PATH")))
    assert(ids.get("nit1-null").contains(None))
    assert(ids.size == 4)
    assert(ctx.counters("identity.internal_disagreements") == 4L)
  }

  test("the isin(KnownPaths) filter drops unknown paths from the per-path collection") {
    val _ = result
    val perPath = ctx.counters.filter(_._1.startsWith(Prefix)).toMap
    assert(perPath == Map(
      s"${Prefix}REJECTED.PROBABILISTIC" -> 1L,
      s"${Prefix}UNRESOLVED.PROBABILISTIC" -> 1L
    ))
    // 4 disagreements in total, 2 in known groups: the 2 unknown-path rows were dropped.
    assert(ctx.counters("identity.internal_disagreements") - perPath.values.sum == 2L)
    val names = ctx.counters.keySet ++ ctx.invariants.keySet
    assert(!names.exists(n => n.contains("BOGUS") || n.endsWith(".null")), names)
  }

  test("identity_er_decision_unknown_match_path counts the unknown and NULL paths") {
    val _ = result
    assert(ctx.invariants("identity_er_decision_unknown_match_path") == 2L)
    assert(ctx.invariantFailures >= 2L)
  }
