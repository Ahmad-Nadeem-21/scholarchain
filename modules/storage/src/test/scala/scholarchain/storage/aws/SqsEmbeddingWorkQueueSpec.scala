package scholarchain.storage.aws

import java.time.{Duration, Instant}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import software.amazon.awssdk.services.sqs.model.{
  ChangeMessageVisibilityRequest,
  DeleteMessageRequest,
  GetQueueAttributesRequest,
  MessageSystemAttributeName,
  ReceiveMessageRequest,
  SendMessageBatchRequest
}

import scholarchain.core.config.AwsSettings
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.vectors.*
import scholarchain.storage.vectors.QueueFixtures.*

/** The SQS adapter's translation, error mapping, verification and factory checks with no network,
  * over [[FakeSqsWire]], which records the exact requests. Runs in `sbt check`. The behaviour
  * against the service is checked by [[SqsWorkQueueLiveSpec]] (tag `scholarchain.RequiresAws`,
  * never run by `sbt check`).
  */
class SqsEmbeddingWorkQueueSpec extends AnyFunSuite:
  import SqsFixtures.*

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)
  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private final class Rig(
      cfg: QueueConfig = config(),
      dead: Option[String] = Some(DeadUrl),
      wait: Int = 0
  ):
    var now: Instant = Instant.parse("2026-10-29T00:00:00Z")
    val wire = new FakeSqsWire(WorkUrl, DeadUrl, cfg.maxReceiveCount, () => now)
    val queue = new SqsEmbeddingWorkQueue(wire, cfg, WorkUrl, dead, wait)

  // ------------------------------------------------------------------ requests

  test("enqueue sends one batch of references: bodies are the work items, never the text") {
    val r = new Rig
    val xs = items(4)
    assert(ok(r.queue.enqueue(xs)) == EnqueueResult(4, 0))
    val sends = r.wire.requests.collect { case s: SendMessageBatchRequest => s }
    assert(sends.size == 1)
    val sent = sends.head
    assert(sent.queueUrl == WorkUrl && sent.entries.size == 4)
    assert(sent.entries.asScala.map(_.id).toVector == Vector("0", "1", "2", "3"))
    assert(sent.entries.asScala.map(_.messageBody).toVector == xs.map(_.body))
    sent.entries.asScala.foreach { e =>
      assert(e.messageBody.getBytes("UTF-8").length <= QueueLimits.Default.maxMessageBytes)
      val keys = ujson.read(e.messageBody).obj.keySet
      assert(!keys.contains("text") && keys.contains("textRef") && keys.contains("textHash"))
    }
  }

  test("enqueue checks the depth first with one GetQueueAttributes, then sends") {
    val r = new Rig
    ok(r.queue.enqueue(items(1)))
    assert(r.wire.requests.map(_.getClass.getSimpleName) ==
      Vector("GetQueueAttributesRequest", "SendMessageBatchRequest"))
  }

  test("a batch is 1 to 10 messages; a refused call makes no wire call") {
    val r = new Rig
    assert(err(r.queue.enqueue(Vector.empty)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(r.queue.enqueue(items(11))).isInstanceOf[StorageError.InvalidArgument])
    assert(err(r.queue.enqueue(null)).isInstanceOf[StorageError.InvalidArgument])
    assert(r.wire.wireCalls == 0)
  }

  test("a repeat inside one call is sent once; another text hash for the same key is refused") {
    val r = new Rig
    val a = item(doc(1))
    assert(ok(r.queue.enqueue(Vector(a, a, item(doc(2))))) == EnqueueResult(2, 1))
    assert(r.wire.sent == 2)
    val b = item(doc(1), textHash = Some(item(doc(2)).textHash))
    assert(err(r.queue.enqueue(Vector(a, b))).isInstanceOf[StorageError.IntegrityFailure])
    assert(r.wire.sent == 2, "the refused call sent nothing")
  }

  test("a standard queue keeps no memory: the same work in a later call is a second message") {
    val r = new Rig
    val a = item(doc(1))
    assert(ok(r.queue.enqueue(Vector(a))) == EnqueueResult(1, 0))
    assert(ok(r.queue.enqueue(Vector(a))) == EnqueueResult(1, 0))
    assert(r.wire.sent == 2 && ok(r.queue.depth).pending == 2)
  }

  test("the depth bound counts visible, in flight and new messages, and refuses as a whole") {
    val r = new Rig(config(maxDepth = 5))
    ok(r.queue.enqueue(items(3)))
    ok(r.queue.receive(1))
    err(r.queue.enqueue((4 to 6).toVector.map(i => item(doc(i))))) match
      case StorageError.TooLarge(_, actual, limit) => assert(actual == 6L && limit == 5L)
      case other => fail(s"expected TooLarge, got $other")
    assert(r.wire.sent == 3)
  }

  test("receive asks for the configured lease, the batch size and the receive count") {
    val r = new Rig(config(visibility = Duration.ofSeconds(45)), wait = 3)
    ok(r.queue.enqueue(items(2)))
    val got = ok(r.queue.receive(5))
    assert(got.size == 2 && got.forall(_.receiveCount == 1))
    val req = r.wire.requests.collect { case x: ReceiveMessageRequest => x }.head
    assert(req.queueUrl == WorkUrl && req.maxNumberOfMessages.intValue == 5)
    assert(req.visibilityTimeout.intValue == 45 && req.waitTimeSeconds.intValue == 3)
    assert(req.messageSystemAttributeNames.asScala.toVector ==
      Vector(MessageSystemAttributeName.APPROXIMATE_RECEIVE_COUNT))
  }

  test("receive is 1 to 10 and refuses a bad size before any call") {
    val r = new Rig
    assert(err(r.queue.receive(0)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(r.queue.receive(11)).isInstanceOf[StorageError.InvalidArgument])
    assert(r.wire.wireCalls == 0)
  }

  test("ack deletes exactly the received receipt and calls nothing else") {
    val r = new Rig
    ok(r.queue.enqueue(items(1)))
    val w = ok(r.queue.receive(1)).head
    val before = r.wire.wireCalls
    ok(r.queue.ack(w.receipt))
    val after = r.wire.requests.drop(before)
    assert(after.size == 1)
    val d = after.head.asInstanceOf[DeleteMessageRequest]
    assert(d.queueUrl == WorkUrl && d.receiptHandle == w.receipt.value)
    assert(r.wire.acks == 1)
  }

  test("release changes the visibility of the received receipt to 0 and calls nothing else") {
    val r = new Rig
    ok(r.queue.enqueue(items(1)))
    val w = ok(r.queue.receive(1)).head
    val before = r.wire.wireCalls
    ok(r.queue.release(w.receipt))
    val after = r.wire.requests.drop(before)
    assert(after.size == 1)
    val c = after.head.asInstanceOf[ChangeMessageVisibilityRequest]
    assert(c.receiptHandle == w.receipt.value && c.visibilityTimeout.intValue == 0)
    assert(ok(r.queue.receive(1)).head.receiveCount == 2, "a release costs one receive")
  }

  test("a missing, empty or over-long receipt is refused before any call") {
    val r = new Rig
    assert(err(r.queue.ack(null)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(r.queue.ack(ReceiptHandle(""))).isInstanceOf[StorageError.InvalidArgument])
    assert(
      err(r.queue.release(ReceiptHandle("x" * 1025))).isInstanceOf[StorageError.InvalidArgument]
    )
    assert(r.wire.wireCalls == 0)
  }

  test("a body the strict reader refuses is skipped, counted, never echoed and left leased") {
    val r = new Rig
    r.wire.inject("""{"text": "SECRET-BODY-TEXT"}""")
    r.wire.inject("not json at all SECRET-BODY-TEXT")
    ok(r.queue.enqueue(items(1)))
    val got = ok(r.queue.receive(10))
    assert(got.size == 1)
    assert(r.queue.malformedSkipped == 2)
    assert(ok(r.queue.depth) == QueueDepth(0, 3, 0), "the refused messages stay leased, to redrive")
  }

  // ------------------------------------------------------------------ failures

  test("throttling and 5xx are Transient; denied is permanent and says so; no echo") {
    val r = new Rig
    r.wire.failNext(1)
    val t = err(r.queue.depth)
    assert(t.isInstanceOf[StorageError.Transient])
    assert(!t.message.contains("SECRET-DETAIL"))
    assert(t.message.contains("RequestThrottled") && t.message.contains("sc-dev-embedding-work"))
  }

  test("a one-attempt rule: a failed call is exactly one wire call") {
    val r = new Rig
    r.wire.failNext(1)
    err(r.queue.receive(1))
    assert(r.wire.wireCalls == 1)
  }

  test("error classes of the service map to typed errors without the service message") {
    def failing(e: => Throwable): SqsEmbeddingWorkQueue =
      val w = new SqsWire:
        def sendMessageBatch(x: SendMessageBatchRequest) = throw e
        def receiveMessage(x: ReceiveMessageRequest) = throw e
        def acknowledgeMessage(x: DeleteMessageRequest) = throw e
        def changeMessageVisibility(x: ChangeMessageVisibilityRequest) = throw e
        def getQueueAttributes(x: GetQueueAttributesRequest) = throw e
      new SqsEmbeddingWorkQueue(w, config(), WorkUrl, None, 0)
    val rc = ReceiptHandle("rh-1")
    assert(err(failing(SqsErrors.denied).receive(1)).message.contains("access denied; permanent"))
    assert(err(failing(SqsErrors.denied).receive(1)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(failing(SqsErrors.internal).receive(1)).isInstanceOf[StorageError.Transient])
    assert(err(failing(SqsErrors.overLimit).receive(1)).isInstanceOf[StorageError.Transient])
    assert(err(failing(SqsErrors.noQueue).receive(1)).isInstanceOf[StorageError.NotFound])
    assert(err(failing(SqsErrors.badReceipt).ack(rc)).isInstanceOf[StorageError.StaleState])
    assert(err(failing(SqsErrors.notInFlight).release(rc)).isInstanceOf[StorageError.StaleState])
    assert(err(failing(SqsErrors.validation).receive(1)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(failing(new IllegalStateException("SECRET-DETAIL")).receive(1))
      .isInstanceOf[StorageError.InvalidArgument])
    Vector(
      failing(SqsErrors.denied).receive(1),
      failing(SqsErrors.badReceipt).ack(rc),
      failing(SqsErrors.noQueue).receive(1),
      failing(new IllegalStateException("SECRET-DETAIL")).receive(1)
    ).foreach(e =>
      assert(!err(e).message.contains("SECRET-DETAIL") && !err(e).message.contains("rh-1"))
    )
  }

  test("a batch with a sender-fault entry is InvalidArgument; a server-fault entry is Transient") {
    val r = new Rig
    r.wire.rejectServerSide(Set("1"))
    val t = err(r.queue.enqueue(items(3)))
    assert(t.isInstanceOf[StorageError.Transient] && t.message.contains("1 of 3"))
    assert(!t.message.contains("InternalError SECRET"))
    val tiny = new SqsEmbeddingWorkQueue(
      new FakeSqsWire(WorkUrl, DeadUrl, 3, () => Instant.EPOCH, maxMessageBytes = 100),
      config(),
      WorkUrl,
      None,
      0
    )
    err(tiny.enqueue(items(2))) match
      case StorageError.InvalidArgument(m) => assert(m.contains("sender fault"))
      case other => fail(s"expected InvalidArgument, got $other")
  }

  // ------------------------------------------------------------------ dead letters, verify

  test(
    "depth counts the dead-letter queue when it is configured; deadLetters reads without hiding"
  ) {
    val r = new Rig(config(maxReceiveCount = 1))
    ok(r.queue.enqueue(items(2)))
    val w = ok(r.queue.receive(2))
    ok(r.queue.release(w.head.receipt))
    assert(ok(r.queue.depth) == QueueDepth(0, 1, 1))
    val dead = ok(r.queue.deadLetters(5))
    assert(dead.size == 1 && dead.head.receiveCount == 1 && dead.head.reason.contains("1 times"))
    val req = r.wire.requests.collect { case x: ReceiveMessageRequest => x }.last
    assert(req.queueUrl == DeadUrl && req.visibilityTimeout.intValue == 0)
    assert(ok(r.queue.deadLetters(5)).size == 1, "nothing left the dead-letter queue")
    assert(r.queue.observesDeadLetters)
  }

  test("without a dead-letter queue URL deadLetters says so and depth reports none") {
    val r = new Rig(dead = None)
    assert(!r.queue.observesDeadLetters)
    assert(err(r.queue.deadLetters(1)).isInstanceOf[StorageError.InvalidArgument])
    assert(ok(r.queue.depth).deadLettered == 0)
    assert(err(r.queue.deadLetters(0)).isInstanceOf[StorageError.InvalidArgument])
  }

  test("verify compares the queue's visibility timeout and redrive policy with the configuration") {
    val cfg = config(maxReceiveCount = 3, visibility = Duration.ofSeconds(300))
    def verify(vis: String, redrive: Option[String]) =
      val r = new Rig(cfg)
      r.wire.queueVisibility = vis
      r.wire.redrivePolicy = redrive
      r.queue.verify()
    val good =
      """{"deadLetterTargetArn":"arn:aws:sqs:us-east-1:123456789012:q-dlq","maxReceiveCount":3}"""
    assert(verify("300", Some(good)).isRight)
    assert(verify("300", Some(good.replace(":3}", ":\"3\"}"))).isRight, "the service may quote it")
    assert(err(verify("30", Some(good))).message.contains("30 s"))
    assert(err(verify("300", None)).message.contains("no redrive policy"))
    assert(err(verify(
      "300",
      Some(good.replace(":3}", ":5}"))
    )).message.contains("maxReceiveCount is 5"))
    assert(err(verify(
      "300",
      Some("""{"maxReceiveCount":3}""")
    )).message.contains("no dead-letter queue"))
    assert(err(verify("300", Some("{broken"))).message.contains("maxReceiveCount"))
    assert(err(verify("x", Some(good))).message.contains("no visibility timeout"))
  }

  // ------------------------------------------------------------------ factory, retry

  private val aws = AwsSettings("us-east-1", "123456789012")
  private val cfg = config()

  test("the factory refuses bad URLs, Regions, waits, timeouts and batch sizes; it makes no call") {
    def problems(
        url: String = WorkUrl,
        dead: Option[String] = None,
        c: QueueConfig = cfg,
        timeout: Int = 30000,
        wait: Int = 0,
        a: AwsSettings = aws
    ) = SqsAdapters.check(a, url, dead, c, timeout, wait)
    assert(problems().isEmpty)
    assert(problems(dead = Some(DeadUrl)).isEmpty)
    assert(problems(url = "http://sqs.us-east-1.amazonaws.com/123456789012/q").nonEmpty)
    assert(problems(url = WorkUrl + ".fifo").exists(_.contains("FIFO")))
    assert(problems(url =
      "https://sqs.eu-west-1.amazonaws.com/123456789012/q"
    ).exists(_.contains("Region")))
    assert(problems(url = null).nonEmpty)
    assert(problems(dead = Some("nope")).exists(_.contains("dead-letter")))
    assert(problems(wait = 21).nonEmpty && problems(wait = -1).nonEmpty)
    assert(problems(wait = 20, timeout = 20500).nonEmpty, "the timeout must outlast the long poll")
    assert(problems(wait = 20, timeout = 30000).isEmpty)
    assert(problems(timeout = 10).nonEmpty)
    assert(problems(a = AwsSettings("", "")).nonEmpty)
    val wide = config(limits = QueueLimits.Default.copy(maxBatch = 11))
    assert(problems(c = wide).exists(_.contains("SQS limit")))
    val fractional = config(visibility = Duration.ofMillis(1500))
    assert(problems(c = fractional).exists(_.contains("whole seconds")))
    assert(SqsAdapters.workQueue(aws, "nope", None, cfg, 30000).isLeft)
    assert(SqsAdapters.workQueue(null, WorkUrl, None, cfg, 30000).isLeft)
  }

  test("queue names come from the URL and nothing else") {
    assert(SqsAdapters.queueName(WorkUrl) == "sc-dev-embedding-work")
    assert(SqsAdapters.queueName("garbage SECRET") == "unknown-queue")
    assert(SqsAdapters.queueName(null) == "unknown-queue")
  }

  test("the retry decorator retries Transient only, within its bound, and counts") {
    val r = new Rig
    val q = SqsAdapters.retrying(r.queue, RetryPolicy.NoWait)
    r.wire.failNext(2)
    assert(q.depth.isRight && q.retries == 2)
    r.wire.failNext(10)
    assert(q.depth.isLeft && q.exhaustedCalls == 1 && q.retries == 2 + 3)
    r.wire.failNext(0)
    val stale = q.ack(ReceiptHandle("nope"))
    assert(stale.left.exists(_.isInstanceOf[StorageError.StaleState]))
    assert(q.retries == 5, "a stale receipt is final")
  }

  test("the wire seam has exactly the five calls of the adapter and no administrative call") {
    val names = classOf[SqsWire].getMethods.map(_.getName).toSet
    assert(
      names == Set(
        "sendMessageBatch",
        "receiveMessage",
        "acknowledgeMessage",
        "changeMessageVisibility",
        "getQueueAttributes"
      )
    )
    val bad = Set("purge", "create", "delete", "remove", "tag", "policy", "attributes", "reset")
    assert(names.forall(n =>
      !bad.exists(b => n.toLowerCase.contains(b) && n != "getQueueAttributes")
    ))
  }
