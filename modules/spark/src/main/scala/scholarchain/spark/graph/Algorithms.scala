package scholarchain.spark.graph

import org.apache.spark.sql.{Column, DataFrame}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.*

// Distributed graph algorithms over DataFrames (Spark SQL only; no GraphX or GraphFrames).
//
// Every algorithm works on many graphs at once: each row carries a graph key `gk` (a year-window
// key such as "2019-2021", or "identity" for identity clustering), and every join and grouping
// includes `gk`. Nothing is collected to the driver except per-iteration change counts.
//
// Input conventions:
//   vertices: (gk: string, id: string), one row per vertex
//   edges:    (gk: string, a: string, b: string[, w: long]), undirected, one row per vertex pair,
//             a != b. Every edge endpoint must be a vertex (callers check this invariant).

/** What one iterative algorithm did: iterations run, whether it reached a fixed point, and the
  * number of vertices whose state changed in each iteration.
  */
final case class IterationStats(
    algorithm: String,
    iterations: Int,
    converged: Boolean,
    changes: Vector[Long]
)

/** Truncates lineage in iterative loops. Every `interval`-th iteration writes a reliable checkpoint
  * to the configured checkpoint directory; other iterations use a local checkpoint (executor
  * storage). Both cut the logical plan, so plan size stays bounded.
  *
  * Limitation of local checkpoints (review m3): their blocks live only on the executor that
  * computed them and lineage before them is cut, so losing that executor (spot interruption, node
  * decommissioning, dynamic-allocation removal) before the next reliable checkpoint fails the job;
  * it cannot recompute. The run then ends without a completion marker and is rerun with the next
  * `attempt`. On capacity that can lose executors, set `checkpointInterval` to 1 (every iteration
  * reliable).
  */
final class Checkpointer(interval: Int):
  require(interval >= 1, "checkpoint interval must be >= 1")
  def apply(df: DataFrame, iteration: Int): DataFrame =
    Checkpointer.resetEstimate(
      if iteration % interval == 0 then df.checkpoint(true) else df.localCheckpoint(true)
    )

object Checkpointer:
  /** Spark's checkpointed relation keeps the size estimate of the plan it replaced, and the default
    * (non-CBO) estimate of a join is the product of its children's estimates. An iterative loop
    * that joins the previous checkpoint with something derived from it therefore squares the
    * estimate every iteration and fails with "BigInteger would overflow supported range" after
    * about thirty iterations, whatever the data size (found on the real n10000 rehearsal).
    * Re-wrapping the checkpointed RDD gives a relation with Spark's flat default estimate, so the
    * estimate no longer compounds. The data and the cut lineage are unchanged; nothing is
    * collected.
    */
  def resetEstimate(checkpointed: DataFrame): DataFrame =
    checkpointed.sparkSession.createDataFrame(checkpointed.rdd, checkpointed.schema)

/** Number of vertices whose state column differs between two iterations. */
object Changes:
  def count(next: DataFrame, prev: DataFrame, column: String): Long =
    next.select(col("gk"), col("id"), col(column).as("cur"))
      .join(prev.select(col("gk"), col("id"), col(column).as("prev")), Seq("gk", "id"))
      .where(col("cur") =!= col("prev")).count()

object GraphFrames:
  /** Both directions of every undirected edge: (gk, src, dst[, w]). */
  def adjacency(edges: DataFrame, weighted: Boolean): DataFrame =
    val extra = if weighted then Seq(col("w")) else Seq.empty
    val fwd = edges.select((Seq(col("gk"), col("a").as("src"), col("b").as("dst")) ++ extra)*)
    val bwd = edges.select((Seq(col("gk"), col("b").as("src"), col("a").as("dst")) ++ extra)*)
    fwd.unionByName(bwd)

/** Connected components by minimum-label propagation with pointer jumping.
  *
  * Every vertex starts with its own ID as label. In each iteration a vertex takes the minimum of
  * its label and its neighbours' labels, then jumps to the label of that label (the label is a
  * vertex of the same component, so this is safe and shortens chains). Labels only decrease and
  * stay inside the component, so at the fixed point every vertex holds the smallest vertex ID of
  * its component (string order = UTF-8 byte order = core CanonicalOrder). Iterations are bounded by
  * the component diameter; `maxIterations` caps them and the result reports non-convergence.
  *
  * Shuffles per iteration: one join of adjacency with labels, one aggregation by (gk, id), one join
  * for pointer jumping, one join to count changes.
  */
