package scholarchain.storage.dynamodb

import java.nio.charset.StandardCharsets.UTF_8
import java.util as ju

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.services.dynamodb.model.{
  AttributeValue,
  GetItemRequest,
  Put,
  PutItemRequest,
  QueryRequest,
  ReturnValue,
  ReturnValuesOnConditionCheckFailure,
  TransactWriteItem,
  TransactWriteItemsRequest,
  UpdateItemRequest
}

import scholarchain.core.ids.Digest
import scholarchain.storage.StorageError

/** The pure part of the DynamoDB adapter: port values to SDK request objects, and SDK values back.
  * No network, no client, no credential.
  *
  * Every condition and every update is sent with expression attribute NAMES and VALUES only. A
  * caller's attribute name or value is never part of an expression string; the strings below are
  * built from fixed text and numbered placeholders (`#c0`, `:c0`, `#s0`, `:s0`, `#pk`, `:pk`). So
  * no caller text can become DynamoDB expression syntax.
  *
  * Every conditional write asks for `ReturnValuesOnConditionCheckFailure=ALL_OLD`, so a failed
  * condition carries the item as it was (the lost-acknowledgement recognition of
  * [[RetryingDynamoStore]] depends on it, D-21 n2). Reads are strongly consistent.
  */
private[storage] object DynamoTranslation:

  /** A DynamoDB expression with its placeholder maps. `values` may be empty (for example
    * `attribute_exists(#c0)`), in which case the request must not carry the values map at all
    * (DynamoDB refuses an empty one).
    */
  final case class Expression(
      text: String,
      names: Map[String, String],
      values: Map[String, AttributeValue]
  )

  /** DynamoDB's documented bounds for one transaction (TransactWriteItems): 100 actions, 4 MB. */
  val MaxTransactItems: Int = 100
  val MaxTransactBytes: Long = 4L * 1024 * 1024

  // ------------------------------------------------------------------------- values

  /** The wire text of a number: plain digits, no exponent, no trailing zeroes. */
  def numberText(d: BigDecimal): String = d.bigDecimal.stripTrailingZeros.toPlainString

  def toSdk(v: AttrValue): AttributeValue = v match
    case AttrValue.S(s) => AttributeValue.builder().s(s).build()
    case AttrValue.N(d) => AttributeValue.builder().n(numberText(d)).build()
    case AttrValue.Bool(b) => AttributeValue.builder().bool(b).build()
    case AttrValue.NullValue => AttributeValue.builder().nul(true).build()
    case AttrValue.L(xs) => AttributeValue.builder().l(xs.map(toSdk).asJava).build()
    case AttrValue.M(m) =>
      val out = new ju.LinkedHashMap[String, AttributeValue]()
      m.toVector.sortBy(_._1).foreach((k, x) => out.put(k, toSdk(x)))
      AttributeValue.builder().m(out).build()

  def itemToSdk(item: DynamoItem): ju.Map[String, AttributeValue] = attrsToSdk(item.attributes)

  def attrsToSdk(attributes: Map[String, AttrValue]): ju.Map[String, AttributeValue] =
    val out = new ju.LinkedHashMap[String, AttributeValue]()
    attributes.toVector.sortBy(_._1).foreach((k, x) => out.put(k, toSdk(x)))
    out

  private def unsupported(what: String): StorageError =
    StorageError.IntegrityFailure(s"dynamodb returned $what")

  private def all[A](xs: Iterable[Either[StorageError, A]]): Either[StorageError, Vector[A]] =
    xs.foldLeft[Either[StorageError, Vector[A]]](Right(Vector.empty))((acc, x) =>
      acc.flatMap(v => x.map(v :+ _))
    )

  /** Reads a returned value. Only the types the port models are accepted; a binary or set value, or
    * a type this SDK does not know, is an integrity failure that names no value.
    */
  def fromSdk(a: AttributeValue): Either[StorageError, AttrValue] =
    if a == null then Left(unsupported("an empty attribute value"))
    else
      a.`type`() match
        case AttributeValue.Type.S => Right(AttrValue.S(a.s()))
        case AttributeValue.Type.N =>
          try Right(AttrValue.N(BigDecimal(new java.math.BigDecimal(a.n()))))
          catch case _: NumberFormatException => Left(unsupported("a malformed number"))
        case AttributeValue.Type.BOOL => Right(AttrValue.Bool(a.bool().booleanValue))
        case AttributeValue.Type.NUL => Right(AttrValue.NullValue)
        case AttributeValue.Type.L =>
          all(a.l().asScala.map(fromSdk)).map(AttrValue.L(_))
        case AttributeValue.Type.M =>
          all(a.m().asScala.toVector.map((k, x) => fromSdk(x).map(k -> _)))
            .map(kvs => AttrValue.M(kvs.toMap))
        case _ => Left(unsupported("an attribute of a type ScholarChain does not store"))

  def itemFromSdk(m: ju.Map[String, AttributeValue]): Either[StorageError, DynamoItem] =
    all(m.asScala.toVector.map((k, x) => fromSdk(x).map(k -> _))).map(kvs =>
      DynamoItem(kvs.toMap)
    )

  /** A returned key (`LastEvaluatedKey`): string attributes only, in the table's schema. */
  def keyFromSdk(
      schema: KeySchema,
      m: ju.Map[String, AttributeValue]
  ): Either[StorageError, ItemKey] =
    itemFromSdk(m).flatMap(schema.keyOf)

  // ------------------------------------------------------------------------- conditions

  /** Turns a [[Condition]] into an expression. `tag` namespaces the placeholders (`#<tag>0`,
    * `:<tag>0`) so two expressions of one request cannot collide. A name used twice shares one
    * placeholder.
    */
  def condition(c: Condition, tag: String): Expression =
    val names = mutable.LinkedHashMap.empty[String, String] // attribute -> placeholder
    val values = mutable.LinkedHashMap.empty[String, AttributeValue]
    def nameOf(a: String): String = names.getOrElseUpdate(a, s"#$tag${names.size}")
    def valueOf(v: AttributeValue): String =
      val p = s":$tag${values.size}"
      values(p) = v
      p
    def go(x: Condition): String = x match
      case Condition.AttributeNotExists(a) => s"attribute_not_exists(${nameOf(a)})"
      case Condition.AttributeExists(a) => s"attribute_exists(${nameOf(a)})"
      case Condition.AttributeEquals(a, v) =>
        val n = nameOf(a)
        s"$n = ${valueOf(toSdk(v))}"
      case Condition.AttributeAtMost(a, limit) =>
        val n = nameOf(a)
        s"$n <= ${valueOf(toSdk(AttrValue.n(limit)))}"
      case Condition.And(l, r) =>
        val left = go(l)
        val right = go(r)
        s"($left AND $right)"
    val text = go(c)
    Expression(text, names.map((a, p) => p -> a).toMap, values.toMap)

  // ------------------------------------------------------------------------- requests

  private def keyMap(table: TableDef, key: ItemKey): ju.Map[String, AttributeValue] =
    attrsToSdk(table.schema.attributesOf(key))

  def putRequest(table: TableDef, item: DynamoItem, condition: Condition): PutItemRequest =
    val e = this.condition(condition, "c")
    val b = PutItemRequest
      .builder()
      .tableName(table.name)
      .item(itemToSdk(item))
      .conditionExpression(e.text)
      .expressionAttributeNames(e.names.asJava)
      .returnValuesOnConditionCheckFailure(ReturnValuesOnConditionCheckFailure.ALL_OLD)
    if e.values.nonEmpty then b.expressionAttributeValues(e.values.asJava)
    b.build()

  def getRequest(table: TableDef, key: ItemKey): GetItemRequest =
    GetItemRequest.builder().tableName(table.name).key(keyMap(
      table,
      key
    )).consistentRead(true).build()

  /** `SET #s0 = :s0, ...` for `set` (names in binary order) under `(attribute_exists(<partition
    * key>) AND <condition>)`, so an update can never create an item. Returns the new item
    * (`ALL_NEW`) on success and the old one (`ALL_OLD`) when the condition fails.
    */
  def updateRequest(
      table: TableDef,
      key: ItemKey,
      set: Map[String, AttrValue],
      condition: Condition
  ): UpdateItemRequest =
    val effective =
      Condition.And(Condition.AttributeExists(table.schema.partitionKey), condition)
    val e = this.condition(effective, "c")
    val ordered = set.toVector.sortBy(_._1)
    val setNames = ordered.zipWithIndex.map { case ((name, _), i) => s"#s$i" -> name }
    val setValues = ordered.zipWithIndex.map { case ((_, v), i) => s":s$i" -> toSdk(v) }
    val updateText = "SET " + ordered.indices.map(i => s"#s$i = :s$i").mkString(", ")
    val b = UpdateItemRequest
      .builder()
      .tableName(table.name)
      .key(keyMap(table, key))
      .updateExpression(updateText)
      .conditionExpression(e.text)
      .expressionAttributeNames((e.names ++ setNames).asJava)
      .expressionAttributeValues((e.values ++ setValues).asJava)
      .returnValues(ReturnValue.ALL_NEW)
      .returnValuesOnConditionCheckFailure(ReturnValuesOnConditionCheckFailure.ALL_OLD)
    b.build()

  def queryRequest(
      table: TableDef,
      partition: String,
      sort: Option[SortCondition],
      pageSize: Int,
      startAfter: Option[ItemKey]
  ): QueryRequest =
    val s = table.schema
    val sortPart = sort.map {
      case SortCondition.Equals(v) => ("#sk = :sk", v)
      case SortCondition.BeginsWith(p) => ("begins_with(#sk, :sk)", p)
    }
    val text = "#pk = :pk" + sortPart.fold("")((t, _) => s" AND $t")
    val names = Map("#pk" -> s.partitionKey) ++ sortPart.flatMap(_ => s.sortKey).map("#sk" -> _)
    val values =
      Map(":pk" -> toSdk(AttrValue.S(partition))) ++
        sortPart.map((_, v) => ":sk" -> toSdk(AttrValue.S(v)))
    val b = QueryRequest
      .builder()
      .tableName(table.name)
      .keyConditionExpression(text)
      .expressionAttributeNames(names.asJava)
      .expressionAttributeValues(values.asJava)
      .consistentRead(true)
      .scanIndexForward(true)
      .limit(pageSize)
    startAfter.foreach(k => b.exclusiveStartKey(keyMap(table, k)))
    b.build()

  /** The client request token of a pair transaction: a function of the table and the items'
    * content, so a retry of the same call is the same transaction (idempotent for 10 minutes, per
    * the DynamoDB documentation) and a different call is never mistaken for it. 3 + 32 characters;
    * the service allows 1 to 36.
    */
  def transactionToken(table: TableDef, items: Vector[DynamoItem]): String =
    val text = (table.name +: items.map(_.contentHash)).mkString("\n")
    "sc-" + Digest.sha256Hex(text.getBytes(UTF_8)).take(32)

  /** One transaction that puts every item only if none exists (`attribute_not_exists` on the
    * partition key, ALL_OLD on failure). The caller has checked the bounds
    * ([[checkTransactBounds]]).
    */
  def transactPutIfAbsentRequest(
      table: TableDef,
      items: Vector[DynamoItem]
  ): TransactWriteItemsRequest =
    val e = condition(Condition.AttributeNotExists(table.schema.partitionKey), "c")
    val actions = items.map { item =>
      val put = Put
        .builder()
        .tableName(table.name)
        .item(itemToSdk(item))
        .conditionExpression(e.text)
        .expressionAttributeNames(e.names.asJava)
        .returnValuesOnConditionCheckFailure(ReturnValuesOnConditionCheckFailure.ALL_OLD)
        .build()
      TransactWriteItem.builder().put(put).build()
    }
    TransactWriteItemsRequest
      .builder()
      .transactItems(actions.asJava)
      .clientRequestToken(transactionToken(table, items))
      .build()

  /** The documented transaction bounds (100 actions, 4 MB in aggregate), and the rule that no two
    * actions target one item. Item sizes are the port's own (names plus values).
    */
  def checkTransactBounds(
      table: TableDef,
      items: Vector[DynamoItem],
      limits: DynamoLimits
  ): Either[StorageError, Unit] =
    if items.isEmpty then
      Left(StorageError.InvalidArgument("a transaction needs at least one item"))
    else if items.size > MaxTransactItems then
      Left(StorageError.TooLarge("transaction items", items.size.toLong, MaxTransactItems.toLong))
    else
      for
        keys <- all(items.map(DynamoRules.checkItem(table, _, limits)))
        _ <- Either.cond(
          keys.distinct.size == keys.size,
          (),
          StorageError.InvalidArgument("two transaction items name the same key")
        )
        sizes <- all(items.map(DynamoRules.itemSize(_, limits)))
        _ <- Either.cond(
          sizes.sum <= MaxTransactBytes,
          (),
          StorageError.TooLarge("transaction bytes", sizes.sum, MaxTransactBytes)
        )
      yield ()
