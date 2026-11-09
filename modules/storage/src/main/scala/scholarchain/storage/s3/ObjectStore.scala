package scholarchain.storage.s3

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.config.ConfigText
import scholarchain.core.ids.Digest
import scholarchain.storage.StorageError

/** One object address: a bucket and a key. Build one with [[ObjectRef.of]]; the constructor is open
  * only so that tests and adapters can pattern match, and every port method validates its refs
  * again ([[ObjectStoreRules.checkRef]]).
  */
final case class ObjectRef(bucket: String, key: String):
  def uri: String = s"s3://$bucket/$key"

object ObjectRef:
  /** Validated reference. See [[ObjectStoreRules.checkRef]] for the rules. */
  def of(
      bucket: String,
      key: String,
      limits: ObjectStoreLimits = ObjectStoreLimits.Default
  ): Either[StorageError, ObjectRef] =
    val r = ObjectRef(bucket, key)
    ObjectStoreRules.checkRef(r, limits).map(_ => r)

/** Content hashes of stored bytes. The format is the core `ContentHash` format (`sha256:<64
  * lowercase hex>`) and, for UTF-8 text, equals `ContentHash.of(text)`.
  */
object ObjectHash:
  def of(bytes: Array[Byte]): String = "sha256:" + Digest.sha256Hex(bytes)
  def ofText(text: String): String = of(text.getBytes(UTF_8))

/** Bounds a port enforces. The S3 values are the documented service limits (see the S1 report for
  * the sources); `maxObjectBytes` is ScholarChain's own bound for objects this port handles whole,
  * in memory. Parquet part files are read whole through `get` only by `ParquetGraphRowSource`,
  * under its own bounds; the loaders never copy Parquet through this port.
  *
  * @param maxKeyBytes
  *   S3 object key limit: 1,024 bytes of UTF-8
  * @param maxListPageSize
  *   ListObjectsV2 returns at most 1,000 keys per request
  * @param maxUserMetadataBytes
  *   S3 user-defined metadata limit: 2 KB, measured over the UTF-8 bytes of every key and value
  * @param maxObjectBytes
  *   largest body this port reads or writes in one call
  */
final case class ObjectStoreLimits(
    maxKeyBytes: Int,
    maxListPageSize: Int,
    maxUserMetadataBytes: Int,
    maxObjectBytes: Long
)

object ObjectStoreLimits:
  val Default: ObjectStoreLimits = ObjectStoreLimits(
    maxKeyBytes = 1024,
    maxListPageSize = 1000,
    maxUserMetadataBytes = 2048,
    maxObjectBytes = 64L * 1024 * 1024
  )

/** What a head or put reports about a stored object.
  *
  * @param contentHash
  *   `sha256:<hex>` of the body, computed by the port at put time and stored as user metadata under
  *   [[ObjectStore.ContentHashKey]] (an adapter also sends it as the S3 SHA-256 checksum so the
  *   service verifies the upload)
  * @param userMetadata
  *   the caller's metadata, without the reserved content-hash entry
  */
final case class ObjectHead(
    ref: ObjectRef,
    sizeBytes: Long,
    contentHash: String,
    contentType: String,
    userMetadata: Map[String, String]
)

/** A fully read object. The array is a copy; mutating it does not change the store. */
final case class StoredObject(head: ObjectHead, bytes: Array[Byte]):
  def text: String = new String(bytes, UTF_8)

/** One entry of a listing. */
final case class ObjectListing(ref: ObjectRef, sizeBytes: Long)

/** One page of a listing, in UTF-8 binary key order. `nextToken` is `None` on the last page. */
final case class ListPage(entries: Vector[ObjectListing], nextToken: Option[String])

enum PutOutcome:
  /** The key did not exist; the object was written. */
  case Created(head: ObjectHead)

  /** The key already held exactly this content; nothing was written (idempotent no-op). */
  case Unchanged(head: ObjectHead)

/** The object-storage port (ordinary S3).
  *
  * Deliberate shape:
  *   - There is one write: [[putIfAbsent]]. An adapter implements it with an `If-None-Match: *`
  *     conditional PUT, and on a 412 response it reads the existing object's hash. Same content is
  *     `Unchanged`; different content is `ConflictingContent`. Nothing is ever overwritten.
  *   - There is no delete, copy-over, or truncate operation. Removal is only ever a deletion plan
  *     ([[ObjectStoreOps.planDeletion]]) that a human approves (escalation rule 2).
  *   - Listing is paged and bounded. `pageSize` must be in `[1, limits.maxListPageSize]`.
  *   - Every call returns an `Either`; a transient fault is `StorageError.Transient` and the caller
  *     applies a bounded retry.
  */
