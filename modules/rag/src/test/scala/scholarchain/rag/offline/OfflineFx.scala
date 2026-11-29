package scholarchain.rag.offline

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.ids.ContentHash
import scholarchain.core.config.DataPlaneSettings
import scholarchain.core.model.RunScope
import scholarchain.core.modelcall.{EmbeddingModelIdentity, ModelCallError, TextEmbedder}
import scholarchain.rag.TestSupport
import scholarchain.rag.embedding.HashingTextEmbedder
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.modelcall.RequestBudget
import scholarchain.storage.neptune.CredentialRef
import scholarchain.storage.s3.RuntimeKeys
import scholarchain.storage.vectors.{
  ExecutorVectorQueryPort,
  RawVectorHit,
  RenderedVectorQuery,
  VectorLimits,
  VectorPointerReader,
  VectorQueryBounds,
  VectorQueryExecutor,
  VectorRunPointer,
  InMemoryVectorIndexAdmin,
  InMemoryVectorQueryExecutor,
  InMemoryVectorStore,
  ReadOnlyVectorConnection,
  VectorIndexSpec,
  VectorIndexType,
  VectorLayout,
  VectorMetadata,
  VectorReaderCredential,
  VectorToPut
}

/** Fixtures of the offline retriever tests: a small graph, its key index, and an in-memory S3
  * Vectors deployment. No AWS client exists anywhere in these tests.
  */
