package scholarchain.rag.offline

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** The retrieval modes of Experiment E, by their wire names in the result lines.
  *
  *   - `graph-only`: one allowlisted graph operation over the local run. It REPLAYS THE LABEL RULES
  *     of the relevance-label builder (structural circularity), so its scores are a CEILING for a
  *     graph tier, not a measurement of retrieval quality.
  *   - `vector-only`: query embedding, then QueryVectors on the query's index.
  *   - `rank-fusion`: "rank-fusion (exploratory)", reciprocal rank fusion `rrf-v1` of the two lists
  *     above. It is NOT the runtime `FUSED` mode and must never be reported as it.
  *   - `fused`: the runtime's `RetrievalMode.FUSED` evidence-bundle path. It needs a
  *     [[FusedBundlePort]]; without one it refuses (see [[OfflineRetriever]]).
  */
enum OfflineMode(val wire: String):
  case GraphOnly extends OfflineMode("graph-only")
  case VectorOnly extends OfflineMode("vector-only")
  case RankFusion extends OfflineMode("rank-fusion")
  case Fused extends OfflineMode("fused")

  /** True when the mode embeds the query and queries S3 Vectors. */
  def usesVectors: Boolean = this != GraphOnly

  /** True when the mode reads the local graph. */
  def usesGraph: Boolean = this != VectorOnly

  /** The label printed for the mode in notes and reports. */
  def label: String = this match
    case GraphOnly => "graph-only (label-rule replay: a ceiling)"
    case VectorOnly => "vector-only"
    case RankFusion => "rank-fusion (exploratory)"
    case Fused => "fused (runtime evidence bundle)"

object OfflineMode:
  def parse(wire: String): Option[OfflineMode] = values.find(_.wire == wire)

/** An entity the query names (a scripted-plan input; `anchors_used` is true in the run meta). */
final case class Anchor(kind: String, id: String)

/** One query of `queries.jsonl`. The text is data: it is embedded and never interpreted, and no
  * part of it reaches a graph query, a database command or a cloud call.
  *
  * @param queryType
  *   the harness' query type; it selects one allowlisted graph operation ([[GraphOp]])
  * @param targetIndex
  *   the S3 Vectors index (wire name) that holds the answers
  * @param windowKey
  *   `filters.windowKey`, when the query is about one window
  */
final case class OfflineQuery(
    queryId: String,
    queryType: String,
    text: String,
    targetIndex: String,
    windowKey: Option[String],
    anchors: Vector[Anchor]
)

object OfflineQuery:
  private val Window = "^[0-9]{4}-[0-9]{4}$".r
  val MaxTextChars: Int = 2000
  val MaxAnchors: Int = 4

  def fromJson(v: ujson.Value): Either[String, OfflineQuery] =
    v match
      case o: ujson.Obj =>
        def str(k: String): Either[String, String] =
          o.value.get(k) match
            case Some(ujson.Str(s)) if s.nonEmpty => Right(s)
            case _ => Left(s"query field '$k' must be a non-empty string")
        for
          id <- str("query_id")
          tpe <- str("type")
          text <- str("text")
          _ <- Either.cond(
            text.length <= MaxTextChars,
            (),
            s"query text is over $MaxTextChars characters"
          )
          idx <- str("target_index")
          window <- o.value.get("filters") match
            case Some(f: ujson.Obj) =>
              f.value.get("windowKey") match
                case None | Some(ujson.Null) => Right(None)
                case Some(ujson.Str(w)) if Window.matches(w) => Right(Some(w))
                case _ => Left("filters.windowKey must be null or YYYY-YYYY")
            case _ => Left("query field 'filters' must be an object")
          anchors <- o.value.get("anchors") match
            case Some(ujson.Arr(items)) if items.size <= MaxAnchors =>
              items.toVector.foldLeft[Either[String, Vector[Anchor]]](Right(Vector.empty)) {
                (acc, a) =>
                  acc.flatMap(done =>
                    a match
                      case ao: ujson.Obj =>
                        (ao.value.get("kind"), ao.value.get("id")) match
                          case (Some(ujson.Str(k)), Some(ujson.Str(i)))
                              if k.nonEmpty && i.nonEmpty =>
                            Right(done :+ Anchor(k, i))
                          case _ => Left("an anchor needs a kind and an id")
                      case _ => Left("an anchor must be an object")
                  )
              }
            case _ => Left(s"query field 'anchors' must be an array of at most $MaxAnchors")
        yield OfflineQuery(id, tpe, text, idx, window, anchors)
      case _ => Left("a query is a JSON object")

  /** Reads `queries.jsonl` (one query per line); a bad line names its number. */
  def readFile(path: Path): Either[String, Vector[OfflineQuery]] =
    try
      val lines = Files.readAllLines(path, UTF_8).asScala.toVector.zipWithIndex
        .filter((l, _) => l.trim.nonEmpty)
      lines.foldLeft[Either[String, Vector[OfflineQuery]]](Right(Vector.empty)) {
        case (acc, (line, n)) =>
          acc.flatMap(done =>
            parseLine(line).left.map(e => s"queries line ${n + 1}: $e").map(done :+ _)
          )
      }
    catch case NonFatal(e) => Left(s"cannot read the queries file (${e.getClass.getSimpleName})")

  private def parseLine(line: String): Either[String, OfflineQuery] =
    try fromJson(ujson.read(line))
    catch case NonFatal(_) => Left("not JSON")