object Components:
  def run(
      vertices: DataFrame,
      edges: DataFrame,
      maxIterations: Int,
      ckpt: Checkpointer
  ): (DataFrame, IterationStats) =
    val adj = GraphFrames.adjacency(edges.select("gk", "a", "b"), weighted = false).persist()
    var labels = ckpt(vertices.select(col("gk"), col("id"), col("id").as("label")), 0)
    val changes = Vector.newBuilder[Long]
    var i = 0
    var converged = false
    while !converged && i < maxIterations do
      i += 1
      val viaEdges = adj.join(labels.withColumnRenamed("id", "src"), Seq("gk", "src"))
        .select(col("gk"), col("dst").as("id"), col("label"))
      val minLabel = viaEdges.unionByName(labels).groupBy("gk", "id")
        .agg(min("label").as("label"))
      // Pointer jumping: the old label of the vertex named by the new label.
      val old = labels.select(col("gk"), col("id").as("label"), col("label").as("jl"))
      val jumped = minLabel.join(old, Seq("gk", "label"), "left").select(
        col("gk"),
        col("id"),
        least(col("label"), coalesce(col("jl"), col("label"))).as("label")
      )
      val next = ckpt(jumped, i)
      val changed = Changes.count(next, labels, "label")
      changes += changed
      labels = next
      converged = changed == 0
    adj.unpersist()
    (labels, IterationStats("connected-components", i, converged, changes.result()))

/** Communities by synchronous weighted label propagation with deterministic tie-breaking.
  *
  * Every vertex starts with its own ID as label. In each iteration a vertex scores every label in
  * its closed neighbourhood: each neighbour votes for its label with the edge weight (joint
  * publication count), and the vertex votes for its own current label with the weight of its
  * heaviest edge (a damping self-vote that stops the two-vertex swap oscillation of synchronous
  * propagation). The vertex adopts the highest-scoring label; ties go to the smallest label (UTF-8
  * byte order). Isolated vertices keep their own label. Labels never cross components.
  *
  * Synchronous propagation is not guaranteed to converge on every graph; `maxIterations` caps it
  * and the stats record convergence and the change count of every iteration.
  */
object Communities:
  def run(
      vertices: DataFrame,
      edges: DataFrame,
      maxIterations: Int,
      ckpt: Checkpointer
  ): (DataFrame, IterationStats) =
    val adj = GraphFrames.adjacency(edges.select("gk", "a", "b", "w"), weighted = true).persist()
    val selfWeight = adj.groupBy("gk", "src").agg(max("w").as("sw"))
      .withColumnRenamed("src", "id").persist()
    var labels = ckpt(vertices.select(col("gk"), col("id"), col("id").as("label")), 0)
    val changes = Vector.newBuilder[Long]
    var i = 0
    var converged = false
    while !converged && i < maxIterations do
      i += 1
      val neighbourVotes = adj.join(labels.withColumnRenamed("id", "src"), Seq("gk", "src"))
        .select(col("gk"), col("dst").as("id"), col("label"), col("w"))
      val selfVotes = labels.join(selfWeight, Seq("gk", "id"), "left")
        .select(col("gk"), col("id"), col("label"), coalesce(col("sw"), lit(0L)).as("w"))
      val scored = neighbourVotes.unionByName(selfVotes).groupBy("gk", "id", "label")
        .agg(sum("w").as("score"))
      val rank = Window.partitionBy("gk", "id").orderBy(col("score").desc, col("label").asc)
      val best = scored.withColumn("r", row_number().over(rank)).where(col("r") === 1)
        .select("gk", "id", "label")
      val next = ckpt(best, i)
      val changed = Changes.count(next, labels, "label")
      changes += changed
      labels = next
      converged = changed == 0
    adj.unpersist()
    selfWeight.unpersist()
    (labels, IterationStats("label-propagation", i, converged, changes.result()))

/** Coreness (k-core index) by distributed h-index iteration.
  *
  * Justified alternative to sequential peeling (which needs one global pass per removal round):
  * each vertex starts with its degree (distinct neighbours) as estimate, and in each iteration
  * replaces it by the h-index of its neighbours' estimates (the largest h such that at least h
  * neighbours have estimate >= h), never increasing. Lü, Zhou, Zhang and Stanley, "The H-index of a
  * network node and its relation to degree and coreness", Nature Communications 7:10168 (2016),
  * prove that this sequence converges to the coreness from any start at the degree; Montresor, De
  * Pellegrini and Miorandi (IEEE TPDS 2013) use the same locality for distributed k-core
  * decomposition. Known graph tests check the result against sequential peeling. Isolated vertices
  * have coreness 0. Edge weights are ignored (coreness of the simple graph).
  */
