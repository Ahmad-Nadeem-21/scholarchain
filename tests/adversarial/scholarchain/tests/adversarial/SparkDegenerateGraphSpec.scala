package scholarchain.tests.adversarial

import org.apache.spark.sql.{DataFrame, Row}
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.spark.graph.*
import scholarchain.tests.support.{MrFixture, SparkGraphs, SparkLocal}
import scholarchain.tests.support.SparkGraphs.*

/** Phase 11 batch A, categories 7 and 8: empty and disconnected graphs, and component, k-core,
  * shortest-path and bridge answers derived by hand for graphs with ties, pendants, duplicate edge
  * rows, and self-loops. Each test states its expected values.
  */
class SparkDegenerateGraphSpec extends AnyFunSuite:
  private lazy val ckpt: Checkpointer =
    SparkLocal.session.sparkContext.setCheckpointDir(MrFixture.tempDir("spark-degen").toString)
    Checkpointer(2)

  private val noEdges = Seq.empty[(String, String)]

  private def adjacency(es: Seq[(String, String)]): DataFrame =
    GraphFrames.adjacency(unit("g", es).select("gk", "a", "b"), false)

  private def paths(es: Seq[(String, String)], qs: Seq[(String, String, String)], depth: Int) =
    val q = SparkGraphs.of(QuerySchema, qs.map((id, s, t) => Row(id, "g", s, t)))
    val (found, stats) = BidirectionalBfs.run(q, adjacency(es), depth, ckpt)
    (
      found.collect().map(r =>
        r.getAs[String]("queryId") ->
          (r.getAs[Int]("length"), r.getAs[scala.collection.Seq[String]]("nodes").toVector)
      ).toMap,
      stats
    )

  private def labels(vs: Seq[String], es: Seq[(String, String)]): Map[String, String] =
    val (l, st) = Components.run(vertices("g", vs), unit("g", es), 20, ckpt)
    assert(st.converged)
    byVertex[String](l, "label").map((k, v) => k._2 -> v)

  private def coreness(vs: Seq[String], es: Seq[(String, String)]): Map[String, Int] =
    val (c, st) = KCore.run(vertices("g", vs), unit("g", es), 20, ckpt)
    assert(st.converged)
    byVertex[Int](c, "coreness").map((k, v) => k._2 -> v)

  private def num(r: Row, c: String): Double = r.getAs[Any](c) match
    case l: Long => l.toDouble
    case i: Int => i.toDouble
    case d: Double => d

  // ------------------------------------------------------------------ empty graphs

  test("an empty graph (no vertices, no edges) gives empty results and converges at once") {
    val v = vertices("g", Seq.empty)
    val e = unit("g", noEdges)
    val (cl, cs) = Components.run(v, e, 5, ckpt)
    assert(cl.count() == 0L && cs.converged)
    val (core, ks) = KCore.run(v, e, 5, ckpt)
    assert(core.count() == 0L && ks.converged)
    val (lpa, ls) = Communities.run(v, SparkGraphs.edges("g", Seq.empty), 5, ckpt)
    assert(lpa.count() == 0L && ls.converged)
    assert(Bridges.run(
      SparkGraphs.edges("g", Seq.empty),
      communities("g", Seq.empty)
    ).count() == 0L)
  }

  test("an empty graph has no path: zero queries, and a query on missing vertices is not met") {
    val (none, s0) = paths(noEdges, Seq.empty, 4)
    assert(none.isEmpty && s0.converged)
    val (missing, s1) = paths(noEdges, Seq(("q", "x", "y")), 4)
    assert(missing.isEmpty && !s1.converged)
  }

  test("an empty graph has an empty path-length histogram and no per-graph row") {
    val (hist, per) =
      PathLengthSample.run(vertices("g", Seq.empty), adjacency(noEdges), 3, 7L, 5, ckpt)
    assert(hist.count() == 0L && per.count() == 0L)
  }

  test("vertices with no edges: each is its own component, coreness 0, own community, no bridge") {
    val vs = Seq("i1", "i2", "i3")
    assert(labels(vs, noEdges) == Map("i1" -> "i1", "i2" -> "i2", "i3" -> "i3"))
    assert(coreness(vs, noEdges) == Map("i1" -> 0, "i2" -> 0, "i3" -> 0))
    val (lpa, _) = Communities.run(vertices("g", vs), SparkGraphs.edges("g", Seq.empty), 5, ckpt)
    assert(byVertex[String](lpa, "label").map((k, v) => k._2 -> v) ==
      Map("i1" -> "i1", "i2" -> "i2", "i3" -> "i3"))
    val comm = communities("g", vs.map(x => x -> s"C$x"))
    assert(Bridges.run(SparkGraphs.edges("g", Seq.empty), comm).count() == 0L)
  }

  test("vertices with no edges: sampled paths have no pairs, three sources, not truncated") {
    val vs = vertices("g", Seq("i1", "i2", "i3"))
    val (hist, per) = PathLengthSample.run(vs, adjacency(noEdges), 3, 7L, 5, ckpt)
    assert(hist.count() == 0L)
    val p = per.collect().head
    assert(p.getAs[Long]("sources") == 3L && !p.getAs[Boolean]("truncated"))
  }

  test("a path query from a vertex to itself is the zero-length path") {
    val (got, _) = paths(Seq("a" -> "b"), Seq(("self", "a", "a")), 3)
    assert(got == Map("self" -> (0, Vector("a"))))
  }

  // ------------------------------------------------------------------ disconnected graphs

  private val triangle = Seq("t1" -> "t2", "t2" -> "t3", "t1" -> "t3")
  private val vs3 = Seq("t1", "t2", "t3", "e1", "e2", "i1")
  private val es3 = triangle :+ ("e1" -> "e2")

  test("triangle + edge + isolated vertex: three components labelled by their smallest vertex") {
    val l = labels(vs3, es3)
    assert(l == Map(
      "t1" -> "t1",
      "t2" -> "t1",
      "t3" -> "t1",
      "e1" -> "e1",
      "e2" -> "e1",
      "i1" -> "i1"
    ))
    assert(l.values.toSet.size == 3)
  }

  test("triangle + edge + isolated vertex: coreness 2 / 1 / 0") {
    assert(coreness(vs3, es3) == Map(
      "t1" -> 2,
      "t2" -> 2,
      "t3" -> 2,
      "e1" -> 1,
      "e2" -> 1,
      "i1" -> 0
    ))
  }

  test("paths: found inside a component, never found across components or to an isolated vertex") {
    val (got, stats) =
      paths(es3, Seq(("in", "t1", "t3"), ("across", "t1", "e2"), ("iso", "i1", "t1")), 6)
    assert(got == Map("in" -> (1, Vector("t1", "t3"))))
    assert(!stats.converged)
  }

  test("sampled path lengths over a disconnected graph count only pairs inside components") {
    // All six vertices sampled. Triangle: 3 sources x 2 reached at distance 1 = 6 ordered pairs.
    // Edge: 2 ordered pairs. Isolated: none. So d1 = 8 and nothing else.
    val (hist, per) = PathLengthSample.run(vertices("g", vs3), adjacency(es3), 6, 1L, 6, ckpt)
    assert(hist.collect().map(r => r.getAs[Int]("dist") -> r.getAs[Long]("pairs")).toMap ==
      Map(1 -> 8L))
    assert(per.collect().head.getAs[Long]("sources") == 6L)
  }

  // ------------------------------------------------------------------ k-core with ties and pendants

  test("triangle with one pendant vertex: coreness 2 for the triangle, 1 for the pendant") {
    val es = triangle :+ ("p" -> "t1")
    assert(coreness(
      Seq("t1", "t2", "t3", "p"),
      es
    ) == Map("t1" -> 2, "t2" -> 2, "t3" -> 2, "p" -> 1))
  }

  test("K4 minus one edge: every vertex has coreness 2 although two have degree 3") {
    // a-b, b-c, c-d, d-a, a-c. a and c have degree 3 but only two neighbours of degree >= 3 are
    // missing, so the 3-core is empty and the whole graph is the 2-core.
    val es = Seq("a" -> "b", "b" -> "c", "c" -> "d", "a" -> "d", "a" -> "c")
    assert(coreness(Seq("a", "b", "c", "d"), es) == Map("a" -> 2, "b" -> 2, "c" -> 2, "d" -> 2))
  }

  test("K4 with a two-vertex tail: coreness 3 in the clique, 1 on the tail") {
    val k = Seq("k1", "k2", "k3", "k4")
    val es = for i <- k.indices; j <- i + 1 until k.size yield k(i) -> k(j)
    val all = es ++ Seq("k1" -> "m1", "m1" -> "m2")
    assert(coreness(k ++ Seq("m1", "m2"), all) == Map(
      "k1" -> 3,
      "k2" -> 3,
      "k3" -> 3,
      "k4" -> 3,
      "m1" -> 1,
      "m2" -> 1
    ))
  }

  test("two triangles joined by one edge: one component, every vertex has coreness 2") {
    val es = triangle ++ Seq("u1" -> "u2", "u2" -> "u3", "u1" -> "u3") :+ ("t3" -> "u1")
    val vs = Seq("t1", "t2", "t3", "u1", "u2", "u3")
    assert(labels(vs, es).values.toSet == Set("t1"))
    assert(coreness(vs, es).values.toSet == Set(2))
    // The joining edge is the only route: t1 to u3 is t1 - t3 - u1 - u3.
    val (got, _) = paths(es, Seq(("q", "t1", "u3")), 6)
    assert(got == Map("q" -> (3, Vector("t1", "t3", "u1", "u3"))))
  }

  // ------------------------------------------------------------------ bridge scores, by hand

  test("two triangles joined by a weight-3 edge: participation of the endpoints is exactly 0.48") {
    // Communities X = t*, Y = u*. t3 has weight 1 + 1 inside X and 3 to u1 in Y: k = 5,
    // P = 1 - (2/5)^2 - (3/5)^2 = 1 - 13/25 = 0.48. The other four vertices keep all weight in
    // their own community: P = 0.
    val e = SparkGraphs.edges(
      "g",
      Seq(
        ("t1", "t2", 1L),
        ("t2", "t3", 1L),
        ("t1", "t3", 1L),
        ("u1", "u2", 1L),
        ("u2", "u3", 1L),
        ("u1", "u3", 1L),
        ("t3", "u1", 3L)
      )
    )
    val comm = communities(
      "g",
      Seq("t1", "t2", "t3").map(_ -> "X") ++ Seq("u1", "u2", "u3").map(_ -> "Y")
    )
    val b = Bridges.run(e, comm).collect().map(r => r.getAs[String]("id") -> r).toMap
    Seq("t3", "u1").foreach { x =>
      assert(math.abs(num(b(x), "participation") - 0.48) < 1e-12, x)
      assert(num(b(x), "weightedDegree") == 5.0 && num(b(x), "crossCommunityWeight") == 3.0)
      assert(num(b(x), "crossCommunityDegree") == 1.0 && num(
        b(x),
        "otherCommunitiesConnected"
      ) == 1.0)
    }
    Seq("t1", "t2", "u2", "u3").foreach { x =>
      assert(num(b(x), "participation") == 0.0 && num(b(x), "crossCommunityWeight") == 0.0, x)
    }
  }

  test("a vertex whose weight splits evenly over two communities has participation exactly 0.5") {
    val e = unit("g", Seq("c" -> "x", "c" -> "y"))
    val comm = communities("g", Seq("c" -> "A", "x" -> "A", "y" -> "B"))
    val b = Bridges.run(e, comm).collect().map(r => r.getAs[String]("id") -> r).toMap
    assert(math.abs(num(b("c"), "participation") - 0.5) < 1e-12)
    assert(num(b("c"), "otherCommunitiesConnected") == 1.0)
  }

  // ------------------------------------------------------------------ duplicate rows and self-loops

  test("duplicate rows of one edge change no component label and no shortest path") {
    val es = Seq("a" -> "b", "a" -> "b", "b" -> "a", "b" -> "c")
    assert(labels(Seq("a", "b", "c"), es) == Map("a" -> "a", "b" -> "a", "c" -> "a"))
    val (got, _) = paths(es, Seq(("q", "a", "c")), 4)
    assert(got == Map("q" -> (2, Vector("a", "b", "c"))))
  }

  test("a self-loop changes no component label and no shortest path") {
    val es = Seq("a" -> "a", "a" -> "b", "b" -> "c", "c" -> "c")
    assert(labels(Seq("a", "b", "c"), es) == Map("a" -> "a", "b" -> "a", "c" -> "a"))
    val (got, _) = paths(es, Seq(("q", "a", "c")), 4)
    assert(got == Map("q" -> (2, Vector("a", "b", "c"))))
  }

  test("KNOWN DEFECT D-A3: duplicate rows of one edge do not raise coreness (simple graph)") {
    // Path a - b - c written with the edge a-b three times. KCore documents "degree (distinct
    // neighbours)" and "coreness of the simple graph", so the answer must be 1, 1, 1.
    val es = Seq("a" -> "b", "a" -> "b", "b" -> "a", "b" -> "c")
    assert(coreness(Seq("a", "b", "c"), es) == Map("a" -> 1, "b" -> 1, "c" -> 1))
  }

  test("KNOWN DEFECT D-A3: a vertex with only a self-loop has coreness 0 (simple graph)") {
    assert(coreness(Seq("s"), Seq("s" -> "s")) == Map("s" -> 0))
  }

  test("KNOWN DEFECT D-A3: a self-loop on a path end does not raise coreness") {
    val es = Seq("a" -> "a", "a" -> "b", "b" -> "c")
    assert(coreness(Seq("a", "b", "c"), es) == Map("a" -> 1, "b" -> 1, "c" -> 1))
  }
