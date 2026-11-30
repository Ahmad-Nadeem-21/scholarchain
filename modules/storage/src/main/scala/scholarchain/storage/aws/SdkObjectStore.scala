package scholarchain.storage.aws

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.S3Exception

import scholarchain.core.config.AwsSettings
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.s3.*

/** The real [[ObjectStore]]: ordinary S3 through the AWS SDK for Java v2. It is meant to pass the
  * same `ObjectStoreContract` as the in-memory fake (the live spec instantiates it).
  *
  *   - `putIfAbsent` is one PutObject with `If-None-Match: *`. A 412 (the key exists) reads the
  *     existing object's hash: the same content is `Unchanged`, different content is
  *     `ConflictingContent`. A 409 (a conflicting conditional write is in flight) is settled the
  *     same way when the object is already visible, and is `Transient` when it is not. Nothing is
  *     ever overwritten.
  *   - The same argument rules and limits as the fake ([[ObjectStoreRules]]) are checked before any
  *     call, so a refused request costs nothing and is refused with the same error class.
  *   - Reads are bounded: a GET pulls at most `min(maxBytes, limits.maxObjectBytes) + 1` bytes and
  *     is `TooLarge` beyond, never truncated.
  *   - There is no delete, copy, multipart or overwrite call: the [[S3Wire]] has none.
  *   - Encryption is the bucket's default (no SSE header, no key named here).
  *
  * Retries: exactly ONE wire attempt per port call (plus, on a 409/412, one HEAD to read the
  * winner). Wrap with [[S3Adapters.retrying]] once; the SDK's own retries are off.
  */