object KCore:
  def run(
      vertices: DataFrame,
      edges: DataFrame,
      maxIterations: Int,
      ckpt: Checkpointer
  ): (DataFrame, IterationStats) =
    // Simple graph: drop self-loops and collapse duplicate rows of one undirected edge, so the
    // degree below counts distinct neighbours (review D-A3).
    val adj = GraphFrames.adjacency(edges.select("gk", "a", "b"), weighted = false)
      .where(col("src") =!= col("dst")).distinct().persist()
    val degree = adj.groupBy("gk", "src").agg(count(lit(1)).as("deg"))
      .withColumnRenamed("src", "id")
    var est = ckpt(
      vertices.select("gk", "id").join(degree, Seq("gk", "id"), "left")
        .select(col("gk"), col("id"), coalesce(col("deg"), lit(0L)).cast("long").as("k")),
      0
    )
    val changes = Vector.newBuilder[Long]
    var i = 0
    var converged = false
    while !converged && i < maxIterations do
      i += 1
      val nbr = adj.join(est.withColumnRenamed("id", "dst"), Seq("gk", "dst"))
        .select(col("gk"), col("src").as("id"), col("k").as("e"))
      val ranked = nbr.withColumn(
        "r",
        row_number().over(Window.partitionBy("gk", "id").orderBy(col("e").desc))
      )
      val h = ranked.groupBy("gk", "id")
        .agg(max(when(col("e") >= col("r"), col("r")).otherwise(lit(0))).cast("long").as("h"))
      val next = ckpt(
        est.join(h, Seq("gk", "id"), "left")
          .select(col("gk"), col("id"), least(col("k"), coalesce(col("h"), lit(0L))).as("k")),
        i
      )
      val changed = Changes.count(next, est, "k")
      changes += changed
      est = next
      converged = changed == 0
    adj.unpersist()
    (
      est.select(col("gk"), col("id"), col("k").cast("int").as("coreness")),
      IterationStats("k-core-h-index", i, converged, changes.result())
    )

/** Bounded bidirectional breadth-first search for selected vertex pairs, as joins.
  *
  * queries: (queryId, gk, source, target), with source and target vertices of graph gk. Searches
  * run for all queries at once. Forward (from source) and backward (from target) frontiers expand
  * alternately, one BFS level per step; a query stops expanding once the two visited sets meet. The
  * first meeting happens at total depth L = the shortest-path length, and the meeting vertex with
  * the smallest forward+backward distance (ties: smallest vertex ID) lies on a shortest path. Each
  * newly visited vertex records the smallest parent ID among the frontier vertices that reached it,
  * so the reconstructed path is deterministic. Total depth is capped at `maxDepth`; a query not met
  * within it is DEPTH_EXCEEDED. No all-pairs computation and no driver collection: visited sets are
  * DataFrames (bounded by the explored part of the component).
  *
  * Output: (queryId, gk, length, nodes: array<string> from source to target) for met queries.
  * Stats: `converged` is true when every query met within `maxDepth` (also when the last meeting
  * happens on the final allowed step), false when at least one query stayed unmet.
  */
