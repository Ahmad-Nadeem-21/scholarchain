package scholarchain.services.ops

import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList}
import java.util.concurrent.atomic.LongAdder

import scala.jdk.CollectionConverters.*

import org.slf4j.LoggerFactory

/** One access-log record. It holds identifiers and numbers only.
  *
  * What is deliberately NOT here, and why:
  *   - the `Authorization` header and every other header: they carry credentials;
  *   - the question and every other part of a request or response body: a question is user text
  *     that may name people or reveal intent, and logs outlive sessions. Correlating by
  *     `requestId`, `traceId` and the query ID (a hash of principal and Idempotency-Key) needs none
  *     of it, so no preview is kept at all;
  *   - the Idempotency-Key value (it is the secret half of a session identity);
  *   - exception messages (AWS and library messages can quote credentials or input).
  *
  * @param route
  *   the route pattern (`/v1/query`), or `UNMATCHED` for a path no route owns
  * @param keyId
  *   the public key ID of the verified caller, if any
  * @param errorCode
  *   the `ApiError` code of a failed request
  */
final case class AccessEntry(
    requestId: String,
    traceId: String,
    method: String,
    route: String,
    status: Int,
    durationMs: Long,
    keyId: Option[String],
    errorCode: Option[String]
)

/** Where the service writes structured logs. Only the two shapes below exist, so a caller cannot
  * log free text.
  */
trait ServiceLog:
  def access(entry: AccessEntry): Unit

  /** An unexpected failure: `where` is a fixed label and only the exception CLASS is recorded. */
  def fault(requestId: String, traceId: String, where: String, cause: Throwable): Unit

  /** A session stage write the pipeline could not make. IDs and fixed labels only: the session ID
    * (a hash), the stage wire name and the storage error class. Never the question, never the
    * storage message.
    */
  def stageWriteFailure(sessionId: String, stage: String, errorClass: String): Unit

  /** A query reference (the lookup behind `GET /v1/explain/{queryId}`) that storage could not
    * confirm. Closed fields only: the session ID, the pipeline phase (`begin`, `recordAnswer`,
    * `recordFailure`) and the kind (`transient` or `integrity`). Never the warning text, the
    * store's reason or the question.
    */
  def queryRefMissing(sessionId: String, phase: String, kind: String): Unit

/** JSON lines through SLF4J (the logging implementation is chosen at run time: Runtime scope). */
object Slf4jServiceLog extends ServiceLog:
  private val log = LoggerFactory.getLogger("scholarchain.services")

  def access(e: AccessEntry): Unit = log.info(ujson.write(accessLine(e)))

  /** The access record as JSON. `status` and `durationMs` are JSON numbers: ujson writes a Long
    * given implicitly as a string, so the numbers are built explicitly.
    */
  def accessLine(e: AccessEntry): ujson.Obj =
    val line = ujson.Obj(
      "event" -> "access",
      "requestId" -> e.requestId,
      "traceId" -> e.traceId,
      "method" -> e.method,
      "route" -> e.route,
      "status" -> ujson.Num(e.status.toDouble),
      "durationMs" -> ujson.Num(e.durationMs.toDouble)
    )
    e.keyId.foreach(k => line("keyId") = k)
    e.errorCode.foreach(c => line("error") = c)
    line

  def fault(requestId: String, traceId: String, where: String, cause: Throwable): Unit =
    log.error(
      ujson.write(
        ujson.Obj(
          "event" -> "fault",
          "requestId" -> requestId,
          "traceId" -> traceId,
          "where" -> where,
          "exception" -> cause.getClass.getName
        )
      )
    )

  def stageWriteFailure(sessionId: String, stage: String, errorClass: String): Unit =
    log.warn(
      ujson.write(
        ujson.Obj(
          "event" -> "stage-write-failure",
          "sessionId" -> sessionId,
          "stage" -> stage,
          "errorClass" -> errorClass
        )
      )
    )

  def queryRefMissing(sessionId: String, phase: String, kind: String): Unit =
    log.warn(
      ujson.write(
        ujson.Obj(
          "event" -> "query-ref-missing",
          "sessionId" -> sessionId,
          "phase" -> phase,
          "kind" -> kind
        )
      )
    )

/** Request metrics in memory, rendered as Prometheus text. Labels come only from the route pattern,
  * the method and the status (never from a path, a header or a body), so the number of series is
  * bounded by the route table.
  */
