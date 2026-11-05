package scholarchain.storage.contract

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{Callable, CountDownLatch, Executors}

import scholarchain.storage.StorageError
import scholarchain.storage.contract.Capability.*
import scholarchain.storage.dynamodb.*
import scholarchain.storage.dynamodb.AttrValue.*

/** The DynamoDB port contract as a reusable suite. A store factory ([[newHarness]]) supplies a
  * fresh, isolated store per case; the in-memory fake instantiates it in `DynamoStoreContractSpec`,
  * and the real SDK adapter (step A2) must pass the same cases through a `RequiresAws`-tagged live
  * spec that overrides [[contractTags]] and [[capabilities]].
  *
  * Conditional writes are tested for both outcomes: the condition holds (the write is applied) and
  * it fails (nothing changes, and the original item comes back in `ConditionFailed`, which is the
  * `ReturnValuesOnConditionCheckFailure=ALL_OLD` behaviour that lost-acknowledgement recognition
  * depends on).
  *
  * Isolation: every case builds its own harness and prefixes every partition key with the harness
  * prefix plus a per-case counter, so a live run shares tables safely. No case deletes anything.
  *
  * Cases that are unsafe, costly or not live-checkable against real AWS are registered through
  * capabilities, and a live harness that lacks the capability gets them as IGNORED, by name:
  *   - [[Costly]]: the 400 KB exact-limit item and the 1 MB page-boundary case (about 2.5 MB of
  *     writes); the 16-way and 12-way concurrent writers are small and are not gated.
  *   - [[FaultInjection]]: the transient-fault case and the two retry-decorator cases that inject
  *     faults. The additive lost-acknowledgement cases do NOT need it: they wrap any store in a
  *     decorator ([[FlakyUpdateStore]]).
  *   - [[Counters]]: the secondary write and call counters (inside the cases that use them,
  *     reported through `info` when unchecked) and the retry cases that count store calls.
  *   - [[OversizeUpdateOrder]]: the oversize merged-update sub-assertions of two update cases (D-22
  *     Q-A, which the live run settles).
  *   - [[PureRules]]: cases that touch no store (rules, hashing, delay arithmetic, port shape).
  *
  * Harness requirements: see [[DynamoHarness]].
  */