object BidirectionalBfs:
  def run(
      queries: DataFrame,
      adjacency: DataFrame,
      maxDepth: Int,
      ckpt: Checkpointer
  ): (DataFrame, IterationStats) =
    val q = queries.select("queryId", "gk", "source", "target").persist()
    var fwd = ckpt(
      q.select(
        col("queryId"),
        col("gk"),
        col("source").as("node"),
        lit(0).as("dist"),
        lit(null).cast("string").as("parent")
      ),
      0
    )
    var bwd = ckpt(
      q.select(
        col("queryId"),
        col("gk"),
        col("target").as("node"),
        lit(0).as("dist"),
        lit(null).cast("string").as("parent")
      ),
      0
    )
    var fFront = fwd
    var bFront = bwd
    var fDepth = 0
    var bDepth = 0
    def met(f: DataFrame, b: DataFrame): DataFrame =
      f.select("queryId", "node").join(b.select("queryId", "node"), Seq("queryId", "node"))
        .select("queryId").distinct()
    def expand(front: DataFrame, visited: DataFrame, unmet: DataFrame, d: Int): DataFrame =
      front.select("queryId", "gk", "node").join(unmet, Seq("queryId"))
        .join(adjacency.select(col("gk"), col("src").as("node"), col("dst")), Seq("gk", "node"))
        .select(col("queryId"), col("gk"), col("dst").as("reached"), col("node").as("via"))
        .groupBy("queryId", "gk", "reached").agg(min("via").as("parent"))
        .withColumnRenamed("reached", "node")
        .join(visited.select("queryId", "node"), Seq("queryId", "node"), "left_anti")
        .select(col("queryId"), col("gk"), col("node"), lit(d).as("dist"), col("parent"))
    val changes = Vector.newBuilder[Long]
    var step = 0
    var done = false
    while !done && step < maxDepth do
      val unmet = q.select("queryId").join(met(fwd, bwd), Seq("queryId"), "left_anti").persist()
      if unmet.isEmpty then done = true
      else
        step += 1
        if step % 2 == 1 then
          fDepth += 1
          val next = ckpt(expand(fFront, fwd, unmet, fDepth), step)
          fwd = ckpt(fwd.unionByName(next), step)
          fFront = next
          changes += next.count()
        else
          bDepth += 1
          val next = ckpt(expand(bFront, bwd, unmet, bDepth), step)
          bwd = ckpt(bwd.unionByName(next), step)
          bFront = next
          changes += next.count()
      unmet.unpersist()
    // `converged` means every query met (review n1): the loop can also stop at the depth cap
    // right after the last unmet query met, so check once more instead of reporting "capped".
    if !done then
      done = q.select("queryId").join(met(fwd, bwd), Seq("queryId"), "left_anti").isEmpty
    // Best meeting vertex per query: smallest total distance, then smallest vertex ID.
    val meet = fwd.select(col("queryId"), col("node"), col("dist").as("df"))
      .join(bwd.select(col("queryId"), col("node"), col("dist").as("db")), Seq("queryId", "node"))
      .withColumn("len", col("df") + col("db"))
    val bestMeet = meet.withColumn(
      "r",
      row_number().over(Window.partitionBy("queryId").orderBy(col("len"), col("node")))
    ).where(col("r") === 1).select("queryId", "node", "df", "db", "len").persist()
    // Walk parent pointers from the meeting vertex back to the source and to the target.
    def walk(visited: DataFrame, startDist: String, positionOf: Column => Column): DataFrame =
      var chain = bestMeet.select(col("queryId"), col("node"), col(startDist).as("dist"))
      var acc = chain
      var k = 0
      while k < maxDepth do
        k += 1
        chain = chain.where(col("dist") > 0).join(
          visited.select(col("queryId"), col("node"), col("parent")),
          Seq("queryId", "node")
        ).select(col("queryId"), col("parent").as("node"), (col("dist") - 1).as("dist"))
        acc = acc.unionByName(chain)
      acc.join(bestMeet.select("queryId", "len"), Seq("queryId"))
        .select(col("queryId"), col("node"), positionOf(col("dist")).as("pos"))
    val fwdChain = walk(fwd, "df", d => d)
    val bwdChain = walk(bwd, "db", d => col("len") - d)
    val positioned = fwdChain.unionByName(bwdChain).distinct()
    val paths = positioned.groupBy("queryId")
      .agg(array_sort(collect_list(struct(col("pos"), col("node")))).as("steps"))
      .select(col("queryId"), transform(col("steps"), s => s.getField("node")).as("nodes"))
      .join(bestMeet.select(col("queryId"), col("len").as("length")), Seq("queryId"))
      .join(q.select("queryId", "gk"), Seq("queryId"))
      .select("queryId", "gk", "length", "nodes")
    (paths, IterationStats("bidirectional-bfs", step, done, changes.result()))

/** Sampled single-source BFS for average path length and effective diameter.
  *
  * For each graph gk, the `samples` vertices with the smallest xxhash64(seed, id) are BFS sources
  * (a deterministic, seeded uniform sample). BFS runs from all sources at once, as joins, up to
  * `maxDepth` levels. The result is the histogram of shortest distances (> 0) from the sampled
  * sources to every vertex they reach: (gk, dist, pairs). Only this histogram is aggregated; the
  * visited sets stay distributed. If a frontier is still non-empty at `maxDepth`, distances are
  * truncated (reported per graph as `truncated`), so the averages are lower bounds. `truncated` is
  * conservative (review n2): it is true whenever the frontier at `maxDepth` is non-empty, even if
  * no unvisited vertex lies beyond it (checking that would need one more expansion).
  */
