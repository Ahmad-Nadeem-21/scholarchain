package scholarchain.storage.vectors

import scala.annotation.tailrec
import scala.collection.mutable

import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.neptune.GraphRowSource
import scholarchain.storage.s3.{ObjectStore, S3Location, SummaryTextCheck}

/** What one enqueue did.
  *
  * @param runId
  *   the run whose summaries were enqueued
  * @param recordsInRun
  *   accepted summary records of the run
  * @param maxItems
  *   the bound the caller set
  * @param enqueued
  *   work items the queue accepted (the work keys that were new)
  * @param duplicates
  *   items the queue already held (same work key pending): not added again
  * @param alreadyStored
  *   records skipped because the index already holds exactly this vector (same model, same
  *   metadata); always 0 when stored vectors are ignored
  * @param skippedMetadata
  *   records whose metadata cannot be stored (a service limit); the batch loader rejects the same
  *   ones
  * @param sendCalls
  *   `SendMessageBatch` calls, retries included
  * @param retries
  *   transient faults retried
  * @param largestMessageBytes
  *   the largest message body sent (bytes)
  * @param deselected
  *   records the [[RecordSelection]] (hold-out or allowlist) left out of this enqueue; 0 without
  *   one
  * @param allowlistUnmatched
  *   allowlist keys that name no record of the run; 0 without an allowlist
  */
final case class EnqueueReport(
    runId: String,
    recordsInRun: Int,
    maxItems: Int,
    enqueued: Int,
    duplicates: Int,
    alreadyStored: Int,
    skippedMetadata: Int,
    sendCalls: Int,
    retries: Int,
    largestMessageBytes: Int,
    deselected: Int = 0,
    allowlistUnmatched: Int = 0
)

/** Enqueue mode of the vector path (Phase 15): for one Spark run, sends ONE work item per capped
  * semantic summary to the embedding work queue, for the embedder service to consume.
  *
  * A work item is the reference to the summary text in ordinary S3 (`textRef`, never the text), the
  * index type and vector key, the text hash, the embedding model identity, the run ID, and the
  * compact vector metadata (the object `PutVectors` takes, built by [[VectorMetadata.of]], exactly
  * what the batch loader would write; message version `embedding-work-item-v2`).
  *
  * Order and bound. The run is read and admitted as the batch loader reads it
  * ([[S3VectorsRunReader]]), the five indexes are verified read-only ([[VectorIndexGuard]]), and
  * the records are taken in `summaryId` order (the decoder sorts them), so the same run and the
  * same `maxItems` always select the same items. At most `maxItems` records are selected: records
  * whose metadata cannot be stored, and (unless `ignoreStored`) records whose vector the index
  * already holds unchanged, are passed over and do not count. Reading stored vectors is bounded
  * too: at most `maxGetBatch` keys per call and no more records than needed to fill `maxItems`.
  *
  * Idempotency. The selection is deterministic; the queue collapses repeated work keys while they
  * are pending; a vector the index already holds unchanged is not enqueued again (a rerun after the
  * embedder finished sends nothing); a duplicate that still gets through (a standard queue cannot
  * recognise a key sent in an earlier call) is answered by the embedder without an embedding call,
  * because it finds the stored vector unchanged. A stored vector that conflicts with a record
  * (key-bound metadata or text hash differ) refuses the whole enqueue before anything is sent (law
  * 3).
  *
  * Every text object must exist with the hash the record states (read-only `head`): the embedder
  * would otherwise only find out one delivery at a time. All items are built and size-checked
  * before the first send, so a refusal sends nothing.
  *
  * Reads only, apart from the sends. No delete, purge or index change.
  */
