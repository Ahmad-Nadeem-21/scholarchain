package scholarchain.storage.aws

import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.sqs.SqsClient
import software.amazon.awssdk.services.sqs.model.{
  ChangeMessageVisibilityRequest,
  DeleteMessageRequest,
  GetQueueAttributesRequest,
  Message,
  MessageNotInflightException,
  MessageSystemAttributeName,
  QueueAttributeName,
  QueueDoesNotExistException,
  ReceiptHandleIsInvalidException,
  ReceiveMessageRequest,
  SendMessageBatchRequest,
  SendMessageBatchRequestEntry
}

import scholarchain.core.config.AwsSettings
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.s3.ObjectStoreRules
import scholarchain.storage.vectors.*

/** Error mapping of the SQS adapter. Classes: throttling, 5xx, 429, an over-limit (too many
  * messages in flight), a request timeout and a call that got no response are transient (the only
  * retryable class); a receipt the service does not accept (malformed, or the message is not in
  * flight) is `StaleState`; a missing queue is `NotFound`; access denied, KMS and validation errors
  * and anything not recognised are permanent. Messages carry the operation, the queue name
  * (configuration), the exception class, the status and the error code only: never a message body,
  * a receipt handle or a work key (D-C4).
  */
private[storage] object SqsCalls:
  private val Transient: Set[String] = Set(
    "RequestThrottled",
    "ThrottlingException",
    "OverLimit",
    "KmsThrottled",
    "ServiceUnavailable",
    "InternalError",
    "RequestTimeout"
  )

  private def codeTail(e: Throwable): String = e match
    case a: AwsServiceException =>
      Option(a.awsErrorDetails()).flatMap(d => Option(d.errorCode())).getOrElse("").split('.').last
    case _ => ""

  def isStaleReceipt(e: Throwable): Boolean = e match
    case _: ReceiptHandleIsInvalidException | _: MessageNotInflightException => true
    case _ => Set("ReceiptHandleIsInvalid", "MessageNotInflight").contains(codeTail(e))

  def isMissingQueue(e: Throwable): Boolean = e match
    case _: QueueDoesNotExistException => true
    case _ => Set("QueueDoesNotExist", "NonExistentQueue").contains(codeTail(e))

  def failure(op: String, queueName: String, e: Throwable): StorageError =
    if isStaleReceipt(e) then
      StorageError.StaleState(
        "embedding work receipt",
        "a live lease",
        "the service does not accept that receipt (the lease ended, or it was released)"
      )
    else if isMissingQueue(e) then StorageError.NotFound(s"embedding work queue $queueName")
    else
      val f = AwsFailures.describe(e, Transient)
      AwsFailures.error(f, AwsFailures.text("sqs " + op, queueName, f))

  /** Runs one wire step, mapping any exception to a typed error. */
  def run[A](op: String, queueName: String)(
      body: => Either[StorageError, A]
  ): Either[StorageError, A] =
    try body
    catch case NonFatal(e) => Left(failure(op, queueName, e))

