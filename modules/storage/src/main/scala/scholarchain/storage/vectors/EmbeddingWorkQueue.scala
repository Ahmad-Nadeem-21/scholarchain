package scholarchain.storage.vectors

import java.nio.charset.StandardCharsets.UTF_8
import java.time.{Duration, Instant}

import scala.collection.mutable

import scholarchain.core.ids.{ChunkId, ContentHash, RunId}
import scholarchain.core.model.EmbeddingDistanceMetric
import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.storage.StorageError
import scholarchain.storage.s3.{ObjectRef, ObjectStoreLimits, ObjectStoreRules}

// ------------------------------------------------------------------ limits and configuration

/** The queue limits this module enforces, in one place. The first four are the documented Amazon
  * SQS quotas, read from the AWS documentation on 2026-10-29:
  *
  *   - message quotas (batch of 10, message size 1 byte to 1 MiB, visibility timeout 0 s to 12 h):
  *     https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/quotas-messages.html
  *   - in-flight messages (about 120,000 for a standard queue, then `OverLimit`) and dead-letter
  *     queues:
  *     https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/sqs-visibility-timeout.html
  *
  * @param maxBatch
  *   messages per send or receive call: up to 10
  * @param maxMessageBytes
  *   ScholarChain's own bound on one work item message, far below the service's 1 MiB: a work item
  *   is a handful of references (about 0.6 KB), and a bound this small makes it impossible to put
  *   the text itself into a message
  * @param maxVisibilitySeconds
  *   visibility timeout: up to 12 hours (43,200 s)
  * @param maxInFlight
  *   in-flight messages of a standard queue: about 120,000
  * @param maxReceiveCountLimit
  *   the redrive policy's `maxReceiveCount`: 1 to 1,000
  * @param maxMetadataBytes
  *   the extra bytes a work item may carry when it holds the vector metadata inline (version 2,
  *   used by the embedder service path): the S3 Vectors total metadata limit of 40 KiB. The
  *   reference part of the message is still bounded by `maxMessageBytes`, so the text can never be
  *   put into a message (the strict reader also refuses a `text` key)
  */
final case class QueueLimits(
    maxBatch: Int,
    maxMessageBytes: Int,
    maxVisibilitySeconds: Long,
    maxInFlight: Int,
    maxReceiveCountLimit: Int,
    maxMetadataBytes: Int = 40 * 1024
)

object QueueLimits:
  val Default: QueueLimits = QueueLimits(
    maxBatch = 10,
    maxMessageBytes = 8 * 1024,
    maxVisibilitySeconds = 12L * 60 * 60,
    maxInFlight = 120000,
    maxReceiveCountLimit = 1000
  )

/** How one queue is sized. A deployment takes these from configuration; nothing here is a
  * deployment value.
  *
  * @param maxDepth
  *   most messages the queue holds at once, visible and in flight together (the backpressure bound:
  *   an enqueue that would pass it is refused, nothing of it is added)
  * @param maxReceiveCount
  *   the redrive policy: a message received this many times that is not acknowledged goes to the
  *   dead-letter side instead of being delivered again
  * @param visibilityTimeout
  *   the lease: how long a received message stays hidden from other consumers before it is
  *   delivered again
  */
final case class QueueConfig private (
    maxDepth: Int,
    maxReceiveCount: Int,
    visibilityTimeout: Duration,
    limits: QueueLimits
)

object QueueConfig:
  def of(
      maxDepth: Int,
      maxReceiveCount: Int,
      visibilityTimeout: Duration,
      limits: QueueLimits = QueueLimits.Default
  ): Either[StorageError, QueueConfig] =
    val problems =
      (if maxDepth < 1 || maxDepth > limits.maxInFlight then
         Vector(s"maxDepth $maxDepth is outside 1..${limits.maxInFlight}")
       else Vector.empty) ++
        (if maxReceiveCount < 1 || maxReceiveCount > limits.maxReceiveCountLimit then
           Vector(s"maxReceiveCount $maxReceiveCount is outside 1..${limits.maxReceiveCountLimit}")
         else Vector.empty) ++
        (if visibilityTimeout == null || visibilityTimeout.isNegative ||
           visibilityTimeout.getSeconds > limits.maxVisibilitySeconds
         then Vector(s"visibility timeout is outside 0..${limits.maxVisibilitySeconds} seconds")
         else Vector.empty) ++
        (if limits.maxBatch < 1 then Vector("maxBatch must be at least 1") else Vector.empty)
    if problems.isEmpty then
      Right(new QueueConfig(maxDepth, maxReceiveCount, visibilityTimeout, limits))
    else Left(StorageError.Invalid("embedding work queue configuration", problems))