trait ObjectStore:
  def limits: ObjectStoreLimits

  def putIfAbsent(
      ref: ObjectRef,
      bytes: Array[Byte],
      contentType: String,
      userMetadata: Map[String, String]
  ): Either[StorageError, PutOutcome]

  def head(ref: ObjectRef): Either[StorageError, Option[ObjectHead]]

  /** Reads the whole body. `None` when the key does not exist. A body larger than `maxBytes` (or
    * than `limits.maxObjectBytes`) is `TooLarge`, never truncated.
    */
  def get(ref: ObjectRef, maxBytes: Long): Either[StorageError, Option[StoredObject]]

  def list(
      bucket: String,
      prefix: String,
      continuation: Option[String],
      pageSize: Int
  ): Either[StorageError, ListPage]

object ObjectStore:
  /** Reserved user-metadata key holding the body's content hash. Callers may not set it. */
  val ContentHashKey: String = "sc-content-hash"

/** Argument rules shared by every implementation (the fake and the real adapters). */
object ObjectStoreRules:
  private val BucketName = "^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$".r
  private val MetaKey = "^[a-z0-9][a-z0-9-]{0,63}$".r

  def checkBucket(bucket: String): Either[StorageError, Unit] =
    if bucket != null && BucketName.matches(bucket) then Right(())
    else Left(StorageError.InvalidArgument(s"malformed bucket name ${show(bucket)}"))

  /** A key is 1 to `maxKeyBytes` UTF-8 bytes, has no control character, does not start with `/`,
    * has no empty segment (`//`), and has no `.` or `..` segment.
    */
  def checkKey(key: String, limits: ObjectStoreLimits): Either[StorageError, Unit] =
    if key == null || key.isEmpty then Left(StorageError.InvalidArgument("object key is empty"))
    else if key.getBytes(UTF_8).length > limits.maxKeyBytes then
      Left(StorageError.TooLarge(
        "object key bytes",
        key.getBytes(UTF_8).length,
        limits.maxKeyBytes
      ))
    else if key.exists(c => c < ' ' || c == 0x7f) then
      Left(StorageError.InvalidArgument("object key contains a control character"))
    else if key.startsWith("/") then
      Left(StorageError.InvalidArgument("object key starts with '/'"))
    else
      val segments = key.split("/", -1).toVector
      if segments.exists(_.isEmpty) then
        Left(StorageError.InvalidArgument(s"object key ${show(key)} has an empty segment"))
      else if segments.exists(s => s == "." || s == "..") then
        Left(StorageError.InvalidArgument(s"object key ${show(key)} has a dot segment"))
      else Right(())

  def checkRef(ref: ObjectRef, limits: ObjectStoreLimits): Either[StorageError, Unit] =
    if ref == null then Left(StorageError.InvalidArgument("object reference is missing"))
    else checkBucket(ref.bucket).flatMap(_ => checkKey(ref.key, limits))

  /** Prefix for listing: may be empty or end with `/`; otherwise the same character rules as a key
    * (an empty segment can only be the trailing one).
    */
  def checkPrefix(prefix: String, limits: ObjectStoreLimits): Either[StorageError, Unit] =
    if prefix == null then Left(StorageError.InvalidArgument("prefix is missing"))
    else if prefix.isEmpty then Right(())
    else checkKey(prefix.stripSuffix("/") + "/x", limits).map(_ => ())

  def checkPageSize(pageSize: Int, limits: ObjectStoreLimits): Either[StorageError, Unit] =
    if pageSize >= 1 && pageSize <= limits.maxListPageSize then Right(())
    else
      Left(
        StorageError.InvalidArgument(
          s"page size $pageSize is outside [1, ${limits.maxListPageSize}]"
        )
      )

  /** User metadata: lowercase keys `[a-z0-9-]`, printable ASCII values (S3 stores keys in lowercase
    * and recommends US-ASCII values), not the reserved hash key, at most `maxUserMetadataBytes` of
    * UTF-8 over every key and value.
    */
  def checkMetadata(
      meta: Map[String, String],
      limits: ObjectStoreLimits
  ): Either[StorageError, Unit] =
    val problems = meta.toVector.sortBy(_._1).flatMap { (k, v) =>
      val keyOk = k != null && MetaKey.matches(k)
      val reserved = k == ObjectStore.ContentHashKey
      val valueOk = v != null && v.forall(c => c >= ' ' && c <= '~')
      (if keyOk then Vector.empty else Vector(s"metadata key ${show(k)} is malformed")) ++
        (if reserved then Vector(s"metadata key ${show(k)} is reserved") else Vector.empty) ++
        (if valueOk then Vector.empty
         else Vector(s"metadata value of ${show(k)} is not printable ASCII"))
    }
    if problems.nonEmpty then Left(StorageError.InvalidArgument(problems.mkString("; ")))
    else
      val bytes =
        meta.iterator.map((k, v) => k.getBytes(UTF_8).length + v.getBytes(UTF_8).length).sum
      if bytes > limits.maxUserMetadataBytes then
        Left(StorageError.TooLarge("user metadata bytes", bytes, limits.maxUserMetadataBytes))
      else Right(())

  def checkContentType(contentType: String): Either[StorageError, Unit] =
    if contentType != null && contentType.matches(
        "^[a-z0-9.+-]+/[a-z0-9.+-]+(; charset=[A-Za-z0-9-]+)?$"
      )
    then Right(())
    else Left(StorageError.InvalidArgument(s"malformed content type ${show(contentType)}"))

  /** The one way a value that came from outside (a manifest, a metrics file, a marker, a key or a
    * file name) is shown in an error message (D-09 m2, D-12 m1). It is `ConfigText.escape`: the
    * value in double quotes, `"` and `\` escaped, every UTF-16 unit outside printable ASCII written
    * as `\uXXXX` (uppercase hex). Longer values are cut to 200 characters first and end in `...`
    * after the closing quote. `null` shows as `null`.
    */
  def show(s: String): String =
    if s == null then "null"
    else if s.length > 200 then ConfigText.escape(s.take(200)) + "..."
    else ConfigText.escape(s)

