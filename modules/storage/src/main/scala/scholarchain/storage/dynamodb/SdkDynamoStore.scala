package scholarchain.storage.dynamodb

import java.time.Duration

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.{
  ConditionalCheckFailedException,
  TransactionCanceledException
}

import scholarchain.core.config.AwsSettings
import scholarchain.storage.StorageError

/** The real [[DynamoStore]]: DynamoDB through the AWS SDK for Java v2. It passes the same
  * `DynamoStoreContract` as the in-memory fake.
  *
  * What it does on top of the wire ([[DynamoWire]]):
  *   - the same argument validation as the fake ([[DynamoRules]]), before any call, so a refused
  *     request costs nothing and the same inputs are refused with the same error class;
  *   - conditions and updates as expressions with placeholders only ([[DynamoTranslation]]);
  *   - `ReturnValuesOnConditionCheckFailure=ALL_OLD` on every conditional write, so a failed
  *     condition returns the item as it was (lost-acknowledgement recognition, D-21 n2);
  *   - `attribute_exists(<partition key>)` added to every update, so an update never creates an
  *     item;
  *   - strongly consistent reads;
  *   - SDK exceptions mapped to [[StorageError]] without echoing item content ([[DynamoErrors]]);
  *   - [[AtomicPairWrite]] with `TransactWriteItems` (2 puts, `attribute_not_exists`, ALL_OLD, a
  *     deterministic client request token).
  *
  * Retries. This class makes exactly ONE wire attempt per port call (the SDK client is built with
  * `doNotRetry`, [[DynamoAdapters.fromConfig]]). The only retry layer is the port-level
  * [[RetryingDynamoStore]] (at most `RetryPolicy.maxAttempts` attempts, default 4), which also
  * records retry counts and recognises a lost acknowledgement. A caller must not stack another
  * retry on the same call, or the attempts multiply (3 x 4); the SDK's own retries are off for that
  * reason.
  *
  * Deleting is impossible by construction: the [[DynamoWire]] has no delete, scan, batch or
  * table-management call.
  */
final class SdkDynamoStore(
    wire: DynamoWire,
    final val limits: DynamoLimits = DynamoLimits.Default,
    onClose: () => Unit = () => ()
) extends DynamoStore
    with AtomicPairWrite:

  /** Releases the HTTP resources of the client this store was built with. */
  def close(): Unit = onClose()

  final def put(
      table: TableDef,
      item: DynamoItem,
      condition: Condition
  ): Either[StorageError, WriteResult] =
    for
      _ <- DynamoRules.checkItem(table, item, limits)
      _ <- DynamoRules.checkPutCondition(table, condition, limits)
      out <- onWire("PutItem", table) {
        try
          wire.putItem(DynamoTranslation.putRequest(table, item, condition))
          Right(WriteResult.Applied(item))
        catch
          case e: ConditionalCheckFailedException =>
            DynamoErrors.conditionFailedItem(e).map(WriteResult.ConditionFailed(_))
      }
    yield out

  final def get(table: TableDef, key: ItemKey): Either[StorageError, Option[DynamoItem]] =
    for
      _ <- DynamoRules.checkTable(table, limits)
      _ <- DynamoRules.checkKey(table, key, limits)
      out <- onWire("GetItem", table) {
        val r = wire.getItem(DynamoTranslation.getRequest(table, key))
        if r.hasItem && !r.item().isEmpty then
          DynamoTranslation.itemFromSdk(r.item()).map(Some(_))
        else Right(None)
      }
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
      // The set is validated before the call, as the fake does and as DynamoDB does for the parts it
      // can see (D-21 n1). The merged item is only known to the service; its size error is mapped
      // by DynamoErrors (the live run settles the order against the condition, D-22 Q-A).
      _ <- DynamoRules.itemSize(DynamoItem(set), limits)
      out <- onWire("UpdateItem", table) {
        try
          val r = wire.updateItem(DynamoTranslation.updateRequest(table, key, set, condition))
          if r.hasAttributes && !r.attributes().isEmpty then
            DynamoTranslation.itemFromSdk(r.attributes()).map(WriteResult.Applied(_))
          else
            Left(StorageError.IntegrityFailure("dynamodb UpdateItem returned no item (ALL_NEW)"))
        catch
          case e: ConditionalCheckFailedException =>
            DynamoErrors.conditionFailedItem(e).map(WriteResult.ConditionFailed(_))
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
        DynamoRules
          .checkKey(table, k, limits)
          .flatMap(_ =>
            Either.cond(
              k.partition == partition,
              (),
              StorageError.InvalidArgument("startAfter belongs to another partition")
            )
          )
      )
      out <- onWire("Query", table) {
        val r =
          wire.query(DynamoTranslation.queryRequest(table, partition, sort, pageSize, startAfter))
        for
          items <- r.items().asScala.toVector.foldLeft[Either[StorageError, Vector[DynamoItem]]](
            Right(Vector.empty)
          )((acc, i) => acc.flatMap(v => DynamoTranslation.itemFromSdk(i).map(v :+ _)))
          token <-
            if r.hasLastEvaluatedKey && !r.lastEvaluatedKey().isEmpty then
              DynamoTranslation.keyFromSdk(table.schema, r.lastEvaluatedKey()).map(Some(_))
            else Right(None)
        yield QueryPage(items, token)
      }
    yield out

  final def putPairIfAbsent(
      table: TableDef,
      first: DynamoItem,
      second: DynamoItem
  ): Either[StorageError, Boolean] =
    val items = Vector(first, second)
    for
      _ <- DynamoTranslation.checkTransactBounds(table, items, limits)
      out <- onWire("TransactWriteItems", table) {
        try
          wire.transactWriteItems(DynamoTranslation.transactPutIfAbsentRequest(table, items))
          Right(true)
        catch
          case e: TransactionCanceledException =>
            DynamoErrors.transactionCancelled("TransactWriteItems", table, e)
      }
    yield out

  /** One wire attempt; any exception the body does not handle itself becomes a typed error. */
  private def onWire[A](op: String, table: TableDef)(
      body: => Either[StorageError, A]
  ): Either[StorageError, A] =
    try body
    catch case NonFatal(e) => Left(DynamoErrors.fromThrowable(op, table, e))

