package scholarchain.storage.aws

import java.util.Base64

import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.awscore.exception.{AwsErrorDetails, AwsServiceException}
import software.amazon.awssdk.services.s3.model.{
  GetObjectRequest,
  GetObjectResponse,
  HeadObjectRequest,
  HeadObjectResponse,
  ListObjectsV2Request,
  ListObjectsV2Response,
  PutObjectRequest,
  PutObjectResponse,
  S3Exception,
  S3Object
}

import scholarchain.core.ids.CanonicalOrder
import scholarchain.storage.s3.ObjectHash

/** An exception as the S3 service would raise it. The message is a marker (`SECRET-DETAIL`) that
  * the adapter must never echo.
  */
object S3Errors:
  def service(status: Int, code: String): AwsServiceException =
    S3Exception
      .builder()
      .statusCode(status)
      .message("SECRET-DETAIL")
      .awsErrorDetails(
        AwsErrorDetails.builder().errorCode(code).errorMessage("SECRET-DETAIL").serviceName(
          "S3"
        ).build()
      )
      .build()

/** A small in-memory S3 behind the [[S3Wire]] seam: conditional put (`If-None-Match: *` is a 412 on
  * an existing key), the SHA-256 checksum the service verifies, user metadata, ordered paged
  * listing. It lets the whole `ObjectStoreContract` run against the REAL adapter code
  * ([[SdkObjectStore]]) with no network. It is a model of the documented behaviour, not proof of
  * it: the live spec is.
  */
final class FakeS3Wire(buckets: Set[String]) extends S3Wire:
  private final case class Obj(
      bytes: Array[Byte],
      contentType: String,
      meta: Map[String, String],
      checksum: Option[String]
  )
  private val lock = new Object
  private val data = scala.collection.mutable.Map.empty[(String, String), Obj]
  private var faults = 0
  private var putCalls = 0
  private var otherCalls = 0

  /** Every request the adapter sent, in order, for assertions. */
  val puts = scala.collection.mutable.ArrayBuffer.empty[PutObjectRequest]
  val heads = scala.collection.mutable.ArrayBuffer.empty[HeadObjectRequest]
  val gets = scala.collection.mutable.ArrayBuffer.empty[(GetObjectRequest, Long)]
  val lists = scala.collection.mutable.ArrayBuffer.empty[ListObjectsV2Request]

  def injectFaults(n: Int): Unit = lock.synchronized { faults = n }
  def written: Int = lock.synchronized(data.size)
  def wireCalls: Int = lock.synchronized(putCalls + otherCalls)

  /** Stores an object as another tool would have written it (no ScholarChain metadata). */
  def seedForeign(bucket: String, key: String, bytes: Array[Byte], withChecksum: Boolean): Unit =
    lock.synchronized {
      val sum = Option.when(withChecksum)(
        Base64.getEncoder.encodeToString(
          java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        )
      )
      data((bucket, key)) = Obj(bytes, "application/octet-stream", Map.empty, sum)
    }

  private def fault(): Unit =
    if faults > 0 then
      faults -= 1
      throw S3Errors.service(503, "SlowDown")

  private def bucketOk(bucket: String): Unit =
    if !buckets.contains(bucket) then throw S3Errors.service(404, "NoSuchBucket")

  def putObject(request: PutObjectRequest, body: Array[Byte]): PutObjectResponse =
    lock.synchronized {
      putCalls += 1
      puts += request
      fault()
      bucketOk(request.bucket())
      val k = (request.bucket(), request.key())
      if request.ifNoneMatch() == "*" && data.contains(k) then
        throw S3Errors.service(412, "PreconditionFailed")
      val expected = Base64.getEncoder.encodeToString(
        java.security.MessageDigest.getInstance("SHA-256").digest(body)
      )
      if request.checksumSHA256() != null && request.checksumSHA256() != expected then
        throw S3Errors.service(400, "BadDigest")
      data(k) = Obj(
        body.clone(),
        request.contentType(),
        request.metadata().asScala.toMap,
        Option(request.checksumSHA256())
      )
      PutObjectResponse.builder().build()
    }

  def headObject(request: HeadObjectRequest): HeadObjectResponse =
    lock.synchronized {
      otherCalls += 1
      heads += request
      fault()
      bucketOk(request.bucket())
      data.get((request.bucket(), request.key())) match
        case None => throw S3Errors.service(404, "NoSuchKey")
        case Some(o) =>
          HeadObjectResponse
            .builder()
            .contentLength(o.bytes.length.toLong)
            .contentType(o.contentType)
            .metadata(o.meta.asJava)
            .checksumSHA256(o.checksum.orNull)
            .build()
    }

  def getObject(request: GetObjectRequest, readLimit: Long): S3Body =
    lock.synchronized {
      otherCalls += 1
      gets += ((request, readLimit))
      fault()
      bucketOk(request.bucket())
      data.get((request.bucket(), request.key())) match
        case None => throw S3Errors.service(404, "NoSuchKey")
        case Some(o) =>
          val resp = GetObjectResponse
            .builder()
            .contentLength(o.bytes.length.toLong)
            .contentType(o.contentType)
            .metadata(o.meta.asJava)
            .checksumSHA256(o.checksum.orNull)
            .build()
          if o.bytes.length > readLimit then S3Body(resp, Array.emptyByteArray, overflow = true)
          else S3Body(resp, o.bytes.clone(), overflow = false)
    }

  def listObjectsV2(request: ListObjectsV2Request): ListObjectsV2Response =
    lock.synchronized {
      otherCalls += 1
      lists += request
      fault()
      bucketOk(request.bucket())
      val all = data.iterator
        .collect {
          case ((b, k), o) if b == request.bucket() && k.startsWith(request.prefix()) =>
            k -> o
        }
        .toVector
        .sortWith((a, b) => CanonicalOrder.compare(a._1, b._1) < 0)
      val after = Option(request.continuationToken()).fold(all)(t =>
        all.dropWhile((k, _) => CanonicalOrder.compare(k, t) <= 0)
      )
      val page = after.take(request.maxKeys())
      val more = after.size > page.size
      val b = ListObjectsV2Response
        .builder()
        .contents(
          page.map((k, o) => S3Object.builder().key(k).size(o.bytes.length.toLong).build()).asJava
        )
        .isTruncated(more)
      if more then b.nextContinuationToken(page.last._1)
      b.build()
    }

  /** The hash a body gets under the port rules (for assertions). */
  def hashOf(bytes: Array[Byte]): String = ObjectHash.of(bytes)
