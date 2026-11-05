package scholarchain.storage.aws

import java.time.Instant

import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.awscore.exception.{AwsErrorDetails, AwsServiceException}
import software.amazon.awssdk.services.sqs.model.{
  BatchResultErrorEntry,
  ChangeMessageVisibilityRequest,
  ChangeMessageVisibilityResponse,
  DeleteMessageRequest,
  DeleteMessageResponse,
  GetQueueAttributesRequest,
  GetQueueAttributesResponse,
  Message,
  MessageNotInflightException,
  OverLimitException,
  QueueDoesNotExistException,
  ReceiptHandleIsInvalidException,
  ReceiveMessageRequest,
  ReceiveMessageResponse,
  SendMessageBatchRequest,
  SendMessageBatchResponse,
  SendMessageBatchResultEntry,
  SqsException
}

/** Exceptions as the SQS service raises them. The message is a marker (`SECRET-DETAIL`) that the
  * adapter must never echo.
  */
object SqsErrors:
  private def details(code: String) =
    AwsErrorDetails.builder().errorCode(code).errorMessage("SECRET-DETAIL").serviceName("sqs")
      .build()

  def throttled: AwsServiceException =
    SqsException.builder().statusCode(400).message("SECRET-DETAIL")
      .awsErrorDetails(details("RequestThrottled")).build()

  def internal: AwsServiceException =
    SqsException.builder().statusCode(500).message("SECRET-DETAIL")
      .awsErrorDetails(details("InternalError")).build()

  def denied: AwsServiceException =
    SqsException.builder().statusCode(403).message("SECRET-DETAIL")
      .awsErrorDetails(details("AccessDenied")).build()

  def validation: AwsServiceException =
    SqsException.builder().statusCode(400).message("SECRET-DETAIL")
      .awsErrorDetails(details("InvalidParameterValue")).build()

  def noQueue: AwsServiceException =
    QueueDoesNotExistException.builder().statusCode(400).message("SECRET-DETAIL")
      .awsErrorDetails(details("QueueDoesNotExist")).build()

  def badReceipt: AwsServiceException =
    ReceiptHandleIsInvalidException.builder().statusCode(400).message("SECRET-DETAIL")
      .awsErrorDetails(details("ReceiptHandleIsInvalid")).build()

  def notInFlight: AwsServiceException =
    MessageNotInflightException.builder().statusCode(400).message("SECRET-DETAIL")
      .awsErrorDetails(details("MessageNotInflight")).build()

  def overLimit: AwsServiceException =
    OverLimitException.builder().statusCode(400).message("SECRET-DETAIL")
      .awsErrorDetails(details("OverLimit")).build()

/** A small model of an SQS STANDARD queue and its dead-letter queue behind [[SqsWire]], with a
  * clock the test moves. It records every request, and it applies the behaviour the adapter relies
  * on:
  *   - a message received is hidden for the request's visibility timeout and its receive count goes
  *     up; a lease that ends (by time, or by a visibility change to 0) makes it visible again,
  *     unless it was received `maxReceiveCount` times, when it moves to the dead-letter queue (a
  *     simplification: the real service moves it on a later receive attempt);
  *   - no de-duplication (a standard queue): the same body sent twice is two messages;
  *   - a receipt that is not in the issued format is `ReceiptHandleIsInvalid`; a delete with a
  *     well-formed receipt that matches no current lease succeeds without effect (standard-queue
  *     behaviour); a visibility change on a message that is not in flight is `MessageNotInflight`;
  *   - the dead-letter queue is read with a zero visibility timeout and nothing leaves it.
  * Test hooks: `failNext`, `rejectServerSide`, `queueVisibility`, `redrivePolicy`, and the recorded
  * `requests`.
  */
