package scholarchain.storage.aws

import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.awscore.exception.{AwsErrorDetails, AwsServiceException}
import software.amazon.awssdk.services.s3vectors.model.{
  AccessDeniedException,
  GetIndexRequest,
  GetIndexResponse,
  GetOutputVector,
  GetVectorsRequest,
  GetVectorsResponse,
  Index,
  InternalServerException,
  ListOutputVector,
  ListTagsForResourceRequest,
  ListTagsForResourceResponse,
  ListVectorsRequest,
  ListVectorsResponse,
  MetadataConfiguration,
  NotFoundException,
  PutVectorsRequest,
  PutVectorsResponse,
  QueryOutputVector,
  QueryVectorsRequest,
  QueryVectorsResponse,
  TooManyRequestsException,
  ValidationException,
  VectorData
}

import scholarchain.storage.StorageError
import scholarchain.storage.vectors.*

/** Exceptions as the S3 Vectors service raises them. The message is a marker (`SECRET-DETAIL`) that
  * the adapter must never echo.
  */
object VectorErrors:
  private def details(code: String) =
    AwsErrorDetails.builder().errorCode(code).errorMessage("SECRET-DETAIL").serviceName(
      "s3vectors"
    ).build()

  def notFound: AwsServiceException =
    NotFoundException.builder().statusCode(404).message("SECRET-DETAIL").awsErrorDetails(
      details("NotFoundException")
    ).build()

  def validation: AwsServiceException =
    ValidationException.builder().statusCode(400).message("SECRET-DETAIL").awsErrorDetails(
      details("ValidationException")
    ).build()

  def throttled: AwsServiceException =
    TooManyRequestsException.builder().statusCode(429).message("SECRET-DETAIL").awsErrorDetails(
      details("TooManyRequestsException")
    ).build()

  def internal: AwsServiceException =
    InternalServerException.builder().statusCode(500).message("SECRET-DETAIL").awsErrorDetails(
      details("InternalServerException")
    ).build()

  def denied: AwsServiceException =
    AccessDeniedException.builder().statusCode(403).message("SECRET-DETAIL").awsErrorDetails(
      details("AccessDeniedException")
    ).build()

/** A model of the S3 Vectors service behind the [[S3VectorsWire]] seam, so the contract suites run
  * against the REAL adapter code with no network. The storage of vectors, the validation rules and
  * the search semantics are the in-memory store's and executor's (the documented behaviour the
  * fakes already model); this class only converts between the SDK types and theirs. It proves the
  * translation, not the service: the live specs do that.
  *
  * `indexes` are the indexes `GetIndex` describes (with their tags), standing in for Terraform.
  */
