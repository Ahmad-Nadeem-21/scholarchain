package scholarchain.storage.dynamodb

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.ids.{CanonicalOrder, Digest}
import scholarchain.core.model.RunScope
import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectStoreRules

/** A typed DynamoDB attribute value. Only the types ScholarChain stores are modelled: string,
  * number, boolean, null, list and map. Binary and the set types are not used, so they cannot be
  * written by mistake.
  *
  * Numbers are `BigDecimal`; two numbers that are numerically equal are equal (DynamoDB trims
  * leading and trailing zeroes the same way).
  */
enum AttrValue:
  case S(value: String)
  case N(value: BigDecimal)
  case Bool(value: Boolean)
  case NullValue
  case L(values: Vector[AttrValue])
  case M(values: Map[String, AttrValue])

object AttrValue:
  def n(value: Long): AttrValue = N(BigDecimal(value))

  /** Canonical text of a value, used only to hash an item. Maps list their keys in binary order. */
  private[dynamodb] def canonical(v: AttrValue, sb: StringBuilder): Unit = v match
    case S(s) => sb ++= "S" ++= s.length.toString ++= ":" ++= s
    case N(d) => sb ++= "N:" ++= d.bigDecimal.stripTrailingZeros.toPlainString
    case Bool(b) => sb ++= (if b then "B:1" else "B:0")
    case NullValue => sb ++= "Z"
    case L(xs) =>
      sb ++= "L" ++= xs.size.toString ++= "["
      xs.foreach { x =>
        canonical(x, sb); sb += ';'
      }
      sb += ']'
    case M(m) =>
      sb ++= "M" ++= m.size.toString ++= "{"
      m.toVector.sortWith((a, b) => CanonicalOrder.compare(a._1, b._1) < 0).foreach { (k, x) =>
        sb ++= k.length.toString ++= ":" ++= k ++= "="
        canonical(x, sb)
        sb += ';'
      }
      sb += '}'

/** One item: its attributes by name, including the key attributes. */
final case class DynamoItem(attributes: Map[String, AttrValue]):
  def str(name: String): Option[String] = attributes.get(name).collect { case AttrValue.S(s) => s }

  def num(name: String): Option[BigDecimal] =
    attributes.get(name).collect { case AttrValue.N(n) => n }

  /** `sha256:<hex>` of the canonical form (attribute names in binary order). Two items with the
    * same attributes have the same hash; the hash never contains a clock or a random value.
    */
  def contentHash: String =
    val sb = new StringBuilder
    AttrValue.canonical(AttrValue.M(attributes), sb)
    "sha256:" + Digest.sha256Hex(sb.toString.getBytes(UTF_8))

/** The key of one item. `sort` is present exactly when the table has a sort key. */
final case class ItemKey(partition: String, sort: Option[String])

/** Names of a table's key attributes. Both are strings (type S) in every ScholarChain table. */
final case class KeySchema(partitionKey: String, sortKey: Option[String]):
  def keyOf(item: DynamoItem): Either[StorageError, ItemKey] =
    for
      p <- keyPart(item, partitionKey)
      s <- sortKey match
        case None => Right(None)
        case Some(name) => keyPart(item, name).map(Some(_))
    yield ItemKey(p, s)

  private def keyPart(item: DynamoItem, name: String): Either[StorageError, String] =
    item.attributes.get(name) match
      case Some(AttrValue.S(s)) => Right(s)
      case Some(_) =>
        Left(
          StorageError.InvalidArgument(
            s"key attribute ${ObjectStoreRules.show(name)} must be a string"
          )
        )
      case None =>
        Left(
          StorageError.InvalidArgument(s"key attribute ${ObjectStoreRules.show(name)} is missing")
        )

  /** The attributes that identify `key`, as they appear in an item. */
  def attributesOf(key: ItemKey): Map[String, AttrValue] =
    Map(partitionKey -> AttrValue.S(key.partition)) ++
      sortKey.zip(key.sort).map((n, v) => n -> AttrValue.S(v))

/** A table as the port sees it: its full name and its key schema. */
final case class TableDef(name: String, schema: KeySchema)

/** A write condition. It is a closed set of cases, never an expression string, so no caller text
  * can become part of a condition. An adapter turns each case into a `ConditionExpression` with
  * `ExpressionAttributeNames` and `ExpressionAttributeValues` placeholders.
  *
  * Evaluated against the item as it exists now (or against no item at all). An absent attribute
  * makes `AttributeEquals` false.
  */
