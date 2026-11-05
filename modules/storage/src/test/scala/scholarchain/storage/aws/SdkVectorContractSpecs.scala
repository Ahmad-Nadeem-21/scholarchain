package scholarchain.storage.aws

import scholarchain.storage.contract.{
  VectorQueryHarness,
  VectorQueryPortContract,
  VectorStoreHarness,
  VectorWritePortContract
}
import scholarchain.storage.neptune.CredentialRef
import scholarchain.storage.s3.ObjectRef
import scholarchain.storage.vectors.*
import scholarchain.storage.vectors.VectorFixtures.*

private[aws] object SdkVectorFixtures:
  val WriterConnection: WriterVectorConnection =
    new WriterVectorConnection(
      VectorWriterCredential(
        CredentialRef.parse("arn:aws:iam::123456789012:role/loader").toOption.get
      )
    )

/** The vector write-port contract against the REAL adapter code ([[SdkVectorWritePort]]) over a
  * model of the service ([[FakeS3VectorsWire]]), with no network. The live spec
  * ([[S3VectorsLiveSpec]]) checks the service itself.
  */
class SdkVectorWritePortContractSpec extends VectorWritePortContract:
  protected def newHarness(): VectorStoreHarness = new VectorStoreHarness:
    private val l = layout()
    val index: VectorIndexRef = l.indexRef(VectorIndexType.TopicInstitutionSummary)
    val unknownIndex: VectorIndexRef = VectorIndexRef(l.bucket, "nope-index")
    val dimension: Int = Model.dimension
    private val inner = new InMemoryVectorStore(l.allIndexes.toSet, dimension)
    private val ro = new ReadOnlyVectorConnection(
      VectorReaderCredential(
        CredentialRef.parse("arn:aws:iam::123456789012:role/read").toOption.get
      )
    )
    private val wire =
      new FakeS3VectorsWire(
        inner,
        new InMemoryVectorQueryExecutor(inner, ro, DistanceMetric.Cosine)
      )
    private val sdk = new SdkVectorWritePort(wire, SdkVectorFixtures.WriterConnection)
    def store: VectorWritePort = sdk
    def implementationClass: Class[?] = classOf[SdkVectorWritePort]
    override def injectPutFaults(n: Int): Unit = wire.injectFaults(n)

/** The vector query-port contract against the REAL adapter code ([[SdkVectorQueryExecutor]] and
  * [[SdkVectorIndexAdmin]]) over a model of the service, with the standard loaded fixture run.
  */
class SdkVectorQueryPortContractSpec extends VectorQueryPortContract:
  protected def newHarness(): VectorQueryHarness = new VectorQueryHarness:
    private val d = new Deployment
    private val run = vectorRun(attempt = 1)
    d.loadOk(run)
    private val indexes = VectorIndexSpec.all(d.l, d.model).map(s => s.ref -> s.toInfo).toMap
    private val wire = new FakeS3VectorsWire(d.vectors, d.executor, indexes)
    val port: ExecutorVectorQueryPort =
      d.open(
        executorUsed = new SdkVectorQueryExecutor(wire, d.readOnly),
        adminUsed = new SdkVectorIndexAdmin(wire)
      ).fold(e => throw new AssertionError(e.message), identity)
    def runId: String = run.run.runId
    def keyOf(documentType: String): String =
      run.rows.find(_.value("documentType").str == documentType).get("summaryId").str
    def textRef(key: String): ObjectRef = d.keys.summaryText(key).toOption.get
    def vectorOf(text: String): Vector[Float] = d.vectorOf(text)
    def maxTopK: Int = d.bounds.maxTopK
    override def queryCalls: Int = wire.queryCalls
    override def lastIndexQueried: VectorIndexRef =
      VectorIndexRef(
        wire.queries.last.vectorBucketName(),
        wire.queries.last.indexName()
      )
    override def indexOf(documentType: String): VectorIndexRef =
      d.l.indexRef(VectorIndexType.forDocumentType(documentType).toOption.get)
