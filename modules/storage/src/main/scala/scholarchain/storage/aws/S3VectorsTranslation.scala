package scholarchain.storage.aws

import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.services.s3vectors.model.{
  GetIndexRequest,
  GetIndexResponse,
  GetOutputVector,
  GetVectorsRequest,
  ListOutputVector,
  ListVectorsRequest,
  PutInputVector,
  PutVectorsRequest,
  QueryOutputVector,
  QueryVectorsRequest,
  VectorData
}

import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectStoreRules
import scholarchain.storage.vectors.*

/** Pure request builders and response readers of the S3 Vectors adapters. Nothing here calls the
  * network. The query filter is never built here: it arrives as the JSON of a
  * [[RenderedVectorQuery]] (built from typed fields only by `VectorQueries.render`) and is only
  * converted to the SDK's document type.
  */
private[storage] object S3VectorsTranslation:

  private val MaxDocumentDepth = 8

  // ------------------------------------------------------------ JSON <-> SDK document

  def toDocument(v: ujson.Value): Document = v match
    case ujson.Str(s) => Document.fromString(s)
    case ujson.True => Document.fromBoolean(true)
    case ujson.False => Document.fromBoolean(false)
    case ujson.Num(d) => Document.fromNumber(d)
    case ujson.Null => Document.fromNull()
    case ujson.Arr(xs) => Document.fromList(xs.toList.map(toDocument).asJava)
    case o: ujson.Obj =>
      val m = new java.util.LinkedHashMap[String, Document]()
      o.value.foreach((k, x) => m.put(k, toDocument(x)))
      Document.fromMap(m)

  /** The JSON of a stored document. Nesting deeper than 8 levels reads as null (the strict metadata
    * reader then refuses the vector); a missing document is null.
    */
  def fromDocument(d: Document, depth: Int = 0): ujson.Value =
    if d == null || d.isNull || depth > MaxDocumentDepth then ujson.Null
    else if d.isString then ujson.Str(d.asString())
    else if d.isBoolean then (if d.asBoolean() then ujson.True else ujson.False)
    else if d.isNumber then ujson.Num(d.asNumber().doubleValue())
    else if d.isList then ujson.Arr.from(d.asList().asScala.map(fromDocument(_, depth + 1)))
    else if d.isMap then
      ujson.Obj.from(d.asMap().asScala.map((k, x) => k -> fromDocument(x, depth + 1)))
    else ujson.Null

  // ------------------------------------------------------------ vectors

  private def data(v: Vector[Float]): VectorData =
    VectorData.fromFloat32(v.map(f => java.lang.Float.valueOf(f)).asJava)

  private def floats(d: VectorData): Option[Vector[Float]] =
    if d == null || !d.hasFloat32 then None
    else Some(d.float32().asScala.toVector.map(_.floatValue))

  def putRequest(index: VectorIndexRef, batch: Vector[VectorToPut]): PutVectorsRequest =
    PutVectorsRequest
      .builder()
      .vectorBucketName(index.bucket)
      .indexName(index.name)
      .vectors(
        batch.map(v =>
          PutInputVector
            .builder()
            .key(v.key)
            .data(data(v.embedding))
            .metadata(toDocument(v.metadata.toJson))
            .build()
        ).asJava
      )
      .build()

  def getRequest(index: VectorIndexRef, keys: Vector[String]): GetVectorsRequest =
    GetVectorsRequest
      .builder()
      .vectorBucketName(index.bucket)
      .indexName(index.name)
      .keys(keys.asJava)
      .returnData(true)
      .returnMetadata(true)
      .build()

  def listRequest(
      index: VectorIndexRef,
      pageToken: Option[String],
      maxResults: Int
  ): ListVectorsRequest =
    val b = ListVectorsRequest
      .builder()
      .vectorBucketName(index.bucket)
      .indexName(index.name)
      .maxResults(maxResults)
      .returnData(false)
      .returnMetadata(true)
    pageToken.foreach(b.nextToken)
    b.build()

  def queryRequest(r: RenderedVectorQuery, nextToken: Option[String]): QueryVectorsRequest =
    val b = QueryVectorsRequest
      .builder()
      .vectorBucketName(r.index.bucket)
      .indexName(r.index.name)
      .topK(r.topK)
      .queryVector(data(r.queryVector))
      .filter(toDocument(r.filter))
      .returnMetadata(true)
      .returnDistance(true)
    nextToken.foreach(b.nextToken)
    b.build()

  def storedFromGet(v: GetOutputVector): StoredVector =
    StoredVector(v.key(), floats(v.data()), fromDocument(v.metadata()))

  def storedFromList(v: ListOutputVector): StoredVector =
    StoredVector(v.key(), None, fromDocument(v.metadata()))

  /** A hit. A missing distance is NaN, which the port drops as malformed instead of serving. */
  def hitFrom(v: QueryOutputVector): RawVectorHit =
    RawVectorHit(
      v.key(),
      Option(v.distance()).fold(Double.NaN)(_.floatValue.toDouble),
      fromDocument(v.metadata())
    )

  def indexRequest(ref: VectorIndexRef): GetIndexRequest =
    GetIndexRequest.builder().vectorBucketName(ref.bucket).indexName(ref.name).build()

  /** The index as the service describes it. An index that is not float32, or whose metric is not
    * cosine or euclidean, is not one this module can use: `Invalid`, so the guard refuses it.
    */
  def indexInfo(
      ref: VectorIndexRef,
      r: GetIndexResponse,
      tags: Map[String, String]
  ): Either[StorageError, VectorIndexInfo] =
    val i = r.index()
    val problems = Vector(
      Option.when(i == null)("the service returned no index"),
      Option.when(i != null && i.dataTypeAsString() != "float32")(
        s"data type ${ObjectStoreRules.show(i.dataTypeAsString())} is not float32"
      ),
      Option.when(i != null && i.dimension() == null)("the dimension is missing"),
      Option.when(i != null && metricOf(i.distanceMetricAsString()).isEmpty)(
        s"distance metric ${ObjectStoreRules.show(i.distanceMetricAsString())} is not cosine or euclidean"
      )
    ).flatten
    if problems.nonEmpty then
      Left(StorageError.Invalid(s"vector index ${ref.show}", problems))
    else
      val keys = Option(i.metadataConfiguration()).fold(Vector.empty[String])(
        _.nonFilterableMetadataKeys().asScala.toVector
      )
      Right(
        VectorIndexInfo(
          ref,
          i.dimension().intValue,
          metricOf(i.distanceMetricAsString()).get,
          keys,
          tags
        )
      )

  private def metricOf(wire: String): Option[DistanceMetric] =
    DistanceMetric.values.find(_.wire == wire)
