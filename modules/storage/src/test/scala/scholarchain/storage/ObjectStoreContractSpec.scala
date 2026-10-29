package scholarchain.storage

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{Callable, Executors}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.ContentHash
import scholarchain.storage.s3.*

/** Contract of the object-storage port, exercised against the in-memory fake. A real adapter must
  * pass the same cases (S5 reuses them). Fictional names only.
  */
class ObjectStoreContractSpec extends AnyFunSuite:

  // Non-ASCII test text is built from code points (editor tools rewrite \u escapes).
  private val eAcute: String = new String(Character.toChars(0xe9))
  private val rlo: String = new String(Character.toChars(0x202e))

  private val bucket = "sc-test-artifacts"

  private def fresh(limits: ObjectStoreLimits = ObjectStoreLimits.Default) =
    new InMemoryObjectStore(Set(bucket, "sc-other"), limits)

  private def ref(key: String): ObjectRef = ObjectRef(bucket, key)

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private def put(
      s: ObjectStore,
      key: String,
      text: String,
      meta: Map[String, String] = Map.empty
  ) =
    s.putIfAbsent(ref(key), text.getBytes(UTF_8), "text/plain", meta)

  test("put then head and get round-trip the body, hash, type, size and metadata") {
    val s = fresh()
    val out = ok(put(s, "a/b.txt", "hello", Map("sc-run-id" -> "r1")))
    assert(out.isInstanceOf[PutOutcome.Created])
    val head = ok(s.head(ref("a/b.txt"))).get
    assert(head.sizeBytes == 5L)
    assert(head.contentType == "text/plain")
    assert(head.userMetadata == Map("sc-run-id" -> "r1"))
    val got = ok(s.get(ref("a/b.txt"), 100)).get
    assert(got.text == "hello")
    assert(got.head == head)
  }

  test("the content hash is the core ContentHash of the body") {
    val s = fresh()
    ok(put(s, "h.txt", s"caf$eAcute text"))
    val head = ok(s.head(ref("h.txt"))).get
    assert(head.contentHash == ContentHash.of(s"caf$eAcute text"))
    assert(ContentHash.isValid(head.contentHash))
    assert(ObjectHash.ofText("x") == ContentHash.of("x"))
  }

  test("a missing key is None for head and get, not an error") {
    val s = fresh()
    assert(ok(s.head(ref("nope"))).isEmpty)
    assert(ok(s.get(ref("nope"), 10)).isEmpty)
  }

  test("conditional put: same content again is an Unchanged no-op that writes nothing") {
    val s = fresh()
    ok(put(s, "k", "same"))
    assert(s.writeCount == 1)
    val again = ok(put(s, "k", "same"))
    assert(again.isInstanceOf[PutOutcome.Unchanged])
    assert(s.writeCount == 1)
  }

  test("conditional put: different content at an existing key is refused and the old body stays") {
    val s = fresh()
    ok(put(s, "k", "first"))
    err(put(s, "k", "second")) match
      case c: StorageError.ConflictingContent =>
        assert(c.existingHash == ContentHash.of("first"))
        assert(c.attemptedHash == ContentHash.of("second"))
        assert(c.uri == s"s3://$bucket/k")
      case other => fail(s"wrong error: $other")
    assert(ok(s.get(ref("k"), 100)).get.text == "first")
    assert(s.writeCount == 1)
  }

  test("concurrent conditional puts of one key have exactly one winner") {
    val s = fresh()
    val pool = Executors.newFixedThreadPool(8)
    try
      val tasks = (1 to 16).map { i =>
        new Callable[Either[StorageError, PutOutcome]]:
          def call() = put(s, "race", s"body-$i")
      }
      val results = tasks.map(t => pool.submit(t)).map(_.get())
      assert(results.count(_.exists(_.isInstanceOf[PutOutcome.Created])) == 1)
      assert(results.count(_.left.exists(_.isInstanceOf[StorageError.ConflictingContent])) == 15)
      assert(s.writeCount == 1)
    finally pool.shutdown()
  }

  test("the stored body is a copy: mutating the caller's or the returned array changes nothing") {
    val s = fresh()
    val body = "abc".getBytes(UTF_8)
    ok(s.putIfAbsent(ref("c"), body, "text/plain", Map.empty))
    body(0) = 'z'.toByte
    val got = ok(s.get(ref("c"), 10)).get
    assert(got.text == "abc")
    got.bytes(0) = 'y'.toByte
    assert(ok(s.get(ref("c"), 10)).get.text == "abc")
  }

  test("an object over maxBytes or over the port limit is TooLarge, never truncated") {
    val s = fresh(ObjectStoreLimits.Default.copy(maxObjectBytes = 8))
    ok(put(s, "small", "12345678"))
    assert(err(put(s, "big", "123456789")).isInstanceOf[StorageError.TooLarge])
    assert(err(s.get(ref("small"), 4)).isInstanceOf[StorageError.TooLarge])
    assert(ok(s.get(ref("small"), 8)).isDefined)
    assert(ok(s.head(ref("big"))).isEmpty)
  }

  test(
    "key rules: empty, over 1024 bytes, control character, leading slash, empty or dot segment"
  ) {
    val s = fresh()
    val longKey = "a" * 1025
    val multi = eAcute * 513 // 1026 UTF-8 bytes in 513 characters
    List("", "/lead", "a//b", "a/./b", "a/../b", "ctl\u0001x", longKey, multi).foreach { k =>
      val e = put(s, k, "x")
      assert(e.isLeft, s"key '${ObjectStoreRules.show(k)}' must be refused")
    }
    assert(put(s, "a" * 1024, "x").isRight)
    assert(s.writeCount == 1)
  }

  test("bucket rules: a malformed or unknown bucket is refused") {
    val s = fresh()
    assert(s.putIfAbsent(ObjectRef("UPPER", "k"), Array(1), "text/plain", Map.empty).isLeft)
    assert(s.putIfAbsent(ObjectRef("sc-unknown", "k"), Array(1), "text/plain", Map.empty).isLeft)
    assert(s.head(ObjectRef("sc-unknown", "k")).isLeft)
    assert(s.list("sc-unknown", "", None, 10).isLeft)
  }

  test("metadata rules: reserved key, bad key, non-ASCII value and the 2 KB bound are refused") {
    val s = fresh()
    assert(put(s, "m1", "x", Map(ObjectStore.ContentHashKey -> "sha256:x")).isLeft)
    assert(put(s, "m2", "x", Map("Bad_Key" -> "v")).isLeft)
    assert(put(s, "m3", "x", Map("k" -> s"caf$eAcute")).isLeft)
    assert(put(s, "m4", "x", Map("k" -> "line\nbreak")).isLeft)
    assert(err(put(s, "m5", "x", Map("k" -> ("v" * 2048)))).isInstanceOf[StorageError.TooLarge])
    assert(put(s, "m6", "x", Map("k" -> ("v" * 2047))).isRight)
    assert(s.writeCount == 1)
  }

  test("content type must be a media type") {
    val s = fresh()
    assert(s.putIfAbsent(ref("t"), Array(1), "not a type", Map.empty).isLeft)
    assert(s.putIfAbsent(ref("t"), Array(1), null, Map.empty).isLeft)
  }

  test("listing is bounded, ordered by UTF-8 bytes, and pages cover everything exactly once") {
    val s = fresh()
    val keys = (1 to 25).map(i => f"p/k$i%03d") ++ Seq("q/other", "p2/x")
    keys.foreach(k => ok(put(s, k, k)))
    val seen = Vector.newBuilder[String]
    var token: Option[String] = None
    var pages = 0
    var more = true
    while more do
      val page = ok(s.list(bucket, "p/", token, 10))
      assert(page.entries.size <= 10)
      seen ++= page.entries.map(_.ref.key)
      pages += 1
      token = page.nextToken
      more = token.isDefined
    assert(pages == 3)
    val all = seen.result()
    assert(all == (1 to 25).map(i => f"p/k$i%03d").toVector)
    assert(all == all.sorted)
  }

  test("listing page size must be in [1, maxListPageSize]; sizes at the bounds work") {
    val s = fresh()
    ok(put(s, "x/1", "1"))
    List(0, -1, 1001).foreach(n => assert(s.list(bucket, "x/", None, n).isLeft, s"page size $n"))
    assert(s.list(bucket, "x/", None, 1).isRight)
    assert(s.list(bucket, "x/", None, 1000).isRight)
  }

  test("an exactly full last page has no continuation token") {
    val s = fresh()
    (1 to 4).foreach(i => ok(put(s, s"f/$i", "x")))
    val page = ok(s.list(bucket, "f/", None, 4))
    assert(page.entries.size == 4 && page.nextToken.isEmpty)
    val first = ok(s.list(bucket, "f/", None, 3))
    assert(first.nextToken.isDefined)
    assert(ok(s.list(bucket, "f/", first.nextToken, 3)).entries.map(_.ref.key) == Vector("f/4"))
  }

  test("listAll follows pages up to maxObjects and reports TooLarge beyond it") {
    val s = fresh()
    (1 to 12).foreach(i => ok(put(s, f"l/$i%02d", "x")))
    assert(ok(ObjectStoreOps.listAll(s, bucket, "l/", 12)).size == 12)
    assert(ok(ObjectStoreOps.listAll(s, bucket, "l/", 100)).size == 12)
    assert(err(ObjectStoreOps.listAll(s, bucket, "l/", 11)).isInstanceOf[StorageError.TooLarge])
  }

  test("a transient fault is reported as Transient and is the only retryable error") {
    val s = fresh()
    s.injectTransientFaults(1)
    val e = err(put(s, "t", "x"))
    assert(e.isInstanceOf[StorageError.Transient] && e.transient)
    assert(put(s, "t", "x").isRight)
    val conflict = err({ ok(put(s, "c", "1")); put(s, "c", "2") })
    assert(!conflict.transient)
  }

  test("the port has exactly one write and no delete, overwrite or truncate operation") {
    // ContentHashKey is the companion constant (a static forwarder), not an operation.
    val names = classOf[ObjectStore].getMethods.map(_.getName).toSet - "ContentHashKey"
    assert(names == Set("limits", "putIfAbsent", "head", "get", "list"))
    val forbidden = Set("delete", "remove", "purge", "truncate", "overwrite", "copy", "put")
    assert(names.forall(n =>
      !forbidden.exists(f => n.toLowerCase.startsWith(f) && n != "putIfAbsent")
    ))
    val fake = classOf[InMemoryObjectStore].getMethods.map(_.getName).toSet
    assert(!fake.exists(n => n.toLowerCase.contains("delete") || n.toLowerCase.contains("remove")))
  }

  test(
    "a deletion plan lists before, deletions and expected-after, needs approval, deletes nothing"
  ) {
    val s = fresh()
    ok(put(s, "d/keep.txt", "k"))
    ok(put(s, "d/drop1.txt", "dd"))
    ok(put(s, "d/drop2.txt", "ddd"))
    ok(put(s, "other/x", "o"))
    val plan = ok(
      ObjectStoreOps.planDeletion(s, bucket, "d/", 10, _.ref.key.contains("drop"))
    )
    assert(plan.requiresHumanApproval)
    assert(plan.before.map(_.ref.key) == Vector("d/drop1.txt", "d/drop2.txt", "d/keep.txt"))
    assert(plan.deletions.map(_.ref.key) == Vector("d/drop1.txt", "d/drop2.txt"))
    assert(plan.expectedAfter.map(_.ref.key) == Vector("d/keep.txt"))
    assert(plan.deletionBytes == 5L)
    assert(s.keys(bucket).size == 4, "planning must not delete anything")
    val json = plan.toJson
    assert(json("planVersion").str == "s3-deletion-plan-v1")
    assert(json("requiresHumanApproval").bool)
    assert(json("before").arr.size == 3 && json("expectedAfter").arr.size == 1)
  }

  test("a deletion plan needs a non-empty prefix ending in a slash and a bounded inventory") {
    val s = fresh()
    ok(put(s, "d/1", "1"))
    ok(put(s, "d/2", "2"))
    assert(ObjectStoreOps.planDeletion(s, bucket, "", 10, _ => true).isLeft)
    assert(ObjectStoreOps.planDeletion(s, bucket, "d", 10, _ => true).isLeft)
    assert(
      err(ObjectStoreOps.planDeletion(s, bucket, "d/", 1, _ => true))
        .isInstanceOf[StorageError.TooLarge]
    )
  }

  test("error messages escape control and non-ASCII characters") {
    val s = fresh()
    val e = err(put(s, "bad\u0007key", "x"))
    assert(!e.message.exists(c => c < ' '))
    val shown = ObjectStoreRules.show(s"a${rlo}b")
    assert(shown == "\"a\\u202Eb\"", "quoted, uppercase hex, like ConfigText.escape")
  }

  test("show matches ConfigText.escape: quotes the value and escapes backslash and quote") {
    val raw = "a\\b\"c"
    assert(ObjectStoreRules.show(raw) == scholarchain.core.config.ConfigText.escape(raw))
    assert(ObjectStoreRules.show(raw) == "\"a\\\\b\\\"c\"")
    assert(ObjectStoreRules.show(null) == "null")
    val long = ObjectStoreRules.show("x" * 500)
    assert(long == "\"" + "x" * 200 + "\"...")
  }