final class SdkObjectStore(
    wire: S3Wire,
    final val limits: ObjectStoreLimits = ObjectStoreLimits.Default,
    owner: Option[String] = None,
    onClose: () => Unit = () => ()
) extends ObjectStore:

  def close(): Unit = onClose()

  private def failure(op: String, bucket: String, e: Throwable): StorageError =
    val f = AwsFailures.describe(e, S3Codes)
    AwsFailures.error(f, AwsFailures.text("s3 " + op, bucket, f, display = Some("<bucket>")))

  /** Runs one wire step; any exception becomes a typed error. */
  private def onWire[A](op: String, bucket: String)(
      body: => Either[StorageError, A]
  ): Either[StorageError, A] =
    try body
    catch
      case e: S3Exception if e.statusCode == 404 && code(e) == "NoSuchBucket" =>
        Left(StorageError.InvalidArgument(s"no such bucket ${ObjectStoreRules.show(bucket)}"))
      case NonFatal(e) => Left(failure(op, bucket, e))

  private def code(e: S3Exception): String =
    Option(e.awsErrorDetails()).flatMap(d => Option(d.errorCode())).getOrElse("none")

  def putIfAbsent(
      ref: ObjectRef,
      bytes: Array[Byte],
      contentType: String,
      userMetadata: Map[String, String]
  ): Either[StorageError, PutOutcome] =
    val meta = Option(userMetadata).getOrElse(Map.empty)
    for
      _ <- ObjectStoreRules.checkRef(ref, limits)
      _ <- ObjectStoreRules.checkContentType(contentType)
      _ <- ObjectStoreRules.checkMetadata(meta, limits)
      _ <- Either.cond(bytes != null, (), StorageError.InvalidArgument("body is missing"))
      _ <- Either.cond(
        bytes.length <= limits.maxObjectBytes,
        (),
        StorageError.TooLarge("object bytes", bytes.length.toLong, limits.maxObjectBytes)
      )
      hash = ObjectHash.of(bytes)
      out <- onWire("PutObject", ref.bucket) {
        try
          wire.putObject(
            S3Translation.putRequest(ref, bytes, contentType, meta, hash, owner),
            bytes
          )
          Right(PutOutcome.Created(ObjectHead(ref, bytes.length.toLong, hash, contentType, meta)))
        catch
          case e: S3Exception if e.statusCode == 412 || e.statusCode == 409 =>
            settle(ref, hash, e.statusCode)
      }
    yield out

  /** After a refused conditional write: read the object that is there and compare. */
  private def settle(
      ref: ObjectRef,
      attempted: String,
      status: Int
  ): Either[StorageError, PutOutcome] =
    headResolved(ref).flatMap {
      case Some(existing) if existing.contentHash == attempted =>
        Right(PutOutcome.Unchanged(existing))
      case Some(existing) =>
        Left(StorageError.ConflictingContent(ref.uri, existing.contentHash, attempted))
      case None =>
        // refused as existing (412) or in flight (409), yet not visible: a concurrent writer or a
        // removal by someone else; the caller's retry will see the settled state
        Left(
          StorageError.Transient(
            s"s3 PutObject on ${ObjectStoreRules.show(ref.bucket)} was refused (status $status) " +
              "and the object is not visible yet"
          )
        )
    }

  def head(ref: ObjectRef): Either[StorageError, Option[ObjectHead]] =
    for
      _ <- ObjectStoreRules.checkRef(ref, limits)
      out <- onWire("HeadObject", ref.bucket)(headResolved(ref))
    yield out

  /** HEAD, with the hash settled: recorded (metadata or checksum), else read from the bytes of an
    * object written by another tool (bounded by `limits.maxObjectBytes`). May throw SDK exceptions.
    */
  private def headResolved(ref: ObjectRef): Either[StorageError, Option[ObjectHead]] =
    try
      val r = wire.headObject(S3Translation.headRequest(ref, owner))
      S3Translation.factsOf(r).flatMap { f =>
        f.recordedHash match
          case Some(h) =>
            Right(Some(ObjectHead(ref, f.size, h, f.contentType, f.userMetadata)))
          case None =>
            readAll(ref, limits.maxObjectBytes).map(_.map(_.head))
      }
    catch case e: S3Exception if e.statusCode == 404 && code(e) != "NoSuchBucket" => Right(None)

  def get(ref: ObjectRef, maxBytes: Long): Either[StorageError, Option[StoredObject]] =
    for
      _ <- ObjectStoreRules.checkRef(ref, limits)
      _ <- Either.cond(
        maxBytes >= 0,
        (),
        StorageError.InvalidArgument(s"maxBytes $maxBytes is negative")
      )
      out <-
        onWire("GetObject", ref.bucket)(readAll(ref, math.min(maxBytes, limits.maxObjectBytes)))
    yield out

  /** GET of at most `bound` bytes. May throw SDK exceptions (a 404 on the key is `None`). */
  private def readAll(ref: ObjectRef, bound: Long): Either[StorageError, Option[StoredObject]] =
    try
      val body = wire.getObject(S3Translation.getRequest(ref, owner), bound)
      if body.overflow then
        val size = Option(body.response.contentLength()).map(_.longValue).filter(_ > bound)
        Left(StorageError.TooLarge(s"object ${ref.uri}", size.getOrElse(bound + 1), bound))
      else
        S3Translation.factsOf(body.response).flatMap { f =>
          val computed = ObjectHash.of(body.bytes)
          if f.recordedHash.exists(_ != computed) then
            Left(
              StorageError.IntegrityFailure("an object does not match its recorded content hash")
            )
          else
            Right(
              Some(
                StoredObject(
                  ObjectHead(
                    ref,
                    body.bytes.length.toLong,
                    computed,
                    f.contentType,
                    f.userMetadata
                  ),
                  body.bytes
                )
              )
            )
        }
    catch case e: S3Exception if e.statusCode == 404 && code(e) != "NoSuchBucket" => Right(None)

  def list(
      bucket: String,
      prefix: String,
      continuation: Option[String],
      pageSize: Int
  ): Either[StorageError, ListPage] =
    for
      _ <- ObjectStoreRules.checkBucket(bucket)
      _ <- ObjectStoreRules.checkPrefix(prefix, limits)
      _ <- ObjectStoreRules.checkPageSize(pageSize, limits)
      _ <- Either.cond(
        continuation.forall(t => t.nonEmpty && t.length <= 2048),
        (),
        StorageError.InvalidArgument("the continuation token is malformed")
      )
      out <- onWire("ListObjectsV2", bucket) {
        val r = wire.listObjectsV2(
          S3Translation.listRequest(bucket, prefix, continuation, pageSize, owner)
        )
        val entries = r.contents().asScala.toVector.map(o =>
          ObjectListing(ObjectRef(bucket, o.key()), Option(o.size()).fold(0L)(_.longValue))
        )
        val next =
          if Option(r.isTruncated).exists(_.booleanValue) then Option(r.nextContinuationToken())
          else None
        Right(ListPage(entries, next))
      }
    yield out

  private val S3Codes: Set[String] = Set(
    "SlowDown",
    "InternalError",
    "ServiceUnavailable",
    "RequestTimeout",
    "OperationAborted"
  )

