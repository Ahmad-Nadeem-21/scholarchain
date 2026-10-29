package scholarchain.storage.vectors

import scholarchain.core.config.{DeploymentEnvironment, StoreSettings}
import scholarchain.core.model.RunScope
import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectStoreRules

/** The S3 Vectors service limits this module enforces, in one place. The numbers are the documented
  * ones, read from the AWS documentation on 2026-10-28:
  *
  *   - Limitations and restrictions:
  *     https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-limitations.html
  *   - Vector index (naming, dimension, distance metric, non-filterable keys):
  *     https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-indexes.html
  *   - Vector bucket naming:
  *     https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-buckets-naming.html
  *   - Vectors (key length, metadata value types):
  *     https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-vectors.html
  *   - Metadata filtering (filterable and non-filterable metadata, filter constraints):
  *     https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-metadata-filtering.html
  *
  * The documentation does not say how the filterable-metadata size is counted. This module counts
  * the UTF-8 bytes of the compact JSON of the filterable object (keys, values, quotes, commas),
  * which is at least as large as the raw key and value bytes, so a record accepted here is within
  * the limit under any reasonable counting rule.
  *
  * @param maxFilterableMetadataBytes
  *   filterable metadata per vector: up to 2 KB
  * @param maxTotalMetadataBytes
  *   total metadata per vector (filterable and non-filterable): up to 40 KB
  * @param maxMetadataKeys
  *   total metadata keys per vector: up to 50
  * @param maxNonFilterableKeys
  *   non-filterable metadata keys per vector index: up to 10
  * @param maxPutBatch
  *   vectors per PutVectors call: up to 500
  * @param maxDeleteBatch
  *   vectors per DeleteVectors call: up to 500
  * @param maxGetBatch
  *   vectors per GetVectors call: up to 100
  * @param maxTopK
  *   top-K results per QueryVectors request: up to 10,000
  * @param maxFilterConstraints
  *   filter constraints per QueryVectors request on an ENHANCED index: up to 100
  * @param maxQueryPage
  *   results per page in a QueryVectors response: up to 100 (a real adapter pages through a larger
  *   top-K; the port does not expose pages)
  * @param maxRequestPayloadBytes
  *   request payload size: up to 20 MiB
  * @param maxDimension
  *   dimension per vector: 1 to 4,096
  * @param maxVectorKeyChars
  *   vector key length: up to 1,024 characters
  */
final case class VectorLimits(
    maxFilterableMetadataBytes: Int,
    maxTotalMetadataBytes: Int,
    maxMetadataKeys: Int,
    maxNonFilterableKeys: Int,
    maxPutBatch: Int,
    maxDeleteBatch: Int,
    maxGetBatch: Int,
    maxTopK: Int,
    maxFilterConstraints: Int,
    maxQueryPage: Int,
    maxRequestPayloadBytes: Long,
    maxDimension: Int,
    maxVectorKeyChars: Int
)

object VectorLimits:
  val Default: VectorLimits = VectorLimits(
    maxFilterableMetadataBytes = 2 * 1024,
    maxTotalMetadataBytes = 40 * 1024,
    maxMetadataKeys = 50,
    maxNonFilterableKeys = 10,
    maxPutBatch = 500,
    maxDeleteBatch = 500,
    maxGetBatch = 100,
    maxTopK = 10000,
    maxFilterConstraints = 100,
    maxQueryPage = 100,
    maxRequestPayloadBytes = 20L * 1024 * 1024,
    maxDimension = 4096,
    maxVectorKeyChars = 1024
  )

/** The distance metric of an index. S3 Vectors offers exactly these two, and the choice is
  * immutable once the index exists. The wire form is what the claim and the tests use.
  */
enum DistanceMetric(val wire: String):
  case Cosine extends DistanceMetric("cosine")
  case Euclidean extends DistanceMetric("euclidean")

object DistanceMetric:
  /** The storage metric for a configured one, matched by wire value (never by position). The two
    * enums are separate types on purpose (core must not know S3 Vectors); a metric core adds that
    * storage does not support is `InvalidArgument`, not a default.
    */
  def fromCore(
      metric: scholarchain.core.model.EmbeddingDistanceMetric
  ): Either[StorageError, DistanceMetric] =
    if metric == null then Left(StorageError.InvalidArgument("distance metric is missing"))
    else
      DistanceMetric.values.find(_.wire == metric.wire).toRight(
        StorageError.InvalidArgument(
          s"distance metric ${ObjectStoreRules.show(metric.wire)} is not supported by S3 Vectors"
        )
      )

