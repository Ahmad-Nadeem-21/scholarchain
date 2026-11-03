package scholarchain.services.http

import java.io.{ByteArrayOutputStream, IOException, InputStream}
import java.net.{InetSocketAddress, URLDecoder}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{ArrayBlockingQueue, ThreadFactory, ThreadPoolExecutor, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import com.sun.net.httpserver.{HttpExchange, HttpHandler, HttpServer}

import scholarchain.core.config.ServicesSettings
import scholarchain.services.{IdSource, ServiceClock, ServiceLimits}
import scholarchain.services.auth.{ApiKeyVerifier, ApiKeys, AuthFailure, Authenticated}
import scholarchain.services.ops.{AccessEntry, Metrics, ServiceLog}
import scholarchain.services.resilience.RequestDeadline

/** A running listener. */
final class RunningServer(val port: Int, stopFn: () => Unit) extends AutoCloseable:
  def close(): Unit = stopFn()

/** Request IDs and trace IDs. */
object RequestIds:
  private val RequestId = "^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$".r
  private val TraceParent = "^00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$".r

  /** The client's `X-Request-Id` when it is a single well-formed value, else a generated one. */
  def requestId(headers: List[String], ids: IdSource): String =
    headers match
      case one :: Nil if RequestId.matches(one) => one
      case _ => ids.requestId()

  /** The trace ID and flags of a single well-formed W3C `traceparent` (version 00, neither the
    * trace ID nor the parent ID all zeros), else a generated trace ID with flags `00`.
    */
  def trace(headers: List[String], ids: IdSource): (String, String) =
    headers match
      case one :: Nil =>
        one match
          case TraceParent(trace, parent, flags)
              if trace.exists(_ != '0') && parent.exists(_ != '0') =>
            (trace, flags)
          case _ => (ids.traceId(), "00")
      case _ => (ids.traceId(), "00")

/** The HTTP shell: the JDK `HttpServer` with a bounded worker pool, in front of a route table.
  *
  * For every request it, in this order: takes or makes the request ID and trace ID; refuses the
  * request with 503 when the pool and its queue are full; finds the route (404, or 405 with
  * `Allow`); authenticates and authorizes (401 with `WWW-Authenticate: Bearer`, 403); validates the
  * query parameters; for a body route checks the content type (415) and the size (413, before the
  * body is read when `Content-Length` says it is too large, and while it is read otherwise); runs
  * the route; and writes the response with the request ID, trace ID, `Cache-Control: no-store` and
  * `X-Content-Type-Options: nosniff`. An error body is
  * `{"error":{"code","message","traceId","requestId"[,"queryId"]}}`.
  *
  * Concurrency. At most `services.max_concurrent_requests` requests run at once, and as many wait
  * in the queue. A request that finds both full is answered 503 `OVERLOADED` straight away: the
  * pool's rejection handler runs it on the accepting thread, flagged, and `dispatch` answers the
  * flag without any work. The one exception is a route with `servedWhenOverloaded` (liveness): it
  * is answered on the accepting thread, which is a single thread, so the bypass is serialized and
  * cannot start threads or take workers. Nothing here starts an unbounded number of threads.
  *
  * Time. Each request gets a deadline of `services.request_timeout_ms` (`RequestContext
  * .remainingMs`), which routes use for what they wait on. The JDK server's own header and body
  * read timers are set from the same value (`sun.net.httpserver.maxReqTime` and `maxRspTime`, read
  * once per JVM when the first server is created).
  */
final class ApiServer(
    routes: Vector[Route],
    verifier: ApiKeyVerifier,
    settings: ServicesSettings,
    limits: ServiceLimits,
    clock: ServiceClock,
    ids: IdSource,
    metrics: Metrics,
    log: ServiceLog,
    queueProbe: Int => Unit = _ => ()
):
  private val Unmatched = "UNMATCHED"
  private val overflow = new ThreadLocal[java.lang.Boolean]()

  def start(host: String, port: Int): RunningServer =
    val seconds = math.max(1, (settings.requestTimeoutMs + 999) / 1000).toString
    Vector("sun.net.httpserver.maxReqTime", "sun.net.httpserver.maxRspTime").foreach { k =>
      if System.getProperty(k) == null then System.setProperty(k, seconds)
    }
    val n = settings.maxConcurrentRequests
    val counter = new AtomicInteger(0)
    val factory: ThreadFactory = r =>
      val t = new Thread(r, s"sc-http-${counter.incrementAndGet()}")
      t.setDaemon(true)
      t
    val pool = new ThreadPoolExecutor(
      n,
      n,
      0L,
      TimeUnit.MILLISECONDS,
      new ArrayBlockingQueue[Runnable](n),
      factory,
      (task, _) =>
        overflow.set(java.lang.Boolean.TRUE)
        try task.run()
        finally overflow.remove()
    ):
      // Test-only observation point: after each submission, on the accepting thread, the queue
      // depth is reported. The default probe does nothing and no production code supplies one.
      override def execute(task: Runnable): Unit =
        super.execute(task)
        queueProbe(getQueue.size())
    val server = HttpServer.create(new InetSocketAddress(host, port), 0)
    server.createContext("/", new HttpHandler { def handle(ex: HttpExchange): Unit = serve(ex) })
    server.setExecutor(pool)
    server.start()
    new RunningServer(
      server.getAddress.getPort,
      () =>
        server.stop(0)
        pool.shutdownNow()
        ()
    )

  // ---------------------------------------------------------------- one request

  private def serve(ex: HttpExchange): Unit =
    val t0 = clock.nanoTime()
    val rh = ex.getRequestHeaders
    val (traceId, flags) = RequestIds.trace(listOf(rh.get("traceparent")), ids)
    val base = RequestContext(
      RequestIds.requestId(listOf(rh.get("X-Request-Id")), ids),
      traceId,
      flags,
      ids.attemptId(),
      clock,
      t0 + settings.requestTimeoutMs.toLong * 1000000L
    )
    var ctx = base
    var label = Unmatched
    var result: Either[ApiFailure, ApiResponse] = Left(ApiFailure.of(ApiError.Internal))
    try
      // authentication, the body read and the route all run under the request's own deadline
      val d = RequestDeadline.within(base.deadlineNanos)(dispatch(ex, base))
      label = d._1
      ctx = d._2
      result = d._3
    catch
      case NonFatal(e) =>
        log.fault(base.requestId, base.traceId, "dispatch", e)
        result = Left(ApiFailure.of(ApiError.Internal))
    val status = write(ex, ctx, result)
    val ms = math.max(0L, (clock.nanoTime() - t0) / 1000000L)
    metrics.observe(label, ex.getRequestMethod, status, ms)
    log.access(
      AccessEntry(
        ctx.requestId,
        ctx.traceId,
        ex.getRequestMethod,
        label,
        status,
        ms,
        ctx.principal.map(_.keyId),
        result.left.toOption.map(_.error.code)
      )
    )

  private def listOf(v: java.util.List[String]): List[String] =
    if v == null then Nil else v.asScala.toList

  private def dispatch(
      ex: HttpExchange,
      base: RequestContext
  ): (String, RequestContext, Either[ApiFailure, ApiResponse]) =
    val method = ex.getRequestMethod
    val path = Option(ex.getRequestURI.getRawPath).getOrElse("")
    val byPath = routes.flatMap(r => Route.matchPath(r.pattern, path).map(r -> _))
    val refused =
      overflow.get() != null &&
        !byPath.exists((r, _) => r.method == method && r.servedWhenOverloaded)
    if refused then
      metrics.reject("overloaded")
      (Unmatched, base, Left(ApiFailure.of(ApiError.Overloaded)))
    else
      if byPath.isEmpty then (Unmatched, base, Left(ApiFailure.of(ApiError.NotFound)))
      else
        byPath.find(_._1.method == method) match
          case None =>
            val allow = byPath.map(_._1.method).distinct.sorted.mkString(", ")
            (
              Unmatched,
              base,
              Left(ApiFailure(ApiError.MethodNotAllowed, allow = Some(allow)))
            )
          case Some((route, params)) =>
            val outcome =
              for
                ctx <- authenticate(ex, route, base)
                query <- queryParams(ex, route)
                body <- readBody(ex, route)
              yield (
                ctx,
                ApiRequest(
                  method,
                  params.view.mapValues(decode).toMap,
                  query,
                  name => headerValue(ex, name),
                  body
                )
              )
            outcome match
              case Left(f) => (route.pattern, base, Left(f))
              case Right((ctx, req)) =>
                val handled =
                  try route.handle(ctx, req)
                  catch
                    case NonFatal(e) =>
                      log.fault(ctx.requestId, ctx.traceId, route.pattern, e)
                      Left(ApiFailure.of(ApiError.Internal))
                (route.pattern, ctx, handled)

  private def decode(s: String): String =
    try URLDecoder.decode(s.replace("+", "%2B"), UTF_8)
    catch case _: IllegalArgumentException => s

  /** All values of a header joined with ", " (so a repeated header is never read as one value). */
  private def headerValue(ex: HttpExchange, name: String): Option[String] =
    Option(ex.getRequestHeaders.get(name)).map(_.asScala.toList).filter(_.nonEmpty).map(
      _.mkString(", ")
    )

  // ---------------------------------------------------------------- authentication

  private def authenticate(
      ex: HttpExchange,
      route: Route,
      base: RequestContext
  ): Either[ApiFailure, RequestContext] =
    route.auth match
      case AuthRequirement.Public => Right(base)
      case AuthRequirement.Needs(permission) =>
        val values = listOf(ex.getRequestHeaders.get("Authorization"))
        val token: Either[AuthFailure, String] = values match
          case Nil => Left(AuthFailure.Missing)
          case one :: Nil => ApiKeys.bearerOf(one)
          case _ => Left(AuthFailure.Malformed)
        token.flatMap(verifier.verify) match
          case Left(AuthFailure.Unavailable) =>
            Left(ApiFailure.of(ApiError.DownstreamUnavailable))
          case Left(_) =>
            metrics.reject("unauthorized")
            Left(ApiFailure.unauthorized)
          case Right(Authenticated(principal, permissions)) =>
            if permissions.contains(permission) then
              Right(base.copy(principal = Some(principal)))
            else
              metrics.reject("forbidden")
              Left(ApiFailure.of(ApiError.Forbidden))

  // ---------------------------------------------------------------- query string

  private def queryParams(ex: HttpExchange, route: Route): Either[ApiFailure, Map[String, String]] =
    Option(ex.getRequestURI.getRawQuery).filter(_.nonEmpty) match
      case None => Right(Map.empty)
      case Some(raw) =>
        val pairs = raw.split("&", -1).toVector.map { p =>
          p.indexOf('=') match
            case -1 => (p, "")
            case i => (p.substring(0, i), p.substring(i + 1))
        }
        try
          val decoded =
            pairs.map((k, v) => URLDecoder.decode(k, UTF_8) -> URLDecoder.decode(v, UTF_8))
          val names = decoded.map(_._1)
          if names.exists(!route.queryParams.contains(_)) then
            Left(ApiFailure.invalid("A query parameter is not accepted here."))
          else if names.distinct.size != names.size then
            Left(ApiFailure.invalid("A query parameter is repeated."))
          else Right(decoded.toMap)
        catch
          case _: IllegalArgumentException =>
            Left(ApiFailure.invalid("The query string is not valid."))

  // ---------------------------------------------------------------- body

  private def readBody(ex: HttpExchange, route: Route): Either[ApiFailure, Array[Byte]] =
    if !route.readsBody then Right(Array.emptyByteArray)
    else
      val contentType = Option(ex.getRequestHeaders.getFirst("Content-Type"))
      if !jsonContentType(contentType) then
        metrics.reject("unsupported_media")
        Left(ApiFailure.of(ApiError.UnsupportedMediaType))
      else
        val declared =
          Option(ex.getRequestHeaders.getFirst("Content-Length")).flatMap(_.toLongOption)
        if declared.exists(_ > limits.maxBodyBytes) then
          metrics.reject("too_large")
          Left(ApiFailure.of(ApiError.PayloadTooLarge))
        else
          readBounded(ex.getRequestBody, limits.maxBodyBytes) match
            case None =>
              metrics.reject("too_large")
              Left(ApiFailure.of(ApiError.PayloadTooLarge))
            case Some(bytes) => Right(bytes)

  /** `application/json`, optionally with `charset=utf-8` and no other parameter. */
  private def jsonContentType(value: Option[String]): Boolean =
    value.exists { v =>
      val parts = v.split(";", -1).map(_.trim.toLowerCase)
      parts.head == "application/json" &&
      parts.tail.forall(p => p == "charset=utf-8" || p == "charset=\"utf-8\"")
    }

  /** The whole body, or None as soon as it is longer than `max` bytes. */
  private def readBounded(in: InputStream, max: Int): Option[Array[Byte]] =
    val out = new ByteArrayOutputStream()
    val buf = new Array[Byte](8192)
    var total = 0L
    var tooBig = false
    var done = false
    try
      while !done && !tooBig do
        val n = in.read(buf)
        if n < 0 then done = true
        else
          total += n
          if total > max then tooBig = true else out.write(buf, 0, n)
    catch case _: IOException => done = true
    if tooBig then None else Some(out.toByteArray)

  // ---------------------------------------------------------------- response

  /** `Retry-After` for a 503: the failure's own value, else one open period of a breaker (or one
    * second for a full queue, where capacity frees as soon as a job finishes).
    */
  private def retryAfter(f: ApiFailure): Option[Int] = f.error match
    case ApiError.DownstreamUnavailable =>
      Some(f.retryAfterSeconds.getOrElse(math.max(1, (settings.breakerOpenMs + 999) / 1000)))
    case ApiError.Overloaded => Some(f.retryAfterSeconds.getOrElse(1))
    case _ => None

  private def write(
      ex: HttpExchange,
      ctx: RequestContext,
      result: Either[ApiFailure, ApiResponse]
  ): Int =
    val (status, body, contentType, extra, replay) = result match
      case Right(r) =>
        val (bytes, ct) = r.body match
          case ApiBody.Json(v) =>
            (ujson.write(v).getBytes(UTF_8), "application/json; charset=utf-8")
          case ApiBody.Text(t, c) => (t.getBytes(UTF_8), c)
        (r.status, bytes, ct, r.extraHeaders, r.replay)
      case Left(f) =>
        val headers = Vector.newBuilder[(String, String)]
        if f.challenge then headers += "WWW-Authenticate" -> "Bearer realm=\"scholarchain\""
        f.allow.foreach(a => headers += "Allow" -> a)
        retryAfter(f).foreach(s => headers += "Retry-After" -> s.toString)
        (
          f.error.status,
          ujson.write(ErrorBody.of(f, ctx)).getBytes(UTF_8),
          "application/json; charset=utf-8",
          headers.result(),
          false
        )
    try
      val h = ex.getResponseHeaders
      h.set("Content-Type", contentType)
      h.set("X-Request-Id", ctx.requestId)
      h.set("X-Trace-Id", ctx.traceId)
      h.set("traceparent", s"00-${ctx.traceId}-${ids.spanId()}-${ctx.traceFlags}")
      h.set("Cache-Control", "no-store")
      h.set("X-Content-Type-Options", "nosniff")
      if replay then h.set("Idempotent-Replay", "true")
      extra.foreach((k, v) => h.set(k, v))
      ex.sendResponseHeaders(status, body.length.toLong)
      val os = ex.getResponseBody
      os.write(body)
      os.close()
    catch case _: IOException => () // the client went away
    finally ex.close()
    status

/** The error body, the same for every failure. */
object ErrorBody:
  def of(f: ApiFailure, ctx: RequestContext): ujson.Value =
    val e = ujson.Obj(
      "code" -> f.error.code,
      "message" -> f.message,
      "traceId" -> ctx.traceId,
      "requestId" -> ctx.requestId
    )
    f.queryId.foreach(q => e("queryId") = q)
    ujson.Obj("error" -> e)