/** One row of `key-index.jsonl`: which vector key stands for (index, entity, window). */
final case class KeyEntry(
    indexType: String,
    entityId: String,
    windowKey: Option[String],
    key: String
)

/** The vector keys of the loaded summaries. Graph results name entities; this maps them to the
  * vector keys (the summary IDs) the result lines must carry. A (index, entity, window) maps to at
  * most one key; a second one is a defect of the input and is refused.
  */
final class KeyIndex private (entries: Map[(String, String, Option[String]), String]):
  def size: Int = entries.size

  def key(indexType: String, entityId: String, window: Option[String]): Option[String] =
    entries.get((indexType, entityId, window))

  /** Entities of `indexType` that have a vector in `window`, in their own right (used by tests). */
  def keysOf(indexType: String): Vector[String] =
    entries.collect { case ((t, _, _), k) if t == indexType => k }.toVector.sorted

  /** The distinct window keys of the windowed vectors, sorted. */
  def windows: Vector[String] =
    entries.keys.flatMap(_._3).toVector.distinct.sorted

object KeyIndex:
  def of(rows: Vector[KeyEntry]): Either[String, KeyIndex] =
    val grouped = rows.groupBy(r => (r.indexType, r.entityId, r.windowKey))
    grouped.collectFirst { case (k, v) if v.size > 1 => k } match
      case Some((t, _, w)) => Left(s"two keys for the same entity in index $t, window $w")
      case None =>
        val keys = rows.map(_.key)
        if keys.distinct.size != keys.size then Left("a vector key is listed twice")
        else
          Right(new KeyIndex(grouped.map((k, v) => k -> v.head.key)))

  def fromLines(lines: Iterator[String]): Either[String, KeyIndex] =
    val parsed = lines.zipWithIndex.filter((l, _) => l.trim.nonEmpty).foldLeft[
      Either[String, Vector[KeyEntry]]
    ](Right(Vector.empty)) { case (acc, (line, n)) =>
      acc.flatMap(done =>
        try
          ujson.read(line) match
            case o: ujson.Obj =>
              def s(k: String): Either[String, String] =
                o.value.get(k) match
                  case Some(ujson.Str(v)) if v.nonEmpty => Right(v)
                  case _ => Left(s"key-index line ${n + 1}: '$k' must be a non-empty string")
              for
                t <- s("index_type")
                e <- s("entity_id")
                k <- s("key")
                w <- o.value.get("window_key") match
                  case None | Some(ujson.Null) => Right(None)
                  case Some(ujson.Str(v)) if v.nonEmpty => Right(Some(v))
                  case _ => Left(s"key-index line ${n + 1}: window_key must be null or a string")
              yield done :+ KeyEntry(t, e, w, k)
            case _ => Left(s"key-index line ${n + 1}: not an object")
        catch case NonFatal(_) => Left(s"key-index line ${n + 1}: not JSON")
      )
    }
    parsed.flatMap(of)

  def read(path: Path): Either[String, KeyIndex] =
    try fromLines(Files.readAllLines(path, UTF_8).asScala.iterator)
    catch case NonFatal(e) => Left(s"cannot read the key index (${e.getClass.getSimpleName})")

/** One ranked vector key of a result. `scoreKind` says what `score` is. */
final case class RankedKey(key: String, score: Double, scoreKind: String)

/** The query-embedding provenance of a result line. */
final case class EmbeddingInfo(
    modelId: String,
    modelVersion: String,
    dimension: Int,
    latencyMs: Double
)

/** Wire calls a result made (retries included). */
final case class AwsCalls(embedding: Int, queryVectors: Int)

/** One retrieval result. `abstained` means no list could be given (no anchor, no entity, nothing
  * found); `notes` is the provenance record (versions, runs, fusion, cache, dropped hits).
  */
final case class Retrieval(
    ranked: Vector[RankedKey],
    embedding: Option[EmbeddingInfo],
    awsCalls: AwsCalls,
    abstained: Boolean,
    notes: ujson.Obj
)

/** What the Python runner asks of `meta()`. */
final case class RetrieverMeta(
    name: String,
    version: String,
    cloud: Boolean,
    anchorsUsed: Boolean,
    indexes: Vector[String],
    embedding: Option[(String, String, Int)]
)
