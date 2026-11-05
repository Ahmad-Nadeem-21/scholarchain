package scholarchain.storage.aws

import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.{
  GetObjectRequest,
  GetObjectResponse,
  HeadObjectRequest,
  HeadObjectResponse,
  ListObjectsV2Request,
  ListObjectsV2Response,
  PutObjectRequest,
  PutObjectResponse
}

/** A body read through [[S3Wire.getObject]]: at most `readLimit` bytes. `overflow` is true when the
  * object had more than that (the stream was aborted and `bytes` is empty).
  */
final case class S3Body(response: GetObjectResponse, bytes: Array[Byte], overflow: Boolean)

/** The four S3 wire calls the object store makes, and nothing else: no delete, copy, multipart or
  * bucket-management call exists here, so the adapter cannot make one. A unit test implements it
  * with a stub that records the requests. Every method makes exactly ONE wire attempt and throws
  * the SDK's exception on failure.
  */
trait S3Wire:
  def putObject(request: PutObjectRequest, body: Array[Byte]): PutObjectResponse
  def headObject(request: HeadObjectRequest): HeadObjectResponse

  /** Reads at most `readLimit` bytes; never more than `readLimit + 1` are pulled from the stream.
    */
  def getObject(request: GetObjectRequest, readLimit: Long): S3Body
  def listObjectsV2(request: ListObjectsV2Request): ListObjectsV2Response

/** [[S3Wire]] over an `S3Client`. Building it makes no call. */
final class SdkS3Wire(client: S3Client) extends S3Wire:
  def putObject(request: PutObjectRequest, body: Array[Byte]): PutObjectResponse =
    client.putObject(request, RequestBody.fromBytes(body))

  def headObject(request: HeadObjectRequest): HeadObjectResponse = client.headObject(request)

  def getObject(request: GetObjectRequest, readLimit: Long): S3Body =
    val in = client.getObject(request)
    try
      val cap = math.min(readLimit, (Int.MaxValue - 16).toLong).toInt
      val buf = in.readNBytes(cap + 1)
      if buf.length > cap then
        in.abort()
        S3Body(in.response(), Array.emptyByteArray, overflow = true)
      else S3Body(in.response(), buf, overflow = false)
    finally in.close()

  def listObjectsV2(request: ListObjectsV2Request): ListObjectsV2Response =
    client.listObjectsV2(request)

  /** Releases the HTTP resources. */
  def close(): Unit = client.close()
