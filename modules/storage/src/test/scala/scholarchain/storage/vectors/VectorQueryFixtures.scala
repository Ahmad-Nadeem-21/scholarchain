package scholarchain.storage.vectors

import scholarchain.core.config.VectorLoadSettings
import scholarchain.core.modelcall.{DeterministicTextEmbedder, EmbeddingModelIdentity}
import scholarchain.storage.{Fixtures, StorageError}
import scholarchain.storage.dynamodb.{InMemoryDynamoStore, LedgerLayout, RetryPolicy}
import scholarchain.storage.neptune.CredentialRef
import scholarchain.storage.s3.{
  InMemoryObjectStore,
  KeyLayout,
  ObjectStoreSummaryTextCheck,
  S3LoadReport,
  S3RunLoader,
  SummaryTextCheck
}
import scholarchain.storage.vectors.VectorFixtures.*

/** One in-memory vector deployment for the query-side tests: Terraform's five indexes (stood in for
  * by `provision`), the vector store, the DynamoDB fake, a loader to put runs in, and a read-only
  * executor over the same store. Nothing here reaches AWS or a model.
  */
final class Deployment(
    val l: VectorLayout = layout(),
    val model: EmbeddingModelIdentity = Model,
    provisioned: Boolean = true,
    limits: VectorLimits = VectorLimits.Default
):
  val admin: InMemoryVectorIndexAdmin = VectorFixtures.admin()
  if provisioned then provision(admin, l, model)
  val keys: KeyLayout = Fixtures.layout(l.runScope, l.environment)
  val ledgerLayout: LedgerLayout = Fixtures.ledgerLayout(l.runScope, l.environment)
  val vectors = new InMemoryVectorStore(l.allIndexes.toSet, model.dimension, limits)
  val dynamo: InMemoryDynamoStore = Fixtures.ledgerStore()
  val embedder = new DeterministicTextEmbedder(model)
  val ledger = new DynamoVectorLoadLedger(dynamo, ledgerLayout, RetryPolicy.NoWait)

  /** The ordinary-S3 target of the S3 load (D-40 item 2) and the real text check over it. */
  val textStore: InMemoryObjectStore = Fixtures.targetStore()
  val realTexts: SummaryTextCheck = new ObjectStoreSummaryTextCheck(textStore, keys)

  /** The S3 load of `v` with its summary-text writer, as in production: the S3 run loader over the
    * run's source store, driving the vector run's `semantic/summaries` rows.
    */
  def s3Loader(v: VectorFixtures.VectorRun): S3RunLoader =
    new S3RunLoader(
      v.run.store,
      textStore,
      keys,
      Some(new S3VectorsSummaryTexts(v.run.store, v.source, l.runScope))
    )

  def loadTexts(v: VectorFixtures.VectorRun): Either[StorageError, S3LoadReport] =
    s3Loader(v).load(v.run.outputRoot)

  /** A loader whose text check is `texts`: by default every text is assumed present (tests that are
    * not about text); pass [[realTexts]] to check the S3 objects.
    */
  def loader(
      v: VectorFixtures.VectorRun,
      texts: SummaryTextCheck = assumeTexts(l),
      settings: VectorLoadSettings = VectorLoadSettings(0)
  ): S3VectorsRunLoader =
    new S3VectorsRunLoader(
      v.run.store,
      v.source,
      l,
      admin,
      vectors,
      embedder,
      dynamo,
      ledgerLayout,
      ledger,
      texts,
      RetryPolicy.NoWait,
      settings = settings
    )

  def load(v: VectorFixtures.VectorRun): VectorLoadAttempt = loader(v).load(v.run.outputRoot)

  def loadOk(v: VectorFixtures.VectorRun): VectorLoadReport =
    load(v).result.fold(e => throw new AssertionError(e.message), identity)

  val readOnly: ReadOnlyVectorConnection =
    new ReadOnlyVectorConnection(
      VectorReaderCredential(
        CredentialRef.parse("arn:aws:iam::123456789012:role/read").toOption.get
      )
    )

  val executor = new InMemoryVectorQueryExecutor(vectors, readOnly, DistanceMetric.of(model.metric))

  def pointers: DynamoVectorPointerReader = new DynamoVectorPointerReader(dynamo, ledgerLayout, l)

  val bounds: VectorQueryBounds = VectorQueryBounds.of(50).toOption.get

  def open(
      executorUsed: VectorQueryExecutor = executor,
      pointerReader: VectorPointerReader = pointers,
      adminUsed: VectorIndexAdmin = admin,
      layoutUsed: VectorLayout = l,
      keysUsed: KeyLayout = keys,
      boundsUsed: VectorQueryBounds = bounds,
      policy: RetryPolicy = RetryPolicy.NoWait
  ): Either[StorageError, ExecutorVectorQueryPort] =
    ExecutorVectorQueryPort.open(
      executorUsed,
      pointerReader,
      adminUsed,
      layoutUsed,
      keysUsed,
      boundsUsed,
      policy
    )

  /** The embedding of a text under this deployment's model: what a question about it would be. */
  def vectorOf(text: String): Vector[Float] =
    DeterministicTextEmbedder.vectorFor(model, text, model.dimension)
