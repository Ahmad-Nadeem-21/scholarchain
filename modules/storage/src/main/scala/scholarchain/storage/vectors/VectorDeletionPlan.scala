package scholarchain.storage.vectors

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.RunScope
import scholarchain.storage.s3.ObjectHash

/** A vector an index holds, as the inventory reports it: its key and a hash of its whole metadata
  * (the canonical JSON, keys in binary order). The embedding values are not hashed: the inventory
  * lists metadata only, and a changed embedding always comes with a changed `embeddingModelVersion`
  * or `textHash` (the key contains the text hash).
  */
final case class InventoryVector(
    key: String,
    metadataHash: String,
    metadata: Option[VectorMetadata]
)

object InventoryVector:
  /** Canonical text of a JSON value: objects with their keys in binary order, no whitespace. */
  def canonical(v: ujson.Value): String = v match
    case o: ujson.Obj =>
      o.value.toVector.sortBy(_._1).map((k, x) => ujson.write(ujson.Str(k)) + ":" + canonical(x))
        .mkString("{", ",", "}")
    case a: ujson.Arr => a.value.toVector.map(canonical).mkString("[", ",", "]")
    case other => ujson.write(other)

  def hashOf(metadata: ujson.Value): String = ObjectHash.ofText(canonical(metadata))

  def of(stored: StoredVector, limits: VectorLimits): InventoryVector =
    val decoded = stored.metadata match
      case o: ujson.Obj => VectorMetadata.fromJson(o, limits).toOption
      case _ => None
    InventoryVector(stored.key, hashOf(stored.metadata), decoded)

/** `sha256` over the sorted lines `V|key|metadataHash`. Two inventories with the same digest hold
  * the same keys with the same metadata, so a human can compare a plan's `expectedAfter` with a
  * fresh inventory taken after the approved run.
  */
object VectorInventoryDigest:
  def of(inventory: Map[String, String]): String =
    ObjectHash.ofText(inventory.toVector.map((k, h) => s"V|$k|$h").sorted.mkString("\n"))

/** One vector the index holds and the run does not contain. The fields come from the stored
  * metadata when it is valid; a vector whose metadata is not valid is listed with only its key and
  * hash.
  */
final case class PlannedVectorDeletion(
    key: String,
    documentType: Option[String],
    entityId: Option[String],
    windowKey: Option[String],
    storedRunId: Option[String],
    metadataHash: String
):
  def toJson: ujson.Value =
    def opt(o: Option[String]): ujson.Value = o.fold[ujson.Value](ujson.Null)(ujson.Str(_))
    ujson.Obj(
      "key" -> key,
      "documentType" -> opt(documentType),
      "entityId" -> opt(entityId),
      "windowKey" -> opt(windowKey),
      "storedRunId" -> opt(storedRunId),
      "metadataHash" -> metadataHash
    )

/** The plan for one index.
  *
  * @param before
  *   count and digest of the index before this load
  * @param afterLoad
  *   count and digest after this run's vectors are written and nothing is deleted
  * @param expectedAfter
  *   `afterLoad` minus the deletions: compare with a fresh inventory after the approved run
  * @param keptRejected
  *   keys the index holds that this run named in a record the loader REJECTED (so the run did
  *   contain them, but not as a valid vector). They are not proposed for deletion
  */
final case class IndexDeletionSection(
    indexType: VectorIndexType,
    indexName: String,
    beforeCount: Int,
    beforeDigest: String,
    afterLoadCount: Int,
    afterLoadDigest: String,
    expectedAfterCount: Int,
    expectedAfterDigest: String,
    deletions: Vector[PlannedVectorDeletion],
    keptRejected: Vector[String]
):
  def toJson: ujson.Value = ujson.Obj(
    "indexType" -> indexType.wire,
    "index" -> indexName,
    "before" -> ujson.Obj("count" -> beforeCount, "digest" -> beforeDigest),
    "afterLoad" -> ujson.Obj("count" -> afterLoadCount, "digest" -> afterLoadDigest),
    "expectedAfter" -> ujson.Obj("count" -> expectedAfterCount, "digest" -> expectedAfterDigest),
    "deletions" -> ujson.Arr.from(deletions.map(_.toJson)),
    "keptRejected" -> ujson.Arr.from(keptRejected.map(ujson.Str(_)))
  )

/** A deletion plan for the S3 Vectors indexes of one load: data only. The [[VectorWritePort]] has
  * no way to execute it (law 10, escalation rule 2, decision D-03). A human approves a plan, and an
  * approved operational script performs it.
  *
  * It exists only as part of a [[VectorLoadReport]], which exists only for a run that passed every
  * load gate (COMPLETE, loadable, `_RUN_SUCCESS`, scope), so a run that is not loadable never
  * produces one (test d). It proposes deleting exactly what an index holds by key and the run does
  * not contain. Old keys stay in the index until a plan is approved: readers exclude them by
  * `runId` through the shared pointer (D-39 item 1).
  */
final case class VectorDeletionPlan(
    runId: String,
    environment: DeploymentEnvironment,
    runScope: RunScope,
    sections: Vector[IndexDeletionSection]
):
  val requiresHumanApproval: Boolean = true
  def deletions: Vector[PlannedVectorDeletion] = sections.flatMap(_.deletions)
  def isEmpty: Boolean = sections.forall(_.deletions.isEmpty)

  def toJson: ujson.Value = ujson.Obj(
    "planVersion" -> VectorDeletionPlan.Version,
    "runId" -> runId,
    "environment" -> environment.wire,
    "runScope" -> runScope.wire,
    "requiresHumanApproval" -> true,
    "indexes" -> ujson.Arr.from(sections.map(_.toJson))
  )

object VectorDeletionPlan:
  val Version: String = "s3vectors-deletion-plan-v1"

  /** What the loader knows about one index when it builds the plan.
    *
    * @param before
    *   the inventory when the load read it
    * @param runKeys
    *   the keys of every valid record of the run
    * @param written
    *   key to metadata hash for every vector this load put
    * @param rejectedKeys
    *   keys named by records that were rejected
    */
  private[vectors] final case class IndexInput(
      indexType: VectorIndexType,
      indexName: String,
      before: Vector[InventoryVector],
      runKeys: Set[String],
      written: Map[String, String],
      rejectedKeys: Set[String]
  )

  private[vectors] def build(
      runId: String,
      environment: DeploymentEnvironment,
      runScope: RunScope,
      inputs: Vector[IndexInput]
  ): VectorDeletionPlan =
    VectorDeletionPlan(
      runId,
      environment,
      runScope,
      inputs.map { in =>
        val before = in.before.map(v => v.key -> v.metadataHash).toMap
        val outside = in.before.filterNot(v => in.runKeys.contains(v.key)).sortBy(_.key)
        val (kept, doomed) = outside.partition(v => in.rejectedKeys.contains(v.key))
        val deletions = doomed.map { v =>
          PlannedVectorDeletion(
            v.key,
            v.metadata.map(_.documentType),
            v.metadata.map(_.entityId),
            v.metadata.flatMap(_.windowKey),
            v.metadata.map(_.runId),
            v.metadataHash
          )
        }
        val afterLoad = before ++ in.written
        val expected = afterLoad -- deletions.map(_.key)
        IndexDeletionSection(
          in.indexType,
          in.indexName,
          before.size,
          VectorInventoryDigest.of(before),
          afterLoad.size,
          VectorInventoryDigest.of(afterLoad),
          expected.size,
          VectorInventoryDigest.of(expected),
          deletions,
          kept.map(_.key)
        )
      }
    )
