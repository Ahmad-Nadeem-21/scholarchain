package scholarchain.tests.support

import scholarchain.core.config.{
  ConfigLoader,
  DeploymentEnvironment,
  RagBounds,
  Settings,
  StorageSettings,
  VectorLoadSettings
}
import scholarchain.core.ids.{ChunkId, ContentHash}
import scholarchain.core.model.{EmbeddingDistanceMetric, RunScope}
import scholarchain.core.modelcall.{DeterministicTextEmbedder, EmbeddingModelIdentity}
import scholarchain.rag.embedding.PinnedQueryEmbedder
import scholarchain.rag.pipeline.RuntimeLimits
import scholarchain.rag.retrieval.SemanticRetriever
import scholarchain.rag.runtime.VectorSession
import scholarchain.rag.semantic.{SemanticContextAgent, SemanticContextBounds}
import scholarchain.spark.SparkAnalytics
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{InMemoryDynamoStore, LedgerLayout, RetryPolicy}
import scholarchain.storage.neptune.{CredentialRef, InMemoryGraphRowSource}
import scholarchain.storage.s3.{
  InMemoryObjectStore,
  KeyLayout,
  ObjectRef,
  ObjectStoreSummaryTextCheck,
  S3RunLoader
}
import scholarchain.storage.vectors.{
  DynamoVectorLoadLedger,
  DynamoVectorPointerReader,
  EmbeddingModels,
  EmbeddingTextSource,
  ExecutorVectorQueryPort,
  InMemoryVectorIndexAdmin,
  InMemoryVectorQueryExecutor,
  InMemoryVectorStore,
  ObjectStoreEmbeddingTextSource,
  ReadOnlyVectorConnection,
  S3VectorsManifestReader,
  S3VectorsRunLoader,
  S3VectorsSummaryTexts,
  VectorIndexSpec,
  VectorLayout,
  VectorLimits,
  VectorQueryBounds,
  VectorQueryExecutor,
  VectorQueryPort,
  VectorReaderCredential
}

/** The vector side of the Phase 9 end-to-end tests (test-engineer, T2): the REAL Spark run of
  * `Phase9Graph` (its `semantic/summaries` rows, read back by Spark), the REAL summary-text writer,
  * the REAL vector loader with the shared deterministic embedder, the REAL read-only query port. A
  * deployment is in memory only; nothing is shared between deployments.
  *
  * `tampered` changes the TEXT of chosen summaries before the load (hostile stored text), and
  * recomputes everything that depends on it with core's own functions (text hash, `ChunkId`,
  * provenance content hash), so the loader accepts the row exactly as it would accept a real one:
  * the injection reaches the retrieval path through the storage path, not around it.
  */
