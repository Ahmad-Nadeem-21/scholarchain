package scholarchain.er.policy

import scala.collection.mutable

/** An undirected simple graph of ACCEPTED edges, with what the component-consistency post-pass
  * needs (review A4):
  *   - connected components;
  *   - the biconnected blocks of the edges (iterative Tarjan, no recursion);
  *   - the block-vertex tree of each component, rooted at its smallest vertex.
  *
  * An edge lies on some simple path between vertices u and v exactly when its block lies on the
  * block-vertex-tree path between u and v. Downgrading the edges of those blocks therefore
  * disconnects u from v, and every other edge stays untouched.
  *
  * Cost (corrected in review-03 R3): building is O((V + E) log(V + E)) for the sorted vertex index
  * and adjacency, plus O(V + E) for components, blocks, the block-vertex tree, and the per-block
  * edge lists. One path query (blocksBetween) walks the tree path between its vertices, which is no
  * longer than 2b + 1 nodes for the b blocks it returns. `blocksConnecting` over t terminals costs
  * the sum of the t - 1 paths from the first terminal. `edgesIn` costs O(m log m) for the m edges
  * it returns. Everything is deterministic: vertices are indexed in sorted ID order, edges in the
  * given order, adjacency by neighbor index.
  *
  * @param edges
  *   (edgeId, endpoint, endpoint), no self-loops and no repeated vertex pair
  */
