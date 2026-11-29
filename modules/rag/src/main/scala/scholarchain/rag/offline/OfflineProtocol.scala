package scholarchain.rag.offline

import java.io.{BufferedReader, PrintStream}

import scala.util.control.NonFatal

/** The JSON-lines stdio protocol between the Experiment E runner (through its Python bridge) and
  * the retriever process. One request line in, exactly one response line out, in order; stdout
  * carries protocol lines only (logs go to stderr).
  *
  * {{{
  * {"op":"meta"}
  *   -> {"ok":true,"meta":{"name","version","cloud","anchors_used","indexes":[..],"embedding":{"model_id","model_version","dimension"}|null}}
  * {"op":"retrieve","query":{<queries.jsonl line>},"mode":"graph-only|vector-only|rank-fusion|fused","k":10}
  *   -> {"ok":true,"result":{"ranked":[{"key","score","score_kind"}],"embedding":{"model_id","model_version","dimension","latency_ms"}|null,
  *       "aws_calls":{"embedding","query_vectors"},"abstained":bool,"notes":{<JSON object>
  * }}}
  * {"op":"stats"} -> {"ok":true,"stats":{..}} {"op":"quit"} -> {"ok":true,"bye":true} (the process
  * then exits) }}}
  *
  * A failure is `{"ok":false,"error":"<message>"}`: the bridge raises it and the runner records an
  * error line. A request line over `maxLine` characters, a malformed line, an unknown operation or
  * mode, or an invalid query is answered with an error and the session goes on.
  */
object OfflineProtocol:
  /** Handles one request line; the second value is false after `quit`. */
  def handle(line: String, retriever: OfflineRetriever): (ujson.Obj, Boolean) =
    try
      ujson.read(line) match
        case o: ujson.Obj =>
          o.value.get("op") match
            case Some(ujson.Str("meta")) => (ok("meta" -> metaJson(retriever.meta)), true)
            case Some(ujson.Str("stats")) => (ok("stats" -> retriever.stats), true)
            case Some(ujson.Str("quit")) => (ok("bye" -> ujson.True), false)
            case Some(ujson.Str("retrieve")) => (retrieve(o, retriever), true)
            case _ => (fail("unknown operation"), true)
        case _ => (fail("a request is a JSON object"), true)
    catch case NonFatal(_) => (fail("the request line is not JSON"), true)

  private def retrieve(o: ujson.Obj, retriever: OfflineRetriever): ujson.Obj =
    val parsed =
      for
        q <- o.value.get("query").toRight("the request has no query").flatMap(OfflineQuery.fromJson)
        m <- o.value.get("mode") match
          case Some(ujson.Str(w)) => OfflineMode.parse(w).toRight(s"unknown mode '$w'")
          case _ => Left("the request has no mode")
        k <- o.value.get("k") match
          case Some(ujson.Num(n)) if n.isWhole && n >= 1 && n <= Int.MaxValue => Right(n.toInt)
          case _ => Left("k must be a positive whole number")
      yield (q, m, k)
    parsed match
      case Left(e) => fail(e)
      case Right((q, m, k)) =>
        try
          retriever.retrieve(q, m, k) match
            case Left(e) => fail(e)
            case Right(r) =>
              if r.ranked.exists(i => i.score.isNaN || i.score.isInfinite) then
                fail("a score is not finite")
              else ok("result" -> resultJson(r))
        catch case NonFatal(e) => fail(s"unexpected ${e.getClass.getSimpleName}")

  def metaJson(m: RetrieverMeta): ujson.Obj =
    ujson.Obj(
      "name" -> m.name,
      "version" -> m.version,
      "cloud" -> m.cloud,
      "anchors_used" -> m.anchorsUsed,
      "indexes" -> ujson.Arr.from(m.indexes.map(ujson.Str(_))),
      "embedding" -> m.embedding.fold[ujson.Value](ujson.Null)((id, v, d) =>
        ujson.Obj("model_id" -> id, "model_version" -> v, "dimension" -> d)
      )
    )

  def resultJson(r: Retrieval): ujson.Obj =
    ujson.Obj(
      "ranked" -> ujson.Arr.from(
        r.ranked.map(i =>
          ujson.Obj("key" -> i.key, "score" -> i.score, "score_kind" -> i.scoreKind)
        )
      ),
      "embedding" -> r.embedding.fold[ujson.Value](ujson.Null)(e =>
        ujson.Obj(
          "model_id" -> e.modelId,
          "model_version" -> e.modelVersion,
          "dimension" -> e.dimension,
          "latency_ms" -> e.latencyMs
        )
      ),
      "aws_calls" -> ujson.Obj(
        "embedding" -> r.awsCalls.embedding,
        "query_vectors" -> r.awsCalls.queryVectors
      ),
      "abstained" -> r.abstained,
      "notes" -> r.notes
    )

  private def ok(parts: (String, ujson.Value)*): ujson.Obj =
    val o = ujson.Obj("ok" -> true)
    parts.foreach((k, v) => o(k) = v)
    o

  private def fail(message: String): ujson.Obj =
    ujson.Obj("ok" -> false, "error" -> message.take(500))

  /** Reads one line of at most `max` characters. `None` is end of input; `Left` is a line that was
    * too long (the rest of it is skipped, so the next read starts at the next line).
    */
  def readLine(in: BufferedReader, max: Int): Option[Either[Unit, String]] =
    val sb = new StringBuilder
    var over = false
    var c = in.read()
    if c < 0 then None
    else
      while c >= 0 && c != '\n' do
        if c != '\r' then
          if sb.length < max then sb.append(c.toChar) else over = true
        c = in.read()
      Some(if over then Left(()) else Right(sb.toString))

  /** The serve loop: until `quit` or end of input. */
  def serve(in: BufferedReader, out: PrintStream, retriever: OfflineRetriever, max: Int): Unit =
    var go = true
    while go do
      readLine(in, max) match
        case None => go = false
        case Some(Left(_)) =>
          out.println(ujson.write(fail(s"the request line is over $max characters")))
          out.flush()
        case Some(Right(line)) if line.trim.isEmpty => ()
        case Some(Right(line)) =>
          val (response, more) = handle(line, retriever)
          out.println(ujson.write(response))
          out.flush()
          go = more
