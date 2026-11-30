package scholarchain.storage.aws

import java.nio.charset.StandardCharsets.UTF_8

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3vectors.S3VectorsClient
import software.amazon.awssdk.services.s3vectors.model.{
  ListTagsForResourceRequest,
  NotFoundException
}

import scholarchain.core.config.AwsSettings
import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectStoreRules
import scholarchain.storage.vectors.*

/** Error mapping and the call guard of the S3 Vectors adapters.
  *
  * Classes: throttling, 5xx, 429, a request timeout and a call that got no response are transient
  * (the only retryable class); a missing index is `NotFound`; validation, access denied, KMS and
  * quota errors, and anything not recognised are permanent. Messages carry the operation, the index
  * name (configuration), the exception class, the status and the error code only (D-C4): never a
  * key, a metadata value or a vector.
  */
private[storage] object S3VectorsCalls:
  private val Transient: Set[String] = Set(
    "TooManyRequestsException",
    "ServiceUnavailableException",
    "InternalServerException",
    "RequestTimeoutException",
    "ThrottlingException"
  )

  def failure(op: String, index: VectorIndexRef, e: Throwable): StorageError =
    val f = AwsFailures.describe(e, Transient)
    AwsFailures.error(
      f,
      AwsFailures.text(
        "s3vectors " + op,
        index.show,
        f,
        display = Some(s"<vector-bucket>/${index.name}"),
        hide = Seq(index.bucket)
      )
    )

  /** Runs one wire step: a missing index is `NotFound`, any other exception a typed error. */
  def run[A](op: String, index: VectorIndexRef)(
      body: => Either[StorageError, A]
  ): Either[StorageError, A] =
    try body
    catch
      case _: NotFoundException => Left(StorageError.NotFound(s"vector index ${index.show}"))
      case NonFatal(e) => Left(failure(op, index, e))

  def checkIndex(index: VectorIndexRef): Either[StorageError, Unit] =
    if index == null then Left(StorageError.InvalidArgument("a vector index is required"))
    else
      for
        _ <- VectorNaming.checkBucket(index.bucket)
        _ <- VectorNaming.checkIndex(index.name)
      yield ()

/** The real [[VectorWritePort]]: PutVectors, ListVectors and GetVectors of S3 Vectors through the
  * AWS SDK for Java v2. It holds a [[WriterVectorConnection]] ([[CredentialedVectorWritePort]]):
  * only code inside `scholarchain.storage` can make one.
  *
  *   - `put` is one PutVectors call of 1 to `maxPutBatch` vectors (500). The request is checked
  *     before it is sent, with the same rules as the fake: distinct keys of at most 1,024
  *     characters, finite embeddings, metadata that passes the strict reader (and so the 2 KB / 40
  *     KB / 50-key limits), at most `maxRequestPayloadBytes`. The dimension is checked by the
  *     service (a mismatch is a ValidationException, `InvalidArgument`). A key that exists is
  *     replaced completely; the call is atomic.
  *   - `list` asks for keys and metadata, not data, 1 to 1,000 per page; `get` asks for data and
  *     metadata of 1 to `maxGetBatch` (100) keys, and a missing key is absent from the answer.
  *   - There is no delete, remove, clear, truncate or purge: the [[S3VectorsWire]] has none, and
  *     indexes are never created here.
  *
  * One wire attempt per call; the loader's bounded policy is the only retry layer.
  */