// ------------------------------------------------------------------ the work item

/** One unit of embedding work, by REFERENCE: which index it is for, the summary and the object that
  * holds its text, the hash that text must have, the model that must embed it and the run that
  * asked. It never holds the text (law 2; the message bound `QueueLimits.maxMessageBytes` and the
  * strict reader both make that impossible to do by accident).
  *
  * `workKey` is the idempotency key of the queue: the vector key plus the model fingerprint. The
  * same work asked twice (a rerun, a retried send) is one message while it is pending; a key never
  * refers to different text (law 3), so the same `workKey` with another `textHash` is refused.
  */
final case class EmbeddingWorkItem private (
    indexType: VectorIndexType,
    summaryId: String,
    textRef: ObjectRef,
    textHash: String,
    model: EmbeddingModelIdentity,
    runId: String,
    metadata: Option[VectorMetadata] = None
):
  def vectorKey: String = summaryId

  /** `<vector key>|<model fingerprint>`. */
  def workKey: String = EmbeddingWorkItem.keyOf(summaryId, model)

  def toJson: ujson.Obj =
    val o = ujson.Obj(
      "version" -> (if metadata.isDefined then EmbeddingWorkItem.VersionWithMetadata
                    else EmbeddingWorkItem.Version),
      "indexType" -> indexType.wire,
      "summaryId" -> summaryId,
      "textRef" -> ujson.Obj("bucket" -> textRef.bucket, "key" -> textRef.key),
      "textHash" -> textHash,
      "modelId" -> model.modelId,
      "modelVersion" -> model.modelVersion,
      "dimension" -> model.dimension,
      "metric" -> model.metric.wire,
      "runId" -> runId
    )
    metadata.foreach(m => o("metadata") = m.toJson)
    o

  /** The message body. */
  def body: String = ujson.write(toJson)

  def messageBytes: Int = body.getBytes(UTF_8).length

  /** Bytes of the inline metadata object (0 for a version 1 item). */
  def metadataBytes: Int =
    metadata.fold(0)(m => ujson.write(m.toJson).getBytes(UTF_8).length)

  /** The size refusal for `limits`, if any: the reference part is bounded by `maxMessageBytes`, the
    * inline metadata (version 2) by `maxMetadataBytes`.
    */
  def sizeProblem(limits: QueueLimits): Option[StorageError] =
    val metaBytes = metadataBytes
    val total = messageBytes
    if total - metaBytes > limits.maxMessageBytes then
      Some(
        StorageError.TooLarge(
          "embedding work item message bytes",
          (total - metaBytes).toLong,
          limits.maxMessageBytes.toLong
        )
      )
    else if metaBytes > limits.maxMetadataBytes then
      Some(
        StorageError.TooLarge(
          "embedding work item metadata bytes",
          metaBytes.toLong,
          limits.maxMetadataBytes.toLong
        )
      )
    else None