/** The real [[EmbeddingWorkQueue]] over an SQS standard queue (Phase 12 A5, contract 4.4).
  *
  * Mapping:
  *   - `enqueue`: one `SendMessageBatch` of 1 to 10 bodies ([[EmbeddingWorkItem.body]], at most
  *     `limits.maxMessageBytes`, never the text). Before the send, one `GetQueueAttributes` checks
  *     the depth bound (`visible + in flight + new`); the counts are the service's APPROXIMATE
  *     counts, so the bound is best effort. A repeat inside one call counts once. A standard queue
  *     cannot recognise a work key sent in an EARLIER call: the same work asked twice is two
  *     messages, which is harmless because the consumer is idempotent (content hash plus model
  *     version, law 1), and the queue has no memory of text hashes, so the cross-call text-hash
  *     conflict is caught by the consumer's own check (a vector key never refers to other text, law
  *     3), not here.
  *   - `receive`: one `ReceiveMessage` with the configured visibility timeout (the lease) and
  *     `ApproximateReceiveCount`. A body that does not pass the strict reader is skipped (counted
  *     in [[malformedSkipped]], never echoed) and left leased, so the queue's own redrive moves it
  *     to the dead-letter queue after `maxReceiveCount` receives.
  *   - `ack`: `DeleteMessage` of the RECEIVED receipt handle, nothing else. SQS standard queues do
  *     not tell an old receipt from a current one, so an ack of a lost lease may succeed (and may
  *     even complete a message another consumer now holds): the consumer's idempotency covers it.
  *   - `release`: `ChangeMessageVisibility` to 0. The next receive counts as a receive, so a
  *     consumer that aborts a batch and releases its messages uses up ONE receive from each of them
  *     (phase-08 backlog): with `maxReceiveCount` 3, three aborted batches send a healthy message
  *     to the dead-letter queue. The worker should therefore release only the messages it did not
  *     process, and an ack must follow the vector put, not precede it, when the queue is shared (an
  *     acked message is gone even if the put then fails; a rerun decides again from the index).
  *   - redrive: the queue's own redrive policy; [[verify]] checks that it matches the
  *     configuration. The dead-letter queue is never purged or emptied here; `deadLetters` receives
  *     with a zero visibility timeout, so it only looks.
  *   - `depth`: the approximate counts of the work queue, and the dead-letter queue's visible plus
  *     in-flight count when its URL is configured (0 otherwise; see [[observesDeadLetters]]).
  *
  * One wire attempt per call: the SDK's retries are off and the decorator ([[RetryingWorkQueue]])
  * is the only retry layer.
  *
  * @param waitSeconds
  *   long-poll wait of `receive`, 0 to 20; 0 is a short poll, which may return nothing while
  *   messages exist
  */
