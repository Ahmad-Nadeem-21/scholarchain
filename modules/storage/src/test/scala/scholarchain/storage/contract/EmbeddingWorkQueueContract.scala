package scholarchain.storage.contract

import java.time.{Duration, Instant}

import scholarchain.storage.StorageError
import scholarchain.storage.contract.Capability.*
import scholarchain.storage.vectors.*
import scholarchain.storage.vectors.QueueFixtures.*
import scholarchain.storage.vectors.VectorFixtures.*

/** What [[EmbeddingWorkQueueContract]] needs from a queue under test. */
trait QueueHarness:
  /** The queue under test. */
  def queue: EmbeddingWorkQueue

  /** Lets `seconds` of lease time pass ([[Capability.ControllableClock]]). A fake moves its clock;
    * a live harness sleeps (slow: the cases that use it wait up to the visibility timeout).
    */
  def advance(seconds: Long): Unit = throw new UnsupportedOperationException("advance")

  /** The class of the implementation, for the "no delete" reflection check. */
  def implementationClass: Class[?]

  /** Messages sent ([[Capability.Counters]]). */
  def sent: Int = throw new UnsupportedOperationException("sent")

  /** Acknowledgements applied ([[Capability.Counters]]). */
  def acks: Int = throw new UnsupportedOperationException("acks")

  /** The next `n` calls fail with `StorageError.Transient` ([[Capability.FaultInjection]]). */
  def failNext(n: Int): Unit = throw new UnsupportedOperationException("failNext")

  /** Releases held resources. Never purges or deletes messages. */
  def cleanup(): Unit = ()

/** The in-process queue as a harness, with a clock the cases move. */
final class InMemoryQueueHarness(cfg: QueueConfig) extends QueueHarness:
  private var now: Instant = Instant.parse("2026-10-29T00:00:00Z")
  private val fake = new InMemoryEmbeddingWorkQueue(cfg, () => now)
  def queue: EmbeddingWorkQueue = fake
  override def advance(seconds: Long): Unit = now = now.plusSeconds(seconds)
  def implementationClass: Class[?] = classOf[InMemoryEmbeddingWorkQueue]
  override def sent: Int = fake.sent
  override def acks: Int = fake.acks
  override def failNext(n: Int): Unit = fake.failNext(n)

/** The embedding work queue port contract (enqueue, lease, ack, release, dead letters) as a
  * reusable suite. The in-process fake runs it in `InMemoryEmbeddingWorkQueueContractSpec`; the SQS
  * adapter (step A5) must pass the same cases through a `RequiresAws`-tagged live spec.
  *
  * Capability-gated cases (IGNORED by name on a harness that lacks the capability):
  *   - [[TinyLimits]]: cases that need a queue configured differently from the default, meaning
  *     `maxDepth = 5`, `maxReceiveCount = 1`, or `maxReceiveCount = 3` with a 10-second visibility
  *     timeout. A real queue's redrive policy and visibility timeout are Terraform artifacts, so a
  *     live harness declares the capability only when the infrastructure provides such queues.
  *   - [[ControllableClock]]: lease expiry (two cases). Live, they wait for the visibility timeout.
  *   - [[FaultInjection]], [[Counters]], [[PureRules]] as for the other suites.
  *
  * Live caveat (open point for A5): the cases assume an EMPTY dedicated queue per case, and some
  * leave messages behind. The port has no purge (law 10), so a live harness must hand out a fresh
  * pre-provisioned queue per case or the live spec must run the cases serially against queues that
  * infrastructure resets; this suite does not solve that and never deletes a message.
  */
