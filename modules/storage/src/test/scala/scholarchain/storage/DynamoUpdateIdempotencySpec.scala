package scholarchain.storage

import java.util.concurrent.{Callable, CountDownLatch, Executors}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.dynamodb.*
import scholarchain.storage.dynamodb.AttrValue.*

/** S2a gap 4 (D-18 item 1): a conditional or version-match `update` is idempotent under retry after
  * a lost acknowledgement, and a genuinely conflicting update is still refused.
  */
class DynamoUpdateIdempotencySpec extends AnyFunSuite:

  private val Orders = TableDef("sc-test-orders", KeySchema("pk", Some("sk")))
  private val K = ItemKey("p", Some("s"))
  private val Version0 = Condition.AttributeEquals("version", AttrValue.n(0))

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def seeded() =
    val s = new InMemoryDynamoStore(Set(Orders))
    ok(
      s.put(
        Orders,
        DynamoItem(Map("pk" -> S("p"), "sk" -> S("s"), "version" -> AttrValue.n(0))),
        Condition.AttributeNotExists("pk")
      )
    )
    s

  private def stored(s: InMemoryDynamoStore) = ok(s.get(Orders, K)).get

  test("lost acknowledgement: the retry of the caller's own update is recognised, not doubled") {
    val s = seeded()
    val r = new RetryingDynamoStore(s, RetryPolicy.NoWait)
    s.injectLostAcknowledgements(1)
    val set = Map("version" -> AttrValue.n(1), "who" -> S("A"))
    val result = ok(r.update(Orders, K, set, Version0))
    assert(result.isInstanceOf[WriteResult.Applied], s"expected success, got $result")
    assert(r.retries == 1 && r.recognisedWrites == 1)
    assert(s.writeCount == 2, "the seed and exactly one update: the update was not applied twice")
    assert(stored(s).num("version").contains(BigDecimal(1)) && stored(s).str("who").contains("A"))
    assert(result == WriteResult.Applied(stored(s)))
  }

  test(
    "a conflicting update after a transient fault is still ConditionFailed and changes nothing"
  ) {
    val s = seeded()
    // another writer got there first with different values
    ok(s.update(Orders, K, Map("version" -> AttrValue.n(1), "who" -> S("B")), Version0))
    val r = new RetryingDynamoStore(s, RetryPolicy.NoWait)
    s.injectTransientFaults(1)
    val result =
      ok(r.update(Orders, K, Map("version" -> AttrValue.n(1), "who" -> S("A")), Version0))
    result match
      case WriteResult.ConditionFailed(Some(existing)) => assert(existing.str("who").contains("B"))
      case other => fail(s"a real conflict must not be accepted: $other")
    assert(r.retries == 1 && r.recognisedWrites == 0)
    assert(stored(s).str("who").contains("B"), "the other writer's state is intact")
    assert(s.writeCount == 2)
  }

  test("a distinct write token tells two writers with the same state values apart") {
    val s = seeded()
    ok(
      s.update(
        Orders,
        K,
        Map("version" -> AttrValue.n(1), "token" -> S("writer-B")),
        Version0
      )
    )
    val r = new RetryingDynamoStore(s, RetryPolicy.NoWait)
    s.injectTransientFaults(1)
    val mine = Map("version" -> AttrValue.n(1), "token" -> S("writer-A"))
    assert(ok(r.update(Orders, K, mine, Version0)).isInstanceOf[WriteResult.ConditionFailed])
    assert(r.recognisedWrites == 0)
  }

  test("a first attempt is never recognised: a stale writer is a conflict, not a retry") {
    val s = seeded()
    ok(s.update(Orders, K, Map("version" -> AttrValue.n(1)), Version0))
    val r = new RetryingDynamoStore(s, RetryPolicy.NoWait)
    // the stored state already equals the wanted values, but no earlier attempt of this call failed
    val result = ok(r.update(Orders, K, Map("version" -> AttrValue.n(1)), Version0))
    assert(result.isInstanceOf[WriteResult.ConditionFailed])
    assert(r.retries == 0 && r.recognisedWrites == 0)
  }

  test("an update of a missing item is never recognised") {
    val s = new InMemoryDynamoStore(Set(Orders))
    val r = new RetryingDynamoStore(s, RetryPolicy.NoWait)
    s.injectTransientFaults(1)
    val result = ok(r.update(Orders, K, Map("version" -> AttrValue.n(1)), Version0))
    assert(result == WriteResult.ConditionFailed(None))
    assert(r.recognisedWrites == 0 && s.writeCount == 0)
  }

  test("lost acknowledgements are injected only into writes that were applied") {
    val s = seeded()
    s.injectLostAcknowledgements(1)
    val refused = ok(s.update(
      Orders,
      K,
      Map("version" -> AttrValue.n(9)),
      Condition.AttributeEquals("version", AttrValue.n(5))
    ))
    assert(
      refused.isInstanceOf[WriteResult.ConditionFailed],
      "a failed condition has nothing to acknowledge"
    )
    val lost = s.update(Orders, K, Map("version" -> AttrValue.n(1)), Version0)
    assert(lost.left.exists(_.transient))
    assert(stored(s).num("version").contains(BigDecimal(1)), "the write took effect")
  }

  test("a lost acknowledgement that outlasts the retry bound is reported, and the write stands") {
    val s = seeded()
    s.injectLostAcknowledgements(1)
    // attempt 1 applies and loses the ack; attempt 2 is a transient fault; the bound (2) is reached
    val failing = new DynamoStore:
      private var n = 0
      def limits = s.limits
      def get(t: TableDef, k: ItemKey) = s.get(t, k)
      def put(t: TableDef, i: DynamoItem, c: Condition) = s.put(t, i, c)
      def query(t: TableDef, p: String, so: Option[SortCondition], z: Int, a: Option[ItemKey]) =
        s.query(t, p, so, z, a)
      def update(t: TableDef, k: ItemKey, set: Map[String, AttrValue], c: Condition) =
        n += 1
        if n == 1 then s.update(t, k, set, c) else Left(StorageError.Transient("down"))
    val rr = new RetryingDynamoStore(failing, RetryPolicy(2, 0L, 0L, _ => ()))
    val e = rr.update(Orders, K, Map("version" -> AttrValue.n(1)), Version0)
    assert(e.isLeft && e.left.exists(_.transient))
    assert(rr.exhaustedCalls == 1 && rr.recognisedWrites == 0)
    assert(rr.retries == 1)
    assert(stored(s).num("version").contains(BigDecimal(1)))
    // a later, fresh call that lost nothing recognises nothing and reports the truth
    assert(ok(new RetryingDynamoStore(s, RetryPolicy.NoWait).update(
      Orders,
      K,
      Map("version" -> AttrValue.n(1)),
      Version0
    )).isInstanceOf[WriteResult.ConditionFailed])
  }

  test("put keeps its caller-judged idempotency: the retry sees its own item in ConditionFailed") {
    val s = new InMemoryDynamoStore(Set(Orders))
    val r = new RetryingDynamoStore(s, RetryPolicy.NoWait)
    val item = DynamoItem(Map("pk" -> S("p"), "sk" -> S("s"), "v" -> S("x")))
    s.injectLostAcknowledgements(1)
    val result = ok(r.put(Orders, item, Condition.AttributeNotExists("pk")))
    assert(
      result == WriteResult.ConditionFailed(Some(item)),
      "the loader compares and says Unchanged"
    )
    assert(r.recognisedWrites == 0 && s.writeCount == 1)
  }

  test("concurrent updaters with a lost acknowledgement: exactly one winner, no double apply") {
    val s = seeded()
    val r = new RetryingDynamoStore(s, RetryPolicy.NoWait)
    s.injectLostAcknowledgements(1)
    val n = 12
    val pool = Executors.newFixedThreadPool(n)
    val start = new CountDownLatch(1)
    try
      val futures = (1 to n).map(i =>
        pool.submit(new Callable[Either[StorageError, WriteResult]]:
          def call() =
            start.await()
            r.update(
              Orders,
              K,
              Map("version" -> AttrValue.n(1), "who" -> AttrValue.n(i)),
              Version0
            ))
      )
      start.countDown()
      val results = futures.map(f => ok(f.get())).toVector
      assert(results.count(_.isInstanceOf[WriteResult.Applied]) == 1, results.toString)
      assert(results.count(_.isInstanceOf[WriteResult.ConditionFailed]) == n - 1)
      assert(s.writeCount == 2, "the seed and one update")
      val winner = results.collectFirst { case WriteResult.Applied(i) => i }.get
      assert(stored(s) == winner)
      assert(r.recognisedWrites == 1, "the winner's lost acknowledgement was recognised")
    finally pool.shutdownNow()
  }
