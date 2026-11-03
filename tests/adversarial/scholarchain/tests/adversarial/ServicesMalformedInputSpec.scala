package scholarchain.tests.adversarial

import java.nio.charset.StandardCharsets.UTF_8

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.auth.{
  ApiKeyStore,
  ApiKeys,
  AuthFailure,
  HashedApiKeyVerifier,
  Permission,
  StoredApiKey
}
import scholarchain.tests.support.*

/** T-C category 19, the gaps that `ServicesAuthSpec` and `ServicesBoundsSpec` leave:
  *
  *   - request bodies that are JSON but not the request: wrong root, wrong field types, trailing
  *     data, truncation, invalid UTF-8, a nesting bomb under the byte limit. Each is answered 400
  *     (never 5xx, never an echo of the body), starts no session and calls no model;
  *   - the verifier itself (`HashedApiKeyVerifier`), below HTTP: token boundaries, a store that is
  *     not asked for a token that cannot be valid, a store that fails for a well-formed token.
  */
class ServicesMalformedInputSpec extends AnyFunSuite with BeforeAndAfterAll:
  private lazy val rig = new ServicesRig()
  override def afterAll(): Unit =
    rig.close()
    LogCapture.assertClean()

  private def post(bytes: Array[Byte], key: Option[String] = Some(Api.fresh("mf"))): Reply =
    Api.postBytes(rig.base, bytes, key, SvcKeys.Alice)

  private def post(text: String): Reply = post(text.getBytes(UTF_8))

  private val q = ujson.write(SvcQuestions.Ok)

  /** One UTF-16 unit from its code (the formatter rewrites escapes, so none are written here). */
  private def cp(unit: Int): String = String.valueOf(unit.toChar)

  private def writes(): Int = rig.faultyDynamo.calls("put") + rig.faultyDynamo.calls("update")

  /** An input and the check that it is refused cleanly. */
  private final case class Bad(label: String, body: Array[Byte])

  private def bad(label: String, text: String): Bad = Bad(label, text.getBytes(UTF_8))

  private val Refused = Vector(
    bad("empty body", ""),
    bad("JSON null", "null"),
    bad("JSON array", "[]"),
    bad("JSON string", q),
    bad("JSON number", "123"),
    bad("JSON true", "true"),
    bad("empty object (no question)", "{}"),
    bad("question null", """{"question":null}"""),
    bad("question number", """{"question":123}"""),
    bad("question true", """{"question":true}"""),
    bad("question array", s"""{"question":[$q]}"""),
    bad("question object", s"""{"question":{"text":$q}}"""),
    bad("mode unknown value", s"""{"question":$q,"mode":"turbo"}"""),
    bad("mode number", s"""{"question":$q,"mode":1}"""),
    bad("mode object", s"""{"question":$q,"mode":{"a":1}}"""),
    bad("trailing second document", s"""{"question":$q} {"question":$q}"""),
    bad("trailing garbage", s"""{"question":$q}xyz"""),
    bad("truncated string", """{"question":"Compare the commun"""),
    bad("truncated object", s"""{"question":$q"""),
    bad("single quotes", s"""{'question':'Compare the communities'}"""),
    bad("comment inside", s"""{"question":$q /* hi */}"""),
    bad("a number with an enormous exponent as the question", """{"question":1e999999999}"""),
    bad(
      "nesting bomb as an unknown field",
      s"""{"question":$q,"x":${"[" * 12000}""" + "]" * 12000 + "}"
    ),
    bad("nesting bomb as the root", "[" * 20000),
    Bad(
      "invalid UTF-8 in the question",
      """{"question":"Compare """.getBytes(UTF_8) ++
        Array[Byte](0xc3.toByte, 0x28, 0xff.toByte) ++ "\"}".getBytes(UTF_8)
    ),
    Bad(
      "overlong UTF-8 sequence",
      "{\"question\":\"".getBytes(UTF_8) ++
        Array[Byte](0xc0.toByte, 0xaf.toByte) ++ "\"}".getBytes(UTF_8)
    ),
    Bad("UTF-16 bytes", """{"question":"x"}""".getBytes("UTF-16LE"))
  )

  /** Inputs that are not JSON at all (INVALID_JSON) and inputs that are JSON of the wrong shape
    * (VALIDATION_FAILED). The rest may be either, depending on the parser's own limits.
    */
  private val NotJson = Set(
    "empty body",
    "trailing second document",
    "trailing garbage",
    "truncated string",
    "truncated object",
    "single quotes",
    "comment inside"
  )
  private val WellFormedJson = Set(
    "JSON null",
    "JSON array",
    "JSON string",
    "JSON number",
    "JSON true",
    "empty object (no question)",
    "question null",
    "question number",
    "question true",
    "question array",
    "question object",
    "mode unknown value",
    "mode number",
    "mode object"
  )

  test("19. non-vacuity: the same endpoint answers a well-formed request") {
    val r = post(ujson.write(ujson.Obj("question" -> SvcQuestions.Ok)))
    assert(r.status == 200 && r.json("status").str == "ANSWERED", r.body)
  }

  test(
    "19. every malformed body is 400 (INVALID_JSON or VALIDATION_FAILED), starts nothing and echoes nothing"
  ) {
    val models = (rig.plannerLlm.calls.get, rig.synthLlm.calls.get)
    val w = writes()
    val graph = rig.graphCalls
    Refused.foreach { b =>
      val r = post(b.body)
      assert(r.status == 400, s"${b.label}: ${r.status} ${r.body}")
      val expected =
        if NotJson.contains(b.label) then Set("INVALID_JSON")
        else if WellFormedJson.contains(b.label) then Set("VALIDATION_FAILED")
        else Set("INVALID_JSON", "VALIDATION_FAILED")
      assert(expected.contains(r.errorCode), s"${b.label}: ${r.errorCode} ${r.body}")
      assert(
        r.json("error").obj.keySet.subsetOf(Set(
          "code",
          "message",
          "traceId",
          "requestId",
          "queryId"
        )),
        s"${b.label}: ${r.body}"
      )
      assert(!r.body.contains("Compare the commun"), s"${b.label}: the body was echoed")
      assert(!r.body.contains("Exception") && !r.body.contains("at scholarchain"), r.body)
    }
    assert((rig.plannerLlm.calls.get, rig.synthLlm.calls.get) == models, "a model was called")
    assert(writes() == w, "a session was written for a refused body")
    assert(rig.graphCalls == graph)
  }

  test("19. hostile but well-formed JSON questions are never a 5xx") {
    val questions = Vector(
      s"Compare ${cp(0x0000)} the communities of Alice Arden and Bruno Brandt",
      s"${cp(0xd800)} lone high surrogate",
      s"${cp(0xdc00)} lone low surrogate",
      s"${cp(0x202e)} right-to-left override",
      "x" * 3999,
      "\"\\\\\\\"" * 500
    )
    questions.foreach { text =>
      val r = post(ujson.write(ujson.Obj("question" -> text)))
      assert(r.status < 500, s"${text.take(20).map(_.toInt)}: ${r.status} ${r.body}")
      if r.status == 200 then
        // an answer must not carry the hostile text back as its own words
        assert(!r.body.contains(cp(0x202e)) && !r.body.contains(cp(0x0000)), r.body)
    }
    assert(Api.get(rig.base, "/healthz").status == 200)
  }

  test("19. a body on a GET and a query on a POST are refused or ignored, never executed") {
    val g = Api.send(
      rig.base,
      "GET",
      s"/v1/graph/nodes/${Phase9Graph.id("alice")}",
      Map("Authorization" -> s"Bearer ${SvcKeys.Alice}"),
      Some(s"""{"question":$q}""".getBytes(UTF_8))
    )
    assert(g.status < 500, g.body)
    val calls = rig.plannerLlm.calls.get
    val p = Api.send(
      rig.base,
      "POST",
      "/v1/query?question=" + java.net.URLEncoder.encode(SvcQuestions.Ok, UTF_8),
      Map(
        "Authorization" -> s"Bearer ${SvcKeys.Alice}",
        "Content-Type" -> "application/json",
        "Idempotency-Key" -> Api.fresh("mf-qs")
      ),
      Some("{}".getBytes(UTF_8))
    )
    assert(p.status == 400, s"${p.status} ${p.body}")
    assert(rig.plannerLlm.calls.get == calls, "the question in the query string was executed")
  }

  // ------------------------------------------------------------------ the verifier below HTTP

  private final class CountingStore(held: Vector[StoredApiKey], var fail: Boolean = false)
      extends ApiKeyStore:
    val reads = new java.util.concurrent.atomic.AtomicInteger(0)
    def keys(): Either[String, Vector[StoredApiKey]] =
      reads.incrementAndGet()
      if fail then Left("down") else Right(held)

  private def stored(id: String, secret: String, perms: Set[Permission]): StoredApiKey =
    StoredApiKey.of(id, ApiKeys.sha256Hex(secret), perms).fold(m => fail(m), identity)

  private val Secret32 = "k" * 32
  private val Secret128 = "m" * 128

  test("19. the verifier accepts secrets of 32 and 128 characters and refuses 31 and 129") {
    val store = new CountingStore(
      Vector(
        stored("k32", Secret32, Set(Permission.Read)),
        stored("k128", Secret128, Set(Permission.Read))
      )
    )
    val v = new HashedApiKeyVerifier(store)
    assert(v.verify(s"k32~$Secret32").isRight)
    assert(v.verify(s"k128~$Secret128").isRight)
    assert(v.verify(s"k32~${"k" * 31}") == Left(AuthFailure.Malformed))
    assert(v.verify(s"k128~${"m" * 129}") == Left(AuthFailure.Malformed))
  }

  test(
    "19. a token that cannot be valid never reaches the store; a valid-looking one that fails there is Unavailable"
  ) {
    val store = new CountingStore(Vector(stored("k32", Secret32, Set(Permission.Read))))
    val v = new HashedApiKeyVerifier(store)
    val malformed = Vector(
      null,
      "",
      "~",
      "k32",
      "k32~",
      s"~$Secret32",
      s"k32~$Secret32~x",
      s"k32~${Secret32.dropRight(1)} ",
      s"-bad~$Secret32",
      s"${"a" * 65}~$Secret32",
      s"k32~${"k" * 31}${cp(0xe9)}"
    )
    malformed.foreach(t => assert(v.verify(t) == Left(AuthFailure.Malformed), s"token $t"))
    assert(store.reads.get == 0, "the store was read for a token that cannot be valid")
    store.fail = true
    assert(v.verify(s"k32~$Secret32") == Left(AuthFailure.Unavailable))
    assert(v.verify(s"other~$Secret32") == Left(AuthFailure.Unavailable))
    assert(store.reads.get == 2)
    store.fail = false
    assert(
      v.verify(s"k32~$Secret32").isRight,
      "the store is read again; nothing is cached as failed"
    )
  }

  test(
    "19. the right secret under another key ID, and key IDs differing only in case, are refused"
  ) {
    val store = new CountingStore(
      Vector(
        stored("alice", "a" * 40, Set(Permission.Query, Permission.Read)),
        stored("Alice", "b" * 40, Set(Permission.Metrics))
      )
    )
    val v = new HashedApiKeyVerifier(store)
    assert(v.verify(s"alice~${"b" * 40}") == Left(AuthFailure.WrongSecret))
    assert(v.verify(s"Alice~${"a" * 40}") == Left(AuthFailure.WrongSecret))
    val a = v.verify(s"alice~${"a" * 40}").toOption.get
    val b = v.verify(s"Alice~${"b" * 40}").toOption.get
    assert(a.principal != b.principal)
    assert(a.permissions == Set(Permission.Query, Permission.Read))
    assert(b.permissions == Set(Permission.Metrics))
  }

  test(
    "19. a duplicated key ID in the store is never a union of permissions: only the first entry can authenticate"
  ) {
    val store = new CountingStore(
      Vector(
        stored("dup", "a" * 40, Set(Permission.Read)),
        stored("dup", "b" * 40, Set(Permission.Query, Permission.Audit))
      )
    )
    val v = new HashedApiKeyVerifier(store)
    assert(v.verify(s"dup~${"a" * 40}").toOption.get.permissions == Set(Permission.Read))
    assert(v.verify(s"dup~${"b" * 40}") == Left(AuthFailure.WrongSecret))
  }

  test("19. a stored key needs a lowercase 64-hex hash, a permission and an acceptable ID") {
    val hex = ApiKeys.sha256Hex("z" * 40)
    assert(StoredApiKey.of("ok", hex, Set(Permission.Read)).isRight)
    assert(StoredApiKey.of("ok", hex.toUpperCase, Set(Permission.Read)).isLeft)
    assert(StoredApiKey.of("ok", hex.dropRight(1), Set(Permission.Read)).isLeft)
    assert(StoredApiKey.of("ok", "z" * 64, Set(Permission.Read)).isLeft)
    assert(StoredApiKey.of("ok", hex, Set.empty).isLeft)
    assert(StoredApiKey.of("has~tilde", hex, Set(Permission.Read)).isLeft)
    assert(StoredApiKey.of("", hex, Set(Permission.Read)).isLeft)
    assert(StoredApiKey.of(null, hex, Set(Permission.Read)).isLeft)
  }

  test(
    "19. the secret comparison is the constant-time one: the verifier source compares digests only through MessageDigest.isEqual"
  ) {
    val src = java.nio.file.Files.readString(
      MrFixture.repoRoot.resolve(
        "modules/services/src/main/scala/scholarchain/services/auth/ApiKeyAuth.scala"
      )
    )
    assert(src.contains("MessageDigest.isEqual(presented, key.secretSha256)"))
    val code = src.linesIterator.filterNot(l => l.trim.startsWith("*") || l.trim.startsWith("//"))
      .mkString("\n")
    Vector(
      "secretSha256 ==",
      "== key.secretSha256",
      "secretSha256.sameElements",
      "secretSha256.equals",
      "java.util.Arrays.equals"
    )
      .foreach(w => assert(!code.contains(w), s"a non-constant-time comparison: $w"))
  }
