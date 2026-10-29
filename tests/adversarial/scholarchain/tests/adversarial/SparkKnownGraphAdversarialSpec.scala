package scholarchain.tests.adversarial

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.col
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.CanonicalOrder
import scholarchain.spark.common.Udfs
import scholarchain.spark.graph.*
import scholarchain.tests.support.{MrFixture, SparkGraphs, SparkLocal}
import scholarchain.tests.support.SparkGraphs.*

/** Phase 6 follow-up (test-engineer): the Spark graph algorithms on known graphs whose answers are
  * derived by hand in the comments (star, path, cycle, complete graph, two cliques joined by one
  * vertex, forests with isolated vertices), plus ordering, tie-breaking, row-order independence,
  * and non-convergence reporting. Each test states the exact expected values.
  */
class SparkKnownGraphAdversarialSpec extends AnyFunSuite:
  private lazy val ckpt: Checkpointer =
    SparkLocal.session.sparkContext.setCheckpointDir(MrFixture.tempDir("spark-ckpt").toString)
    Checkpointer(2)

  private def paths(
      es: Seq[(String, String)],
      qs: Seq[(String, String, String)],
      depth: Int,
      partitions: Int = 2
  ): Map[String, (Int, Vector[String])] =
    val adj = GraphFrames.adjacency(unit("g", es, partitions).select("gk", "a", "b"), false)
    val q = SparkGraphs.of(QuerySchema, qs.map((id, s, t) => Row(id, "g", s, t)))
    val (found, _) = BidirectionalBfs.run(q, adj, depth, ckpt)
    found.collect().map(r =>
      r.getAs[String]("queryId") ->
        (r.getAs[Int]("length"), r.getAs[scala.collection.Seq[String]]("nodes").toVector)
    ).toMap

  private def bridges(e: DataFrame, comm: DataFrame): Map[String, Row] =
    Bridges.run(e, comm).collect().map(r => r.getAs[String]("id") -> r).toMap

  private def num(r: Row, c: String): Double = r.getAs[Any](c) match
    case l: Long => l.toDouble
    case i: Int => i.toDouble
    case d: Double => d

  private def ids(prefix: String, n: Int): Vector[String] = (1 to n).map(i => s"$prefix$i").toVector

  // ------------------------------------------------------------------ star K(1,5)

  test("star K1,5: one component labelled by the hub, coreness 1, leaf-to-leaf path via the hub") {
    // Hub h, leaves l1..l5. "h" < "l1" in byte order, so the component label is h. Every leaf has
    // degree 1 and the hub's neighbours all have estimate 1, so every coreness is 1.
    val leaves = ids("l", 5)
    val v = vertices("g", "h" +: leaves)
    val e = unit("g", leaves.map(l => (l, "h")))
    val (labels, cs) = Components.run(v, e, 10, ckpt)
    assert(byVertex[String](labels, "label").values.toSet == Set("h"))
    assert(cs.converged)
    val (core, ks) = KCore.run(v, e, 10, ckpt)
    assert(byVertex[Int](core, "coreness") == ("h" +: leaves).map(x => ("g", x) -> 1).toMap)
    assert(ks.converged)
    // Leaves l1 and l5 meet at h after one forward and one backward step.
    assert(paths(leaves.map(l => (l, "h")), Seq(("q", "l1", "l5")), 4) ==
      Map("q" -> (2, Vector("l1", "h", "l5"))))
  }

  test("star K1,5: participation coefficient of the hub over five communities is exactly 0.8") {
    // Communities: h and l1 in X; l2, l3, l4, l5 each alone (Y2..Y5). Hub: k = 5, k_X = 1 and
    // k_Yi = 1, so P = 1 - 5 * (1/5)^2 = 0.8; 4 cross edges of total weight 4 to 4 other
    // communities. l1: all weight inside X, P = 0. l2: its only neighbour h is in X, so P = 0 with
    // one cross edge to one other community.
    val leaves = ids("l", 5)
    val e = unit("g", leaves.map(l => ("h", l)))
    val comm = communities(
      "g",
      Seq("h" -> "X", "l1" -> "X") ++ leaves.drop(1).map(l => l -> s"Y${l.drop(1)}")
    )
    val b = bridges(e, comm)
    assert(math.abs(num(b("h"), "participation") - 0.8) < 1e-12)
    assert(num(b("h"), "weightedDegree") == 5.0)
    assert(num(b("h"), "crossCommunityDegree") == 4.0)
    assert(num(b("h"), "crossCommunityWeight") == 4.0)
    assert(num(b("h"), "otherCommunitiesConnected") == 4.0)
    assert(num(b("l1"), "participation") == 0.0 && num(b("l1"), "crossCommunityDegree") == 0.0)
    assert(num(b("l2"), "participation") == 0.0 && num(b("l2"), "crossCommunityDegree") == 1.0)
    assert(num(b("l2"), "otherCommunitiesConnected") == 1.0)
  }

  // ------------------------------------------------------------------ path P6

  test("path P6: coreness 1, exact sampled path-length histogram, truncation at the depth cap") {
    // p1-p2-p3-p4-p5-p6, every vertex sampled. Ordered pairs at distance d: 2 * (6 - d), so
    // d1: 10, d2: 8, d3: 6, d4: 4, d5: 2. With depth cap 3 the frontier is still open at depth 3.
    val ps = ids("p", 6)
    val es = ps.zip(ps.tail)
    val v = vertices("g", ps)
    val (core, _) = KCore.run(v, unit("g", es), 10, ckpt)
    assert(byVertex[Int](core, "coreness").values.toSet == Set(1))
    val adj = GraphFrames.adjacency(unit("g", es).select("gk", "a", "b"), false)
    def hist(depth: Int) =
      val (h, per) = PathLengthSample.run(v, adj, 6, 3L, depth, ckpt)
      val p = per.collect().head
      (
        h.collect().map(r => r.getAs[Int]("dist") -> r.getAs[Long]("pairs")).toMap,
        p.getAs[Long]("sources"),
        p.getAs[Boolean]("truncated")
      )
    assert(hist(10) == (Map(1 -> 10L, 2 -> 8L, 3 -> 6L, 4 -> 4L, 5 -> 2L), 6L, false))
    assert(hist(3) == (Map(1 -> 10L, 2 -> 8L, 3 -> 6L), 6L, true))
  }

  test("path P6: a path of length exactly the depth cap is found; one level less is not") {
    val ps = ids("p", 6)
    val es = ps.zip(ps.tail)
    assert(paths(es, Seq(("end", "p1", "p6")), 5) == Map("end" -> (5, ps)))
    assert(paths(es, Seq(("end", "p1", "p6")), 4).isEmpty)
  }

  // ------------------------------------------------------------------ cycle C6

  test("cycle C6: coreness 2; opposite vertices tie-break to the smallest meeting vertex") {
    // c0..c5 in a ring. c0 -> c3: two shortest paths of length 3 (via c1, c2 and via c5, c4).
    // Steps: fwd {c1, c5}; bwd {c2, c4}; fwd reaches c2 (parent c1) and c4 (parent c5). Both meet
    // with total 3; the smaller meeting vertex c2 wins: c0, c1, c2, c3. In the other direction the
    // meeting vertices are c1 and c5; c1 wins: c3, c2, c1, c0 (the same edge set).
    val cs = (0 to 5).map(i => s"c$i").toVector
    val es = cs.zip(cs.tail :+ cs.head)
    val (core, ks) = KCore.run(vertices("g", cs), unit("g", es), 10, ckpt)
    assert(byVertex[Int](core, "coreness").values.toSet == Set(2) && ks.converged)
    val got = paths(es, Seq(("fwd", "c0", "c3"), ("rev", "c3", "c0")), 6)
    assert(got("fwd") == (3, Vector("c0", "c1", "c2", "c3")))
    assert(got("rev") == (3, Vector("c3", "c2", "c1", "c0")))
  }

  // ------------------------------------------------------------------ complete graph K5

  test("complete graph K5: one component, coreness 4, one LPA community, participation 0") {
    // Every closed neighbourhood holds every label with weight 1: ties go to the smallest, k1.
    val ks5 = ids("k", 5)
    val es = for i <- ks5.indices; j <- (i + 1) until ks5.size yield (ks5(j), ks5(i))
    val v = vertices("g", ks5)
    val e = unit("g", es)
    val (labels, _) = Components.run(v, e, 10, ckpt)
    assert(byVertex[String](labels, "label").values.toSet == Set("k1"))
    val (core, _) = KCore.run(v, e, 10, ckpt)
    assert(byVertex[Int](core, "coreness").values.toSet == Set(4))
    val (lpa, ls) = Communities.run(v, e, 10, ckpt)
    assert(byVertex[String](lpa, "label").values.toSet == Set("k1"))
    assert(ls.converged && ls.changes == Vector(4L, 0L))
    val b = bridges(e, lpa.withColumnRenamed("label", "community"))
    assert(b.keySet == ks5.toSet)
    b.values.foreach { r =>
      assert(num(r, "participation") == 0.0 && num(r, "crossCommunityDegree") == 0.0)
      assert(num(r, "weightedDegree") == 4.0)
    }
    assert(paths(es, Seq(("q", "k2", "k5")), 3) == Map("q" -> (1, Vector("k2", "k5"))))
  }

  // ------------------------------------------------------------------ two cliques and a bridge

  private val cliqueA = ids("a", 4)
  private val cliqueB = ids("b", 4)
  private def k4(xs: Vector[String]) =
    for i <- xs.indices; j <- (i + 1) until xs.size yield (xs(i), xs(j))
  private val twoCliqueEdges = k4(cliqueA) ++ k4(cliqueB) ++ Seq("z" -> "a1", "z" -> "b1")
  private val twoCliqueVertices = cliqueA ++ cliqueB :+ "z"

  test("two K4 cliques joined by vertex z: LPA communities, convergence trace, exact bridges") {
    // Iteration 1 (all weights 1, self-vote 1, ties to the smallest label): a2..a4 -> a1,
    // b2..b4 -> b1, z sees {z, a1, b1} -> a1: 7 changes. Iteration 2: z scores a1 = 2 (self +
    // a1), b1 = 1 -> a1; b1 scores b1 = 4, a1 = 1 -> b1; no change. Communities {a*, z} and {b*}.
    // Bridges: z: k = 2, one edge to each community -> P = 1 - (1/4 + 1/4) = 0.5, one cross edge.
    // b1: k = 4, three edges inside, one to z's community -> P = 1 - (9/16 + 1/16) = 0.375.
    // a1: all four edges inside its community -> P = 0.
    val v = vertices("g", twoCliqueVertices)
    val e = unit("g", twoCliqueEdges)
    val (lpa, stats) = Communities.run(v, e, 10, ckpt)
    val got = byVertex[String](lpa, "label")
    assert(got == (cliqueA :+ "z").map(x => ("g", x) -> "a1").toMap ++
      cliqueB.map(x => ("g", x) -> "b1").toMap)
    assert(stats.converged && stats.iterations == 2 && stats.changes == Vector(7L, 0L))
    val b = bridges(e, lpa.withColumnRenamed("label", "community"))
    assert(math.abs(num(b("z"), "participation") - 0.5) < 1e-12)
    assert(num(b("z"), "crossCommunityDegree") == 1.0 && num(b("z"), "weightedDegree") == 2.0)
    assert(math.abs(num(b("b1"), "participation") - 0.375) < 1e-12)
    assert(num(b("b1"), "crossCommunityDegree") == 1.0)
    assert(num(b("b1"), "otherCommunitiesConnected") == 1.0)
    assert(num(b("a1"), "participation") == 0.0 && num(b("a1"), "crossCommunityDegree") == 0.0)
    assert(num(b("b2"), "participation") == 0.0)
  }

  test("two K4 cliques joined by vertex z: coreness 3 in the cliques, 2 for the bridge vertex") {
    val (core, stats) =
      KCore.run(vertices("g", twoCliqueVertices), unit("g", twoCliqueEdges), 10, ckpt)
    assert(byVertex[Int](core, "coreness") ==
      (cliqueA ++ cliqueB).map(x => ("g", x) -> 3).toMap + (("g", "z") -> 2))
    assert(stats.converged)
    // a2 -> b4: a2-a1-z-b1-b4 is the only shortest path (length 4).
    assert(paths(twoCliqueEdges, Seq(("q", "a2", "b4")), 4) ==
      Map("q" -> (4, Vector("a2", "a1", "z", "b1", "b4"))))
  }

  test("LPA non-convergence under a too-small iteration cap is reported, not hidden") {
    val v = vertices("g", twoCliqueVertices)
    val e = unit("g", twoCliqueEdges)
    val (_, stats) = Communities.run(v, e, 1, ckpt)
    assert(!stats.converged && stats.iterations == 1 && stats.changes == Vector(7L))
    val ps = ids("p", 6)
    val (_, cstats) = Components.run(vertices("g", ps), unit("g", ps.zip(ps.tail)), 1, ckpt)
    assert(!cstats.converged && cstats.iterations == 1)
  }

  // ------------------------------------------------------------------ forests and isolated

  test("forest with isolated vertices: labels, coreness 0/1, no bridge row, no cross-graph mix") {
    // g1: tree r-s, r-t, t-u; tree v-w; x and y isolated. g2: the same vertex names, only x-y.
    val names = Vector("r", "s", "t", "u", "v", "w", "x", "y")
    val v = vertices("g1", names).unionByName(vertices("g2", names))
    val e1 = Seq("s" -> "r", "r" -> "t", "u" -> "t", "w" -> "v")
    val e = unit("g1", e1).unionByName(unit("g2", Seq("y" -> "x")))
    val (labels, _) = Components.run(v, e, 10, ckpt)
    val got = byVertex[String](labels, "label")
    assert(got == Map(
      ("g1", "r") -> "r",
      ("g1", "s") -> "r",
      ("g1", "t") -> "r",
      ("g1", "u") -> "r",
      ("g1", "v") -> "v",
      ("g1", "w") -> "v",
      ("g1", "x") -> "x",
      ("g1", "y") -> "y",
      ("g2", "r") -> "r",
      ("g2", "s") -> "s",
      ("g2", "t") -> "t",
      ("g2", "u") -> "u",
      ("g2", "v") -> "v",
      ("g2", "w") -> "w",
      ("g2", "x") -> "x",
      ("g2", "y") -> "x"
    ))
    val (core, _) = KCore.run(v, e, 10, ckpt)
    val c = byVertex[Int](core, "coreness")
    assert(Seq("r", "s", "t", "u", "v", "w").forall(x => c(("g1", x)) == 1))
    assert(c(("g1", "x")) == 0 && c(("g1", "y")) == 0)
    assert(c(("g2", "x")) == 1 && c(("g2", "r")) == 0)
    val comm = labels.withColumnRenamed("label", "community")
    val b = Bridges.run(e, comm).collect().map(r => (r.getAs[String]("gk"), r.getAs[String]("id")))
    assert(b.toSet == Set(
      ("g1", "r"),
      ("g1", "s"),
      ("g1", "t"),
      ("g1", "u"),
      ("g1", "v"),
      ("g1", "w"),
      ("g2", "x"),
      ("g2", "y")
    ))
    val got2 = paths(e1, Seq(("tree", "s", "u"), ("apart", "s", "v"), ("alone", "x", "x")), 6)
    assert(got2 == Map(
      "tree" -> (3, Vector("s", "r", "t", "u")),
      "alone" -> (0, Vector("x"))
    ))
  }

  // ------------------------------------------------------------------ ordering and ties

  test("string order is UTF-8 byte order (core CanonicalOrder), not UTF-16 code-unit order") {
    // U+E000 is EE 80 80 in UTF-8; U+1D49C (a surrogate pair D835 DC9C in UTF-16) is F0 9D 92 9C.
    // UTF-8 order puts U+E000 first; Java String.compareTo would put U+1D49C first.
    val pua = "\uE000"
    val astral = "𝒜"
    assert(CanonicalOrder.compare(pua, astral) < 0 && pua.compareTo(astral) > 0)
    val (labels, _) =
      Components.run(vertices("g", Seq(astral, pua)), unit("g", Seq(astral -> pua)), 5, ckpt)
    assert(byVertex[String](labels, "label").values.toSet == Set(pua))
    val pair = SparkGraphs.of(QuerySchema, Seq(Row("q", "g", astral, pua)))
      .select(Udfs.canonicalPair(col("source"), col("target")).as("p"))
      .collect().head.getAs[Row]("p")
    assert((pair.getString(0), pair.getString(1)) == (pua, astral))
    // BFS tie: s -> t through either middle vertex; the byte-order-smallest (U+E000) wins.
    val es = Seq("s" -> pua, "s" -> astral, pua -> "t", astral -> "t")
    val got = paths(es, Seq(("q", "s", "t")), 4)
    assert(got == Map("q" -> (2, Vector("s", pua, "t"))))
  }

  test("bidirectional BFS: three equal middle vertices tie-break to the smallest") {
    val es = Seq("s" -> "m3", "s" -> "m2", "s" -> "m1", "m2" -> "t", "m3" -> "t", "m1" -> "t")
    assert(paths(es, Seq(("q", "s", "t"), ("r", "t", "s")), 4) == Map(
      "q" -> (2, Vector("s", "m1", "t")),
      "r" -> (2, Vector("t", "m1", "s"))
    ))
  }

  test("same results for reversed rows, swapped endpoints, other partitioning") {
    // One graph key holding a cycle, a K5, the two-clique graph, and a star (many label ties).
    val cyc = (0 to 5).map(i => s"c$i").toVector
    val k5 = ids("k", 5)
    val leaves = ids("l", 5)
    val es: Vector[(String, String)] =
      cyc.zip(cyc.tail :+ cyc.head) ++
        (for i <- k5.indices; j <- (i + 1) until k5.size yield (k5(i), k5(j))) ++
        twoCliqueEdges ++ leaves.map(l => ("h", l)) :+ ("c0" -> "k1")
    val vs = (cyc ++ k5 ++ twoCliqueVertices ++ leaves :+ "h" :+ "lonely").distinct
    val qs = Seq(("q1", "c3", "k4"), ("q2", "a2", "b3"), ("q3", "l1", "l4"), ("q4", "c0", "c3"))
    def all(vRows: Seq[String], eRows: Seq[(String, String)], parts: Int) =
      val v = vertices("g", vRows, parts)
      val e = unit("g", eRows, parts)
      val (cc, _) = Components.run(v, e, 30, ckpt)
      val (lp, _) = Communities.run(v, e, 30, ckpt)
      val (kc, _) = KCore.run(v, e, 30, ckpt)
      val adj = GraphFrames.adjacency(e.select("gk", "a", "b"), false)
      val (h, _) = PathLengthSample.run(v, adj, 4, 11L, 10, ckpt)
      (
        byVertex[String](cc, "label"),
        byVertex[String](lp, "label"),
        byVertex[Int](kc, "coreness"),
        paths(eRows, qs, 8, parts),
        h.collect().map(r => r.getAs[Int]("dist") -> r.getAs[Long]("pairs")).toMap
      )
    val base = all(vs, es, 1)
    val shuffled = all(vs.reverse, es.reverse.map(_.swap), 5)
    assert(base == shuffled)
    // The cross-check pins the C6 tie and the clique bridge path in the combined graph too.
    assert(base._4("q4") == (3, Vector("c0", "c1", "c2", "c3")))
    assert(base._4("q2") == (4, Vector("a2", "a1", "z", "b1", "b3")))
  }
