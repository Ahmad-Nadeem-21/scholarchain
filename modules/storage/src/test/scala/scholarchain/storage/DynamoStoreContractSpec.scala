package scholarchain.storage

import java.util.concurrent.{Callable, CountDownLatch, Executors}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.dynamodb.*
import scholarchain.storage.dynamodb.AttrValue.*

/** The DynamoDB port contract, run against the in-memory fake. Conditional writes are tested for
  * both outcomes: the condition holds (the write is applied) and the condition fails (nothing
  * changes and the original item is intact).
  */
class DynamoStoreContractSpec extends AnyFunSuite:

  private val Orders = TableDef("sc-test-orders", KeySchema("pk", Some("sk")))
  private val Flat = TableDef("sc-test-flat", KeySchema("id", None))

  private def store(limits: DynamoLimits = DynamoLimits.Default) =
    new InMemoryDynamoStore(Set(Orders, Flat), limits)

  private def item(pk: String, sk: String, extra: (String, AttrValue)*): DynamoItem =
    DynamoItem(Map("pk" -> S(pk), "sk" -> S(sk)) ++ extra)

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private def key(pk: String, sk: String) = ItemKey(pk, Some(sk))

  private val NotExists = Condition.AttributeNotExists("pk")

  // ------------------------------------------------------------------ conditional put

  test("condition met: attribute_not_exists on a new key writes the item") {
    val s = store()
    val a = item("p1", "s1", "v" -> S("one"))
    assert(ok(s.put(Orders, a, NotExists)) == WriteResult.Applied(a))
    assert(ok(s.get(Orders, key("p1", "s1"))).contains(a))
    assert(s.writeCount == 1)
  }

  test("condition failed: attribute_not_exists on an existing key refuses and keeps the original") {
    val s = store()
    val a = item("p1", "s1", "v" -> S("one"))
    ok(s.put(Orders, a, NotExists))
    val b = item("p1", "s1", "v" -> S("two"))
    assert(ok(s.put(Orders, b, NotExists)) == WriteResult.ConditionFailed(Some(a)))
    assert(ok(s.get(Orders, key("p1", "s1"))).contains(a), "the original must be intact")
    assert(s.writeCount == 1, "a refused write is not a write")
  }

  test("each condition case has a true and a false outcome") {
    val a = item("p1", "s1", "v" -> S("one"), "n" -> n(3))
    val cases = List(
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
    cases.foreach { (c, expected) =>
      val s = store()
      ok(s.put(Orders, a, NotExists))
      val r = ok(s.put(Orders, item("p1", "s1", "v" -> S("new")), c))
      r match
        case WriteResult.Applied(_) =>
          assert(expected, s"$c applied but should have failed")
        case WriteResult.ConditionFailed(existing) =>
          assert(!expected, s"$c failed but should have applied")
          assert(existing.contains(a))
          assert(ok(s.get(Orders, key("p1", "s1"))).contains(a), "the original must be intact")
    }
    // attribute_not_exists on a non-key attribute is not allowed on a put (D-22 m-2), so its two
    // outcomes are shown by the condition itself and by an update (which never creates an item)
    List(("missing", true), ("v", false)).foreach { (attr, expected) =>
      val c = Condition.AttributeNotExists(attr)
      assert(c.evaluate(Some(a)) == expected)
      val s = store()
      ok(s.put(Orders, a, NotExists))
      val r = ok(s.update(Orders, key("p1", "s1"), Map("w" -> S("x")), c))
      assert(r.isInstanceOf[WriteResult.Applied] == expected, attr)
    }
  }

  test("a condition on an absent item: only attribute_not_exists holds") {
    val s = store()
    assert(ok(s.put(Orders, item("p", "s"), Condition.AttributeExists("pk"))) ==
      WriteResult.ConditionFailed(None))
    assert(ok(s.put(Orders, item("p", "s"), Condition.AttributeEquals("v", S("x")))) ==
      WriteResult.ConditionFailed(None))
    assert(s.items(Orders).isEmpty)
    assert(ok(s.put(Orders, item("p", "s"), NotExists)).isInstanceOf[WriteResult.Applied])
  }

  test("a version-match put replaces only when the stored version is the expected one") {
    val s = store()
    ok(s.put(Orders, item("p", "s", "version" -> n(1)), NotExists))
    val stale = Condition.AttributeEquals("version", n(0))
    val current = Condition.AttributeEquals("version", n(1))
    assert(ok(s.put(Orders, item("p", "s", "version" -> n(5)), stale)).isInstanceOf[
      WriteResult.ConditionFailed
    ])
    assert(ok(s.get(Orders, key("p", "s"))).get.num("version").contains(BigDecimal(1)))
    assert(ok(s.put(Orders, item("p", "s", "version" -> n(2)), current)).isInstanceOf[
      WriteResult.Applied
    ])
    assert(ok(s.get(Orders, key("p", "s"))).get.num("version").contains(BigDecimal(2)))
  }

  // ------------------------------------------------------------------ conditional update

  test("update with a true condition sets the attributes; with a false one it changes nothing") {
    val s = store()
    val a = item("p", "s", "state" -> S("open"), "keep" -> S("k"))
    ok(s.put(Orders, a, NotExists))
    val applied = ok(
      s.update(
        Orders,
        key("p", "s"),
        Map("state" -> S("closed")),
        Condition.AttributeEquals("state", S("open"))
      )
    )
    assert(applied == WriteResult.Applied(item("p", "s", "state" -> S("closed"), "keep" -> S("k"))))
    val refused = ok(
      s.update(
        Orders,
        key("p", "s"),
        Map("state" -> S("reopened")),
        Condition.AttributeEquals("state", S("open"))
      )
    )
    assert(refused.isInstanceOf[WriteResult.ConditionFailed])
    assert(ok(s.get(Orders, key("p", "s"))).get.str("state").contains("closed"))
    assert(s.writeCount == 2, "one put and one applied update")
  }

  test("update never creates an item, even with a condition that would hold on nothing") {
    val s = store()
    val r = ok(
      s.update(Orders, key("p", "s"), Map("v" -> S("x")), Condition.AttributeNotExists("v"))
    )
    assert(r == WriteResult.ConditionFailed(None))
    assert(s.items(Orders).isEmpty && s.writeCount == 0)
  }

  test("update refuses an empty set, a key attribute, and a result over the item limit") {
    val s = store()
    ok(s.put(Orders, item("p", "s"), NotExists))
    val always = Condition.AttributeExists("pk")
    assert(err(s.update(Orders, key("p", "s"), Map.empty, always)).isInstanceOf[
      StorageError.InvalidArgument
    ])
    assert(err(s.update(Orders, key("p", "s"), Map("pk" -> S("x")), always)).isInstanceOf[
      StorageError.InvalidArgument
    ])
    val big = S("x" * (DynamoLimits.Default.maxItemBytes + 1))
    assert(err(s.update(Orders, key("p", "s"), Map("blob" -> big), always)).isInstanceOf[
      StorageError.TooLarge
    ])
    assert(ok(s.get(Orders, key("p", "s"))).contains(item("p", "s")), "stored item untouched")
    assert(s.writeCount == 1)
  }

  test("update validates the set before the condition: a validation error wins (D-21 n1)") {
    val s = store()
    ok(s.put(Orders, item("p", "s", "v" -> S("one")), NotExists))
    val failing = Condition.AttributeEquals("v", S("not the stored value"))
    // the condition fails, but the invalid name is reported, not ConditionFailed
    assert(err(s.update(Orders, key("p", "s"), Map("" -> S("x")), failing)).isInstanceOf[
      StorageError.InvalidArgument
    ])
    assert(err(s.update(Orders, key("p", "s"), Map("a" * 256 -> S("x")), failing)).isInstanceOf[
      StorageError.TooLarge
    ])
    val bad = S("x" * (DynamoLimits.Default.maxItemBytes + 1))
    assert(err(s.update(Orders, key("p", "s"), Map("blob" -> bad), failing)).isInstanceOf[
      StorageError.TooLarge
    ])
    // the same update with a valid set and a failing condition is an ordinary ConditionFailed
    assert(
      ok(s.update(Orders, key("p", "s"), Map("w" -> S("y")), failing)) ==
        WriteResult.ConditionFailed(Some(item("p", "s", "v" -> S("one"))))
    )
    assert(s.writeCount == 1)
  }

  test("putIfAbsent writes once on the partition key and never overwrites (D-21 n4)") {
    val s = store()
    val a = item("p1", "s1", "v" -> S("one"))
    assert(ok(s.putIfAbsent(Orders, a)) == WriteResult.Applied(a))
    val b = item("p1", "s1", "v" -> S("two"), "extra" -> S("x"))
    assert(ok(s.putIfAbsent(Orders, b)) == WriteResult.ConditionFailed(Some(a)))
    assert(ok(s.get(Orders, key("p1", "s1"))).contains(a), "the original must be intact")
    // a table whose partition key is not called pk
    val f = DynamoItem(Map("id" -> S("i1"), "v" -> S("one")))
    ok(s.putIfAbsent(Flat, f))
    assert(
      ok(s.putIfAbsent(Flat, DynamoItem(Map("id" -> S("i1"), "v" -> S("two"))))) ==
        WriteResult.ConditionFailed(Some(f))
    )
    assert(s.writeCount == 2)
    assert(err(s.putIfAbsent(null, a)).isInstanceOf[StorageError.InvalidArgument])
  }

  test("a put with attribute_not_exists on a non-key attribute is refused, nothing is written") {
    // D-22 m-2: such a put would overwrite an existing item, so the port contract refuses it
    val s = store()
    val a = item("p1", "s1", "v" -> S("one"))
    ok(s.put(Orders, a, NotExists))
    val b = item("p1", "s1", "v" -> S("two"))
    val calls = s.callCount
    val bad = Seq(
      Condition.AttributeNotExists("unusedAttr"),
      Condition.AttributeNotExists("sk"), // the sort key is not the partition key
      Condition.And(Condition.AttributeExists("pk"), Condition.AttributeNotExists("unusedAttr")),
      Condition.And(
        Condition.And(Condition.AttributeEquals("v", S("one")), Condition.AttributeExists("v")),
        Condition.And(NotExists, Condition.AttributeNotExists("v"))
      )
    )
    bad.foreach { c =>
      val e = err(s.put(Orders, b, c))
      assert(e.isInstanceOf[StorageError.InvalidArgument], c.toString)
      assert(e.message.forall(ch => ch >= 0x20 && ch <= 0x7e), e.message)
    }
    assert(s.writeCount == 1 && s.callCount == calls, "refused before any store call")
    assert(ok(s.get(Orders, key("p1", "s1"))).contains(a), "the original must be intact")
    // a table whose partition key is not called pk: its own key name is the allowed one
    ok(s.put(Flat, DynamoItem(Map("id" -> S("i"))), Condition.AttributeNotExists("id")))
    assert(
      err(s.put(Flat, DynamoItem(Map("id" -> S("j"))), Condition.AttributeNotExists("pk")))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(s.items(Flat).size == 1)
    // the rule is in the shared rules, which every adapter must call
    assert(DynamoRules.checkPutCondition(Orders, NotExists, DynamoLimits.Default).isRight)
    assert(DynamoRules.checkPutCondition(Orders, bad.head, DynamoLimits.Default).isLeft)
  }

  test("a refused put names a non-ASCII or control attribute only in escaped ASCII (D-23 nit 3)") {
    val s = store()
    val b = item("p1", "s1", "v" -> S("two"))
    val accent = new String(Character.toChars(0xe9))
    val bell = new String(Character.toChars(0x07))
    val name = "bad" + accent + bell + "attr"
    val e = err(s.put(Orders, b, Condition.AttributeNotExists(name)))
    assert(e.isInstanceOf[StorageError.InvalidArgument])
    assert(e.message.forall(ch => ch >= 0x20 && ch <= 0x7e), e.message)
    assert(!e.message.contains(accent) && !e.message.contains(bell))
    assert(e.message.contains(scholarchain.storage.s3.ObjectStoreRules.show(name)), e.message)
    // the name without the control character reaches the put rule, which escapes it too
    val named = "bad" + accent + "attr"
    val e2 = err(s.put(Orders, b, Condition.AttributeNotExists(named)))
    assert(e2.isInstanceOf[StorageError.InvalidArgument])
    assert(e2.message.forall(ch => ch >= 0x20 && ch <= 0x7e), e2.message)
    assert(!e2.message.contains(accent) && e2.message.contains("bad"), e2.message)
    assert(s.writeCount == 0 && s.callCount == 0)
  }

  test("the put guard refuses a condition kind it does not model (D-23 fail closed)") {
    val samples = Map(
      "AttributeNotExists" -> NotExists,
      "AttributeExists" -> Condition.AttributeExists("v"),
      "AttributeEquals" -> Condition.AttributeEquals("v", S("one")),
      "AttributeAtMost" -> Condition.AttributeAtMost("v", 10),
      "And" -> Condition.And(NotExists, Condition.AttributeExists("v"))
    )
    // the allowlist is the single place that names the modelled kinds, and the samples cover it
    assert(samples.keySet == DynamoRules.putConditionKinds)
    samples.foreach { (kind, c) =>
      assert(
        DynamoRules.checkPutConditionWith(
          Orders,
          c,
          DynamoLimits.Default,
          DynamoRules.putConditionKinds
        )
          .isRight,
        s"positive control for $kind"
      )
      val without = DynamoRules.putConditionKinds - kind
      val e = err(DynamoRules.checkPutConditionWith(Orders, c, DynamoLimits.Default, without))
      assert(e.isInstanceOf[StorageError.InvalidArgument], kind)
      assert(e.message.forall(ch => ch >= 0x20 && ch <= 0x7e), e.message)
      assert(e.message.contains(kind), e.message)
    }
    val one = err(
      DynamoRules.checkPutConditionWith(
        Orders,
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
      err(DynamoRules.checkPutConditionWith(Orders, nested, DynamoLimits.Default, noExists))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    // the public entry point uses the full allowlist
    assert(DynamoRules.checkPutCondition(Orders, nested, DynamoLimits.Default).isRight)
  }

  test("a put with attribute_not_exists on the partition key stays allowed, alone or in And") {
    val s = store()
    val a = item("p1", "s1", "v" -> S("one"))
    assert(ok(s.put(Orders, a, NotExists)) == WriteResult.Applied(a))
    val withAnd = Condition.And(NotExists, Condition.AttributeNotExists("pk"))
    val b = item("p2", "s1")
    assert(ok(s.put(Orders, b, withAnd)) == WriteResult.Applied(b))
    // the guarded replace shape (AttributeAtMost / AttributeEquals) is unaffected
    val replace = Condition.And(
      Condition.AttributeAtMost("v", 10),
      Condition.AttributeEquals("v", n(1))
    )
    assert(ok(s.put(Orders, item("p2", "s1", "v" -> n(2)), replace)).isInstanceOf[
      WriteResult.ConditionFailed
    ])
    // and putIfAbsent never overwrites
    val c = item("p1", "s1", "v" -> S("three"))
    assert(ok(s.putIfAbsent(Orders, c)) == WriteResult.ConditionFailed(Some(a)))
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

  test("concurrent attribute_not_exists puts on one key have exactly one winner") {
    val s = store()
    val results = concurrently(
      (1 to 16).toList.map(i => () => ok(s.put(Orders, item("p", "s", "who" -> n(i)), NotExists)))
    )
    assert(results.count(_.isInstanceOf[WriteResult.Applied]) == 1)
    assert(results.count(_.isInstanceOf[WriteResult.ConditionFailed]) == 15)
    assert(s.writeCount == 1 && s.items(Orders).size == 1)
    val winner = results.collectFirst { case WriteResult.Applied(i) => i }.get
    assert(ok(s.get(Orders, key("p", "s"))).contains(winner))
  }

  test("concurrent version-match updates: exactly one of them wins the same expected version") {
    val s = store()
    ok(s.put(Orders, item("p", "s", "version" -> n(0)), NotExists))
    val results = concurrently(
      (1 to 12).toList.map(i =>
        () =>
          ok(
            s.update(
              Orders,
              key("p", "s"),
              Map("version" -> n(1), "who" -> n(i)),
              Condition.AttributeEquals("version", n(0))
            )
          )
      )
    )
    assert(results.count(_.isInstanceOf[WriteResult.Applied]) == 1)
    assert(s.writeCount == 2)
  }

  // ------------------------------------------------------------------ reads and queries

  test("get of an absent key is None, and a store returns equal items for equal writes") {
    val s = store()
    assert(ok(s.get(Orders, key("p", "s"))).isEmpty)
    val a = DynamoItem(Map("id" -> S("x"), "n" -> N(BigDecimal("1.50"))))
    ok(s.put(Flat, a, Condition.AttributeNotExists("id")))
    assert(ok(s.get(
      Flat,
      ItemKey("x", None)
    )).contains(DynamoItem(Map("id" -> S("x"), "n" -> N(BigDecimal("1.5"))))))
  }

  test("query returns one partition in UTF-8 binary sort order and honours the sort condition") {
    val s = store()
    List("b", "a", "ab", "c").foreach(sk => ok(s.put(Orders, item("p", sk), NotExists)))
    ok(s.put(Orders, item("other", "a"), NotExists))
    val all = ok(s.query(Orders, "p", None, 10, None))
    assert(all.items.map(_.str("sk").get) == Vector("a", "ab", "b", "c"))
    val pre = ok(s.query(Orders, "p", Some(SortCondition.BeginsWith("a")), 10, None))
    assert(pre.items.map(_.str("sk").get) == Vector("a", "ab"))
    val eq = ok(s.query(Orders, "p", Some(SortCondition.Equals("b")), 10, None))
    assert(eq.items.map(_.str("sk").get) == Vector("b"))
    assert(ok(s.query(Orders, "none", None, 10, None)) == QueryPage(Vector.empty, None))
  }

  test("query pages are bounded and paging with lastEvaluatedKey visits every item once") {
    val s = store()
    (1 to 7).foreach(i => ok(s.put(Orders, item("p", f"s$i%02d"), NotExists)))
    val seen = Vector.newBuilder[String]
    var after: Option[ItemKey] = None
    var pages = 0
    var more = true
    while more do
      val page = ok(s.query(Orders, "p", None, 3, after))
      assert(page.items.size <= 3)
      seen ++= page.items.map(_.str("sk").get)
      pages += 1
      after = page.lastEvaluatedKey
      more = after.isDefined
      assert(pages < 10, "paging must end")
    assert(seen.result() == (1 to 7).map(i => f"s$i%02d").toVector)
    assert(pages == 3)
  }

  test("a page also ends at 1 MB: a partition larger than that needs several pages") {
    val s = store()
    val body = S("x" * (100 * 1024))
    (1 to 25).foreach(i => ok(s.put(Orders, item("p", f"s$i%02d", "b" -> body), NotExists)))
    val first = ok(s.query(Orders, "p", None, 1000, None))
    assert(first.items.size < 25 && first.items.size >= 9, s"got ${first.items.size}")
    assert(first.lastEvaluatedKey.isDefined)
    val all = DynamoOps.listPartition(s, Orders, "p", 1000)
    assert(ok(all).size == 25)
  }

  test(
    "query refuses a bad page size, an unknown table, a foreign startAfter and a sort condition on a flat table"
  ) {
    val s = store()
    assert(err(s.query(Orders, "p", None, 0, None)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.query(Orders, "p", None, 1001, None)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.query(TableDef("sc-test-missing", Orders.schema), "p", None, 5, None))
      .isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.query(Orders, "p", None, 5, Some(key("q", "s")))).isInstanceOf[
      StorageError.InvalidArgument
    ])
    assert(err(s.query(Flat, "p", Some(SortCondition.Equals("x")), 5, None)).isInstanceOf[
      StorageError.InvalidArgument
    ])
    assert(err(s.query(Orders, "", None, 5, None)).isInstanceOf[StorageError.InvalidArgument])
  }

  test("a table with the same name but another key schema is refused") {
    val s = store()
    val wrong = TableDef(Orders.name, KeySchema("pk", None))
    assert(err(s.put(wrong, DynamoItem(Map("pk" -> S("a"))), NotExists)).isInstanceOf[
      StorageError.InvalidArgument
    ])
    assert(s.writeCount == 0)
  }

  // ------------------------------------------------------------------ limits and validation

  test("item size limit: 400 KB counts names and values; at the limit is accepted, over is not") {
    val s = store()
    val limit = DynamoLimits.Default.maxItemBytes
    val base = item("p", "s")
    val baseSize = DynamoRules.itemSize(base, DynamoLimits.Default).toOption.get
    val name = "blob"
    val room = limit - baseSize - name.length - 0L
    val exactly = item("p", "s", name -> S("x" * room.toInt))
    assert(DynamoRules.itemSize(exactly, DynamoLimits.Default) == Right(limit.toLong))
    assert(ok(s.put(Orders, exactly, NotExists)).isInstanceOf[WriteResult.Applied])
    val over = item("p", "s2", name -> S("x" * (room.toInt + 1)))
    assert(err(s.put(Orders, over, NotExists)).isInstanceOf[StorageError.TooLarge])
    assert(s.items(Orders).size == 1)
  }

  test("attribute names count toward the item size") {
    val limit = DynamoLimits.Default.maxItemBytes
    val shortName = DynamoItem(Map("pk" -> S("p"), "sk" -> S("s"), "a" -> S("x" * (limit - 10))))
    assert(DynamoRules.itemSize(shortName, DynamoLimits.Default).isRight)
    val longName = DynamoItem(
      Map("pk" -> S("p"), "sk" -> S("s"), ("a" * 200) -> S("x" * (limit - 10)))
    )
    assert(DynamoRules.itemSize(longName, DynamoLimits.Default).toOption.get > limit)
  }

  test("size rules: numbers, booleans, null, lists and maps follow the documented formulas") {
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

  test("key limits: partition key 2048 bytes, sort key 1024 bytes, neither empty") {
    val s = store()
    assert(ok(s.put(
      Orders,
      item("p" * 2048, "s" * 1024),
      NotExists
    )).isInstanceOf[WriteResult.Applied])
    assert(err(s.put(Orders, item("p" * 2049, "s"), NotExists)).isInstanceOf[StorageError.TooLarge])
    assert(err(s.put(Orders, item("p", "s" * 1025), NotExists)).isInstanceOf[StorageError.TooLarge])
    assert(err(s.put(Orders, item("", "s"), NotExists)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.put(Orders, item("p", ""), NotExists)).isInstanceOf[StorageError.InvalidArgument])
    // multi-byte characters count as bytes, not characters
    val twoByte = new String(Character.toChars(0xe9)) * 1025
    assert(err(s.put(Orders, item(twoByte, "s"), NotExists)).isInstanceOf[StorageError.TooLarge])
  }

  test("a missing or non-string key attribute, and a wrong sort key shape, are refused") {
    val s = store()
    assert(err(s.put(Orders, DynamoItem(Map("pk" -> S("p"))), NotExists)).isInstanceOf[
      StorageError.InvalidArgument
    ])
    assert(err(s.put(Orders, DynamoItem(Map("pk" -> n(1), "sk" -> S("s"))), NotExists))
      .isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.get(Orders, ItemKey("p", None))).isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.get(Flat, ItemKey("p", Some("s")))).isInstanceOf[StorageError.InvalidArgument])
  }

  test(
    "attribute names: empty, control characters, over 255 bytes and lone surrogates are refused"
  ) {
    val s = store()
    def put(name: String) = s.put(Orders, item("p", "s", name -> S("v")), NotExists)
    assert(err(put("")).isInstanceOf[StorageError.InvalidArgument])
    assert(err(put("a\nb")).isInstanceOf[StorageError.InvalidArgument])
    assert(err(put("a" * 256)).isInstanceOf[StorageError.TooLarge])
    assert(ok(put("a" * 255)).isInstanceOf[WriteResult.Applied])
    assert(err(put("bad" + new String(Array(0xd800.toChar)))).isInstanceOf[
      StorageError.InvalidArgument
    ])
  }

  test("values: numbers over 38 digits or out of range, nesting over 32, lone surrogates") {
    def put(v: AttrValue) = store().put(Orders, item("p", "s", "v" -> v), NotExists)
    assert(ok(put(N(BigDecimal("1" * 38)))).isInstanceOf[WriteResult.Applied])
    assert(err(put(N(BigDecimal("1" * 39)))).isInstanceOf[StorageError.InvalidArgument])
    assert(err(put(N(BigDecimal("1E+126")))).isInstanceOf[StorageError.InvalidArgument])
    assert(err(put(N(BigDecimal("1E-131")))).isInstanceOf[StorageError.InvalidArgument])
    def nested(depth: Int): AttrValue =
      (1 until depth).foldLeft[AttrValue](L(Vector.empty))((v, _) => L(Vector(v)))
    // the attribute itself is level 1, so a list nested 32 deep is the limit
    assert(DynamoRules.itemSize(DynamoItem(Map("v" -> nested(32))), DynamoLimits.Default).isRight)
    assert(DynamoRules.itemSize(DynamoItem(Map("v" -> nested(33))), DynamoLimits.Default).isLeft)
    assert(err(put(S("x" + new String(Array(0xdc00.toChar))))).isInstanceOf[
      StorageError.InvalidArgument
    ])
    // an empty string is allowed for a non-key attribute
    assert(ok(put(S(""))).isInstanceOf[WriteResult.Applied])
  }

  test("conditions are bounded and compare scalars only") {
    val s = store()
    val many =
      (1 to 301).map(i => Condition.AttributeExists(s"a$i"): Condition).reduce(Condition.And(_, _))
    assert(err(s.put(Orders, item("p", "s"), many)).isInstanceOf[StorageError.TooLarge])
    assert(err(s.put(Orders, item("p", "s"), Condition.AttributeEquals("v", L(Vector.empty))))
      .isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.put(Orders, item("p", "s"), Condition.AttributeExists(""))).isInstanceOf[
      StorageError.InvalidArgument
    ])
  }

  test("table names: 3 to 255 characters of letters, digits, underscore, hyphen and dot") {
    val ok1 = List("abc", "a.b-c_d", "a" * 255)
    ok1.foreach(n => assert(DynamoRules.checkTableName(n).isRight, n))
    List("ab", "a" * 256, "has space", "slash/x", "", null).foreach(n =>
      assert(DynamoRules.checkTableName(n).isLeft, String.valueOf(n))
    )
  }

  // ------------------------------------------------------------------ serialization

  test("an item's content hash ignores attribute order and number scale, and sees any change") {
    val a = DynamoItem(Map(
      "x" -> S("1"),
      "y" -> N(BigDecimal("2.0")),
      "z" -> M(Map("k" -> L(Vector(Bool(true)))))
    ))
    val b = DynamoItem(Map(
      "z" -> M(Map("k" -> L(Vector(Bool(true))))),
      "y" -> N(BigDecimal("2")),
      "x" -> S("1")
    ))
    assert(a.contentHash == b.contentHash)
    assert(a.contentHash.matches("^sha256:[0-9a-f]{64}$"))
    assert(a.contentHash != DynamoItem(a.attributes + ("x" -> S("2"))).contentHash)
    assert(a.contentHash != DynamoItem(a.attributes + ("w" -> NullValue)).contentHash)
    // a string and a number with the same text are different values
    assert(DynamoItem(Map("v" -> S("1"))).contentHash != DynamoItem(Map("v" -> n(1))).contentHash)
  }

  // ------------------------------------------------------------------ fault injection and retry

  test("a transient fault is reported as Transient and is the only retryable error") {
    val s = store()
    s.injectTransientFaults(1)
    val e = err(s.put(Orders, item("p", "s"), NotExists))
    assert(e.isInstanceOf[StorageError.Transient] && e.transient)
    assert(s.items(Orders).isEmpty, "a faulted call must not write")
    assert(ok(s.put(Orders, item("p", "s"), NotExists)).isInstanceOf[WriteResult.Applied])
    val refusal = err(s.put(Orders, item("", "s"), NotExists))
    assert(!refusal.transient)
  }

  test("the retry decorator retries transient faults within its bound and counts them") {
    val s = store()
    val r = new RetryingDynamoStore(s, RetryPolicy.NoWait)
    s.injectTransientFaults(3)
    assert(ok(r.put(Orders, item("p", "s"), NotExists)).isInstanceOf[WriteResult.Applied])
    assert(r.retries == 3 && r.exhaustedCalls == 0)
    assert(s.callCount == 4)
  }

  test("the retry decorator stops at maxAttempts and returns the Transient error") {
    val s = store()
    val r = new RetryingDynamoStore(s, RetryPolicy.NoWait)
    s.injectTransientFaults(100)
    val e = err(r.get(Orders, key("p", "s")))
    assert(e.isInstanceOf[StorageError.Transient])
    assert(s.callCount == RetryPolicy.NoWait.maxAttempts)
    assert(r.retries == RetryPolicy.NoWait.maxAttempts - 1 && r.exhaustedCalls == 1)
  }

  test("the retry decorator never retries a refusal or a failed condition") {
    val s = store()
    val r = new RetryingDynamoStore(s, RetryPolicy.NoWait)
    ok(r.put(Orders, item("p", "s"), NotExists))
    val before = s.callCount
    assert(ok(r.put(Orders, item("p", "s"), NotExists)).isInstanceOf[WriteResult.ConditionFailed])
    assert(err(r.put(Orders, item("", "s"), NotExists)).isInstanceOf[StorageError.InvalidArgument])
    assert(s.callCount == before + 1, "only the failed condition reached the store, once")
    assert(r.retries == 0)
  }

  test("retry delays double up to the cap and the policy is bounded") {
    val p = RetryPolicy(5, 50L, 150L, _ => ())
    assert((1 to 4).map(p.delayBefore) == Seq(50L, 100L, 150L, 150L))
    intercept[IllegalArgumentException](RetryPolicy(0, 1L, 1L, _ => ()))
    intercept[IllegalArgumentException](RetryPolicy(11, 1L, 1L, _ => ()))
    intercept[IllegalArgumentException](RetryPolicy(3, 10L, 5L, _ => ()))
  }

  // ------------------------------------------------------------------ no delete, deletion plan

  test("the port has no delete, remove, truncate or unconditional put") {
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

  test("a deletion plan lists keys before and after, needs approval, and deletes nothing") {
    val s = store()
    List("a", "b", "c").foreach(sk =>
      ok(s.put(Orders, item("p", sk, "keep" -> Bool(sk != "b")), NotExists))
    )
    val plan = ok(DynamoOps.planDeletion(
      s,
      Orders,
      "p",
      100,
      i => i.attributes.get("keep").contains(Bool(false))
    ))
    assert(plan.requiresHumanApproval)
    assert(plan.before.map(_.sort.get) == Vector("a", "b", "c"))
    assert(plan.deletions.map(_.sort.get) == Vector("b"))
    assert(plan.expectedAfter.map(_.sort.get) == Vector("a", "c"))
    assert(s.items(Orders).size == 3, "planning must not delete")
    assert(plan.toJson("requiresHumanApproval").bool)
    assert(err(DynamoOps.planDeletion(
      s,
      Orders,
      "p",
      2,
      _ => true
    )).isInstanceOf[StorageError.TooLarge])
  }