final class FakeS3VectorsWire(
    val store: InMemoryVectorStore,
    val executor: InMemoryVectorQueryExecutor,
    indexes: Map[VectorIndexRef, VectorIndexInfo] = Map.empty
) extends S3VectorsWire:
  private val lock = new Object
  private var faults = 0
  val queries = ArrayBuffer.empty[QueryVectorsRequest]
  val puts = ArrayBuffer.empty[PutVectorsRequest]
  val lists = ArrayBuffer.empty[ListVectorsRequest]
  val gets = ArrayBuffer.empty[GetVectorsRequest]
  val indexCalls = ArrayBuffer.empty[GetIndexRequest]
  val tagCalls = ArrayBuffer.empty[ListTagsForResourceRequest]

  def injectFaults(n: Int): Unit = lock.synchronized { faults = n }
  def queryCalls: Int = lock.synchronized(queries.size)

  private def fault(): Unit = lock.synchronized {
    if faults > 0 then
      faults -= 1
      throw VectorErrors.throttled
  }

  private def ref(bucket: String, name: String) = VectorIndexRef(bucket, name)

  private def raise(e: StorageError): Nothing = e match
    case _: StorageError.NotFound => throw VectorErrors.notFound
    case e if e.transient => throw VectorErrors.throttled
    case _ => throw VectorErrors.validation

  private def floatsOf(d: VectorData): Vector[Float] =
    d.float32().asScala.toVector.map(_.floatValue)

  private def dataOf(v: Vector[Float]): VectorData =
    VectorData.fromFloat32(v.map(f => java.lang.Float.valueOf(f)).asJava)

  def putVectors(request: PutVectorsRequest): PutVectorsResponse =
    lock.synchronized { puts += request }
    fault()
    val batch = request.vectors().asScala.toVector.map { v =>
      val json = S3VectorsTranslation.fromDocument(v.metadata())
      val meta = json match
        case o: ujson.Obj =>
          VectorMetadata.fromJson(o).fold(_ => throw VectorErrors.validation, identity)
        case _ => throw VectorErrors.validation
      VectorToPut(v.key(), floatsOf(v.data()), meta)
    }
    store.put(ref(request.vectorBucketName(), request.indexName()), batch).fold(raise, _ => ())
    PutVectorsResponse.builder().build()

  def getVectors(request: GetVectorsRequest): GetVectorsResponse =
    lock.synchronized { gets += request }
    fault()
    assert(request.returnData() == true && request.returnMetadata() == true)
    val rows = store
      .get(ref(request.vectorBucketName(), request.indexName()), request.keys().asScala.toVector)
      .fold(raise, identity)
    GetVectorsResponse
      .builder()
      .vectors(
        rows.map(r =>
          GetOutputVector
            .builder()
            .key(r.key)
            .data(dataOf(r.embedding.get))
            .metadata(S3VectorsTranslation.toDocument(r.metadata))
            .build()
        ).asJava
      )
      .build()

  def listVectors(request: ListVectorsRequest): ListVectorsResponse =
    lock.synchronized { lists += request }
    fault()
    assert(request.returnData() == false && request.returnMetadata() == true)
    val page = store
      .list(
        ref(request.vectorBucketName(), request.indexName()),
        Option(request.nextToken()),
        request.maxResults()
      )
      .fold(raise, identity)
    val b = ListVectorsResponse
      .builder()
      .vectors(
        page.vectors.map(r =>
          ListOutputVector
            .builder()
            .key(r.key)
            .metadata(S3VectorsTranslation.toDocument(r.metadata))
            .build()
        ).asJava
      )
    page.next.foreach(b.nextToken)
    b.build()

  def queryVectors(request: QueryVectorsRequest): QueryVectorsResponse =
    lock.synchronized { queries += request }
    fault()
    assert(request.returnMetadata() == true && request.returnDistance() == true)
    val rendered = RenderedVectorQuery(
      ref(request.vectorBucketName(), request.indexName()),
      floatsOf(request.queryVector()),
      request.topK(),
      S3VectorsTranslation.fromDocument(request.filter()),
      constraints = 0
    )
    val hits = executor.query(rendered).fold(raise, identity)
    QueryVectorsResponse
      .builder()
      .vectors(
        hits.map(h =>
          QueryOutputVector
            .builder()
            .key(h.key)
            .distance(java.lang.Float.valueOf(h.distance.toFloat))
            .metadata(S3VectorsTranslation.toDocument(h.metadata))
            .build()
        ).asJava
      )
      .build()

  def getIndex(request: GetIndexRequest): GetIndexResponse =
    lock.synchronized { indexCalls += request }
    fault()
    indexes.get(ref(request.vectorBucketName(), request.indexName())) match
      case None => throw VectorErrors.notFound
      case Some(i) =>
        GetIndexResponse
          .builder()
          .index(
            Index
              .builder()
              .vectorBucketName(i.ref.bucket)
              .indexName(i.ref.name)
              .indexArn(FakeS3VectorsWire.arnOf(i.ref))
              .dataType("float32")
              .dimension(i.dimension)
              .distanceMetric(i.metric.wire)
              .metadataConfiguration(
                MetadataConfiguration.builder().nonFilterableMetadataKeys(
                  i.nonFilterableKeys.asJava
                ).build()
              )
              .build()
          )
          .build()

  def listTagsForResource(request: ListTagsForResourceRequest): ListTagsForResourceResponse =
    lock.synchronized { tagCalls += request }
    fault()
    indexes.values.find(i => FakeS3VectorsWire.arnOf(i.ref) == request.resourceArn()) match
      case None => throw VectorErrors.notFound
      case Some(i) => ListTagsForResourceResponse.builder().tags(i.tags.asJava).build()

object FakeS3VectorsWire:
  def arnOf(r: VectorIndexRef): String =
    s"arn:aws:s3vectors:us-east-1:123456789012:bucket/${r.bucket}/index/${r.name}"
