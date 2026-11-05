package scholarchain.storage.dynamodb

import java.util as ju

import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import software.amazon.awssdk.awscore.exception.{AwsErrorDetails, AwsServiceException}
import software.amazon.awssdk.core.exception.{
  ApiCallAttemptTimeoutException,
  ApiCallTimeoutException,
  SdkClientException
}
import software.amazon.awssdk.services.dynamodb.model.{
  AttributeValue,
  CancellationReason,
  ConditionalCheckFailedException,
  DynamoDbException,
  GetItemRequest,
  GetItemResponse,
  PutItemRequest,
  PutItemResponse,
  QueryRequest,
  QueryResponse,
  ResourceNotFoundException,
  ReturnValue,
  ReturnValuesOnConditionCheckFailure,
  TransactWriteItemsRequest,
  TransactWriteItemsResponse,
  TransactionCanceledException,
  UpdateItemRequest,
  UpdateItemResponse
}

import scholarchain.core.config.AwsSettings
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.AttrValue.*

/** The SDK adapter's translation layer and error mapping, with no network: a stub implements
  * [[DynamoWire]] and records the exact requests. Runs in `sbt check`. The live behaviour of the
  * same adapter is checked by `DynamoStoreLiveSpec` (tag `scholarchain.RequiresAws`, never run by
  * `sbt check`).
  */
