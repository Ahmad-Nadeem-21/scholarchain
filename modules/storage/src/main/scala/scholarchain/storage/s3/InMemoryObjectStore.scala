package scholarchain.storage.s3

import scholarchain.core.ids.CanonicalOrder
import scholarchain.storage.StorageError

/** In-memory fake of the [[ObjectStore]] port, for tests and for later storage sub-steps.
  *
  * It enforces the same argument rules and limits as a real adapter ([[ObjectStoreRules]]) and the
  * same semantics: `putIfAbsent` never replaces an object, keys list in UTF-8 binary order, and
  * paging follows an opaque continuation token. It stores copies of every array it is given or
  * returns. All access is synchronized, so concurrent `putIfAbsent` calls on one key have exactly
  * one winner, like S3's conditional write.
  *
  * Test hooks (not part of the port): [[writeCount]] counts bodies actually stored, and
  * [[injectTransientFaults]] makes the next calls fail with `StorageError.Transient`.
  *
  * @param buckets
  *   the buckets that exist; any other bucket name is refused, which catches a misconfigured bucket
  */
final class InMemoryObjectStore(
    buckets: Set[String],
    val limits: ObjectStoreLimits = ObjectStoreLimits.Default
) extends ObjectStore:

  private final case class Entry(head: ObjectHead, bytes: Array[Byte])

  private val lock = new Object
  private val data = scala.collection.mutable.Map.empty[(String, String), Entry]
  private var writes = 0
  private var faults = 0

  def writeCount: Int = lock.synchronized(writes)

  /** The next `n` port calls fail with a transient error. */
  def injectTransientFaults(n: Int): Unit = lock.synchronized { faults = n }

  /** Every stored key of a bucket, in binary order (test inspection only). */
  def keys(bucket: String): Vector[String] = lock.synchronized {
    data.keys.collect { case (b, k) if b == bucket => k }.toVector
      .sortWith(CanonicalOrder.compare(_, _) < 0)
  }

  private def fault(): Option[StorageError] =
    if faults > 0 then
      faults -= 1
      Some(StorageError.Transient("injected transient fault"))
    else None

  private def bucketExists(bucket: String): Either[StorageError, Unit] =
    if buckets.contains(bucket) then Right(())
    else Left(StorageError.InvalidArgument(s"no such bucket ${ObjectStoreRules.show(bucket)}"))

  def putIfAbsent(
      ref: ObjectRef,
      bytes: Array[Byte],
      contentType: String,
      userMetadata: Map[String, String]
  ): Either[StorageError, PutOutcome] =
    for
      _ <- ObjectStoreRules.checkRef(ref, limits)
      _ <- bucketExists(ref.bucket)
      _ <- ObjectStoreRules.checkContentType(contentType)
      _ <- ObjectStoreRules.checkMetadata(Option(userMetadata).getOrElse(Map.empty), limits)
      _ <- Either.cond(bytes != null, (), StorageError.InvalidArgument("body is missing"))
      _ <- Either.cond(
        bytes.length <= limits.maxObjectBytes,
        (),
        StorageError.TooLarge("object bytes", bytes.length.toLong, limits.maxObjectBytes)
      )
      out <- lock.synchronized {
        fault().toLeft(()).flatMap { _ =>
          val hash = ObjectHash.of(bytes)
          data.get((ref.bucket, ref.key)) match
            case Some(existing) if existing.head.contentHash == hash =>
              Right(PutOutcome.Unchanged(existing.head))
            case Some(existing) =>
              Left(StorageError.ConflictingContent(ref.uri, existing.head.contentHash, hash))
            case None =>
              val head = ObjectHead(ref, bytes.length.toLong, hash, contentType, userMetadata)
              data((ref.bucket, ref.key)) = Entry(head, bytes.clone())
              writes += 1
              Right(PutOutcome.Created(head))
        }
      }
    yield out

  def head(ref: ObjectRef): Either[StorageError, Option[ObjectHead]] =
    for
      _ <- ObjectStoreRules.checkRef(ref, limits)
      _ <- bucketExists(ref.bucket)
      out <- lock.synchronized {
        fault().toLeft(data.get((ref.bucket, ref.key)).map(_.head))
      }
    yield out

  def get(ref: ObjectRef, maxBytes: Long): Either[StorageError, Option[StoredObject]] =
    for
      _ <- ObjectStoreRules.checkRef(ref, limits)
      _ <- bucketExists(ref.bucket)
      _ <- Either.cond(
        maxBytes >= 0,
        (),
        StorageError.InvalidArgument(s"maxBytes $maxBytes is negative")
      )
      out <- lock.synchronized {
        fault().toLeft(()).flatMap { _ =>
          data.get((ref.bucket, ref.key)) match
            case None => Right(None)
            case Some(e) =>
              val bound = math.min(maxBytes, limits.maxObjectBytes)
              if e.head.sizeBytes > bound then
                Left(StorageError.TooLarge(s"object ${ref.uri}", e.head.sizeBytes, bound))
              else Right(Some(StoredObject(e.head, e.bytes.clone())))
        }
      }
    yield out

  def list(
      bucket: String,
      prefix: String,
      continuation: Option[String],
      pageSize: Int
  ): Either[StorageError, ListPage] =
    for
      _ <- ObjectStoreRules.checkBucket(bucket)
      _ <- bucketExists(bucket)
      _ <- ObjectStoreRules.checkPrefix(prefix, limits)
      _ <- ObjectStoreRules.checkPageSize(pageSize, limits)
      out <- lock.synchronized {
        fault().toLeft(()).map { _ =>
          val matching = data.iterator
            .collect { case ((b, k), e) if b == bucket && k.startsWith(prefix) => k -> e.head }
            .toVector
            .sortWith((a, b) => CanonicalOrder.compare(a._1, b._1) < 0)
          // The token is the last key of the previous page; the next page starts strictly after it.
          val after = continuation.fold(matching)(t =>
            matching.dropWhile((k, _) => CanonicalOrder.compare(k, t) <= 0)
          )
          val page = after.take(pageSize)
          val next = if after.size > pageSize then page.lastOption.map(_._1) else None
          ListPage(page.map((k, h) => ObjectListing(ObjectRef(bucket, k), h.sizeBytes)), next)
        }
      }
    yield out
