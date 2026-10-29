package scholarchain.storage.dynamodb

import scholarchain.core.ids.CanonicalOrder
import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectStoreRules

/** In-memory fake of the [[DynamoStore]] port, for tests and for later storage sub-steps.
  *
  * It enforces the same argument rules and limits as a real adapter ([[DynamoRules]]) and the same
  * semantics:
  *   - a write checks its condition and applies the change as one step under a lock, so concurrent
  *     conditional writes on one key have exactly one winner;
  *   - a failed condition changes nothing and returns the item as it was;
  *   - `update` never creates an item;
  *   - a query returns one partition in UTF-8 binary sort-key order, ends a page at the requested
  *     size or at 1 MB, and returns a `lastEvaluatedKey` whenever it stopped for either reason,
  *     even when nothing is left (DynamoDB does the same).
  *
  * Test hooks (not part of the port): [[writeCount]] counts writes that were applied, [[callCount]]
  * counts port calls that reached the store, [[injectTransientFaults]] makes the next calls fail
  * with `StorageError.Transient` before they act, and [[injectLostAcknowledgements]] makes the next
  * applied writes fail with `Transient` after they took effect.
  *
  * @param tables
  *   the tables that exist; a call naming another table, or a known table with a different key
  *   schema, is refused (DynamoDB answers `ResourceNotFoundException` or `ValidationException`)
  */
