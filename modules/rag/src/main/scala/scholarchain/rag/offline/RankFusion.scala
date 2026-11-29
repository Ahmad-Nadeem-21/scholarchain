package scholarchain.rag.offline

/** One fused item: its key, the fused score, and the 1-based rank it had in each list that held it
  * (by list name), so a reader can see where every position came from.
  */
final case class FusedItem(key: String, score: Double, ranks: Map[String, Int])

/** Reciprocal rank fusion (Cormack, Clarke and Buettcher, 2009): an item's score is the sum over
  * the lists that hold it of `1 / (rrfK + rank)`, rank counted from 1. The lists are cut at `depth`
  * first. A key in several lists adds up. Equal scores are ordered by key, so the same lists always
  * give the same order.
  *
  * This is an EVALUATION-time ranking over two key lists. The evidence bundle itself never mixes
  * graph evidence with semantic context (it keeps them in separate lists); the fused list exists
  * only so Experiment E can measure what combining the two would do. The two lists are named, and
  * both stay visible in [[FusedItem.ranks]].
  */
object RankFusion:
  def rrf(
      lists: Vector[(String, Vector[String])],
      rrfK: Int,
      depth: Int,
      limit: Int
  ): Vector[FusedItem] =
    require(rrfK >= 1 && depth >= 1 && limit >= 1, "rrfK, depth and limit are at least 1")
    val acc = scala.collection.mutable.Map.empty[String, (Double, Map[String, Int])]
    lists.foreach { (name, keys) =>
      keys.distinct.take(depth).zipWithIndex.foreach { (key, i) =>
        val rank = i + 1
        val (score, ranks) = acc.getOrElse(key, (0.0, Map.empty[String, Int]))
        acc(key) = (score + 1.0 / (rrfK + rank).toDouble, ranks + (name -> rank))
      }
    }
    acc.toVector
      .map((k, v) => FusedItem(k, v._1, v._2))
      .sortBy(f => (-f.score, f.key))
      .take(limit)
