package scholarchain.spark.pipeline

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.lit
import org.apache.spark.sql.types.{LongType, StringType, StructField, StructType}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.spark.config.EffectiveConfig
import scholarchain.spark.testkit.{Fixture, Frames, LocalSpark}

/** FIXTURE: the deterministic per-type cap (SemanticCap) on hand-built candidate keys.
  *
  * The order is (s1 desc, s2 desc, entityId, window key, sub key). The candidates, with the order
  * derived by hand:
  * {{{
  *   entity gk   sub s1 s2
  *   A      w1   ""  5  1
  *   B      w1   ""  5  3
  *   B      w2   ""  5  3     same entity and scores as B/w1: the window key breaks the tie
  *   C      w1   ""  7  0
  *   D      null ""  5  3     ties B on both scores: entityId B < D
  *   E      w1   ""  1  9
  *   F      w2   ""  1  9     ties E: entityId E < F
  * }}}
  * Order: C (s1 7), then s1 = 5 with s2 = 3: B/w1, B/w2, D, then A (s2 1), then s1 = 1: E, F.
  */
class SemanticCapSpec extends AnyFunSuite:
  private lazy val spark = LocalSpark.session

  private val KeySchema = StructType(Seq(
    StructField("entityId", StringType, false),
    StructField("gk", StringType, true),
    StructField("sub", StringType, false),
    StructField("s1", LongType, false),
    StructField("s2", LongType, false)
  ))

  private type K = (String, String, String, Long, Long)

  private val base: Vector[K] = Vector(
    ("A", "w1", "", 5L, 1L),
    ("B", "w1", "", 5L, 3L),
    ("B", "w2", "", 5L, 3L),
    ("C", "w1", "", 7L, 0L),
    ("D", null, "", 5L, 3L),
    ("E", "w1", "", 1L, 9L),
    ("F", "w2", "", 1L, 9L)
  )

  private def keys(ks: Seq[K], partitions: Int = 2): DataFrame =
    Frames.of(KeySchema, ks.map((e, g, s, a, b) => Row(e, g, s, a, b))).repartition(partitions)

  private lazy val ctx: RunContext =
    val root = LocalSpark.tempDir("semantic-cap")
    val w = Fixture.write(root.resolve("in"), root.resolve("out"))
    val cfg = EffectiveConfig.of(w.settings, w.config).toOption.get
    spark.sparkContext.setCheckpointDir(root.resolve("ckpt").toString)
    RunContext(
      spark,
      cfg,
      "run:v1:" + "a" * 32,
      root.resolve("out").toString,
      root.resolve("ckpt").toString,
      "ssv:v1:" + "0" * 32
    )

  /** Kept rows as (entityId, capGk, capSub, capRank), in rank order. */
  private def kept(s: SemanticCap.Selection): Vector[(String, String, String, Int)] =
    s.rows.collect().toVector
      .map(r => (r.getString(0), r.getString(1), r.getString(2), r.getInt(3)))
      .sortBy(_._4)

  test("keeps the first N of the total order; capped-out is reported") {
    val s = SemanticCap.select(ctx, keys(base), 4)
    assert(kept(s) == Vector(
      ("C", "w1", "", 1),
      ("B", "w1", "", 2),
      ("B", "w2", "", 3),
      ("D", "", "", 4) // NULL window key is the empty string
    ))
    assert(s.before == 7L && s.after == 4L && s.cappedOut == 3L)
  }

  test("a cap at or above the candidate count keeps everything in order") {
    val s = SemanticCap.select(ctx, keys(base), 7)
    assert(kept(s).map(_._1) == Vector("C", "B", "B", "D", "A", "E", "F"))
    assert(s.before == 7L && s.after == 7L && s.cappedOut == 0L)
    val big = SemanticCap.select(ctx, keys(base), 1000)
    assert(big.after == 7L && big.cappedOut == 0L)
  }

  test("deterministic: input order and partitioning do not change the selection") {
    val reference = kept(SemanticCap.select(ctx, keys(base), 5))
    assert(reference.map(_._1) == Vector("C", "B", "B", "D", "A"))
    for (ks, p) <- Seq(
        (base.reverse, 1),
        (base.reverse, 5),
        (base.sortBy(_._5), 3),
        (scala.util.Random(7).shuffle(base), 4)
      )
    do assert(kept(SemanticCap.select(ctx, keys(ks, p), 5)) == reference, (ks, p))
  }

  test("nested inputs: extra lower-ranked candidates leave the selection unchanged") {
    val small = base.take(5) // A, B/w1, B/w2, C, D
    val smallSel = kept(SemanticCap.select(ctx, keys(small), 4))
    // Add candidates that all rank below the 4th kept one (s1 = 0, or s1 = 5 with smaller s2).
    val larger = small ++ Vector(("G", "w1", "", 0L, 5L), ("H", null, "", 5L, 0L))
    assert(kept(SemanticCap.select(ctx, keys(larger), 4)) == smallSel)
    // Adding a higher-ranked candidate pushes out the last kept one, by hand: X first, D drops.
    val withTop = larger :+ (("X", "w1", "", 9L, 0L))
    assert(kept(SemanticCap.select(ctx, keys(withTop), 4)).map(r => (r._1, r._2)) ==
      Vector(("X", "w1"), ("C", "w1"), ("B", "w1"), ("B", "w2")))
  }

  test("sub key: one entity and window with several documents is ranked per document") {
    val paths = Vector(
      ("P", "w1", "q2", 1L, 4L),
      ("P", "w1", "q1", 2L, 3L), // more kept endpoints: first
      ("Q", "w1", "q1", 1L, 9L)
    )
    val s = SemanticCap.select(ctx, keys(paths), 2)
    assert(kept(s) == Vector(("P", "w1", "q1", 1), ("Q", "w1", "q1", 2)))
    assert(s.before == 3L && s.cappedOut == 1L)
  }

  test("restrict keeps exactly the selected documents, NULL window included") {
    val sel = SemanticCap.select(ctx, keys(base), 4)
    val DocSchema = StructType(Seq(
      StructField("documentType", StringType, false),
      StructField("entityId", StringType, false),
      StructField("gk", StringType, true),
      StructField("text", StringType, false)
    ))
    val docs = Frames.of(DocSchema, base.map((e, g, _, _, _) => Row("t", e, g, s"text $e $g")))
    val got = SemanticCap.restrict(docs, sel, lit("")).collect()
      .map(r => (r.getString(1), r.getString(2))).toSet
    assert(got == Set(("C", "w1"), ("B", "w1"), ("B", "w2"), ("D", null)))
    assert(SemanticCap.restrict(docs, sel, lit("")).columns.toSeq ==
      Seq("documentType", "entityId", "gk", "text"))
  }

  test("researcher order: weighted degree summed over windows, then publications") {
    val MSchema = StructType(Seq(
      StructField("researcherId", StringType, false),
      StructField("gk", StringType, false),
      StructField("weightedDegree", org.apache.spark.sql.types.DoubleType, false),
      StructField("publicationCount", LongType, false)
    ))
    val metrics = Frames.of(
      MSchema,
      Seq(
        Row("r1", "w1", 3.0, 2L),
        Row("r1", "w2", 2.0, 1L),
        Row("r2", "w1", 5.0, 1L),
        Row("r3", "w1", 0.0, 4L)
      )
    )
    val got = SemanticCap.researcherScores(metrics).collect()
      .map(r => r.getString(0) -> (r.getLong(1), r.getLong(2))).toMap
    // r1: W 3 + 2 = 5, P 2 + 1 = 3; r2: W 5, P 1; r3: W 0, P 4.
    assert(got == Map("r1" -> (5L, 3L), "r2" -> (5L, 1L), "r3" -> (0L, 4L)))
  }