final class SqsEmbeddingWorkQueue(
    wire: SqsWire,
    val config: QueueConfig,
    queueUrl: String,
    deadLetterQueueUrl: Option[String],
    waitSeconds: Int,
    onClose: () => Unit = () => (),
    malformedBackoffSeconds: Option[Int] = None
) extends EmbeddingWorkQueue:

  private val name = SqsAdapters.queueName(queueUrl)
  private val malformed = new AtomicInteger(0)

  /** Messages received whose body was refused by the strict reader, so far. */
  def malformedSkipped: Int = malformed.get()

  /** True when `depth` counts, and `deadLetters` reads, a dead-letter queue. */
  def observesDeadLetters: Boolean = deadLetterQueueUrl.isDefined

  def close(): Unit = onClose()

  private def visibilitySeconds: Int = config.visibilityTimeout.getSeconds.toInt

  private def attributeInt(
      attrs: java.util.Map[String, String],
      key: String
  ): Either[StorageError, Int] =
    Option(attrs.get(key)).flatMap(_.toIntOption).filter(_ >= 0).toRight(
      StorageError.IntegrityFailure(s"queue attribute ${ObjectStoreRules.show(key)} is missing")
    )

  /** (visible, in flight) of one queue, approximate. */
  private def counts(url: String, op: String): Either[StorageError, (Int, Int)] =
    SqsCalls.run(op, SqsAdapters.queueName(url)) {
      val r = wire.getQueueAttributes(
        GetQueueAttributesRequest
          .builder()
          .queueUrl(url)
          .attributeNames(
            QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES,
            QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_NOT_VISIBLE,
            QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_DELAYED
          )
          .build()
      )
      val a = r.attributesAsStrings()
      for
        visible <- attributeInt(a, "ApproximateNumberOfMessages")
        inFlight <- attributeInt(a, "ApproximateNumberOfMessagesNotVisible")
        delayed <- attributeInt(a, "ApproximateNumberOfMessagesDelayed")
      yield (visible + delayed, inFlight)
    }

  def enqueue(items: Vector[EmbeddingWorkItem]): Either[StorageError, EnqueueResult] =
    val l = config.limits
    if items == null || items.isEmpty || items.size > l.maxBatch then
      Left(StorageError.InvalidArgument(s"a send holds 1 to ${l.maxBatch} messages"))
    else if items.exists(i => i == null || i.sizeProblem(l).isDefined) then
      Left(StorageError.InvalidArgument("a message is missing or over the message size bound"))
    else
      val conflict = items.find(i =>
        items.exists(j => j.workKey == i.workKey && j.textHash != i.textHash)
      )
      conflict match
        case Some(i) =>
          Left(
            StorageError.IntegrityFailure(
              s"work for ${ObjectStoreRules.show(i.summaryId)} is repeated with another text " +
                "hash: a vector key never refers to different text"
            )
          )
        case None =>
          val fresh = items.distinctBy(_.workKey)
          for
            c <- counts(queueUrl, "GetQueueAttributes")
            _ <- Either.cond(
              c._1 + c._2 + fresh.size <= config.maxDepth,
              (),
              StorageError.TooLarge(
                "embedding work queue depth",
                (c._1 + c._2 + fresh.size).toLong,
                config.maxDepth.toLong
              )
            )
            _ <- send(fresh)
          yield EnqueueResult(fresh.size, items.size - fresh.size)

  private def send(items: Vector[EmbeddingWorkItem]): Either[StorageError, Unit] =
    SqsCalls.run("SendMessageBatch", name) {
      val entries = items.zipWithIndex.map((i, n) =>
        SendMessageBatchRequestEntry.builder().id(n.toString).messageBody(i.body).build()
      )
      val r = wire.sendMessageBatch(
        SendMessageBatchRequest.builder().queueUrl(queueUrl).entries(entries.asJava).build()
      )
      val failed = r.failed().asScala.toVector
      if failed.isEmpty && r.successful().size == items.size then Right(())
      else if failed.isEmpty then
        Left(StorageError.IntegrityFailure("the service accepted fewer messages than were sent"))
      else if failed.forall(f => java.lang.Boolean.TRUE.equals(f.senderFault())) then
        val codes = failed.map(f => Option(f.code()).getOrElse("none")).distinct.take(3)
        Left(
          StorageError.InvalidArgument(
            s"sqs SendMessageBatch refused ${failed.size} of ${items.size} messages " +
              s"(sender fault; codes ${codes.map(ObjectStoreRules.show).mkString(",")})"
          )
        )
      else
        Left(
          StorageError.Transient(
            s"sqs SendMessageBatch did not accept ${failed.size} of ${items.size} messages; " +
              "a retry sends all of them again, which is harmless (the consumer is idempotent)"
          )
        )
    }

  private def receiveRequest(url: String, max: Int, visibility: Int, wait: Int) =
    ReceiveMessageRequest
      .builder()
      .queueUrl(url)
      .maxNumberOfMessages(Integer.valueOf(max))
      .visibilityTimeout(Integer.valueOf(visibility))
      .waitTimeSeconds(Integer.valueOf(wait))
      .messageSystemAttributeNames(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT)
      .build()

  private def receiveCountOf(m: Message): Int =
    Option(m.attributesAsStrings().get("ApproximateReceiveCount")).flatMap(_.toIntOption)
      .filter(_ >= 1).getOrElse(1)

  def receive(max: Int): Either[StorageError, Vector[ReceivedWork]] =
    if max < 1 || max > config.limits.maxBatch then
      Left(StorageError.InvalidArgument(s"a receive holds 1 to ${config.limits.maxBatch} messages"))
    else
      SqsCalls.run("ReceiveMessage", name) {
        val r = wire.receiveMessage(receiveRequest(queueUrl, max, visibilitySeconds, waitSeconds))
        val got = r.messages().asScala.toVector.flatMap { m =>
          val handle = Option(m.receiptHandle()).filter(h => h.nonEmpty && h.length <= 1024)
          val item = EmbeddingWorkItem.fromJson(Option(m.body()).getOrElse(""), config.limits)
          (handle, item) match
            case (Some(h), Right(i)) => Some(ReceivedWork(i, ReceiptHandle(h), receiveCountOf(m)))
            case _ =>
              malformed.incrementAndGet()
              // never deleted. With a back-off configured the lease is cut to it (best effort), so
              // the redrive policy reaches `maxReceiveCount` in seconds, not in whole leases
              for
                h <- handle
                s <- malformedBackoffSeconds
              do
                try
                  wire.changeMessageVisibility(
                    ChangeMessageVisibilityRequest
                      .builder()
                      .queueUrl(queueUrl)
                      .receiptHandle(h)
                      .visibilityTimeout(Integer.valueOf(s))
                      .build()
                  )
                catch case NonFatal(_) => ()
              None
        }
        Right(got)
      }

  private def checkReceipt(receipt: ReceiptHandle): Either[StorageError, String] =
    if receipt == null || receipt.value == null || receipt.value.isEmpty then
      Left(StorageError.InvalidArgument("a receipt is missing"))
    else if receipt.value.length > 1024 then
      Left(StorageError.InvalidArgument("a receipt is longer than the service allows"))
    else Right(receipt.value)

  def ack(receipt: ReceiptHandle): Either[StorageError, Unit] =
    checkReceipt(receipt).flatMap { h =>
      SqsCalls.run("acknowledge", name) {
        wire.acknowledgeMessage(
          DeleteMessageRequest.builder().queueUrl(queueUrl).receiptHandle(h).build()
        )
        Right(())
      }
    }

  def release(receipt: ReceiptHandle): Either[StorageError, Unit] =
    changeVisibility(receipt, 0)

  /** `ChangeMessageVisibility`, whole seconds (a fraction is rounded up). */
  def changeLease(receipt: ReceiptHandle, timeout: java.time.Duration): Either[StorageError, Unit] =
    if timeout == null || timeout.isNegative ||
      timeout.getSeconds > config.limits.maxVisibilitySeconds
    then
      Left(
        StorageError.InvalidArgument(
          s"a lease is 0 to ${config.limits.maxVisibilitySeconds} seconds"
        )
      )
    else
      val seconds = timeout.getSeconds + (if timeout.getNano > 0 then 1 else 0)
      changeVisibility(receipt, seconds.toInt)

  private def changeVisibility(
      receipt: ReceiptHandle,
      seconds: Int
  ): Either[StorageError, Unit] =
    checkReceipt(receipt).flatMap { h =>
      SqsCalls.run("ChangeMessageVisibility", name) {
        wire.changeMessageVisibility(
          ChangeMessageVisibilityRequest
            .builder()
            .queueUrl(queueUrl)
            .receiptHandle(h)
            .visibilityTimeout(Integer.valueOf(seconds))
            .build()
        )
        Right(())
      }
    }

  def depth: Either[StorageError, QueueDepth] =
    for
      c <- counts(queueUrl, "GetQueueAttributes")
      dead <- deadLetterQueueUrl match
        case Some(u) => counts(u, "GetQueueAttributes").map((v, f) => v + f)
        case None => Right(0)
    yield QueueDepth(c._1, c._2, dead)

  /** The first `max` dead-lettered messages the service shows (a standard queue has no order, so
    * "oldest first" is not promised). It receives with a zero visibility timeout, so nothing is
    * hidden and nothing is removed. Needs `sqs:ReceiveMessage` on the dead-letter queue. The
    * receive count is the service's count as it stands on the dead-letter side.
    */
  def deadLetters(max: Int): Either[StorageError, Vector[DeadLetter]] =
    if max < 1 then Left(StorageError.InvalidArgument("max must be at least 1"))
    else
      deadLetterQueueUrl match
        case None =>
          Left(
            StorageError.InvalidArgument(
              "no dead-letter queue is configured for this adapter (access denied is not " +
                "claimed; the URL is simply absent)"
            )
          )
        case Some(url) =>
          val dlqName = SqsAdapters.queueName(url)
          SqsCalls.run("ReceiveMessage", dlqName) {
            val maxRequests = (max + config.limits.maxBatch - 1) / config.limits.maxBatch + 2
            @scala.annotation.tailrec
            def loop(acc: Vector[(String, DeadLetter)], n: Int): Vector[DeadLetter] =
              if acc.size >= max || n >= maxRequests then acc.map(_._2).take(max)
              else
                val r = wire.receiveMessage(
                  receiveRequest(url, math.min(config.limits.maxBatch, max - acc.size), 0, 0)
                )
                val seen = acc.map(_._1).toSet
                val fresh = r.messages().asScala.toVector.filterNot(m =>
                  seen.contains(m.messageId())
                ).flatMap { m =>
                  EmbeddingWorkItem.fromJson(Option(m.body()).getOrElse(""), config.limits)
                    .toOption.map { i =>
                      val c = receiveCountOf(m)
                      m.messageId() -> DeadLetter(
                        i,
                        c,
                        StorageError.ascii(s"received $c times, moved to the dead-letter queue")
                      )
                    }
                }
                if fresh.isEmpty then acc.map(_._2).take(max) else loop(acc ++ fresh, n + 1)
            Right(loop(Vector.empty, 0))
          }

  /** One `GetQueueAttributes` that compares the queue with the configuration: the visibility
    * timeout and the redrive policy (`maxReceiveCount`, and a dead-letter target at all). It
    * changes nothing. The lease and the redrive are Terraform artifacts; a mismatch means the
    * worker would lease for the wrong time or never dead-letter, so it is refused before use.
    */
  def verify(): Either[StorageError, Unit] =
    SqsCalls.run("GetQueueAttributes", name) {
      val a = wire.getQueueAttributes(
        GetQueueAttributesRequest
          .builder()
          .queueUrl(queueUrl)
          .attributeNames(QueueAttributeName.VISIBILITY_TIMEOUT, QueueAttributeName.REDRIVE_POLICY)
          .build()
      ).attributesAsStrings()
      val problems = Vector.newBuilder[String]
      Option(a.get("VisibilityTimeout")).flatMap(_.toIntOption) match
        case Some(v) if v == visibilitySeconds => ()
        case Some(v) =>
          problems += s"the queue's visibility timeout is $v s, the configuration says $visibilitySeconds s"
        case None => problems += "the queue reports no visibility timeout"
      Option(a.get("RedrivePolicy")) match
        case None => problems += "the queue has no redrive policy (no dead-letter queue)"
        case Some(text) =>
          val parsed =
            try Some(ujson.read(text))
            catch case _: ujson.ParseException => None
          val count = parsed.flatMap(_.objOpt).flatMap(_.get("maxReceiveCount")).flatMap {
            case ujson.Num(n) if n.isWhole => Some(n.toInt)
            case ujson.Str(s) => s.toIntOption
            case _ => None
          }
          val hasTarget =
            parsed.flatMap(
              _.objOpt
            ).exists(_.get("deadLetterTargetArn").exists(_.strOpt.exists(_.nonEmpty)))
          if !hasTarget then problems += "the redrive policy names no dead-letter queue"
          count match
            case Some(c) if c == config.maxReceiveCount => ()
            case Some(c) =>
              problems += s"the queue's maxReceiveCount is $c, the configuration says ${config.maxReceiveCount}"
            case None => problems += "the redrive policy has no readable maxReceiveCount"
      val found = problems.result()
      if found.isEmpty then Right(())
      else Left(StorageError.Invalid("embedding work queue configuration", found))
    }

