package scholarchain.storage.contract

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{Callable, Executors}

import scholarchain.core.ids.ContentHash
import scholarchain.storage.StorageError
import scholarchain.storage.contract.Capability.*
import scholarchain.storage.s3.*

/** What [[ObjectStoreContract]] needs from a store under test. */
trait ObjectHarness:
  /** The store under test. */
  def store: ObjectStore

  /** A bucket that exists and may be written. */
  def bucket: String

  /** A key prefix unique to this harness instance; empty on the fake. A live harness returns a
    * fresh run identifier and ends it with a slash. Every key the suite writes starts with it.
    */
  def prefix: String = ""

  /** The class of the implementation, for the "no delete" reflection check. */
  def implementationClass: Class[?]

  /** Applied writes ([[Capability.Counters]]). */
  def writeCount: Int = throw new UnsupportedOperationException("writeCount")

  /** Makes the next `n` calls fail with `StorageError.Transient` ([[Capability.FaultInjection]]).
    */
  def injectTransientFaults(n: Int): Unit =
    throw new UnsupportedOperationException("injectTransientFaults")

  /** Releases held resources. Never deletes stored data. */
  def cleanup(): Unit = ()

/** The in-memory fake as a harness. */
final class InMemoryObjectHarness(limits: ObjectStoreLimits) extends ObjectHarness:
  val bucket: String = "sc-test-artifacts"
  private val fake = new InMemoryObjectStore(Set(bucket, "sc-other"), limits)
  def store: ObjectStore = fake
  def implementationClass: Class[?] = classOf[InMemoryObjectStore]
  override def writeCount: Int = fake.writeCount
  override def injectTransientFaults(n: Int): Unit = fake.injectTransientFaults(n)

/** Contract of the object-storage port as a reusable suite. The in-memory fake runs it in
  * `ObjectStoreContractSpec`; the real S3 adapter (step A3) must pass the same cases through a
  * `RequiresAws`-tagged live spec. Fictional names only.
  *
  * Isolation: every case builds its own harness and prefixes every key with the harness prefix plus
  * a per-case counter. No case deletes anything (the port has no delete).
  *
  * Capability-gated cases (a live harness lacking one gets the case IGNORED, by name):
  *   - [[TinyLimits]]: the 8-byte `maxObjectBytes` case; a real bucket cannot be configured so.
  *   - [[FaultInjection]]: the transient-fault case.
  *   - [[Counters]]: the secondary write counters inside several cases (reported through `info`
  *     when unchecked).
  *   - [[PureRules]]: message escaping, `show`, and the reflection check on the port's shape.
  *
  * Costly or unsafe against real AWS: the 16-way concurrent put (16 small conditional writes) and
  * the 25-object listing are small; no case writes more than a few KB. The listing cases create
  * keys under a unique prefix only.
  */