object PathLengthSample:
  def run(
      vertices: DataFrame,
      adjacency: DataFrame,
      samples: Int,
      seed: Long,
      maxDepth: Int,
      ckpt: Checkpointer
  ): (DataFrame, DataFrame) =
    val order = Window.partitionBy("gk").orderBy(col("h"), col("id"))
    val sources = vertices.withColumn("h", xxhash64(lit(seed), col("id")))
      .withColumn("r", row_number().over(order)).where(col("r") <= samples)
      .select(col("gk"), col("id").as("srcId"))
    var visited = ckpt(
      sources.select(col("gk"), col("srcId"), col("srcId").as("node"), lit(0).as("dist")),
      0
    )
    var frontier = visited
    var d = 0
    var empty = false
    while !empty && d < maxDepth do
      d += 1
      val next = frontier.join(adjacency.withColumnRenamed("src", "node"), Seq("gk", "node"))
        .select(col("gk"), col("srcId"), col("dst").as("node")).distinct()
        .join(visited.select("gk", "srcId", "node"), Seq("gk", "srcId", "node"), "left_anti")
        .select(col("gk"), col("srcId"), col("node"), lit(d).as("dist"))
      frontier = ckpt(next, d)
      visited = ckpt(visited.unionByName(frontier), d)
      empty = frontier.isEmpty
    val histogram = visited.where(col("dist") > 0).groupBy("gk", "dist")
      .agg(count(lit(1)).as("pairs"))
    val truncated = frontier.groupBy("gk").agg(count(lit(1)).as("openFrontier"))
    val sampled = sources.groupBy("gk").agg(count(lit(1)).as("sources"))
    val perGraph = sampled.join(truncated, Seq("gk"), "left")
      .select(
        col("gk"),
        col("sources"),
        (coalesce(col("openFrontier"), lit(0L)) > 0 && lit(d >= maxDepth)).as("truncated")
      )
    (histogram, perGraph)

/** Bridge measures of each vertex relative to a community assignment (weighted).
  *
  * For vertex i with weighted degree k_i (sum of its edge weights) and k_is (weight of its edges to
  * community s, its own community included), the participation coefficient is P_i = 1 - sum_s (k_is
  * / k_i)^2 (Guimerà and Amaral, Nature 433:895, 2005). It is 0 when all of i's collaboration
  * weight stays in one community and approaches 1 when it is spread evenly over many. Also
  * reported: edges and weight to other communities, and the number of distinct other communities i
  * connects to directly. Exact (no sampling, no approximation); vertices without edges get no row
  * (the measure is undefined for them). Precondition: every vertex has a community. An edge with an
  * endpoint that has none is excluded from k_i as well as from k_is, and a vertex with no community
  * gets no row.
  *
  * edges: (gk, a, b, w); communities: (gk, id, community). Output: (gk, id, weightedDegree,
  * participation, crossCommunityDegree, crossCommunityWeight, otherCommunitiesConnected).
  */
object Bridges:
  def run(edges: DataFrame, communities: DataFrame): DataFrame =
    val ends = GraphFrames.adjacency(edges.select("gk", "a", "b", "w"), weighted = true)
    val comm = communities.select("gk", "id", "community")
    val withComm = ends
      .join(comm.toDF("gk", "dst", "nbrCommunity"), Seq("gk", "dst"))
      .join(comm.toDF("gk", "src", "ownCommunity"), Seq("gk", "src"))
    val perComm = withComm.groupBy("gk", "src", "nbrCommunity", "ownCommunity")
      .agg(sum("w").as("kS"), count(lit(1)).as("nS"))
    // k counts only edges whose both endpoints have a community, so sum_s k_is = k_i and the
    // participation coefficient stays in [0, 1) even for an incomplete community assignment.
    val k = withComm.groupBy("gk", "src").agg(sum("w").as("k"))
    val other = col("nbrCommunity") =!= col("ownCommunity")
    perComm.join(k, Seq("gk", "src")).groupBy("gk", "src").agg(
      first("k").as("weightedDegree"),
      (lit(1.0) - sum(pow(col("kS") / col("k"), 2))).as("participation"),
      sum(when(other, col("nS")).otherwise(0L)).as("crossCommunityDegree"),
      sum(when(other, col("kS")).otherwise(0L)).as("crossCommunityWeight"),
      countDistinct(when(other, col("nbrCommunity"))).as("otherCommunitiesConnected")
    ).withColumnRenamed("src", "id")