object EmbeddingWorkItem:
  /** References only: what the in-process loader queue carries. */
  val Version: String = "embedding-work-item-v1"

  /** References plus the compact vector metadata (the object `PutVectors` takes, never the text),
    * so that a consumer that has only the message can write a vector identical to the batch
    * loader's (Phase 15 embedder service).
    */
  val VersionWithMetadata: String = "embedding-work-item-v2"

  def keyOf(summaryId: String, model: EmbeddingModelIdentity): String =
    s"$summaryId|${model.fingerprint}"

  def of(
      indexType: VectorIndexType,
      summaryId: String,
      textRef: ObjectRef,
      textHash: String,
      model: EmbeddingModelIdentity,
      runId: String,
      limits: QueueLimits = QueueLimits.Default,
      metadata: Option[VectorMetadata] = None
  ): Either[StorageError, EmbeddingWorkItem] =
    val problems =
      (if indexType == null then Vector("index type is missing") else Vector.empty) ++
        (if summaryId == null || !ChunkId.isValid(summaryId) then
           Vector(s"summaryId ${ObjectStoreRules.show(summaryId)} is not a summary ID")
         else Vector.empty) ++
        (if textHash == null || !ContentHash.isValid(textHash) then
           Vector(s"textHash ${ObjectStoreRules.show(textHash)} is not a content hash")
         else Vector.empty) ++
        (if runId == null || !RunId.isValid(runId) then
           Vector(s"runId ${ObjectStoreRules.show(runId)} is not a run ID")
         else Vector.empty) ++
        (if model == null then Vector("embedding model identity is missing") else Vector.empty) ++
        metadata.toVector.flatMap { m =>
          (if m.runId != runId then Vector("metadata runId is not the item's runId")
           else Vector.empty) ++
            (if m.textHash != textHash then Vector("metadata textHash is not the item's textHash")
             else Vector.empty) ++
            (if model != null &&
               (m.embeddingModelId != model.modelId || m.embeddingModelVersion != model.modelVersion)
             then Vector("metadata embedding model is not the item's model")
             else Vector.empty) ++
            (if indexType != null && m.documentType != indexType.documentType then
               Vector("metadata documentType does not belong to the item's index type")
             else Vector.empty)
        } ++
        (if textRef == null then Vector("textRef is missing")
         else
           ObjectStoreRules.checkRef(textRef, ObjectStoreLimits.Default).left.toOption.map(e =>
             s"textRef: ${e.message}"
           ).toVector)
    if problems.nonEmpty then Left(StorageError.Invalid("embedding work item", problems))
    else
      val item =
        new EmbeddingWorkItem(indexType, summaryId, textRef, textHash, model, runId, metadata)
      item.sizeProblem(limits).toLeft(item)

  private val Keys: Set[String] = Set(
    "version",
    "indexType",
    "summaryId",
    "textRef",
    "textHash",
    "modelId",
    "modelVersion",
    "dimension",
    "metric",
    "runId"
  )

  private val KeysWithMetadata: Set[String] = Keys + "metadata"

  /** Strict reader of a message body: exactly the keys `toJson` writes, in the right types. A body
    * that carries any other key (a `text`, say) is refused, not ignored.
    */
  def fromJson(
      body: String,
      limits: QueueLimits = QueueLimits.Default,
      maxDimension: Int = VectorLimits.Default.maxDimension
  ): Either[StorageError, EmbeddingWorkItem] =
    val ceiling = limits.maxMessageBytes.toLong + limits.maxMetadataBytes
    if body == null || body.getBytes(UTF_8).length > ceiling then
      Left(
        StorageError.TooLarge(
          "embedding work item message bytes",
          if body == null then 0L else body.getBytes(UTF_8).length.toLong,
          ceiling
        )
      )
    else
      val parsed =
        try
          ujson.read(body) match
            case o: ujson.Obj => Right(o)
            case _ => Left("the body is not a JSON object")
        catch case _: ujson.ParseException => Left("the body is not JSON")
      parsed.left.map(m => StorageError.Invalid("embedding work item", Vector(m))).flatMap { o =>
        val problems = Vector.newBuilder[String]
        def text(k: String): String = o.value.get(k) match
          case Some(ujson.Str(s)) => s
          case Some(_) => problems += s"$k must be a string"; ""
          case None => problems += s"$k is missing"; ""
        val version = text("version")
        val withMetadata = version == VersionWithMetadata
        val allowed = if withMetadata then KeysWithMetadata else Keys
        o.value.keys.toVector.sorted.filterNot(allowed.contains).foreach(k =>
          problems += s"unknown key ${ObjectStoreRules.show(k)}"
        )
        if version.nonEmpty && version != Version && !withMetadata then
          problems += s"version ${ObjectStoreRules.show(version)} is not $Version or " +
            VersionWithMetadata
        val metadata: Option[VectorMetadata] =
          if !withMetadata then None
          else
            o.value.get("metadata") match
              case Some(m: ujson.Obj) =>
                VectorMetadata.fromJson(m) match
                  case Right(md) => Some(md)
                  case Left(e) =>
                    problems += s"metadata: ${e.message}"
                    None
              case Some(_) =>
                problems += "metadata must be an object"
                None
              case None =>
                problems += "metadata is missing"
                None
        val indexType = VectorIndexType.values.find(_.wire == text("indexType"))
        if indexType.isEmpty && o.value.contains("indexType") then
          problems += "indexType is not a vector index type"
        val ref = o.value.get("textRef") match
          case Some(r: ujson.Obj) if r.value.keySet == Set("bucket", "key") =>
            (r.value("bucket"), r.value("key")) match
              case (ujson.Str(b), ujson.Str(k)) => ObjectRef(b, k)
              case _ => problems += "textRef must hold strings"; null
          case Some(_) => problems += "textRef must be an object of bucket and key"; null
          case None => problems += "textRef is missing"; null
        val dimension = o.value.get("dimension") match
          case Some(ujson.Num(d)) if d.isWhole && d >= 0 && d <= Int.MaxValue => d.toInt
          case Some(_) => problems += "dimension must be a whole number"; 0
          case None => problems += "dimension is missing"; 0
        val metric = EmbeddingDistanceMetric.values.find(_.wire == text("metric"))
        if metric.isEmpty && o.value.contains("metric") then
          problems += "metric is not a distance metric"
        val found = problems.result()
        if found.nonEmpty then Left(StorageError.Invalid("embedding work item", found))
        else
          EmbeddingModelIdentity
            .of(text("modelId"), text("modelVersion"), dimension, metric.get, maxDimension)
            .left.map(ps => StorageError.Invalid("embedding work item", ps))
            .flatMap(model =>
              of(
                indexType.get,
                text("summaryId"),
                ref,
                text("textHash"),
                model,
                text("runId"),
                limits,
                metadata
              )
            )
      }