abstract class EmbeddingWorkQueueContract extends ContractSuite:

  /** A fresh queue harness with the given configuration. */
  protected def newHarness(cfg: QueueConfig): QueueHarness

  private def fresh(cfg: QueueConfig = config()): QueueHarness = newHarness(cfg)

  contractTest("enqueue is bounded to one batch of 1 to 10 and all of a bad call is refused") {
    val q = fresh().queue
    assert(err(q.enqueue(Vector.empty)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(q.enqueue(items(11))).isInstanceOf[StorageError.InvalidArgument])
    assert(ok(q.depth).pending == 0)
    assert(ok(q.enqueue(items(10))) == EnqueueResult(10, 0))
    assert(ok(q.depth) == QueueDepth(10, 0, 0))
  }

  contractTest("re-enqueue is idempotent: the same work key while pending is one message") {
    val h = fresh()
    val q = h.queue
    val a = items(3)
    assert(ok(q.enqueue(a)) == EnqueueResult(3, 0))
    whenCapable(PendingDedupe, "a work key sent in an earlier call is not added again") {
      assert(ok(q.enqueue(a)) == EnqueueResult(0, 3), "the same three again: nothing added")
      assert(ok(q.enqueue(a.take(1) ++ a.take(1))) == EnqueueResult(0, 2))
      assert(ok(q.depth).pending == 3)
      whenCapable(Counters, "exactly three messages were sent") { assert(h.sent == 3) }
    }
    // also while leased
    val got = ok(q.receive(10))
    assert(got.size == 3)
    whenCapable(PendingDedupe, "also while the work is leased") {
      assert(ok(q.enqueue(a)) == EnqueueResult(0, 3))
    }
    assert(ok(q.depth) == QueueDepth(0, 3, 0))
    // a repeat inside one call counts once
    val q2 = fresh().queue
    assert(ok(q2.enqueue(Vector(a.head, a.head, a(1)))) == EnqueueResult(2, 1))
  }

  contractTest(
    "after an acknowledgement the same work may be asked again; another model is other work"
  ) {
    val q = fresh().queue
    val a = item(doc(1))
    ok(q.enqueue(Vector(a)))
    ok(q.ack(ok(q.receive(1)).head.receipt))
    assert(ok(q.depth).pending == 0)
    assert(ok(q.enqueue(Vector(a))) == EnqueueResult(1, 0))
    val other = item(doc(1), modelOf(Model.modelId, "v2", Model.dimension))
    assert(ok(q.enqueue(Vector(other))) == EnqueueResult(1, 0), "another model fingerprint")
    assert(ok(q.depth).pending == 2)
  }

  contractTest(
    "the same work key with another text hash is refused (a key never refers to other text)"
  ) {
    val q = fresh().queue
    val a = item(doc(1))
    val b = item(doc(1), textHash = Some(row(doc(2), RunId)("textHash").str))
    assert(a.workKey == b.workKey && a.textHash != b.textHash)
    ok(q.enqueue(Vector(a)))
    whenCapable(PendingDedupe, "a queue that remembers pending work refuses the other hash") {
      assert(err(q.enqueue(Vector(b))).isInstanceOf[StorageError.IntegrityFailure])
    }
    // inside one call too, and the call adds nothing
    val q2 = fresh().queue
    assert(err(q2.enqueue(Vector(a, b, item(doc(3))))).isInstanceOf[StorageError.IntegrityFailure])
    assert(ok(q2.depth).pending == 0)
  }

  contractTest(
    "depth is bounded: an enqueue that would pass it is refused as a whole",
    TinyLimits
  ) {
    val q = fresh(config(maxDepth = 5)).queue
    ok(q.enqueue(items(3)))
    val more = (4 to 6).toVector.map(i => item(doc(i)))
    err(q.enqueue(more)) match
      case StorageError.TooLarge(_, actual, limit) => assert(actual == 6L && limit == 5L)
      case other => fail(s"expected TooLarge, got $other")
    assert(ok(q.depth).pending == 3, "nothing of the refused call was added")
    assert(ok(q.enqueue(more.take(2))) == EnqueueResult(2, 0))
    // an acknowledgement frees room
    ok(q.ack(ok(q.receive(1)).head.receipt))
    assert(ok(q.enqueue(more.drop(2))) == EnqueueResult(1, 0))
  }

  // ------------------------------------------------------------------ receive, lease, ack

  contractTest("receive is bounded to 1 to 10 and leases what it returns") {
    val q = fresh().queue
    ok(q.enqueue(items(10)))
    assert(err(q.receive(0)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(q.receive(11)).isInstanceOf[StorageError.InvalidArgument])
    val got = ok(q.receive(4))
    assert(got.size == 4 && got.forall(r => r.receiveCount == 1 && !r.redelivered))
    assert(got.map(_.receipt).distinct.size == 4)
    assert(ok(q.depth) == QueueDepth(6, 4, 0), "backlog depth: visible and in flight")
    // leased messages are not handed out again
    val rest = ok(q.receive(10))
    assert(rest.size == 6 && rest.map(_.item).intersect(got.map(_.item)).isEmpty)
    assert(ok(q.receive(10)).isEmpty)
    assert(ok(q.depth) == QueueDepth(0, 10, 0))
  }

  contractTest("ack completes one message; a receipt is good once and only while the lease lives") {
    val h = fresh()
    val q = h.queue
    ok(q.enqueue(items(2)))
    val Vector(a, b) = ok(q.receive(2)): @unchecked
    ok(q.ack(a.receipt))
    assert(ok(q.depth) == QueueDepth(0, 1, 0))
    whenCapable(Counters, "one acknowledgement applied") { assert(h.acks == 1) }
    whenCapable(StrictReceipts, "a spent receipt is stale") {
      assert(err(q.ack(a.receipt)).isInstanceOf[StorageError.StaleState], "twice")
    }
    assert(err(q.ack(ReceiptHandle("rh-nope"))).isInstanceOf[StorageError.StaleState])
    assert(err(q.ack(null)).isInstanceOf[StorageError.InvalidArgument])
    ok(q.ack(b.receipt))
    assert(ok(q.depth) == QueueDepth(0, 0, 0))
  }

  contractTest(
    "a lease that ends without an ack delivers the message again; the old receipt is stale",
    ControllableClock
  ) {
    val h = fresh(config(visibility = Duration.ofSeconds(30)))
    val q = h.queue
    ok(q.enqueue(items(1)))
    val first = ok(q.receive(1)).head
    h.advance(29)
    assert(ok(q.receive(1)).isEmpty && ok(q.depth) == QueueDepth(0, 1, 0), "still leased")
    h.advance(1) // the lease ends exactly at the timeout
    assert(ok(q.depth) == QueueDepth(1, 0, 0))
    val second = ok(q.receive(1)).head
    assert(second.item == first.item && second.receiveCount == 2 && second.redelivered)
    assert(second.receipt != first.receipt)
    whenCapable(StrictReceipts, "the receipt of a lost lease is stale") {
      assert(err(q.ack(first.receipt)).isInstanceOf[StorageError.StaleState], "the lost lease")
    }
    ok(q.ack(second.receipt))
    assert(ok(q.depth) == QueueDepth(0, 0, 0))
  }

  contractTest("release ends a lease at once and keeps the receive count") {
    val q = fresh().queue
    ok(q.enqueue(items(1)))
    val first = ok(q.receive(1)).head
    ok(q.release(first.receipt))
    assert(ok(q.depth) == QueueDepth(1, 0, 0))
    assert(err(q.release(first.receipt)).isInstanceOf[StorageError.StaleState])
    assert(ok(q.receive(1)).head.receiveCount == 2)
  }

  contractTest(
    "changeLease sets the lease from now (longer keeps the message hidden, zero releases it)",
    ControllableClock,
    TinyLimits
  ) {
    val h = fresh(config(maxReceiveCount = 3, visibility = Duration.ofSeconds(10)))
    val q = h.queue
    ok(q.enqueue(items(1)))
    val first = ok(q.receive(1)).head
    h.advance(8)
    ok(q.changeLease(first.receipt, Duration.ofSeconds(10))) // now ends at second 18
    h.advance(5) // second 13: the first lease would have ended at 10
    assert(ok(q.depth) == QueueDepth(0, 1, 0))
    assert(ok(q.receive(1)).isEmpty)
    h.advance(5) // second 18
    assert(ok(q.depth) == QueueDepth(1, 0, 0))
    val second = ok(q.receive(1)).head
    assert(second.receiveCount == 2, "a lease change keeps the receive count")
    ok(q.changeLease(second.receipt, Duration.ZERO))
    assert(ok(q.depth) == QueueDepth(1, 0, 0))
    assert(
      err(q.changeLease(
        second.receipt,
        Duration.ofSeconds(5)
      )).isInstanceOf[StorageError.StaleState]
    )
    val third = ok(q.receive(1)).head
    assert(
      err(q.changeLease(third.receipt, Duration.ofSeconds(-1)))
        .isInstanceOf[StorageError.InvalidArgument]
    )
  }

  contractTest(
    "a message received maxReceiveCount times without an ack goes to the dead-letter side",
    ControllableClock,
    TinyLimits
  ) {
    val h = fresh(config(maxReceiveCount = 3, visibility = Duration.ofSeconds(10)))
    val q = h.queue
    val a = item(doc(1))
    ok(q.enqueue(Vector(a)))
    assert(ok(q.receive(1)).head.receiveCount == 1)
    h.advance(10)
    val second = ok(q.receive(1)).head
    assert(second.receiveCount == 2)
    ok(q.release(second.receipt))
    assert(ok(q.receive(1)).head.receiveCount == 3)
    assert(ok(q.depth) == QueueDepth(0, 1, 0))
    h.advance(10) // the third lease ends: no fourth delivery
    assert(ok(q.depth) == QueueDepth(0, 0, 1))
    assert(ok(q.receive(1)).isEmpty)
    val dead = ok(q.deadLetters(10))
    assert(dead.size == 1 && dead.head.item == a && dead.head.receiveCount == 3)
    assert(dead.head.reason.contains("3 times"))
  }

  contractTest(
    "a dead-lettered key may be asked again; the dead-letter side is never emptied",
    TinyLimits
  ) {
    val q = fresh(config(maxReceiveCount = 1)).queue
    val a = item(doc(1))
    ok(q.enqueue(Vector(a)))
    ok(q.release(ok(q.receive(1)).head.receipt))
    assert(ok(q.depth) == QueueDepth(0, 0, 1))
    assert(ok(q.enqueue(Vector(a))) == EnqueueResult(1, 0))
    assert(ok(q.receive(1)).head.receiveCount == 1, "a fresh message with a fresh count")
    assert(ok(q.deadLetters(10)).size == 1)
    assert(err(q.deadLetters(0)).isInstanceOf[StorageError.InvalidArgument])
  }

  contractTest(
    "transient faults are surfaced as Transient before the call does anything",
    FaultInjection
  ) {
    val h = fresh()
    val q = h.queue
    h.failNext(2)
    assert(err(q.enqueue(items(1))).transient)
    assert(err(q.depth).transient)
    assert(ok(q.enqueue(items(1))) == EnqueueResult(1, 0))
    assert(ok(q.depth).pending == 1, "the faulted enqueue added nothing")
  }

  contractTest(
    "the port and its fake have no delete, purge, clear or truncate (law 10)",
    PureRules
  ) {
    val bad =
      Set("delete", "remove", "clear", "truncate", "drop", "purge", "destroy", "wipe", "erase")
    val names =
      (classOf[EmbeddingWorkQueue].getMethods ++ fresh().implementationClass.getMethods)
        .map(_.getName.toLowerCase)
        .toSet
    assert(
      names.forall(n => !bad.exists(n.contains)),
      names.filter(n => bad.exists(n.contains)).toString
    )
    // the one consuming call is named ack, per message
    assert(names.contains("ack") && names.contains("release") && names.contains("depth"))
  }