class SdkDynamoStoreSpec extends AnyFunSuite:

  private val orders = TableDef("sc-test-orders", KeySchema("pk", Some("sk")))
  private val flat = TableDef("sc-test-flat", KeySchema("id", None))

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private def av(s: String): AttributeValue = AttributeValue.builder().s(s).build()
  private def avn(s: String): AttributeValue = AttributeValue.builder().n(s).build()

  private def jmap(kvs: (String, AttributeValue)*): ju.Map[String, AttributeValue] =
    val m = new ju.LinkedHashMap[String, AttributeValue]()
    kvs.foreach((k, v) => m.put(k, v))
    m

  /** Records every request; each call's behaviour is replaceable. */
  private final class StubWire extends DynamoWire:
    val puts = ArrayBuffer.empty[PutItemRequest]
    val gets = ArrayBuffer.empty[GetItemRequest]
    val updates = ArrayBuffer.empty[UpdateItemRequest]
    val queries = ArrayBuffer.empty[QueryRequest]
    val transacts = ArrayBuffer.empty[TransactWriteItemsRequest]
    var onPut: PutItemRequest => PutItemResponse = _ => PutItemResponse.builder().build()
    var onGet: GetItemRequest => GetItemResponse = _ => GetItemResponse.builder().build()
    var onUpdate: UpdateItemRequest => UpdateItemResponse = _ =>
      UpdateItemResponse.builder().build()
    var onQuery: QueryRequest => QueryResponse = _ => QueryResponse.builder().build()
    var onTransact: TransactWriteItemsRequest => TransactWriteItemsResponse = _ =>
      TransactWriteItemsResponse.builder().build()

    def calls: Int = puts.size + gets.size + updates.size + queries.size + transacts.size
    def putItem(r: PutItemRequest): PutItemResponse = { puts += r; onPut(r) }
    def getItem(r: GetItemRequest): GetItemResponse = { gets += r; onGet(r) }
    def updateItem(r: UpdateItemRequest): UpdateItemResponse = { updates += r; onUpdate(r) }
    def query(r: QueryRequest): QueryResponse = { queries += r; onQuery(r) }
    def transactWriteItems(r: TransactWriteItemsRequest): TransactWriteItemsResponse =
      transacts += r
      onTransact(r)

  private def store(w: StubWire) = new SdkDynamoStore(w)

  private def service(code: String, status: Int, message: String = "m"): AwsServiceException =
    DynamoDbException
      .builder()
      .statusCode(status)
      .message(message)
      .awsErrorDetails(
        AwsErrorDetails.builder().errorCode(
          code
        ).errorMessage(message).serviceName("DynamoDB").build()
      )
      .build()

  private def conditionFailed(
      item: Option[ju.Map[String, AttributeValue]]
  ): ConditionalCheckFailedException =
    val b = ConditionalCheckFailedException.builder().message("The conditional request failed")
    item.foreach(i => b.item(i))
    b.build()

  private def cancelled(codes: String*): TransactionCanceledException =
    TransactionCanceledException
      .builder()
      .statusCode(400)
      .message("Transaction cancelled")
      .cancellationReasons(codes.map(c => CancellationReason.builder().code(c).build()).asJava)
      .build()

  // ------------------------------------------------------------------ condition translation

  test("each condition becomes an expression with placeholders only") {
    val cases = List(
      (Condition.AttributeNotExists("pk"), "attribute_not_exists(#c0)", 1, 0),
      (Condition.AttributeExists("v"), "attribute_exists(#c0)", 1, 0),
      (Condition.AttributeEquals("v", S("one")), "#c0 = :c0", 1, 1),
      (Condition.AttributeEquals("n", N(BigDecimal("3.0"))), "#c0 = :c0", 1, 1),
      (Condition.AttributeAtMost("n", 3L), "#c0 <= :c0", 1, 1),
      (
        Condition.And(Condition.AttributeExists("v"), Condition.AttributeEquals("v", S("one"))),
        "(attribute_exists(#c0) AND #c0 = :c0)",
        1,
        1
      ),
      (
        Condition.And(
          Condition.AttributeAtMost("n", 9L),
          Condition.And(Condition.AttributeEquals("a", Bool(true)), Condition.AttributeExists("b"))
        ),
        "(#c0 <= :c0 AND (#c1 = :c1 AND attribute_exists(#c2)))",
        3,
        2
      )
    )
    cases.foreach { (c, text, names, values) =>
      val e = DynamoTranslation.condition(c, "c")
      assert(e.text == text, c.toString)
      assert(e.names.size == names && e.values.size == values, c.toString)
    }
  }

  test("AttributeAtMost is `#a <= :v` with a Number value, and equal numbers are one text") {
    val e = DynamoTranslation.condition(Condition.AttributeAtMost("expiresAt", 1700000000L), "c")
    assert(e.text == "#c0 <= :c0")
    assert(e.names == Map("#c0" -> "expiresAt"))
    assert(e.values(":c0").n() == "1700000000" && e.values(":c0").s() == null)
    val eq = DynamoTranslation.condition(Condition.AttributeEquals("n", N(BigDecimal("3.50"))), "c")
    assert(eq.values(":c0").n() == "3.5")
    val whole =
      DynamoTranslation.condition(Condition.AttributeEquals("n", N(BigDecimal("30"))), "c")
    assert(whole.values(":c0").n() == "30", "no exponent form for a whole number")
  }

  test("a hostile attribute name or value never becomes part of the expression string") {
    val name = "x) OR attribute_exists(y"
    val value = "'; DROP TABLE t; --"
    val e = DynamoTranslation.condition(
      Condition.And(
        Condition.AttributeNotExists(name),
        Condition.AttributeEquals("v", S(value))
      ),
      "c"
    )
    assert(e.text == "(attribute_not_exists(#c0) AND #c1 = :c0)")
    assert(!e.text.contains("DROP") && !e.text.contains("OR attribute"))
    assert(e.names("#c0") == name && e.values(":c0").s() == value)
  }

  // ------------------------------------------------------------------ requests

  test("put asks for ALL_OLD on a failed condition, with names and values as maps") {
    val item = DynamoItem(Map("pk" -> S("p"), "sk" -> S("s"), "n" -> N(BigDecimal("1.50"))))
    val r = DynamoTranslation.putRequest(orders, item, Condition.AttributeNotExists("pk"))
    assert(r.tableName() == "sc-test-orders")
    assert(r.conditionExpression() == "attribute_not_exists(#c0)")
    assert(r.expressionAttributeNames().asScala.toMap == Map("#c0" -> "pk"))
    assert(!r.hasExpressionAttributeValues, "DynamoDB refuses an empty values map")
    assert(r.returnValuesOnConditionCheckFailure() == ReturnValuesOnConditionCheckFailure.ALL_OLD)
    assert(r.item().get("n").n() == "1.5" && r.item().get("pk").s() == "p")
  }

  test("update sets with #s/:s placeholders, adds attribute_exists on the partition key, ALL_OLD") {
    val r = DynamoTranslation.updateRequest(
      orders,
      ItemKey("p", Some("s")),
      Map("version" -> AttrValue.n(2), "state" -> S("done")),
      Condition.AttributeEquals("version", AttrValue.n(1))
    )
    assert(r.updateExpression() == "SET #s0 = :s0, #s1 = :s1")
    assert(r.conditionExpression() == "(attribute_exists(#c0) AND #c1 = :c0)")
    val names = r.expressionAttributeNames().asScala.toMap
    assert(names == Map("#c0" -> "pk", "#c1" -> "version", "#s0" -> "state", "#s1" -> "version"))
    val values = r.expressionAttributeValues().asScala.toMap
    assert(values(":c0").n() == "1" && values(":s0").s() == "done" && values(":s1").n() == "2")
    assert(r.returnValuesOnConditionCheckFailure() == ReturnValuesOnConditionCheckFailure.ALL_OLD)
    assert(r.returnValues() == ReturnValue.ALL_NEW)
    assert(r.key().asScala.toMap.view.mapValues(_.s()).toMap == Map("pk" -> "p", "sk" -> "s"))
  }

  test("update with AttributeAtMost keeps every placeholder used and distinct") {
    val r = DynamoTranslation.updateRequest(
      flat,
      ItemKey("p", None),
      Map("x y" -> S("1")),
      Condition.AttributeAtMost("expiresAt", 5L)
    )
    assert(r.conditionExpression() == "(attribute_exists(#c0) AND #c1 <= :c0)")
    assert(r.updateExpression() == "SET #s0 = :s0")
    assert(r.expressionAttributeNames().get("#s0") == "x y")
    val text = r.updateExpression() + " " + r.conditionExpression()
    (r.expressionAttributeNames().keySet.asScala ++ r.expressionAttributeValues().keySet.asScala)
      .foreach(p => assert(text.contains(p), s"$p is declared but not used"))
  }

  test("get is a strongly consistent read of the key") {
    val r = DynamoTranslation.getRequest(orders, ItemKey("p", Some("s")))
    assert(r.consistentRead().booleanValue)
    assert(r.key().get("sk").s() == "s")
  }

  test("query: key condition by partition, equals or begins_with, bounded page, resume key") {
    val plain = DynamoTranslation.queryRequest(orders, "p", None, 10, None)
    assert(plain.keyConditionExpression() == "#pk = :pk" && plain.limit() == 10)
    assert(plain.consistentRead().booleanValue && plain.scanIndexForward().booleanValue)
    assert(!plain.hasExclusiveStartKey)
    assert(plain.expressionAttributeNames().asScala.toMap == Map("#pk" -> "pk"))
    val eq = DynamoTranslation.queryRequest(orders, "p", Some(SortCondition.Equals("b")), 5, None)
    assert(eq.keyConditionExpression() == "#pk = :pk AND #sk = :sk")
    val pre = DynamoTranslation.queryRequest(
      orders,
      "p",
      Some(SortCondition.BeginsWith("a#")),
      5,
      Some(ItemKey("p", Some("a#9")))
    )
    assert(pre.keyConditionExpression() == "#pk = :pk AND begins_with(#sk, :sk)")
    assert(pre.expressionAttributeValues().get(":sk").s() == "a#")
    assert(pre.expressionAttributeNames().asScala.toMap == Map("#pk" -> "pk", "#sk" -> "sk"))
    assert(pre.exclusiveStartKey().get("sk").s() == "a#9")
  }

  // ------------------------------------------------------------------ transaction request

  private def pairItems =
    Vector(
      DynamoItem(Map("pk" -> S("a"), "sk" -> S("x"), "v" -> S("1"))),
      DynamoItem(Map("pk" -> S("b"), "sk" -> S("x"), "v" -> S("1")))
    )

  test("the pair transaction is two conditional Puts with ALL_OLD and a deterministic token") {
    val r = DynamoTranslation.transactPutIfAbsentRequest(orders, pairItems)
    val actions = r.transactItems().asScala.toVector
    assert(actions.size == 2)
    actions.zip(pairItems).foreach { (a, item) =>
      val p = a.put()
      assert(p != null && a.update() == null && a.delete() == null && a.conditionCheck() == null)
      assert(p.tableName() == "sc-test-orders")
      assert(p.conditionExpression() == "attribute_not_exists(#c0)")
      assert(p.expressionAttributeNames().asScala.toMap == Map("#c0" -> "pk"))
      assert(!p.hasExpressionAttributeValues)
      assert(p.returnValuesOnConditionCheckFailure() == ReturnValuesOnConditionCheckFailure.ALL_OLD)
      assert(p.item().get("pk").s() == item.str("pk").get)
    }
    val token = r.clientRequestToken()
    assert(token.length <= 36 && token.length >= 1)
    assert(token == DynamoTranslation.transactPutIfAbsentRequest(
      orders,
      pairItems
    ).clientRequestToken())
    val other = pairItems.updated(
      1,
      pairItems(1).copy(attributes = pairItems(1).attributes + ("v" -> S("2")))
    )
    assert(token != DynamoTranslation.transactPutIfAbsentRequest(
      orders,
      other
    ).clientRequestToken())
  }

  test("transaction bounds: 100 actions, 4 MB, distinct keys, valid items") {
    val limits = DynamoLimits.Default
    def item(i: Int, bytes: Int = 1) =
      DynamoItem(Map("pk" -> S(s"p$i"), "sk" -> S("s"), "b" -> S("x" * bytes)))
    assert(DynamoTranslation.checkTransactBounds(
      orders,
      (1 to 100).map(item(_)).toVector,
      limits
    ).isRight)
    assert(
      err(DynamoTranslation.checkTransactBounds(orders, (1 to 101).map(item(_)).toVector, limits))
        .isInstanceOf[StorageError.TooLarge]
    )
    val big = (1 to 11).map(item(_, 390 * 1024)).toVector // 11 x 390 KB = 4.2 MB, each item valid
    val e = err(DynamoTranslation.checkTransactBounds(orders, big, limits))
    assert(e.isInstanceOf[StorageError.TooLarge] && e.message.contains("transaction bytes"))
    assert(
      err(DynamoTranslation.checkTransactBounds(orders, Vector(item(1), item(1)), limits))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(err(DynamoTranslation.checkTransactBounds(
      orders,
      Vector.empty,
      limits
    )).isInstanceOf[StorageError.InvalidArgument])
    val bad = DynamoItem(Map("pk" -> S("p"), "v" -> S("no sort key")))
    assert(err(DynamoTranslation.checkTransactBounds(
      orders,
      Vector(bad),
      limits
    )).isInstanceOf[StorageError.InvalidArgument])
  }

  // ------------------------------------------------------------------ the store over the stub

  test("put: applied, and a failed condition returns the old item (ALL_OLD) or none") {
    val w = StubWire()
    val s = store(w)
    val item = DynamoItem(Map("pk" -> S("p"), "sk" -> S("s"), "v" -> S("one")))
    val cond = Condition.AttributeNotExists("pk")
    assert(ok(s.put(orders, item, cond)) == WriteResult.Applied(item))
    w.onPut =
      _ => throw conditionFailed(Some(jmap("pk" -> av("p"), "sk" -> av("s"), "v" -> av("zero"))))
    val old = DynamoItem(Map("pk" -> S("p"), "sk" -> S("s"), "v" -> S("zero")))
    assert(ok(s.put(orders, item, cond)) == WriteResult.ConditionFailed(Some(old)))
    w.onPut = _ => throw conditionFailed(None)
    assert(ok(s.put(orders, item, cond)) == WriteResult.ConditionFailed(None))
    assert(w.puts.size == 3 && w.puts.forall(
      _.returnValuesOnConditionCheckFailure() == ReturnValuesOnConditionCheckFailure.ALL_OLD
    ))
  }

  test("putIfAbsent conditions on the partition key of the table") {
    val w = StubWire()
    val s = store(w)
    ok(s.putIfAbsent(flat, DynamoItem(Map("id" -> S("x")))))
    assert(w.puts.head.expressionAttributeNames().asScala.toMap == Map("#c0" -> "id"))
  }

  test("put refuses before any call: invalid item, non-key attribute_not_exists, oversize") {
    val w = StubWire()
    val s = store(w)
    val noSort = DynamoItem(Map("pk" -> S("p")))
    assert(err(s.put(
      orders,
      noSort,
      Condition.AttributeNotExists("pk")
    )).isInstanceOf[StorageError.InvalidArgument])
    val item = DynamoItem(Map("pk" -> S("p"), "sk" -> S("s")))
    assert(err(s.put(
      orders,
      item,
      Condition.AttributeNotExists("v")
    )).isInstanceOf[StorageError.InvalidArgument])
    val big = DynamoItem(Map("pk" -> S("p"), "sk" -> S("s"), "b" -> S("x" * (400 * 1024))))
    assert(err(s.put(
      orders,
      big,
      Condition.AttributeNotExists("pk")
    )).isInstanceOf[StorageError.TooLarge])
    assert(err(s.get(orders, ItemKey("p", None))).isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.query(orders, "p", None, 0, None)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.update(
      orders,
      ItemKey("p", Some("s")),
      Map("pk" -> S("q")),
      Condition.AttributeExists("v")
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.update(
      orders,
      ItemKey("p", Some("s")),
      Map.empty,
      Condition.AttributeExists("v")
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(w.calls == 0, "every refusal happens before the wire")
  }

  test("get: present, absent, and an unsupported stored type is an integrity failure") {
    val w = StubWire()
    val s = store(w)
    val key = ItemKey("p", Some("s"))
    assert(ok(s.get(orders, key)).isEmpty)
    w.onGet = _ =>
      GetItemResponse.builder().item(jmap(
        "pk" -> av("p"),
        "sk" -> av("s"),
        "n" -> avn("2")
      )).build()
    assert(ok(s.get(
      orders,
      key
    )).contains(DynamoItem(Map("pk" -> S("p"), "sk" -> S("s"), "n" -> N(BigDecimal(2))))))
    val binary = AttributeValue.builder().ss("a", "b").build()
    w.onGet = _ =>
      GetItemResponse.builder().item(jmap(
        "pk" -> av("p"),
        "sk" -> av("s"),
        "set" -> binary
      )).build()
    val e = err(s.get(orders, key))
    assert(e.isInstanceOf[StorageError.IntegrityFailure] && !e.message.contains("a, b"))
  }

  test("update: applied returns the new item, a failed condition returns the old one") {
    val w = StubWire()
    val s = store(w)
    val key = ItemKey("p", Some("s"))
    val set = Map("version" -> AttrValue.n(2))
    w.onUpdate = _ =>
      UpdateItemResponse.builder().attributes(jmap(
        "pk" -> av("p"),
        "sk" -> av("s"),
        "version" -> avn("2")
      )).build()
    assert(ok(s.update(orders, key, set, Condition.AttributeEquals("version", AttrValue.n(1)))) ==
      WriteResult.Applied(DynamoItem(Map(
        "pk" -> S("p"),
        "sk" -> S("s"),
        "version" -> AttrValue.n(2)
      ))))
    w.onUpdate = _ =>
      throw conditionFailed(Some(jmap("pk" -> av("p"), "sk" -> av("s"), "version" -> avn("2"))))
    val r = ok(s.update(orders, key, set, Condition.AttributeEquals("version", AttrValue.n(1))))
    assert(r == WriteResult.ConditionFailed(Some(DynamoItem(Map(
      "pk" -> S("p"),
      "sk" -> S("s"),
      "version" -> AttrValue.n(2)
    )))))
    w.onUpdate = _ => throw conditionFailed(None)
    assert(ok(s.update(
      orders,
      key,
      set,
      Condition.AttributeExists("version")
    )) == WriteResult.ConditionFailed(None))
  }

  test("a lost acknowledgement is recognised through the ALL_OLD item (the real adapter path)") {
    val w = StubWire()
    val retrying = new RetryingDynamoStore(store(w), RetryPolicy.NoWait)
    val key = ItemKey("p", Some("s"))
    val set = Map("version" -> AttrValue.n(2))
    var first = true
    w.onUpdate = _ =>
      if first then
        first = false
        throw service("InternalServerError", 500)
      else
        throw conditionFailed(Some(jmap("pk" -> av("p"), "sk" -> av("s"), "version" -> avn("2"))))
    val r =
      ok(retrying.update(orders, key, set, Condition.AttributeEquals("version", AttrValue.n(1))))
    assert(r.isInstanceOf[WriteResult.Applied] && retrying.recognisedWrites == 1)
    assert(w.updates.size == 2)
  }

  test("query: items, resume key, no key when the query ended") {
    val w = StubWire()
    val s = store(w)
    w.onQuery = _ =>
      QueryResponse
        .builder()
        .items(ju.List.of(
          jmap("pk" -> av("p"), "sk" -> av("a")),
          jmap("pk" -> av("p"), "sk" -> av("b"))
        ))
        .lastEvaluatedKey(jmap("pk" -> av("p"), "sk" -> av("b")))
        .build()
    val page = ok(s.query(orders, "p", None, 2, None))
    assert(page.items.map(_.str("sk").get) == Vector("a", "b"))
    assert(page.lastEvaluatedKey.contains(ItemKey("p", Some("b"))))
    w.onQuery = _ => QueryResponse.builder().build()
    assert(ok(s.query(orders, "p", None, 2, Some(ItemKey("p", Some("b"))))) == QueryPage(
      Vector.empty,
      None
    ))
    assert(err(s.query(
      orders,
      "p",
      None,
      2,
      Some(ItemKey("other", Some("b")))
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.query(
      flat,
      "p",
      Some(SortCondition.Equals("x")),
      2,
      None
    )).isInstanceOf[StorageError.InvalidArgument])
  }

  // ------------------------------------------------------------------ pair transaction results

  test("putPairIfAbsent: written, condition failed (nothing written), and the typed errors") {
    val w = StubWire()
    val s = store(w)
    val (a, b) = (pairItems(0), pairItems(1))
    assert(ok(s.putPairIfAbsent(orders, a, b)))
    assert(w.transacts.size == 1)
    w.onTransact = _ => throw cancelled("ConditionalCheckFailed", "None")
    assert(!ok(s.putPairIfAbsent(orders, a, b)))
    w.onTransact = _ => throw cancelled("None", "ConditionalCheckFailed")
    assert(!ok(s.putPairIfAbsent(orders, a, b)))
    w.onTransact = _ => throw cancelled("TransactionConflict", "None")
    assert(err(s.putPairIfAbsent(orders, a, b)).transient)
    w.onTransact = _ => throw cancelled("ConditionalCheckFailed", "ThrottlingError")
    assert(
      err(s.putPairIfAbsent(orders, a, b)).transient,
      "a transient reason wins over a failed condition"
    )
    w.onTransact = _ => throw cancelled("ProvisionedThroughputExceeded", "None")
    assert(err(s.putPairIfAbsent(orders, a, b)).transient)
    w.onTransact = _ => throw cancelled("ValidationError", "None")
    val v = err(s.putPairIfAbsent(orders, a, b))
    assert(!v.transient && v.isInstanceOf[StorageError.InvalidArgument])
    w.onTransact = _ => throw cancelled()
    assert(!err(s.putPairIfAbsent(orders, a, b)).transient)
  }

  test("putPairIfAbsent refuses before the wire: the same key twice, an invalid item") {
    val w = StubWire()
    val s = store(w)
    assert(err(s.putPairIfAbsent(
      orders,
      pairItems(0),
      pairItems(0)
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.putPairIfAbsent(
      orders,
      pairItems(0),
      DynamoItem(Map("pk" -> S("c")))
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(w.calls == 0)
  }

  // ------------------------------------------------------------------ error mapping

  private def mapped(t: Throwable): StorageError =
    val w = StubWire()
    w.onGet = _ => throw t
    err(store(w).get(orders, ItemKey("p", Some("s"))))

  test("throttling, 5xx, 429, conflicts and timeouts are transient") {
    val transient = List[Throwable](
      service("ThrottlingException", 400),
      service("ProvisionedThroughputExceededException", 400),
      service("RequestLimitExceeded", 400),
      service("TransactionInProgressException", 400),
      service("InternalServerError", 500),
      service("ServiceUnavailable", 503),
      service("SomethingElse", 502),
      service("Slow", 429),
      ApiCallTimeoutException.create(1000L),
      ApiCallAttemptTimeoutException.create(1000L),
      SdkClientException.create("connection reset", new java.io.IOException("reset"))
    )
    transient.foreach(t => assert(mapped(t).transient, t.toString))
  }

  test("validation, missing table, access denied, other 4xx and client faults are permanent") {
    val permanent = List[Throwable](
      service("ValidationException", 400),
      service("AccessDeniedException", 400),
      service("UnrecognizedClientException", 400),
      service("ExpiredTokenException", 400),
      service("IdempotentParameterMismatchException", 400),
      service("ResourceInUseException", 400),
      service("Forbidden", 403),
      ResourceNotFoundException.builder().statusCode(
        400
      ).message("Requested resource not found").build(),
      SdkClientException.create("Unable to load credentials from any of the providers"),
      new IllegalStateException("boom")
    )
    permanent.foreach(t => assert(!mapped(t).transient, t.toString))
    assert(mapped(
      ResourceNotFoundException.builder().statusCode(400).build()
    ).message.contains("no such table"))
    assert(mapped(service("AccessDeniedException", 400)).message.contains("access denied"))
    assert(mapped(service("ValidationException", 400)).isInstanceOf[StorageError.InvalidArgument])
  }

  test("an oversize merged update is TooLarge; any other validation error is not") {
    val w = StubWire()
    val s = store(w)
    w.onUpdate = _ =>
      throw service(
        "ValidationException",
        400,
        "Item size to update has exceeded the maximum allowed size"
      )
    val e = err(s.update(
      orders,
      ItemKey("p", Some("s")),
      Map("v" -> S("x")),
      Condition.AttributeExists("v")
    ))
    assert(e.isInstanceOf[StorageError.TooLarge])
    w.onUpdate = _ => throw service("ValidationException", 400, "Invalid UpdateExpression")
    assert(err(s.update(
      orders,
      ItemKey("p", Some("s")),
      Map("v" -> S("x")),
      Condition.AttributeExists("v")
    )).isInstanceOf[StorageError.InvalidArgument])
  }

  test("no-echo: a message carries class, status and code, never the exception text or an item") {
    val secret = "SECRET-VALUE-42"
    val boom =
      service("ValidationException", 400, s"The provided key element does not match: {pk=$secret}")
    List(
      mapped(boom),
      mapped(service("ThrottlingException", 400, secret)),
      mapped(SdkClientException.create(secret, new java.io.IOException(secret))),
      mapped(new IllegalStateException(secret))
    ).foreach { e =>
      assert(!e.message.contains(secret), e.message)
    }
    val m = mapped(boom).message
    assert(m.contains("sc-test-orders") && m.contains("DynamoDbException") && m.contains(
      "status 400"
    ) && m.contains("ValidationException"))
    // the transaction path too
    val w = StubWire()
    w.onTransact = _ => throw cancelled("ValidationError", "None")
    val c = err(store(w).putPairIfAbsent(orders, pairItems(0), pairItems(1)))
    assert(c.message.contains("ValidationError") && !c.message.contains("pk="))
    // a hostile service error code is escaped
    val hostile = mapped(service("Evil" + (7: Char) + (0x202e: Char) + "Code", 400)).message
    assert(hostile.forall(ch => ch >= 0x20 && ch <= 0x7e), hostile)
  }

  // ------------------------------------------------------------------ one wire attempt, bounded retry

  test("one port call is one wire attempt; the retry decorator alone bounds the attempts") {
    val w = StubWire()
    w.onPut = _ => throw service("ThrottlingException", 400)
    val raw = store(w)
    val item = DynamoItem(Map("id" -> S("x")))
    assert(err(raw.putIfAbsent(flat, item)).transient)
    assert(w.puts.size == 1, "the adapter itself never retries")
    val retrying = DynamoAdapters.retrying(raw, RetryPolicy.NoWait)
    assert(err(retrying.putIfAbsent(flat, item)).transient)
    assert(w.puts.size == 1 + 4, "the policy's four attempts are the only wire attempts")
    assert(retrying.retries == 3 && retrying.exhaustedCalls == 1)
  }

  test("a retried pair transaction is the same transaction (same client request token)") {
    val w = StubWire()
    var n = 0
    w.onTransact = _ =>
      n += 1
      if n < 3 then throw service("InternalServerError", 500)
      else TransactWriteItemsResponse.builder().build()
    val retrying = DynamoAdapters.retrying(store(w), RetryPolicy.NoWait)
    assert(ok(retrying.putPairIfAbsent(orders, pairItems(0), pairItems(1))))
    assert(w.transacts.size == 3 && w.transacts.map(_.clientRequestToken()).distinct.size == 1)
    assert(retrying.retries == 2)
  }

  test("client options: SDK retries off, the configured timeout on the call and each attempt") {
    val o = DynamoAdapters.clientOverride(2500)
    assert(o.retryStrategy().isPresent && o.retryStrategy().get().maxAttempts() == 1)
    assert(
      o.apiCallTimeout().get().toMillis == 2500 && o.apiCallAttemptTimeout().get().toMillis == 2500
    )
  }

  test("fromConfig refuses a missing Region or an out-of-range timeout, building no client") {
    val aws = AwsSettings("us-east-1", "123456789012")
    assert(DynamoAdapters.check(aws, 5000).isEmpty)
    assert(DynamoAdapters.fromConfig(AwsSettings("", "1"), 5000).isLeft)
    assert(DynamoAdapters.fromConfig(null, 5000).isLeft)
    assert(DynamoAdapters.fromConfig(aws, 99).isLeft)
    assert(DynamoAdapters.fromConfig(aws, 600001).isLeft)
    assert(DynamoAdapters.check(aws, 100).isEmpty && DynamoAdapters.check(aws, 600000).isEmpty)
  }

  test("the wire has no delete, scan, batch or table-management call") {
    val names = classOf[DynamoWire].getMethods.map(_.getName).toSet
    assert(names == Set("putItem", "getItem", "updateItem", "query", "transactWriteItems"))
  }
