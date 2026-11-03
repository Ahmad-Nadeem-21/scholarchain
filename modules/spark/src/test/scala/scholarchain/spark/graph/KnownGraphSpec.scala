package scholarchain.spark.graph

import scala.util.Random

import org.apache.spark.sql.Row
import org.apache.spark.sql.types.*
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.spark.testkit.{Frames, LocalSpark}

/** Hand-checkable known graphs for every graph algorithm. Expected values are worked out in the
  * comments; each test fails if the algorithm's rule changes.
  */
class KnownGraphSpec extends AnyFunSuite:
  private lazy val ckpt: Checkpointer =
    LocalSpark.session.sparkContext.setCheckpointDir(LocalSpark.tempDir("ckpt").toString)
    Checkpointer(2)

  // ------------------------------------------------------------------ connected components

  test("components: chain, pair, and isolated vertices get the smallest member as label") {
    // g1: a-b-c-d (one component), e-f, g and h isolated. g2: x-y, z isolated.
    val v = Frames.vertices("g1", "a", "b", "c", "d", "e", "f", "g", "h")
      .unionByName(Frames.vertices("g2", "x", "y", "z"))
    val e = Frames.edges("g1", "a-b", "c-b", "c-d", "f-e").unionByName(Frames.edges("g2", "y-x"))
    val (labels, stats) = Components.run(v, e, 20, ckpt)
    val got = Frames.byVertex[String](labels, "label")
    assert(got == Map(
      ("g1", "a") -> "a",
      ("g1", "b") -> "a",
      ("g1", "c") -> "a",
      ("g1", "d") -> "a",
      ("g1", "e") -> "e",
      ("g1", "f") -> "e",
      ("g1", "g") -> "g",
      ("g1", "h") -> "h",
      ("g2", "x") -> "x",
      ("g2", "y") -> "x",
      ("g2", "z") -> "z"
    ))
    assert(stats.converged)
    assert(stats.changes.last == 0L)
  }

  test("components: a long chain converges, and a too-small iteration cap is reported") {
    val ids = (0 to 20).map(i => f"v$i%02d")
    val v = Frames.vertices("g", ids*)
    val e = Frames.edges("g", ids.zip(ids.tail).map((x, y) => s"$y-$x")*)
    val (labels, stats) = Components.run(v, e, 30, ckpt)
    assert(Frames.byVertex[String](labels, "label").values.toSet == Set("v00"))
    assert(stats.converged)
    val (_, capped) = Components.run(v, e, 1, ckpt)
    assert(!capped.converged && capped.iterations == 1)
  }

  // ------------------------------------------------------------------ communities

  test("label propagation: two triangles joined by one edge form two communities") {
    // a-b-c triangle, d-e-f triangle, bridge c-d, all weights 1. Worked by hand in
    // Communities' doc: iteration 1 gives a,a,a,c,d,d; iteration 2 gives a,a,a,d,d,d; stable.
    val v = Frames.vertices("g", "a", "b", "c", "d", "e", "f", "z")
    val e = Frames.edges("g", "a-b", "b-c", "a-c", "d-e", "e-f", "d-f", "c-d")
    val (labels, stats) = Communities.run(v, e, 20, ckpt)
    val got = Frames.byVertex[String](labels, "label")
    assert(Seq("a", "b", "c").map(x => got(("g", x))).toSet == Set("a"))
    assert(Seq("d", "e", "f").map(x => got(("g", x))).toSet == Set("d"))
    assert(got(("g", "z")) == "z") // isolated vertex keeps its own label
    assert(stats.converged)
  }

  test("label propagation: a single edge does not oscillate; ties go to the smallest label") {
    val (labels, stats) = Communities.run(
      Frames.vertices("g", "p", "q"),
      Frames.weighted("g", ("q", "p", 3L)),
      10,
      ckpt
    )
    assert(Frames.byVertex[String](labels, "label").values.toSet == Set("p"))
    assert(stats.converged)
  }

  test("label propagation: a heavy edge pulls a vertex into the heavier neighbourhood") {
    // m has edges to a (w 1) and b (w 5); a-b are not connected. Iteration 1: m scores
    // {m: 5 (self), a: 1, b: 5}: tie m/b -> b (smallest? "b" < "m"), so m takes b. a scores
    // {a: 1, m: 1} -> a. b scores {b: 5, m: 5} -> b. Iteration 2: m {b: 5 self, a: 1, b: 5} -> b.
    // a {a: 1, b: 1} -> a. Stable: {a}, {b, m}.
    val (labels, _) = Communities.run(
      Frames.vertices("g", "a", "b", "m"),
      Frames.weighted("g", ("a", "m", 1L), ("b", "m", 5L)),
      10,
      ckpt
    )
    val got = Frames.byVertex[String](labels, "label")
    assert(got(("g", "m")) == "b" && got(("g", "b")) == "b" && got(("g", "a")) == "a")
  }

  // ------------------------------------------------------------------ bridges

  test("participation coefficient and cross-community counts on a hand-checked star") {
    // a-b (w 2), a-c (w 1), a-d (w 1). Communities: a, b in X; c in Y; d in Z.
    // a: k = 4, k_X = 2, k_Y = 1, k_Z = 1 -> P = 1 - (0.25 + 0.0625 + 0.0625) = 0.625;
    //    cross edges 2, cross weight 2, other communities 2.
    // b: all weight to X -> P = 0, no cross edge. c: its only neighbour a is in X -> P = 0,
    //    one cross edge of weight 1, one other community.
    val e = Frames.weighted("g", ("a", "b", 2L), ("a", "c", 1L), ("a", "d", 1L))
    val comm = Frames.of(
      StructType(Seq(
        StructField("gk", StringType),
        StructField("id", StringType),
        StructField("community", StringType)
      )),
      Seq(Row("g", "a", "X"), Row("g", "b", "X"), Row("g", "c", "Y"), Row("g", "d", "Z"))
    )
    val out = Bridges.run(e, comm).collect()
      .map(r => r.getAs[String]("id") -> r).toMap
    def d(id: String, c: String) = out(id).getAs[Any](c) match
      case l: Long => l.toDouble
      case x: Double => x
    assert(math.abs(d("a", "participation") - 0.625) < 1e-12)
    assert(d("a", "crossCommunityDegree") == 2.0 && d("a", "crossCommunityWeight") == 2.0)
    assert(d("a", "otherCommunitiesConnected") == 2.0 && d("a", "weightedDegree") == 4.0)
    assert(d("b", "participation") == 0.0 && d("b", "crossCommunityDegree") == 0.0)
    assert(d("c", "participation") == 0.0 && d("c", "crossCommunityDegree") == 1.0)
    assert(d("c", "otherCommunitiesConnected") == 1.0)
  }

  // ------------------------------------------------------------------ k-core

  test("coreness: K4 plus a 2-core vertex, a pendant, and an isolated vertex") {
    // K4 on a, b, c, d -> 3. e is linked to a, b, f: it survives the 2-core (after f is peeled
    // it keeps a, b) but not the 3-core -> 2. f has degree 1 -> 1. g is isolated -> 0.
    val v = Frames.vertices("g", "a", "b", "c", "d", "e", "f", "g")
    val e = Frames.edges("g", "a-b", "a-c", "a-d", "b-c", "b-d", "c-d", "e-a", "e-b", "e-f")
    val (core, stats) = KCore.run(v, e, 20, ckpt)
    val got = Frames.byVertex[Int](core, "coreness")
    assert(got == Map(
      ("g", "a") -> 3,
      ("g", "b") -> 3,
      ("g", "c") -> 3,
      ("g", "d") -> 3,
      ("g", "e") -> 2,
      ("g", "f") -> 1,
      ("g", "g") -> 0
    ))
    assert(stats.converged)
  }

  private def corenessOf(vs: Seq[String], es: Seq[String]): Map[String, Int] =
    val (core, stats) = KCore.run(Frames.vertices("g", vs*), Frames.edges("g", es*), 20, ckpt)
    assert(stats.converged)
    Frames.byVertex[Int](core, "coreness").map((k, v) => k._2 -> v)

  test("coreness is that of the simple graph: duplicate rows of one edge count once") {
    // a-b written three times (both orientations) plus b-c: a path, so 1, 1, 1 (old code: b = 2).
    assert(corenessOf(Seq("a", "b", "c"), Seq("a-b", "a-b", "b-a", "b-c")) ==
      Map("a" -> 1, "b" -> 1, "c" -> 1))
  }

  test("coreness is that of the simple graph: self-loops are ignored") {
    assert(corenessOf(Seq("s"), Seq("s-s")) == Map("s" -> 0))
    // A self-loop at the end of the path a - b - c must not lift c above 1.
    assert(corenessOf(Seq("a", "b", "c"), Seq("a-b", "b-c", "c-c")) ==
      Map("a" -> 1, "b" -> 1, "c" -> 1))
  }

  test("bridges: an edge to a vertex without a community is excluded from the weighted degree") {
    // a-b (w 1) and a-x (w 3), x has no community. a: k must be 1 (only a-b counts), so
    // P = 1 - (1/1)^2 = 0 (old code: k = 4, P = 1 - 0.0625 = 0.9375). x gets no row.
    val e = Frames.weighted("g", ("a", "b", 1L), ("a", "x", 3L))
    val comm = Frames.of(
      StructType(Seq(
        StructField("gk", StringType),
        StructField("id", StringType),
        StructField("community", StringType)
      )),
      Seq(Row("g", "a", "X"), Row("g", "b", "X"))
    )
    val out = Bridges.run(e, comm).collect().map(r => r.getAs[String]("id") -> r).toMap
    assert(out.keySet == Set("a", "b"))
    assert(out("a").getAs[Long]("weightedDegree") == 1L)
    assert(out("a").getAs[Double]("participation") == 0.0)
  }

  /** Sequential peeling (Batagelj-Zaversnik style), the reference for coreness. */
  private def peel(n: Int, es: Set[(Int, Int)]): Map[Int, Int] =
    val adj = (0 until n).map(i =>
      i -> es.collect {
        case (x, y) if x == i => y
        case (x, y) if y == i => x
      }
    ).toMap
    var deg = adj.map((k, v) => k -> v.size)
    var alive = (0 until n).toSet
    val core = scala.collection.mutable.Map.empty[Int, Int]
    var k = 0
    while alive.nonEmpty do
      val low = alive.filter(deg(_) <= k)
      if low.isEmpty then k += 1
      else
        low.foreach { v =>
          core(v) = k
          alive -= v
          adj(v).filter(alive).foreach(u => deg = deg.updated(u, deg(u) - 1))
        }
    core.toMap

  test("coreness matches sequential peeling on seeded random graphs") {
    for seed <- Seq(3L, 11L, 42L) do
      val rnd = new Random(seed)
      val n = 30
      val es = (for
        i <- 0 until n
        j <- (i + 1) until n
        if rnd.nextDouble() < 0.15
      yield (i, j)).toSet
      val name = (i: Int) => f"n$i%02d"
      val v = Frames.vertices(s"r$seed", (0 until n).map(name)*)
      val e = Frames.edges(s"r$seed", es.toSeq.map((i, j) => s"${name(i)}-${name(j)}")*)
      val (core, stats) = KCore.run(v, e, 50, ckpt)
      val expected = peel(n, es).map((i, c) => (s"r$seed", name(i)) -> c)
      assert(Frames.byVertex[Int](core, "coreness") == expected, s"seed $seed")
      assert(stats.converged)
  }

  // ------------------------------------------------------------------ shortest paths

  private val QuerySchema = StructType(Seq(
    StructField("queryId", StringType),
    StructField("gk", StringType),
    StructField("source", StringType),
    StructField("target", StringType)
  ))

  private def paths(es: Seq[String], qs: Seq[(String, String, String)], depth: Int) =
    val adj = GraphFrames.adjacency(Frames.edges("g", es*).select("gk", "a", "b"), false)
    val q = Frames.of(QuerySchema, qs.map((id, s, t) => Row(id, "g", s, t)))
    val (found, _) = BidirectionalBfs.run(q, adj, depth, ckpt)
    found.collect().map(r =>
      r.getAs[String]("queryId") ->
        (r.getAs[Int]("length"), r.getAs[scala.collection.Seq[String]]("nodes").toVector)
    ).toMap

  test("bidirectional BFS: shortest paths, deterministic choice, depth cap, disconnection") {
    // Diamond s-a-t and s-b-t: two shortest paths of length 2; the smaller parent (a) wins.
    // Chain a1..a5 of length 4; odd-length chain c0-c1-c2-c3 (length 3); island i1-i2.
    val es = Seq(
      "s-a",
      "s-b",
      "a-t",
      "b-t",
      "a1-a2",
      "a2-a3",
      "a3-a4",
      "a4-a5",
      "c0-c1",
      "c1-c2",
      "c2-c3",
      "i1-i2"
    )
    val got = paths(
      es,
      Seq(
        ("diamond", "s", "t"),
        ("chain", "a1", "a5"),
        ("odd", "c0", "c3"),
        ("self", "s", "s"),
        ("apart", "s", "i1")
      ),
      4
    )
    assert(got("diamond") == (2, Vector("s", "a", "t")))
    assert(got("chain") == (4, Vector("a1", "a2", "a3", "a4", "a5")))
    assert(got("odd") == (3, Vector("c0", "c1", "c2", "c3")))
    assert(got("self") == (0, Vector("s")))
    assert(!got.contains("apart"))
    val capped = paths(es, Seq(("chain", "a1", "a5")), 3)
    assert(capped.isEmpty) // length 4 > maximum depth 3
  }

  test("bidirectional BFS: converged when the last query meets on the final allowed step") {
    // Chain a1..a5 (length 4) with maximum depth 4: forward, backward, forward, backward; the
    // frontiers meet at a3 on step 4, which is also the cap. Every query met -> converged.
    val es = Seq("a1-a2", "a2-a3", "a3-a4", "a4-a5")
    def run(depth: Int) =
      val adj = GraphFrames.adjacency(Frames.edges("g", es*).select("gk", "a", "b"), false)
      val q = Frames.of(QuerySchema, Seq(Row("chain", "g", "a1", "a5")))
      val (found, stats) = BidirectionalBfs.run(q, adj, depth, ckpt)
      (found.count(), stats)
    val (n4, s4) = run(4)
    assert(n4 == 1L && s4.iterations == 4 && s4.converged)
    // Maximum depth 3: the query never meets -> not converged.
    val (n3, s3) = run(3)
    assert(n3 == 0L && s3.iterations == 3 && !s3.converged)
  }

  test("sampled path lengths: exact histogram when every vertex is a source") {
    // Chain a-b-c-d, all four vertices sampled: ordered pairs at distance 1: 6, 2: 4, 3: 2.
    val v = Frames.vertices("g", "a", "b", "c", "d")
    val adj =
      GraphFrames.adjacency(Frames.edges("g", "a-b", "b-c", "c-d").select("gk", "a", "b"), false)
    def hist(depth: Int) =
      val (h, per) = PathLengthSample.run(v, adj, 4, 7L, depth, ckpt)
      (
        h.collect().map(r => r.getAs[Int]("dist") -> r.getAs[Long]("pairs")).toMap,
        per.collect().head.getAs[Boolean]("truncated")
      )
    assert(hist(5) == (Map(1 -> 6L, 2 -> 4L, 3 -> 2L), false))
    assert(hist(2) == (Map(1 -> 6L, 2 -> 4L), true))
  }