/** Bounded retry of `StorageError.Transient` results and nothing else (law 7). The only retry layer
  * above [[SdkObjectStore]], which makes one wire attempt per call. Counters record retries and
  * exhausted calls. A put that is retried after a lost acknowledgement finds its own object on the
  * retry and is `Unchanged`, so retrying is safe.
  */
final class RetryingObjectStore(inner: ObjectStore, policy: RetryPolicy) extends ObjectStore:
  private val lock = new Object
  private var retried = 0
  private var exhausted = 0

  def limits: ObjectStoreLimits = inner.limits

  def retries: Int = lock.synchronized(retried)
  def exhaustedCalls: Int = lock.synchronized(exhausted)

  private def run[A](call: => Either[StorageError, A]): Either[StorageError, A] =
    @scala.annotation.tailrec
    def loop(attempt: Int): Either[StorageError, A] =
      call match
        case Left(e) if e.transient && attempt < policy.maxAttempts =>
          lock.synchronized { retried += 1 }
          policy.sleep(policy.delayBefore(attempt))
          loop(attempt + 1)
        case Left(e) if e.transient =>
          lock.synchronized { exhausted += 1 }
          Left(e)
        case other => other
    loop(1)

  def putIfAbsent(
      ref: ObjectRef,
      bytes: Array[Byte],
      contentType: String,
      userMetadata: Map[String, String]
  ): Either[StorageError, PutOutcome] =
    run(inner.putIfAbsent(ref, bytes, contentType, userMetadata))

  def head(ref: ObjectRef): Either[StorageError, Option[ObjectHead]] = run(inner.head(ref))

  def get(ref: ObjectRef, maxBytes: Long): Either[StorageError, Option[StoredObject]] =
    run(inner.get(ref, maxBytes))

  def list(
      bucket: String,
      prefix: String,
      continuation: Option[String],
      pageSize: Int
  ): Either[StorageError, ListPage] = run(inner.list(bucket, prefix, continuation, pageSize))

/** Builds the real S3 object store from configuration. Nothing here reads a secret or makes a call:
  * the SDK resolves credentials lazily through its default provider chain (ECS task role,
  * environment, profile). Region from `aws.region`; the buckets come with each [[ObjectRef]] (from
  * `storage.*_bucket` through [[KeyLayout]]), never from here; the account ID, when configured,
  * becomes the expected bucket owner of every call.
  */
object S3Adapters:
  def check(aws: AwsSettings, callTimeoutMs: Int): Vector[String] =
    AwsClientOptions.check(aws, callTimeoutMs)

  def fromConfig(
      aws: AwsSettings,
      callTimeoutMs: Int,
      limits: ObjectStoreLimits = ObjectStoreLimits.Default
  ): Either[Vector[String], SdkObjectStore] =
    val problems = check(aws, callTimeoutMs)
    if problems.nonEmpty then Left(problems)
    else
      val client = S3Client
        .builder()
        .region(Region.of(aws.region))
        .overrideConfiguration(AwsClientOptions.clientOverride(callTimeoutMs))
        .build()
      val owner = Option(aws.accountId).filter(_.nonEmpty)
      Right(new SdkObjectStore(new SdkS3Wire(client), limits, owner, () => client.close()))

  def retrying(store: ObjectStore, policy: RetryPolicy = RetryPolicy.Default): RetryingObjectStore =
    new RetryingObjectStore(store, policy)
