package scholarchain.rag.offline

import scholarchain.core.model.YearWindow
import scholarchain.storage.vectors.{
  DroppedHits,
  VectorHit,
  VectorIndexType,
  VectorQuery,
  VectorQueryPort
}

/** What one vector search gave.
  *
  * @param hits
  *   served hits, nearest first (the port has already dropped every hit that is not of the pinned
  *   run, model, document type or window)
  * @param dropped
  *   hits the port refused to serve, by reason; a non-zero count is a defect to look at
  * @param wireCalls
  *   QueryVectors calls this search made (the port's own retries included)
  * @param windowFilter
  *   the window key applied as a filter, if any
  */
final case class SemanticResult(
    hits: Vector[VectorHit],
    dropped: DroppedHits,
    wireCalls: Int,
    windowFilter: Option[String]
)

/** The S3 Vectors side of one query: a typed [[VectorQuery]] over the storage read port. The only
  * inputs are the index (from a closed set), the query vector, an optional window key and the
  * top-K; the port adds the run filter itself, so the result is of one run. No filter is built from
  * query text.
  *
  * `queryCalls` reads the count of wire calls behind the port (a counting executor); after
  * `maxCalls` of them in the session no further call is made.
  */
final class SemanticSearcher(
    port: VectorQueryPort,
    queryCalls: () => Int,
    maxCalls: Int,
    maxTopK: Int
):
  def search(
      indexWire: String,
      q: EmbeddedQuery,
      window: Option[String],
      topK: Int
  ): Either[String, SemanticResult] =
    for
      t <- VectorIndexType.values.find(_.wire == indexWire).toRight(
        s"index $indexWire is not one of the five summary indexes"
      )
      _ <- Either.cond(topK >= 1 && topK <= maxTopK, (), s"topK $topK is outside 1..$maxTopK")
      _ <- Either.cond(
        queryCalls() < maxCalls,
        (),
        s"the session cap of $maxCalls QueryVectors calls is reached; no call was made"
      )
      // the window filter applies only to indexes that declare windowKey filterable
      applied = if VectorIndexType.isWindowed(t) then window else None
      yw <- applied match
        case None => Right(None)
        case Some(w) =>
          w.split("-") match
            case Array(a, b) if a.forall(_.isDigit) && b.forall(_.isDigit) =>
              Right(Some(YearWindow(a.toInt, b.toInt)))
            case _ => Left(s"window $w is not YYYY-YYYY")
      before = queryCalls()
      result <- port
        .query(VectorQuery(t.documentType, q.vector, q.model, topK, None, yw, Vector.empty))
        .left.map(e =>
          s"${e.message} (${queryCalls() - before} QueryVectors wire calls were made)"
        )
    yield SemanticResult(result.hits, result.dropped, queryCalls() - before, applied)
