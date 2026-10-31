package scholarchain.rag.retrieval

import scholarchain.core.ids.CanonicalOrder
import scholarchain.core.model.EmbeddingDistanceMetric
import scholarchain.core.modelcall.EmbeddingModelIdentity

/** Exact (brute force) nearest-neighbour search over in-memory vectors, in the distance the model
  * recommends (`model.metric`). Test code only: it stands in for the vector store so that the
  * expected neighbours of a small corpus can be checked with no storage type.
  */
object ExactSearch:
  final case class Hit(id: String, distance: Double)

  def distance(metric: EmbeddingDistanceMetric, a: Vector[Float], b: Vector[Float]): Double =
    require(a.size == b.size, "vectors differ in size")
    metric match
      case EmbeddingDistanceMetric.Cosine =>
        val dot = a.lazyZip(b).map((x, y) => x.toDouble * y).sum
        val na = math.sqrt(a.map(x => x.toDouble * x).sum)
        val nb = math.sqrt(b.map(x => x.toDouble * x).sum)
        1.0 - dot / (na * nb)
      case EmbeddingDistanceMetric.Euclidean =>
        math.sqrt(a.lazyZip(b).map((x, y) => (x.toDouble - y) * (x.toDouble - y)).sum)

  /** All corpus entries by distance ascending; ties by ID in core CanonicalOrder. */
  def rank(
      model: EmbeddingModelIdentity,
      query: Vector[Float],
      corpus: Vector[(String, Vector[Float])]
  ): Vector[Hit] =
    corpus.map((id, v) => Hit(id, distance(model.metric, query, v))).sortWith { (x, y) =>
      if x.distance != y.distance then x.distance < y.distance
      else CanonicalOrder.compare(x.id, y.id) < 0
    }
end ExactSearch
