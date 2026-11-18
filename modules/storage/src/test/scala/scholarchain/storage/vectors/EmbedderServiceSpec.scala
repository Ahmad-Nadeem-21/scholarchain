package scholarchain.storage.vectors

import java.time.{Duration, Instant}
import java.util.concurrent.ConcurrentLinkedQueue

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.RunScope
import scholarchain.core.modelcall.{ModelCallError, TextEmbedder}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.s3.SummaryTextCheck
import scholarchain.storage.vectors.QueueFixtures.config
import scholarchain.storage.vectors.VectorFixtures.*

/** FIXTURE data throughout: the embedder service (Phase 15) over the in-process queue, the
  * in-memory vector store and the deterministic embedder. The enqueue mode and the service are
  * exercised together, because the vectors must be the ones the batch loader writes.
  */
class EmbedderServiceSpec extends AnyFunSuite:

  private val T0 = Instant.parse("2026-11-12T10:00:00Z")

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  /** No real waiting: the poison back-off is 10 s of fake time, the transient one 5 s. */
  private val Fast = EmbedderSettings(
    concurrency = 1,
    receiveBatch = 5,
    transientBackoff = Duration.ofSeconds(5),
    poisonBackoff = Duration.ofSeconds(10),
    emptyPollPause = Duration.ZERO,
    idleExit = None,
    maxConsecutiveReceiveFailures = 3,
    metricsEvery = Duration.ofSeconds(30)
  )

  private final class Setup(
      visibility: Duration = Duration.ofSeconds(30),
      maxReceive: Int = 3,
      maxDepth: Int = 50,
      val settings: EmbedderSettings = Fast,
      withTexts: Boolean = true
  ):
    val d = new Deployment
    val v = vectorRun()
    if withTexts then ok(d.loadTexts(v))
    @volatile var now: Instant = T0
    val queue = new InMemoryEmbeddingWorkQueue(
      config(maxDepth = maxDepth, maxReceiveCount = maxReceive, visibility = visibility),
      () => now
    )
    val logs = new ConcurrentLinkedQueue[String]
    def logged: String = logs.asScala.mkString("\n")

    def enqueuer(
        q: EmbeddingWorkQueue = queue,
        texts: SummaryTextCheck = if withTexts then d.realTexts else assumeTexts(d.l)
    ) = new EmbeddingEnqueuer(
      v.run.store,
      v.source,
      d.l,
      d.admin,
      d.vectors,
      Model,
      texts,
      q,
      RetryPolicy.NoWait
    )

    def enqueue(max: Int, ignoreStored: Boolean = false): EnqueueReport =
      ok(enqueuer().enqueue(v.run.outputRoot, max, ignoreStored))

    def service(
        q: EmbeddingWorkQueue = queue,
        embedder: TextEmbedder = d.embedder,
        layout: VectorLayout = d.l,
        texts: EmbeddingTextSource = new ObjectStoreEmbeddingTextSource(d.textStore),
        settings: EmbedderSettings = settings
    ): EmbedderService =
      new EmbedderService(
        q,
        embedder,
        texts,
        d.vectors,
        layout,
        settings,
        RetryPolicy.NoWait,
        () => now,
        line => { logs.add(line); () },
        _ => ()
      )

    /** Polls until a poll receives nothing. */
    def drain(s: EmbedderService, limit: Int = 30): Int =
      var total = 0
      var n = s.pollOnce()
      var rounds = 0
      while n > 0 && rounds < limit do
        total += n
        n = s.pollOnce()
        rounds += 1
      total

    def storedKeys: Vector[String] =
      VectorIndexType.values.toVector.flatMap(t => d.vectors.keys(d.l.indexRef(t)))

    def summaryIds: Vector[String] = v.rows.map(_("summaryId").str)

  // ------------------------------------------------------------------ happy path

  test("enqueue then embed: every summary becomes one vector, every message is acknowledged") {
    val s = new Setup
    val r = s.enqueue(10)
    assert(r.enqueued == 5 && r.duplicates == 0 && r.alreadyStored == 0 && r.recordsInRun == 5)
    assert(s.queue.sent == 5)
    val svc = s.service()
    assert(s.drain(svc) == 5)
    assert(s.queue.acks == 5 && ok(s.queue.depth) == QueueDepth(0, 0, 0))
    assert(s.storedKeys.sorted == s.summaryIds.sorted)
    assert(s.d.embedder.calls == 5 && svc.metrics.embedded == 5 && svc.metrics.putVectors == 5)
    assert(svc.metrics.poisoned == 0 && svc.metrics.retries == 0 && svc.metrics.acked == 5)
    // identifiers and counts only: no summary text, no receipt handle in the log
    assert(!s.logged.contains("Researcher profile text") && !s.logged.contains("rh-"))
  }

  test("the vectors are identical to the batch loader's for the same run") {
    val s = new Setup
    s.enqueue(10)
    s.drain(s.service())
    val batch = new Deployment
    ok(batch.loadTexts(s.v))
    ok(batch.load(s.v).result)
    VectorIndexType.values.foreach { t =>
      val ref = s.d.l.indexRef(t)
      assert(s.d.vectors.keys(ref) == batch.vectors.keys(ref))
      s.d.vectors.keys(ref).foreach { k =>
        val a = s.d.vectors.stored(ref, k).get
        val b = batch.vectors.stored(ref, k).get
        assert(a.embedding == b.embedding, s"embedding of $k")
        assert(a.metadata == b.metadata, s"metadata of $k")
      }
    }
  }

  test("the batch loader after the embedder finds every vector unchanged: no embed, no put") {
    val s = new Setup
    s.enqueue(10)
    s.drain(s.service())
    val calls = s.d.embedder.calls
    val puts = s.d.vectors.putCalls
    val report = ok(s.d.loader(s.v, s.d.realTexts).load(s.v.run.outputRoot).result)
    assert(report.embedCalls == 0 && report.putCalls == 0)
    assert(s.d.embedder.calls == calls && s.d.vectors.putCalls == puts)
    assert(report.counts.unchanged == 5)
  }

  // ------------------------------------------------------------------ enqueue mode

  test("enqueue is bounded by max items and deterministic: the first summary IDs in order") {
    val s = new Setup
    val r = s.enqueue(3)
    assert(r.enqueued == 3 && s.queue.sent == 3 && ok(s.queue.depth).visible == 3)
    s.drain(s.service())
    assert(s.storedKeys.sorted == s.summaryIds.sorted.take(3))
    // the same call on a fresh queue picks the same three
    val s2 = new Setup
    s2.enqueue(3)
    s2.drain(s2.service())
    assert(s2.storedKeys.sorted == s.storedKeys.sorted)
  }

  test("enqueue refuses a bad bound before it sends anything") {
    val s = new Setup(maxDepth = 4)
    assert(err(s.enqueuer().enqueue(
      s.v.run.outputRoot,
      0
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(
      err(s.enqueuer().enqueue(s.v.run.outputRoot, EmbeddingEnqueuer.MaxItems + 1))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(err(s.enqueuer().enqueue(s.v.run.outputRoot, 5)).isInstanceOf[StorageError.TooLarge])
    assert(s.queue.sent == 0)
  }

  test(
    "enqueue is idempotent: repeats collapse, stored vectors are skipped, ignore-stored forces"
  ) {
    val s = new Setup
    assert(s.enqueue(3).enqueued == 3)
    val again = s.enqueue(3)
    assert(again.enqueued == 0 && again.duplicates == 3 && s.queue.sent == 3)
    s.drain(s.service())
    assert(s.storedKeys.size == 3)
    // three are stored: the next call skips them and takes the two that are left
    val rest = s.enqueue(5)
    assert(rest.alreadyStored == 3 && rest.enqueued == 2)
    s.drain(s.service())
    assert(s.storedKeys.size == 5)
    val calls = s.d.embedder.calls
    val none = s.enqueue(5)
    assert(none.enqueued == 0 && none.alreadyStored == 5)
    // forced: five messages, answered by the service without one embedding call or put
    val puts = s.d.vectors.putCalls
    val forced = s.enqueue(5, ignoreStored = true)
    assert(forced.enqueued == 5)
    val svc = s.service()
    s.drain(svc)
    assert(s.d.embedder.calls == calls && s.d.vectors.putCalls == puts)
    assert(svc.metrics.unchanged == 5 && svc.metrics.acked == 5)
  }

  test("enqueue refuses the whole call when a stored vector conflicts with a record (law 3)") {
    val s = new Setup
    s.enqueue(5)
    s.drain(s.service())
    val key = s.summaryIds.head
    val t = VectorIndexType.values.find(t => s.d.vectors.keys(s.d.l.indexRef(t)).contains(key)).get
    val ref = s.d.l.indexRef(t)
    val stored = s.d.vectors.stored(ref, key).get
    val md = VectorMetadata.fromJson(stored.metadata.obj).toOption.get
    s.d.vectors.seed(
      ref,
      Vector(VectorToPut(key, stored.embedding.get, md.copy(textHash = ZeroHash)))
    )
    val sent = s.queue.sent
    val e = err(s.enqueuer().enqueue(s.v.run.outputRoot, 5))
    assert(e.isInstanceOf[StorageError.IntegrityFailure] && s.queue.sent == sent)
  }

  test("enqueue refuses a record whose text object is missing, and sends nothing") {
    val s = new Setup(withTexts = false)
    val e = err(
      new EmbeddingEnqueuer(
        s.v.run.store,
        s.v.source,
        s.d.l,
        s.d.admin,
        s.d.vectors,
        Model,
        s.d.realTexts,
        s.queue,
        RetryPolicy.NoWait
      ).enqueue(s.v.run.outputRoot, 5)
    )
    assert(e.isInstanceOf[StorageError.NotFound] && s.queue.sent == 0)
  }

  // ------------------------------------------------------------------ redelivery after a kill

  /** A queue whose acknowledgements never arrive: the task died after its put. */
  private final class AckLost(inner: InMemoryEmbeddingWorkQueue) extends EmbeddingWorkQueue:
    def config: QueueConfig = inner.config
    def enqueue(items: Vector[EmbeddingWorkItem]) = inner.enqueue(items)
    def receive(max: Int) = inner.receive(max)
    def ack(r: ReceiptHandle) = Left(StorageError.Transient("the task was killed"))
    def release(r: ReceiptHandle) = inner.release(r)
    def changeLease(r: ReceiptHandle, t: Duration) = inner.changeLease(r, t)
    def depth = inner.depth
    def deadLetters(max: Int) = inner.deadLetters(max)

  test("redelivery after a kill (put done, ack lost) writes nothing new and embeds nothing") {
    val s = new Setup
    s.enqueue(5)
    val killed = s.service(q = new AckLost(s.queue))
    assert(killed.pollOnce() == 5)
    assert(killed.metrics.ackFailures == 5 && s.queue.acks == 0)
    assert(s.storedKeys.size == 5 && s.d.embedder.calls == 5)
    val before = s.storedKeys.map(k =>
      k -> VectorIndexType.values.flatMap(t => s.d.vectors.stored(s.d.l.indexRef(t), k)).head
    ).toMap
    // the leases run out; a fresh task receives the messages again
    s.now = s.now.plusSeconds(31)
    val fresh = s.service()
    assert(s.drain(fresh) == 5)
    assert(fresh.metrics.redelivered == 5 && fresh.metrics.unchanged == 5)
    assert(s.queue.acks == 5 && ok(s.queue.depth) == QueueDepth(0, 0, 0))
    assert(s.d.embedder.calls == 5, "no second embedding call")
    assert(s.d.vectors.vectorsPut == 5, "no second put")
    assert(s.storedKeys.size == 5, "no duplicate")
    s.storedKeys.foreach { k =>
      val after = VectorIndexType.values.flatMap(t => s.d.vectors.stored(s.d.l.indexRef(t), k)).head
      assert(after == before(k), s"vector $k is untouched")
    }
  }

  // ------------------------------------------------------------------ poison

  test("a poison message is not deleted, is attempted once per delivery, then goes to the DLQ") {
    val s = new Setup(withTexts = false)
    s.enqueue(1) // texts assumed present at enqueue; the service cannot read them
    val svc = s.service()
    (1 to 3).foreach { n =>
      assert(svc.pollOnce() == 1, s"delivery $n")
      s.now = s.now.plusSeconds(11)
    }
    assert(svc.metrics.poisoned == 3 && s.queue.acks == 0 && svc.metrics.acked == 0)
    assert(svc.pollOnce() == 0, "no fourth delivery: the redrive moved it")
    assert(ok(s.queue.depth) == QueueDepth(0, 0, 1))
    assert(s.d.vectors.vectorsPut == 0 && s.d.embedder.calls == 0)
    assert(s.logged.contains("poison code="))
    assert(ok(s.queue.deadLetters(10)).head.receiveCount == 3)
  }

  test("a poison message does not hold up the healthy ones next to it") {
    val s = new Setup
    s.enqueue(5)
    val doomed = s.summaryIds.sorted.head
    s.d.embedder.rejectText(
      s.v.rows.find(_("summaryId").str == doomed).get("text").str,
      ModelCallError.Permanent("the model refuses this text")
    )
    val svc = s.service()
    s.drain(svc)
    assert(svc.metrics.acked == 4 && svc.metrics.poisoned == 1)
    assert(svc.metrics.poisonCodes == Map("EmbedRefused" -> 1L))
    assert(s.storedKeys.size == 4 && !s.storedKeys.contains(doomed))
    assert(ok(s.queue.depth).pending == 1, "the refused one stays in the queue")
  }

  test("a message for another model, or without metadata, is poison (law 3)") {
    val s = new Setup
    val other = modelOf("other-model", "v9", 8)
    val noMeta = QueueFixtures.item(QueueFixtures.doc(1))
    val foreign = QueueFixtures.item(QueueFixtures.doc(2), model = other)
    ok(s.queue.enqueue(Vector(noMeta, foreign)))
    val svc = s.service()
    s.drain(svc)
    assert(svc.metrics.poisonCodes == Map("NoMetadata" -> 1L, "ModelMismatch" -> 1L))
    assert(s.d.embedder.calls == 0 && s.d.vectors.vectorsPut == 0 && s.queue.acks == 0)
  }

  test("a text outside this deployment's summary prefix is never read") {
    val s = new Setup
    s.enqueue(5)
    val scoped = new ScopedEmbeddingTextSource(
      new ObjectStoreEmbeddingTextSource(s.d.textStore),
      "some-other-bucket",
      "semantic-context/env=dev/summaries/"
    )
    val svc = s.service(texts = scoped)
    s.drain(svc)
    assert(svc.metrics.poisonCodes == Map("InvalidArgument" -> 5L))
    assert(s.d.embedder.calls == 0 && s.storedKeys.isEmpty)
  }

  test("a stored vector under the same key with other key-bound metadata is never overwritten") {
    val s = new Setup
    s.enqueue(5)
    s.drain(s.service())
    val key = s.summaryIds.head
    val t = VectorIndexType.values.find(t => s.d.vectors.keys(s.d.l.indexRef(t)).contains(key)).get
    val ref = s.d.l.indexRef(t)
    val stored = s.d.vectors.stored(ref, key).get
    val md = VectorMetadata.fromJson(stored.metadata.obj).toOption.get
    val alien = VectorToPut(key, stored.embedding.get, md.copy(textHash = ZeroHash))
    s.d.vectors.seed(ref, Vector(alien))
    s.enqueue(5, ignoreStored = true)
    val svc = s.service()
    s.drain(svc)
    assert(svc.metrics.poisonCodes == Map("KeyConflict" -> 1L))
    assert(s.d.vectors.stored(ref, key).get.metadata == alien.metadata.toJson)
  }

  // ------------------------------------------------------------------ rewrite with the stored embedding

  test("same model, other metadata: the stored embedding is put again, nothing is embedded") {
    val s = new Setup
    s.enqueue(5)
    s.drain(s.service())
    val key = s.summaryIds.head
    val t = VectorIndexType.values.find(t => s.d.vectors.keys(s.d.l.indexRef(t)).contains(key)).get
    val ref = s.d.l.indexRef(t)
    val stored = s.d.vectors.stored(ref, key).get
    val md = VectorMetadata.fromJson(stored.metadata.obj).toOption.get
    s.d.vectors.seed(
      ref,
      Vector(VectorToPut(key, stored.embedding.get, md.copy(runId = md.runId + "-old")))
    )
    val calls = s.d.embedder.calls
    assert(s.enqueue(5).enqueued == 1)
    val svc = s.service()
    s.drain(svc)
    assert(svc.metrics.reused == 1 && svc.metrics.embedded == 0 && s.d.embedder.calls == calls)
    val after = s.d.vectors.stored(ref, key).get
    assert(after.metadata == stored.metadata && after.embedding == stored.embedding)
  }

  // ------------------------------------------------------------------ transient faults

  test("a throttled embedder is retried within the bound and counted") {
    val s = new Setup
    s.enqueue(5)
    s.d.embedder.failNext(2)
    val svc = s.service()
    s.drain(svc)
    assert(svc.metrics.retries == 2 && svc.metrics.embedCalls == 7)
    assert(svc.metrics.acked == 5 && svc.metrics.poisoned == 0 && svc.metrics.transientAborts == 0)
    assert(s.storedKeys.size == 5)
  }

  test("a throttle that outlasts the retries deletes nothing, poisons nothing, and heals") {
    val s = new Setup
    s.enqueue(5)
    s.d.embedder.failNext(100)
    val svc = s.service()
    assert(svc.pollOnce() == 5)
    assert(svc.metrics.transientAborts == 5 && svc.metrics.poisoned == 0 && svc.metrics.acked == 0)
    assert(s.d.embedder.calls == 4, "the bounded policy: four tries, then the batch is given back")
    assert(ok(s.queue.depth) == QueueDepth(0, 5, 0))
    // Bedrock recovers; the back-off ends
    s.d.embedder.failNext(0)
    s.now = s.now.plusSeconds(6)
    assert(s.drain(svc) == 5)
    assert(svc.metrics.acked == 5 && svc.metrics.redelivered == 5 && s.storedKeys.size == 5)
    assert(ok(s.queue.depth) == QueueDepth(0, 0, 0))
  }

  test("a transient S3 Vectors fault on the put is retried; one that outlasts the retries is not") {
    val s = new Setup
    s.enqueue(5)
    s.d.vectors.injectPutFaults(2)
    val svc = s.service()
    s.drain(svc)
    assert(svc.metrics.acked == 5 && svc.metrics.retries == 2)
    val s2 = new Setup
    s2.enqueue(5)
    s2.d.vectors.injectPutFaults(1000)
    val svc2 = s2.service()
    assert(svc2.pollOnce() == 5)
    assert(svc2.metrics.acked == 0 && svc2.metrics.transientAborts == 5)
    assert(s2.storedKeys.isEmpty && ok(s2.queue.depth).pending == 5)
  }

  test(
    "a vector the index refuses is isolated by halving and left to the DLQ; the rest is stored"
  ) {
    val s = new Setup
    s.enqueue(5)
    val bad = s.summaryIds.sorted.last
    s.d.vectors.poison(bad)
    val svc = s.service(settings = Fast.copy(receiveBatch = 5))
    s.drain(svc)
    assert(svc.metrics.poisonCodes == Map("InvalidArgument" -> 1L))
    assert(svc.metrics.acked == 4 && !s.storedKeys.contains(bad))
  }

  // ------------------------------------------------------------------ shutdown

  test("SIGTERM: finished work is written and acknowledged, the rest is released at once") {
    val s = new Setup
    s.enqueue(5)
    var svcRef: EmbedderService = null
    val stopOnFirst = new TextEmbedder:
      def model = Model
      def embed(text: String) =
        if svcRef != null then svcRef.stop()
        s.d.embedder.embed(text)
    val svc = s.service(embedder = stopOnFirst)
    svcRef = svc
    assert(svc.pollOnce() == 5)
    assert(svc.isStopping)
    assert(svc.metrics.acked == 1 && svc.metrics.shutdownReleased == 4)
    assert(ok(s.queue.depth) == QueueDepth(4, 0, 0), "released at once, not left to the lease")
    assert(svc.pollOnce() == 0, "a stopping service receives nothing")
    // a fresh task finishes the rest; nothing is duplicated or embedded twice
    val fresh = s.service()
    assert(s.drain(fresh) == 4)
    assert(s.storedKeys.size == 5 && s.d.embedder.calls == 5 && s.d.vectors.vectorsPut == 5)
    assert(ok(s.queue.depth) == QueueDepth(0, 0, 0))
  }

  test("run: two workers drain the queue, the idle exit ends the run, the metrics line is logged") {
    val s = new Setup
    s.enqueue(5)
    val svc = s.service(settings = Fast.copy(concurrency = 2, idleExit = Some(Duration.ZERO)))
    val outcome = svc.run()
    assert(outcome == EmbedderOutcome("idle", None))
    assert(svc.awaitStopped(1000))
    assert(s.storedKeys.size == 5 && svc.metrics.acked == 5 && s.d.embedder.calls == 5)
    assert(s.logged.contains("metrics received=5"), s.logged)
  }

  test("run: stop() from another thread ends a service that has nothing to do") {
    val s = new Setup
    val svc = s.service()
    val t = new Thread(() =>
      Thread.sleep(300)
      svc.stop()
    )
    t.start()
    val outcome = svc.run()
    assert(outcome.reason == "stopped" && outcome.fatal.isEmpty)
    t.join()
  }

  test("an error that is not about one message stops the service and releases the batch") {
    val s = new Setup
    s.enqueue(5)
    // the service looks in indexes of another scope: they do not exist in the store
    val svc = s.service(layout = layout(RunScope.Full), settings = Fast.copy(idleExit = None))
    val outcome = svc.run()
    assert(outcome.fatal.exists(_.isInstanceOf[StorageError.NotFound]), outcome.toString)
    assert(svc.metrics.acked == 0 && s.d.embedder.calls == 0)
    assert(ok(s.queue.depth).inFlight == 0, "released, not left to the lease")
  }

  test("a receive that keeps failing stops the service with that error") {
    val s = new Setup
    s.queue.failNext(100)
    val svc = s.service()
    val outcome = svc.run()
    assert(outcome.fatal.exists(_.transient), outcome.toString)
    assert(svc.metrics.receiveFailures == 3)
  }

  // ------------------------------------------------------------------ lease extension

  test("a slow batch keeps its leases: they are extended before half the timeout is spent") {
    val s = new Setup(visibility = Duration.ofSeconds(30))
    s.enqueue(5)
    // every embedding call takes 20 s of fake time: 100 s in all, over three lease lengths
    val slow = new TextEmbedder:
      def model = Model
      def embed(text: String) =
        s.now = s.now.plusSeconds(20)
        s.d.embedder.embed(text)
    val svc = s.service(embedder = slow)
    assert(svc.pollOnce() == 5)
    assert(svc.metrics.leaseRenewals > 0 && s.queue.leaseChanges > 0)
    assert(svc.metrics.acked == 5 && svc.metrics.ackFailures == 0 && svc.metrics.redelivered == 0)
    assert(s.storedKeys.size == 5 && ok(s.queue.depth) == QueueDepth(0, 0, 0))
  }

  test("settings are validated") {
    assert(EmbedderSettings.check(Fast).isEmpty)
    assert(EmbedderSettings.check(Fast.copy(concurrency = 0)).nonEmpty)
    assert(EmbedderSettings.check(Fast.copy(concurrency = 9)).nonEmpty)
    assert(EmbedderSettings.check(Fast.copy(receiveBatch = 11)).nonEmpty)
    assert(EmbedderSettings.check(Fast.copy(poisonBackoff = Duration.ofSeconds(-1))).nonEmpty)
    val s = new Setup
    val bad = s.service(settings = Fast.copy(concurrency = 0)).run()
    assert(bad.fatal.exists(_.isInstanceOf[StorageError.Invalid]))
  }

  private val ZeroHash = "sha256:" + "0" * 64
