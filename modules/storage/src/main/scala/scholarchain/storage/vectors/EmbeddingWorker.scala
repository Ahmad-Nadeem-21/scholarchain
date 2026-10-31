package scholarchain.storage.vectors

import scala.annotation.tailrec
import scala.util.control.NonFatal

import scholarchain.core.ids.ContentHash
import scholarchain.core.modelcall.{ModelCallError, TextEmbedder}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.s3.{ObjectStore, ObjectStoreRules}

/** Where a worker gets the text of a work item. The item names the text by reference
  * ([[EmbeddingWorkItem.textRef]]) and by hash; an implementation returns text that hashes to
  * `item.textHash` or an error, never other text (law 3).
  */
trait EmbeddingTextSource:
  def text(item: EmbeddingWorkItem): Either[StorageError, String]

object EmbeddingTextSource:
  /** Checks that `text` is the text the item hashes. */
  def verified(item: EmbeddingWorkItem, text: String): Either[StorageError, String] =
    if text != null && ContentHash.of(text) == item.textHash then Right(text)
    else
      Left(
        StorageError.IntegrityFailure(
          s"the text of ${ObjectStoreRules.show(item.summaryId)} does not hash to " +
            ObjectStoreRules.show(item.textHash)
        )
      )

/** The text source of a worker that runs apart from the loader (the SQS consumer of the Nov 12-14
  * step): it reads `item.textRef` from ordinary S3 with one `get`, bounded by `maxBytes`, and
  * checks the hash. A missing object is [[StorageError.NotFound]]. It reads and nothing else.
  */
final class ObjectStoreEmbeddingTextSource(
    store: ObjectStore,
    maxBytes: Long = SummaryDecoder.MaxTextBytes.toLong
) extends EmbeddingTextSource:
  def text(item: EmbeddingWorkItem): Either[StorageError, String] =
    store.get(item.textRef, maxBytes).flatMap {
      case None => Left(StorageError.NotFound(item.textRef.uri))
      case Some(o) => EmbeddingTextSource.verified(item, o.text)
    }

/** What a worker did, as counters the caller owns, so that a drain that stops with an error still
  * leaves its numbers behind.
  */
final class WorkerCounters:
  private val lock = new Object
  private var embeds = 0
  private var retried = 0
  private var redelivered = 0
  private var acked = 0
  private var released = 0

  /** Calls to the embedder, retries included. */
  def embedCalls: Int = lock.synchronized(embeds)

  /** Transient faults retried (embedder, text source and queue calls). */
  def retries: Int = lock.synchronized(retried)

  /** Messages received for the second time or later. */
  def redeliveries: Int = lock.synchronized(redelivered)

  def acknowledged: Int = lock.synchronized(acked)

  /** Messages given back without an acknowledgement. */
  def releases: Int = lock.synchronized(released)

  private[vectors] def embed(): Unit = lock.synchronized { embeds += 1 }
  private[vectors] def retry(): Unit = lock.synchronized { retried += 1 }
  private[vectors] def redelivery(): Unit = lock.synchronized { redelivered += 1 }
  private[vectors] def ack(): Unit = lock.synchronized { acked += 1 }
  private[vectors] def release(): Unit = lock.synchronized { released += 1 }

/** What one [[EmbeddingWorker.drain]] produced.
  *
  * @param embedded
  *   the items with their embedding (each acknowledged)
  * @param refused
  *   items the model refused permanently or that were made for another model (each acknowledged: a
  *   redelivery cannot help); the loader records them as rejected
  * @param deadLettered
  *   items that went to the dead-letter side during this drain: a message that kept failing without
  *   a final answer (its text could not be read or did not hash, or the consumer failed on it); the
  *   loader records them as rejected
  */
final case class DrainResult(
    embedded: Vector[(EmbeddingWorkItem, Vector[Float])],
    refused: Vector[(EmbeddingWorkItem, StorageError)],
    deadLettered: Vector[DeadLetter]
)

/** A bounded worker over an [[EmbeddingWorkQueue]]: receive a batch, read each text, embed it, and
  * acknowledge. It makes the model call only through the core [[TextEmbedder]] port.
  *
  * Per message:
  *   - made for another model than the embedder's: refused and acknowledged (law 3: a vector is
  *     stored under the identity that made it);
  *   - the text cannot be read or does not hash to the item's hash, or the consumer throws: the
  *     message is RELEASED (lease ended at once) and so delivered again, until the queue's
  *     `maxReceiveCount` moves it to the dead-letter side;
  *   - the embedder answers `Permanent` or `InvalidInput`, or a vector of the wrong size or not
  *     finite: refused and acknowledged (the same text gives the same answer, so redelivery is
  *     waste);
  *   - the embedder answers `Transient`: retried under the bounded `RetryPolicy` (only transient
  *     faults, `retry.maxAttempts` tries in all). A fault that outlasts the retries RELEASES the
  *     message and stops the drain with that error: it is never turned into a refusal or a dead
  *     letter (law 7; the loader aborts, as it always has).
  *
  * The drain is bounded: at most `pollBudget` receive calls, and it stops with an error rather than
  * wait when messages are in flight under another consumer's lease.
  */