/** The embedding model an index is built for: model ID, model version and output dimension, plus
  * the distance metric the model recommends. All four come from the deployment (the model is chosen
  * by rag-engineer; nothing here is hardcoded and no model is called). The dimension and the metric
  * are immutable index properties; the model ID and version are stored with every vector (law 3)
  * and decide whether a stored embedding may be reused.
  *
  * Build one from deployment configuration with [[EmbeddingModelIdentity.fromSettings]] (core
  * `Settings.embedding`, D-39 Q1); tests may construct one directly with `of`. Either way the
  * storage checks below (token shape, dimension within the service limit) apply.
  */
final case class EmbeddingModelIdentity private (
    modelId: String,
    modelVersion: String,
    dimension: Int,
    metric: DistanceMetric
):
  /** A short, unambiguous text for logs and ledger records. */
  def fingerprint: String = s"$modelId@$modelVersion/$dimension/${metric.wire}"

object EmbeddingModelIdentity:
  /** Model IDs such as `amazon.titan-embed-text-v2:0` and versions such as `2` or `2024-05`. */
  private val Token = "^[A-Za-z0-9][A-Za-z0-9._:/@-]{0,127}$".r

  /** The identity of the model the deployment is configured for: core's four values, with the
    * metric mapped by wire value, then the stricter storage checks of [[of]].
    */
  def fromSettings(
      settings: scholarchain.core.config.EmbeddingModelSettings,
      limits: VectorLimits = VectorLimits.Default
  ): Either[StorageError, EmbeddingModelIdentity] =
    if settings == null then
      Left(StorageError.InvalidArgument("embedding model settings are missing"))
    else
      DistanceMetric.fromCore(settings.distanceMetric).flatMap(metric =>
        of(settings.modelId, settings.modelVersion, settings.dimension, metric, limits)
      )

  def of(
      modelId: String,
      modelVersion: String,
      dimension: Int,
      metric: DistanceMetric,
      limits: VectorLimits = VectorLimits.Default
  ): Either[StorageError, EmbeddingModelIdentity] =
    val problems =
      (if modelId == null || !Token.matches(modelId) then
         Vector(s"model ID ${ObjectStoreRules.show(modelId)} is not 1 to 128 allowed characters")
       else Vector.empty) ++
        (if modelVersion == null || !Token.matches(modelVersion) then
           Vector(
             s"model version ${ObjectStoreRules.show(modelVersion)} is not 1 to 128 allowed characters"
           )
         else Vector.empty) ++
        (if dimension < 1 || dimension > limits.maxDimension then
           Vector(s"dimension $dimension is outside 1..${limits.maxDimension}")
         else Vector.empty)
    if problems.isEmpty then
      Right(new EmbeddingModelIdentity(modelId, modelVersion, dimension, metric))
    else Left(StorageError.Invalid("embedding model identity", problems))

/** The five vector indexes and the Spark document type each one holds. The wire names are the Phase
  * 7 index names (`prompt.md` Step 2 section 4); each is instantiated per (environment, run scope)
  * by [[VectorLayout]].
  *
  * The mapping from document type to index is closed: a document type that is not listed here is
  * refused ([[VectorIndexType.forDocumentType]]); nothing is routed by a default.
  *
  * `topic-institution-summary-v1` holds the Spark `topic` documents only. Spark emits no
  * institution summaries (`Summaries.scala` builds researcher-profile, community,
  * collaboration-path, paper and topic documents), so none is invented here.
  */
enum VectorIndexType(val wire: String, val documentType: String):
  case ResearcherProfile extends VectorIndexType("researcher-profile-v1", "researcher-profile")
  case CollaborationCommunity extends VectorIndexType("collaboration-community-v1", "community")
  case PaperAbstract extends VectorIndexType("paper-abstract-v1", "paper")
  case CollaborationPath extends VectorIndexType("collaboration-path-v1", "collaboration-path")
  case TopicInstitutionSummary extends VectorIndexType("topic-institution-summary-v1", "topic")

object VectorIndexType:
  /** Document types whose summaries state a window (`windowKey` is non-null); the others (paper,
    * topic) have a null `windowKey`.
    */
  def isWindowed(t: VectorIndexType): Boolean = t match
    case ResearcherProfile | CollaborationCommunity | CollaborationPath => true
    case PaperAbstract | TopicInstitutionSummary => false

  def forDocumentType(documentType: String): Either[StorageError, VectorIndexType] =
    VectorIndexType.values.find(_.documentType == documentType).toRight(
      StorageError.InvalidArgument(
        s"unknown summary document type ${ObjectStoreRules.show(documentType)}"
      )
    )

/** Naming rules of the service, checked at construction time so a bad name never reaches a store
  * call (D-18 item 3, for S3 Vectors).
  *
  *   - vector bucket: 3 to 63 characters, lowercase letters, digits and hyphens, beginning and
  *     ending with a letter or digit;
  *   - vector index: 3 to 63 characters, lowercase letters, digits, hyphens and dots, beginning and
  *     ending with a letter or digit, unique within the bucket.
  */
