package scholarchain.storage.aws

import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64
import java.util.HexFormat

import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.services.s3.model.{
  ChecksumMode,
  GetObjectRequest,
  GetObjectResponse,
  HeadObjectRequest,
  HeadObjectResponse,
  ListObjectsV2Request,
  PutObjectRequest
}

import scholarchain.core.ids.ContentHash
import scholarchain.storage.StorageError
import scholarchain.storage.s3.{ObjectHash, ObjectRef, ObjectStore}

/** What a HEAD or GET says about an object, before the content hash is settled.
  *
  * @param recordedHash
  *   the hash the object carries: the `sc-content-hash` user metadata, else the service-held
  *   whole-object SHA-256 checksum; `None` for an object written by another tool
  */
private[storage] final case class ObjectFacts(
    size: Long,
    contentType: String,
    userMetadata: Map[String, String],
    recordedHash: Option[String]
)

/** Pure request builders and response readers of the S3 adapter. Nothing here calls the network.
  *
  * Content hash. The port's hash is `sha256:<hex>` of the body. The adapter sends it as the S3
  * `x-amz-checksum-sha256` (the service verifies the upload and keeps the value, at no cost in
  * metadata size) and, when the caller's own metadata leaves room in S3's 2 KB budget for user
  * metadata, also as the reserved user metadata entry `sc-content-hash`. A reader takes the
  * metadata entry, else the checksum, else (on a GET only) computes it from the bytes, because
  * objects written by Spark or Hadoop carry neither.
  *
  * Encryption. No `x-amz-server-side-encryption` header is sent: the bucket's default encryption
  * applies (the KMS key is the bucket's, set by Terraform). Nothing here names a key.
  */
private[storage] object S3Translation:
  /** S3 counts the UTF-8 bytes of every user-metadata key and value against 2 KB. */
  val UserMetadataBudget: Int = 2048

  private val HashEntryBytes: Int =
    ObjectStore.ContentHashKey.getBytes(UTF_8).length + ObjectHash.ofText("").getBytes(UTF_8).length

  /** Base64 of the raw SHA-256 digest, the form S3 takes and returns for `checksumSHA256`. */
  def checksumOf(hash: String): String =
    Base64.getEncoder.encodeToString(HexFormat.of().parseHex(hash.stripPrefix("sha256:")))

  /** The `sha256:<hex>` form of an S3 checksum value, or `None` for a value that is not a plain
    * SHA-256 (a composite multipart checksum ends in `-<parts>`).
    */
  def hashOfChecksum(checksum: String): Option[String] =
    if checksum == null || checksum.isEmpty || checksum.contains("-") then None
    else
      scala.util.Try(Base64.getDecoder.decode(checksum)).toOption
        .filter(_.length == 32)
        .map(b => "sha256:" + HexFormat.of().formatHex(b))

  def metadataToSend(userMetadata: Map[String, String], hash: String): Map[String, String] =
    val used =
      userMetadata.iterator.map((k, v) => k.getBytes(UTF_8).length + v.getBytes(UTF_8).length).sum
    if used + HashEntryBytes <= UserMetadataBudget then
      userMetadata + (ObjectStore.ContentHashKey -> hash)
    else userMetadata

  def putRequest(
      ref: ObjectRef,
      bytes: Array[Byte],
      contentType: String,
      userMetadata: Map[String, String],
      hash: String,
      owner: Option[String]
  ): PutObjectRequest =
    val b = PutObjectRequest
      .builder()
      .bucket(ref.bucket)
      .key(ref.key)
      .contentType(contentType)
      .contentLength(bytes.length.toLong)
      .metadata(metadataToSend(userMetadata, hash).asJava)
      .checksumSHA256(checksumOf(hash))
      .ifNoneMatch("*")
    owner.foreach(b.expectedBucketOwner)
    b.build()

  def headRequest(ref: ObjectRef, owner: Option[String]): HeadObjectRequest =
    val b = HeadObjectRequest
      .builder()
      .bucket(ref.bucket)
      .key(ref.key)
      .checksumMode(ChecksumMode.ENABLED)
    owner.foreach(b.expectedBucketOwner)
    b.build()

  def getRequest(ref: ObjectRef, owner: Option[String]): GetObjectRequest =
    val b = GetObjectRequest
      .builder()
      .bucket(ref.bucket)
      .key(ref.key)
      .checksumMode(ChecksumMode.ENABLED)
    owner.foreach(b.expectedBucketOwner)
    b.build()

  def listRequest(
      bucket: String,
      prefix: String,
      continuation: Option[String],
      pageSize: Int,
      owner: Option[String]
  ): ListObjectsV2Request =
    val b = ListObjectsV2Request.builder().bucket(bucket).prefix(prefix).maxKeys(pageSize)
    continuation.foreach(b.continuationToken)
    owner.foreach(b.expectedBucketOwner)
    b.build()

  private def facts(
      size: java.lang.Long,
      contentType: String,
      meta: java.util.Map[String, String],
      checksum: String
  ): Either[StorageError, ObjectFacts] =
    val all = Option(meta).fold(Map.empty[String, String])(_.asScala.toMap)
    val user = all - ObjectStore.ContentHashKey
    val fromMeta = all.get(ObjectStore.ContentHashKey)
    fromMeta match
      case Some(h) if !ContentHash.isValid(h) =>
        Left(StorageError.IntegrityFailure("the recorded content hash of an object is malformed"))
      case _ =>
        Right(
          ObjectFacts(
            Option(size).fold(0L)(_.longValue),
            contentType,
            user,
            fromMeta.orElse(hashOfChecksum(checksum))
          )
        )

  def factsOf(r: HeadObjectResponse): Either[StorageError, ObjectFacts] =
    facts(r.contentLength(), r.contentType(), r.metadata(), r.checksumSHA256())

  def factsOf(r: GetObjectResponse): Either[StorageError, ObjectFacts] =
    facts(r.contentLength(), r.contentType(), r.metadata(), r.checksumSHA256())