// ------------------------------------------------------------------ the port

/** The proof that a message is leased to one consumer. Valid until the lease ends. */
final case class ReceiptHandle(value: String)

/** A message the consumer holds: the item, the receipt to acknowledge it with, and how many times
  * this message has been received including this time (1 on the first delivery, more after a
  * redelivery).
  */
final case class ReceivedWork(item: EmbeddingWorkItem, receipt: ReceiptHandle, receiveCount: Int):
  def redelivered: Boolean = receiveCount > 1

/** What an enqueue did. `duplicates` are items whose work key was already pending (or repeated in
  * the call): not added again.
  */
final case class EnqueueResult(accepted: Int, duplicates: Int)

/** The backlog, the number Phase 15 measures.
  *
  * @param visible
  *   waiting to be received
  * @param inFlight
  *   received and leased, not yet acknowledged
  * @param deadLettered
  *   moved to the dead-letter side (cumulative: that side is never emptied by this module)
  */
final case class QueueDepth(visible: Int, inFlight: Int, deadLettered: Int):
  def pending: Int = visible + inFlight

/** A message that was received `receiveCount` times without being acknowledged and was moved to the
  * dead-letter side. `reason` is short ASCII.
  */
final case class DeadLetter(item: EmbeddingWorkItem, receiveCount: Int, reason: String)

/** The embedding work queue port (Phase 8, D-04 / prompt constraint 3): the producer enqueues work
  * items by reference, a bounded worker leases them, embeds and puts, and acknowledges. It has SQS
  * semantics so the adapter that comes with the real one (Nov 12-14) is a mapping, not a redesign:
  *
  *   - bounded batches: `enqueue` and `receive` carry 1 to `limits.maxBatch` messages;
  *   - bounded size: a message over `limits.maxMessageBytes` is refused ([[EmbeddingWorkItem]]);
  *   - bounded depth: an enqueue that would pass `config.maxDepth` is refused as a whole;
  *   - a lease: a received message is hidden for `config.visibilityTimeout`; when the lease ends
  *     without an `ack` it is delivered again (at-least-once, so the consumer must be idempotent);
  *   - `ack` completes a message (it is the SQS `DeleteMessage` of a consumed message, per
  *     message); a receipt whose lease has ended or was released is [[StorageError.StaleState]];
  *   - `release` ends a lease at once, keeping the receive count (visibility 0);
  *   - a message received `config.maxReceiveCount` times that is not acknowledged goes to the
  *     dead-letter side instead of being delivered again;
  *   - idempotent re-enqueue: the key is [[EmbeddingWorkItem.workKey]].
  *
  * There is deliberately no purge, clear, truncate or delete-all (law 10, escalation rule 2); the
  * dead-letter side is readable and never emptied here. Every method returns an `Either`; only
  * `Transient` may be retried, under a bounded policy.
  */
