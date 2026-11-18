package scholarchain.tests.support

import java.io.ByteArrayOutputStream
import java.net.{InetSocketAddress, Socket, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters.*
import scala.util.Try

import org.apache.logging.log4j.{Level, LogManager}
import org.apache.logging.log4j.core.{LogEvent, LoggerContext}
import org.apache.logging.log4j.core.appender.AbstractAppender
import org.apache.logging.log4j.core.config.{Configurator, Property}

/** One HTTP answer, as the tests of the services API read it (test-engineer, T1). */
final case class Reply(status: Int, headers: Map[String, List[String]], body: String):
  def header(name: String): Option[String] = headers.get(name.toLowerCase).flatMap(_.headOption)
  def all(name: String): List[String] = headers.getOrElse(name.toLowerCase, Nil)
  lazy val json: ujson.Value = ujson.read(body)
  def jsonOpt: Option[ujson.Value] = Try(ujson.read(body)).toOption
  def errorCode: String = json("error")("code").str

/** The shared record of every secret-like value a test sent: an API key, an Idempotency-Key, a
  * question. The service logs of the whole suite are checked against it (law 7: they are data).
  */
/** One recorded log event: the formatted message and, if the call passed a Throwable, its stack. */
final case class CapturedEvent(line: String, thrown: Option[String])

object LogCapture:
  private val events = new ConcurrentLinkedQueue[CapturedEvent]()
  private val sentinels = new ConcurrentLinkedQueue[String]()

  /** The one-time installation. A `lazy val` initialiser is run by exactly one thread while every
    * other caller BLOCKS until it has finished, so no suite sends traffic before the appender is
    * attached (the earlier `compareAndSet` let a second caller return while the first was still
    * wiring the appender). The logging configuration is mutated here and nowhere else, so it is
    * never reconfigured while another suite is logging.
    */
  private lazy val installedOnce: Unit =
    Configurator.setLevel("scholarchain.services", Level.INFO)
    val ctx = LogManager.getContext(false).asInstanceOf[LoggerContext]
    val app = new AbstractAppender("svc-capture", null, null, true, Property.EMPTY_ARRAY):
      def append(e: LogEvent): Unit =
        val t = Option(e.getThrown).map { th =>
          val sw = new java.io.StringWriter
          th.printStackTrace(new java.io.PrintWriter(sw))
          sw.toString
        }
        events.add(CapturedEvent(e.getMessage.getFormattedMessage, t))
        ()
    app.start()
    val cfg = ctx.getConfiguration
    cfg.addAppender(app)
    val lc = cfg.getLoggerConfig("scholarchain.services")
    lc.addAppender(app, Level.INFO, null)
    lc.setAdditive(false)
    ctx.updateLoggers()

  /** Attaches the recording appender to the logger the service logs through
    * (`scholarchain.services`). Safe to call from any thread, any number of times; returns only
    * once the appender is attached.
    */
  def install(): Unit = installedOnce

  def captured: Vector[String] = events.asScala.toVector.map(_.line)

  /** Every event with its Throwable text (for specs that check what the logger was handed). */
  def capturedEvents: Vector[CapturedEvent] = events.asScala.toVector

  /** The captured lines that belong to one test: JSON objects whose `requestId` is in `ids`. Lines
    * written by other suites running in parallel in the same JVM carry other request IDs and are
    * excluded, so a per-test count or check cannot be disturbed by them.
    */
  def forRequests(ids: Set[String]): Vector[ujson.Value] =
    captured.flatMap(l => Try(ujson.read(l)).toOption).filter { j =>
      j.objOpt.exists(_.get("requestId").exists(r => r.strOpt.exists(ids)))
    }

  /** This test's lines of one event, waiting (bounded) until `expected` of them are there.
    *
    * Why a wait: the server writes the access line AFTER it has written the response
    * (`ApiServer.scala` `write(...)` at line 152, then `log.access(...)` at line 155), so a client
    * can see the reply before the line is in the log. Gate 1 (`.ops/gate.log`, 4254-4256) saw "9
    * access lines for 10 requests" under full-suite load: line 02 had not been logged yet when the
    * count was taken. Polling until the expected count is reached (or `timeoutMs` passes, then
    * returning what is there so the caller's assertion reports the real count) removes the race
    * without weakening the assertion.
    */
  def awaitEvent(
      ids: Set[String],
      event: String,
      expected: Int,
      timeoutMs: Long = 10000L
  ): Vector[ujson.Value] =
    val deadline = System.nanoTime() + timeoutMs * 1000000L
    def mine = forRequests(ids).filter(_.obj.get("event").exists(_.strOpt.contains(event)))
    var found = mine
    while found.size < expected && System.nanoTime() < deadline do
      Thread.sleep(10)
      found = mine
    found

  /** Registers a value that must never reach a log line. Short values are ignored (a 4-character
    * token would match by chance).
    */
  def register(value: String): Unit =
    if value != null && value.length >= 8 then
      sentinels.add(value)
      ()

  def registered: Vector[String] = sentinels.asScala.toVector.distinct

  /** The (line, sentinel) pairs where a captured line contains a registered value. Pure, so a test
    * can feed it a planted line.
    */
  def leaks(logLines: Seq[String], secrets: Seq[String]): Vector[(String, String)] =
    for
      l <- logLines.toVector
      s <- secrets.toVector.distinct
      if l.contains(s)
    yield (l, s)

  /** Asserts the whole captured log so far is clean of every value registered so far. */
  def assertClean(): Unit =
    val bad = leaks(captured, registered)
    if bad.nonEmpty then
      throw new AssertionError(
        s"${bad.size} log line(s) hold a registered secret; first line: " +
          bad.head._1.take(300)
      )

object Api:
  private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
  private val counter = new AtomicInteger(0)

  /** A fresh Idempotency-Key that is at least 8 characters, so the log check can use it. */
  def fresh(tag: String): String =
    s"$tag-${counter.incrementAndGet()}-${java.util.UUID.randomUUID().toString.take(8)}"

  private def noteSecrets(headers: Map[String, String], body: Option[Array[Byte]]): Unit =
    headers.foreach { (k, v) =>
      k.toLowerCase match
        case "authorization" =>
          val token = v.stripPrefix("Bearer ").stripPrefix("bearer ")
          LogCapture.register(token)
          token.indexOf('~') match
            case i if i >= 0 => LogCapture.register(token.substring(i + 1))
            case _ => ()
        case "idempotency-key" => LogCapture.register(v)
        case _ => ()
    }
    body.foreach { b =>
      Try(ujson.read(new String(b, UTF_8))).toOption.foreach {
        case o: ujson.Obj =>
          o.value.get("question").collect { case ujson.Str(q) => q }.foreach { q =>
            if q.length >= 12 then LogCapture.register(q)
          }
        case _ => ()
      }
    }

  def send(
      base: String,
      method: String,
      path: String,
      headers: Map[String, String] = Map.empty,
      body: Option[Array[Byte]] = None,
      bodyStream: Option[() => java.io.InputStream] = None,
      extraHeaders: Seq[(String, String)] = Nil
  ): Reply =
    noteSecrets(headers ++ extraHeaders, body)
    val b = HttpRequest.newBuilder(URI.create(base + path))
    val publisher = (body, bodyStream) match
      case (Some(bytes), _) => HttpRequest.BodyPublishers.ofByteArray(bytes)
      case (_, Some(s)) => HttpRequest.BodyPublishers.ofInputStream(() => s())
      case _ => HttpRequest.BodyPublishers.noBody()
    b.method(method, publisher)
    headers.foreach((k, v) => b.header(k, v))
    extraHeaders.foreach((k, v) => b.header(k, v))
    val r = client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray())
    val hs = r.headers().map().asScala.map((k, v) => k.toLowerCase -> v.asScala.toList).toMap
    Reply(r.statusCode(), hs, new String(r.body(), UTF_8))

  def get(
      base: String,
      path: String,
      token: Option[String] = None,
      extra: Map[String, String] = Map.empty
  ): Reply =
    send(
      base,
      "GET",
      path,
      token.map(t => Map("Authorization" -> s"Bearer $t")).getOrElse(Map.empty) ++ extra
    )

  def post(
      base: String,
      question: String,
      key: String,
      token: String,
      mode: Option[String] = None,
      extra: Map[String, String] = Map.empty
  ): Reply =
    val o = ujson.Obj("question" -> question)
    mode.foreach(m => o("mode") = m)
    postBytes(base, ujson.write(o).getBytes(UTF_8), Some(key), token, extra)

  def postBytes(
      base: String,
      bytes: Array[Byte],
      key: Option[String],
      token: String,
      extra: Map[String, String] = Map.empty,
      contentType: String = "application/json"
  ): Reply =
    send(
      base,
      "POST",
      "/v1/query",
      Map("Authorization" -> s"Bearer $token", "Content-Type" -> contentType) ++
        key.map("Idempotency-Key" -> _) ++ extra,
      Some(bytes)
    )

  /** Polls a job until its status is in `until` (or `seconds` pass); returns the last reply. */
  def awaitJob(
      base: String,
      jobId: String,
      token: String,
      until: Set[String],
      seconds: Int = 20
  ): Reply =
    val deadline = System.nanoTime() + seconds * 1_000_000_000L
    var last = get(base, s"/v1/jobs/$jobId", Some(token))
    while !last.jsonOpt.flatMap(j => Try(j("status").str).toOption).exists(until.contains) &&
      System.nanoTime() < deadline
    do
      Thread.sleep(25)
      last = get(base, s"/v1/jobs/$jobId", Some(token))
    last

