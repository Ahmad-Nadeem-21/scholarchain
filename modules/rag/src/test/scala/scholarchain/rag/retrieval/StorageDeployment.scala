package scholarchain.rag.retrieval

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.config.{DeploymentEnvironment, StorageSettings, VectorLoadSettings}
import scholarchain.core.ids.{ChunkId, ContentHash, InputKind, InputSnapshot, RunId}
import scholarchain.core.model.{RunInput, RunManifest, RunScope, SchemaVersions, SourceType}
import scholarchain.core.modelcall.{EmbeddingModelIdentity, TextEmbedder}
import scholarchain.rag.TestSupport
import scholarchain.rag.embedding.HashingTextEmbedder
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{InMemoryDynamoStore, LedgerLayout, RetryPolicy}
import scholarchain.storage.manifest.LoadManifests
import scholarchain.storage.neptune.{CredentialRef, InMemoryGraphRowSource}
import scholarchain.storage.s3.{
  InMemoryObjectStore,
  KeyLayout,
  ListPage,
  ObjectHead,
  ObjectRef,
  ObjectStore,
  ObjectStoreLimits,
  ObjectStoreSummaryTextCheck,
  PutOutcome,
  StoredObject,
  SummaryText,
  SummaryTextBatch,
  SummaryTextWriter
}
import scholarchain.storage.vectors.*

/** One document of the corpus as the Spark `semantic/summaries` table carries it. */
final case class CorpusDoc(
    id: String,
    documentType: String,
    entityId: String,
    window: Option[String],
    text: String,
    evidence: Vector[String]
)

/** The smoke corpus (13 documents) as a Spark export, in rag's test scope. */
object SmokeExport:
  val Window = "2020-2021"

  /** Topics the profiles reference (for the topicIds filter). */
  val TopicsOf: Map[String, Vector[String]] = Map(
    "ml-a" -> Vector("openalex:T10", "openalex:T11"),
    "ml-b" -> Vector("openalex:T10", "openalex:T12"),
    "ml-c" -> Vector("openalex:T12"),
    "db-a" -> Vector("openalex:T20"),
    "db-b" -> Vector("openalex:T20", "openalex:T21"),
    "sys-a" -> Vector("openalex:T30")
  )

  private val TopicEntity =
    Map("topic-dl" -> "openalex:T10", "topic-qo" -> "openalex:T20", "topic-ds" -> "openalex:T30")

  val docs: Vector[CorpusDoc] = SmokeCorpus.documents.map { (id, t, text) =>
    t.wire match
      case "researcher-profile" =>
        val e = s"scr:v2:$id"
        CorpusDoc(id, t.wire, e, Some(Window), text, e +: TopicsOf.getOrElse(id, Vector.empty))
      case "community" =>
        CorpusDoc(
          id,
          t.wire,
          s"com:v1:${id.stripPrefix("comm-")}",
          Some(Window),
          text,
          Vector(s"com:v1:${id.stripPrefix("comm-")}")
        )
      case _ =>
        val e = TopicEntity(id)
        CorpusDoc(id, t.wire, e, None, text, Vector(e))
  }

  def summaryId(d: CorpusDoc): String =
    ChunkId.of(d.entityId, Deployment.FormatVersion, d.documentType, None, ContentHash.of(d.text))
      .fold(m => throw new AssertionError(m), identity)

  val byEntity: Map[String, String] = docs.map(d => summaryId(d) -> d.id).toMap

/** One in-memory deployment, built only from storage's ports and in-process fakes: the S3 text
  * objects (the real summary text writer), the real vector loader (embedding with `embedder`, so
  * stored vectors and query vectors share the model), the read-only query port over the same store.
  */
