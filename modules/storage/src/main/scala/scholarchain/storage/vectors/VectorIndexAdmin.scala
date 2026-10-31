package scholarchain.storage.vectors

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.RunScope
import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectStoreRules

/** What an S3 Vectors index records about itself at creation (human decisions D-03 item 3, D-04 m2,
  * D-05): the deployment environment, the run scope and the index type. In AWS the claim is the
  * index's tag set, written by the CreateIndex call that Terraform makes (D-39 item 4: this module
  * never creates an index), and ScholarChain never changes it afterwards: no port method rewrites
  * tags. The index Terraform makes must carry exactly these four tags (see the README).
  *
  * The claim holds no time and no run ID, so two creators of the same index write the same tags.
  */
final case class IndexScopeClaim(
    claimVersion: String,
    environment: String,
    runScope: String,
    indexType: String
):
  /** The tags of the claim, under the reserved `scholarchain:` keys. */
  def toTags: Map[String, String] = Map(
    IndexScopeClaim.VersionTag -> claimVersion,
    IndexScopeClaim.EnvironmentTag -> environment,
    IndexScopeClaim.RunScopeTag -> runScope,
    IndexScopeClaim.IndexTypeTag -> indexType
  )

object IndexScopeClaim:
  val Version: String = "s3v-index-scope-v1"
  val VersionTag: String = "scholarchain:claim-version"
  val EnvironmentTag: String = "scholarchain:environment"
  val RunScopeTag: String = "scholarchain:run-scope"
  val IndexTypeTag: String = "scholarchain:index-type"
  private val ClaimTags: Set[String] = Set(VersionTag, EnvironmentTag, RunScopeTag, IndexTypeTag)

  /** The claim in a tag set. No claim tag at all is `Right(None)` (an index nobody claimed); a
    * partial claim, an unknown version or a value that is not a known environment, scope or index
    * type is `Invalid`.
    */
  def fromTags(tags: Map[String, String]): Either[StorageError, Option[IndexScopeClaim]] =
    val present = ClaimTags.filter(tags.contains)
    if present.isEmpty then Right(None)
    else
      def show(k: String): String = ObjectStoreRules.show(tags.getOrElse(k, ""))
      val missing = (ClaimTags -- present).toVector.sorted.map(k => s"tag $k is missing")
      val bad =
        (if present(VersionTag) && tags(VersionTag) != Version then
           Vector(s"claim version ${show(VersionTag)} is not $Version")
         else Vector.empty) ++
          (if present(EnvironmentTag) &&
             !DeploymentEnvironment.values.exists(_.wire == tags(EnvironmentTag))
           then Vector(s"environment ${show(EnvironmentTag)} is not a deployment environment")
           else Vector.empty) ++
          (if present(RunScopeTag) && RunScope.parse(tags(RunScopeTag)).isLeft then
             Vector(s"run scope ${show(RunScopeTag)} is not bounded or full")
           else Vector.empty) ++
          (if present(IndexTypeTag) && !VectorIndexType.values.exists(_.wire == tags(IndexTypeTag))
           then Vector(s"index type ${show(IndexTypeTag)} is not a known index type")
           else Vector.empty)
      val problems = missing ++ bad
      if problems.nonEmpty then Left(StorageError.Invalid("index scope claim", problems))
      else
        Right(
          Some(
            IndexScopeClaim(
              tags(VersionTag),
              tags(EnvironmentTag),
              tags(RunScopeTag),
              tags(IndexTypeTag)
            )
          )
        )

/** What an index must have been created with, DESCRIBED as data. Nothing in this module creates an
  * index (D-39 item 4): indexes are made by Terraform only (infra-engineer, Phase 12), and the
  * loader and the reader merely VERIFY them ([[VectorIndexGuard.verify]]). This type is the checked
  * statement of what Terraform must create: the name per the layout, the dimension and distance
  * metric from the embedding configuration, the non-filterable keys and the four claim tags.
  * Dimension, distance metric and the non-filterable metadata keys are immutable once the index
  * exists (AWS: vector index page, 2026-10-28).
  */
final case class VectorIndexSpec(
    ref: VectorIndexRef,
    dimension: Int,
    metric: DistanceMetric,
    nonFilterableKeys: Vector[String],
    tags: Map[String, String]
):
  /** The index as the service would report it once it was created to this spec. Tests use it to
    * stand in for Terraform.
    */
  def toInfo: VectorIndexInfo =
    VectorIndexInfo(ref, dimension, metric, nonFilterableKeys, tags)

object VectorIndexSpec:
  /** The spec of one index of a deployment: name and claim from the layout, dimension and metric
    * from the embedding model, non-filterable keys from [[VectorMetadataSchema]].
    */
  def of(
      layout: VectorLayout,
      t: VectorIndexType,
      model: EmbeddingModelIdentity
  ): VectorIndexSpec =
    VectorIndexSpec(
      layout.indexRef(t),
      model.dimension,
      DistanceMetric.of(model.metric),
      VectorMetadataSchema.NonFilterableKeys,
      layout.claimFor(t).toTags
    )

  /** The five specs of a deployment, one per index type. */
  def all(layout: VectorLayout, model: EmbeddingModelIdentity): Vector[VectorIndexSpec] =
    VectorIndexType.values.toVector.map(of(layout, _, model))

/** An existing index as the service reports it. */
final case class VectorIndexInfo(
    ref: VectorIndexRef,
    dimension: Int,
    metric: DistanceMetric,
    nonFilterableKeys: Vector[String],
    tags: Map[String, String]
)

