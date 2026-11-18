package scholarchain.storage.aws

import java.time.{Duration, Instant}

import org.scalatest.funsuite.AnyFunSuite

import software.amazon.awssdk.services.sqs.model.ChangeMessageVisibilityRequest

import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.vectors.*
import scholarchain.storage.vectors.VectorFixtures.*

/** FIXTURE data: the enqueue mode and the embedder service through the REAL SQS adapter code over
  * the SQS model ([[FakeSqsWire]]). A standard queue has no de-duplication across calls, so these
  * cases cover what the in-process queue cannot: duplicate deliveries of one work key, and a body
  * the strict reader refuses.
  */
class SqsEmbedderPathSpec extends AnyFunSuite:

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private val Cfg: QueueConfig =
    QueueConfig.of(100, 3, Duration.ofSeconds(300)).fold(
      e => throw new AssertionError(e.message),
      identity
    )

  private val Fast = EmbedderSettings(
    1,
    5,
    Duration.ofSeconds(5),
    Duration.ofSeconds(10),
    Duration.ZERO,
    None,
    3,
    Duration.ofSeconds(30)
  )

  private final class Setup(malformedBackoff: Option[Int] = None):
    val d = new Deployment
    val v = vectorRun()
    ok(d.loadTexts(v))
    @volatile var now: Instant = Instant.parse("2026-11-12T10:00:00Z")
    val wire = new FakeSqsWire(
      SqsFixtures.WorkUrl,
      SqsFixtures.DeadUrl,
      Cfg.maxReceiveCount,
      () => now,
      maxMessageBytes = Cfg.limits.maxMessageBytes + Cfg.limits.maxMetadataBytes
    )
    val queue = new SqsEmbeddingWorkQueue(
      wire,
      Cfg,
      SqsFixtures.WorkUrl,
      Some(SqsFixtures.DeadUrl),
      0,
      () => (),
      malformedBackoff
    )
    def enqueuer = new EmbeddingEnqueuer(
      v.run.store,
      v.source,
      d.l,
      d.admin,
      d.vectors,
      Model,
      d.realTexts,
      queue,
      RetryPolicy.NoWait
    )
    def service = new EmbedderService(
      queue,
      d.embedder,
      new ObjectStoreEmbeddingTextSource(d.textStore),
      d.vectors,
      d.l,
      Fast,
      RetryPolicy.NoWait,
      () => now,
      _ => (),
      _ => ()
    )
    def stored: Int = VectorIndexType.values.map(t => d.vectors.keys(d.l.indexRef(t)).size).sum
    def drain(s: EmbedderService): Unit =
      var n = s.pollOnce()
      var rounds = 0
      while n > 0 && rounds < 30 do
        n = s.pollOnce()
        rounds += 1

  test("version 2 messages go through the SQS adapter and come out as the same vectors") {
    val s = new Setup
    val r = ok(s.enqueuer.enqueue(s.v.run.outputRoot, 10))
    assert(r.enqueued == 5 && s.wire.sent == 5 && r.largestMessageBytes > 0)
    // every body is a version 2 item: references and compact metadata, not the text
    s.wire.bodies.foreach { b =>
      assert(b.contains("embedding-work-item-v2") && !b.contains("Researcher profile text"))
      assert(EmbeddingWorkItem.fromJson(b, Cfg.limits).exists(_.metadata.isDefined))
    }
    val svc = s.service
    s.drain(svc)
    assert(s.stored == 5 && s.wire.acks == 5 && svc.metrics.acked == 5)
    assert(ok(s.queue.depth).pending == 0)
  }

  test("a standard queue delivers the same work twice: one vector, no second embedding call") {
    val s = new Setup
    ok(s.enqueuer.enqueue(s.v.run.outputRoot, 10))
    // a standard queue cannot recognise the key sent before: the second call sends 5 more messages
    val again = ok(s.enqueuer.enqueue(s.v.run.outputRoot, 10, ignoreStored = true))
    assert(again.enqueued == 5 && s.wire.sent == 10)
    val svc = s.service
    s.drain(svc)
    assert(s.stored == 5 && s.wire.acks == 10 && svc.metrics.acked == 10)
    assert(s.d.embedder.calls == 5, "each text is embedded once")
    assert(svc.metrics.poisoned == 0)
  }

  test("a body the strict reader refuses is never deleted and reaches the DLQ at maxReceiveCount") {
    val s = new Setup(malformedBackoff = Some(0))
    s.wire.inject("""{"version":"embedding-work-item-v2","text":"the whole text"}""")
    val svc = s.service
    (1 to 3).foreach(_ => svc.pollOnce())
    assert(s.queue.malformedSkipped == 3)
    assert(s.wire.acks == 0)
    assert(ok(s.queue.depth).deadLettered == 1, "three receives, then the redrive")
    assert(svc.pollOnce() == 0)
    // the lease was cut to the back-off each time, not left at 300 s
    val cuts = s.wire.requests.collect { case r: ChangeMessageVisibilityRequest => r }
    assert(cuts.size == 3 && cuts.forall(_.visibilityTimeout().intValue == 0))
  }

  test("without a back-off a refused body stays leased for the whole visibility timeout") {
    val s = new Setup
    s.wire.inject("not json")
    val svc = s.service
    svc.pollOnce()
    assert(s.queue.malformedSkipped == 1)
    svc.pollOnce()
    assert(s.queue.malformedSkipped == 1, "still leased: not received again")
    assert(s.wire.requests.collect { case r: ChangeMessageVisibilityRequest => r }.isEmpty)
  }

  test("changeLease asks SQS for whole seconds, rounded up, and refuses a negative lease") {
    val s = new Setup
    ok(s.enqueuer.enqueue(s.v.run.outputRoot, 1))
    val got = ok(s.queue.receive(1)).head
    ok(s.queue.changeLease(got.receipt, Duration.ofMillis(1500)))
    val asked = s.wire.requests.collect { case r: ChangeMessageVisibilityRequest => r }.last
    assert(asked.visibilityTimeout().intValue == 2)
    assert(
      s.queue.changeLease(got.receipt, Duration.ofSeconds(-1)).left.exists(
        _.isInstanceOf[StorageError.InvalidArgument]
      )
    )
  }
