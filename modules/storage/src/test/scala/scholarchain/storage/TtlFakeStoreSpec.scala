package scholarchain.storage

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.dynamodb.*
import scholarchain.storage.dynamodb.AttrValue.*

/** The removal-only `expireIf` hook (D-23), exercised through the test-scope `TtlFakeStore`. */
class TtlFakeStoreSpec extends AnyFunSuite:

  private val Orders = TableDef("sc-test-orders", KeySchema("pk", Some("sk")))
  private val Unknown = TableDef("sc-test-unknown", KeySchema("pk", Some("sk")))
  private val OtherSchema = TableDef("sc-test-orders", KeySchema("id", None))

  private def n(v: Long): AttrValue = N(BigDecimal(v))

  private def live(pk: String, expires: Option[AttrValue]) =
    DynamoItem(Map("pk" -> S(pk), "sk" -> S("s")) ++ expires.map("expiresAt" -> _))

  private def written(items: DynamoItem*): TtlFakeStore =
    val s = new TtlFakeStore(Set(Orders))
    items.foreach(i =>
      s.put(Orders, i, Condition.AttributeNotExists("pk")).fold(e => fail(e.message), identity)
    )
    s

  private def key(pk: String) = ItemKey(pk, Some("s"))

  test("a live item survives and an expired item is removed") {
    val s = written(live("a", Some(n(100))), live("b", Some(n(200))))
    assert(!s.simulateTtlDeletion(Orders, key("a"), 99))
    assert(s.items(Orders).size == 2)
    assert(s.simulateTtlDeletion(Orders, key("a"), 100))
    assert(s.items(Orders).map(_.attributes("pk")) == Vector(S("b")))
    assert(!s.simulateTtlDeletion(Orders, key("a"), 1000), "already gone")
  }

  test("an item without a Number expiresAt is never removed") {
    val s = written(live("none", None), live("text", Some(S("1"))))
    assert(!s.simulateTtlDeletion(Orders, key("none"), Long.MaxValue))
    assert(!s.simulateTtlDeletion(Orders, key("text"), Long.MaxValue))
    assert(s.items(Orders).size == 2)
  }

  test("expireIf on an unknown table or another key schema creates no state and removes nothing") {
    val s = written(live("a", Some(n(1))))
    val calls = s.callCount
    val writes = s.writeCount
    assert(!s.simulateTtlDeletion(Unknown, key("a"), 1000))
    assert(!s.simulateTtlDeletion(OtherSchema, ItemKey("a", None), 1000))
    assert(s.items(Unknown).isEmpty, "no phantom table")
    assert(s.items(OtherSchema).size == 1, "the real table is untouched")
    assert(s.callCount == calls && s.writeCount == writes)
    // a malformed key is refused the same way
    assert(!s.simulateTtlDeletion(Orders, ItemKey("a", None), 1000))
    assert(s.items(Orders).size == 1)
  }
