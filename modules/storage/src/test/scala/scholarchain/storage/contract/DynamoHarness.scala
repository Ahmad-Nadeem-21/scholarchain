package scholarchain.storage.contract

import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.*

/** What [[DynamoStoreContract]] needs from a store under test: the port, two tables, and a unique
  * key namespace. Optional abilities (counters, fault injection) are declared as [[Capability]]
  * values by the suite instantiation and are only used by cases that need them.
  *
  * Table shapes are part of the harness contract: `orders` has the string keys `pk` and `sk`,
  * `flat` has the string key `id` only.
  */
trait DynamoHarness:
  /** The store under test. */
  def store: DynamoStore

  /** Table with partition key `pk` and sort key `sk`. */
  def orders: TableDef

  /** Table with partition key `id` and no sort key. */
  def flat: TableDef

  /** A prefix that is unique to this harness instance. A live harness returns a fresh run and case
    * identifier here, so cases never touch each other's items; the fake returns an empty string.
    * Every partition key the suite writes starts with it.
    */
  def prefix: String = ""

  /** Applied writes seen by the store ([[Capability.Counters]]). */
  def writeCount: Int = throw new UnsupportedOperationException("writeCount")

  /** Port calls that reached the store ([[Capability.Counters]]). */
  def callCount: Int = throw new UnsupportedOperationException("callCount")

  /** Makes the next `n` port calls fail with `StorageError.Transient` before they act
    * ([[Capability.FaultInjection]]).
    */
  def injectTransientFaults(n: Int): Unit =
    throw new UnsupportedOperationException("injectTransientFaults")

  /** Releases what the harness holds (connections, a client). It never deletes stored data. */
  def cleanup(): Unit = ()

/** The in-memory fake as a harness. All capabilities. */
final class InMemoryDynamoHarness extends DynamoHarness:
  val orders: TableDef = TableDef("sc-test-orders", KeySchema("pk", Some("sk")))
  val flat: TableDef = TableDef("sc-test-flat", KeySchema("id", None))
  private val fake = new InMemoryDynamoStore(Set(orders, flat))

  def store: DynamoStore = fake
  override def writeCount: Int = fake.writeCount
  override def callCount: Int = fake.callCount
  override def injectTransientFaults(n: Int): Unit = fake.injectTransientFaults(n)

/** Test decorators that simulate what a network does to an `update`, around any store (so a live
  * adapter can be put through them too): the first `n` updates are answered with a transient error
  * either after they were applied (a lost acknowledgement) or before they act.
  */
final class FlakyUpdateStore(inner: DynamoStore, n: Int, afterApply: Boolean) extends DynamoStore:
  private var left = n
  private val lock = new Object

  def limits: DynamoLimits = inner.limits
  def put(t: TableDef, i: DynamoItem, c: Condition): Either[StorageError, WriteResult] =
    inner.put(t, i, c)
  def get(t: TableDef, k: ItemKey): Either[StorageError, Option[DynamoItem]] = inner.get(t, k)
  def query(
      t: TableDef,
      p: String,
      so: Option[SortCondition],
      z: Int,
      a: Option[ItemKey]
  ): Either[StorageError, QueryPage] = inner.query(t, p, so, z, a)

  def update(
      t: TableDef,
      k: ItemKey,
      set: Map[String, AttrValue],
      c: Condition
  ): Either[StorageError, WriteResult] =
    val flaky = lock.synchronized {
      if left > 0 then
        left -= 1
        true
      else false
    }
    if !flaky then inner.update(t, k, set, c)
    else if afterApply then
      inner.update(t, k, set, c) match
        case Right(_: WriteResult.Applied) => Left(StorageError.Transient("acknowledgement lost"))
        case other => other
    else Left(StorageError.Transient("service unavailable"))