final class Metrics(bucketsMs: Vector[Long] = Metrics.DefaultBucketsMs):
  private val requests = new ConcurrentHashMap[(String, String, Int), LongAdder]()
  private val rejections = new ConcurrentHashMap[String, LongAdder]()
  private val buckets = new ConcurrentHashMap[(String, Int), LongAdder]() // (route, bucket index)
  private val sums = new ConcurrentHashMap[String, LongAdder]()
  private val counts = new ConcurrentHashMap[String, LongAdder]()

  private val sources = new CopyOnWriteArrayList[() => String]()

  /** Adds a block of Prometheus text rendered after the request metrics (the circuit breakers). */
  def addSource(render: () => String): Unit = sources.add(render)

  private def adder[K](m: ConcurrentHashMap[K, LongAdder], k: K): LongAdder =
    m.computeIfAbsent(k, _ => new LongAdder())

  def observe(route: String, method: String, status: Int, durationMs: Long): Unit =
    adder(requests, (route, method, status)).increment()
    val i = bucketsMs.indexWhere(durationMs <= _) match
      case -1 => bucketsMs.size
      case n => n
    adder(buckets, (route, i)).increment()
    adder(sums, route).add(durationMs)
    adder(counts, route).increment()

  /** A request refused before it reached a route's logic: `overloaded`, `unauthorized`,
    * `forbidden`, `too_large`, `unsupported_media`.
    */
  def reject(reason: String): Unit = adder(rejections, reason).increment()

  private val stageWriteFailures = new LongAdder()

  /** A session stage write failed (the pipeline went on without it). */
  def stageWriteFailed(): Unit = stageWriteFailures.increment()

  private val queryRefTransient = new LongAdder()
  private val queryRefIntegrity = new LongAdder()

  /** A query reference storage could not confirm. `kind` is `transient` or `integrity`; anything
    * else counts as `integrity` (it needs a person), so the series stay fixed.
    */
  def queryRefMissing(kind: String): Unit =
    if kind == Metrics.KindTransient then queryRefTransient.increment()
    else queryRefIntegrity.increment()

  private def esc(s: String): String =
    s.flatMap {
      case '\\' => "\\\\"
      case '"' => "\\\""
      case '\n' => "\\n"
      case c => c.toString
    }

  def render(): String =
    val out = new StringBuilder
    out ++= "# HELP scholarchain_http_requests_total Requests by route, method and status.\n"
    out ++= "# TYPE scholarchain_http_requests_total counter\n"
    requests.asScala.toVector.sortBy { case ((r, m, s), _) => (r, m, s) }.foreach {
      case ((r, m, s), n) =>
        out ++= s"""scholarchain_http_requests_total{route="${esc(r)}",method="${esc(
            m
          )}",status="$s"} ${n.sum()}\n"""
    }
    out ++= "# HELP scholarchain_http_request_duration_ms Request latency in milliseconds.\n"
    out ++= "# TYPE scholarchain_http_request_duration_ms histogram\n"
    counts.asScala.keys.toVector.sorted.foreach { route =>
      var cumulative = 0L
      bucketsMs.zipWithIndex.foreach { (le, i) =>
        cumulative += Option(buckets.get((route, i))).fold(0L)(_.sum())
        out ++= s"""scholarchain_http_request_duration_ms_bucket{route="${esc(
            route
          )}",le="$le"} $cumulative\n"""
      }
      cumulative += Option(buckets.get((route, bucketsMs.size))).fold(0L)(_.sum())
      out ++= s"""scholarchain_http_request_duration_ms_bucket{route="${esc(
          route
        )}",le="+Inf"} $cumulative\n"""
      out ++= s"""scholarchain_http_request_duration_ms_sum{route="${esc(
          route
        )}"} ${sums.get(route).sum()}\n"""
      out ++= s"""scholarchain_http_request_duration_ms_count{route="${esc(
          route
        )}"} ${counts.get(route).sum()}\n"""
    }
    out ++= "# HELP scholarchain_http_rejections_total Requests refused before routing logic.\n"
    out ++= "# TYPE scholarchain_http_rejections_total counter\n"
    rejections.asScala.toVector.sortBy(_._1).foreach { (reason, n) =>
      out ++= s"""scholarchain_http_rejections_total{reason="${esc(reason)}"} ${n.sum()}\n"""
    }
    out ++= "# HELP scholarchain_stage_write_failures_total Session stage writes that failed.\n"
    out ++= "# TYPE scholarchain_stage_write_failures_total counter\n"
    out ++= s"scholarchain_stage_write_failures_total ${stageWriteFailures.sum()}\n"
    out ++= "# HELP scholarchain_query_ref_missing_total Query references storage could not confirm.\n"
    out ++= "# TYPE scholarchain_query_ref_missing_total counter\n"
    out ++= s"""scholarchain_query_ref_missing_total{kind="transient"} ${queryRefTransient.sum()}\n"""
    out ++= s"""scholarchain_query_ref_missing_total{kind="integrity"} ${queryRefIntegrity.sum()}\n"""
    sources.asScala.foreach(src => out ++= src())
    out.result()

object Metrics:
  val KindTransient: String = "transient"
  val KindIntegrity: String = "integrity"

  /** Latency histogram upper bounds in milliseconds. A presentation choice for dashboards, not a
    * service limit.
    */
  val DefaultBucketsMs: Vector[Long] = Vector(5L, 10L, 25L, 50L, 100L, 250L, 500L, 1000L, 5000L)