object OfflineFx:
  val W = "2015-2023"
  val W1 = "2015-2018"
  val W2 = "2019-2023"
  val Run: String = TestSupport.RunId
  val OtherRun: String = "run:v1:" + "b" * 32
  val GraphRun: String = "run:v1:" + "c" * 32

  def chk(n: Int): String = "chk:v1:" + f"$n%032x"

  def settings: OfflineSettings =
    OfflineSettings.load().fold(p => throw new AssertionError(p.mkString("; ")), identity)

  // ------------------------------------------------------------------ the graph

  /** r1-r2 (5 joint papers), r1-r3 (2), r2-r4 (1), r3-r4 (4) in 2015-2023. */
  def graphRows(shuffle: Boolean = false): LocalGraphIndex =
    def order[A](v: Vector[A]): Vector[A] = if shuffle then v.reverse else v
    LocalGraphIndex.fromRows(
      GraphRun,
      works = order(Vector(("w1", 2016), ("w2", 2017), ("w3", 2020), ("w4", 2010))),
      authored = order(
        Vector(
          ("r1", "w1"),
          ("r2", "w1"),
          ("r1", "w2"),
          ("r3", "w2"),
          ("r2", "w3"),
          ("r4", "w3"),
          ("r5", "w4")
        )
      ),
      hasTopic = order(Vector(("w1", "T1"), ("w2", "T1"), ("w3", "T1"), ("w4", "T2"))),
      publishedIn = order(Vector(("w1", "V1"), ("w3", "V1"))),
      coauthor = order(
        Vector(("r1", "r2", W, 5L), ("r1", "r3", W, 2L), ("r2", "r4", W, 1L), ("r3", "r4", W, 4L))
      ),
      communities = order(Vector(("r1", W, "c1"), ("r2", W, "c1"), ("r3", W2, "c2")))
    )

  // ------------------------------------------------------------------ the vector documents

  /** One vector document of the fixture. */
  final case class Doc(
      n: Int,
      indexType: VectorIndexType,
      entity: String,
      window: Option[String],
      text: String,
      run: String = Run
  ):
    def key: String = chk(n)

  val docs: Vector[Doc] = Vector(
    Doc(1, VectorIndexType.ResearcherProfile, "r1", Some(W), "quantum optics photonics lasers"),
    Doc(
      2,
      VectorIndexType.ResearcherProfile,
      "r2",
      Some(W),
      "database indexing transactions storage"
    ),
    Doc(3, VectorIndexType.ResearcherProfile, "r3", Some(W), "compilers type systems verification"),
    Doc(
      4,
      VectorIndexType.ResearcherProfile,
      "r4",
      Some(W),
      "networking routing protocols latency"
    ),
    Doc(5, VectorIndexType.ResearcherProfile, "r1", Some(W1), "early quantum work optics"),
    Doc(
      6,
      VectorIndexType.CollaborationCommunity,
      "c1",
      Some(W),
      "community quantum photonics group"
    ),
    Doc(7, VectorIndexType.TopicInstitutionSummary, "T1", None, "topic quantum computing hardware"),
    // a vector of ANOTHER run with the very text of doc 2: it must never be served
    Doc(
      8,
      VectorIndexType.ResearcherProfile,
      "r2",
      Some(W),
      "database indexing transactions storage",
      OtherRun
    )
  )

  /** The key index of the main run's documents (what the label builder's key-index.jsonl holds). */
  def keyIndex: KeyIndex =
    KeyIndex.of(
      docs.filter(_.run == Run).map(d => KeyEntry(d.indexType.wire, d.entity, d.window, d.key))
    ).fold(m => throw new AssertionError(m), identity)

  def key(n: Int): String = chk(n)

  // ------------------------------------------------------------------ the deployment

  val model: EmbeddingModelIdentity = TestSupport.model()
  val layout: VectorLayout =
    VectorLayout.checked("sc-offline-vectors", DeploymentEnvironment.Dev, RunScope.Bounded)
      .fold(e => throw new AssertionError(e.message), identity)
  val runtimeKeys: RuntimeKeys =
    RuntimeKeys.from(
      DataPlaneSettings("sc-offline-vectors", "sc-offline-vectors", "sc-offline-vectors", "x"),
      DeploymentEnvironment.Dev,
      RunScope.Bounded
    ).fold(e => throw new AssertionError(e.message), identity)

  /** The embedding of a text under the fixture model (similarity-preserving fake). */
  def embeddingOf(text: String): Vector[Float] =
    new HashingTextEmbedder(model).embedChecked(text).fold(
      e => throw new AssertionError(e.message),
      identity
    )

  final class Deployment:
    val admin = new InMemoryVectorIndexAdmin(Set("sc-offline-vectors"))
    VectorIndexSpec.all(layout, model).foreach(s => admin.adopt(s.toInfo))
    val store = new InMemoryVectorStore(layout.allIndexes.toSet, model.dimension)
    docs.foreach { d =>
      val meta = VectorMetadata(
        d.indexType.documentType,
        d.entity,
        d.window,
        d.run,
        "2024-06-01",
        "src-digest#all-years",
        "metrics-test-v1",
        model.modelId,
        model.modelVersion,
        Vector.empty,
        ContentHash.of(d.text)
      )
      store.seed(
        layout.indexRef(d.indexType),
        Vector(VectorToPut(d.key, embeddingOf(d.text), meta))
      )
    }
    private val role = CredentialRef.parse("arn:aws:iam::123456789012:role/read")
      .fold(e => throw new AssertionError(e.message), identity)
    val executor = new InMemoryVectorQueryExecutor(
      store,
      new ReadOnlyVectorConnection(VectorReaderCredential(role)),
      model.metric
    )

  /** An embedder that records the fake clock at every call and counts calls. */
  final class RecordingEmbedder(clock: () => Long, inner: TextEmbedder) extends TextEmbedder:
    var times: Vector[Long] = Vector.empty
    var texts: Vector[String] = Vector.empty
    def model: EmbeddingModelIdentity = inner.model
    def embed(text: String): Either[ModelCallError, Vector[Float]] =
      times = times :+ clock()
      texts = texts :+ text
      inner.embed(text)

  /** A session over the fixture deployment, with a fake clock the rate limiter and the retry sleeps
    * advance (no test ever waits).
    */
  final class Session(
      val deployment: Deployment = new Deployment,
      val cfg: OfflineSettings = settings
  ):
    var now: Long = 1_000_000L
    var sleeps: Vector[Long] = Vector.empty
    val embedder = new RecordingEmbedder(() => now, new HashingTextEmbedder(model))
    private val pointer =
      VectorRunPointer.of(Run, 1L, "offline-local-session", model, keyIndex.windows)
        .fold(e => throw new AssertionError(e.message), identity)
    private val budget = RequestBudget.of(
      cfg.requestsPerMinute,
      60000L,
      () => now,
      ms =>
        now += ms
        sleeps = sleeps :+ ms
    ).fold(m => throw new AssertionError(m), identity)
    val counting = new CountingExecutorFx(deployment.executor)
    val port = ExecutorVectorQueryPort
      .open(
        counting,
        new StaticPointerFx(layout.environment, layout.runScope, pointer),
        deployment.admin,
        layout,
        runtimeKeys,
        VectorQueryBounds.of(cfg.limits.maxVectorTopK).fold(
          e => throw new AssertionError(e.message),
          identity
        ),
        RetryPolicy.NoWait
      )
      .fold(e => throw new AssertionError(e.message), identity)
    var spendCharges: Vector[(String, Long, Int)] = Vector.empty
    var refuseAfter: Int = Int.MaxValue
    private val spend: SpendHook = (activity, tokens, calls) =>
      if spendCharges.size >= refuseAfter then Left(Refusal("ledger cap"))
      else
        spendCharges = spendCharges :+ (activity, tokens, calls)
        Right(())
    val ports: VectorPorts = VectorPorts(port, embedder, budget, Run, Some(() => counting.calls))
    val side: VectorSide =
      VectorSideAssembly.assemble(ports, cfg, spend, ms => sleeps = sleeps :+ ms, () => now)
    val graph = new GraphOnlyRetriever(graphRows(), keyIndex, cfg.limits.graphSearchDepth)
    def retrieverWith(fused: Option[FusedBundlePort]): OfflineRetriever =
      new OfflineRetriever(
        cfg,
        Some(graph),
        GraphRun,
        Some(side),
        layout.allIndexes.map(_.name),
        fused
      )
    val retriever = retrieverWith(None)

  /** A query of the fixture; anchors and window as the label file carries them. */
  def query(
      id: String,
      tpe: String,
      text: String,
      index: String,
      window: Option[String],
      anchors: (String, String)*
  ): OfflineQuery =
    OfflineQuery(id, tpe, text, index, window, anchors.toVector.map((k, i) => Anchor(k, i)))

/** Counts the QueryVectors calls that reach the executor (the port's retries included). */
final class CountingExecutorFx(inner: VectorQueryExecutor) extends VectorQueryExecutor:
  private val n = new java.util.concurrent.atomic.AtomicInteger(0)
  def calls: Int = n.get
  def connection = inner.connection
  def limits: VectorLimits = inner.limits
  def query(request: RenderedVectorQuery): Either[StorageError, Vector[RawVectorHit]] =
    n.incrementAndGet()
    inner.query(request)

final class StaticPointerFx(
    val environment: DeploymentEnvironment,
    val runScope: RunScope,
    pointer: VectorRunPointer
) extends VectorPointerReader:
  def current(): Either[StorageError, Option[VectorRunPointer]] = Right(Some(pointer))
