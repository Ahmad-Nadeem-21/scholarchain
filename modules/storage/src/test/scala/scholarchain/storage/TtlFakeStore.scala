package scholarchain.storage

import scholarchain.storage.dynamodb.*

/** Test scope only (D-22 n-2). The fake store with a way to simulate DynamoDB's TTL deletion of one
  * item. The module's main code has no removal method at all; this subclass uses the fake's
  * protected removal-only `expireIf` hook, which is not reachable from outside a subclass.
  */
final class TtlFakeStore(
    tables: Set[TableDef],
    limits: DynamoLimits = DynamoLimits.Default
) extends InMemoryDynamoStore(tables, limits):

  /** Removes the item only when its Number attribute `expiresAt` exists and is `<= now`, as TTL
    * does; a live item (or one without the attribute) is left alone. Returns whether an item was
    * removed.
    */
  def simulateTtlDeletion(table: TableDef, key: ItemKey, now: Long): Boolean =
    expireIf(table, key)(_.attributes.get("expiresAt").exists {
      case AttrValue.N(n) => n <= BigDecimal(now)
      case _ => false
    })