/** Bounded retry of `StorageError.Transient` results and nothing else (law 7), over any
  * [[EmbeddingWorkQueue]]; the only retry layer above [[SqsEmbeddingWorkQueue]]. A retried
  * `enqueue` after a lost response may send a message twice, and a retried `ack` of an
  * already-deleted message succeeds on SQS: both are harmless for an idempotent consumer. Counters
  * record retries and exhausted calls.
  */
final class RetryingWorkQueue(inner: EmbeddingWorkQueue, policy: RetryPolicy)
    extends EmbeddingWorkQueue:
  private val retried = new AtomicInteger(0)
  private val exhausted = new AtomicInteger(0)

  def config: QueueConfig = inner.config
  def retries: Int = retried.get
  def exhaustedCalls: Int = exhausted.get

  private def run[A](call: => Either[StorageError, A]): Either[StorageError, A] =
    @scala.annotation.tailrec
    def loop(attempt: Int): Either[StorageError, A] =
      call match
        case Left(e) if e.transient && attempt < policy.maxAttempts =>
          retried.incrementAndGet()
          policy.sleep(policy.delayBefore(attempt))
          loop(attempt + 1)
        case Left(e) if e.transient =>
          exhausted.incrementAndGet()
          Left(e)
        case other => other
    loop(1)

  def enqueue(items: Vector[EmbeddingWorkItem]): Either[StorageError, EnqueueResult] =
    run(inner.enqueue(items))
  def receive(max: Int): Either[StorageError, Vector[ReceivedWork]] = run(inner.receive(max))
  def ack(receipt: ReceiptHandle): Either[StorageError, Unit] = run(inner.ack(receipt))
  def release(receipt: ReceiptHandle): Either[StorageError, Unit] = run(inner.release(receipt))
  def changeLease(receipt: ReceiptHandle, timeout: java.time.Duration): Either[StorageError, Unit] =
    run(inner.changeLease(receipt, timeout))
  def depth: Either[StorageError, QueueDepth] = run(inner.depth)
  def deadLetters(max: Int): Either[StorageError, Vector[DeadLetter]] =
    run(inner.deadLetters(max))

