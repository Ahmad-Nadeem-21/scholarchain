package scholarchain.rag.offline

import java.nio.charset.StandardCharsets.UTF_8

import scala.util.control.NonFatal

/** Rank fusion of the offline experiment. The method and its constants are versioned here and come
  * from the versioned settings file, never from a literal in the retriever.
  *
  * @param version
  *   the fusion version written into every fused result line
  * @param rrfK
  *   the reciprocal-rank constant `k` of `1 / (k + rank)`
  * @param listDepth
  *   how many items of each list enter the fusion
  */
final case class FusionSettings(method: String, version: String, rrfK: Int, listDepth: Int)

/** The query-embedding retry bounds: attempts including the first, and the exponential delay. */
final case class RetrySettings(maxAttempts: Int, baseDelayMs: Long, maxDelayMs: Long)

/** Bounds of one session.
  *
  * @param maxK
  *   the most items a result may hold
  * @param maxVectorTopK
  *   the largest top-K the vector port may be asked for (must not exceed the service limit)
  * @param graphSearchDepth
  *   the deepest coauthor hop count a path lookup follows
  * @param maxEmbeddingCallsPerSession
  *   hard stop on Titan wire calls (retries included); beyond it no call is made
  * @param maxQueryVectorsCallsPerSession
  *   hard stop on QueryVectors wire calls (the port's own retries included)
  * @param maxRequestLineChars
  *   the longest request line the stdio protocol accepts
  */
final case class OfflineLimits(
    maxK: Int,
    maxVectorTopK: Int,
    graphSearchDepth: Int,
    maxEmbeddingCallsPerSession: Int,
    maxQueryVectorsCallsPerSession: Int,
    maxRequestLineChars: Int
)

/** The versioned settings of the offline retriever (`offline-retrieval-v1.json`).
  *
  * @param requestsPerMinute
  *   the shared Titan limiter rate, 1 to [[OfflineSettings.TitanRequestsPerMinuteCeiling]]
  */
final case class OfflineSettings(
    configVersion: String,
    retrieverName: String,
    retrieverVersion: String,
    fusion: FusionSettings,
    requestsPerMinute: Int,
    retry: RetrySettings,
    limits: OfflineLimits
)

object OfflineSettings:
  val Resource: String = "scholarchain/rag/offline/offline-retrieval-v1.json"
  val ConfigVersion: String = "offline-retrieval-config-v1"

  /** The Titan Text Embeddings V2 quota is 60 requests per minute for the account and has no
    * override; the retriever never asks for more than 55 (the same ceiling as the vector load).
    */
  val TitanRequestsPerMinuteCeiling: Int = 55

  /** The packaged settings. */
  def load(): Either[Vector[String], OfflineSettings] =
    Option(getClass.getClassLoader.getResourceAsStream(Resource)) match
      case None => Left(Vector(s"settings resource $Resource is missing"))
      case Some(in) =>
        val text =
          try new String(in.readAllBytes(), UTF_8)
          finally in.close()
        parse(text)

  /** Strict parse: exactly the declared keys, whole numbers in range, the one known method. Every
    * problem is reported.
    */
  def parse(text: String): Either[Vector[String], OfflineSettings] =
    val root =
      try
        ujson.read(text) match
          case o: ujson.Obj => Right(o)
          case _ => Left(Vector("settings are not a JSON object"))
      catch case NonFatal(_) => Left(Vector("settings are not JSON"))
    root.flatMap(build)

  private def build(o: ujson.Obj): Either[Vector[String], OfflineSettings] =
    val problems = Vector.newBuilder[String]
    def obj(parent: ujson.Obj, name: String, keys: Set[String]): ujson.Obj =
      parent.value.get(name) match
        case Some(c: ujson.Obj) =>
          val extra = c.value.keySet.diff(keys)
          val missing = keys.diff(c.value.keySet)
          if extra.nonEmpty then problems += s"$name has unknown keys ${extra.toVector.sorted}"
          if missing.nonEmpty then problems += s"$name lacks keys ${missing.toVector.sorted}"
          c
        case _ =>
          problems += s"$name is missing or not an object"
          ujson.Obj()
    def text(c: ujson.Obj, where: String, key: String): String =
      c.value.get(key) match
        case Some(ujson.Str(s)) if s.nonEmpty && s.length <= 128 && s.forall(ch => ch > ' ') => s
        case _ =>
          problems += s"$where.$key must be a non-empty token"
          ""
    def whole(c: ujson.Obj, where: String, key: String, lo: Long, hi: Long): Int =
      c.value.get(key) match
        case Some(ujson.Num(d)) if d.isWhole && d >= lo && d <= hi => d.toInt
        case _ =>
          problems += s"$where.$key must be a whole number in $lo..$hi"
          lo.toInt

    val topKeys =
      Set("configVersion", "retriever", "fusion", "limiter", "retry", "limits")
    val extraTop = o.value.keySet.diff(topKeys)
    if extraTop.nonEmpty then problems += s"unknown top-level keys ${extraTop.toVector.sorted}"
    val version = text(o, "$", "configVersion")
    if version.nonEmpty && version != ConfigVersion then
      problems += s"configVersion must be $ConfigVersion"
    val r = obj(o, "retriever", Set("name", "version"))
    val f = obj(o, "fusion", Set("method", "version", "rrfK", "listDepth"))
    val l = obj(o, "limiter", Set("requestsPerMinute"))
    val t = obj(o, "retry", Set("maxAttempts", "baseDelayMs", "maxDelayMs"))
    val m = obj(
      o,
      "limits",
      Set(
        "maxK",
        "maxVectorTopK",
        "graphSearchDepth",
        "maxEmbeddingCallsPerSession",
        "maxQueryVectorsCallsPerSession",
        "maxRequestLineChars"
      )
    )
    val method = text(f, "fusion", "method")
    if method.nonEmpty && method != "rrf" then problems += "fusion.method must be rrf"
    val maxK = whole(m, "limits", "maxK", 1, 1000)
    val topK = whole(m, "limits", "maxVectorTopK", 1, 10000)
    val depth = whole(f, "fusion", "listDepth", 1, 1000)
    if depth > topK then problems += "fusion.listDepth must not exceed limits.maxVectorTopK"
    if maxK > depth then problems += "limits.maxK must not exceed fusion.listDepth"
    val baseDelay = whole(t, "retry", "baseDelayMs", 0, 600000)
    val maxDelay = whole(t, "retry", "maxDelayMs", 0, 600000)
    if baseDelay > maxDelay then problems += "retry.baseDelayMs must not exceed retry.maxDelayMs"
    val settings = OfflineSettings(
      version,
      text(r, "retriever", "name"),
      text(r, "retriever", "version"),
      FusionSettings(
        method,
        text(f, "fusion", "version"),
        whole(f, "fusion", "rrfK", 1, 1000),
        depth
      ),
      whole(l, "limiter", "requestsPerMinute", 1, TitanRequestsPerMinuteCeiling),
      RetrySettings(whole(t, "retry", "maxAttempts", 1, 10), baseDelay, maxDelay),
      OfflineLimits(
        maxK,
        topK,
        whole(m, "limits", "graphSearchDepth", 1, 2),
        whole(m, "limits", "maxEmbeddingCallsPerSession", 1, 100000),
        whole(m, "limits", "maxQueryVectorsCallsPerSession", 1, 100000),
        whole(m, "limits", "maxRequestLineChars", 1024, 1048576)
      )
    )
    val all = problems.result()
    if all.isEmpty then Right(settings) else Left(all)