/** The READ-ONLY administration port of S3 Vectors indexes: an index is described, never created,
  * tagged, changed or removed (D-39 item 4: indexes are made by Terraform only; removing one is a
  * human-approved operation outside this module, escalation rule 2). The runtime IAM needs
  * `s3vectors:GetIndex` for it and nothing more.
  *
  * Every method returns an `Either`; a transient fault is `StorageError.Transient` and the caller
  * applies a bounded retry.
  */
trait VectorIndexAdmin:
  /** `None` when the index does not exist; `NotFound` when its bucket does not. */
  def describe(ref: VectorIndexRef): Either[StorageError, Option[VectorIndexInfo]]

/** Indexes held in memory (the contract-test fake). It models what exists; it cannot make an index.
  * [[adopt]] stands in for Terraform having created one, outside this module's code. It applies the
  * service naming rules to what is asked about.
  */
final class InMemoryVectorIndexAdmin(buckets: Set[String]) extends VectorIndexAdmin:
  private val indexes =
    scala.collection.mutable.LinkedHashMap.empty[VectorIndexRef, VectorIndexInfo]

  /** Adds an index as if it had been created outside this module (Terraform, an earlier version, a
    * person). A test uses it to model the Terraform-made indexes, an index with no claim, or one
    * with another scope's claim.
    */
  def adopt(info: VectorIndexInfo): Unit = synchronized { indexes(info.ref) = info }

  def indexNames: Vector[String] = synchronized { indexes.keys.toVector.map(_.show) }

  def describe(ref: VectorIndexRef): Either[StorageError, Option[VectorIndexInfo]] =
    synchronized {
      for
        _ <- VectorNaming.checkBucket(ref.bucket)
        _ <- VectorNaming.checkIndex(ref.name)
        _ <- Either.cond(
          buckets(ref.bucket),
          (),
          StorageError.NotFound(s"vector bucket ${ref.bucket}")
        )
      yield indexes.get(ref)
    }

/** The check every vector load and every vector read makes before it touches a vector: the index
  * must exist and carry the claim of this deployment (D-03 item 3, D-04 m2, D-05, D-29). It mirrors
  * `TargetScope` for ordinary S3. It only reads.
  *
  *   - an index that carries no claim is refused ([[StorageError.TargetNotClaimed]]) and is never
  *     claimed afterwards, because tags are only written at creation, by Terraform;
  *   - a claim for another environment, run scope or index type is a
  *     [[StorageError.ScopeMismatch]];
  *   - an index whose dimension, distance metric or non-filterable keys differ from what the
  *     embedding model and the metadata schema need is `Invalid` (these are immutable, so the only
  *     fix is a new index);
  *   - an absent index is [[StorageError.IndexMissing]], naming the expected index: a missing
  *     resource for infra-engineer, never something to create at run time.
  */
object VectorIndexGuard:
  def verify(
      admin: VectorIndexAdmin,
      layout: VectorLayout,
      t: VectorIndexType,
      model: EmbeddingModelIdentity
  ): Either[StorageError, Unit] =
    val ref = layout.indexRef(t)
    admin.describe(ref).flatMap {
      case Some(info) => compare(info, layout, t, model)
      case None => Left(StorageError.IndexMissing(ref.show))
    }

  /** [[verify]] for all five indexes of the layout, stopping at the first refusal. */
  def verifyAll(
      admin: VectorIndexAdmin,
      layout: VectorLayout,
      model: EmbeddingModelIdentity
  ): Either[StorageError, Unit] =
    VectorIndexType.values.toVector.foldLeft[Either[StorageError, Unit]](Right(()))((acc, t) =>
      acc.flatMap(_ => verify(admin, layout, t, model))
    )

  private def compare(
      info: VectorIndexInfo,
      layout: VectorLayout,
      t: VectorIndexType,
      model: EmbeddingModelIdentity
  ): Either[StorageError, Unit] =
    val where = s"vector index ${info.ref.show}"
    IndexScopeClaim.fromTags(info.tags).flatMap {
      case None => Left(StorageError.TargetNotClaimed(where))
      case Some(c) =>
        val want = layout.claimFor(t)
        if c.environment != want.environment then
          Left(StorageError.ScopeMismatch(
            where + " (environment)",
            want.environment,
            c.environment
          ))
        else if c.runScope != want.runScope then
          Left(StorageError.ScopeMismatch(where + " (runScope)", want.runScope, c.runScope))
        else if c.indexType != want.indexType then
          Left(StorageError.ScopeMismatch(where + " (index type)", want.indexType, c.indexType))
        else
          val problems =
            (if info.dimension != model.dimension then
               Vector(
                 s"dimension is ${info.dimension} but the embedding model has ${model.dimension}"
               )
             else Vector.empty) ++
              (if info.metric != DistanceMetric.of(model.metric) then
                 Vector(
                   s"distance metric is ${info.metric.wire} but the embedding model needs ${model.metric.wire}"
                 )
               else Vector.empty) ++
              (if info.nonFilterableKeys.toSet != VectorMetadataSchema.NonFilterableKeys.toSet then
                 Vector(
                   "non-filterable keys are " +
                     info.nonFilterableKeys.map(ObjectStoreRules.show).mkString("[", ", ", "]") +
                     " but the metadata schema needs " +
                     VectorMetadataSchema.NonFilterableKeys.mkString("[", ", ", "]")
                 )
               else Vector.empty)
          Either.cond(problems.isEmpty, (), StorageError.Invalid(where, problems))
    }