/** Builds the real SQS work queue adapter from configuration. Nothing here reads a secret or makes
  * a call: the SDK resolves credentials lazily through its default provider chain (the ECS task
  * role). The queue URL is `stores.embedding_queue_url`; the queue itself, its redrive policy and
  * its dead-letter queue are Terraform artifacts.
  */
object SqsAdapters:
  val MaxWaitSeconds: Int = 20
  val SqsHardMaxBatch: Int = 10

  private val QueueUrl =
    "^https://sqs\\.([a-z0-9-]+)\\.amazonaws\\.com(\\.cn)?/[0-9]{12}/([A-Za-z0-9_-]{1,80})$".r

  /** The queue name of a queue URL, or a placeholder for text that is not one. */
  def queueName(url: String): String = url match
    case QueueUrl(_, _, n) => n
    case _ => "unknown-queue"

  private def checkUrl(label: String, url: String, region: String): Vector[String] =
    url match
      case QueueUrl(r, _, _) =>
        Option.when(r != region)(s"$label is in another Region than aws.region").toVector
      case null => Vector(s"$label is missing")
      case _ => Vector(s"$label is not a standard SQS queue URL (a FIFO queue is not supported)")

  def check(
      aws: AwsSettings,
      queueUrl: String,
      deadLetterQueueUrl: Option[String],
      config: QueueConfig,
      callTimeoutMs: Int,
      waitSeconds: Int
  ): Vector[String] =
    val base = AwsClientOptions.check(aws, callTimeoutMs)
    val region = if aws == null || aws.region == null then "" else aws.region
    base ++
      checkUrl("the queue URL", queueUrl, region) ++
      deadLetterQueueUrl.toVector.flatMap(checkUrl("the dead-letter queue URL", _, region)) ++
      (if config == null then Vector("the queue configuration is missing")
       else
         Option.when(config.limits.maxBatch > SqsHardMaxBatch)(
           s"maxBatch is over the SQS limit of $SqsHardMaxBatch"
         ).toVector ++
           Option.when(config.visibilityTimeout.getNano != 0)(
             "the visibility timeout must be whole seconds"
           ).toVector) ++
      Option.when(waitSeconds < 0 || waitSeconds > MaxWaitSeconds)(
        s"waitSeconds is outside 0..$MaxWaitSeconds"
      ).toVector ++
      Option.when(base.isEmpty && waitSeconds * 1000 + 1000 > callTimeoutMs)(
        "the call timeout must exceed the long-poll wait by at least one second"
      ).toVector

  def workQueue(
      aws: AwsSettings,
      queueUrl: String,
      deadLetterQueueUrl: Option[String],
      config: QueueConfig,
      callTimeoutMs: Int,
      waitSeconds: Int = 0,
      malformedBackoffSeconds: Option[Int] = None
  ): Either[Vector[String], SqsEmbeddingWorkQueue] =
    val problems = check(aws, queueUrl, deadLetterQueueUrl, config, callTimeoutMs, waitSeconds)
    if problems.nonEmpty then Left(problems)
    else
      val client = SqsClient
        .builder()
        .region(Region.of(aws.region))
        .overrideConfiguration(AwsClientOptions.clientOverride(callTimeoutMs))
        .build()
      Right(
        new SqsEmbeddingWorkQueue(
          new SdkSqsWire(client),
          config,
          queueUrl,
          deadLetterQueueUrl,
          waitSeconds,
          () => client.close(),
          malformedBackoffSeconds
        )
      )

  def retrying(
      queue: EmbeddingWorkQueue,
      policy: RetryPolicy = RetryPolicy.Default
  ): RetryingWorkQueue =
    new RetryingWorkQueue(queue, policy)