object VectorNaming:
  private val BucketName = "^[a-z0-9][a-z0-9-]{1,61}[a-z0-9]$".r
  private val IndexName = "^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$".r

  def checkBucket(name: String): Either[StorageError, String] =
    if name != null && BucketName.matches(name) then Right(name)
    else
      Left(
        StorageError.InvalidArgument(
          s"vector bucket name ${ObjectStoreRules.show(name)} must be 3 to 63 characters of " +
            "a-z, 0-9 and hyphen, beginning and ending with a letter or digit"
        )
      )

  def checkIndex(name: String): Either[StorageError, String] =
    if name != null && IndexName.matches(name) then Right(name)
    else
      Left(
        StorageError.InvalidArgument(
          s"vector index name ${ObjectStoreRules.show(name)} must be 3 to 63 characters of " +
            "a-z, 0-9, hyphen and dot, beginning and ending with a letter or digit"
        )
      )

/** One vector index: its bucket and name. */
final case class VectorIndexRef(bucket: String, name: String):
  def show: String = s"$bucket/$name"

/** Where the vectors of one deployment live. The vector bucket comes from core configuration
  * (`stores.vector_bucket`); an index name is `<index type>-<env>-<scope>` (for example
  * `researcher-profile-v1-dev-bounded`). Bounded and full runs therefore use different indexes
  * (D-03 item 3, D-05), and each index also records its own (environment, run scope) in a claim
  * ([[VectorIndexGuard]]), so a mis-pointed bucket or a hand-made index is caught too.
  *
  * The environment is the loader's deployment environment. It never comes from a Spark manifest.
  *
  * Use [[VectorLayout.checked]] or [[VectorLayout.from]]: they validate the bucket and all five
  * composed index names against the service naming rules.
  *
  * Place for the shared run pointer (S4c, stale serving, D-39 item 1): ONE current-run pointer
  * covers all five indexes of the (environment, run scope). It is stored in the DynamoDB RunLedger
  * table of the same (environment, run scope) under the sort key [[VectorLayout.pointerSortKey]]
  * (the same pattern as the Neptune pointer, D-32 and D-34). Until a deletion plan is approved old
  * vectors stay in the index, so a reader must serve only vectors whose `runId` equals the
  * pointer's run ID (`runId` is a filterable metadata field).
  */
final class VectorLayout private (
    val bucket: String,
    val environment: DeploymentEnvironment,
    val runScope: RunScope
):
  /** `<index type>-<env>-<scope>`. */
  def indexName(t: VectorIndexType): String =
    s"${t.wire}-${environment.wire}-${runScope.wire}"

  def indexRef(t: VectorIndexType): VectorIndexRef = VectorIndexRef(bucket, indexName(t))

  def allIndexes: Vector[VectorIndexRef] = VectorIndexType.values.toVector.map(indexRef)

  /** The claim an index of this deployment must carry. */
  def claimFor(t: VectorIndexType): IndexScopeClaim =
    IndexScopeClaim(IndexScopeClaim.Version, environment.wire, runScope.wire, t.wire)

  /** Sort key of the ONE shared current-run pointer of all five indexes, in the RunLedger table of
    * this (environment, scope).
    */
  def pointerSortKey: String = VectorLayout.PointerSortKey

object VectorLayout:
  /** Prefix of every vector pointer sort key (the test interposers match on it). */
  val PointerSortKeyPrefix: String = "vector-pointer#"

  /** The shared pointer's sort key. The S4b per-index keys (`vector-pointer#<index type>`) are
    * retired: nothing is deployed that wrote them.
    */
  val PointerSortKey: String = PointerSortKeyPrefix + "current-run"

  def checked(
      bucket: String,
      environment: DeploymentEnvironment,
      runScope: RunScope
  ): Either[StorageError, VectorLayout] =
    for
      b <- VectorNaming.checkBucket(bucket)
      layout = new VectorLayout(b, environment, runScope)
      _ <- layout.allIndexes.foldLeft[Either[StorageError, Unit]](Right(()))((acc, ref) =>
        acc.flatMap(_ => VectorNaming.checkIndex(ref.name).map(_ => ()))
      )
    yield layout

  /** The layout of a deployment: the vector bucket from core configuration, the environment and run
    * scope from the loader's own deployment.
    */
  def from(
      stores: StoreSettings,
      environment: DeploymentEnvironment,
      runScope: RunScope
  ): Either[StorageError, VectorLayout] =
    checked(stores.vectorBucket, environment, runScope)