/** Builds the real DynamoDB adapter from configuration. Nothing here reads a secret or makes a
  * call: the SDK resolves credentials lazily, on the first call, through its default provider chain
  * (ECS task role, environment, profile). No key is accepted or stored.
  *
  * Inputs, all from core configuration or the environment (integration contract section 5), none
  * hardcoded:
  *   - the Region: `aws.region` (`SCHOLARCHAIN_AWS_REGION`), via [[AwsSettings]];
  *   - the per-call timeout: the caller passes a configured value (`services.request_timeout_ms`
  *     for a service, `runtime.stage_timeout_ms` or a loader setting elsewhere), bounded here to
  *     [[MinCallTimeoutMs]] .. [[MaxCallTimeoutMs]] (the range of `services.request_timeout_ms`);
  *   - table names: from [[LedgerLayout]] (`stores.dynamodb_table_prefix`, environment, scope), not
  *     from this class.
  *
  * There is NO endpoint override: core configuration has no DynamoDB endpoint key, so none is
  * offered (a local emulator test builds a [[DynamoWire]] itself).
  */
object DynamoAdapters:
  val MinCallTimeoutMs: Int = 100
  val MaxCallTimeoutMs: Int = 600000

  /** The client options: one wire attempt (`doNotRetry`; the port policy owns retries) and one
    * timeout covering the call and each attempt (they are the same, there being one attempt).
    */
  def clientOverride(callTimeoutMs: Int): ClientOverrideConfiguration =
    val timeout = Duration.ofMillis(callTimeoutMs.toLong)
    ClientOverrideConfiguration
      .builder()
      .apiCallTimeout(timeout)
      .apiCallAttemptTimeout(timeout)
      .retryStrategy(AwsRetryStrategy.doNotRetry())
      .build()

  /** Validates the settings; the problems are listed, none is defaulted. */
  def check(aws: AwsSettings, callTimeoutMs: Int): Vector[String] =
    Vector(
      Option.when(aws == null || aws.region == null || aws.region.isEmpty)(
        "aws.region is missing"
      ),
      Option.when(callTimeoutMs < MinCallTimeoutMs || callTimeoutMs > MaxCallTimeoutMs)(
        s"the DynamoDB call timeout must be in [$MinCallTimeoutMs, $MaxCallTimeoutMs] ms"
      )
    ).flatten

  /** The adapter with one wire attempt per call. A service wraps it with [[retrying]] exactly once.
    */
  def fromConfig(
      aws: AwsSettings,
      callTimeoutMs: Int,
      limits: DynamoLimits = DynamoLimits.Default
  ): Either[Vector[String], SdkDynamoStore] =
    val problems = check(aws, callTimeoutMs)
    if problems.nonEmpty then Left(problems)
    else
      val client = DynamoDbClient
        .builder()
        .region(Region.of(aws.region))
        .overrideConfiguration(clientOverride(callTimeoutMs))
        .build()
      Right(new SdkDynamoStore(new SdkDynamoWire(client), limits, () => client.close()))

  /** The one retry layer: bounded retries of transient errors, retry counts, lost-acknowledgement
    * recognition, and the transaction retry for [[AtomicPairWrite]].
    */
  def retrying(store: DynamoStore, policy: RetryPolicy = RetryPolicy.Default): RetryingDynamoStore =
    new RetryingDynamoStore(store, policy)
