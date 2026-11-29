package scholarchain.services.wiring

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{DataPlaneSettings, DeploymentEnvironment}
import scholarchain.core.ids.ContentHash
import scholarchain.core.model.{EmbeddingDistanceMetric, RunScope, YearWindow}
import scholarchain.core.modelcall.{DeterministicTextEmbedder, EmbeddingModelIdentity}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.neptune.CredentialRef
import scholarchain.storage.s3.RuntimeKeys
import scholarchain.storage.vectors.{
  InMemoryVectorIndexAdmin,
  InMemoryVectorQueryExecutor,
  InMemoryVectorStore,
  ReadOnlyVectorConnection,
  VectorIndexSpec,
  VectorIndexType,
  VectorLayout,
  VectorMetadata,
  VectorPointerReader,
  VectorQuery,
  VectorQueryBounds,
  VectorReaderCredential,
  VectorRunPointer,
  VectorToPut
}

/** [[AwsWiring.openOfflineVectorPort]] over in-memory fakes: the lock-free part of the offline
  * wiring (admit before every wire call, record after, pinned to one run).
  */
class AwsWiringOfflineVectorPortSpec extends AnyFunSuite:
  private val Bucket = "sc-test-vectors"
  private val Run = "run:v1:" + "a" * 32
  private val OtherRun = "run:v1:" + "b" * 32
  private val Window = "2015-2019"

  private val model =
    EmbeddingModelIdentity.of("test-embed", "v1", 8, EmbeddingDistanceMetric.Cosine)
      .fold(p => sys.error(p.mkString), identity)
  private val layout = VectorLayout.checked(Bucket, DeploymentEnvironment.Dev, RunScope.Bounded)
    .fold(e => sys.error(e.message), identity)
  private val keys = RuntimeKeys.from(
    DataPlaneSettings("not-used-offline", "not-used-offline", Bucket, "not-used-offline"),
    DeploymentEnvironment.Dev,
    RunScope.Bounded
  ).fold(e => sys.error(e.toString), identity)

  private final class Fixture(admitOk: Boolean = true):
    var admits = 0
    var records = 0
    val role = CredentialRef.parse("arn:aws:iam::000000000000:role/test-reader")
      .fold(e => sys.error(e.message), identity)
    val admin = new InMemoryVectorIndexAdmin(Set(Bucket))
    VectorIndexSpec.all(layout, model).foreach(s => admin.adopt(s.toInfo))
    val store = new InMemoryVectorStore(layout.allIndexes.toSet, model.dimension)
    private def meta(run: String) =
      VectorMetadata(
        VectorIndexType.ResearcherProfile.documentType,
        "r1",
        Some(Window),
        run,
        "2024-06-01",
        "src-digest#all-years",
        "metrics-test-v1",
        model.modelId,
        model.modelVersion,
        Vector.empty,
        ContentHash.of("r1")
      )
    private val vec = new DeterministicTextEmbedder(model).embed("quantum optics").toOption.get
    store.seed(
      layout.indexRef(VectorIndexType.ResearcherProfile),
      Vector(
        VectorToPut("chk:v1:" + "1" * 32, vec, meta(Run)),
        VectorToPut("chk:v1:" + "2" * 32, vec, meta(OtherRun))
      )
    )
    val readers = VectorReaders(
      new InMemoryVectorQueryExecutor(
        store,
        new ReadOnlyVectorConnection(VectorReaderCredential(role)),
        model.metric
      ),
      admin
    )
    val pointer = VectorRunPointer
      .of(Run, 1L, "test-session", model, Vector(Window))
      .fold(e => sys.error(e.message), identity)
    val pointers: VectorPointerReader = new VectorPointerReader:
      def environment = layout.environment
      def runScope = layout.runScope
      def current() = Right(Some(pointer))
    val guard = OfflineSpendGuard(
      BigDecimal("0.001"),
      _ =>
        admits += 1
        if admitOk then Right(()) else Left("cap reached")
      ,
      () => false,
      () => records += 1
    )
    def open() = AwsWiring.openOfflineVectorPort(
      readers,
      pointers,
      layout,
      keys,
      VectorQueryBounds.of(10).fold(e => sys.error(e.message), identity),
      RetryPolicy.Default,
      guard
    )
    def query =
      VectorQuery(
        VectorIndexType.ResearcherProfile.documentType,
        vec,
        model,
        5,
        Some("r1"),
        Some(YearWindow(2015, 2019))
      )

  test("opening makes no wire query; each query is admitted first and recorded after") {
    val f = new Fixture
    val (port, calls) = f.open().fold(e => fail(e.message), identity)
    assert(f.admits == 0 && f.records == 0 && calls() == 0)
    val r = port.query(f.query).fold(e => fail(e.message), identity)
    assert(f.admits == 1 && f.records == 1 && calls() == 1)
    // pinned to the run: the same vector in another run is never served
    assert(r.hits.nonEmpty)
    assert(r.hits.forall(_.metadata.runId == Run))
  }

  test("a refused admit makes no wire call and records nothing") {
    val f = new Fixture(admitOk = false)
    val (port, calls) = f.open().fold(e => fail(e.message), identity)
    val r = port.query(f.query)
    assert(r.isLeft, r.toString)
    assert(f.admits >= 1)
    assert(f.records == 0 && calls() == 0)
    r.left.foreach {
      case StorageError.InvalidArgument(m) => assert(m.contains("spend refusal"))
      case other => assert(other.message.contains("spend refusal"), other.toString)
    }
  }