final class SdkVectorWritePort(
    wire: S3VectorsWire,
    val connection: WriterVectorConnection,
    final val limits: VectorLimits = VectorLimits.Default
) extends CredentialedVectorWritePort:

  private def show(s: String) = ObjectStoreRules.show(s)

  private def checkPut(batch: Vector[VectorToPut]): Either[StorageError, Unit] =
    if batch == null || batch.isEmpty || batch.size > limits.maxPutBatch then
      Left(StorageError.InvalidArgument(s"a put holds 1 to ${limits.maxPutBatch} vectors"))
    else if batch.map(_.key).distinct.size != batch.size then
      Left(StorageError.InvalidArgument("a put may not repeat a key"))
    else
      val bad = batch.collectFirst {
        case v if v.key == null || v.key.isEmpty || v.key.length > limits.maxVectorKeyChars =>
          s"key ${show(String.valueOf(v.key).take(40))}"
        case v
            if v.embedding == null || v.embedding.isEmpty ||
              v.embedding.size > limits.maxDimension =>
          s"embedding of ${show(v.key)} has an unusable size"
        case v if v.embedding.exists(f => f.isNaN || f.isInfinite) =>
          s"embedding of ${show(v.key)} holds a value that is not finite"
        case v if v.metadata == null || VectorMetadata.fromJson(v.metadata.toJson, limits).isLeft =>
          s"metadata of ${show(v.key)}"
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
    for
      _ <- S3VectorsCalls.checkIndex(index)
      _ <- checkPut(batch)
      out <- S3VectorsCalls.run("PutVectors", index) {
        wire.putVectors(S3VectorsTranslation.putRequest(index, batch))
        Right(())
      }
    yield out

  def list(
      index: VectorIndexRef,
      pageToken: Option[String],
      maxResults: Int
  ): Either[StorageError, VectorPage] =
    for
      _ <- S3VectorsCalls.checkIndex(index)
      _ <- Either.cond(
        maxResults >= 1 && maxResults <= 1000,
        (),
        StorageError.InvalidArgument("a listing page holds 1 to 1000 vectors")
      )
      _ <- Either.cond(
        pageToken.forall(t => t.nonEmpty && t.length <= 2048),
        (),
        StorageError.InvalidArgument("the page token is malformed")
      )
      out <- S3VectorsCalls.run("ListVectors", index) {
        val r = wire.listVectors(S3VectorsTranslation.listRequest(index, pageToken, maxResults))
        Right(
          VectorPage(
            r.vectors().asScala.toVector.map(S3VectorsTranslation.storedFromList),
            Option(r.nextToken()).filter(_.nonEmpty)
          )
        )
      }
    yield out

  def get(index: VectorIndexRef, keys: Vector[String]): Either[StorageError, Vector[StoredVector]] =
    for
      _ <- S3VectorsCalls.checkIndex(index)
      _ <- Either.cond(
        keys != null && keys.nonEmpty && keys.size <= limits.maxGetBatch,
        (),
        StorageError.InvalidArgument(s"a get holds 1 to ${limits.maxGetBatch} keys")
      )
      _ <- Either.cond(
        keys.forall(k => k != null && k.nonEmpty && k.length <= limits.maxVectorKeyChars),
        (),
        StorageError.InvalidArgument("a get key is empty or too long")
      )
      out <- S3VectorsCalls.run("GetVectors", index) {
        val r = wire.getVectors(S3VectorsTranslation.getRequest(index, keys))
        Right(r.vectors().asScala.toVector.map(S3VectorsTranslation.storedFromGet))
      }
    yield out

/** The real [[VectorQueryExecutor]]: QueryVectors with the rendered, typed filter, asking for the
  * metadata and the distance of every hit. It is bound to a [[ReadOnlyVectorConnection]] and its
  * wire has no write call. It pages through the response (`nextToken`) until `topK` hits are
  * collected, bounded to `ceil(topK / maxQueryPage) + 2` requests, and returns at most `topK`. The
  * distance is returned exactly as the service sent it (a float widened to a double): the port, not
  * this class, normalizes float noise ([[VectorDistance]]).
  *
  * The caller (the query port) retries transient errors; this class makes one wire attempt per
  * request.
  */
final class SdkVectorQueryExecutor(
    wire: S3VectorsWire,
    val connection: ReadOnlyVectorConnection,
    final val limits: VectorLimits = VectorLimits.Default
) extends VectorQueryExecutor:

  def query(request: RenderedVectorQuery): Either[StorageError, Vector[RawVectorHit]] =
    for
      _ <- S3VectorsCalls.checkIndex(request.index)
      _ <- Either.cond(
        request.topK >= 1 && request.topK <= limits.maxTopK,
        (),
        StorageError.InvalidArgument(s"topK is outside 1..${limits.maxTopK}")
      )
      _ <- Either.cond(
        request.constraints <= limits.maxFilterConstraints,
        (),
        StorageError.InvalidArgument("too many filter constraints")
      )
      _ <- Either.cond(
        request.queryVector.nonEmpty && request.queryVector.size <= limits.maxDimension,
        (),
        StorageError.InvalidArgument("the query vector has an unusable size")
      )
      out <- S3VectorsCalls.run("QueryVectors", request.index)(collect(request))
    yield out

  private def collect(request: RenderedVectorQuery): Either[StorageError, Vector[RawVectorHit]] =
    val maxRequests = (request.topK + limits.maxQueryPage - 1) / limits.maxQueryPage + 2
    @scala.annotation.tailrec
    def loop(
        token: Option[String],
        acc: Vector[RawVectorHit],
        n: Int
    ): Either[StorageError, Vector[RawVectorHit]] =
      val r = wire.queryVectors(S3VectorsTranslation.queryRequest(request, token))
      val all = acc ++ r.vectors().asScala.toVector.map(S3VectorsTranslation.hitFrom)
      val next = Option(r.nextToken()).filter(_.nonEmpty)
      if all.size >= request.topK || next.isEmpty then Right(all.take(request.topK))
      else if n >= maxRequests then
        Left(
          StorageError.IntegrityFailure(
            s"the query of ${request.index.show} did not end within $maxRequests requests"
          )
        )
      else loop(next, all, n + 1)
    loop(None, Vector.empty, 1)

/** The real [[VectorIndexAdmin]]: it describes an index (GetIndex, then ListTagsForResource for the
  * claim tags) and does nothing else; nothing here can create, tag, change or remove an index.
  *
  * A missing index is `None`. The service's NotFound does not say whether the index or its bucket
  * is missing, and asking would need a bucket permission the reader lacks, so a missing bucket also
  * reads as `None` (the guard then reports `IndexMissing`, naming the expected index). Needs
  * `s3vectors:GetIndex` and `s3vectors:ListTagsForResource` on the index.
  */
final class SdkVectorIndexAdmin(wire: S3VectorsWire) extends VectorIndexAdmin:
  def describe(ref: VectorIndexRef): Either[StorageError, Option[VectorIndexInfo]] =
    for
      _ <- S3VectorsCalls.checkIndex(ref)
      described <-
        try Right(Some(wire.getIndex(S3VectorsTranslation.indexRequest(ref))))
        catch
          case _: NotFoundException => Right(None)
          case NonFatal(e) => Left(S3VectorsCalls.failure("GetIndex", ref, e))
      out <- described match
        case None => Right(None)
        case Some(r) =>
          val arn = Option(r.index()).flatMap(i => Option(i.indexArn()))
          // A failure of the tag read is labelled as such (review 1, finding 4). The index was
          // just described, so a NotFound here is a failure of the read, not a missing index.
          val tags: Either[StorageError, Map[String, String]] = arn match
            case None => Right(Map.empty)
            case Some(a) =>
              try
                Right(
                  wire
                    .listTagsForResource(
                      ListTagsForResourceRequest.builder().resourceArn(a).build()
                    )
                    .tags()
                    .asScala
                    .toMap
                )
              catch case NonFatal(e) => Left(S3VectorsCalls.failure("ListTagsForResource", ref, e))
          tags.flatMap(t => S3VectorsTranslation.indexInfo(ref, r, t).map(Some(_)))
    yield out

/** The loader side of a deployment: the write port and the describe-only admin over one client. */
final class SdkVectorWriteSide(
    val port: SdkVectorWritePort,
    val admin: VectorIndexAdmin,
    onClose: () => Unit
):
  def close(): Unit = onClose()

/** The runtime side: the query executor and the describe-only admin over one client. */
final class SdkVectorReadSide(
    val executor: SdkVectorQueryExecutor,
    val admin: VectorIndexAdmin,
    onClose: () => Unit
):
  def close(): Unit = onClose()

/** Builds the real S3 Vectors adapters from configuration. Nothing here reads a secret or makes a
  * call: the SDK resolves credentials lazily through its default provider chain. Region from
  * `aws.region`; the vector bucket and the index names come from [[VectorLayout]]
  * (`stores.vector_bucket`, environment, run scope), not from here.
  *
  * The [[WriterVectorConnection]] / [[ReadOnlyVectorConnection]] records the role the process is
  * meant to run as (a role ARN reference). The adapter does not assume it: it uses the process's
  * own credentials (the ECS task role), so Terraform's role split (reader vs loader) is what
  * enforces read-only access, and the types keep the code paths apart.
  */
object VectorAdapters:
  def check(aws: AwsSettings, callTimeoutMs: Int): Vector[String] =
    AwsClientOptions.check(aws, callTimeoutMs)

  private def client(aws: AwsSettings, callTimeoutMs: Int): S3VectorsClient =
    S3VectorsClient
      .builder()
      .region(Region.of(aws.region))
      .overrideConfiguration(AwsClientOptions.clientOverride(callTimeoutMs))
      .build()

  def writeSide(
      aws: AwsSettings,
      connection: WriterVectorConnection,
      callTimeoutMs: Int,
      limits: VectorLimits = VectorLimits.Default
  ): Either[Vector[String], SdkVectorWriteSide] =
    val problems = check(aws, callTimeoutMs) ++
      Option.when(connection == null)("the writer connection is missing")
    if problems.nonEmpty then Left(problems)
    else
      val c = client(aws, callTimeoutMs)
      val w = new SdkS3VectorsWire(c)
      Right(
        new SdkVectorWriteSide(
          new SdkVectorWritePort(w, connection, limits),
          new SdkVectorIndexAdmin(w),
          () => c.close()
        )
      )

  def readSide(
      aws: AwsSettings,
      connection: ReadOnlyVectorConnection,
      callTimeoutMs: Int,
      limits: VectorLimits = VectorLimits.Default
  ): Either[Vector[String], SdkVectorReadSide] =
    val problems = check(aws, callTimeoutMs) ++
      Option.when(connection == null)("the reader connection is missing")
    if problems.nonEmpty then Left(problems)
    else
      val c = client(aws, callTimeoutMs)
      val w = new SdkS3VectorsWire(c)
      Right(
        new SdkVectorReadSide(
          new SdkVectorQueryExecutor(w, connection, limits),
          new SdkVectorIndexAdmin(w),
          () => c.close()
        )
      )