final class Deployment(
    val model: EmbeddingModelIdentity = TestSupport.model(),
    val docs: Vector[CorpusDoc] = SmokeExport.docs
):
  import Deployment.*

  val embedder: TextEmbedder = new HashingTextEmbedder(model)
  val layout: VectorLayout =
    VectorLayout.checked(VectorBucket, DeploymentEnvironment.Dev, RunScope.Bounded)
      .fold(e => throw new AssertionError(e.message), identity)
  val keys: KeyLayout = new KeyLayout(
    StorageSettings("sc-test-raw", "sc-test-curated", "sc-test-artifacts"),
    DeploymentEnvironment.Dev,
    RunScope.Bounded
  )
  val ledgerLayout: LedgerLayout =
    new LedgerLayout("sc-test", DeploymentEnvironment.Dev, RunScope.Bounded)
  val admin: InMemoryVectorIndexAdmin = new InMemoryVectorIndexAdmin(Set(VectorBucket))
  VectorIndexSpec.all(layout, model).foreach(s => admin.adopt(s.toInfo))
  val vectors: InMemoryVectorStore =
    new InMemoryVectorStore(layout.allIndexes.toSet, model.dimension)
  val dynamo: InMemoryDynamoStore = new InMemoryDynamoStore(
    ledgerLayout.allTables.fold(e => throw new AssertionError(e.message), identity).toSet
  )
  val textStore: InMemoryObjectStore =
    new InMemoryObjectStore(Set("sc-test-raw", "sc-test-curated", "sc-test-artifacts"))

  private val manifest: RunManifest = RunManifest(
    manifestVersion = SchemaVersions.RunManifest,
    stage = "spark-analytics",
    codeVersion = "0000000000000000000000000000000000000000",
    configDigest = ContentHash.of("synthetic configuration"),
    policyVersion = Some("graph-test-v1"),
    inputs = InputKind.values.toVector.map(k =>
      RunInput(
        SourceType.Dblp,
        InputSnapshot.render(Snapshot, k),
        "s3://sc-test-curated/curated/sample.parquet",
        ContentHash.of("synthetic input")
      )
    ),
    attempt = 1
  )
  val runId: String = RunId.of(manifest)
  private val outputRoot = s"s3://$SparkBucket/outputs/run=${runId.replace(':', '_')}"

  private val rows: Vector[ujson.Obj] = docs.map { d =>
    val hash = ContentHash.of(d.text)
    ujson.Obj(
      "summaryId" -> SmokeExport.summaryId(d),
      "documentType" -> d.documentType,
      "entityId" -> d.entityId,
      "windowKey" -> d.window.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "text" -> d.text,
      "textHash" -> hash,
      "evidenceIds" -> ujson.Arr.from(d.evidence.map(ujson.Str(_))),
      "sourceVersion" -> "src-digest#all-years",
      "metricVersion" -> "metrics-test-v1",
      "runId" -> runId,
      "snapshotId" -> Snapshot,
      "provenance" -> ujson.Obj(
        "sourceDataset" -> "scholarchain",
        "sourceRecordId" -> d.entityId,
        "snapshot" -> Snapshot,
        "runId" -> runId,
        "schemaVersion" -> SummaryColumns.SchemaVersion,
        "policyVersion" -> "graph-test-v1",
        "promptVersion" -> ujson.Null,
        "modelVersion" -> ujson.Null,
        "contentHash" -> hash
      )
    )
  }

  private val source = new InMemoryObjectStore(Set(SparkBucket))
  private val rowSource = new InMemoryGraphRowSource(Map("semantic/summaries" -> rows))

  private def put(key: String, text: String): Unit =
    source.putIfAbsent(
      ObjectRef(SparkBucket, s"outputs/run=${runId.replace(':', '_')}/$key"),
      text.getBytes(UTF_8),
      "application/json",
      Map.empty
    ) match
      case Right(_) => ()
      case Left(e) => throw new AssertionError(e.message)

  put("load-manifests/s3vectors.json", ujson.write(manifestJson, indent = 2) + "\n")
  put("_RUN_SUCCESS", "")

  private def manifestJson: ujson.Obj =
    ujson.Obj(
      "manifestVersion" -> LoadManifests.Version,
      "target" -> "s3vectors",
      "runId" -> runId,
      "outputRoot" -> outputRoot,
      "tables" -> ujson.Arr(
        ujson.Obj(
          "name" -> "semantic/summaries",
          "path" -> "semantic/summaries",
          "format" -> "parquet",
          "rowCount" -> ujson.Num(rows.size.toDouble),
          "partitionColumns" -> ujson.Arr(),
          "schemaVersion" -> "spark-semantic-summary-v2",
          "role" -> "document",
          "label" -> ujson.Null,
          "idColumn" -> "summaryId",
          "fromColumn" -> ujson.Null,
          "toColumn" -> ujson.Null
        )
      ),
      "runScope" -> "bounded",
      "runScopeRule" -> RunScopeRule,
      "runStatus" -> "COMPLETE",
      "loadable" -> true,
      "completionMarker" -> "_RUN_SUCCESS",
      "requiresCompletionMarker" -> true,
      "loadRule" -> "load only when runStatus is COMPLETE and the completion marker exists in outputRoot",
      "snapshotId" -> Snapshot,
      "snapshotIdRule" -> SnapshotIdRule,
      "keyColumn" -> "summaryId",
      "keyFormula" -> S3VectorsManifestReader.KeyFormula,
      "summaryFormatVersion" -> FormatVersion,
      "textColumn" -> "text",
      "textHashColumn" -> "textHash",
      "metadataColumns" -> ujson.Arr.from(
        (S3VectorsManifestReader.KeyBoundColumns ++ S3VectorsManifestReader.KnownOverwrittenColumns)
          .map(ujson.Str(_))
      ),
      "keyBoundMetadataColumns" ->
        ujson.Arr.from(S3VectorsManifestReader.KeyBoundColumns.map(ujson.Str(_))),
      "overwrittenMetadataColumns" ->
        ujson.Arr.from(S3VectorsManifestReader.KnownOverwrittenColumns.map(ujson.Str(_))),
      "metadataRule" -> MetadataRule,
      "embeddingModel" -> ujson.Null,
      "note" -> "Embeddings are not computed here."
    )

  /** The S3 text objects, written by storage's summary text writer. */
  def writeTexts(): Either[StorageError, Unit] =
    val writer = new SummaryTextWriter(textStore, keys)
    for
      plan <- writer.plan(
        SummaryTextBatch(
          s"$outputRoot/semantic/summaries",
          "spark-semantic-summary-v2",
          docs.map(d => SummaryText(SmokeExport.summaryId(d), d.text, ContentHash.of(d.text)))
        ),
        runId,
        Snapshot
      )
      _ <- writer.write(plan)
    yield ()

  /** Text objects, then the vector load (the real loader, the shared embedder). */
  def loadAll(): VectorLoadReport =
    writeTexts().fold(e => throw new AssertionError(e.message), identity)
    val ledger = new DynamoVectorLoadLedger(dynamo, ledgerLayout, RetryPolicy.NoWait)
    val loader = new S3VectorsRunLoader(
      source,
      rowSource,
      layout,
      admin,
      vectors,
      embedder,
      dynamo,
      ledgerLayout,
      ledger,
      new ObjectStoreSummaryTextCheck(textStore, keys),
      RetryPolicy.NoWait,
      settings = VectorLoadSettings(0)
    )
    loader.load(outputRoot).result.fold(e => throw new AssertionError(e.message), identity)

  val readOnly: ReadOnlyVectorConnection = new ReadOnlyVectorConnection(
    VectorReaderCredential(
      CredentialRef.parse("arn:aws:iam::123456789012:role/read").fold(
        e => throw new AssertionError(e.message),
        identity
      )
    )
  )
  val executor: InMemoryVectorQueryExecutor =
    new InMemoryVectorQueryExecutor(vectors, readOnly, model.metric)

  def openPort(
      queryBound: Int = 50
  ): Either[StorageError, ExecutorVectorQueryPort] =
    for
      bounds <- VectorQueryBounds.of(queryBound)
      port <- ExecutorVectorQueryPort.open(
        executor,
        new DynamoVectorPointerReader(dynamo, ledgerLayout, layout),
        admin,
        layout,
        keys,
        bounds,
        RetryPolicy.NoWait
      )
    yield port

  def indexOf(documentType: String): VectorIndexRef =
    layout.indexRef(
      VectorIndexType.forDocumentType(documentType).fold(
        e => throw new AssertionError(e.message),
        identity
      )
    )

