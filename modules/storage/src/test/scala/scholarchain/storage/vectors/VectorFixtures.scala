package scholarchain.storage.vectors

import scholarchain.core.config.{DeploymentEnvironment, StoreSettings}
import scholarchain.core.ids.{ChunkId, CommunityId, ContentHash, PathId}
import scholarchain.core.model.{EmbeddingDistanceMetric, RunScope}
import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.storage.{Fixtures, StorageError}
import scholarchain.storage.Fixtures.SparkRun
import scholarchain.storage.manifest.LoadManifests
import scholarchain.storage.neptune.InMemoryGraphRowSource
import scholarchain.storage.neptune.NeptuneFixtures
import scholarchain.storage.s3.{ObjectRef, SummaryTextCheck}

/** A small, valid Spark `s3vectors` export in memory, shaped like Spark's `semantic/summaries`
  * table and `load-manifests/s3vectors.json` (`RunReport.scala` `S3VectorsManifest`,
  * `Summaries.scala`). IDs are produced with the real core ID functions. All names are fictional.
  */
object VectorFixtures:
  val FormatVersion = "spark-summary-format-v1"
  val GraphPolicy = "graph-test-v1"
  val MetricVersion: String = NeptuneFixtures.MetricVersion
  val VectorBucket = "sc-test-vectors"
  val Window: String = NeptuneFixtures.WindowKey

  private def ok[A](e: Either[String, A]): A = e.fold(m => throw new AssertionError(m), identity)

  val Community: String =
    ok(CommunityId.of(NeptuneFixtures.Window, GraphPolicy, MetricVersion, NeptuneFixtures.R1))
  val Path: String =
    ok(PathId.of(
      NeptuneFixtures.Window,
      GraphPolicy,
      Vector(NeptuneFixtures.R1, NeptuneFixtures.R2)
    ))

  /** A core embedding identity, or an assertion error. */
  def modelOf(
      modelId: String,
      version: String,
      dimension: Int,
      metric: EmbeddingDistanceMetric = EmbeddingDistanceMetric.Cosine
  ): EmbeddingModelIdentity =
    EmbeddingModelIdentity
      .of(modelId, version, dimension, metric)
      .fold(e => throw new AssertionError(e.mkString("; ")), identity)

  val Model: EmbeddingModelIdentity = modelOf("test-embed-model", "v1", 8)

  def layout(
      scope: RunScope = RunScope.Bounded,
      env: DeploymentEnvironment = DeploymentEnvironment.Dev
  ): VectorLayout =
    VectorLayout.checked(VectorBucket, env, scope).fold(
      e => throw new AssertionError(e.message),
      identity
    )

  def storeSettings(bucket: String): StoreSettings =
    StoreSettings("neptune.example", "sc-test", bucket, None)

  def admin(): InMemoryVectorIndexAdmin = new InMemoryVectorIndexAdmin(Set(VectorBucket))

  /** Stands in for Terraform (D-39 item 4): the five indexes of `l` exist, created exactly to
    * [[VectorIndexSpec]], with the claim tags. Nothing in the production code can do this.
    */
  def provision(
      a: InMemoryVectorIndexAdmin,
      l: VectorLayout,
      model: EmbeddingModelIdentity = Model
  ): Unit =
    VectorIndexSpec.all(l, model).foreach(s => a.adopt(s.toInfo))

  /** A text check for tests that are not about summary text: it says every text is present. The
    * real check is [[scholarchain.storage.s3.ObjectStoreSummaryTextCheck]]; production code has no
    * such shortcut (D-40 item 2).
    */
  def assumeTexts(l: VectorLayout): SummaryTextCheck = new SummaryTextCheck:
    def environment: DeploymentEnvironment = l.environment
    def runScope: RunScope = l.runScope
    def verify(summaryId: String, textHash: String): Either[StorageError, Unit] = Right(())
    def textRef(summaryId: String): Either[StorageError, ObjectRef] =
      Right(ObjectRef("sc-test-text", s"summaries/$summaryId.txt"))

  /** The text of a summary and its evidence. */
  final case class Doc(
      documentType: String,
      entityId: String,
      window: Option[String],
      text: String,
      evidence: Vector[String]
  )

  val Docs: Vector[Doc] = Vector(
    Doc(
      "researcher-profile",
      NeptuneFixtures.R1,
      Some(Window),
      "Researcher profile text for the first fictional researcher.",
      Vector(NeptuneFixtures.R1, Community)
    ),
    Doc(
      "community",
      Community,
      Some(Window),
      "Community summary text.",
      Vector(Community, NeptuneFixtures.R1, NeptuneFixtures.R2)
    ),
    Doc(
      "collaboration-path",
      Path,
      Some(Window),
      "Collaboration path text.",
      Vector(Path, NeptuneFixtures.R1)
    ),
    Doc("paper", NeptuneFixtures.W1, None, "Paper summary text.", Vector(NeptuneFixtures.W1)),
    Doc(
      "topic",
      NeptuneFixtures.Topic1,
      None,
      "Topic summary text.",
      Vector(NeptuneFixtures.Topic1)
    )
  )

  /** One table row, with the key computed by core `ChunkId.of` exactly as Spark does. */
  def row(
      d: Doc,
      runId: String,
      snapshot: String = Fixtures.Snapshot,
      sourceVersion: String = "src-digest#all-years",
      metricVersion: String = MetricVersion
  ): ujson.Obj =
    val hash = ContentHash.of(d.text)
    val id = ok(ChunkId.of(d.entityId, FormatVersion, d.documentType, None, hash))
    ujson.Obj(
      "summaryId" -> id,
      "documentType" -> d.documentType,
      "entityId" -> d.entityId,
      "windowKey" -> d.window.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "text" -> d.text,
      "textHash" -> hash,
      "evidenceIds" -> ujson.Arr.from(d.evidence.map(ujson.Str(_))),
      "sourceVersion" -> sourceVersion,
      "metricVersion" -> metricVersion,
      "runId" -> runId,
      "snapshotId" -> snapshot,
      "provenance" -> ujson.Obj(
        "sourceDataset" -> "scholarchain",
        "sourceRecordId" -> d.entityId,
        "snapshot" -> snapshot,
        "runId" -> runId,
        "schemaVersion" -> SummaryColumns.SchemaVersion,
        "policyVersion" -> GraphPolicy,
        "promptVersion" -> ujson.Null,
        "modelVersion" -> ujson.Null,
        "contentHash" -> hash
      )
    )

  def rows(runId: String): Vector[ujson.Obj] = Docs.map(row(_, runId))

  /** A deep copy of a row, so a test can edit it. */
  def copyRow(r: ujson.Obj): ujson.Obj = NeptuneFixtures.copyRow(r)

  /** Spark's `S3VectorsManifest.MetadataRule` and `SnapshotIdRule`, verbatim. */
  val SparkMetadataRule: String =
    "For an existing summaryId, re-embedding may be skipped (when the embedding model and version " +
      "are unchanged) but every overwrittenMetadataColumns value is ALWAYS overwritten; never skip " +
      "a record because its key exists. The key is never recomputed or altered."
  val SparkSnapshotIdRule: String =
    "snapshotId is the run's snapshot label (provenance.snapshot): provenance only, never " +
      "identity or a key; it is overwritten on every load like the other run metadata."

  def tableJson(rowCount: Long): ujson.Obj = ujson.Obj(
    "name" -> "semantic/summaries",
    "path" -> "semantic/summaries",
    "format" -> "parquet",
    "rowCount" -> ujson.Num(rowCount.toDouble),
    "partitionColumns" -> ujson.Arr(),
    "schemaVersion" -> "spark-semantic-summary-v2",
    "role" -> "document",
    "label" -> ujson.Null,
    "idColumn" -> "summaryId",
    "fromColumn" -> ujson.Null,
    "toColumn" -> ujson.Null
  )

  def manifestJson(
      run: SparkRun,
      rowCount: Long,
      scope: String = "bounded",
      status: String = "COMPLETE",
      loadable: Boolean = true
  ): ujson.Obj =
    ujson.Obj(
      "manifestVersion" -> LoadManifests.Version,
      "target" -> "s3vectors",
      "runId" -> run.runId,
      "outputRoot" -> run.outputRoot,
      "tables" -> ujson.Arr(tableJson(rowCount)),
      "runScope" -> scope,
      "runScopeRule" -> Fixtures.SparkRunScopeRule,
      "runStatus" -> status,
      "loadable" -> loadable,
      "completionMarker" -> "_RUN_SUCCESS",
      "requiresCompletionMarker" -> true,
      "loadRule" -> "load only when runStatus is COMPLETE and the completion marker exists in outputRoot",
      "snapshotId" -> Fixtures.Snapshot,
      "snapshotIdRule" -> SparkSnapshotIdRule,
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
      "metadataRule" -> SparkMetadataRule,
      "embeddingModel" -> ujson.Null,
      "note" -> "Embeddings are not computed here."
    )

  /** A Spark run with `s3vectors.json` in its source store, and the table rows. */
  final case class VectorRun(
      run: SparkRun,
      rows: Vector[ujson.Obj],
      source: InMemoryGraphRowSource
  )

  def vectorRun(
      scope: String = "bounded",
      status: String = "COMPLETE",
      loadable: Boolean = true,
      withMarker: Boolean = true,
      edit: SparkRun => Vector[ujson.Obj] => Vector[ujson.Obj] = _ => identity,
      manifestEdit: ujson.Obj => Unit = _ => (),
      rowCountDelta: Long = 0L,
      attempt: Int = 1
  ): VectorRun =
    val run = Fixtures.sparkRun(
      attempt = attempt,
      scope = scope,
      status = status,
      loadable = loadable,
      withMarker = withMarker
    )
    val table = edit(run)(rows(run.runId))
    val m = manifestJson(run, table.size.toLong + rowCountDelta, scope, status, loadable)
    manifestEdit(m)
    Fixtures.write(
      run.store,
      run.key("load-manifests/s3vectors.json"),
      ujson.write(m, indent = 2) + "\n"
    )
    VectorRun(run, table, new InMemoryGraphRowSource(Map("semantic/summaries" -> table)))