enum Condition:
  case AttributeNotExists(attribute: String)
  case AttributeExists(attribute: String)
  case AttributeEquals(attribute: String, value: AttrValue)

  /** The stored value is a Number that is less than or equal to `limit` (`attribute <= :limit`).
    * False when the item or the attribute is absent, or the attribute is not a Number.
    */
  case AttributeAtMost(attribute: String, limit: Long)
  case And(left: Condition, right: Condition)

  def evaluate(existing: Option[DynamoItem]): Boolean = this match
    case AttributeNotExists(a) => existing.forall(!_.attributes.contains(a))
    case AttributeExists(a) => existing.exists(_.attributes.contains(a))
    case AttributeEquals(a, v) => existing.exists(_.attributes.get(a).contains(v))
    case AttributeAtMost(a, limit) =>
      existing.exists(_.attributes.get(a).exists {
        case AttrValue.N(n) => n <= BigDecimal(limit)
        case _ => false
      })
    case And(l, r) => l.evaluate(existing) && r.evaluate(existing)

  /** Number of operators and functions this condition would use (DynamoDB allows 300). */
  def operatorCount: Int = this match
    case And(l, r) => 1 + l.operatorCount + r.operatorCount
    case _ => 1

  def attributes: Vector[String] = this match
    case AttributeNotExists(a) => Vector(a)
    case AttributeExists(a) => Vector(a)
    case AttributeEquals(a, _) => Vector(a)
    case AttributeAtMost(a, _) => Vector(a)
    case And(l, r) => l.attributes ++ r.attributes

/** Restricts a query to a range of one partition's sort keys. */
enum SortCondition:
  case Equals(value: String)
  case BeginsWith(prefix: String)

  def matches(sort: String): Boolean = this match
    case Equals(v) => sort == v
    case BeginsWith(p) => sort.startsWith(p)

/** What a conditional write did. A failed condition is an ordinary outcome, not an error: the
  * caller decides whether the existing item makes the write an idempotent no-op or a conflict.
  */
enum WriteResult:
  /** The condition held and the item is now `item`. */
  case Applied(item: DynamoItem)

  /** The condition did not hold; nothing was written. `existing` is the item as it was, if any. */
  case ConditionFailed(existing: Option[DynamoItem])

/** One page of a query. `lastEvaluatedKey` set means the caller must ask again with it as
  * `startAfter`; it does not promise that more items exist (DynamoDB gives the same guarantee).
  */
final case class QueryPage(items: Vector[DynamoItem], lastEvaluatedKey: Option[ItemKey])

/** Service limits this port enforces. The values are the documented DynamoDB constraints (see the
  * S2a report for sources and the access date).
  *
  * @param maxItemBytes
  *   400 KB, counting attribute names and values
  * @param maxPartitionKeyBytes
  *   2048 bytes of UTF-8
  * @param maxSortKeyBytes
  *   1024 bytes of UTF-8
  * @param maxAttributeNameBytes
  *   ScholarChain bound of 255 UTF-8 bytes (DynamoDB allows more for ordinary attributes but 255
  *   for index keys and expression names; one rule is simpler)
  * @param maxNestingDepth
  *   32 levels of nested attributes
  * @param maxNumberDigits
  *   38 significant digits
  * @param maxConditionOperators
  *   300 operators in one expression
  * @param maxQueryPageItems
  *   ScholarChain bound on the items one Query page may be asked for; a page is also cut at 1 MB
  * @param maxQueryPageBytes
  *   1 MB, the size at which DynamoDB ends a Query page
  */
final case class DynamoLimits(
    maxItemBytes: Int,
    maxPartitionKeyBytes: Int,
    maxSortKeyBytes: Int,
    maxAttributeNameBytes: Int,
    maxNestingDepth: Int,
    maxNumberDigits: Int,
    maxConditionOperators: Int,
    maxQueryPageItems: Int,
    maxQueryPageBytes: Int
)

object DynamoLimits:
  val Default: DynamoLimits = DynamoLimits(
    maxItemBytes = 400 * 1024,
    maxPartitionKeyBytes = 2048,
    maxSortKeyBytes = 1024,
    maxAttributeNameBytes = 255,
    maxNestingDepth = 32,
    maxNumberDigits = 38,
    maxConditionOperators = 300,
    maxQueryPageItems = 1000,
    maxQueryPageBytes = 1024 * 1024
  )

/** The DynamoDB key-value port.
  *
  * Deliberate shape:
  *   - Every write names its condition. There is no unconditional put and no delete, truncate or
  *     batch-delete method; removal is only ever a plan a human approves (escalation rule 2,
  *     [[DynamoOps.planDeletion]]).
  *   - `update` never creates an item: it adds `attribute_exists` on the partition key to the
  *     caller's condition, so a conditional update cannot turn into an upsert.
  *   - Reads are strongly consistent. A ledger read must see the newest write.
  *   - `query` is bounded: a page asks for 1 to `limits.maxQueryPageItems` items and ends at 1 MB.
  *   - Every call returns an `Either`; a transient fault is `StorageError.Transient` and the caller
  *     applies a bounded retry ([[RetryingDynamoStore]]). A failed condition is not an error: it is
  *     `WriteResult.ConditionFailed`.
  */
