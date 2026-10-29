package scholarchain.storage.vectors

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

import scala.collection.mutable

import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectStoreRules

/** One vector as a `PutVectors` call takes it: the key, the float32 embedding and the full metadata
  * (S3 Vectors replaces a vector completely when its key exists, so a put always carries all of
  * it).
  */
final case class VectorToPut(key: String, embedding: Vector[Float], metadata: VectorMetadata)

/** One vector as `ListVectors` or `GetVectors` returns it. `embedding` is absent when the call did
  * not ask for data; `metadata` is the raw stored JSON, which the loader decodes strictly
  * ([[VectorMetadata.fromJson]]) because nothing guarantees that a vector in an index was written
  * by this module.
  */
final case class StoredVector(key: String, embedding: Option[Vector[Float]], metadata: ujson.Value)

/** One page of a listing. `next` set means the caller asks again with it as the page token. */
final case class VectorPage(vectors: Vector[StoredVector], next: Option[String])

/** The write and inventory side of S3 Vectors: the only way ScholarChain puts vectors into an
  * index. The loader path is its only caller; the runtime query side (S4c) gets a separate read
  * port that shares nothing with this trait.
  *
  * There is deliberately NO delete, purge, truncate or clear method (law 10, escalation rule 2,
  * decision D-03): a key that a run no longer contains goes into a [[VectorDeletionPlan]] that a
  * human approves and an approved operational script performs. Removing the delete capability from
  * the port is enforced by a reflection test.
  *
  *   - `put` writes 1 to `limits.maxPutBatch` vectors. A key that exists is REPLACED COMPLETELY
  *     (data and metadata): S3 Vectors has no metadata-only update, so rewriting the metadata of a
  *     reused embedding is a put of the whole vector. The call is atomic: a validation error
  *     (ValidationException, 400) rejects the whole request. A fault that may succeed on retry is
  *     [[StorageError.Transient]]; a put is idempotent, so a retry after a lost acknowledgement
  *     writes the same vectors again.
  *   - `list` returns keys and metadata, not data (cheap, paged: 1 to 1,000 per page).
  *   - `get` returns data and metadata for up to `limits.maxGetBatch` keys; a key that does not
  *     exist is absent from the answer.
  *
  * Every method returns an `Either`; only `Transient` may be retried, under a bounded policy.
  */
trait VectorWritePort:
  def limits: VectorLimits
  def put(index: VectorIndexRef, batch: Vector[VectorToPut]): Either[StorageError, Unit]
  def list(
      index: VectorIndexRef,
      pageToken: Option[String],
      maxResults: Int
  ): Either[StorageError, VectorPage]
  def get(index: VectorIndexRef, keys: Vector[String]): Either[StorageError, Vector[StoredVector]]

/** Turns text into an embedding. The model identity (ID, version, dimension, metric) is the
  * embedder's own, so a vector can never be stored under an identity other than the one that made
  * it (law 3). Real implementations call a model and live in `rag` (CLAUDE.md boundary rule 5);
  * this module has none and makes no model call.
  */
trait TextEmbedder:
  def model: EmbeddingModelIdentity

  /** One embedding of exactly `model.dimension` values, or a typed error: `Transient` may be
    * retried, anything else rejects that text.
    */
  def embed(text: String): Either[StorageError, Vector[Float]]

/** A deterministic in-process embedder for tests: the same text under the same model ID and version
  * always gives the same vector, and another model version gives another one. It calls nothing
  * outside the process. It counts its calls so a test can say exactly how many embeddings a load
  * asked for.
  */
final class DeterministicTextEmbedder(val model: EmbeddingModelIdentity) extends TextEmbedder:
  private val lock = new Object
  private var count = 0
  private val seen = mutable.ArrayBuffer.empty[String]
  private var faults = 0
  private var fault: StorageError = StorageError.Transient("embedding model is throttling")
  private val rejected = mutable.Map.empty[String, StorageError]
  private val wrongSize = mutable.Set.empty[String]

  /** Every `embed` call, including the ones that failed. */
  def calls: Int = lock.synchronized(count)

  /** The text of every call, in order. */
  def texts: Vector[String] = lock.synchronized(seen.toVector)

  /** The next `n` calls fail with `error` (transient by default) before they do anything. */
  def failNext(
      n: Int,
      error: StorageError = StorageError.Transient("embedding model is throttling")
  ): Unit =
    lock.synchronized {
      faults = n
      fault = error
    }

  /** Every call for exactly this text fails with `error`. */
  def rejectText(text: String, error: StorageError): Unit =
    lock.synchronized { rejected(text) = error }

  /** Every call for exactly this text returns a vector of the wrong size. */
  def answerWrongSizeFor(text: String): Unit = lock.synchronized { wrongSize += text }

  def embed(text: String): Either[StorageError, Vector[Float]] = lock.synchronized {
    count += 1
    seen += text
    if faults > 0 then
      faults -= 1
      Left(fault)
    else
      rejected.get(text) match
        case Some(e) => Left(e)
        case None =>
          val size = if wrongSize.contains(text) then model.dimension + 1 else model.dimension
          Right(DeterministicTextEmbedder.vectorFor(model, text, size))
  }

