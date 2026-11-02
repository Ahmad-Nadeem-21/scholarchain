package scholarchain.tests.adversarial

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.neptune.read.CoauthorCursor
import scholarchain.tests.support.*

/** T1, item 6 (bounds). Body and question limits (including multi-byte and escaped JSON), the graph
  * page cap, cursor tampering, and unknown query parameters. Limits come from the service's own
  * configuration (32768 body bytes, 4000 question characters, graph page cap 100 or 2 in the small
  * rig); each test also shows the value just inside the limit is accepted.
  */
class ServicesBoundsSpec extends AnyFunSuite with BeforeAndAfterAll:
  private val rig = new ServicesRig()
  private val small = new ServicesRig(
    Map(ServicesRig.svc("GRAPH_PAGE_MAX", 2), ServicesRig.svc("GRAPH_PAGE_DEFAULT", 1))
  )

  override def afterAll(): Unit =
    rig.close()
    small.close()
    LogCapture.assertClean()

  private val MaxBody = 32768
  private val MaxQuestion = 4000
  private val Alice = Phase9Graph.id("alice")
  private val Bruno = Phase9Graph.id("bruno")
  private val W1 = Phase9Graph.W1.key
  private val W2 = Phase9Graph.W2.key

  /** A researcher ID that sorts before every real one: a valid "after" position. */
  private val Before = "scr:v2:" + "0" * 32

  private def postBody(bytes: Array[Byte], contentType: String = "application/json"): Reply =
    Api.postBytes(rig.base, bytes, Some(Api.fresh("bnd")), SvcKeys.Alice, contentType = contentType)

  private def question(q: String): Reply =
    postBody(ujson.write(ujson.Obj("question" -> q)).getBytes(UTF_8))

  private def accepted(r: Reply): Boolean = r.status != 400 && r.status != 413 && r.status < 500

  // ---------------------------------------------------------------- the body

  test("a body of exactly the limit is read; one byte more is 413") {
    val head = """{"question":"Compare the communities of Alice Arden and Bruno Brandt."}"""
    val atLimit = (head + " " * (MaxBody - head.length)).getBytes(UTF_8)
    assert(atLimit.length == MaxBody)
    val ok = postBody(atLimit)
    assert(ok.status != 413, ok.body)
    val over = postBody(atLimit :+ ' '.toByte)
    assert(over.status == 413 && over.errorCode == "PAYLOAD_TOO_LARGE", over.body)
    assert(over.body.length < 400)
  }

  test("a declared Content-Length over the limit is refused without waiting for the body") {
    val req = RawHttp.request(
      "POST",
      "/v1/query",
      Seq(
        "Authorization" -> s"Bearer ${SvcKeys.Alice}",
        "Content-Type" -> "application/json",
        "Idempotency-Key" -> Api.fresh("bnd-cl"),
        "Content-Length" -> (MaxBody + 1).toString
      )
    ) // headers only: no body is ever sent
    val t0 = System.nanoTime()
    val r =
      RawHttp.send(rig.server.port, req, 4000)
    assert(r.status == 413, r.toString)
    assert((System.nanoTime() - t0) / 1_000_000L < 3000, "the server waited for the body")
  }

  test("a chunked body that grows past the limit is 413") {
    val big = Array.fill(MaxBody * 4)('a'.toByte)
    val r = Api.send(
      rig.base,
      "POST",
      "/v1/query",
      Map(
        "Authorization" -> s"Bearer ${SvcKeys.Alice}",
        "Content-Type" -> "application/json",
        "Idempotency-Key" -> Api.fresh("bnd-chunk")
      ),
      bodyStream = Some(() => new ByteArrayInputStream(big))
    )
    assert(r.status == 413, r.body)
    // control: a small chunked body is read
    val small0 = ujson.write(ujson.Obj("question" -> SvcQuestions.Ok)).getBytes(UTF_8)
    val ok = Api.send(
      rig.base,
      "POST",
      "/v1/query",
      Map(
        "Authorization" -> s"Bearer ${SvcKeys.Alice}",
        "Content-Type" -> "application/json",
        "Idempotency-Key" -> Api.fresh("bnd-chunk")
      ),
      bodyStream = Some(() => new ByteArrayInputStream(small0))
    )
    assert(ok.status == 200, ok.body)
  }

  test("only application/json (optionally charset utf-8) is accepted as the content type") {
    val good = ujson.write(ujson.Obj("question" -> SvcQuestions.Ok)).getBytes(UTF_8)
    Vector("application/json", "application/json; charset=utf-8", "Application/JSON;charset=UTF-8")
      .foreach(ct => assert(postBody(good, ct).status == 200, ct))
    Vector(
      "text/plain",
      "text/json",
      "application/xml",
      "application/json; charset=utf-16",
      "application/json; boundary=x",
      "multipart/form-data",
      ""
    ).foreach { ct =>
      val r = postBody(good, ct)
      assert(
        r.status == 415 && r.errorCode == "UNSUPPORTED_MEDIA_TYPE",
        s"'$ct': ${r.status} ${r.body}"
      )
    }
    val none = Api.send(
      rig.base,
      "POST",
      "/v1/query",
      Map("Authorization" -> s"Bearer ${SvcKeys.Alice}", "Idempotency-Key" -> Api.fresh("bnd-ct")),
      Some(good)
    )
    assert(none.status == 415)
  }

  // ---------------------------------------------------------------- the question

  test("the question limit is on decoded characters: 4000 accepted, 4001 is 400") {
    assert(accepted(question("a" * MaxQuestion)))
    val r = question("a" * (MaxQuestion + 1))
    assert(r.status == 400 && r.errorCode == "VALIDATION_FAILED", r.body)
    assert(!r.body.contains("aaaaaaaaaa"))
  }

  test("multi-byte text counts in characters (UTF-16 units), not bytes") {
    // 4000 two-byte characters: 8000 bytes, 4000 characters: accepted
    assert(accepted(question("é" * MaxQuestion)))
    assert(question("é" * (MaxQuestion + 1)).status == 400)
    // 4000 three-byte characters
    assert(accepted(question("€" * MaxQuestion)))
    // supplementary characters are two UTF-16 units each: 2000 fit, 2001 do not
    val pair = new String(Character.toChars(0x1d49c))
    assert(pair.length == 2)
    assert(accepted(question(pair * (MaxQuestion / 2))))
    assert(question(pair * (MaxQuestion / 2 + 1)).status == 400)
  }

  test("escaped JSON is bounded on the decoded question, and the body limit still holds") {
    val bs = 92.toChar.toString // a backslash: bs + "u0061" is JSON escape text, not a Scala escape
    def escaped(n: Int): Array[Byte] =
      ("{\"question\":\"" + ((bs + "u0061") * n) + "\"}").getBytes(UTF_8)
    // 4000 escapes = 24006 bytes (under the body limit) = 4000 characters: accepted
    assert(escaped(MaxQuestion).length < MaxBody)
    assert(accepted(postBody(escaped(MaxQuestion))))
    // 4001 escapes: too many characters, still under the body limit: 400, not 413
    val tooLong = postBody(escaped(MaxQuestion + 1))
    assert(tooLong.status == 400 && tooLong.errorCode == "VALIDATION_FAILED", tooLong.body)
    // 6000 escapes = 36006 bytes: over the body limit: 413
    assert(escaped(6000).length > MaxBody)
    assert(postBody(escaped(6000)).status == 413)
  }

  test("an empty or blank question is 400") {
    Vector("", " ", "   \t  ", "\n\n").foreach { q =>
      val r = question(q)
      assert(
        r.status == 400 && r.errorCode == "VALIDATION_FAILED",
        s"'${q.replace("\n", "\\n")}': ${r.body}"
      )
    }
  }

  // ---------------------------------------------------------------- graph limits and pages

  private def neighbors(r: ServicesRig, node: String, query: String): Reply =
    Api.get(r.base, s"/v1/graph/nodes/$node/neighbors?$query", Some(SvcKeys.Alice))

  test("limit above the cap is capped at the cap, and the reply says which limit it used") {
    val big = neighbors(rig, Alice, s"window=$W1&limit=1000")
    assert(big.status == 200 && big.json("limit").num.toInt == 100, big.body)
    assert(neighbors(rig, Alice, s"window=$W1&limit=101").json("limit").num.toInt == 100)
    assert(neighbors(rig, Alice, s"window=$W1&limit=100").json("limit").num.toInt == 100)
    assert(
      neighbors(rig, Alice, s"window=$W1").json("limit").num.toInt == 25,
      "default is graph_page_default"
    )
    // small rig: cap 2, default 1
    val capped = neighbors(small, Alice, s"window=$W1&limit=3")
    assert(
      capped.json("limit").num.toInt == 2 && capped.json("neighbors").arr.size <= 2,
      capped.body
    )
    assert(neighbors(small, Alice, s"window=$W1").json("limit").num.toInt == 1)
    assert(neighbors(small, Alice, s"window=$W1").json("neighbors").arr.size == 1)
  }

  private def walk(r: ServicesRig, node: String, window: String, limit: Int): Vector[Reply] =
    var pages = Vector.empty[Reply]
    var cursor: Option[String] = None
    var more = true
    while more && pages.size < 50 do
      val q = s"window=$window&limit=$limit" + cursor.map(c => s"&cursor=$c").getOrElse("")
      val page = neighbors(r, node, q)
      assert(page.status == 200, page.body)
      pages :+= page
      cursor = page.json.obj.get("next").map(_.str)
      more = cursor.isDefined
    pages

  test(
    "paging with a small limit visits every neighbour exactly once, in the same order as one big page"
  ) {
    val whole =
      neighbors(rig, Alice, s"window=$W1&limit=100").json("neighbors").arr.map(_("nodeId").str)
    assert(whole.size >= 3, s"the fixture should give alice at least three coauthors: $whole")
    val pages = walk(rig, Alice, W1, 1)
    val ids = pages.flatMap(_.json("neighbors").arr.map(_("nodeId").str))
    assert(ids == whole.toVector, s"$ids vs $whole")
    assert(ids.distinct.size == ids.size)
    assert(pages.size == whole.size)
    assert(pages.last.json.obj.get("next").isEmpty, "the last page must not carry a cursor")
    assert(pages.init.forall(_.json.obj.contains("next")))
    // the same walk against the capped rig, asking for more than its cap
    val capped = walk(small, Alice, W1, 5).flatMap(_.json("neighbors").arr.map(_("nodeId").str))
    assert(capped == whole.toVector)
  }

  test("a tampered cursor is refused: payload, signature, truncation") {
    val first = neighbors(rig, Alice, s"window=$W1&limit=1")
    val cursor = first.json("next").str
    val before = rig.graphQueries.size
    // control
    assert(neighbors(rig, Alice, s"window=$W1&limit=1&cursor=$cursor").status == 200)
    def flip(s: String, i: Int): String =
      s.updated(i, if s(i) == 'A' then 'B' else 'A')
    val dot = cursor.lastIndexOf('.')
    val bad = Vector(
      "payload" -> flip(cursor, cursor.indexOf('.') + 3),
      "signature first" -> flip(cursor, dot + 1),
      "signature last" -> flip(cursor, cursor.length - 1),
      "truncated" -> cursor.dropRight(6),
      "no signature" -> cursor.take(dot),
      "swapped parts" -> (cursor.drop(dot + 1) + "." + cursor.take(dot)),
      "prefix changed" -> cursor.replaceFirst("^cc1", "cc2")
    )
    bad.foreach { (label, c) =>
      val r = neighbors(rig, Alice, s"window=$W1&limit=1&cursor=$c")
      assert(
        r.status == 400 && r.errorCode == "VALIDATION_FAILED",
        s"$label: ${r.status} ${r.body}"
      )
    }
    assert(
      rig.graphQueries.size == before + 1,
      "only the control request may have queried the graph"
    )
  }

  test("a cursor from another researcher, another window or another run is refused") {
    val cursor = neighbors(rig, Alice, s"window=$W1&limit=1").json("next").str
    // another researcher
    val otherNode = neighbors(rig, Bruno, s"window=$W1&limit=1&cursor=$cursor")
    assert(otherNode.status == 400, otherNode.body)
    // another window (also served)
    val otherWindow = neighbors(rig, Alice, s"window=$W2&limit=1&cursor=$cursor")
    assert(otherWindow.status == 400, otherWindow.body)
    // a correctly encoded cursor for another run
    val foreign = CoauthorCursor.encode(
      CoauthorCursor.Fields("run:v1:" + "b" * 32, W1, Alice, Before)
    )
    val otherRun = neighbors(rig, Alice, s"window=$W1&limit=1&cursor=$foreign")
    assert(otherRun.status == 400, otherRun.body)
    // control: a cursor built the same way for THIS run is accepted
    val runId = neighbors(rig, Alice, s"window=$W1&limit=1").json("runId").str
    val own = CoauthorCursor.encode(CoauthorCursor.Fields(runId, W1, Alice, Before))
    assert(neighbors(rig, Alice, s"window=$W1&limit=1&cursor=$own").status == 200)
    // none of these refusals leaks the cursor
    assert(!otherNode.body.contains(cursor) && !otherRun.body.contains(foreign))
  }

  test("windows: a served window works, an unserved one is 422, a malformed one is 400") {
    assert(neighbors(rig, Alice, s"window=$W2").status == 200)
    val unserved = neighbors(rig, Alice, "window=1990-1991")
    assert(unserved.status == 422 && unserved.errorCode == "WINDOW_NOT_SERVED", unserved.body)
    assert(neighbors(rig, Alice, "window=9999-9999").status == 422)
    assert(neighbors(rig, Alice, "window=2021-2020").status == 400)
    assert(neighbors(rig, Alice, "").status == 400) // window is required
    val node = Api.get(rig.base, s"/v1/graph/nodes/$Alice?window=1990-1991", Some(SvcKeys.Alice))
    assert(node.status == 422)
  }

  // ---------------------------------------------------------------- unknown parameters

  test("an unknown query parameter is 400 on every route, and the same request without it is not") {
    val job = "/v1/jobs/qs:v1:" + "0" * 32
    val routes = Vector(
      ("GET", "/healthz", None),
      ("GET", "/readyz", None),
      ("GET", "/metrics", Some(SvcKeys.Scrape)),
      ("GET", job, Some(SvcKeys.Alice)),
      ("GET", job + "/result", Some(SvcKeys.Alice)),
      ("GET", "/v1/evidence/ev:v1:" + "0" * 32, Some(SvcKeys.Alice)),
      ("GET", "/v1/explain/qs:v1:" + "0" * 32, Some(SvcKeys.Alice)),
      ("GET", s"/v1/graph/nodes/$Alice", Some(SvcKeys.Alice)),
      ("GET", s"/v1/graph/nodes/$Alice/neighbors?window=$W1", Some(SvcKeys.Alice))
    )
    routes.foreach { (m, path, token) =>
      val sep = if path.contains('?') then "&" else "?"
      val plain = Api.send(
        rig.base,
        m,
        path,
        token.map(t => Map("Authorization" -> s"Bearer $t")).getOrElse(Map.empty)
      )
      assert(plain.status != 400, s"control $path: ${plain.status} ${plain.body}")
      val r = Api.send(
        rig.base,
        m,
        path + sep + "unknownParam=1",
        token.map(t => Map("Authorization" -> s"Bearer $t")).getOrElse(Map.empty)
      )
      assert(r.status == 400 && r.errorCode == "VALIDATION_FAILED", s"$path: ${r.status} ${r.body}")
    }
    val post = Api.send(
      rig.base,
      "POST",
      "/v1/query?debug=true",
      Map(
        "Authorization" -> s"Bearer ${SvcKeys.Alice}",
        "Content-Type" -> "application/json",
        "Idempotency-Key" -> Api.fresh("bnd-q")
      ),
      Some(ujson.write(ujson.Obj("question" -> SvcQuestions.Ok)).getBytes(UTF_8))
    )
    assert(post.status == 400, post.body)
  }