final class FakeSqsWire(
    val workUrl: String,
    val deadUrl: String,
    maxReceiveCount: Int,
    clock: () => Instant,
    maxMessageBytes: Int = 8192,
    inFlightLimit: Int = 120000
) extends SqsWire:

  private final class M(val id: String, val body: String):
    var receiveCount = 0
    var leaseUntil: Option[Instant] = None
    var handle: Option[String] = None

  private val lock = new Object
  private val work = ArrayBuffer.empty[M]
  private val dead = ArrayBuffer.empty[M]
  private val recorded = ArrayBuffer.empty[AnyRef]
  private var faults = 0
  private var nextId = 0L
  private var nextHandle = 0L
  private var sentTotal = 0
  private var ackTotal = 0
  private var serverRejects = Set.empty[String]

  var queueVisibility: String = "300"
  var redrivePolicy: Option[String] = None

  def failNext(n: Int): Unit = lock.synchronized { faults = n }
  def rejectServerSide(entryIds: Set[String]): Unit = lock.synchronized { serverRejects = entryIds }
  def sent: Int = lock.synchronized(sentTotal)
  def acks: Int = lock.synchronized(ackTotal)
  def requests: Vector[AnyRef] = lock.synchronized(recorded.toVector)
  def wireCalls: Int = lock.synchronized(recorded.size)
  def bodies: Vector[String] = lock.synchronized(work.map(_.body).toVector)

  /** Puts a body on the work queue as it is (a foreign or malformed message). */
  def inject(body: String): Unit = lock.synchronized {
    nextId += 1
    work += new M(s"m-$nextId", body)
  }

  private def guard[A](request: AnyRef)(body: => A): A = lock.synchronized {
    recorded += request
    if faults > 0 then
      faults -= 1
      throw SqsErrors.throttled
    sweep()
    body
  }

  private def endLease(m: M): Unit =
    m.leaseUntil = None
    m.handle = None
    if m.receiveCount >= maxReceiveCount then
      work -= m
      dead += m

  private def sweep(): Unit =
    val now = clock()
    work.toVector.foreach(m => if m.leaseUntil.exists(!_.isAfter(now)) then endLease(m))

  private def requireWork(url: String): Unit =
    if url != workUrl && url != deadUrl then throw SqsErrors.noQueue

  private def formatOk(h: String): Boolean = h != null && h.matches("rh-[0-9]+")

  def sendMessageBatch(request: SendMessageBatchRequest): SendMessageBatchResponse =
    guard(request) {
      requireWork(request.queueUrl())
      val entries = request.entries().asScala.toVector
      if entries.isEmpty || entries.size > 10 || entries.map(_.id()).distinct.size != entries.size
      then throw SqsErrors.validation
      val ok = Vector.newBuilder[SendMessageBatchResultEntry]
      val failed = Vector.newBuilder[BatchResultErrorEntry]
      entries.foreach { e =>
        if e.messageBody().getBytes("UTF-8").length > maxMessageBytes then
          failed += BatchResultErrorEntry.builder().id(e.id()).code("InvalidParameterValue")
            .senderFault(true).build()
        else if serverRejects.contains(e.id()) then
          failed += BatchResultErrorEntry.builder().id(e.id()).code("InternalError")
            .senderFault(false).build()
        else
          nextId += 1
          work += new M(s"m-$nextId", e.messageBody())
          sentTotal += 1
          ok += SendMessageBatchResultEntry.builder().id(e.id()).messageId(s"m-$nextId").build()
      }
      SendMessageBatchResponse.builder().successful(ok.result().asJava)
        .failed(failed.result().asJava).build()
    }

  private def asMessage(m: M, handle: String): Message =
    Message.builder().messageId(m.id).receiptHandle(handle).body(m.body)
      .attributesWithStrings(Map("ApproximateReceiveCount" -> m.receiveCount.toString).asJava)
      .build()

  def receiveMessage(request: ReceiveMessageRequest): ReceiveMessageResponse =
    guard(request) {
      requireWork(request.queueUrl())
      val max = request.maxNumberOfMessages().intValue
      if max < 1 || max > 10 then throw SqsErrors.validation
      if request.queueUrl() == deadUrl then
        ReceiveMessageResponse.builder()
          .messages(dead.take(max).map(m => asMessage(m, s"dead-${m.id}")).toVector.asJava).build()
      else
        if work.count(_.leaseUntil.isDefined) >= inFlightLimit then throw SqsErrors.overLimit
        val now = clock()
        val seconds = request.visibilityTimeout().intValue
        val taken = work.filter(_.leaseUntil.isEmpty).take(max).toVector
        val out = taken.map { m =>
          nextHandle += 1
          m.receiveCount += 1
          m.leaseUntil = Some(now.plusSeconds(seconds.toLong))
          m.handle = Some(s"rh-$nextHandle")
          asMessage(m, m.handle.get)
        }
        ReceiveMessageResponse.builder().messages(out.asJava).build()
    }

  def acknowledgeMessage(request: DeleteMessageRequest): DeleteMessageResponse =
    guard(request) {
      requireWork(request.queueUrl())
      if !formatOk(request.receiptHandle()) then throw SqsErrors.badReceipt
      work.find(_.handle.contains(request.receiptHandle())).foreach { m =>
        work -= m
        ackTotal += 1
      }
      DeleteMessageResponse.builder().build()
    }

  def changeMessageVisibility(
      request: ChangeMessageVisibilityRequest
  ): ChangeMessageVisibilityResponse =
    guard(request) {
      requireWork(request.queueUrl())
      if !formatOk(request.receiptHandle()) then throw SqsErrors.badReceipt
      val seconds = request.visibilityTimeout().intValue
      work.find(m => m.handle.contains(request.receiptHandle()) && m.leaseUntil.isDefined) match
        case None => throw SqsErrors.notInFlight
        case Some(m) =>
          if seconds == 0 then endLease(m)
          else m.leaseUntil = Some(clock().plusSeconds(seconds.toLong))
      ChangeMessageVisibilityResponse.builder().build()
    }

  def getQueueAttributes(request: GetQueueAttributesRequest): GetQueueAttributesResponse =
    guard(request) {
      requireWork(request.queueUrl())
      val isDead = request.queueUrl() == deadUrl
      val msgs = if isDead then dead else work
      val base = Map(
        "ApproximateNumberOfMessages" -> msgs.count(_.leaseUntil.isEmpty).toString,
        "ApproximateNumberOfMessagesNotVisible" -> msgs.count(_.leaseUntil.isDefined).toString,
        "ApproximateNumberOfMessagesDelayed" -> "0",
        "VisibilityTimeout" -> queueVisibility
      ) ++ (if isDead then Map.empty else redrivePolicy.map("RedrivePolicy" -> _).toMap)
      GetQueueAttributesResponse.builder().attributesWithStrings(base.asJava).build()
    }