abstract class DynamoStoreContract extends ContractSuite:

  /** A fresh harness; the factory of the contract. */
  protected def newHarness(): DynamoHarness

  private val namespaces = new AtomicInteger(0)

  /** One case's view: the store, the tables and key helpers that apply the namespace. */
  private final class Ctx:
    val h: DynamoHarness = newHarness()
    val s: DynamoStore = h.store
    val orders: TableDef = h.orders
    val flat: TableDef = h.flat
    private val ns: String = h.prefix + s"c${namespaces.incrementAndGet()}|"

    def p(raw: String): String = ns + raw

    def item(pk: String, sk: String, extra: (String, AttrValue)*): DynamoItem =
      DynamoItem(Map("pk" -> S(p(pk)), "sk" -> S(sk)) ++ extra)

    def key(pk: String, sk: String): ItemKey = ItemKey(p(pk), Some(sk))

    def flatItem(id: String, extra: (String, AttrValue)*): DynamoItem =
      DynamoItem(Map("id" -> S(p(id))) ++ extra)

    /** A partition key of exactly `n` UTF-8 bytes, namespace included. */
    def fill(n: Int): String = ns + "p" * (n - ns.length)

    def partition(pk: String): Vector[DynamoItem] =
      ok(DynamoOps.listPartition(s, orders, p(pk), 1000))

    def writes(expected: Int, why: String): Unit =
      whenCapable(Counters, s"write count == $expected ($why)") {
        assert(h.writeCount == expected, why)
      }

  private def ctx(): Ctx = new Ctx

  private val NotExists = Condition.AttributeNotExists("pk")

  // ------------------------------------------------------------------ conditional put

  contractTest("condition met: attribute_not_exists on a new key writes the item") {
    val c = ctx()
    val a = c.item("p1", "s1", "v" -> S("one"))
    assert(ok(c.s.put(c.orders, a, NotExists)) == WriteResult.Applied(a))
    assert(ok(c.s.get(c.orders, c.key("p1", "s1"))).contains(a))
    c.writes(1, "one applied write")
  }

  contractTest(
    "condition failed: attribute_not_exists on an existing key refuses and keeps the original"
  ) {
    val c = ctx()
    val a = c.item("p1", "s1", "v" -> S("one"))
    ok(c.s.put(c.orders, a, NotExists))
    val b = c.item("p1", "s1", "v" -> S("two"))
    assert(ok(c.s.put(c.orders, b, NotExists)) == WriteResult.ConditionFailed(Some(a)))
    assert(ok(c.s.get(c.orders, c.key("p1", "s1"))).contains(a), "the original must be intact")
    c.writes(1, "a refused write is not a write")
  }

  contractTest("each condition case has a true and a false outcome") {
    def stored(c: Ctx) = c.item("p1", "s1", "v" -> S("one"), "n" -> n(3))
    val conditions = List(
      (Condition.AttributeExists("v"), true),
      (Condition.AttributeExists("missing"), false),
      (Condition.AttributeEquals("v", S("one")), true),
      (Condition.AttributeEquals("v", S("other")), false),
      (Condition.AttributeEquals("missing", S("one")), false),
      // numeric equality, not text equality
      (Condition.AttributeEquals("n", N(BigDecimal("3.0"))), true),
      (Condition.AttributeEquals("n", n(4)), false),
      // AttributeAtMost: stored number <= limit; false when absent or not a number
      (Condition.AttributeAtMost("n", 3), true),
      (Condition.AttributeAtMost("n", 4), true),
      (Condition.AttributeAtMost("n", 2), false),
      (Condition.AttributeAtMost("v", 100), false),
      (Condition.AttributeAtMost("missing", 100), false),
      (
        Condition.And(Condition.AttributeExists("v"), Condition.AttributeEquals("v", S("one"))),
        true
      ),
      (Condition.And(Condition.AttributeExists("v"), Condition.AttributeEquals("v", S("x"))), false)
    )
    conditions.foreach { (cond, expected) =>
      val c = ctx()
      val a = stored(c)
      ok(c.s.put(c.orders, a, NotExists))
      val r = ok(c.s.put(c.orders, c.item("p1", "s1", "v" -> S("new")), cond))
      r match
        case WriteResult.Applied(_) =>
          assert(expected, s"$cond applied but should have failed")
        case WriteResult.ConditionFailed(existing) =>
          assert(!expected, s"$cond failed but should have applied")
          assert(existing.contains(a), "ALL_OLD: the failure carries the stored item")
          assert(
            ok(c.s.get(c.orders, c.key("p1", "s1"))).contains(a),
            "the original must be intact"
          )
    }
    // attribute_not_exists on a non-key attribute is not allowed on a put (D-22 m-2), so its two
    // outcomes are shown by the condition itself and by an update (which never creates an item)
    List(("missing", true), ("v", false)).foreach { (attr, expected) =>
      val c = ctx()
      val a = stored(c)
      val cond = Condition.AttributeNotExists(attr)
      assert(cond.evaluate(Some(a)) == expected)
      ok(c.s.put(c.orders, a, NotExists))
      val r = ok(c.s.update(c.orders, c.key("p1", "s1"), Map("w" -> S("x")), cond))
      assert(r.isInstanceOf[WriteResult.Applied] == expected, attr)
    }
  }

  contractTest("a condition on an absent item: only attribute_not_exists holds") {
    val c = ctx()
    assert(
      ok(c.s.put(c.orders, c.item("p", "s"), Condition.AttributeExists("pk"))) ==
        WriteResult.ConditionFailed(None)
    )
    assert(
      ok(c.s.put(c.orders, c.item("p", "s"), Condition.AttributeEquals("v", S("x")))) ==
        WriteResult.ConditionFailed(None)
    )
    assert(c.partition("p").isEmpty)
    assert(ok(c.s.put(c.orders, c.item("p", "s"), NotExists)).isInstanceOf[WriteResult.Applied])
  }

  contractTest("a version-match put replaces only when the stored version is the expected one") {
    val c = ctx()
    ok(c.s.put(c.orders, c.item("p", "s", "version" -> n(1)), NotExists))
    val stale = Condition.AttributeEquals("version", n(0))
    val current = Condition.AttributeEquals("version", n(1))
    assert(
      ok(c.s.put(c.orders, c.item("p", "s", "version" -> n(5)), stale))
        .isInstanceOf[WriteResult.ConditionFailed]
    )
    assert(ok(c.s.get(c.orders, c.key("p", "s"))).get.num("version").contains(BigDecimal(1)))
    assert(
      ok(c.s.put(c.orders, c.item("p", "s", "version" -> n(2)), current))
        .isInstanceOf[WriteResult.Applied]
    )
    assert(ok(c.s.get(c.orders, c.key("p", "s"))).get.num("version").contains(BigDecimal(2)))
  }

  // ------------------------------------------------------------------ conditional update

  contractTest(
    "update with a true condition sets the attributes; with a false one it changes nothing"
  ) {
    val c = ctx()
    val a = c.item("p", "s", "state" -> S("open"), "keep" -> S("k"))
    ok(c.s.put(c.orders, a, NotExists))
    val applied = ok(
      c.s.update(
        c.orders,
        c.key("p", "s"),
        Map("state" -> S("closed")),
        Condition.AttributeEquals("state", S("open"))
      )
    )
    assert(
      applied == WriteResult.Applied(c.item("p", "s", "state" -> S("closed"), "keep" -> S("k")))
    )
    val refused = ok(
      c.s.update(
        c.orders,
        c.key("p", "s"),
        Map("state" -> S("reopened")),
        Condition.AttributeEquals("state", S("open"))
      )
    )
    assert(refused.isInstanceOf[WriteResult.ConditionFailed])
    assert(ok(c.s.get(c.orders, c.key("p", "s"))).get.str("state").contains("closed"))
    c.writes(2, "one put and one applied update")
  }

  contractTest("update never creates an item, even with a condition that would hold on nothing") {
    val c = ctx()
    val r = ok(
      c.s.update(c.orders, c.key("p", "s"), Map("v" -> S("x")), Condition.AttributeNotExists("v"))
    )
    assert(r == WriteResult.ConditionFailed(None))
    assert(c.partition("p").isEmpty)
    c.writes(0, "nothing was written")
  }

  contractTest("update refuses an empty set, a key attribute, and a result over the item limit") {
    val c = ctx()
    ok(c.s.put(c.orders, c.item("p", "s"), NotExists))
    val always = Condition.AttributeExists("pk")
    assert(
      err(c.s.update(c.orders, c.key("p", "s"), Map.empty, always))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      err(c.s.update(c.orders, c.key("p", "s"), Map("pk" -> S("x")), always))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    whenCapable(OversizeUpdateOrder, "an oversize merged update is TooLarge (D-22 Q-A)") {
      val big = S("x" * (DynamoLimits.Default.maxItemBytes + 1))
      assert(
        err(c.s.update(c.orders, c.key("p", "s"), Map("blob" -> big), always))
          .isInstanceOf[StorageError.TooLarge]
      )
    }
    assert(
      ok(c.s.get(c.orders, c.key("p", "s"))).contains(c.item("p", "s")),
      "stored item untouched"
    )
    c.writes(1, "only the seed")
  }

  contractTest("update validates the set before the condition: a validation error wins (D-21 n1)") {
    val c = ctx()
    ok(c.s.put(c.orders, c.item("p", "s", "v" -> S("one")), NotExists))
    val failing = Condition.AttributeEquals("v", S("not the stored value"))
    // the condition fails, but the invalid name is reported, not ConditionFailed
    assert(
      err(c.s.update(c.orders, c.key("p", "s"), Map("" -> S("x")), failing))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      err(c.s.update(c.orders, c.key("p", "s"), Map("a" * 256 -> S("x")), failing))
        .isInstanceOf[StorageError.TooLarge]
    )
    whenCapable(OversizeUpdateOrder, "an oversize value is reported before the condition") {
      val bad = S("x" * (DynamoLimits.Default.maxItemBytes + 1))
      assert(
        err(c.s.update(c.orders, c.key("p", "s"), Map("blob" -> bad), failing))
          .isInstanceOf[StorageError.TooLarge]
      )
    }
    // the same update with a valid set and a failing condition is an ordinary ConditionFailed
    assert(
      ok(c.s.update(c.orders, c.key("p", "s"), Map("w" -> S("y")), failing)) ==
        WriteResult.ConditionFailed(Some(c.item("p", "s", "v" -> S("one"))))
    )
    c.writes(1, "only the seed")
  }

  contractTest("putIfAbsent writes once on the partition key and never overwrites (D-21 n4)") {
    val c = ctx()
    val a = c.item("p1", "s1", "v" -> S("one"))
    assert(ok(c.s.putIfAbsent(c.orders, a)) == WriteResult.Applied(a))
    val b = c.item("p1", "s1", "v" -> S("two"), "extra" -> S("x"))
    assert(ok(c.s.putIfAbsent(c.orders, b)) == WriteResult.ConditionFailed(Some(a)))
    assert(ok(c.s.get(c.orders, c.key("p1", "s1"))).contains(a), "the original must be intact")
    // a table whose partition key is not called pk
    val f = c.flatItem("i1", "v" -> S("one"))
    ok(c.s.putIfAbsent(c.flat, f))
    assert(
      ok(c.s.putIfAbsent(c.flat, c.flatItem("i1", "v" -> S("two")))) ==
        WriteResult.ConditionFailed(Some(f))
    )
    c.writes(2, "two applied writes")
    assert(err(c.s.putIfAbsent(null, a)).isInstanceOf[StorageError.InvalidArgument])
  }

  contractTest(
    "a put with attribute_not_exists on a non-key attribute is refused, nothing is written"
  ) {
    // D-22 m-2: such a put would overwrite an existing item, so the port contract refuses it
    val c = ctx()
    val a = c.item("p1", "s1", "v" -> S("one"))
    ok(c.s.put(c.orders, a, NotExists))
    val b = c.item("p1", "s1", "v" -> S("two"))
    val calls = if has(Counters) then c.h.callCount else 0
    val bad = Seq(
      Condition.AttributeNotExists("unusedAttr"),
      Condition.AttributeNotExists("sk"), // the sort key is not the partition key
      Condition.And(Condition.AttributeExists("pk"), Condition.AttributeNotExists("unusedAttr")),
      Condition.And(
        Condition.And(Condition.AttributeEquals("v", S("one")), Condition.AttributeExists("v")),
        Condition.And(NotExists, Condition.AttributeNotExists("v"))
      )
    )
    bad.foreach { cond =>
      val e = err(c.s.put(c.orders, b, cond))
      assert(e.isInstanceOf[StorageError.InvalidArgument], cond.toString)
      assert(e.message.forall(ch => ch >= 0x20 && ch <= 0x7e), e.message)
    }
    c.writes(1, "only the seed")
    whenCapable(Counters, "refused before any store call") {
      assert(c.h.callCount == calls, "refused before any store call")
    }
    assert(ok(c.s.get(c.orders, c.key("p1", "s1"))).contains(a), "the original must be intact")
    // a table whose partition key is not called pk: its own key name is the allowed one
    ok(c.s.put(c.flat, c.flatItem("i"), Condition.AttributeNotExists("id")))
    assert(
      err(c.s.put(c.flat, c.flatItem("j"), Condition.AttributeNotExists("pk")))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(ok(c.s.get(c.flat, ItemKey(c.p("i"), None))).isDefined)
    assert(ok(c.s.get(c.flat, ItemKey(c.p("j"), None))).isEmpty)
    // the rule is in the shared rules, which every adapter must call
    assert(DynamoRules.checkPutCondition(c.orders, NotExists, DynamoLimits.Default).isRight)
    assert(DynamoRules.checkPutCondition(c.orders, bad.head, DynamoLimits.Default).isLeft)
  }

  contractTest(
    "a refused put names a non-ASCII or control attribute only in escaped ASCII (D-23 nit 3)"
  ) {
    val c = ctx()
    val b = c.item("p1", "s1", "v" -> S("two"))
    val accent = new String(Character.toChars(0xe9))
    val bell = new String(Character.toChars(0x07))
    val name = "bad" + accent + bell + "attr"
    val calls = if has(Counters) then c.h.callCount else 0
    val e = err(c.s.put(c.orders, b, Condition.AttributeNotExists(name)))
    assert(e.isInstanceOf[StorageError.InvalidArgument])
    assert(e.message.forall(ch => ch >= 0x20 && ch <= 0x7e), e.message)
    assert(!e.message.contains(accent) && !e.message.contains(bell))
    assert(e.message.contains(scholarchain.storage.s3.ObjectStoreRules.show(name)), e.message)
    // the name without the control character reaches the put rule, which escapes it too
    val named = "bad" + accent + "attr"
    val e2 = err(c.s.put(c.orders, b, Condition.AttributeNotExists(named)))
    assert(e2.isInstanceOf[StorageError.InvalidArgument])
    assert(e2.message.forall(ch => ch >= 0x20 && ch <= 0x7e), e2.message)
    assert(!e2.message.contains(accent) && e2.message.contains("bad"), e2.message)
    c.writes(0, "nothing written")
    whenCapable(Counters, "no store call") { assert(c.h.callCount == calls) }
  }

  contractTest(
    "the put guard refuses a condition kind it does not model (D-23 fail closed)",
    PureRules
  ) {
    val c = ctx()
    val samples = Map(
      "AttributeNotExists" -> NotExists,
      "AttributeExists" -> Condition.AttributeExists("v"),
      "AttributeEquals" -> Condition.AttributeEquals("v", S("one")),
      "AttributeAtMost" -> Condition.AttributeAtMost("v", 10),
      "And" -> Condition.And(NotExists, Condition.AttributeExists("v"))
    )
    // the allowlist is the single place that names the modelled kinds, and the samples cover it
    assert(samples.keySet == DynamoRules.putConditionKinds)
    samples.foreach { (kind, cond) =>
      assert(
        DynamoRules.checkPutConditionWith(
          c.orders,
          cond,
          DynamoLimits.Default,
          DynamoRules.putConditionKinds
        )
          .isRight,
        s"positive control for $kind"
      )
      val without = DynamoRules.putConditionKinds - kind
      val e = err(DynamoRules.checkPutConditionWith(c.orders, cond, DynamoLimits.Default, without))
      assert(e.isInstanceOf[StorageError.InvalidArgument], kind)
      assert(e.message.forall(ch => ch >= 0x20 && ch <= 0x7e), e.message)
      assert(e.message.contains(kind), e.message)
    }
    val one = err(
      DynamoRules.checkPutConditionWith(
        c.orders,
        Condition.AttributeExists("v"),
        DynamoLimits.Default,
        DynamoRules.putConditionKinds - "AttributeExists"
      )
    )
    assert(
      one.message == "a put condition of kind \"AttributeExists\" is not modelled by the put guard"
    )
    // a nested unmodelled kind is refused too
    val nested = Condition.And(NotExists, Condition.And(Condition.AttributeExists("v"), NotExists))
    val noExists = DynamoRules.putConditionKinds - "AttributeExists"
    assert(
      err(DynamoRules.checkPutConditionWith(c.orders, nested, DynamoLimits.Default, noExists))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    // the public entry point uses the full allowlist
    assert(DynamoRules.checkPutCondition(c.orders, nested, DynamoLimits.Default).isRight)
  }

  contractTest(
    "a put with attribute_not_exists on the partition key stays allowed, alone or in And"
  ) {
    val c = ctx()
    val a = c.item("p1", "s1", "v" -> S("one"))
    assert(ok(c.s.put(c.orders, a, NotExists)) == WriteResult.Applied(a))
    val withAnd = Condition.And(NotExists, Condition.AttributeNotExists("pk"))
    val b = c.item("p2", "s1")
    assert(ok(c.s.put(c.orders, b, withAnd)) == WriteResult.Applied(b))
    // the guarded replace shape (AttributeAtMost / AttributeEquals) is unaffected
    val replace = Condition.And(
      Condition.AttributeAtMost("v", 10),
      Condition.AttributeEquals("v", n(1))
    )
    assert(
      ok(c.s.put(c.orders, c.item("p2", "s1", "v" -> n(2)), replace))
        .isInstanceOf[WriteResult.ConditionFailed]
    )
    // and putIfAbsent never overwrites
    val third = c.item("p1", "s1", "v" -> S("three"))
    assert(ok(c.s.putIfAbsent(c.orders, third)) == WriteResult.ConditionFailed(Some(a)))
  }

  // ------------------------------------------------------------------ lost acknowledgement (ALL_OLD)

  contractTest("a lost acknowledgement of the caller's own update is recognised through ALL_OLD") {
    val c = ctx()
    ok(c.s.put(c.orders, c.item("p", "s", "version" -> n(0)), NotExists))
    // attempt 1 is applied by the store, then its acknowledgement is lost
    val flaky = new FlakyUpdateStore(c.s, 1, afterApply = true)
    val r = new RetryingDynamoStore(flaky, RetryPolicy.NoWait)
    val set = Map("version" -> n(1), "who" -> S("A"))
    val v0 = Condition.AttributeEquals("version", n(0))
    val result = ok(r.update(c.orders, c.key("p", "s"), set, v0))
    assert(result.isInstanceOf[WriteResult.Applied], s"expected success, got $result")
    assert(r.retries == 1 && r.recognisedWrites == 1)
    val stored = ok(c.s.get(c.orders, c.key("p", "s"))).get
    assert(stored.num("version").contains(BigDecimal(1)) && stored.str("who").contains("A"))
    assert(result == WriteResult.Applied(stored), "the recognised result is the stored item")
  }

  contractTest(
    "a conflicting update after a transient fault is not recognised: ConditionFailed carries the winner"
  ) {
    val c = ctx()
    ok(c.s.put(c.orders, c.item("p", "s", "version" -> n(0)), NotExists))
    val v0 = Condition.AttributeEquals("version", n(0))
    // another writer got there first with different values
    ok(c.s.update(c.orders, c.key("p", "s"), Map("version" -> n(1), "who" -> S("B")), v0))
    val flaky = new FlakyUpdateStore(c.s, 1, afterApply = false)
    val r = new RetryingDynamoStore(flaky, RetryPolicy.NoWait)
    ok(r.update(c.orders, c.key("p", "s"), Map("version" -> n(1), "who" -> S("A")), v0)) match
      case WriteResult.ConditionFailed(Some(existing)) =>
        assert(existing.str("who").contains("B"), "ALL_OLD returns the other writer's item")
      case other => fail(s"a real conflict must not be accepted: $other")
    assert(r.retries == 1 && r.recognisedWrites == 0)
    assert(ok(c.s.get(c.orders, c.key("p", "s"))).get.str("who").contains("B"))
  }

  // ------------------------------------------------------------------ concurrency

  private def concurrently[A](tasks: List[() => A]): List[A] =
    val start = new CountDownLatch(1)
    val pool = Executors.newFixedThreadPool(tasks.size)
    try
      val futures = tasks.map(t =>
        pool.submit(new Callable[A]:
          def call(): A =
            start.await()
            t())
      )
      start.countDown()
      futures.map(_.get())
    finally pool.shutdown()

  contractTest("concurrent attribute_not_exists puts on one key have exactly one winner") {
    val c = ctx()
    val results = concurrently(
      (1 to 16).toList.map(i =>
        () => ok(c.s.put(c.orders, c.item("p", "s", "who" -> n(i)), NotExists))
      )
    )
    assert(results.count(_.isInstanceOf[WriteResult.Applied]) == 1)
    assert(results.count(_.isInstanceOf[WriteResult.ConditionFailed]) == 15)
    c.writes(1, "exactly one applied write")
    assert(c.partition("p").size == 1)
    val winner = results.collectFirst { case WriteResult.Applied(i) => i }.get
    assert(ok(c.s.get(c.orders, c.key("p", "s"))).contains(winner))
  }

  contractTest(
    "concurrent version-match updates: exactly one of them wins the same expected version"
  ) {
    val c = ctx()
    ok(c.s.put(c.orders, c.item("p", "s", "version" -> n(0)), NotExists))
    val results = concurrently(
      (1 to 12).toList.map(i =>
        () =>
          ok(
            c.s.update(
              c.orders,
              c.key("p", "s"),
              Map("version" -> n(1), "who" -> n(i)),
              Condition.AttributeEquals("version", n(0))
            )
          )
      )
    )
    assert(results.count(_.isInstanceOf[WriteResult.Applied]) == 1)
    c.writes(2, "the seed and one update")
  }

  // ------------------------------------------------------------------ reads and queries

  contractTest("get of an absent key is None, and a store returns equal items for equal writes") {
    val c = ctx()
    assert(ok(c.s.get(c.orders, c.key("p", "s"))).isEmpty)
    val a = DynamoItem(Map("id" -> S(c.p("x")), "n" -> N(BigDecimal("1.50"))))
    ok(c.s.put(c.flat, a, Condition.AttributeNotExists("id")))
    assert(
      ok(c.s.get(c.flat, ItemKey(c.p("x"), None)))
        .contains(DynamoItem(Map("id" -> S(c.p("x")), "n" -> N(BigDecimal("1.5")))))
    )
  }

  contractTest(
    "query returns one partition in UTF-8 binary sort order and honours the sort condition"
  ) {
    val c = ctx()
    List("b", "a", "ab", "c").foreach(sk => ok(c.s.put(c.orders, c.item("p", sk), NotExists)))
    ok(c.s.put(c.orders, c.item("other", "a"), NotExists))
    val all = ok(c.s.query(c.orders, c.p("p"), None, 10, None))
    assert(all.items.map(_.str("sk").get) == Vector("a", "ab", "b", "c"))
    val pre = ok(c.s.query(c.orders, c.p("p"), Some(SortCondition.BeginsWith("a")), 10, None))
    assert(pre.items.map(_.str("sk").get) == Vector("a", "ab"))
    val eq = ok(c.s.query(c.orders, c.p("p"), Some(SortCondition.Equals("b")), 10, None))
    assert(eq.items.map(_.str("sk").get) == Vector("b"))
    assert(ok(c.s.query(c.orders, c.p("none"), None, 10, None)) == QueryPage(Vector.empty, None))
  }

  contractTest("query pages are bounded and paging with lastEvaluatedKey visits every item once") {
    val c = ctx()
    (1 to 7).foreach(i => ok(c.s.put(c.orders, c.item("p", f"s$i%02d"), NotExists)))
    val seen = Vector.newBuilder[String]
    var after: Option[ItemKey] = None
    var pages = 0
    var more = true
    while more do
      val page = ok(c.s.query(c.orders, c.p("p"), None, 3, after))
      assert(page.items.size <= 3)
      seen ++= page.items.map(_.str("sk").get)
      pages += 1
      after = page.lastEvaluatedKey
      more = after.isDefined
      assert(pages < 10, "paging must end")
    assert(seen.result() == (1 to 7).map(i => f"s$i%02d").toVector)
    assert(pages == 3)
  }

  contractTest(
    "a page also ends at 1 MB: a partition larger than that needs several pages",
    Costly
  ) {
    val c = ctx()
    val body = S("x" * (100 * 1024))
    (1 to 25).foreach(i => ok(c.s.put(c.orders, c.item("p", f"s$i%02d", "b" -> body), NotExists)))
    val first = ok(c.s.query(c.orders, c.p("p"), None, 1000, None))
    assert(first.items.size < 25 && first.items.size >= 9, s"got ${first.items.size}")
    assert(first.lastEvaluatedKey.isDefined)
    val all = DynamoOps.listPartition(c.s, c.orders, c.p("p"), 1000)
    assert(ok(all).size == 25)
  }

  contractTest(
    "query refuses a bad page size, an unknown table, a foreign startAfter and a sort condition on a flat table"
  ) {
    val c = ctx()
    val s = c.s
    assert(
      err(s.query(c.orders, c.p("p"), None, 0, None)).isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      err(s.query(c.orders, c.p("p"), None, 1001, None)).isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      err(s.query(TableDef("sc-test-missing", c.orders.schema), c.p("p"), None, 5, None))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      err(s.query(c.orders, c.p("p"), None, 5, Some(c.key("q", "s"))))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      err(s.query(c.flat, c.p("p"), Some(SortCondition.Equals("x")), 5, None))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(err(s.query(c.orders, "", None, 5, None)).isInstanceOf[StorageError.InvalidArgument])
  }

  contractTest("a table with the same name but another key schema is refused") {
    val c = ctx()
    val wrong = TableDef(c.orders.name, KeySchema("pk", None))
    assert(
      err(c.s.put(wrong, DynamoItem(Map("pk" -> S(c.p("a")))), NotExists))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    c.writes(0, "nothing written")
  }

  // ------------------------------------------------------------------ limits and validation

  contractTest(
    "item size limit: 400 KB counts names and values; at the limit is accepted, over is not",
    Costly
  ) {
    val c = ctx()
    val limit = DynamoLimits.Default.maxItemBytes
    val base = c.item("p", "s")
    val baseSize = DynamoRules.itemSize(base, DynamoLimits.Default).toOption.get
    val name = "blob"
    val room = limit - baseSize - name.length - 0L
    val exactly = c.item("p", "s", name -> S("x" * room.toInt))
    assert(DynamoRules.itemSize(exactly, DynamoLimits.Default) == Right(limit.toLong))
    assert(ok(c.s.put(c.orders, exactly, NotExists)).isInstanceOf[WriteResult.Applied])
    val over = c.item("p", "s2", name -> S("x" * (room.toInt + 1)))
    assert(err(c.s.put(c.orders, over, NotExists)).isInstanceOf[StorageError.TooLarge])
    assert(c.partition("p").size == 1)
  }

  contractTest("attribute names count toward the item size", PureRules) {
    val limit = DynamoLimits.Default.maxItemBytes
    val shortName = DynamoItem(Map("pk" -> S("p"), "sk" -> S("s"), "a" -> S("x" * (limit - 10))))
    assert(DynamoRules.itemSize(shortName, DynamoLimits.Default).isRight)
    val longName = DynamoItem(
      Map("pk" -> S("p"), "sk" -> S("s"), ("a" * 200) -> S("x" * (limit - 10)))
    )
    assert(DynamoRules.itemSize(longName, DynamoLimits.Default).toOption.get > limit)
  }

  contractTest(
    "size rules: numbers, booleans, null, lists and maps follow the documented formulas",
    PureRules
  ) {
    val l = DynamoLimits.Default
    def size(v: AttrValue) = DynamoRules.itemSize(DynamoItem(Map("a" -> v)), l).toOption.get
    assert(size(S("abc")) == 1 + 3)
    assert(size(Bool(true)) == 1 + 1)
    assert(size(NullValue) == 1 + 1)
    assert(size(N(BigDecimal("123456"))) == 1 + (6 + 1) / 2 + 1)
    assert(size(L(Vector.empty)) == 1 + 3)
    assert(size(M(Map.empty)) == 1 + 3)
    assert(size(L(Vector(S("ab")))) == 1 + 3 + (1 + 2))
    assert(size(M(Map("k" -> S("v")))) == 1 + 3 + (1 + 1 + 1))
  }

  contractTest("key limits: partition key 2048 bytes, sort key 1024 bytes, neither empty") {
    val c = ctx()
    def raw(pk: String, sk: String) = DynamoItem(Map("pk" -> S(pk), "sk" -> S(sk)))
    assert(
      ok(c.s.put(c.orders, raw(c.fill(2048), "s" * 1024), NotExists))
        .isInstanceOf[WriteResult.Applied]
    )
    assert(
      err(c.s.put(c.orders, raw(c.fill(2049), "s"), NotExists)).isInstanceOf[StorageError.TooLarge]
    )
    assert(
      err(c.s.put(c.orders, raw(c.p("p"), "s" * 1025), NotExists))
        .isInstanceOf[StorageError.TooLarge]
    )
    assert(
      err(c.s.put(c.orders, raw("", "s"), NotExists)).isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      err(c.s.put(c.orders, raw(c.p("p"), ""), NotExists))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    // multi-byte characters count as bytes, not characters
    val twoByte = new String(Character.toChars(0xe9)) * 1025
    assert(
      err(c.s.put(c.orders, raw(c.p(twoByte), "s"), NotExists)).isInstanceOf[StorageError.TooLarge]
    )
  }

  contractTest("a missing or non-string key attribute, and a wrong sort key shape, are refused") {
    val c = ctx()
    val s = c.s
    assert(
      err(s.put(c.orders, DynamoItem(Map("pk" -> S(c.p("p")))), NotExists))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      err(s.put(c.orders, DynamoItem(Map("pk" -> n(1), "sk" -> S("s"))), NotExists))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      err(s.get(c.orders, ItemKey(c.p("p"), None))).isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      err(s.get(c.flat, ItemKey(c.p("p"), Some("s")))).isInstanceOf[StorageError.InvalidArgument]
    )
  }

  contractTest(
    "attribute names: empty, control characters, over 255 bytes and lone surrogates are refused"
  ) {
    val c = ctx()
    var next = 0
    def put(name: String) =
      next += 1
      c.s.put(c.orders, c.item("p", s"s$next", name -> S("v")), NotExists)
    assert(err(put("")).isInstanceOf[StorageError.InvalidArgument])
    assert(err(put("a\nb")).isInstanceOf[StorageError.InvalidArgument])
    assert(err(put("a" * 256)).isInstanceOf[StorageError.TooLarge])
    assert(ok(put("a" * 255)).isInstanceOf[WriteResult.Applied])
    assert(
      err(put("bad" + new String(Array(0xd800.toChar)))).isInstanceOf[StorageError.InvalidArgument]
    )
  }

  contractTest("values: numbers over 38 digits or out of range, nesting over 32, lone surrogates") {
    val c = ctx()
    var next = 0
    def put(v: AttrValue) =
      next += 1
      c.s.put(c.orders, c.item("p", s"s$next", "v" -> v), NotExists)
    assert(ok(put(N(BigDecimal("1" * 38)))).isInstanceOf[WriteResult.Applied])
    assert(err(put(N(BigDecimal("1" * 39)))).isInstanceOf[StorageError.InvalidArgument])
    assert(err(put(N(BigDecimal("1E+126")))).isInstanceOf[StorageError.InvalidArgument])
    assert(err(put(N(BigDecimal("1E-131")))).isInstanceOf[StorageError.InvalidArgument])
    def nested(depth: Int): AttrValue =
      (1 until depth).foldLeft[AttrValue](L(Vector.empty))((v, _) => L(Vector(v)))
    // the attribute itself is level 1, so a list nested 32 deep is the limit
    assert(DynamoRules.itemSize(DynamoItem(Map("v" -> nested(32))), DynamoLimits.Default).isRight)
    assert(DynamoRules.itemSize(DynamoItem(Map("v" -> nested(33))), DynamoLimits.Default).isLeft)
    assert(
      err(put(S("x" + new String(Array(0xdc00.toChar))))).isInstanceOf[StorageError.InvalidArgument]
    )
    // an empty string is allowed for a non-key attribute
    assert(ok(put(S(""))).isInstanceOf[WriteResult.Applied])
  }

  contractTest("conditions are bounded and compare scalars only") {
    val c = ctx()
    val s = c.s
    val many =
      (1 to 301).map(i => Condition.AttributeExists(s"a$i"): Condition).reduce(Condition.And(_, _))
    assert(err(s.put(c.orders, c.item("p", "s"), many)).isInstanceOf[StorageError.TooLarge])
    assert(
      err(s.put(c.orders, c.item("p", "s"), Condition.AttributeEquals("v", L(Vector.empty))))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      err(s.put(c.orders, c.item("p", "s"), Condition.AttributeExists("")))
        .isInstanceOf[StorageError.InvalidArgument]
    )
  }

  contractTest(
    "table names: 3 to 255 characters of letters, digits, underscore, hyphen and dot",
    PureRules
  ) {
    val ok1 = List("abc", "a.b-c_d", "a" * 255)
    ok1.foreach(n => assert(DynamoRules.checkTableName(n).isRight, n))
    List("ab", "a" * 256, "has space", "slash/x", "", null).foreach(n =>
      assert(DynamoRules.checkTableName(n).isLeft, String.valueOf(n))
    )
  }

  // ------------------------------------------------------------------ serialization

  contractTest(
    "an item's content hash ignores attribute order and number scale, and sees any change",
    PureRules
  ) {
    val a = DynamoItem(
      Map(
        "x" -> S("1"),
        "y" -> N(BigDecimal("2.0")),
        "z" -> M(Map("k" -> L(Vector(Bool(true)))))
      )
    )
    val b = DynamoItem(
      Map(
        "z" -> M(Map("k" -> L(Vector(Bool(true))))),
        "y" -> N(BigDecimal("2")),
        "x" -> S("1")
      )
    )
    assert(a.contentHash == b.contentHash)
    assert(a.contentHash.matches("^sha256:[0-9a-f]{64}$"))
    assert(a.contentHash != DynamoItem(a.attributes + ("x" -> S("2"))).contentHash)
    assert(a.contentHash != DynamoItem(a.attributes + ("w" -> NullValue)).contentHash)
    // a string and a number with the same text are different values
    assert(DynamoItem(Map("v" -> S("1"))).contentHash != DynamoItem(Map("v" -> n(1))).contentHash)
  }

  // ------------------------------------------------------------------ fault injection and retry

  contractTest(
    "a transient fault is reported as Transient and is the only retryable error",
    FaultInjection
  ) {
    val c = ctx()
    c.h.injectTransientFaults(1)
    val e = err(c.s.put(c.orders, c.item("p", "s"), NotExists))
    assert(e.isInstanceOf[StorageError.Transient] && e.transient)
    assert(c.partition("p").isEmpty, "a faulted call must not write")
    assert(ok(c.s.put(c.orders, c.item("p", "s"), NotExists)).isInstanceOf[WriteResult.Applied])
    val refusal =
      err(c.s.put(c.orders, DynamoItem(Map("pk" -> S(""), "sk" -> S("s"))), NotExists))
    assert(!refusal.transient)
  }

  contractTest(
    "the retry decorator retries transient faults within its bound and counts them",
    FaultInjection,
    Counters
  ) {
    val c = ctx()
    val r = new RetryingDynamoStore(c.s, RetryPolicy.NoWait)
    c.h.injectTransientFaults(3)
    assert(ok(r.put(c.orders, c.item("p", "s"), NotExists)).isInstanceOf[WriteResult.Applied])
    assert(r.retries == 3 && r.exhaustedCalls == 0)
    assert(c.h.callCount == 4)
  }

  contractTest(
    "the retry decorator stops at maxAttempts and returns the Transient error",
    FaultInjection,
    Counters
  ) {
    val c = ctx()
    val r = new RetryingDynamoStore(c.s, RetryPolicy.NoWait)
    c.h.injectTransientFaults(100)
    val e = err(r.get(c.orders, c.key("p", "s")))
    assert(e.isInstanceOf[StorageError.Transient])
    assert(c.h.callCount == RetryPolicy.NoWait.maxAttempts)
    assert(r.retries == RetryPolicy.NoWait.maxAttempts - 1 && r.exhaustedCalls == 1)
  }

  contractTest("the retry decorator never retries a refusal or a failed condition", Counters) {
    val c = ctx()
    val r = new RetryingDynamoStore(c.s, RetryPolicy.NoWait)
    ok(r.put(c.orders, c.item("p", "s"), NotExists))
    val before = c.h.callCount
    assert(
      ok(r.put(c.orders, c.item("p", "s"), NotExists)).isInstanceOf[WriteResult.ConditionFailed]
    )
    assert(
      err(r.put(c.orders, DynamoItem(Map("pk" -> S(""), "sk" -> S("s"))), NotExists))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(c.h.callCount == before + 1, "only the failed condition reached the store, once")
    assert(r.retries == 0)
  }

  contractTest("retry delays double up to the cap and the policy is bounded", PureRules) {
    val p = RetryPolicy(5, 50L, 150L, _ => ())
    assert((1 to 4).map(p.delayBefore) == Seq(50L, 100L, 150L, 150L))
    intercept[IllegalArgumentException](RetryPolicy(0, 1L, 1L, _ => ()))
    intercept[IllegalArgumentException](RetryPolicy(11, 1L, 1L, _ => ()))
    intercept[IllegalArgumentException](RetryPolicy(3, 10L, 5L, _ => ()))
  }

  // ------------------------------------------------------------------ no delete, deletion plan

  contractTest("the port has no delete, remove, truncate or unconditional put", PureRules) {
    // a concrete trait method also has a `$`-suffixed accessor in the bytecode
    val names = classOf[DynamoStore].getMethods.map(_.getName.toLowerCase.stripSuffix("$")).toSet
    val bad = names.filter(n =>
      n.contains("delete") || n.contains("remove") || n.contains("truncate") || n.contains(
        "purge"
      ) ||
        n.contains("clear") || n.contains("batch")
    )
    assert(bad.isEmpty, bad.toString)
    assert(names == Set("limits", "put", "putifabsent", "get", "update", "query"))
  }

  contractTest("a deletion plan lists keys before and after, needs approval, and deletes nothing") {
    val c = ctx()
    List("a", "b", "c").foreach(sk =>
      ok(c.s.put(c.orders, c.item("p", sk, "keep" -> Bool(sk != "b")), NotExists))
    )
    val plan = ok(
      DynamoOps.planDeletion(
        c.s,
        c.orders,
        c.p("p"),
        100,
        i => i.attributes.get("keep").contains(Bool(false))
      )
    )
    assert(plan.requiresHumanApproval)
    assert(plan.before.map(_.sort.get) == Vector("a", "b", "c"))
    assert(plan.deletions.map(_.sort.get) == Vector("b"))
    assert(plan.expectedAfter.map(_.sort.get) == Vector("a", "c"))
    assert(c.partition("p").size == 3, "planning must not delete")
    assert(plan.toJson("requiresHumanApproval").bool)
    assert(
      err(DynamoOps.planDeletion(c.s, c.orders, c.p("p"), 2, _ => true))
        .isInstanceOf[StorageError.TooLarge]
    )
  }