abstract class ObjectStoreContract extends ContractSuite:

  /** A fresh harness; `limits` is the default except in the [[TinyLimits]] case. */
  protected def newHarness(limits: ObjectStoreLimits): ObjectHarness

  // Non-ASCII test text is built from code points (editor tools rewrite \u escapes).
  private val eAcute: String = new String(Character.toChars(0xe9))
  private val rlo: String = new String(Character.toChars(0x202e))

  private val namespaces = new AtomicInteger(0)

  private final class Ctx(limits: ObjectStoreLimits):
    val h: ObjectHarness = newHarness(limits)
    val s: ObjectStore = h.store
    val bucket: String = h.bucket
    val ns: String = h.prefix + s"c${namespaces.incrementAndGet()}/"

    def key(k: String): String = ns + k
    def ref(k: String): ObjectRef = ObjectRef(bucket, key(k))

    /** A key of exactly `n` UTF-8 bytes, namespace included. */
    def fill(n: Int): String = ns + "a" * (n - ns.length)

    def put(k: String, text: String, meta: Map[String, String] = Map.empty) =
      s.putIfAbsent(ref(k), text.getBytes(UTF_8), "text/plain", meta)

    def putRaw(k: String, text: String) =
      s.putIfAbsent(ObjectRef(bucket, k), text.getBytes(UTF_8), "text/plain", Map.empty)

    def writes(expected: Int, why: String): Unit =
      whenCapable(Counters, s"write count == $expected ($why)") {
        assert(h.writeCount == expected, why)
      }

  private def ctx(limits: ObjectStoreLimits = ObjectStoreLimits.Default): Ctx = new Ctx(limits)

  contractTest("put then head and get round-trip the body, hash, type, size and metadata") {
    val c = ctx()
    val out = ok(c.put("a/b.txt", "hello", Map("sc-run-id" -> "r1")))
    assert(out.isInstanceOf[PutOutcome.Created])
    val head = ok(c.s.head(c.ref("a/b.txt"))).get
    assert(head.sizeBytes == 5L)
    assert(head.contentType == "text/plain")
    assert(head.userMetadata == Map("sc-run-id" -> "r1"))
    val got = ok(c.s.get(c.ref("a/b.txt"), 100)).get
    assert(got.text == "hello")
    assert(got.head == head)
  }

  contractTest("the content hash is the core ContentHash of the body") {
    val c = ctx()
    ok(c.put("h.txt", s"caf$eAcute text"))
    val head = ok(c.s.head(c.ref("h.txt"))).get
    assert(head.contentHash == ContentHash.of(s"caf$eAcute text"))
    assert(ContentHash.isValid(head.contentHash))
    assert(ObjectHash.ofText("x") == ContentHash.of("x"))
  }

  contractTest("a missing key is None for head and get, not an error") {
    val c = ctx()
    assert(ok(c.s.head(c.ref("nope"))).isEmpty)
    assert(ok(c.s.get(c.ref("nope"), 10)).isEmpty)
  }

  contractTest("conditional put: same content again is an Unchanged no-op that writes nothing") {
    val c = ctx()
    ok(c.put("k", "same"))
    c.writes(1, "first put")
    val again = ok(c.put("k", "same"))
    assert(again.isInstanceOf[PutOutcome.Unchanged])
    c.writes(1, "unchanged put writes nothing")
  }

  contractTest(
    "conditional put: different content at an existing key is refused and the old body stays"
  ) {
    val c = ctx()
    ok(c.put("k", "first"))
    err(c.put("k", "second")) match
      case e: StorageError.ConflictingContent =>
        assert(e.existingHash == ContentHash.of("first"))
        assert(e.attemptedHash == ContentHash.of("second"))
        assert(e.uri == s"s3://${c.bucket}/${c.key("k")}")
      case other => fail(s"wrong error: $other")
    assert(ok(c.s.get(c.ref("k"), 100)).get.text == "first")
    c.writes(1, "the refused put wrote nothing")
  }

  contractTest("concurrent conditional puts of one key have exactly one winner") {
    val c = ctx()
    val pool = Executors.newFixedThreadPool(8)
    try
      val tasks = (1 to 16).map { i =>
        new Callable[Either[StorageError, PutOutcome]]:
          def call() = c.put("race", s"body-$i")
      }
      val results = tasks.map(t => pool.submit(t)).map(_.get())
      assert(results.count(_.exists(_.isInstanceOf[PutOutcome.Created])) == 1)
      assert(results.count(_.left.exists(_.isInstanceOf[StorageError.ConflictingContent])) == 15)
      c.writes(1, "one winner")
    finally pool.shutdown()
  }

  contractTest(
    "the stored body is a copy: mutating the caller's or the returned array changes nothing"
  ) {
    val c = ctx()
    val body = "abc".getBytes(UTF_8)
    ok(c.s.putIfAbsent(c.ref("c"), body, "text/plain", Map.empty))
    body(0) = 'z'.toByte
    val got = ok(c.s.get(c.ref("c"), 10)).get
    assert(got.text == "abc")
    got.bytes(0) = 'y'.toByte
    assert(ok(c.s.get(c.ref("c"), 10)).get.text == "abc")
  }

  contractTest(
    "an object over maxBytes or over the port limit is TooLarge, never truncated",
    TinyLimits
  ) {
    val c = ctx(ObjectStoreLimits.Default.copy(maxObjectBytes = 8))
    ok(c.put("small", "12345678"))
    assert(err(c.put("big", "123456789")).isInstanceOf[StorageError.TooLarge])
    assert(err(c.s.get(c.ref("small"), 4)).isInstanceOf[StorageError.TooLarge])
    assert(ok(c.s.get(c.ref("small"), 8)).isDefined)
    assert(ok(c.s.head(c.ref("big"))).isEmpty)
  }

  contractTest(
    "key rules: empty, over 1024 bytes, control character, leading slash, empty or dot segment"
  ) {
    val c = ctx()
    val longKey = "a" * 1025
    val multi = eAcute * 513 // 1026 UTF-8 bytes in 513 characters
    List("", "/lead", "a//b", "a/./b", "a/../b", "ctl\u0001x", longKey, multi).foreach { k =>
      val e = c.putRaw(k, "x")
      assert(e.isLeft, s"key '${ObjectStoreRules.show(k)}' must be refused")
    }
    assert(c.putRaw(c.fill(1024), "x").isRight)
    c.writes(1, "only the 1024-byte key was written")
  }

  contractTest("bucket rules: a malformed or unknown bucket is refused") {
    val c = ctx()
    val s = c.s
    assert(s.putIfAbsent(ObjectRef("UPPER", "k"), Array(1), "text/plain", Map.empty).isLeft)
    assert(s.putIfAbsent(ObjectRef("sc-unknown", "k"), Array(1), "text/plain", Map.empty).isLeft)
    assert(s.head(ObjectRef("sc-unknown", "k")).isLeft)
    assert(s.list("sc-unknown", "", None, 10).isLeft)
  }

  contractTest(
    "metadata rules: reserved key, bad key, non-ASCII value and the 2 KB bound are refused"
  ) {
    val c = ctx()
    assert(c.put("m1", "x", Map(ObjectStore.ContentHashKey -> "sha256:x")).isLeft)
    assert(c.put("m2", "x", Map("Bad_Key" -> "v")).isLeft)
    assert(c.put("m3", "x", Map("k" -> s"caf$eAcute")).isLeft)
    assert(c.put("m4", "x", Map("k" -> "line\nbreak")).isLeft)
    assert(err(c.put("m5", "x", Map("k" -> ("v" * 2048)))).isInstanceOf[StorageError.TooLarge])
    assert(c.put("m6", "x", Map("k" -> ("v" * 2047))).isRight)
    c.writes(1, "only m6 was written")
  }

  contractTest("content type must be a media type") {
    val c = ctx()
    assert(c.s.putIfAbsent(c.ref("t"), Array(1), "not a type", Map.empty).isLeft)
    assert(c.s.putIfAbsent(c.ref("t"), Array(1), null, Map.empty).isLeft)
  }

  contractTest(
    "listing is bounded, ordered by UTF-8 bytes, and pages cover everything exactly once"
  ) {
    val c = ctx()
    val keys = (1 to 25).map(i => f"p/k$i%03d") ++ Seq("q/other", "p2/x")
    keys.foreach(k => ok(c.put(k, k)))
    val seen = Vector.newBuilder[String]
    var token: Option[String] = None
    var pages = 0
    var more = true
    while more do
      val page = ok(c.s.list(c.bucket, c.key("p/"), token, 10))
      assert(page.entries.size <= 10)
      seen ++= page.entries.map(_.ref.key)
      pages += 1
      token = page.nextToken
      more = token.isDefined
    assert(pages == 3)
    val all = seen.result()
    assert(all == (1 to 25).map(i => c.key(f"p/k$i%03d")).toVector)
    assert(all == all.sorted)
  }

  contractTest("listing page size must be in [1, maxListPageSize]; sizes at the bounds work") {
    val c = ctx()
    ok(c.put("x/1", "1"))
    List(0, -1, 1001).foreach(n =>
      assert(c.s.list(c.bucket, c.key("x/"), None, n).isLeft, s"page size $n")
    )
    assert(c.s.list(c.bucket, c.key("x/"), None, 1).isRight)
    assert(c.s.list(c.bucket, c.key("x/"), None, 1000).isRight)
  }

  contractTest("an exactly full last page has no continuation token") {
    val c = ctx()
    (1 to 4).foreach(i => ok(c.put(s"f/$i", "x")))
    val page = ok(c.s.list(c.bucket, c.key("f/"), None, 4))
    assert(page.entries.size == 4 && page.nextToken.isEmpty)
    val first = ok(c.s.list(c.bucket, c.key("f/"), None, 3))
    assert(first.nextToken.isDefined)
    assert(
      ok(c.s.list(c.bucket, c.key("f/"), first.nextToken, 3)).entries.map(_.ref.key) ==
        Vector(c.key("f/4"))
    )
  }

  contractTest("listAll follows pages up to maxObjects and reports TooLarge beyond it") {
    val c = ctx()
    (1 to 12).foreach(i => ok(c.put(f"l/$i%02d", "x")))
    assert(ok(ObjectStoreOps.listAll(c.s, c.bucket, c.key("l/"), 12)).size == 12)
    assert(ok(ObjectStoreOps.listAll(c.s, c.bucket, c.key("l/"), 100)).size == 12)
    assert(
      err(ObjectStoreOps.listAll(c.s, c.bucket, c.key("l/"), 11))
        .isInstanceOf[StorageError.TooLarge]
    )
  }

  contractTest(
    "a transient fault is reported as Transient and is the only retryable error",
    FaultInjection
  ) {
    val c = ctx()
    c.h.injectTransientFaults(1)
    val e = err(c.put("t", "x"))
    assert(e.isInstanceOf[StorageError.Transient] && e.transient)
    assert(c.put("t", "x").isRight)
    val conflict = err {
      ok(c.put("c", "1"))
      c.put("c", "2")
    }
    assert(!conflict.transient)
  }

  contractTest(
    "the port has exactly one write and no delete, overwrite or truncate operation",
    PureRules
  ) {
    val c = ctx()
    // ContentHashKey is the companion constant (a static forwarder), not an operation.
    val names = classOf[ObjectStore].getMethods.map(_.getName).toSet - "ContentHashKey"
    assert(names == Set("limits", "putIfAbsent", "head", "get", "list"))
    val forbidden = Set("delete", "remove", "purge", "truncate", "overwrite", "copy", "put")
    assert(
      names.forall(n => !forbidden.exists(f => n.toLowerCase.startsWith(f) && n != "putIfAbsent"))
    )
    val impl = c.h.implementationClass.getMethods.map(_.getName).toSet
    assert(!impl.exists(n => n.toLowerCase.contains("delete") || n.toLowerCase.contains("remove")))
  }

  contractTest(
    "a deletion plan lists before, deletions and expected-after, needs approval, deletes nothing"
  ) {
    val c = ctx()
    ok(c.put("d/keep.txt", "k"))
    ok(c.put("d/drop1.txt", "dd"))
    ok(c.put("d/drop2.txt", "ddd"))
    ok(c.put("other/x", "o"))
    val plan = ok(
      ObjectStoreOps.planDeletion(c.s, c.bucket, c.key("d/"), 10, _.ref.key.contains("drop"))
    )
    assert(plan.requiresHumanApproval)
    assert(
      plan.before.map(_.ref.key) == Vector("d/drop1.txt", "d/drop2.txt", "d/keep.txt").map(c.key)
    )
    assert(plan.deletions.map(_.ref.key) == Vector("d/drop1.txt", "d/drop2.txt").map(c.key))
    assert(plan.expectedAfter.map(_.ref.key) == Vector(c.key("d/keep.txt")))
    assert(plan.deletionBytes == 5L)
    assert(
      ok(ObjectStoreOps.listAll(c.s, c.bucket, c.ns, 100)).size == 4,
      "planning must not delete anything"
    )
    val json = plan.toJson
    assert(json("planVersion").str == "s3-deletion-plan-v1")
    assert(json("requiresHumanApproval").bool)
    assert(json("before").arr.size == 3 && json("expectedAfter").arr.size == 1)
  }

  contractTest(
    "a deletion plan needs a non-empty prefix ending in a slash and a bounded inventory"
  ) {
    val c = ctx()
    ok(c.put("d/1", "1"))
    ok(c.put("d/2", "2"))
    assert(ObjectStoreOps.planDeletion(c.s, c.bucket, "", 10, _ => true).isLeft)
    assert(ObjectStoreOps.planDeletion(c.s, c.bucket, c.key("d"), 10, _ => true).isLeft)
    assert(
      err(ObjectStoreOps.planDeletion(c.s, c.bucket, c.key("d/"), 1, _ => true))
        .isInstanceOf[StorageError.TooLarge]
    )
  }

  contractTest("error messages escape control and non-ASCII characters") {
    val c = ctx()
    val e = err(c.put("bad\u0007key", "x"))
    assert(!e.message.exists(ch => ch < ' '))
    val shown = ObjectStoreRules.show(s"a${rlo}b")
    assert(shown == "\"a\\u202Eb\"", "quoted, uppercase hex, like ConfigText.escape")
  }

  contractTest(
    "show matches ConfigText.escape: quotes the value and escapes backslash and quote",
    PureRules
  ) {
    val raw = "a\\b\"c"
    assert(ObjectStoreRules.show(raw) == scholarchain.core.config.ConfigText.escape(raw))
    assert(ObjectStoreRules.show(raw) == "\"a\\\\b\\\"c\"")
    assert(ObjectStoreRules.show(null) == "null")
    val long = ObjectStoreRules.show("x" * 500)
    assert(long == "\"" + "x" * 200 + "\"...")
  }