/** A deletion plan: data only. The port has no way to execute it. A human approves a plan
  * (escalation rule 2) and an approved operational script performs it.
  *
  * @param before
  *   inventory of everything under `prefix` when the plan was made
  * @param deletions
  *   the subset proposed for deletion
  * @param expectedAfter
  *   `before` minus `deletions`; compare it with a fresh inventory after the approved run
  */
final case class DeletionPlan(
    bucket: String,
    prefix: String,
    before: Vector[ObjectListing],
    deletions: Vector[ObjectListing],
    expectedAfter: Vector[ObjectListing]
):
  val requiresHumanApproval: Boolean = true
  def deletionBytes: Long = deletions.map(_.sizeBytes).sum

  def toJson: ujson.Value =
    def inv(xs: Vector[ObjectListing]) =
      ujson.Arr.from(xs.map(e =>
        ujson.Obj("key" -> e.ref.key, "sizeBytes" -> e.sizeBytes.toDouble)
      ))
    ujson.Obj(
      "planVersion" -> "s3-deletion-plan-v1",
      "bucket" -> bucket,
      "prefix" -> prefix,
      "requiresHumanApproval" -> true,
      "before" -> inv(before),
      "deletions" -> inv(deletions),
      "expectedAfter" -> inv(expectedAfter)
    )

/** Helpers built on the port. */
object ObjectStoreOps:
  /** Lists every object under `prefix`, following pages, and stops with `TooLarge` when more than
    * `maxObjects` exist (it never silently truncates). The page count is bounded as well, so an
    * adapter that returns endless empty pages cannot loop forever.
    */
  def listAll(
      store: ObjectStore,
      bucket: String,
      prefix: String,
      maxObjects: Int
  ): Either[StorageError, Vector[ObjectListing]] =
    val pageSize = math.max(1, math.min(store.limits.maxListPageSize, maxObjects + 1))
    val maxPages = maxObjects / pageSize + 3
    @scala.annotation.tailrec
    def loop(
        token: Option[String],
        acc: Vector[ObjectListing],
        pages: Int
    ): Either[StorageError, Vector[ObjectListing]] =
      if pages >= maxPages then
        Left(StorageError.TooLarge("listing pages", pages.toLong, maxPages.toLong))
      else
        store.list(bucket, prefix, token, pageSize) match
          case Left(e) => Left(e)
          case Right(page) =>
            val all = acc ++ page.entries
            if all.size > maxObjects then
              Left(StorageError.TooLarge(
                s"objects under ${ObjectStoreRules.show(prefix)}",
                all.size.toLong,
                maxObjects.toLong
              ))
            else
              page.nextToken match
                case None => Right(all)
                case Some(t) => loop(Some(t), all, pages + 1)
    loop(None, Vector.empty, 0)

  /** Builds a deletion plan under a non-empty prefix. `select` picks the objects proposed for
    * deletion; it sees only listing data (key and size).
    */
  def planDeletion(
      store: ObjectStore,
      bucket: String,
      prefix: String,
      maxObjects: Int,
      select: ObjectListing => Boolean
  ): Either[StorageError, DeletionPlan] =
    if prefix == null || prefix.isEmpty || !prefix.endsWith("/") then
      Left(StorageError.InvalidArgument("a deletion plan needs a non-empty prefix ending in '/'"))
    else
      listAll(store, bucket, prefix, maxObjects).map { before =>
        val (del, keep) = before.partition(select)
        DeletionPlan(bucket, prefix, before, del, keep)
      }