final class EmbeddingEnqueuer(
    source: ObjectStore,
    rows: GraphRowSource,
    layout: VectorLayout,
    admin: VectorIndexAdmin,
    vectors: VectorWritePort,
    model: EmbeddingModelIdentity,
    texts: SummaryTextCheck,
    queue: EmbeddingWorkQueue,
    retry: RetryPolicy = RetryPolicy.Default,
    selection: RecordSelection = RecordSelection.All
):
  private var retried = 0

  def enqueue(
      outputRoot: String,
      maxItems: Int,
      ignoreStored: Boolean = false
  ): Either[StorageError, EnqueueReport] =
    retried = 0
    if maxItems < 1 || maxItems > EmbeddingEnqueuer.MaxItems then
      Left(
        StorageError.InvalidArgument(s"max items is outside 1..${EmbeddingEnqueuer.MaxItems}")
      )
    else if maxItems > queue.config.maxDepth then
      Left(
        StorageError.TooLarge("items to enqueue", maxItems.toLong, queue.config.maxDepth.toLong)
      )
    else
      for
        _ <- Either.cond(
          texts.environment == layout.environment && texts.runScope == layout.runScope,
          (),
          StorageError.IntegrityFailure(
            "the summary text check and the vector layout name different deployments"
          )
        )
        root <- S3Location.parse(outputRoot)
        whole <- retrying(S3VectorsRunReader.read(source, rows, root, layout))
        _ <- retrying(VectorIndexGuard.verifyAll(admin, layout, model))
        // D-07: the same deterministic rule the batch loader uses, so the held-out set the loader
        // never embeds is exactly the set an `Only` selection enqueues
        picked = selection(whole.summaries.records)
        run = whole.copy(summaries = whole.summaries.copy(records = picked.kept))
        runId = run.manifest.header.runId
        selected <- select(run, maxItems, ignoreStored)
        items <- build(selected._1, runId)
        result <- send(items)
      yield EnqueueReport(
        runId,
        whole.summaries.records.size,
        maxItems,
        result._1,
        result._2,
        selected._2,
        selected._3,
        result._3,
        retried,
        items.map(_.messageBytes).maxOption.getOrElse(0),
        picked.deselected,
        picked.allowlistUnmatched
      )

  /** (the selected records with their metadata, already stored, metadata skipped) */
  private def select(
      run: S3VectorsRun,
      maxItems: Int,
      ignoreStored: Boolean
  ): Either[StorageError, (Vector[(SummaryRecord, VectorMetadata)], Int, Int)] =
    val picked = mutable.ArrayBuffer.empty[(SummaryRecord, VectorMetadata)]
    var stored = 0
    var skipped = 0
    val chunkSize = vectors.limits.maxGetBatch
    val it = run.summaries.records.iterator
    var failure: Option[StorageError] = None
    while failure.isEmpty && picked.size < maxItems && it.hasNext do
      // the next records that can be stored at all, at most one GetVectors call's worth
      val chunk = mutable.ArrayBuffer.empty[(SummaryRecord, VectorMetadata)]
      while chunk.size < math.min(chunkSize, maxItems - picked.size) && it.hasNext do
        val r = it.next()
        VectorMetadata.of(r, model, vectors.limits) match
          case Left(_) => skipped += 1
          case Right(md) => chunk += (r -> md)
      val present: Either[StorageError, Map[(VectorIndexType, String), StoredVector]] =
        if ignoreStored || chunk.isEmpty then Right(Map.empty)
        else
          chunk.toVector.groupBy(_._1.indexType).toVector.sortBy(_._1.wire).foldLeft[
            Either[StorageError, Map[(VectorIndexType, String), StoredVector]]
          ](Right(Map.empty)) { (acc, g) =>
            acc.flatMap { done =>
              retrying(vectors.get(layout.indexRef(g._1), g._2.map(_._1.vectorKey))).map(found =>
                done ++ found.map(v => (g._1, v.key) -> v)
              )
            }
          }
      present match
        case Left(e) => failure = Some(e)
        case Right(have) =>
          chunk.foreach { (r, md) =>
            if failure.isEmpty && picked.size < maxItems then
              VectorDecision.of(r.vectorKey, md, model, have.get((r.indexType, r.vectorKey))) match
                case VectorDecision.Unchanged => stored += 1
                case VectorDecision.Conflict(code, detail) =>
                  failure = Some(
                    StorageError.IntegrityFailure(
                      s"${StorageError.ascii(code)}: ${StorageError.ascii(detail)}"
                    )
                  )
                case _ => picked += (r -> md)
          }
    failure.toLeft((picked.toVector, stored, skipped))

  private def build(
      selected: Vector[(SummaryRecord, VectorMetadata)],
      runId: String
  ): Either[StorageError, Vector[EmbeddingWorkItem]] =
    selected.foldLeft[Either[StorageError, Vector[EmbeddingWorkItem]]](Right(Vector.empty)) {
      case (acc, (r, md)) =>
        acc.flatMap { done =>
          for
            _ <- retrying(texts.verify(r.summaryId, r.textHash))
            ref <- texts.textRef(r.summaryId)
            item <- EmbeddingWorkItem.of(
              r.indexType,
              r.summaryId,
              ref,
              r.textHash,
              model,
              runId,
              queue.config.limits,
              Some(md)
            )
          yield done :+ item
        }
    }

  /** (accepted, duplicates, send calls) */
  private def send(items: Vector[EmbeddingWorkItem]): Either[StorageError, (Int, Int, Int)] =
    var calls = 0
    items.grouped(queue.config.limits.maxBatch).foldLeft[Either[StorageError, (Int, Int, Int)]](
      Right((0, 0, 0))
    ) { (acc, chunk) =>
      acc.flatMap { (a, d, _) =>
        retrying {
          calls += 1
          queue.enqueue(chunk)
        }.map(r => (a + r.accepted, d + r.duplicates, calls))
      }
    }

  @tailrec
  private def retrying[A](call: => Either[StorageError, A], attempt: Int = 1)
      : Either[StorageError, A] =
    call match
      case Left(e) if e.transient && attempt < retry.maxAttempts =>
        retried += 1
        retry.sleep(retry.delayBefore(attempt))
        retrying(call, attempt + 1)
      case other => other

object EmbeddingEnqueuer:
  /** The most items one enqueue sends: a hard bound on the memory of the built messages. */
  val MaxItems: Int = 20000