object DeterministicTextEmbedder:
  /** `size` floats in [-1, 1) derived from SHA-256 of model ID, model version and text. */
  def vectorFor(model: EmbeddingModelIdentity, text: String, size: Int): Vector[Float] =
    val seed = s"${model.modelId}|${model.modelVersion}|$text".getBytes(UTF_8)
    val out = Vector.newBuilder[Float]
    var block = 0
    var produced = 0
    while produced < size do
      val md = MessageDigest.getInstance("SHA-256")
      md.update(seed)
      md.update(ByteBuffer.allocate(4).putInt(block).array())
      val digest = md.digest()
      var i = 0
      while i + 4 <= digest.length && produced < size do
        val n = ByteBuffer.wrap(digest, i, 4).getInt
        out += (n.toDouble / Int.MaxValue.toDouble).toFloat
        produced += 1
        i += 4
      block += 1
    out.result()

/** Vectors held in memory (the contract-test fake of [[VectorWritePort]]). It applies the service
  * rules, so a test that passes here would pass the same checks in the real adapter: the index must
  * exist, a put is 1 to `maxPutBatch` vectors with distinct keys of at most 1,024 characters, every
  * embedding has the index dimension, the metadata passes the strict reader and the 2 KB / 40 KB /
  * 50-key limits, and the request is at most `maxRequestPayloadBytes`. A refused put changes
  * nothing. A put of an existing key replaces the vector completely.
  *
  * Test hooks, none of them part of the port: counters, injected faults (`injectPutFaults`,
  * `failPutCall`, `injectListFaults`, `injectGetFaults`), `poison` (a put naming that key is
  * rejected as invalid, to test the isolation of one bad vector), `beforeList` (runs at the start
  * of each `list`, to test what happens between the pointer read and the inventory) and `seed`
  * (puts vectors as if an earlier load or another tool had written them; counted by nothing).
  */
