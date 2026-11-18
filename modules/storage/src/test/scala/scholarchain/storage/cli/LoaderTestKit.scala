package scholarchain.storage.cli

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.config.{
  AwsSettings,
  ConfigContract,
  ConfigError,
  ConfigLoader,
  ConfigValues
}
import scholarchain.core.modelcall.{DeterministicTextEmbedder, EmbeddingModelIdentity, TextEmbedder}
import scholarchain.storage.Fixtures
import scholarchain.storage.Fixtures.SparkRun
import scholarchain.storage.StorageError
import scholarchain.storage.aws.BulkStaging
import scholarchain.storage.dynamodb.{
  AttrValue,
  Condition,
  DynamoItem,
  DynamoStore,
  ItemKey,
  SortCondition,
  TableDef
}
import scholarchain.storage.neptune.{
  CredentialRef,
  GraphRowSource,
  GraphTarget,
  InMemoryGraphTarget,
  WriterGraphConnection
}
import scholarchain.storage.s3.{InMemoryObjectStore, ObjectRef}
import scholarchain.storage.vectors.{
  InMemoryVectorStore,
  VectorFixtures,
  VectorIndexAdmin,
  WriterVectorConnection
}

/** Shared pieces of the loader entry-point specs: a configuration from an environment map (through
  * the real core loader), captured output, and fake adapters over the in-memory stores.
  */