object Deployment:
  val FormatVersion = "spark-summary-format-v1"
  val VectorBucket = "sc-test-vectors"
  val SparkBucket = "sc-test-spark-out"
  val Snapshot = "2024-06-01"

  // Spark's text, verbatim (the storage reader compares these)
  val RunScopeRule: String =
    "Refuse this run unless its runScope equals the runScope recorded on the target (Neptune " +
      "graph, DynamoDB tables, S3 Vectors index, S3 load target); bounded and full runs never " +
      "share a target. runScope is never part of any stable entity, edge, chunk or summary ID " +
      "or key; it IS part of the run ID (via configDigest), and therefore of run-scoped keys " +
      "such as DynamoDB {runId} and output/checkpoint paths."
  val MetadataRule: String =
    "For an existing summaryId, re-embedding may be skipped (when the embedding model and version " +
      "are unchanged) but every overwrittenMetadataColumns value is ALWAYS overwritten; never skip " +
      "a record because its key exists. The key is never recomputed or altered."
  val SnapshotIdRule: String =
    "snapshotId is the run's snapshot label (provenance.snapshot): provenance only, never " +
      "identity or a key; it is overwritten on every load like the other run metadata."

/** An ordinary-S3 store whose reads of some references return other text than was stored, to model
  * a tampered or replaced object. The head (and its stored hash) are the original's.
  */
final class TamperingStore(inner: ObjectStore, tampered: Map[ObjectRef, String])
    extends ObjectStore:
  def limits: ObjectStoreLimits = inner.limits
  def putIfAbsent(
      ref: ObjectRef,
      bytes: Array[Byte],
      contentType: String,
      userMetadata: Map[String, String]
  ): Either[StorageError, PutOutcome] = inner.putIfAbsent(ref, bytes, contentType, userMetadata)
  def head(ref: ObjectRef): Either[StorageError, Option[ObjectHead]] = inner.head(ref)
  def get(ref: ObjectRef, maxBytes: Long): Either[StorageError, Option[StoredObject]] =
    inner.get(ref, maxBytes).map(_.map(o =>
      tampered.get(ref).fold(o)(t => StoredObject(o.head, t.getBytes(UTF_8)))
    ))
  def list(
      bucket: String,
      prefix: String,
      continuation: Option[String],
      pageSize: Int
  ): Either[StorageError, ListPage] = inner.list(bucket, prefix, continuation, pageSize)