final class EmbeddingWorker(
    queue: EmbeddingWorkQueue,
    embedder: TextEmbedder,
    texts: EmbeddingTextSource,
    retry: RetryPolicy = RetryPolicy.Default,
    batchSize: Int = QueueLimits.Default.maxBatch,
    pollBudget: Int = EmbeddingWorker.DefaultPollBudget
):
  /** Works until nothing is visible. See the class comment for the outcomes. */
  def drain(counters: WorkerCounters): Either[StorageError, DrainResult] =
    val size = math.max(1, math.min(batchSize, queue.config.limits.maxBatch))
    val embedded = Vector.newBuilder[(EmbeddingWorkItem, Vector[Float])]
    val refused = Vector.newBuilder[(EmbeddingWorkItem, StorageError)]

    @tailrec
    def loop(polls: Int): Either[StorageError, Unit] =
      if polls >= pollBudget then
        Left(StorageError.TooLarge(
          "embedding queue receive calls",
          polls.toLong,
          pollBudget.toLong
        ))
      else
        val step: Either[StorageError, Boolean] =
          for
            d <- retrying(counters)(queue.depth)
            more <-
              if d.visible > 0 then
                retrying(counters)(queue.receive(size)).flatMap(batch => work(batch, counters)).map(
                  _ => true
                )
              else if d.inFlight > 0 then
                Left(
                  StorageError.IntegrityFailure(
                    s"${d.inFlight} message(s) are in flight under another lease; the drain does " +
                      "not wait for them"
                  )
                )
              else Right(false)
          yield more
        step match
          case Left(e) => Left(e)
          case Right(true) => loop(polls + 1)
          case Right(false) => Right(())

    def work(batch: Vector[ReceivedWork], c: WorkerCounters): Either[StorageError, Unit] =
      val rest = batch.iterator
      var result: Either[StorageError, Unit] = Right(())
      while result.isRight && rest.hasNext do
        val r = rest.next()
        if r.redelivered then c.redelivery()
        result = one(r, c).map {
          case Some(Right(v)) => embedded += (r.item -> v)
          case Some(Left(why)) => refused += (r.item -> why)
          case None => ()
        }
      // an aborted drain gives the rest of its batch back at once, so no message waits out a lease
      if result.isLeft then rest.foreach(r => giveBack(r, c))
      result

    for
      before <- retrying(counters)(queue.depth).map(_.deadLettered)
      _ <- loop(0)
      after <- retrying(counters)(queue.deadLetters(before + queue.config.maxDepth))
    yield DrainResult(embedded.result(), refused.result(), after.drop(before))

  /** `Right(None)`: released, will come again. `Right(Some(...))`: finished and acknowledged. */
  private def one(
      r: ReceivedWork,
      c: WorkerCounters
  ): Either[StorageError, Option[Either[StorageError, Vector[Float]]]] =
    try
      if r.item.model != embedder.model then
        done(
          r,
          c,
          Left(
            StorageError.IntegrityFailure(
              s"work for ${ObjectStoreRules.show(r.item.summaryId)} is for model " +
                s"${ObjectStoreRules.show(r.item.model.fingerprint)}, not " +
                ObjectStoreRules.show(embedder.model.fingerprint)
            )
          )
        )
      else
        retrying(c)(texts.text(r.item)) match
          case Left(e) if e.transient => giveBack(r, c).flatMap(_ => Left(e))
          case Left(_) => giveBack(r, c).map(_ => None)
          case Right(text) =>
            embedWithRetry(text, c) match
              case Left(e: ModelCallError.Transient) =>
                giveBack(r, c).flatMap(_ => Left(StorageError.Transient(e.message)))
              case Left(e) => done(r, c, Left(StorageError.InvalidArgument(refusal(e))))
              case Right(v) => done(r, c, Right(v))
    catch
      case NonFatal(_) => giveBack(r, c).map(_ => None)

  private def refusal(e: ModelCallError): String = e match
    case ModelCallError.Permanent(m) => s"the embedding model refused the text: $m"
    case ModelCallError.InvalidInput(m) => s"the embedding input was rejected: $m"
    case ModelCallError.Transient(m) => m

  private def done(
      r: ReceivedWork,
      c: WorkerCounters,
      result: Either[StorageError, Vector[Float]]
  ): Either[StorageError, Option[Either[StorageError, Vector[Float]]]] =
    retrying(c)(queue.ack(r.receipt)).map { _ =>
      c.ack()
      Some(result)
    }

  private def giveBack(r: ReceivedWork, c: WorkerCounters): Either[StorageError, Unit] =
    retrying(c)(queue.release(r.receipt)).map(_ => c.release())

  /** The embedder, retrying `Transient` only, `retry.maxAttempts` tries in all. Every call counts.
    */
  private def embedWithRetry(
      text: String,
      c: WorkerCounters
  ): Either[ModelCallError, Vector[Float]] =
    @tailrec
    def loop(attempt: Int): Either[ModelCallError, Vector[Float]] =
      c.embed()
      embedder.embedChecked(text) match
        case Left(_: ModelCallError.Transient) if attempt < retry.maxAttempts =>
          c.retry()
          retry.sleep(retry.delayBefore(attempt))
          loop(attempt + 1)
        case other => other
    loop(1)

  private def retrying[A](c: WorkerCounters)(call: => Either[StorageError, A])
      : Either[StorageError, A] =
    @tailrec
    def loop(attempt: Int): Either[StorageError, A] =
      call match
        case Left(e) if e.transient && attempt < retry.maxAttempts =>
          c.retry()
          retry.sleep(retry.delayBefore(attempt))
          loop(attempt + 1)
        case other => other
    loop(1)

object EmbeddingWorker:
  /** Receive calls one drain may make. A drain that needs more is stopped with an error. */
  val DefaultPollBudget: Int = 10000