object Phase9Vectors:
  val VectorBucket = "sc-p9-vectors"
  private val Buckets = Set("sc-p9-raw", "sc-p9-curated", "sc-p9-artifacts")

  val model: EmbeddingModelIdentity =
    EmbeddingModels.of("p9-embed-model", "v1", 8, EmbeddingDistanceMetric.Cosine)
      .fold(e => throw new IllegalStateException(e.message), identity)

  def ragBounds(extraEnv: Map[String, String] = Map.empty): RagBounds =
    val reference = ConfigLoader.readReference().fold(es => sys.error(es.mkString), identity)
    val values = ConfigLoader.load(Phase9Support.BaseEnv ++ extraEnv, reference, None)
      .fold(es => sys.error(es.mkString("\n")), identity)
    Settings.ragBounds(values).fold(es => sys.error(es.mkString), identity)

  private def right[A](e: Either[StorageError, A], what: String): A = e match
    case Right(a) => a
    case Left(err) => throw new IllegalStateException(s"$what: ${err.message}")

  /** The summary format version Spark recorded in the run's vector manifest. */
  private lazy val formatVersion: String =
    val ref = right(
      ObjectRef.of(
        "sc-p9-spark-out",
        s"spark/out/${SparkAnalytics.runDirName(Phase9Graph.runId)}/${S3VectorsManifestReader.Path}"
      ),
      "manifest ref"
    )
    val obj = right(Phase9Graph.sourceStore.get(ref, 1 << 20), "manifest read")
      .getOrElse(throw new IllegalStateException("no vector manifest in the run"))
    ujson.read(obj.text)("summaryFormatVersion").str

  /** The row with another text: hash, key and provenance follow from core's functions. */
  def withText(row: ujson.Obj, text: String): ujson.Obj =
    val hash = ContentHash.of(text)
    val id = ChunkId.of(
      row("entityId").str,
      formatVersion,
      row("documentType").str,
      None,
      hash
    ).fold(m => throw new IllegalStateException(m), identity)
    val copy = ujson.read(ujson.write(row)).obj
    copy("text") = text
    copy("textHash") = hash
    copy("summaryId") = id
    copy("provenance")("contentHash") = hash
    ujson.Obj.from(copy)

  /** One deployment over `rows` (default: the run's own rows). */
  final class Dep(val rows: Vector[ujson.Obj]):
    private val keys = new KeyLayout(
      StorageSettings("sc-p9-raw", "sc-p9-curated", "sc-p9-artifacts"),
      DeploymentEnvironment.Dev,
      RunScope.Bounded
    )
    private val ledgerLayout =
      new LedgerLayout("sc-p9", DeploymentEnvironment.Dev, RunScope.Bounded)
    private val layout: VectorLayout =
      VectorLayout.checked(VectorBucket, DeploymentEnvironment.Dev, RunScope.Bounded)
        .fold(e => throw new IllegalStateException(e.message), identity)
    private val admin = new InMemoryVectorIndexAdmin(Set(VectorBucket))
    VectorIndexSpec.all(layout, model).foreach(s => admin.adopt(s.toInfo))
    private val vectors =
      new InMemoryVectorStore(layout.allIndexes.toSet, model.dimension, VectorLimits.Default)
    private val dynamo = new InMemoryDynamoStore(
      ledgerLayout.allTables.fold(e => throw new IllegalStateException(e.message), identity).toSet
    )
    val textStore = new InMemoryObjectStore(Buckets)
    val embedder = new DeterministicTextEmbedder(model)
    private val rowSource = new InMemoryGraphRowSource(Map("semantic/summaries" -> rows))

    right(
      new S3RunLoader(
        Phase9Graph.sourceStore,
        textStore,
        keys,
        Some(new S3VectorsSummaryTexts(Phase9Graph.sourceStore, rowSource, RunScope.Bounded))
      ).load(Phase9Graph.outputDir),
      "S3 load of the summary texts"
    )
    private val report = new S3VectorsRunLoader(
      Phase9Graph.sourceStore,
      rowSource,
      layout,
      admin,
      vectors,
      embedder,
      dynamo,
      ledgerLayout,
      new DynamoVectorLoadLedger(dynamo, ledgerLayout, RetryPolicy.NoWait),
      new ObjectStoreSummaryTextCheck(textStore, keys),
      RetryPolicy.NoWait,
      settings = VectorLoadSettings(0)
    ).load(Phase9Graph.outputDir)
    val loaded = right(report.result, "vector load")
    require(loaded.rejectedTotal == 0, s"the vector load rejected ${loaded.rejectedTotal} rows")

    /** The executor (it keeps every query it received). */
    val executor: InMemoryVectorQueryExecutor =
      new InMemoryVectorQueryExecutor(
        vectors,
        new ReadOnlyVectorConnection(
          VectorReaderCredential(
            CredentialRef.parse("arn:aws:iam::000000000000:role/sc-p9-vector-reader").toOption.get
          )
        ),
        model.metric
      )

    private val port: ExecutorVectorQueryPort =
      right(
        VectorQueryBounds.of(50).flatMap(b =>
          ExecutorVectorQueryPort.open(
            executor,
            new DynamoVectorPointerReader(dynamo, ledgerLayout, layout),
            admin,
            layout,
            keys,
            b,
            RetryPolicy.NoWait
          )
        ),
        "open the vector query port"
      )

    /** A second read port over the same stores whose executor is `wrap(executor)`: a test uses it
      * to make the store return what a damaged or stale store would (T-B).
      */
    def openPort(
        wrap: VectorQueryExecutor => VectorQueryExecutor = identity
    ): ExecutorVectorQueryPort =
      right(
        VectorQueryBounds.of(50).flatMap(b =>
          ExecutorVectorQueryPort.open(
            wrap(executor),
            new DynamoVectorPointerReader(dynamo, ledgerLayout, layout),
            admin,
            layout,
            keys,
            b,
            RetryPolicy.NoWait
          )
        ),
        "open a wrapped vector query port"
      )

    /** A semantic agent over `over` (a port of this deployment) whose queries are embedded and
      * pinned with `queryModel`, which need not be the model the run was loaded with.
      */
    def agentOver(
        over: VectorQueryPort,
        queryModel: EmbeddingModelIdentity,
        limits: RuntimeLimits,
        rag: RagBounds = ragBounds(),
        clock: () => Long = () => System.nanoTime()
    ): SemanticContextAgent =
      val bounds = SemanticContextBounds.fromRag(rag).fold(
        ps => throw new IllegalStateException(ps.mkString("; ")),
        identity
      )
      val pinned = PinnedQueryEmbedder.of(new DeterministicTextEmbedder(queryModel), queryModel)
        .fold(m => throw new IllegalStateException(m.message), identity)
      new SemanticContextAgent(
        new SemanticRetriever(pinned, over, new ObjectStoreEmbeddingTextSource(textStore), bounds),
        limits,
        clock
      )

    val runId: String = loaded.runId

    /** The vector session a service opens over this deployment (T1). */
    def session: VectorSession = VectorSession.of(port)

    /** The summary-text source over this deployment's text store. */
    def texts: EmbeddingTextSource = new ObjectStoreEmbeddingTextSource(textStore)

    def agent(
        limits: RuntimeLimits,
        rag: RagBounds = ragBounds(),
        clock: () => Long = () => System.nanoTime()
    ): SemanticContextAgent =
      val bounds = SemanticContextBounds.fromRag(rag).fold(
        ps => throw new IllegalStateException(ps.mkString("; ")),
        identity
      )
      val pinned = PinnedQueryEmbedder.of(embedder, model)
        .fold(m => throw new IllegalStateException(m.message), identity)
      new SemanticContextAgent(
        new SemanticRetriever(pinned, port, new ObjectStoreEmbeddingTextSource(textStore), bounds),
        limits,
        clock
      )

  /** The unchanged run. Loading is the slow part, so it is built once. */
  lazy val standard: Dep = new Dep(Phase9Graph.summaryRows)

  /** A deployment whose rows of `documentType` (for `entity`, or all of that type when `entity` is
    * empty) carry the text `text(row)` instead of Spark's text.
    */
  def tampered(
      documentType: String,
      entity: Option[String],
      text: ujson.Obj => String
  ): Dep =
    new Dep(Phase9Graph.summaryRows.map { r =>
      if r("documentType").str == documentType && entity.forall(_ == r("entityId").str) then
        withText(r, text(r))
      else r
    })

  /** A deployment whose rows are changed by `f` (None leaves a row as Spark wrote it). */
  def tamperedBy(f: ujson.Obj => Option[String]): Dep =
    new Dep(Phase9Graph.summaryRows.map(r => f(r).fold(r)(withText(r, _))))
end Phase9Vectors