final class InMemoryVectorStore(
    indexes: Set[VectorIndexRef],
    val dimension: Int,
    val limits: VectorLimits = VectorLimits.Default
) extends VectorWritePort:
  private val lock = new Object
  private val data = mutable.Map.empty[VectorIndexRef, mutable.TreeMap[String, StoredVector]]
  private val putLog = mutable.ArrayBuffer.empty[(VectorIndexRef, Vector[String])]
  private var putCount = 0
  private var listCount = 0
  private var getCount = 0
  private var putFaults = 0
  private var putFault: StorageError = StorageError.Transient("vector store is throttling")
  private var failAt = Map.empty[Int, StorageError]
  private var listFaults = 0
  private var getFaults = 0
  private val poisoned = mutable.Set.empty[String]

  /** Runs at the start of every `list`, before it reads. */
  @volatile var beforeList: () => Unit = () => ()

  def putCalls: Int = lock.synchronized(putCount)
  def listCalls: Int = lock.synchronized(listCount)
  def getCalls: Int = lock.synchronized(getCount)

  /** Every put that was accepted: the index and the keys, in call order. */
  def acceptedPuts: Vector[(VectorIndexRef, Vector[String])] = lock.synchronized(putLog.toVector)

  /** Vectors accepted by `put` (a key put twice counts twice). */
  def vectorsPut: Int = lock.synchronized(putLog.map(_._2.size).sum)

  def injectPutFaults(
      n: Int,
      error: StorageError = StorageError.Transient("vector store is throttling")
  ): Unit =
    lock.synchronized {
      putFaults = n
      putFault = error
    }

  /** The `k`-th `put` call (1-based, counting every call) fails with `error` before it acts. */
  def failPutCall(k: Int, error: StorageError): Unit =
    lock.synchronized { failAt = failAt + (k -> error) }

  def injectListFaults(n: Int): Unit = lock.synchronized { listFaults = n }
  def injectGetFaults(n: Int): Unit = lock.synchronized { getFaults = n }
  def poison(key: String): Unit = lock.synchronized { poisoned += key }

  /** Puts vectors without any check or counter, as if they were already in the index. */
  def seed(index: VectorIndexRef, vectors: Vector[VectorToPut]): Unit = lock.synchronized {
    val rows = data.getOrElseUpdate(index, mutable.TreeMap.empty)
    vectors.foreach(v => rows(v.key) = StoredVector(v.key, Some(v.embedding), v.metadata.toJson))
  }

  /** Puts a vector whose metadata is not valid, to model an index written by something else. */
  def seedRaw(index: VectorIndexRef, key: String, metadata: ujson.Value): Unit =
    lock.synchronized {
      val rows = data.getOrElseUpdate(index, mutable.TreeMap.empty)
      rows(key) = StoredVector(key, Some(Vector.fill(dimension)(0.5f)), metadata)
    }

  def keys(index: VectorIndexRef): Vector[String] =
    lock.synchronized(data.get(index).fold(Vector.empty[String])(_.keys.toVector))

  def stored(index: VectorIndexRef, key: String): Option[StoredVector] =
    lock.synchronized(data.get(index).flatMap(_.get(key)))

  def size(index: VectorIndexRef): Int = lock.synchronized(data.get(index).fold(0)(_.size))

  /** Everything an index holds, with data and metadata, for the in-memory query executor
    * ([[InMemoryVectorQueryExecutor]]). Not part of the port.
    */
  private[storage] def rowsOf(index: VectorIndexRef): Either[StorageError, Vector[StoredVector]] =
    lock.synchronized(known(index).map(_ =>
      data.get(index).fold(Vector.empty[StoredVector])(_.values.toVector)
    ))

  private def show(s: String) = ObjectStoreRules.show(s)

  private def known(index: VectorIndexRef): Either[StorageError, Unit] =
    Either.cond(indexes.contains(index), (), StorageError.NotFound(s"vector index ${index.show}"))

  private def checked(batch: Vector[VectorToPut]): Either[StorageError, Unit] =
    if batch.isEmpty || batch.size > limits.maxPutBatch then
      Left(StorageError.InvalidArgument(s"a put holds 1 to ${limits.maxPutBatch} vectors"))
    else if batch.map(_.key).distinct.size != batch.size then
      Left(StorageError.InvalidArgument("a put may not repeat a key"))
    else
      val bad = batch.collectFirst {
        case v if v.key.isEmpty || v.key.length > limits.maxVectorKeyChars =>
          s"key ${show(v.key.take(40))}"
        case v if v.embedding.size != dimension =>
          s"embedding of ${show(v.key)} has ${v.embedding.size} values, the index has $dimension"
        case v if VectorMetadata.fromJson(v.metadata.toJson, limits).isLeft =>
          s"metadata of ${show(v.key)}"
        case v if poisoned.contains(v.key) => s"vector ${show(v.key)}"
      }
      bad match
        case Some(what) => Left(StorageError.InvalidArgument(s"validation error: $what"))
        case None =>
          val bytes = batch.map(v =>
            v.key.getBytes(UTF_8).length.toLong + 4L * v.embedding.size +
              ujson.write(v.metadata.toJson).getBytes(UTF_8).length
          ).sum
          if bytes > limits.maxRequestPayloadBytes then
            Left(StorageError.TooLarge("put request bytes", bytes, limits.maxRequestPayloadBytes))
          else Right(())

  def put(index: VectorIndexRef, batch: Vector[VectorToPut]): Either[StorageError, Unit] =
    lock.synchronized {
      putCount += 1
      if putFaults > 0 then
        putFaults -= 1
        Left(putFault)
      else
        failAt.get(putCount) match
          case Some(e) => Left(e)
          case None =>
            for
              _ <- known(index)
              _ <- checked(batch)
            yield
              val rows = data.getOrElseUpdate(index, mutable.TreeMap.empty)
              batch.foreach(v =>
                rows(v.key) = StoredVector(v.key, Some(v.embedding), v.metadata.toJson)
              )
              putLog += (index -> batch.map(_.key))
    }

  def list(
      index: VectorIndexRef,
      pageToken: Option[String],
      maxResults: Int
  ): Either[StorageError, VectorPage] =
    beforeList()
    lock.synchronized {
      listCount += 1
      if listFaults > 0 then
        listFaults -= 1
        Left(StorageError.Transient("vector store is throttling"))
      else if maxResults < 1 || maxResults > 1000 then
        Left(StorageError.InvalidArgument("a listing page holds 1 to 1000 vectors"))
      else
        known(index).map { _ =>
          val rows = data.get(index).fold(Vector.empty[StoredVector])(_.values.toVector)
          val after = pageToken.fold(rows)(t => rows.dropWhile(_.key <= t))
          val page = after.take(maxResults)
          val next = if after.size > page.size then page.lastOption.map(_.key) else None
          VectorPage(page.map(v => v.copy(embedding = None)), next)
        }
    }

  def get(index: VectorIndexRef, keys: Vector[String]): Either[StorageError, Vector[StoredVector]] =
    lock.synchronized {
      getCount += 1
      if getFaults > 0 then
        getFaults -= 1
        Left(StorageError.Transient("vector store is throttling"))
      else if keys.isEmpty || keys.size > limits.maxGetBatch then
        Left(StorageError.InvalidArgument(s"a get holds 1 to ${limits.maxGetBatch} keys"))
      else known(index).map(_ => keys.flatMap(k => data.get(index).flatMap(_.get(k))))
    }