trait DynamoStore:
  def limits: DynamoLimits

  /** Writes `item` when `condition` holds.
    *
    * Adapter contract (D-22 m-2): an implementation MUST validate the item with
    * [[DynamoRules.checkItem]] and the condition with [[DynamoRules.checkPutCondition]] before any
    * write. The latter refuses, as `InvalidArgument` with zero writes, a condition that has
    * `AttributeNotExists` on any attribute other than the table's partition key, anywhere in the
    * condition tree. Such a put would overwrite an existing item, so write-once writes must use
    * [[putIfAbsent]].
    */
  def put(
      table: TableDef,
      item: DynamoItem,
      condition: Condition
  ): Either[StorageError, WriteResult]

  /** The write-once put: the item is written only when no item with its key exists. The condition
    * is always `attribute_not_exists(<partition key of the table>)`; a condition on any other
    * attribute would let the put overwrite an existing item (D-21 n4), so the port contract refuses
    * a `put` with such a condition ([[DynamoRules.checkPutCondition]], D-22 m-2). It is built on
    * [[put]], so a decorator such as [[RetryingDynamoStore]] applies to it too.
    */
  final def putIfAbsent(table: TableDef, item: DynamoItem): Either[StorageError, WriteResult] =
    if table == null then Left(StorageError.InvalidArgument("table is missing"))
    else put(table, item, Condition.AttributeNotExists(table.schema.partitionKey))

  def get(table: TableDef, key: ItemKey): Either[StorageError, Option[DynamoItem]]

  /** Sets the given attributes of an existing item when `condition` holds. The key attributes
    * cannot be set. Returns `ConditionFailed(None)` when the item does not exist.
    *
    * Contract for a caller that wants a lost acknowledgement to be recognised
    * ([[RetryingDynamoStore]], S2a gap 4): `set` must include at least one attribute whose new
    * value cannot already be stored before this call, such as a version bump or a unique token.
    * Otherwise an unrelated conditional failure on an item that happens to hold all the `set`
    * values would look like the caller's own earlier write. A real adapter must also request
    * `ReturnValuesOnConditionCheckFailure=ALL_OLD`; without the old item in the failure, nothing is
    * recognised (fail-safe, never helpful; D-21 n2).
    *
    * Arguments are validated before the condition is evaluated, as DynamoDB does: a bad attribute
    * name or value in `set`, or a merged item over the size limit, is an error even when the
    * condition would have failed.
    */
  def update(
      table: TableDef,
      key: ItemKey,
      set: Map[String, AttrValue],
      condition: Condition
  ): Either[StorageError, WriteResult]

  /** Items of one partition in sort-key (UTF-8 binary) order. `startAfter` is a previous page's
    * `lastEvaluatedKey`.
    */
  def query(
      table: TableDef,
      partition: String,
      sort: Option[SortCondition],
      pageSize: Int,
      startAfter: Option[ItemKey]
  ): Either[StorageError, QueryPage]

/** An optional capability of a [[DynamoStore]]: write two items as ONE all-or-nothing transaction
  * (DynamoDB `TransactWriteItems`; D-19 item 2). It is a separate trait, not a method of the port,
  * so the fake and every decorator that does not offer it stay unchanged, and a caller always has
  * the plain two-put path as the fallback (see [[EntityLinkCache.record]]).
  */
trait AtomicPairWrite:
  /** Writes `first` and `second` only if NEITHER key exists, atomically.
    *   - `Right(true)`: both were written.
    *   - `Right(false)`: a condition failed because at least one item already exists; NOTHING was
    *     written. The caller falls back to conditional puts, which classify each item (identical,
    *     missing side to repair, or conflicting).
    *   - `Left`: a typed error. A transient error may have applied the transaction; the retry is
    *     the same transaction (the adapter sends a deterministic client request token), so it is
    *     safe.
    *
    * Both items must be valid for the table ([[DynamoRules.checkItem]]), have different keys, and
    * fit the transaction bounds (100 actions, 4 MB).
    */
  def putPairIfAbsent(
      table: TableDef,
      first: DynamoItem,
      second: DynamoItem
  ): Either[StorageError, Boolean]