/** A bare socket client: sends exactly the bytes given, so a test can make a request the JDK client
  * would refuse to build (two Authorization lines, a bare chunked body, a control character).
  */
object RawHttp:
  def send(port: Int, request: Array[Byte], readTimeoutMs: Int = 8000): Reply =
    val s = new Socket()
    try
      s.connect(new InetSocketAddress("127.0.0.1", port), 3000)
      s.setSoTimeout(readTimeoutMs)
      val out = s.getOutputStream
      out.write(request)
      out.flush()
      val buf = new ByteArrayOutputStream()
      val in = s.getInputStream
      val chunk = new Array[Byte](4096)
      // stop at the first complete response: headers plus a Content-Length body
      def complete(): Boolean =
        val text = new String(buf.toByteArray, UTF_8)
        val split = text.indexOf("\r\n\r\n")
        split >= 0 && {
          val head = text.substring(0, split).toLowerCase
          val len = "content-length:[ \\t]*([0-9]+)".r.findFirstMatchIn(head).map(_.group(1).toInt)
          len.exists(l => buf.size() >= split + 4 + l)
        }
      var n = 0
      try
        while !complete() && { n = in.read(chunk); n >= 0 } do buf.write(chunk, 0, n)
      catch case _: java.net.SocketTimeoutException => ()
      parse(buf.toByteArray)
    finally s.close()

  private def parse(bytes: Array[Byte]): Reply =
    val text = new String(bytes, UTF_8)
    val split = text.indexOf("\r\n\r\n")
    val head = if split < 0 then text else text.substring(0, split)
    val body = if split < 0 then "" else text.substring(split + 4)
    val lines = head.split("\r\n").toList
    val status = lines.head.split(" ")(1).toInt
    val hs = lines.tail.flatMap { l =>
      l.indexOf(':') match
        case i if i > 0 => Some(l.substring(0, i).toLowerCase -> l.substring(i + 1).trim)
        case _ => None
    }.groupBy(_._1).map((k, v) => k -> v.map(_._2))
    Reply(status, hs, body)

  def request(
      method: String,
      path: String,
      headers: Seq[(String, String)],
      body: Array[Byte] = Array.emptyByteArray
  ): Array[Byte] =
    val sb = new StringBuilder
    sb ++= s"$method $path HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n"
    headers.foreach((k, v) => sb ++= s"$k: $v\r\n")
    sb ++= "\r\n"
    sb.result().getBytes(UTF_8) ++ body