trait EmbeddingWorkQueue:
  def config: QueueConfig

  def enqueue(items: Vector[EmbeddingWorkItem]): Either[StorageError, EnqueueResult]

  /** Up to `max` (1 to `limits.maxBatch`) visible messages, now leased. Empty when none is visible.
    */
  def receive(max: Int): Either[StorageError, Vector[ReceivedWork]]

  def ack(receipt: ReceiptHandle): Either[StorageError, Unit]

  def release(receipt: ReceiptHandle): Either[StorageError, Unit]

  /** Sets the lease of a received message to end `timeout` from now (SQS `ChangeMessageVisibility`,
    * whole seconds, 1 to `limits.maxVisibilitySeconds`; the receive count is kept). A consumer
    * extends the lease of a slow message with it, or uses a short back-off instead of [[release]]
    * so that a message that cannot be done now is not received again at once. A receipt whose lease
    * has ended is [[StorageError.StaleState]]. A zero timeout is [[release]].
    */
  def changeLease(receipt: ReceiptHandle, timeout: Duration): Either[StorageError, Unit]

  def depth: Either[StorageError, QueueDepth]

  /** The first `max` dead-lettered messages, oldest first. Reads only. */
  def deadLetters(max: Int): Either[StorageError, Vector[DeadLetter]]

// ------------------------------------------------------------------ in-process fake

/** The queue in memory (the contract-test fake and the loader's in-process queue). It applies the
  * semantics above exactly, with an injectable clock so a lease can be made to expire in a test
  * without waiting. Every visibility and dead-letter decision is made when the queue is next
  * touched (`enqueue`, `receive`, `ack`, `release`, `depth`), as the clock stands.
  *
  * Test hooks, none of them part of the port: `failNext` (the next calls fail with a transient
  * error before they do anything), `sent`, `receives`, `acks`.
  */