/** Argument rules shared by the fake and every real adapter. */
object DynamoRules:
  private def TableNameChar(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
      c == '_' || c == '.' || c == '-'

  private def show(s: String): String = ObjectStoreRules.show(s)

  private def utf8(s: String): Int = s.getBytes(UTF_8).length

  private def wellFormed(s: String): Boolean =
    var i = 0
    var ok = true
    while ok && i < s.length do
      val c = s.charAt(i)
      if Character.isHighSurrogate(c) then
        if i + 1 < s.length && Character.isLowSurrogate(s.charAt(i + 1)) then i += 1
        else ok = false
      else if Character.isLowSurrogate(c) then ok = false
      i += 1
    ok

  /** Table name rules (DynamoDB Constraints): 3 to 255 characters from `[a-zA-Z0-9_.-]`. The reason
    * for a refusal is stated, and a very long name is shown shortened.
    */
  def checkTableName(name: String): Either[StorageError, Unit] =
    def shown = if name.length > 80 then show(name.take(80)) + "..." else show(name)
    if name == null then Left(StorageError.InvalidArgument("table name is missing"))
    else if name.length < 3 || name.length > 255 then
      Left(
        StorageError.InvalidArgument(
          s"table name has ${name.length} characters, outside [3, 255]: $shown"
        )
      )
    else if !name.forall(TableNameChar) then
      Left(
        StorageError.InvalidArgument(
          s"table name $shown may use only ASCII letters, digits, '_', '.' and '-'"
        )
      )
    else Right(())

  def checkAttributeName(name: String, limits: DynamoLimits): Either[StorageError, Unit] =
    if name == null || name.isEmpty then
      Left(StorageError.InvalidArgument("attribute name is empty"))
    else if name.exists(c => c < ' ' || c == 0x7f) || !wellFormed(name) then
      Left(
        StorageError.InvalidArgument(
          s"attribute name ${show(name)} has a control character or is not well-formed text"
        )
      )
    else if utf8(name) > limits.maxAttributeNameBytes then
      Left(
        StorageError.TooLarge(
          "attribute name bytes",
          utf8(name).toLong,
          limits.maxAttributeNameBytes
        )
      )
    else Right(())

  def checkTable(table: TableDef, limits: DynamoLimits): Either[StorageError, Unit] =
    if table == null then Left(StorageError.InvalidArgument("table is missing"))
    else
      for
        _ <- checkTableName(table.name)
        _ <- checkAttributeName(table.schema.partitionKey, limits)
        _ <- table.schema.sortKey.fold[Either[StorageError, Unit]](Right(()))(
          checkAttributeName(_, limits)
        )
        _ <- Either.cond(
          !table.schema.sortKey.contains(table.schema.partitionKey),
          (),
          StorageError.InvalidArgument("partition key and sort key must differ")
        )
      yield ()

  def checkKeyValue(
      what: String,
      value: String,
      maxBytes: Int
  ): Either[StorageError, Unit] =
    if value == null || value.isEmpty then
      Left(StorageError.InvalidArgument(s"$what key value is empty"))
    else if !wellFormed(value) then
      Left(StorageError.InvalidArgument(s"$what key value is not well-formed text"))
    else if utf8(value) > maxBytes then
      Left(StorageError.TooLarge(s"$what key bytes", utf8(value).toLong, maxBytes.toLong))
    else Right(())

  def checkKey(
      table: TableDef,
      key: ItemKey,
      limits: DynamoLimits
  ): Either[StorageError, Unit] =
    if key == null then Left(StorageError.InvalidArgument("item key is missing"))
    else
      for
        _ <- checkKeyValue("partition", key.partition, limits.maxPartitionKeyBytes)
        _ <- (table.schema.sortKey, key.sort) match
          case (Some(_), Some(s)) => checkKeyValue("sort", s, limits.maxSortKeyBytes)
          case (None, None) => Right(())
          case (Some(_), None) => Left(StorageError.InvalidArgument("the table needs a sort key"))
          case (None, Some(_)) =>
            Left(StorageError.InvalidArgument("the table has no sort key"))
      yield ()

  private def digits(d: BigDecimal): Int =
    val s = d.bigDecimal.stripTrailingZeros
    if s.signum == 0 then 1 else s.precision

  private def checkNumber(d: BigDecimal, limits: DynamoLimits): Either[StorageError, Unit] =
    if d == null then Left(StorageError.InvalidArgument("number is missing"))
    else if digits(d) > limits.maxNumberDigits then
      Left(
        StorageError.InvalidArgument(
          s"number has ${digits(d)} significant digits, over ${limits.maxNumberDigits}"
        )
      )
    else
      val s = d.bigDecimal.stripTrailingZeros
      if s.signum == 0 then Right(())
      else
        val exponent = s.precision - s.scale - 1
        if exponent >= -130 && exponent <= 125 then Right(())
        else Left(StorageError.InvalidArgument("number is outside the DynamoDB range"))

  /** Validates a value and returns its size in bytes by the documented rules. */
  private def checkValue(
      v: AttrValue,
      depth: Int,
      limits: DynamoLimits
  ): Either[StorageError, Long] =
    if v == null then Left(StorageError.InvalidArgument("attribute value is missing"))
    else if depth > limits.maxNestingDepth then
      Left(
        StorageError.TooLarge(
          "attribute nesting depth",
          depth.toLong,
          limits.maxNestingDepth.toLong
        )
      )
    else
      v match
        case AttrValue.S(s) =>
          if s == null || !wellFormed(s) then
            Left(StorageError.InvalidArgument("string value is not well-formed text"))
          else Right(utf8(s).toLong)
        case AttrValue.N(d) => checkNumber(d, limits).map(_ => (digits(d) + 1) / 2 + 1L)
        case AttrValue.Bool(_) => Right(1L)
        case AttrValue.NullValue => Right(1L)
        case AttrValue.L(xs) =>
          if xs == null then Left(StorageError.InvalidArgument("list value is missing"))
          else
            sum(xs.map(x => checkValue(x, depth + 1, limits).map(_ + 1L))).map(_ + 3L)
        case AttrValue.M(m) =>
          if m == null then Left(StorageError.InvalidArgument("map value is missing"))
          else
            sum(m.toVector.sortBy(_._1).map { (k, x) =>
              for
                _ <- checkAttributeName(k, limits)
                size <- checkValue(x, depth + 1, limits)
              yield utf8(k) + size + 1L
            }).map(_ + 3L)

  private def sum(xs: Iterable[Either[StorageError, Long]]): Either[StorageError, Long] =
    xs.foldLeft[Either[StorageError, Long]](Right(0L))((acc, x) => acc.flatMap(a => x.map(a + _)))

  /** Size of `item` in bytes (names plus values), or the first problem found. */
  def itemSize(item: DynamoItem, limits: DynamoLimits): Either[StorageError, Long] =
    if item == null || item.attributes == null then
      Left(StorageError.InvalidArgument("item is missing"))
    else
      sum(item.attributes.toVector.sortBy(_._1).map { (k, v) =>
        for
          _ <- checkAttributeName(k, limits)
          size <- checkValue(v, 1, limits)
        yield utf8(k) + size
      })

  /** An item is valid when its key fits the table, every attribute is valid, and it is at most
    * `limits.maxItemBytes`. Returns the key.
    */
  def checkItem(
      table: TableDef,
      item: DynamoItem,
      limits: DynamoLimits
  ): Either[StorageError, ItemKey] =
    for
      _ <- checkTable(table, limits)
      size <- itemSize(item, limits)
      _ <- Either.cond(
        size <= limits.maxItemBytes,
        (),
        StorageError.TooLarge("item bytes", size, limits.maxItemBytes.toLong)
      )
      key <- table.schema.keyOf(item)
      _ <- checkKey(table, key, limits)
    yield key

  def checkCondition(c: Condition, limits: DynamoLimits): Either[StorageError, Unit] =
    if c == null then Left(StorageError.InvalidArgument("condition is missing"))
    else if c.operatorCount > limits.maxConditionOperators then
      Left(
        StorageError.TooLarge(
          "condition operators",
          c.operatorCount.toLong,
          limits.maxConditionOperators.toLong
        )
      )
    else
      def values(x: Condition): Vector[AttrValue] = x match
        case Condition.AttributeEquals(_, v) => Vector(v)
        case Condition.And(l, r) => values(l) ++ values(r)
        case _ => Vector.empty
      for
        _ <- c.attributes.foldLeft[Either[StorageError, Unit]](Right(()))((acc, a) =>
          acc.flatMap(_ => checkAttributeName(a, limits))
        )
        _ <- values(c).foldLeft[Either[StorageError, Unit]](Right(()))((acc, v) =>
          acc.flatMap(_ =>
            v match
              case AttrValue.S(_) | AttrValue.N(_) | AttrValue.Bool(_) =>
                checkValue(v, 1, limits).map(_ => ())
              case _ =>
                Left(StorageError.InvalidArgument("a condition compares scalar values only"))
          )
        )
      yield ()

  /** The condition rules for `put` (D-22 m-2, part of the adapter contract). Everything in
    * [[checkCondition]], and in addition: no `AttributeNotExists` anywhere in the condition tree
    * (inside `And` too) may name an attribute other than the table's partition key. A put
    * conditioned on a non-key attribute would overwrite an existing item that lacks that attribute,
    * so it is refused as `InvalidArgument` before any write. Write-once writes use
    * [[DynamoStore.putIfAbsent]], which conditions on the partition key. A real adapter's `put`
    * MUST call this method, not only [[checkCondition]].
    *
    * The guard fails closed (D-23): it walks the tree and refuses, as `InvalidArgument`, any node
    * whose kind is not in [[putConditionKinds]] and any node it has no explicit rule for.
    */
  def checkPutCondition(
      table: TableDef,
      c: Condition,
      limits: DynamoLimits
  ): Either[StorageError, Unit] =
    checkPutConditionWith(table, c, limits, putConditionKinds)

  /** The condition kinds the put guard models: the single allowlist. Each kind has an explicit rule
    * in [[checkPutConditionWith]]: `AttributeNotExists` is checked against the partition key, `And`
    * is walked, and `AttributeExists`, `AttributeEquals` and `AttributeAtMost` are false against a
    * missing item, so they cannot let a put create or replace on a missing attribute.
    */
  val putConditionKinds: Set[String] =
    Set("AttributeNotExists", "AttributeExists", "AttributeEquals", "AttributeAtMost", "And")

  private def kindOf(c: Condition): String = c.productPrefix

  /** Test-visible entry point (D-23): the same guard with an explicit allowlist, so a test can show
    * that a kind missing from it is refused.
    */
  private[storage] def checkPutConditionWith(
      table: TableDef,
      c: Condition,
      limits: DynamoLimits,
      modelled: Set[String]
  ): Either[StorageError, Unit] =
    def refuse(x: Condition): Either[StorageError, Vector[String]] =
      Left(
        StorageError.InvalidArgument(
          s"a put condition of kind ${show(kindOf(x))} is not modelled by the put guard"
        )
      )
    def notExists(x: Condition): Either[StorageError, Vector[String]] =
      // A kind outside the allowlist is refused before the match; a kind inside it without a case
      // below would be a compiler incomplete-match warning, and fails with a MatchError, not open.
      if !modelled.contains(kindOf(x)) then refuse(x)
      else
        x match
          case Condition.AttributeNotExists(a) => Right(Vector(a))
          case Condition.And(l, r) =>
            for
              a <- notExists(l)
              b <- notExists(r)
            yield a ++ b
          case Condition.AttributeExists(_) | Condition.AttributeEquals(_, _) |
              Condition.AttributeAtMost(_, _) =>
            Right(Vector.empty)
    checkCondition(c, limits).flatMap { _ =>
      notExists(c).flatMap { names =>
        val partitionKey = table.schema.partitionKey
        val others = names.filter(_ != partitionKey)
        if others.isEmpty then Right(())
        else
          Left(
            StorageError.InvalidArgument(
              "a put may use attribute_not_exists only on the partition key " +
                s"${show(partitionKey)}, not on ${others.map(show).mkString(", ")}; " +
                "use putIfAbsent for a write-once put"
            )
          )
      }
    }

  def checkPageSize(pageSize: Int, limits: DynamoLimits): Either[StorageError, Unit] =
    if pageSize >= 1 && pageSize <= limits.maxQueryPageItems then Right(())
    else
      Left(
        StorageError.InvalidArgument(
          s"page size $pageSize is outside [1, ${limits.maxQueryPageItems}]"
        )
      )

/** Table names. A table name carries the deployment prefix (core `stores.dynamodb_table_prefix`),
  * the environment and the run scope, so bounded and full runs never share a table (D-05):
  * `<prefix>-<env>-<scope>-<logical name>`.
  *
  * The composed name is checked against the DynamoDB naming rules (3 to 255 characters from
  * `[a-zA-Z0-9_.-]`, [[DynamoRules.checkTableName]]) and the prefix must not be empty. Core already
  * limits the configured prefix to 1 to 64 characters of the same alphabet; this check is the
  * independent second line for a layout built without core configuration.
  */
object TableNames:
  def of(
      prefix: String,
      environment: DeploymentEnvironment,
      runScope: RunScope,
      logical: String
  ): Either[StorageError, String] =
    if prefix == null || prefix.isEmpty then
      Left(StorageError.InvalidArgument("table prefix is empty"))
    else
      val name = s"$prefix-${environment.wire}-${runScope.wire}-$logical"
      DynamoRules.checkTableName(name).map(_ => name)

/** A bounded retry policy for transient faults. `maxAttempts` counts the first try, so 4 means up
  * to 3 retries. The delay before retry n (starting at 1) is `min(maxDelayMillis, baseDelayMillis *
  * 2^(n-1))`. No jitter is added (documented as optional for a single client). `sleep` is a
  * parameter so a test does not wait.
  */
final case class RetryPolicy(
    maxAttempts: Int,
    baseDelayMillis: Long,
    maxDelayMillis: Long,
    sleep: Long => Unit
):
  require(maxAttempts >= 1 && maxAttempts <= 10, "maxAttempts must be in [1, 10]")
  require(baseDelayMillis >= 0 && maxDelayMillis >= baseDelayMillis, "bad delay bounds")

  def delayBefore(retry: Int): Long =
    math.min(maxDelayMillis, baseDelayMillis << math.min(retry - 1, 20))

object RetryPolicy:
  val Default: RetryPolicy = RetryPolicy(4, 50L, 800L, ms => Thread.sleep(ms))

  /** The default bounds without any waiting, for tests. */
  val NoWait: RetryPolicy = RetryPolicy(4, 0L, 0L, _ => ())

/** Decorates a store with a bounded retry of `StorageError.Transient` results and nothing else: a
  * refusal, a validation error or a failed condition is returned at once. The counters show what
  * happened (law 7: record retry counts).
  *
  * A retried write may follow a first attempt that did succeed (DynamoDB documents that a 5xx on a
  * write may have applied it). Two cases are handled:
  *   - `put`: the loaders use a put with `attribute_not_exists`; the retry finds its own item and
  *     the caller treats an identical existing item as an idempotent no-op.
  *   - `update` (S2a gap 4): the condition of an update usually stops holding once the update has
  *     been applied (a version match, a state check), so the retry would report a conflict for the
  *     caller's own write. When an earlier attempt of the same call ended in a transient error and
  *     the retry's condition fails on an item that already holds every attribute value the call
  *     wanted to set, the earlier attempt is recognised as applied and the call returns
  *     `Applied(existing)`; [[recognisedWrites]] counts these. If any wanted value differs, the
  *     result stays `ConditionFailed` (a real conflict). Recognition is never applied to a first
  *     attempt, so a stale writer is not mistaken for a retry.
  *
  * Soundness requirement on the caller (D-21 n2): `set` must include a field whose new value cannot
  * already be stored, such as a version bump or a unique write token. If every `set` value could
  * already be on the item, a failed condition for another reason would be taken for the caller's
  * own earlier write. QuerySession always bumps `version`. The real adapter must request
  * `ReturnValuesOnConditionCheckFailure=ALL_OLD` (backlog, with the condition translation), or the
  * failure carries no item and nothing is ever recognised: safe, but never helpful.
  *
  * Residual case: after a transient error, a different writer that set exactly the same values is
  * indistinguishable from the caller's own earlier attempt. The stored state is then what the
  * caller asked for, so nothing is lost or applied twice. A caller that must tell writers apart
  * includes a unique write token attribute in `set`; a different writer's token makes the values
  * differ.
  */
final class RetryingDynamoStore(inner: DynamoStore, policy: RetryPolicy)
    extends DynamoStore
    with AtomicPairWrite:
  private val lock = new Object
  private var retried = 0
  private var exhausted = 0
  private var recognised = 0

  def limits: DynamoLimits = inner.limits

  /** Retries performed so far (not counting first attempts). */
  def retries: Int = lock.synchronized(retried)

  /** Calls that still failed after the last attempt. */
  def exhaustedCalls: Int = lock.synchronized(exhausted)

  /** Updates whose earlier, unacknowledged attempt was recognised as applied. */
  def recognisedWrites: Int = lock.synchronized(recognised)

  /** Runs `call` with the bounded retry. The flag is true when at least one attempt before the
    * returned one ended in a transient error.
    */
  private def runTracked[A](call: => Either[StorageError, A]): (Either[StorageError, A], Boolean) =
    @scala.annotation.tailrec
    def loop(attempt: Int): (Either[StorageError, A], Boolean) =
      call match
        case Left(e) if e.transient && attempt < policy.maxAttempts =>
          lock.synchronized { retried += 1 }
          policy.sleep(policy.delayBefore(attempt))
          loop(attempt + 1)
        case Left(e) if e.transient =>
          lock.synchronized { exhausted += 1 }
          (Left(e), attempt > 1)
        case other => (other, attempt > 1)
    loop(1)

  private def run[A](call: => Either[StorageError, A]): Either[StorageError, A] =
    runTracked(call)._1

  def put(
      table: TableDef,
      item: DynamoItem,
      condition: Condition
  ): Either[StorageError, WriteResult] = run(inner.put(table, item, condition))

  def get(table: TableDef, key: ItemKey): Either[StorageError, Option[DynamoItem]] =
    run(inner.get(table, key))

  /** Retries a pair transaction on a transient error, with the same bounded policy. When the inner
    * store offers no atomic pair write the answer is `Right(false)` with nothing written, so the
    * caller uses its two-put path.
    */
  def putPairIfAbsent(
      table: TableDef,
      first: DynamoItem,
      second: DynamoItem
  ): Either[StorageError, Boolean] =
    inner match
      case a: AtomicPairWrite => run(a.putPairIfAbsent(table, first, second))
      case _ => Right(false)

  def update(
      table: TableDef,
      key: ItemKey,
      set: Map[String, AttrValue],
      condition: Condition
  ): Either[StorageError, WriteResult] =
    runTracked(inner.update(table, key, set, condition)) match
      case (Right(WriteResult.ConditionFailed(Some(existing))), true)
          if set != null && set.nonEmpty &&
            set.forall((name, value) => existing.attributes.get(name).contains(value)) =>
        lock.synchronized { recognised += 1 }
        Right(WriteResult.Applied(existing))
      case (result, _) => result

  def query(
      table: TableDef,
      partition: String,
      sort: Option[SortCondition],
      pageSize: Int,
      startAfter: Option[ItemKey]
  ): Either[StorageError, QueryPage] =
    run(inner.query(table, partition, sort, pageSize, startAfter))

/** A deletion plan for DynamoDB items: data only. The port has no way to execute it (escalation
  * rule 2). `before` is the inventory of the partition when the plan was made, `deletions` the keys
  * proposed, and `expectedAfter` is `before` minus `deletions`.
  */
final case class DynamoDeletionPlan(
    table: String,
    partition: String,
    before: Vector[ItemKey],
    deletions: Vector[ItemKey],
    expectedAfter: Vector[ItemKey]
):
  val requiresHumanApproval: Boolean = true

  def toJson: ujson.Value =
    def keys(xs: Vector[ItemKey]) =
      ujson.Arr.from(
        xs.map(k =>
          ujson.Obj(
            "partition" -> k.partition,
            "sort" -> k.sort.fold[ujson.Value](ujson.Null)(ujson.Str(_))
          )
        )
      )
    ujson.Obj(
      "planVersion" -> "dynamodb-deletion-plan-v1",
      "table" -> table,
      "partition" -> partition,
      "requiresHumanApproval" -> true,
      "before" -> keys(before),
      "deletions" -> keys(deletions),
      "expectedAfter" -> keys(expectedAfter)
    )

object DynamoOps:
  /** Every item of a partition, following pages. Stops with `TooLarge` when more than `maxItems`
    * exist and when the page count would exceed a bound, so it never truncates or loops without
    * end.
    */
  def listPartition(
      store: DynamoStore,
      table: TableDef,
      partition: String,
      maxItems: Int,
      sort: Option[SortCondition] = None
  ): Either[StorageError, Vector[DynamoItem]] =
    val pageSize = math.max(1, math.min(store.limits.maxQueryPageItems, maxItems + 1))
    val maxPages = maxItems / pageSize + 3
    @scala.annotation.tailrec
    def loop(
        after: Option[ItemKey],
        acc: Vector[DynamoItem],
        pages: Int
    ): Either[StorageError, Vector[DynamoItem]] =
      if pages >= maxPages then
        Left(StorageError.TooLarge("query pages", pages.toLong, maxPages.toLong))
      else
        store.query(table, partition, sort, pageSize, after) match
          case Left(e) => Left(e)
          case Right(page) =>
            val all = acc ++ page.items
            if all.size > maxItems then
              Left(StorageError.TooLarge("items in partition", all.size.toLong, maxItems.toLong))
            else
              page.lastEvaluatedKey match
                case None => Right(all)
                case Some(k) => loop(Some(k), all, pages + 1)
    loop(None, Vector.empty, 0)

  /** Builds a deletion plan for one partition. `select` sees only the items' keys and attributes.
    */
  def planDeletion(
      store: DynamoStore,
      table: TableDef,
      partition: String,
      maxItems: Int,
      select: DynamoItem => Boolean
  ): Either[StorageError, DynamoDeletionPlan] =
    for
      items <- listPartition(store, table, partition, maxItems)
      keys <- items.foldLeft[Either[StorageError, Vector[(ItemKey, Boolean)]]](Right(Vector.empty))(
        (acc, i) => acc.flatMap(v => table.schema.keyOf(i).map(k => v :+ (k -> select(i))))
      )
    yield DynamoDeletionPlan(
      table.name,
      partition,
      keys.map(_._1),
      keys.collect { case (k, true) => k },
      keys.collect { case (k, false) => k }
    )