/** Structural comparison of a live JSON value with an example: the same object keys (recursively),
  * the same JSON type at every position, array elements compared against the example's first
  * element. A null on either side matches any type (an optional field), but a key present in one
  * and missing in the other is always a difference.
  */
object Shape:
  def kind(v: ujson.Value): String = v match
    case _: ujson.Obj => "object"
    case _: ujson.Arr => "array"
    case _: ujson.Str => "string"
    case _: ujson.Num => "number"
    case _: ujson.Bool => "boolean"
    case ujson.Null => "null"

  def diff(expected: ujson.Value, actual: ujson.Value, path: String = "$"): Vector[String] =
    (expected, actual) match
      case (ujson.Null, _) | (_, ujson.Null) => Vector.empty
      case (e: ujson.Obj, a: ujson.Obj) =>
        val ek = e.value.keySet
        val ak = a.value.keySet
        (ek -- ak).toVector.sorted.map(k => s"$path.$k: missing in the live reply") ++
          (ak -- ek).toVector.sorted.map(k => s"$path.$k: not in the example") ++
          (ek intersect ak).toVector.sorted.flatMap(k => diff(e.value(k), a.value(k), s"$path.$k"))
      case (e: ujson.Arr, a: ujson.Arr) =>
        if e.value.isEmpty || a.value.isEmpty then Vector.empty
        else a.value.toVector.zipWithIndex.flatMap((x, i) => diff(e.value.head, x, s"$path[$i]"))
      case (e, a) if kind(e) == kind(a) => Vector.empty
      case (e, a) => Vector(s"$path: example ${kind(e)}, live ${kind(a)}")