open class InMemoryDynamoStore(
    tables: Set[TableDef],
    final val limits: DynamoLimits = DynamoLimits.Default
) extends DynamoStore:

  private val lock = new Object
  private val data =
    scala.collection.mutable.Map.empty[String, scala.collection.mutable.Map[ItemKey, DynamoItem]]
  private var writes = 0
  private var calls = 0
  private var faults = 0
  private var lostAcks = 0

  final def writeCount: Int = lock.synchronized(writes)
  final def callCount: Int = lock.synchronized(calls)

  /** The next `n` port calls fail with a transient error. */
  final def injectTransientFaults(n: Int): Unit = lock.synchronized { faults = n }

  /** The next `n` writes that are applied report a transient error instead of their result: the
    * write took effect but the acknowledgement is lost (DynamoDB documents that a 5xx on a write
    * may have applied it). Writes that are refused or whose condition fails are not affected.
    */
  final def injectLostAcknowledgements(n: Int): Unit = lock.synchronized { lostAcks = n }

  /** The one hook the fake offers to a subclass (D-23): removal only. It checks the table and the
    * key like a port call, then, under the store lock, removes the single item only if it exists
    * and `pred` holds for it. It returns whether it removed. It never exposes the rows and cannot
    * insert or update. The test-scope `TtlFakeStore` uses it to simulate DynamoDB's TTL deletion.
    * Never wire a subclass into a runtime service.
    */
  protected final def expireIf(table: TableDef, key: ItemKey)(
      pred: DynamoItem => Boolean
  ): Boolean =
    val checked =
      for
        _ <- DynamoRules.checkTable(table, limits)
        _ <- DynamoRules.checkKey(table, key, limits)
        _ <- tableExists(table)
      yield ()
    checked.isRight && lock.synchronized {
      data.get(table.name).exists { rows =>
        rows.get(key).exists(item => pred(item) && rows.remove(key).isDefined)
      }
    }

  private def acknowledged(result: WriteResult): Either[StorageError, WriteResult] =
    if lostAcks > 0 then
      lostAcks -= 1
      Left(StorageError.Transient("acknowledgement lost after the write was applied"))
    else Right(result)

  /** Every item of a table in key order (test inspection only; not a port call). */
  final def items(table: TableDef): Vector[DynamoItem] = lock.synchronized {
    data
      .get(table.name)
      .map(_.toVector.sortWith((a, b) => keyOrder(a._1, b._1)).map(_._2))
      .getOrElse(Vector.empty)
  }

  private def keyOrder(a: ItemKey, b: ItemKey): Boolean =
    val c = CanonicalOrder.compare(a.partition, b.partition)
    if c != 0 then c < 0
    else CanonicalOrder.compare(a.sort.getOrElse(""), b.sort.getOrElse("")) < 0

  private def fault(): Option[StorageError] =
    calls += 1
    if faults > 0 then
      faults -= 1
      Some(StorageError.Transient("injected transient fault"))
    else None

  private def tableExists(table: TableDef): Either[StorageError, Unit] =
    tables.find(_.name == table.name) match
      case None =>
        Left(StorageError.InvalidArgument(s"no such table ${ObjectStoreRules.show(table.name)}"))
      case Some(t) if t.schema != table.schema =>
        Left(
          StorageError.InvalidArgument(
            s"table ${ObjectStoreRules.show(table.name)} has a different key schema"
          )
        )
      case Some(_) => Right(())

  private def rowsOf(table: TableDef) =
    data.getOrElseUpdate(table.name, scala.collection.mutable.Map.empty)

  final def put(
      table: TableDef,
      item: DynamoItem,
      condition: Condition
  ): Either[StorageError, WriteResult] =
    for
      key <- DynamoRules.checkItem(table, item, limits)
      _ <- DynamoRules.checkPutCondition(table, condition, limits)
      _ <- tableExists(table)
      out <- lock.synchronized {
        fault().toLeft(()).flatMap { _ =>
          val rows = rowsOf(table)
          val existing = rows.get(key)
          if condition.evaluate(existing) then
            rows(key) = item
            writes += 1
            acknowledged(WriteResult.Applied(item))
          else Right(WriteResult.ConditionFailed(existing))
        }
      }
    yield out

  final def get(table: TableDef, key: ItemKey): Either[StorageError, Option[DynamoItem]] =
    for
      _ <- DynamoRules.checkTable(table, limits)
      _ <- DynamoRules.checkKey(table, key, limits)
      _ <- tableExists(table)
      out <- lock.synchronized { fault().toLeft(rowsOf(table).get(key)) }
    yield out

  final def update(
      table: TableDef,
      key: ItemKey,
      set: Map[String, AttrValue],
      condition: Condition
  ): Either[StorageError, WriteResult] =
    for
      _ <- DynamoRules.checkTable(table, limits)
      _ <- DynamoRules.checkKey(table, key, limits)
      _ <- DynamoRules.checkCondition(condition, limits)
      _ <- Either.cond(
        set != null && set.nonEmpty,
        (),
        StorageError.InvalidArgument("an update must set at least one attribute")
      )
      keyNames = Set(table.schema.partitionKey) ++ table.schema.sortKey
      _ <- Either.cond(
        !set.keys.exists(keyNames.contains),
        (),
        StorageError.InvalidArgument("an update cannot change a key attribute")
      )
      // Names and values in `set` are validated before the condition, as DynamoDB does: a
      // validation error wins over a failed condition (D-21 n1).
      _ <- DynamoRules.itemSize(DynamoItem(set), limits)
      _ <- tableExists(table)
      out <- lock.synchronized {
        fault().toLeft(()).flatMap { _ =>
          val rows = rowsOf(table)
          val existing = rows.get(key)
          val merged = existing.map(e => DynamoItem(e.attributes ++ set))
          // The merged item is validated (size included) before the condition is evaluated and
          // before it replaces the old one: a rejected update leaves the stored item untouched.
          merged.fold[Either[StorageError, Unit]](Right(()))(m =>
            DynamoRules.checkItem(table, m, limits).map(_ => ())
          ).flatMap { _ =>
            val effective =
              Condition.And(Condition.AttributeExists(table.schema.partitionKey), condition)
            if !effective.evaluate(existing) then Right(WriteResult.ConditionFailed(existing))
            else
              val m = merged.get
              rows(key) = m
              writes += 1
              acknowledged(WriteResult.Applied(m))
          }
        }
      }
    yield out

  final def query(
      table: TableDef,
      partition: String,
      sort: Option[SortCondition],
      pageSize: Int,
      startAfter: Option[ItemKey]
  ): Either[StorageError, QueryPage] =
    for
      _ <- DynamoRules.checkTable(table, limits)
      _ <- DynamoRules.checkKeyValue("partition", partition, limits.maxPartitionKeyBytes)
      _ <- DynamoRules.checkPageSize(pageSize, limits)
      _ <- Either.cond(
        sort.isEmpty || table.schema.sortKey.isDefined,
        (),
        StorageError.InvalidArgument("the table has no sort key to restrict")
      )
      _ <- startAfter.fold[Either[StorageError, Unit]](Right(()))(k =>
        DynamoRules.checkKey(table, k, limits).flatMap(_ =>
          Either.cond(
            k.partition == partition,
            (),
            StorageError.InvalidArgument("startAfter belongs to another partition")
          )
        )
      )
      _ <- tableExists(table)
      out <- lock.synchronized {
        fault().toLeft(()).flatMap { _ =>
          val inPartition = rowsOf(table).toVector
            .collect { case (k, v) if k.partition == partition => (k, v) }
            .filter((k, _) => sort.forall(c => k.sort.exists(c.matches)))
            .sortWith((a, b) => keyOrder(a._1, b._1))
          val rest = startAfter.fold(inPartition)(after =>
            inPartition.dropWhile((k, _) =>
              CanonicalOrder.compare(k.sort.getOrElse(""), after.sort.getOrElse("")) <= 0
            )
          )
          takePage(rest, pageSize)
        }
      }
    yield out

  private def takePage(
      rest: Vector[(ItemKey, DynamoItem)],
      pageSize: Int
  ): Either[StorageError, QueryPage] =
    var taken = Vector.empty[(ItemKey, DynamoItem)]
    var bytes = 0L
    var cutBySize = false
    var failure: Option[StorageError] = None
    val it = rest.iterator
    while failure.isEmpty && !cutBySize && taken.size < pageSize && it.hasNext do
      val next = it.next()
      DynamoRules.itemSize(next._2, limits) match
        case Left(e) => failure = Some(e)
        case Right(size) =>
          if taken.nonEmpty && bytes + size > limits.maxQueryPageBytes then cutBySize = true
          else
            taken = taken :+ next
            bytes += size
    failure match
      case Some(e) => Left(e)
      case None =>
        val token =
          if taken.size == pageSize || cutBySize then taken.lastOption.map(_._1) else None
        Right(QueryPage(taken.map(_._2), token))
