package scholarchain.storage.vectors

import java.time.Instant

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.modelcall.{DeterministicTextEmbedder, ModelCallError, TextEmbedder}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.Fixtures
import scholarchain.storage.s3.InMemoryObjectStore
import scholarchain.storage.vectors.QueueFixtures.*
import scholarchain.storage.vectors.VectorFixtures.*

/** The bounded embedding worker over the work queue: it reads each text by reference, embeds it
  * through the core port, acknowledges, and keeps the numbers the ledger needs.
  */
class EmbeddingWorkerSpec extends AnyFunSuite:

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private val Docs5 = (1 to 5).toVector.map(doc(_))

  /** The texts of the generated documents, by summary ID, hash-checked as a real source would. */
  private def source(ds: Vector[Doc] = Docs5): EmbeddingTextSource =
    val byId = ds.map(d => summaryId(d) -> d.text).toMap
    new EmbeddingTextSource:
      def text(item: EmbeddingWorkItem): Either[StorageError, String] =
        byId.get(item.summaryId).toRight[StorageError](StorageError.NotFound(item.textRef.uri))
          .flatMap(EmbeddingTextSource.verified(item, _))

  private final class Setup(
      cfg: QueueConfig = config(),
      val embedder: DeterministicTextEmbedder = new DeterministicTextEmbedder(Model),
      poison: Option[String] = None,
      texts: EmbeddingTextSource = source(),
      retry: RetryPolicy = RetryPolicy.NoWait,
      poll: Int = EmbeddingWorker.DefaultPollBudget
  ):
    val queue = new InMemoryEmbeddingWorkQueue(cfg, () => Instant.parse("2026-10-29T00:00:00Z"))
    val counters = new WorkerCounters
    val worker = new EmbeddingWorker(
      queue,
      poison.fold[TextEmbedder](embedder)(p => throwingOn(embedder, p)),
      texts,
      retry,
      pollBudget = poll
    )
    def send(ds: Vector[Doc] = Docs5): Unit =
      ds.map(item(_)).grouped(10).foreach(g => ok(queue.enqueue(g)))
    def drain(): Either[StorageError, DrainResult] = worker.drain(counters)

  test("drain embeds every item by reference, acknowledges it and leaves the queue empty") {
    val s = new Setup
    s.send()
    val r = ok(s.drain())
    assert(r.embedded.size == 5 && r.refused.isEmpty && r.deadLettered.isEmpty)
    r.embedded.foreach { (i, v) =>
      val text = Docs5.find(d => summaryId(d) == i.summaryId).get.text
      assert(v == DeterministicTextEmbedder.vectorFor(Model, text, Model.dimension))
    }
    assert(ok(s.queue.depth) == QueueDepth(0, 0, 0))
    assert(s.counters.embedCalls == 5 && s.counters.acknowledged == 5)
    assert(s.counters.retries == 0 && s.counters.redeliveries == 0 && s.counters.releases == 0)
    assert(s.embedder.texts.toSet == Docs5.map(_.text).toSet)
  }

  test("an empty queue is an empty drain") {
    val s = new Setup
    val r = ok(s.drain())
    assert(r.embedded.isEmpty && s.counters.embedCalls == 0)
  }

  test("transient embedder faults are retried within the bound and counted") {
    val s = new Setup
    s.send()
    s.embedder.failNext(2)
    val r = ok(s.drain())
    assert(r.embedded.size == 5)
    assert(s.counters.embedCalls == 7 && s.embedder.calls == 7 && s.counters.retries == 2)
  }

  test(
    "a transient fault that outlasts the retries stops the drain, releases the item, and is no reject"
  ) {
    val s = new Setup
    s.send()
    s.embedder.failNext(100)
    val e = err(s.drain())
    assert(e.isInstanceOf[StorageError.Transient])
    assert(s.counters.embedCalls == 4 && s.counters.retries == 3, "4 tries in all (the policy)")
    assert(
      s.counters.releases == 5 && s.counters.acknowledged == 0,
      "the failing item and the rest of its batch"
    )
    assert(ok(s.queue.depth) == QueueDepth(5, 0, 0), "released, not lost and not dead-lettered")
  }

  test("a permanent refusal is acknowledged and returned as a refusal, never retried") {
    val s = new Setup
    s.send()
    val bad = Docs5(2)
    s.embedder.rejectText(bad.text, ModelCallError.Permanent("content policy"))
    val r = ok(s.drain())
    assert(r.embedded.size == 4 && r.refused.size == 1 && r.deadLettered.isEmpty)
    val (i, why) = r.refused.head
    assert(i.summaryId == summaryId(bad) && why.isInstanceOf[StorageError.InvalidArgument])
    assert(why.message.contains("refused") && why.message.contains("content policy"))
    assert(s.embedder.texts.count(_ == bad.text) == 1, "one call, no retry")
    assert(s.counters.retries == 0 && ok(s.queue.depth) == QueueDepth(0, 0, 0))
  }

  test("an answer of the wrong size or a text the model finds invalid is a refusal too") {
    val s = new Setup
    s.send()
    s.embedder.answerWrongSizeFor(Docs5.head.text)
    s.embedder.rejectText(Docs5(1).text, ModelCallError.InvalidInput("too long"))
    val r = ok(s.drain())
    assert(r.refused.size == 2 && r.embedded.size == 3)
    assert(r.refused.exists(_._2.message.contains("values")), r.refused.toString)
  }

  test("work made for another model is refused and the embedder is not called (law 3)") {
    val s = new Setup
    val other = modelOf(Model.modelId, "v2", Model.dimension)
    ok(s.queue.enqueue(Vector(item(Docs5.head, other))))
    val r = ok(s.drain())
    assert(r.embedded.isEmpty && r.refused.size == 1)
    assert(r.refused.head._2.isInstanceOf[StorageError.IntegrityFailure])
    assert(s.embedder.calls == 0)
  }

  test("a text that cannot be read is delivered again until the dead-letter side takes it") {
    val missing = Docs5(3)
    val partial = source(Docs5.filterNot(_ == missing))
    val s = new Setup(cfg = config(maxReceiveCount = 3), texts = partial)
    s.send()
    val r = ok(s.drain())
    assert(r.embedded.size == 4 && r.refused.isEmpty)
    assert(r.deadLettered.size == 1 && r.deadLettered.head.item.summaryId == summaryId(missing))
    assert(r.deadLettered.head.receiveCount == 3)
    assert(s.counters.redeliveries == 2, "received 3 times: two redeliveries")
    assert(s.counters.releases == 3)
    assert(s.embedder.calls == 4, "the unreadable text was never embedded")
    assert(ok(s.queue.depth) == QueueDepth(0, 0, 1))
  }

  test(
    "a consumer that throws on an item gives it back; it is a dead letter after the max receives"
  ) {
    val boom = Docs5(1)
    val s = new Setup(cfg = config(maxReceiveCount = 2), poison = Some(boom.text))
    s.send()
    val r = ok(s.drain())
    assert(r.embedded.size == 4 && r.deadLettered.size == 1)
    assert(r.deadLettered.head.item.summaryId == summaryId(boom) && s.counters.redeliveries == 1)
  }

  test("a text that does not hash to the item's hash is never embedded") {
    val d = Docs5.head
    val lying = new EmbeddingTextSource:
      def text(item: EmbeddingWorkItem) = EmbeddingTextSource.verified(item, "some other text")
    val s = new Setup(texts = lying, cfg = config(maxReceiveCount = 1))
    ok(s.queue.enqueue(Vector(item(d))))
    val r = ok(s.drain())
    assert(r.embedded.isEmpty && r.deadLettered.size == 1 && s.embedder.calls == 0)
  }

  test("the drain is bounded: too many receive calls stop it with an error") {
    val s = new Setup(poll = 1)
    s.send()
    err(s.drain()) match
      case StorageError.TooLarge(what, _, limit) =>
        assert(what.contains("receive") && limit == 1L)
      case other => fail(s"expected TooLarge, got $other")
  }

  test("messages in flight under another consumer's lease: the drain stops, it does not wait") {
    val s = new Setup
    s.send(Docs5.take(2))
    val stolen = ok(s.queue.receive(10)) // another consumer holds both
    assert(stolen.size == 2)
    assert(err(s.drain()).isInstanceOf[StorageError.IntegrityFailure])
    assert(s.embedder.calls == 0)
  }

  test("queue calls are retried within the bound when they are transient") {
    val s = new Setup
    s.send(Docs5.take(1))
    s.queue.failNext(2)
    val r = ok(s.drain())
    assert(r.embedded.size == 1 && s.counters.retries == 2)
  }

  test("batches are at most the queue's batch size") {
    val s = new Setup(cfg = config(limits = QueueLimits.Default.copy(maxBatch = 2)))
    ok(s.queue.enqueue(Docs5.take(2).map(item(_))))
    ok(s.queue.enqueue(Docs5.slice(2, 4).map(item(_))))
    val r = ok(s.drain())
    assert(r.embedded.size == 4 && s.queue.receives == 4)
  }

  test("the object-store text source reads the referenced object and checks its hash") {
    val d = Docs5.head
    val i = item(d)
    val store = new InMemoryObjectStore(Set(i.textRef.bucket))
    val src = new ObjectStoreEmbeddingTextSource(store)
    assert(src.text(i).left.exists(_.isInstanceOf[StorageError.NotFound]))
    Fixtures.write(store, i.textRef, d.text)
    assert(src.text(i) == Right(d.text))
    // other bytes under the same key: refused
    val bad = item(Docs5(1)).copy_(textRef = i.textRef)
    assert(src.text(bad).left.exists(_.isInstanceOf[StorageError.IntegrityFailure]))
    // a body over the bound is TooLarge, never truncated
    val small = new ObjectStoreEmbeddingTextSource(store, maxBytes = 5)
    assert(small.text(i).left.exists(_.isInstanceOf[StorageError.TooLarge]))
  }

  extension (i: EmbeddingWorkItem)
    private def copy_(textRef: scholarchain.storage.s3.ObjectRef): EmbeddingWorkItem =
      EmbeddingWorkItem.of(i.indexType, i.summaryId, textRef, i.textHash, i.model, i.runId)
        .fold(e => throw new AssertionError(e.message), identity)
