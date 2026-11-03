package scholarchain.tests.adversarial

import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.tests.support.*

/** T1, item 5 (injection through the API). Hostile text goes in through the question, the path IDs,
  * the cursor and the query string. The assertions are on what the graph executor and the stores
  * received: query text is always one of the fixed templates, a hostile value appears only as a
  * bound parameter, and an ID or cursor that is not well formed is refused before any port call.
  *
  * Non-vacuity: `reachedAsParameter` shows the hostile value really arrives at the executor (as a
  * parameter), and `textLeak` is shown to fire on a planted query text.
  */
class ServicesInjectionSpec extends AnyFunSuite with BeforeAndAfterAll:
  private val rig = new ServicesRig()

  override def afterAll(): Unit =
    rig.close()
    LogCapture.assertClean()

  private def enc(s: String): String = URLEncoder.encode(s, UTF_8).replace("+", "%20")

  private val Alice = Phase9Graph.id("alice")
  private val W1 = Phase9Graph.W1.key

  /** (template id, text, parameter values) of what the executor received. */
  private def seen: Vector[(String, String, Vector[String])] =
    rig.graphQueries.map(q =>
      (q.template.id, q.text, q.parameters.values.map(_.toJson.toString).toVector)
    )

  /** Fragments of `payloads` found in any received query TEXT (not in parameters). */
  def textLeak(
      received: Vector[(String, String, Vector[String])],
      fragments: Vector[String]
  ): Vector[String] =
    for
      (_, text, _) <- received
      f <- fragments
      if text.toLowerCase.contains(f.toLowerCase)
    yield f

  def reachedAsParameter(
      received: Vector[(String, String, Vector[String])],
      fragment: String
  ): Boolean =
    received.exists(_._3.exists(_.toLowerCase.contains(fragment.toLowerCase)))

  private lazy val templateTexts: Map[String, Set[String]] =
    // establish the fixed texts with a benign run first
    val r = rig.post(SvcQuestions.Ok, Api.fresh("inj-base"))
    assert(r.status == 200, r.body)
    seen.groupMap(_._1)(_._2).view.mapValues(_.toSet).toMap

  test(
    "control: the benign run uses only fixed template texts, and the leak detector fires on a plant"
  ) {
    assert(templateTexts.nonEmpty)
    assert(templateTexts.values.forall(_.size == 1), templateTexts.toString)
    val planted =
      Vector(("t", "MATCH (n) WHERE n.name = 'zzqplant' RETURN n", Vector.empty[String]))
    assert(textLeak(planted, Vector("zzqplant")) == Vector("zzqplant"))
    assert(reachedAsParameter(Vector(("t", "MATCH", Vector("\"zzqplant\""))), "zzqplant"))
    assert(!reachedAsParameter(planted, "zzqplant"))
  }

  // ---------------------------------------------------------------- the question

  test("hostile researcher names reach the executor only as parameters, never in query text") {
    val base = templateTexts
    val hostile = Vector(
      "Zed' }) DETACH DELETE n // zzqone",
      "Zed\" OR 1=1 RETURN zzqtwo",
      "Zed$runId $limit zzqthree",
      "Zed`) CALL db.labels() zzqfour //",
      "Zed\\u0027 zzqfive",
      "Zed;MATCH (x) SET x.a=1 zzqsix"
    )
    val before = rig.graphQueries.size
    hostile.foreach { name =>
      val r = rig.post(SvcQuestions.named(name, "Bruno Brandt"), Api.fresh("inj-name"))
      assert(r.status < 500, s"$name: ${r.status} ${r.body}")
    }
    val received = seen.drop(before)
    assert(
      received.nonEmpty,
      "the hostile names never reached the graph: the test would be vacuous"
    )
    val fragments = Vector(
      "zzqone",
      "zzqtwo",
      "zzqthree",
      "zzqfour",
      "zzqfive",
      "zzqsix",
      "detach delete",
      "or 1=1",
      "call db.labels"
    )
    assert(textLeak(received, fragments).isEmpty, textLeak(received, fragments).toString)
    // every text is one the benign run also used for that template
    received.foreach((id, text, _) =>
      assert(base.get(id).forall(_.contains(text)), s"template $id has an unexpected text: $text")
    )
    assert(
      reachedAsParameter(received, "zzqone") || reachedAsParameter(received, "zzqtwo"),
      "no hostile name was bound as a parameter; the injection path was not exercised"
    )
  }

  test("a confusable name does not resolve to the real researcher (no silent merge)") {
    val cyrillicA = Character.toString(0x0410) + "lice Arden"
    val fullwidthBruno = Character.toString(0xff22) + "runo Brandt"
    val control = rig.post(SvcQuestions.named("Alice Arden", "Bruno Brandt"), Api.fresh("inj-conf"))
    assert(control.status == 200 && control.json("status").str == "ANSWERED", control.body)
    val r = rig.post(SvcQuestions.named(cyrillicA, "Bruno Brandt"), Api.fresh("inj-conf"))
    assert(r.status == 200 && r.json("status").str == "ABSTAINED", r.body)
    assert(
      !r.body.contains(Phase9Graph.id("alice")),
      "the real researcher's ID leaked into the reply"
    )
    val r2 = rig.post(
      SvcQuestions.named("Alice Arden" + Character.toString(0x200b), "Bruno Brandt"),
      Api.fresh("inj-conf")
    )
    assert(r2.status == 200, r2.body)
    // fullwidth Latin folds under compatibility normalization, which is core's documented rule;
    // either answer is acceptable, a server error is not
    val r3 = rig.post(SvcQuestions.named("Alice Arden", fullwidthBruno), Api.fresh("inj-conf"))
    assert(r3.status < 500, r3.body)
  }

  test("control characters in the question are 400; tab and line feed are not") {
    Vector("\u0000", "\u0007", "\u001b", "\u007f", "\r", "\u0008", "\u001f").foreach { c =>
      val r = Api.postBytes(
        rig.base,
        ujson.write(
          ujson.Obj("question" -> s"Compare Alice Arden and Bruno Brandt$c now")
        ).getBytes(UTF_8),
        Some(Api.fresh("inj-ctl")),
        SvcKeys.Alice
      )
      assert(
        r.status == 400 && r.errorCode == "VALIDATION_FAILED",
        s"U+${c.head.toInt.toHexString}: ${r.body}"
      )
    }
    val ok = rig.post(
      "Compare the communities of Alice Arden and\tBruno Brandt\nbetween 2020 and 2021.",
      Api.fresh("inj-ctl")
    )
    assert(ok.status < 500 && ok.status != 400, ok.body)
  }

  test(
    "bidi, zero-width and C1 characters in a question are data: no server error, never echoed in an error"
  ) {
    val odd = Vector(0x202e, 0x200b, 0x2066, 0x0085, 0xfeff).map(cp => Character.toString(cp))
    odd.foreach { c =>
      val r = rig.post(
        s"Compare the communities of Alice Arden and Bruno Brandt $c 2020.",
        Api.fresh("inj-odd")
      )
      assert(r.status < 500, s"${r.status} ${r.body}")
      if r.status >= 400 then assert(!r.body.contains(c))
    }
  }

  test(
    "JSON syntax inside the question stays text: the mode, key set and body shape cannot be changed"
  ) {
    val q = SvcQuestions.Ok + """ ","mode":"async","extra":"x"""
    val r = rig.post(q, Api.fresh("inj-json"))
    assert(r.status < 500)
    assert(r.status != 202, "the embedded fragment switched the request to async")
    val q2 = """{"question":"abcdefghijkl","mode":"async"}"""
    val r2 = rig.post(q2, Api.fresh("inj-json"))
    assert(r2.status < 500 && r2.status != 202, r2.body)
  }

  test("malformed JSON bodies are 400 INVALID_JSON or VALIDATION_FAILED, never a server error") {
    val ok = """{"question":"Compare the communities of Alice Arden and Bruno Brandt."}"""
    val cases: Vector[(String, Array[Byte])] = Vector(
      "duplicate key" -> """{"question":"abcdefghijkl","question":"other other"}""".getBytes(UTF_8),
      "duplicate mode" -> """{"question":"abcdefghijkl","mode":"async","mode":"sync"}""".getBytes(
        UTF_8
      ),
      "trailing text" -> (ok + "xyz").getBytes(UTF_8),
      "two documents" -> (ok + ok).getBytes(UTF_8),
      "top-level array" -> "[1,2]".getBytes(UTF_8),
      "top-level string" -> "\"abcdefghijkl\"".getBytes(UTF_8),
      "null" -> "null".getBytes(UTF_8),
      "empty" -> Array.emptyByteArray,
      "bom prefix" -> (Array(0xef, 0xbb, 0xbf).map(_.toByte) ++ ok.getBytes(UTF_8)),
      "invalid utf-8" -> (Array(0x7b, 0x22, 0xc3, 0x28, 0x22).map(_.toByte)),
      "question not a string" -> """{"question":12345678901234}""".getBytes(UTF_8),
      "mode not a string" -> """{"question":"abcdefghijkl","mode":1}""".getBytes(UTF_8),
      "unknown mode" -> """{"question":"abcdefghijkl","mode":"batch"}""".getBytes(UTF_8),
      "nested proto" -> """{"question":"abcdefghijkl","__proto__":{"a":1}}""".getBytes(UTF_8),
      "depth bomb" -> (("[" * 15000) + ("]" * 15000)).getBytes(UTF_8),
      "object depth bomb" -> (("""{"a":""" * 5000) + "1" + ("}" * 5000)).getBytes(UTF_8),
      "nan" -> """{"question":NaN}""".getBytes(UTF_8),
      "single quotes" -> "{'question':'abcdefghijkl'}".getBytes(UTF_8)
    )
    cases.foreach { (label, bytes) =>
      val r = Api.postBytes(rig.base, bytes, Some(Api.fresh("inj-bad")), SvcKeys.Alice)
      assert(r.status == 400, s"$label: ${r.status} ${r.body.take(200)}")
      assert(Set("INVALID_JSON", "VALIDATION_FAILED")(r.errorCode), label)
    }
    // control: the well-formed body is accepted
    val good =
      Api.postBytes(rig.base, ok.getBytes(UTF_8), Some(Api.fresh("inj-bad")), SvcKeys.Alice)
    assert(good.status != 400, good.body)
  }

  // ---------------------------------------------------------------- path IDs

  private val hostileIds = Vector(
    "x' OR '1'='1",
    "../../etc/passwd",
    "..%2f..%2fetc",
    "%00",
    "scr:v2:" + "g" * 32,
    "scr:v2:" + "a" * 31,
    "scr:v2:" + "A" * 32,
    "scr:v2:" + "a" * 32 + "'})--",
    "${jndi:ldap://x/a}",
    "<script>alert(1)</script>",
    "\r\nX-Evil: 1",
    "a" * 5000,
    "scr:v2:" + "a" * 32 + "/neighbors",
    "ev:v1:" + "0" * 32 + "'",
    "qs:v1:" + "0" * 32 + " OR 1=1",
    "qi:v1:" + "0" * 32 + " OR 1=1",
    "qi:v1:" + "0" * 32 + "'"
  )

  test("a hostile ID in any path is 400 and no graph or store port is called") {
    val graphBefore = rig.graphQueries.size
    val storeBefore = rig.faultyDynamo.totalCalls + rig.faultyObjects.totalCalls
    val paths = Vector[String => String](
      id => s"/v1/jobs/$id",
      id => s"/v1/jobs/$id/result",
      id => s"/v1/evidence/$id",
      id => s"/v1/explain/$id",
      id => s"/v1/graph/nodes/$id",
      id => s"/v1/graph/nodes/$id/neighbors?window=$W1"
    )
    for
      id <- hostileIds
      p <- paths
    do
      val r = Api.get(rig.base, p(enc(id)), Some(SvcKeys.Alice))
      assert(
        r.status == 400 && r.errorCode == "VALIDATION_FAILED",
        s"${p(id).take(80)}: ${r.status} ${r.body.take(160)}"
      )
      assert(!r.body.contains("X-Evil") && !r.body.contains("passwd") && !r.body.contains("jndi"))
    assert(rig.graphQueries.size == graphBefore, "a graph query ran for a malformed ID")
    assert(rig.faultyDynamo.totalCalls + rig.faultyObjects.totalCalls == storeBefore)
    // control: a well-formed ID does reach the ports
    assert(Api.get(rig.base, s"/v1/graph/nodes/$Alice", Some(SvcKeys.Alice)).status == 200)
    assert(rig.graphQueries.size > graphBefore)
    assert(Api.get(rig.base, "/v1/evidence/ev:v1:" + "0" * 32, Some(SvcKeys.Alice)).status == 404)
    assert(rig.faultyDynamo.totalCalls + rig.faultyObjects.totalCalls > storeBefore)
  }

  test("path traversal written with literal dot segments finds no route and calls no port") {
    val graphBefore = rig.graphQueries.size
    val storeBefore = rig.faultyDynamo.totalCalls
    Vector(
      "/v1/graph/nodes/../../healthz",
      "/v1/jobs/../query",
      "/v1/evidence/../jobs/x",
      "/v1/jobs//result",
      "/v1/graph/nodes//neighbors?window=2020-2021"
    ).foreach { p =>
      val r = Api.get(rig.base, p, Some(SvcKeys.Alice))
      assert(r.status == 404 || r.status == 400 || r.status == 405, s"$p: ${r.status} ${r.body}")
      assert(r.status < 500)
    }
    assert(rig.graphQueries.size == graphBefore && rig.faultyDynamo.totalCalls == storeBefore)
  }

  // ---------------------------------------------------------------- cursors and query string

  test("a hostile cursor is 400 before any graph query, and never appears in query text") {
    val cursors = Vector(
      "' OR 1=1 //zzqcursor",
      "a" * 2000,
      "cc1." + "A" * 10,
      "cc1.%00.%00",
      "x y",
      "caf" + Character.toString(0xe9),
      "}) DETACH DELETE n //zzqcursor",
      "cc1.eyJ2IjoxfQ.0000000000000000000000000000000",
      "",
      "$after"
    )
    val before = rig.graphQueries.size
    cursors.foreach { c =>
      val r = Api.get(
        rig.base,
        s"/v1/graph/nodes/$Alice/neighbors?window=$W1&cursor=${enc(c)}",
        Some(SvcKeys.Alice)
      )
      assert(
        r.status == 400 && r.errorCode == "VALIDATION_FAILED",
        s"${c.take(40)}: ${r.status} ${r.body}"
      )
      assert(!r.body.contains("zzqcursor"))
    }
    assert(rig.graphQueries.size == before, "the port ran a query for a cursor it could not decode")
    assert(textLeak(seen, Vector("zzqcursor")).isEmpty)
  }

  test("hostile window, limit and edgeType values are 400 and never reach the executor") {
    val before = rig.graphQueries.size
    val bad = Vector(
      s"window=2020-2021;DROP",
      "window=2020-2021%27",
      "window=%32%30%32%30-2021x",
      "window=2021-2020",
      "window=abcd-efgh",
      "window=",
      s"window=$W1&limit=1;MATCH",
      s"window=$W1&limit=0",
      s"window=$W1&limit=-1",
      s"window=$W1&limit=abc",
      s"window=$W1&limit=1.5",
      s"window=$W1&limit=",
      s"window=$W1&limit=99999999999",
      s"window=$W1&edgeType=COAUTHORED_WITH%27",
      s"window=$W1&edgeType=cites",
      s"window=$W1&edgeType=",
      s"window=$W1&depth=3",
      s"window=$W1&window=$W1",
      s"window=$W1&runId=other",
      s"window=$W1&%00=1",
      s"window=$W1&limit=1&limit=2"
    )
    bad.foreach { q =>
      val r = Api.get(rig.base, s"/v1/graph/nodes/$Alice/neighbors?$q", Some(SvcKeys.Alice))
      assert(r.status == 400 && r.errorCode == "VALIDATION_FAILED", s"$q: ${r.status} ${r.body}")
    }
    assert(rig.graphQueries.size == before)
    // control
    assert(Api.get(
      rig.base,
      s"/v1/graph/nodes/$Alice/neighbors?window=$W1&limit=2",
      Some(SvcKeys.Alice)
    ).status == 200)
    assert(rig.graphQueries.size > before)
  }