final class InMemoryEmbeddingWorkQueue(
    val config: QueueConfig,
    clock: () => Instant = () => Instant.now()
) extends EmbeddingWorkQueue:
  private final class Msg(val item: EmbeddingWorkItem):
    var receiveCount = 0
    var leaseUntil: Option[Instant] = None
    var handle: Option[String] = None

  private val lock = new Object
  private val pending = mutable.LinkedHashMap.empty[String, Msg]
  private val dead = mutable.ArrayBuffer.empty[DeadLetter]
  private var faults = 0
  private var handles = 0L
  private var sentTotal = 0
  private var receiveTotal = 0
  private var ackTotal = 0
  private var leaseChangeTotal = 0

  def failNext(n: Int): Unit = lock.synchronized { faults = n }

  /** Messages accepted by `enqueue` (a duplicate is not one). */
  def sent: Int = lock.synchronized(sentTotal)

  /** Messages handed out by `receive`, redeliveries included. */
  def receives: Int = lock.synchronized(receiveTotal)

  def acks: Int = lock.synchronized(ackTotal)

  private def faulty[A](body: => Either[StorageError, A]): Either[StorageError, A] =
    lock.synchronized {
      if faults > 0 then
        faults -= 1
        Left(StorageError.Transient("embedding work queue is throttling"))
      else
        sweep()
        body
    }

  /** Ends the leases that ran out. A message received `maxReceiveCount` times goes to the
    * dead-letter side; any other becomes visible again.
    */
  private def sweep(): Unit =
    val now = clock()
    pending.values.toVector.foreach { m =>
      if m.leaseUntil.exists(!_.isAfter(now)) then
        endLease(m, "lease ended without an acknowledgement")
    }

  private def endLease(m: Msg, why: String): Unit =
    m.leaseUntil = None
    m.handle = None
    if m.receiveCount >= config.maxReceiveCount then
      pending.remove(m.item.workKey)
      dead += DeadLetter(
        m.item,
        m.receiveCount,
        StorageError.ascii(s"received ${m.receiveCount} times, $why")
      )

  def enqueue(items: Vector[EmbeddingWorkItem]): Either[StorageError, EnqueueResult] =
    faulty {
      val l = config.limits
      if items == null || items.isEmpty || items.size > l.maxBatch then
        Left(StorageError.InvalidArgument(s"a send holds 1 to ${l.maxBatch} messages"))
      else if items.exists(i => i == null || i.sizeProblem(l).isDefined) then
        Left(StorageError.InvalidArgument("a message is missing or over the message size bound"))
      else
        // a key never refers to different text: checked for the whole call before anything is added
        val conflict = items.find { i =>
          pending.get(i.workKey).exists(_.item.textHash != i.textHash) ||
          items.exists(j => j.workKey == i.workKey && j.textHash != i.textHash)
        }
        conflict match
          case Some(i) =>
            Left(
              StorageError.IntegrityFailure(
                s"work for ${ObjectStoreRules.show(i.summaryId)} is already queued with another " +
                  "text hash: a vector key never refers to different text"
              )
            )
          case None =>
            val fresh = items.map(_.workKey).distinct.filterNot(pending.contains)
            if pending.size + fresh.size > config.maxDepth then
              Left(
                StorageError.TooLarge(
                  "embedding work queue depth",
                  (pending.size + fresh.size).toLong,
                  config.maxDepth.toLong
                )
              )
            else
              val byKey = items.map(i => i.workKey -> i).toMap
              fresh.foreach(k => pending(k) = new Msg(byKey(k)))
              sentTotal += fresh.size
              Right(EnqueueResult(fresh.size, items.size - fresh.size))
    }

  def receive(max: Int): Either[StorageError, Vector[ReceivedWork]] =
    faulty {
      if max < 1 || max > config.limits.maxBatch then
        Left(
          StorageError.InvalidArgument(s"a receive holds 1 to ${config.limits.maxBatch} messages")
        )
      else
        val inFlight = pending.values.count(_.leaseUntil.isDefined)
        val room = math.max(0, config.limits.maxInFlight - inFlight)
        if room == 0 then Left(StorageError.Transient("too many messages in flight"))
        else
          val now = clock()
          val taken = pending.values.filter(_.leaseUntil.isEmpty).take(math.min(max, room)).toVector
          Right(taken.map { m =>
            handles += 1
            m.receiveCount += 1
            m.leaseUntil = Some(now.plus(config.visibilityTimeout))
            m.handle = Some(s"rh-$handles")
            receiveTotal += 1
            ReceivedWork(m.item, ReceiptHandle(m.handle.get), m.receiveCount)
          })
    }

  private def leased(receipt: ReceiptHandle): Either[StorageError, Msg] =
    if receipt == null then Left(StorageError.InvalidArgument("a receipt is missing"))
    else
      pending.values.find(_.handle.contains(receipt.value)).toRight(
        StorageError.StaleState(
          "embedding work receipt",
          "a live lease",
          "no message is leased under that receipt (the lease ended, or it was released)"
        )
      )

  def ack(receipt: ReceiptHandle): Either[StorageError, Unit] =
    faulty {
      leased(receipt).map { m =>
        pending.remove(m.item.workKey)
        ackTotal += 1
        ()
      }
    }

  def release(receipt: ReceiptHandle): Either[StorageError, Unit] =
    faulty {
      leased(receipt).map(m => endLease(m, "released by its consumer"))
    }

  def changeLease(receipt: ReceiptHandle, timeout: Duration): Either[StorageError, Unit] =
    faulty {
      if timeout == null || timeout.isNegative ||
        timeout.getSeconds > config.limits.maxVisibilitySeconds
      then
        Left(
          StorageError.InvalidArgument(
            s"a lease is 0 to ${config.limits.maxVisibilitySeconds} seconds"
          )
        )
      else
        leased(receipt).map { m =>
          leaseChangeTotal += 1
          if timeout.isZero then endLease(m, "released by its consumer")
          else m.leaseUntil = Some(clock().plus(timeout))
        }
    }

  /** Lease changes applied by `changeLease` (test hook, not part of the port). */
  def leaseChanges: Int = lock.synchronized(leaseChangeTotal)

  def depth: Either[StorageError, QueueDepth] =
    faulty {
      Right(
        QueueDepth(
          pending.values.count(_.leaseUntil.isEmpty),
          pending.values.count(_.leaseUntil.isDefined),
          dead.size
        )
      )
    }

  def deadLetters(max: Int): Either[StorageError, Vector[DeadLetter]] =
    faulty {
      if max < 1 then Left(StorageError.InvalidArgument("max must be at least 1"))
      else Right(dead.take(max).toVector)
    }

object InMemoryEmbeddingWorkQueue:
  /** Sizing of the loader's own in-process queue: a work item per record of one put batch, so the
    * depth covers `VectorLimits.Default.maxPutBatch`; three deliveries before a message is
    * dead-lettered; a five-minute lease. These are in-process working values, not deployment
    * values: the SQS adapter takes its queue's from configuration.
    */
  def inProcess(clock: () => Instant = () => Instant.now()): InMemoryEmbeddingWorkQueue =
    new InMemoryEmbeddingWorkQueue(
      QueueConfig.of(VectorLimits.Default.maxPutBatch, 3, Duration.ofMinutes(5)).fold(
        e => throw new IllegalStateException(e.message),
        identity
      ),
      clock
    )