final class ComponentGraph(edges: Vector[(String, String, String)]):
  val vertices: Vector[String] = edges.flatMap(e => Vector(e._2, e._3)).distinct.sorted
  private val index: Map[String, Int] = vertices.zipWithIndex.toMap
  private val n = vertices.size
  private val ends: Vector[(Int, Int)] = edges.map(e => (index(e._2), index(e._3)))

  private val adj: Array[Array[(Int, Int)]] =
    val b = Array.fill(n)(Vector.newBuilder[(Int, Int)])
    ends.zipWithIndex.foreach { case ((a, c), e) =>
      b(a) += (c -> e)
      b(c) += (a -> e)
    }
    b.map(_.result().sortBy(_._1).toArray)

  def indexOf(id: String): Option[Int] = index.get(id)
  def edgeId(e: Int): String = edges(e)._1

  /** Component number of each vertex; components are numbered in order of their smallest vertex. */
  val componentOf: Array[Int] =
    val comp = Array.fill(n)(-1)
    var next = 0
    for r <- 0 until n if comp(r) == -1 do
      val q = mutable.Queue(r)
      comp(r) = next
      while q.nonEmpty do
        val v = q.dequeue()
        adj(v).foreach((w, _) =>
          if comp(w) == -1 then
            comp(w) = next
            q.enqueue(w)
        )
      next += 1
    comp

  /** Vertex indices per component, ascending. */
  val components: Vector[Vector[Int]] =
    (0 until n).toVector.groupBy(componentOf(_)).toVector.sortBy(_._1).map(_._2.sorted)

  /** Block number of each edge (biconnected components, iterative Tarjan). */
  val blockOf: Array[Int] =
    val disc = Array.fill(n)(-1)
    val low = Array.fill(n)(0)
    val block = Array.fill(ends.size)(-1)
    val stack = mutable.ArrayBuffer.empty[Int]
    var time = 0
    var nb = 0
    for r <- 0 until n if disc(r) == -1 do
      disc(r) = time
      low(r) = time
      time += 1
      // Frames: vertex, the tree edge that reached it, next adjacency position.
      val fv = mutable.ArrayBuffer(r)
      val fe = mutable.ArrayBuffer(-1)
      val fi = mutable.ArrayBuffer(0)
      while fv.nonEmpty do
        val top = fv.size - 1
        val v = fv(top)
        if fi(top) < adj(v).length then
          val (w, e) = adj(v)(fi(top))
          fi(top) += 1
          if e != fe(top) then
            if disc(w) == -1 then
              stack += e
              disc(w) = time
              low(w) = time
              time += 1
              fv += w
              fe += e
              fi += 0
            else if disc(w) < disc(v) then
              stack += e
              low(v) = math.min(low(v), disc(w))
        else
          val treeEdge = fe(top)
          fv.remove(top)
          fe.remove(top)
          fi.remove(top)
          if fv.nonEmpty then
            val u = fv(fv.size - 1)
            low(u) = math.min(low(u), low(v))
            if low(v) >= disc(u) then
              var done = false
              while !done do
                val x = stack.remove(stack.size - 1)
                block(x) = nb
                done = x == treeEdge
              nb += 1
    block

  val blockCount: Int = blockOf.foldLeft(0)((m, b) => math.max(m, b + 1))

  // Block-vertex tree: node i < n is vertex i, node n + b is block b.
  private val (parent, depth): (Array[Int], Array[Int]) =
    val nodes = n + blockCount
    val tadj = Array.fill(nodes)(mutable.LinkedHashSet.empty[Int])
    ends.zipWithIndex.foreach { case ((a, c), e) =>
      val b = n + blockOf(e)
      tadj(a) += b
      tadj(b) += a
      tadj(c) += b
      tadj(b) += c
    }
    val sorted = tadj.map(_.toArray.sorted)
    val par = Array.fill(nodes)(-1)
    val dep = Array.fill(nodes)(-1)
    components.foreach { comp =>
      val root = comp.head
      dep(root) = 0
      val q = mutable.Queue(root)
      while q.nonEmpty do
        val x = q.dequeue()
        sorted(x).foreach(y =>
          if dep(y) == -1 then
            dep(y) = dep(x) + 1
            par(y) = x
            q.enqueue(y)
        )
    }
    (par, dep)

  /** Blocks on the block-vertex-tree path between two vertices of one component. */
  def blocksBetween(u: Int, v: Int): Set[Int] =
    require(componentOf(u) == componentOf(v), "vertices are in different components")
    val acc = Set.newBuilder[Int]
    def visit(x: Int): Unit = if x >= n then acc += x - n
    var (x, y) = (u, v)
    while depth(x) > depth(y) do
      visit(x)
      x = parent(x)
    while depth(y) > depth(x) do
      visit(y)
      y = parent(y)
    while x != y do
      visit(x)
      visit(y)
      x = parent(x)
      y = parent(y)
    visit(x)
    acc.result()

  /** Blocks of the smallest subtree connecting the terminals (one component): the union of the
    * paths from the first terminal to each other one.
    */
  def blocksConnecting(terminals: Vector[Int]): Set[Int] =
    terminals.distinct match
      case t0 +: rest => rest.foldLeft(Set.empty[Int])((s, t) => s ++ blocksBetween(t0, t))
      case _ => Set.empty

  /** Edge indices of each block, ascending, built once (review-03 R3). */
  private val blockEdges: Array[Array[Int]] =
    val b = Array.fill(blockCount)(mutable.ArrayBuilder.make[Int])
    blockOf.indices.foreach(e => b(blockOf(e)) += e)
    b.map(_.result())

  /** Edge indices in the given blocks, ascending. Cost O(m log m) for the m edges returned, from
    * the per-block lists; it never scans the other edges (review-03 R3).
    */
  def edgesIn(blocks: Set[Int]): Vector[Int] = edgesInCounted(blocks)._1

  /** `edgesIn` together with the work it did (test instrumentation, review-05 m1-r04). The work is
    * counted at data access, not on the output: one unit per per-block edge array read plus one per
    * entry in that array. For a request of k blocks holding m edges the work is exactly k + m, so a
    * test can assert it against the requested blocks. A form that scans every edge per call does
    * not read the per-block arrays this way, so its count cannot equal k + m without being faked.
    *
    * Limitation: this counter lives inside the implementation, so it only certifies the current
    * implementation. A rewrite that drops or fakes it is caught only by the wall-clock bound in
    * PolicyV2Spec ("review-03 R3"). The output is identical to the uninstrumented form.
    */
  private[er] def edgesInCounted(blocks: Set[Int]): (Vector[Int], Long) =
    var work = 0L
    val acc = Vector.newBuilder[Int]
    blocks.foreach { b =>
      val es = blockEdges(b)
      work += 1L + es.length
      acc ++= es
    }
    (acc.result().sorted, work)