object LoaderTestKit:
  val WriterArn = "arn:aws:iam::000000000000:role/sc-test-graph-loader"
  val BulkArn = "arn:aws:iam::000000000000:role/sc-test-bulk-load"

  private val reference: String =
    ConfigLoader.readReference().fold(es => throw new AssertionError(es.mkString), identity)

  private def envVar(key: String): String = ConfigContract.byName(key).envVar

  /** A complete loader environment: every key a loader task gets. */
  val baseEnv: Map[String, String] = Map(
    "environment" -> "dev",
    "run.scope" -> "bounded",
    "aws.region" -> "xx-test-1",
    "aws.account_id" -> "000000000000",
    "storage.raw_bucket" -> Fixtures.RawBucket,
    "storage.curated_bucket" -> Fixtures.CuratedBucket,
    "storage.artifact_bucket" -> Fixtures.ArtifactBucket,
    "stores.vector_bucket" -> VectorFixtures.VectorBucket,
    "stores.dynamodb_table_prefix" -> Fixtures.TablePrefix,
    "stores.neptune_endpoint" -> "neptune.example:8182",
    "stores.neptune_writer_role_arn" -> WriterArn,
    "stores.neptune_bulk_load_role_arn" -> BulkArn,
    "models.embedding_model_id" -> "test-embed-model",
    "models.embedding_model_version" -> "v1",
    "models.embedding_dimension" -> "8",
    "models.embedding_distance_metric" -> "cosine"
  ).map((k, v) => envVar(k) -> v)

  def config(
      without: Set[String] = Set.empty,
      extra: Map[String, String] = Map.empty
  ): Either[Vector[ConfigError], ConfigValues] =
    val env = baseEnv -- without.map(envVar) ++ extra.map((k, v) => envVar(k) -> v)
    ConfigLoader.load(env, reference, None)

  /** Captured stdout and stderr of a run. */
  final class Capture:
    private val o = new ByteArrayOutputStream
    private val e = new ByteArrayOutputStream
    val out: LoaderOut =
      new LoaderOut(new PrintStream(o, true, UTF_8), new PrintStream(e, true, UTF_8))
    def stdout: String = new String(o.toByteArray, UTF_8)
    def stderr: String = new String(e.toByteArray, UTF_8)
    def all: String = stdout + stderr

  /** An object store holding the target buckets and a copy of every given Spark run. */
  def combinedStore(runs: SparkRun*): InMemoryObjectStore =
    val all = new InMemoryObjectStore(
      Set(Fixtures.RawBucket, Fixtures.CuratedBucket, Fixtures.ArtifactBucket, Fixtures.SparkBucket)
    )
    runs.foreach { r =>
      r.store.keys(Fixtures.SparkBucket).foreach { k =>
        val ref = ObjectRef(Fixtures.SparkBucket, k)
        val obj = r.store.get(ref, Long.MaxValue).toOption.flatten.get
        all.putIfAbsent(ref, obj.bytes, obj.head.contentType, Map.empty).toOption.get
      }
    }
    all

  /** A DynamoDB store whose writes fail permanently (reads work). */
  final class WriteFailingDynamo(inner: DynamoStore) extends DynamoStore:
    def limits = inner.limits
    def put(t: TableDef, item: DynamoItem, c: Condition) =
      Left(StorageError.IntegrityFailure("injected ledger write fault"))
    def get(t: TableDef, k: ItemKey) = inner.get(t, k)
    def update(t: TableDef, k: ItemKey, set: Map[String, AttrValue], c: Condition) =
      Left(StorageError.IntegrityFailure("injected ledger write fault"))
    def query(
        t: TableDef,
        p: String,
        s: Option[SortCondition],
        n: Int,
        after: Option[ItemKey]
    ) = inner.query(t, p, s, n, after)

  /** A graph target whose pointer advance always finds that another load moved the pointer. */
  final class StaleOnAdvance(inner: GraphTarget) extends GraphTarget:
    def limits = inner.limits
    def recordedScope = inner.recordedScope
    def claimScope(s: scholarchain.storage.neptune.GraphScope) = inner.claimScope(s)
    def inventory = inner.inventory
    def upsert(
        s: scholarchain.storage.neptune.GraphScope,
        b: scholarchain.storage.neptune.GraphWriteBatch
    ) =
      inner.upsert(s, b)
    def currentPointer = inner.currentPointer
    def advancePointer(
        s: scholarchain.storage.neptune.GraphScope,
        expected: Option[scholarchain.storage.neptune.RunPointer],
        next: scholarchain.storage.neptune.RunPointer
    ) = Left(StorageError.StaleState("neptune graph pointer", "generation 0", "generation 1"))

  /** Fake adapters over in-memory stores. Counts what was built and what the graph target was
    * given.
    */
  final class FakeAdapters(
      val objectStore: InMemoryObjectStore,
      val dynamoStore: DynamoStore = Fixtures.ledgerStore(),
      val graphTarget: InMemoryGraphTarget = new InMemoryGraphTarget(),
      val graphOverride: Option[GraphTarget] = None,
      val rows: Either[String, GraphRowSource] = Left("no table reader in this test"),
      val vectorStore: Option[(InMemoryVectorStore, VectorIndexAdmin)] = None,
      val model: Option[DeterministicTextEmbedder] = None,
      val objectsProblem: Option[Vector[String]] = None,
      val queueParts: Option[WorkQueueParts] = None
  ) extends LoaderAdapters:
    var built = 0
    var closed = 0
    var bulkRole: Option[CredentialRef] = None
    var staging: Option[BulkStaging] = None
    var graphConnection: Option[WriterGraphConnection] = None

    def objects(aws: AwsSettings, t: Int) =
      built += 1
      objectsProblem.toLeft(objectStore)
    def dynamo(aws: AwsSettings, t: Int) =
      built += 1
      Right(dynamoStore)
    def graph(
        aws: AwsSettings,
        connection: WriterGraphConnection,
        s: BulkStaging,
        bulk: CredentialRef,
        t: Int
    ) =
      built += 1
      bulkRole = Some(bulk)
      staging = Some(s)
      graphConnection = Some(connection)
      Right(graphOverride.getOrElse(graphTarget))
    def vectors(aws: AwsSettings, c: WriterVectorConnection, t: Int) =
      built += 1
      vectorStore
        .map((s, a) => VectorWriteParts(s, a))
        .toRight(Vector("no vector store in this test"))
    def embedder(
        aws: AwsSettings,
        m: EmbeddingModelIdentity,
        t: Int
    ): Either[Vector[String], TextEmbedder] =
      built += 1
      model.toRight(Vector("no embedder in this test"))
    var queueSpec: Option[WorkQueueSpec] = None
    override def workQueue(aws: AwsSettings, spec: WorkQueueSpec, t: Int) =
      built += 1
      queueSpec = Some(spec)
      queueParts.toRight(Vector("no work queue in this test"))
    def tableReader() = rows
    def close(): Unit = closed += 1
