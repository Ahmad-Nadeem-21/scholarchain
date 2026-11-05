package scholarchain.storage.aws

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.core.exception.{ApiCallTimeoutException, SdkClientException}
import software.amazon.awssdk.services.s3vectors.model.{
  GetIndexRequest,
  GetIndexResponse,
  GetVectorsRequest,
  GetVectorsResponse,
  Index,
  ListTagsForResourceRequest,
  ListTagsForResourceResponse,
  ListVectorsRequest,
  ListVectorsResponse,
  PutVectorsRequest,
  PutVectorsResponse,
  QueryOutputVector,
  QueryVectorsRequest,
  QueryVectorsResponse
}

import scholarchain.core.config.AwsSettings
import scholarchain.core.model.YearWindow
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.CredentialRef
import scholarchain.storage.vectors.*
import scholarchain.storage.vectors.VectorFixtures.*

/** The S3 Vectors adapters' translation layer and error mapping with no network, over stub and
  * model wires that record the exact requests. Runs in `sbt check`. The live behaviour is checked
  * by [[S3VectorsLiveSpec]] (tag `scholarchain.RequiresAws`, never run by `sbt check`).
  */
class SdkVectorStoreSpec extends AnyFunSuite:

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)
  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private val l = layout()
  private val index = l.indexRef(VectorIndexType.TopicInstitutionSummary)

  private def newModel() =
    val inner = new InMemoryVectorStore(l.allIndexes.toSet, Model.dimension)
    val ro = new ReadOnlyVectorConnection(
      VectorReaderCredential(
        CredentialRef.parse("arn:aws:iam::123456789012:role/read").toOption.get
      )
    )
    val wire = new FakeS3VectorsWire(
      inner,
      new InMemoryVectorQueryExecutor(inner, ro, DistanceMetric.Cosine),
      VectorIndexSpec.all(l, Model).map(s => s.ref -> s.toInfo).toMap
    )
    (inner, wire)

  private def vec(key: String, text: String = "t"): VectorToPut =
    val doc = Docs.find(_.documentType == "topic").get
    val md = VectorMetadata.fromJson(
      ujson.Obj(
        "documentType" -> "topic",
        "entityId" -> doc.entityId,
        "runId" -> ("run_v1_" + "7" * 32),
        "snapshotId" -> "snap",
        "sourceVersion" -> "src",
        "metricVersion" -> MetricVersion,
        "embeddingModelId" -> Model.modelId,
        "embeddingModelVersion" -> Model.modelVersion,
        "evidenceIds" -> ujson.Arr("openalex:T1"),
        "textHash" -> scholarchain.core.ids.ContentHash.of(text),
        "topicIds" -> ujson.Arr("openalex:T1")
      )
    ).fold(e => throw new AssertionError(e.message), identity)
    VectorToPut(key, Vector.tabulate(Model.dimension)(i => (i + 1).toFloat / 10f), md)

  private def writer(w: S3VectorsWire) =
    new SdkVectorWritePort(w, SdkVectorFixtures.WriterConnection)

  // ---------------------------------------------------------------- JSON <-> SDK document

  test("a metadata object survives the SDK document conversion: strings, booleans, arrays, null") {
    val j = ujson.Obj(
      "a" -> "x",
      "b" -> ujson.True,
      "c" -> ujson.Arr("p", "q"),
      "d" -> ujson.Null,
      "e" -> ujson.Obj("n" -> ujson.Num(2.5))
    )
    val d = S3VectorsTranslation.toDocument(j)
    assert(d.isMap && d.asMap().get("c").isList && d.asMap().get("b").asBoolean())
    assert(S3VectorsTranslation.fromDocument(d) == j)
    assert(S3VectorsTranslation.fromDocument(null) == ujson.Null)
    assert(S3VectorsTranslation.fromDocument(Document.fromString("s")) == ujson.Str("s"))
  }

  test("a hostile string stays a document value and cannot become structure") {
    val hostile = """x"}}, {"$or": [{"runId": {"$ne": "y"""
    val d = S3VectorsTranslation.toDocument(ujson.Obj("entityId" -> ujson.Obj("$eq" -> hostile)))
    assert(d.asMap().size == 1 && d.asMap().get("entityId").asMap().size == 1)
    assert(d.asMap().get("entityId").asMap().get("$eq").asString() == hostile)
  }

  // ---------------------------------------------------------------- put

  test(
    "a put is one PutVectors: bucket, index, float32 data and the whole metadata as a document"
  ) {
    val (_, wire) = newModel()
    val v = vec("k1")
    ok(writer(wire).put(index, Vector(v)))
    assert(wire.puts.size == 1)
    val r = wire.puts.head
    assert(r.vectorBucketName() == index.bucket && r.indexName() == index.name)
    val sent = r.vectors().get(0)
    assert(
      sent.key() == "k1" && sent.data().float32().asScala.map(_.floatValue).toVector == v.embedding
    )
    assert(S3VectorsTranslation.fromDocument(sent.metadata()) == v.metadata.toJson)
  }

  test("batching: 500 vectors are one call, 501 are refused before any call") {
    val (inner, wire) = newModel()
    val w = writer(wire)
    ok(w.put(index, Vector.tabulate(500)(i => vec(f"k$i%04d"))))
    assert(wire.puts.size == 1 && inner.size(index) == 500)
    val e = err(w.put(index, Vector.tabulate(501)(i => vec(f"j$i%04d"))))
    assert(e.isInstanceOf[StorageError.InvalidArgument])
    assert(wire.puts.size == 1, "the refused batch was never sent")
  }

  test(
    "refused puts send nothing: empty, duplicate key, bad key, non-finite value, bad metadata, bad index"
  ) {
    val (_, wire) = newModel()
    val w = writer(wire)
    val good = vec("a")
    val refused = Vector(
      w.put(index, Vector.empty),
      w.put(index, Vector(good, good)),
      w.put(index, Vector(good.copy(key = ""))),
      w.put(index, Vector(good.copy(key = "k" * 1025))),
      w.put(index, Vector(good.copy(embedding = good.embedding.updated(0, Float.NaN)))),
      w.put(index, Vector(good.copy(embedding = Vector.empty))),
      w.put(index, Vector(good.copy(metadata = good.metadata.copy(textHash = "")))),
      w.put(VectorIndexRef("B", "x"), Vector(good)),
      w.put(null, Vector(good))
    )
    assert(
      refused.forall(_.left.exists(_.isInstanceOf[StorageError.InvalidArgument])),
      refused.toString
    )
    assert(wire.puts.isEmpty)
  }

  test("list and get requests: data only for get, metadata for both, bounded sizes") {
    val (_, wire) = newModel()
    val w = writer(wire)
    ok(w.put(index, Vector(vec("a"), vec("b"), vec("c"))))
    val p = ok(w.list(index, None, 2))
    val lr = wire.lists.head
    assert(lr.returnData() == false && lr.returnMetadata() == true && lr.maxResults() == 2)
    assert(lr.nextToken() == null && p.vectors.forall(_.embedding.isEmpty) && p.next.isDefined)
    ok(w.list(index, p.next, 2))
    assert(wire.lists.last.nextToken() == p.next.get)
    assert(ok(w.get(index, Vector("a", "missing"))).map(_.key) == Vector("a"))
    val gr = wire.gets.head
    assert(
      gr.returnData() == true && gr.returnMetadata() == true && gr.keys().asScala.toVector == Vector(
        "a",
        "missing"
      )
    )
    val before = wire.lists.size + wire.gets.size
    val bad = Vector(
      w.list(index, None, 0),
      w.list(index, None, 1001),
      w.list(index, Some(""), 5),
      w.get(index, Vector.empty),
      w.get(index, Vector.tabulate(101)(i => s"k$i")),
      w.get(index, Vector(""))
    )
    assert(bad.forall(_.left.exists(_.isInstanceOf[StorageError.InvalidArgument])))
    assert(wire.lists.size + wire.gets.size == before)
  }

  // ---------------------------------------------------------------- query

  private def deployment() =
    val d = new Deployment
    d.loadOk(vectorRun(attempt = 1))
    val wire = new FakeS3VectorsWire(
      d.vectors,
      d.executor,
      VectorIndexSpec.all(d.l, d.model).map(s => s.ref -> s.toInfo).toMap
    )
    (d, wire)

  private def eqClause(key: String, v: String) = ujson.Obj(key -> ujson.Obj("$eq" -> ujson.Str(v)))

  test(
    "a query sends the typed filter, asks for metadata and distance, and never a free-form filter"
  ) {
    val (d, wire) = deployment()
    val port = ok(
      d.open(
        executorUsed = new SdkVectorQueryExecutor(wire, d.readOnly),
        adminUsed = new SdkVectorIndexAdmin(wire)
      )
    )
    val topic = Docs.find(_.documentType == "topic").get
    val q = VectorQuery(
      "topic",
      d.vectorOf(topic.text),
      Model,
      7,
      entityId = Some(topic.entityId),
      topicIds = Vector("openalex:T1", "openalex:T2")
    )
    ok(port.query(q))
    val r = wire.queries.last
    assert(r.topK() == 7 && r.returnMetadata() == true && r.returnDistance() == true)
    assert(r.nextToken() == null)
    assert(r.queryVector().float32().asScala.map(_.floatValue).toVector == q.queryVector)
    val filter = S3VectorsTranslation.fromDocument(r.filter())
    assert(
      filter == ujson.Obj(
        "$and" -> ujson.Arr(
          eqClause("runId", port.pointer.runId),
          eqClause("documentType", "topic"),
          eqClause("embeddingModelId", Model.modelId),
          eqClause("embeddingModelVersion", Model.modelVersion),
          eqClause("entityId", topic.entityId),
          ujson.Obj(
            "$or" -> ujson.Arr(
              eqClause("topicIds", "openalex:T1"),
              eqClause("topicIds", "openalex:T2")
            )
          )
        )
      )
    )
    assert(r.indexName() == d.l.indexRef(VectorIndexType.TopicInstitutionSummary).name)
  }

  test(
    "free text cannot reach the filter: hostile entity and topic values are refused, nothing sent"
  ) {
    val (d, wire) = deployment()
    val port = ok(d.open(executorUsed = new SdkVectorQueryExecutor(wire, d.readOnly)))
    val base = VectorQuery("topic", d.vectorOf("x"), Model, 3)
    val hostile = """x"}}, {"$or": [{"runId": {"$ne": "y"""
    val before = wire.queryCalls
    assert(err(port.query(base.copy(entityId =
      Some(hostile)
    ))).isInstanceOf[StorageError.InvalidArgument])
    assert(err(port.query(base.copy(topicIds =
      Vector(hostile)
    ))).isInstanceOf[StorageError.InvalidArgument])
    assert(wire.queryCalls == before)
  }

  test("a window the run serves is sent as windowKey; an unserved one is refused with no query") {
    val (d, wire) = deployment()
    val port = ok(d.open(executorUsed = new SdkVectorQueryExecutor(wire, d.readOnly)))
    val doc = Docs.find(_.documentType == "researcher-profile").get
    val served = port.pointer.windows.head
    val w = YearWindow(served.take(4).toInt, served.takeRight(4).toInt)
    ok(port.query(VectorQuery(
      "researcher-profile",
      d.vectorOf(doc.text),
      Model,
      3,
      window = Some(w)
    )))
    val f = S3VectorsTranslation.fromDocument(wire.queries.last.filter())
    assert(ujson.write(f).contains(s""""windowKey":{"$$eq":"$served"}"""))
    val before = wire.queryCalls
    assert(
      err(port.query(VectorQuery(
        "researcher-profile",
        d.vectorOf(doc.text),
        Model,
        3,
        window = Some(YearWindow(1990, 1994))
      )))
        .isInstanceOf[StorageError.WindowNotServed]
    )
    assert(wire.queryCalls == before)
  }

  private final class Skew(inner: FakeS3VectorsWire, f: Float => Float) extends S3VectorsWire:
    def putVectors(r: PutVectorsRequest): PutVectorsResponse = inner.putVectors(r)
    def getVectors(r: GetVectorsRequest): GetVectorsResponse = inner.getVectors(r)
    def listVectors(r: ListVectorsRequest): ListVectorsResponse = inner.listVectors(r)
    def getIndex(r: GetIndexRequest): GetIndexResponse = inner.getIndex(r)
    def listTagsForResource(r: ListTagsForResourceRequest): ListTagsForResourceResponse =
      inner.listTagsForResource(r)
    def queryVectors(r: QueryVectorsRequest): QueryVectorsResponse =
      val out = inner.queryVectors(r)
      out.toBuilder
        .vectors(
          out.vectors().asScala.map(v =>
            v.toBuilder.distance(java.lang.Float.valueOf(f(v.distance()))).build()
          ).asJava
        )
        .build()

  test(
    "distance contract: float noise below zero is served as 0.0; a real negative or NaN is dropped"
  ) {
    val (d, wire) = deployment()
    val topic = Docs.find(_.documentType == "topic").get
    val q = VectorQuery("topic", d.vectorOf(topic.text), Model, 5)
    def served(f: Float => Float) =
      val port =
        ok(d.open(executorUsed = new SdkVectorQueryExecutor(new Skew(wire, f), d.readOnly)))
      ok(port.query(q))
    val noise = served(_ => -1e-10f)
    assert(noise.hits.size == 1 && noise.hits.head.distance == 0.0 && noise.dropped.total == 0)
    val negative = served(_ => -0.5f)
    assert(negative.hits.isEmpty && negative.dropped.malformed == 1)
    val nan = served(_ => Float.NaN)
    assert(nan.hits.isEmpty && nan.dropped.malformed == 1)
    assert(
      S3VectorsTranslation.hitFrom(QueryOutputVector.builder().key("k").build()).distance.isNaN
    )
  }

  private def rendered(topK: Int) =
    RenderedVectorQuery(
      index,
      Vector.fill(Model.dimension)(0.1f),
      topK,
      ujson.Obj("documentType" -> ujson.Obj("$eq" -> "topic")),
      1
    )

  private final class Paging(perPage: Int, endless: Boolean) extends S3VectorsWire:
    var requests = Vector.empty[QueryVectorsRequest]
    def queryVectors(r: QueryVectorsRequest): QueryVectorsResponse =
      requests :+= r
      val n = requests.size
      val hits = (0 until perPage).map(i =>
        QueryOutputVector
          .builder()
          .key(f"k${n * 1000 + i}%06d")
          .distance(java.lang.Float.valueOf(i.toFloat))
          .metadata(Document.fromMap(new java.util.HashMap[String, Document]()))
          .build()
      )
      val b = QueryVectorsResponse.builder().vectors(hits.asJava)
      if endless || n < 3 then b.nextToken(s"t$n")
      b.build()
    def putVectors(r: PutVectorsRequest) = throw new IllegalStateException
    def getVectors(r: GetVectorsRequest) = throw new IllegalStateException
    def listVectors(r: ListVectorsRequest) = throw new IllegalStateException
    def getIndex(r: GetIndexRequest) = throw new IllegalStateException
    def listTagsForResource(r: ListTagsForResourceRequest) = throw new IllegalStateException

  private val ro =
    new ReadOnlyVectorConnection(
      VectorReaderCredential(
        CredentialRef.parse("arn:aws:iam::123456789012:role/read").toOption.get
      )
    )

  test(
    "a top-K over one page follows the token, returns at most topK, and stops when it has them"
  ) {
    val p = new Paging(100, endless = false)
    val hits = ok(new SdkVectorQueryExecutor(p, ro).query(rendered(250)))
    assert(hits.size == 250 && p.requests.size == 3)
    assert(p.requests.map(r => Option(r.nextToken())) == Vector(None, Some("t1"), Some("t2")))
    val one = new Paging(100, endless = true)
    assert(ok(new SdkVectorQueryExecutor(one, ro).query(rendered(50))).size == 50)
    assert(one.requests.size == 1)
  }

  test("a service that never stops paging is cut off at a bounded number of requests") {
    val p = new Paging(1, endless = true)
    val e = err(new SdkVectorQueryExecutor(p, ro).query(rendered(150)))
    assert(e.isInstanceOf[StorageError.IntegrityFailure])
    assert(p.requests.size == 4, "ceil(150 / 100) + 2")
  }

  test("a request outside the service limits is refused before any call") {
    val p = new Paging(1, endless = false)
    val x = new SdkVectorQueryExecutor(p, ro)
    assert(err(x.query(rendered(0))).isInstanceOf[StorageError.InvalidArgument])
    assert(err(x.query(rendered(10001))).isInstanceOf[StorageError.InvalidArgument])
    assert(err(x.query(rendered(5).copy(constraints =
      101
    ))).isInstanceOf[StorageError.InvalidArgument])
    assert(err(x.query(rendered(5).copy(queryVector =
      Vector.empty
    ))).isInstanceOf[StorageError.InvalidArgument])
    assert(p.requests.isEmpty)
  }

  // ---------------------------------------------------------------- index description

  test(
    "the admin describes a Terraform-made index, with its claim tags, and the guard accepts it"
  ) {
    val (d, wire) = deployment()
    val admin = new SdkVectorIndexAdmin(wire)
    assert(VectorIndexGuard.verifyAll(admin, d.l, Model).isRight)
    val info = ok(admin.describe(index)).get
    assert(info.dimension == Model.dimension && info.metric == DistanceMetric.Cosine)
    assert(info.nonFilterableKeys.toSet == VectorMetadataSchema.NonFilterableKeys.toSet)
    assert(info.tags == d.l.claimFor(VectorIndexType.TopicInstitutionSummary).toTags)
    assert(wire.tagCalls.map(_.resourceArn()).contains(FakeS3VectorsWire.arnOf(index)))
    assert(wire.tagCalls.size == 6 && wire.indexCalls.size == 6, "six describes, one tag read each")
  }

  test("a missing index is None, so the guard reports IndexMissing; the tag call is not made") {
    val inner = new InMemoryVectorStore(l.allIndexes.toSet, Model.dimension)
    val wire = new FakeS3VectorsWire(
      inner,
      new InMemoryVectorQueryExecutor(inner, ro, DistanceMetric.Cosine)
    )
    val admin = new SdkVectorIndexAdmin(wire)
    assert(ok(admin.describe(index)).isEmpty)
    assert(VectorIndexGuard.verify(
      admin,
      l,
      VectorIndexType.TopicInstitutionSummary,
      Model
    ) == Left(StorageError.IndexMissing(index.show)))
    assert(wire.tagCalls.isEmpty)
    assert(admin.describe(VectorIndexRef("B", "x")).isLeft)
  }

  test("an index with no claim tags, or another scope's, is refused by the guard") {
    val inner = new InMemoryVectorStore(l.allIndexes.toSet, Model.dimension)
    val spec = VectorIndexSpec.of(l, VectorIndexType.TopicInstitutionSummary, Model)
    def guard(info: VectorIndexInfo) =
      val wire = new FakeS3VectorsWire(
        inner,
        new InMemoryVectorQueryExecutor(inner, ro, DistanceMetric.Cosine),
        Map(info.ref -> info)
      )
      VectorIndexGuard.verify(
        new SdkVectorIndexAdmin(wire),
        l,
        VectorIndexType.TopicInstitutionSummary,
        Model
      )
    assert(guard(spec.toInfo.copy(tags =
      Map.empty
    )).left.exists(_.isInstanceOf[StorageError.TargetNotClaimed]))
    val staging =
      spec.toInfo.copy(tags = spec.tags.updated(IndexScopeClaim.EnvironmentTag, "staging"))
    assert(guard(staging).left.exists(_.isInstanceOf[StorageError.ScopeMismatch]))
    assert(guard(spec.toInfo.copy(dimension = 4)).left.exists(_.isInstanceOf[StorageError.Invalid]))
  }

  test("an index that is not float32, or has an unknown metric, is Invalid") {
    def respond(dataType: String, metric: String) =
      GetIndexResponse.builder().index(
        Index.builder().indexName("n").vectorBucketName("b").indexArn("arn:x").dataType(dataType)
          .dimension(8).distanceMetric(metric).build()
      ).build()
    val i = VectorIndexRef("bkt", "idx")
    assert(S3VectorsTranslation.indexInfo(i, respond("float32", "cosine"), Map.empty).isRight)
    assert(S3VectorsTranslation.indexInfo(i, respond("int8", "cosine"), Map.empty).isLeft)
    assert(S3VectorsTranslation.indexInfo(i, respond("float32", "manhattan"), Map.empty).isLeft)
  }

  // ---------------------------------------------------------------- error mapping

  private final class Failing(t: Throwable) extends S3VectorsWire:
    var calls = 0
    private def boom[A](): A = { calls += 1; throw t }
    def putVectors(r: PutVectorsRequest) = boom()
    def getVectors(r: GetVectorsRequest) = boom()
    def listVectors(r: ListVectorsRequest) = boom()
    def queryVectors(r: QueryVectorsRequest) = boom()
    def getIndex(r: GetIndexRequest) = boom()
    def listTagsForResource(r: ListTagsForResourceRequest) = boom()

  private def mappedPut(t: Throwable): (StorageError, Int) =
    val f = new Failing(t)
    (err(writer(f).put(index, Vector(vec("secret-key")))), f.calls)

  test("throttling, 5xx, a timeout and an I/O failure are Transient; one wire attempt each") {
    Vector(
      VectorErrors.throttled,
      VectorErrors.internal,
      ApiCallTimeoutException.create(1000),
      SdkClientException.builder().cause(new java.io.IOException("x")).build()
    ).foreach { t =>
      val (e, calls) = mappedPut(t)
      assert(e.isInstanceOf[StorageError.Transient] && e.transient && calls == 1, t.toString)
      assert(!e.message.contains("SECRET-DETAIL") && !e.message.contains("secret-key"))
    }
  }

  test("validation, access denied, a missing index and unknown failures are permanent; no echo") {
    val (v, _) = mappedPut(VectorErrors.validation)
    assert(v.isInstanceOf[StorageError.InvalidArgument] && !v.transient)
    assert(v.message.contains("ValidationException") && v.message.contains("status 400"))
    val (a, _) = mappedPut(VectorErrors.denied)
    assert(a.message.contains("access denied; permanent") && !a.transient)
    val (n, _) = mappedPut(VectorErrors.notFound)
    assert(n.isInstanceOf[StorageError.NotFound] && !n.message.contains("SECRET-DETAIL"))
    val (c, _) = mappedPut(new IllegalStateException("SECRET-DETAIL"))
    assert(!c.transient && !c.message.contains("SECRET-DETAIL"))
    val (m, _) =
      mappedPut(SdkClientException.builder().message("Unable to load credentials").build())
    assert(!m.transient)
  }

  test("the admin maps a transient failure as Transient and an access failure as permanent") {
    assert(
      err(new SdkVectorIndexAdmin(new Failing(VectorErrors.throttled)).describe(index)).transient
    )
    assert(
      !err(new SdkVectorIndexAdmin(new Failing(VectorErrors.denied)).describe(index)).transient
    )
  }

  test(
    "a failure of the tag read is labelled ListTagsForResource, not GetIndex (review 1, finding 4)"
  ) {
    val (_, model) = deployment()
    def tagsFailing(t: Throwable): S3VectorsWire = new S3VectorsWire:
      def putVectors(r: PutVectorsRequest): PutVectorsResponse = model.putVectors(r)
      def getVectors(r: GetVectorsRequest): GetVectorsResponse = model.getVectors(r)
      def listVectors(r: ListVectorsRequest): ListVectorsResponse = model.listVectors(r)
      def queryVectors(r: QueryVectorsRequest): QueryVectorsResponse = model.queryVectors(r)
      def getIndex(r: GetIndexRequest): GetIndexResponse = model.getIndex(r)
      def listTagsForResource(r: ListTagsForResourceRequest): ListTagsForResourceResponse =
        throw t
    val denied = err(new SdkVectorIndexAdmin(tagsFailing(VectorErrors.denied)).describe(index))
    assert(denied.message.contains("ListTagsForResource") && !denied.message.contains("GetIndex"))
    assert(denied.message.contains("access denied; permanent") && !denied.transient)
    val throttled =
      err(new SdkVectorIndexAdmin(tagsFailing(VectorErrors.throttled)).describe(index))
    assert(throttled.transient && throttled.message.contains("ListTagsForResource"))
    assert(!throttled.message.contains("SECRET-DETAIL"))
    // a GetIndex failure keeps its own label
    val getFailing = err(new SdkVectorIndexAdmin(new Failing(VectorErrors.denied)).describe(index))
    assert(getFailing.message.contains("GetIndex") && !getFailing.message.contains("ListTags"))
  }

  // ---------------------------------------------------------------- shape and configuration

  test("the wire has no create, delete, tag or bucket call; the adapters expose none either") {
    assert(
      classOf[S3VectorsWire].getMethods.map(_.getName).toSet ==
        Set(
          "putVectors",
          "getVectors",
          "listVectors",
          "queryVectors",
          "getIndex",
          "listTagsForResource"
        )
    )
    val forbidden = Vector(
      "create",
      "untag",
      "tag",
      "delete",
      "remove",
      "drop",
      "purge",
      "truncate",
      "destroy",
      "wipe",
      "erase",
      "clear"
    )
    val classes = Vector(
      classOf[SdkVectorWritePort],
      classOf[SdkVectorQueryExecutor],
      classOf[SdkVectorIndexAdmin]
    )
    classes.foreach { c =>
      val bad =
        c.getMethods.map(_.getName.toLowerCase).filter(n => forbidden.exists(n.contains)).toSet
      assert(bad.isEmpty, s"${c.getName}: ${bad.mkString(", ")}")
    }
    assert(classOf[SdkVectorWritePort].getMethods.map(_.getName).toSet.intersect(Set(
      "put",
      "list",
      "get",
      "limits",
      "connection"
    )).size == 5)
  }

  test("the factories refuse a missing Region, timeout or connection, building no client") {
    val aws = AwsSettings("us-east-1", "")
    assert(VectorAdapters.check(aws, 5000).isEmpty)
    assert(VectorAdapters.readSide(AwsSettings("", ""), ro, 5000).isLeft)
    assert(VectorAdapters.readSide(aws, null, 5000).isLeft)
    assert(VectorAdapters.readSide(aws, ro, 99).isLeft)
    assert(VectorAdapters.writeSide(aws, null, 5000).isLeft)
    assert(VectorAdapters.writeSide(null, SdkVectorFixtures.WriterConnection, 5000).isLeft)
  }
