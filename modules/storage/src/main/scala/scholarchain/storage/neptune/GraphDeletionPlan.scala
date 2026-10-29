package scholarchain.storage.neptune

import scholarchain.storage.s3.ObjectHash

/** Counts of nodes per label and relationships per type. */
final case class GraphCounts(nodes: Map[String, Long], edges: Map[String, Long]):
  def totalNodes: Long = nodes.values.sum
  def totalEdges: Long = edges.values.sum

  def toJson: ujson.Value = ujson.Obj(
    "nodes" -> ujson.Obj.from(nodes.toVector.sortBy(_._1).map((k, v) =>
      k -> ujson.Num(v.toDouble)
    )),
    "relationships" ->
      ujson.Obj.from(edges.toVector.sortBy(_._1).map((k, v) => k -> ujson.Num(v.toDouble))),
    "totalNodes" -> ujson.Num(totalNodes.toDouble),
    "totalRelationships" -> ujson.Num(totalEdges.toDouble)
  )

object GraphCounts:
  def of(inv: GraphInventory): GraphCounts = GraphCounts(inv.nodeCounts, inv.edgeCounts)

object InventoryDigest:
  /** `sha256` over the sorted lines `N|id|label|hash` and `E|id|type|from|to|hash`. A node's hash
    * covers its type, ID and every property hash, so a stale property changes the digest. Two
    * inventories with the same digest hold the same IDs, labels, endpoints and property hashes, so
    * a human can compare the plan's `expectedAfter` with a fresh inventory taken after the approved
    * run.
    */
  def of(inv: GraphInventory): String =
    val lines =
      inv.nodes.toVector.map((id, n) => s"N|$id|${n.nodeType.wire}|${n.contentHash}") ++
        inv.edges.toVector.map((id, e) =>
          s"E|$id|${e.edgeType.wire}|${e.fromId}|${e.toId}|${e.contentHash}"
        )
    ObjectHash.ofText(lines.sorted.mkString("\n"))

/** One node or relationship the target holds and the run no longer contains. */
final case class PlannedDeletion(
    kind: String,
    label: String,
    id: String,
    fromId: Option[String],
    toId: Option[String],
    contentHash: String
):
  def toJson: ujson.Value = ujson.Obj(
    "kind" -> kind,
    "label" -> label,
    "id" -> id,
    "fromId" -> fromId.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
    "toId" -> toId.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
    "contentHash" -> contentHash
  )

/** One property the target holds on a node that the run no longer produces: its name and the hash
  * of its current value (never the value).
  */
final case class RemovedProperty(name: String, valueHash: String)

/** Properties to remove from one node that exists in both the target and the run. The node stays;
  * only the listed properties go. Data only: the write port has no removal method.
  *
  * @param beforeContentHash
  *   the node's hash in the target before this load
  * @param afterContentHash
  *   the node's hash once the approved removal has run (equal to the run's own node hash)
  */
final case class PlannedPropertyRemoval(
    id: String,
    label: String,
    properties: Vector[RemovedProperty],
    beforeContentHash: String,
    afterContentHash: String
):
  def toJson: ujson.Value = ujson.Obj(
    "kind" -> "node-properties",
    "label" -> label,
    "id" -> id,
    "properties" -> ujson.Arr.from(properties.map(p =>
      ujson.Obj("name" -> p.name, "valueHash" -> p.valueHash)
    )),
    "beforeContentHash" -> beforeContentHash,
    "afterContentHash" -> afterContentHash
  )

/** A deletion plan for a Neptune graph: data only. The graph target port has no way to execute it
  * (law 10, escalation rule 2, decision D-03). A human approves a plan, and an approved operational
  * script performs it.
  *
  * It is built only after a run passed the load gates (COMPLETE, loadable, `_RUN_SUCCESS`, scope),
  * so a run that is not loadable never produces one. It proposes deleting exactly what the target
  * holds by ID and the run does not contain, and removing the node properties the target holds on a
  * node the run still has but the run no longer produces (a dropped metric window, a dropped
  * optional metric or other optional property; D-26 item 2).
  *
  * @param before
  *   counts of the target before this load, and the digest of that inventory
  * @param afterLoad
  *   counts after this run's records are written and nothing is deleted or removed. A node or a
  *   relationship that keeps a stale property keeps it here (a write never removes a property)
  * @param expectedAfter
  *   `afterLoad` minus the deletions and the node property removals: compare with a fresh inventory
  *   after the approved run. Stale relationship properties are not planned for removal (backlog,
  *   D-28 item 4), so a relationship that holds one still holds it here
  */
final case class GraphDeletionPlan(
    runId: String,
    scope: GraphScope,
    before: GraphCounts,
    beforeDigest: String,
    afterLoad: GraphCounts,
    afterLoadDigest: String,
    expectedAfter: GraphCounts,
    expectedAfterDigest: String,
    nodeDeletions: Vector[PlannedDeletion],
    edgeDeletions: Vector[PlannedDeletion],
    propertyRemovals: Vector[PlannedPropertyRemoval]
):
  val requiresHumanApproval: Boolean = true
  def isEmpty: Boolean =
    nodeDeletions.isEmpty && edgeDeletions.isEmpty && propertyRemovals.isEmpty
  def deletions: Vector[PlannedDeletion] = nodeDeletions ++ edgeDeletions

  def toJson: ujson.Value = ujson.Obj(
    "planVersion" -> GraphDeletionPlan.Version,
    "runId" -> runId,
    "environment" -> scope.environment.wire,
    "runScope" -> scope.runScope.wire,
    "requiresHumanApproval" -> true,
    "before" -> before.toJson,
    "beforeDigest" -> beforeDigest,
    "afterLoad" -> afterLoad.toJson,
    "afterLoadDigest" -> afterLoadDigest,
    "expectedAfter" -> expectedAfter.toJson,
    "expectedAfterDigest" -> expectedAfterDigest,
    "nodeDeletions" -> ujson.Arr.from(nodeDeletions.map(_.toJson)),
    "relationshipDeletions" -> ujson.Arr.from(edgeDeletions.map(_.toJson)),
    "propertyRemovals" -> ujson.Arr.from(propertyRemovals.map(_.toJson))
  )

object GraphDeletionPlan:
  /** v2 adds `propertyRemovals` (a new kind of approved action) and defines a node's hash from its
    * property hashes. An executor written for v1 would ignore the removals and then fail its digest
    * comparison, so the plan says plainly that it is not a v1 plan. v1 was never consumed by an
    * executor (none exists yet).
    *
    * v3 (D-33 item 2) defines a relationship's content hash from its per-property hashes
    * (`EdgeHash`) instead of the whole-record hash v2 used. The `contentHash` values of
    * relationships in the inventories, deletions and digests therefore differ from v2's for the
    * same graph, so a v2 digest must not be compared with a v3 one.
    */
  val Version: String = "neptune-deletion-plan-v3"

  /** Plans the deletion of everything in `before` that `run` does not contain by ID, and the
    * removal of every node property that `before` holds on a node `run` still has but no longer
    * produces.
    *
    * @param written
    *   the records this load creates or replaces (the delta), so `afterLoad` is exact
    */
  def build(
      runId: String,
      scope: GraphScope,
      before: GraphInventory,
      run: DecodedGraph,
      written: GraphWriteBatch
  ): GraphDeletionPlan =
    val runNodeIds = run.nodes.map(_.id).toSet
    val runEdgeIds = run.edges.map(_.id).toSet
    val nodeDeletions = before.nodes.toVector.filterNot((id, _) => runNodeIds.contains(id))
      .sortBy(_._1).map((id, n) =>
        PlannedDeletion("node", n.nodeType.wire, id, None, None, n.contentHash)
      )
    val edgeDeletions = before.edges.toVector.filterNot((id, _) => runEdgeIds.contains(id))
      .sortBy(_._1).map((id, e) =>
        PlannedDeletion(
          "relationship",
          e.edgeType.wire,
          id,
          Some(e.fromId),
          Some(e.toId),
          e.contentHash
        )
      )
    // properties held on a node the run keeps but no longer produces
    val removals: Vector[PlannedPropertyRemoval] = run.nodes.sortBy(_.id).flatMap { n =>
      before.nodes.get(n.id).filter(_.nodeType == n.nodeType).flatMap { held =>
        val stale = NodePropertyDiff.stale(held, n)
        if stale.isEmpty then None
        else
          Some(
            PlannedPropertyRemoval(
              n.id,
              n.nodeType.wire,
              stale.map((name, h) => RemovedProperty(name, h)),
              held.contentHash,
              n.contentHash
            )
          )
      }
    }
    // a write sets the run's properties and removes none, so a written node holds the union
    val writtenNodes = written.nodes.map { n =>
      val held =
        before.nodes.get(n.id).flatMap(_.propertyHashes).getOrElse(Map.empty[String, String])
      val merged = held ++ n.propertyHashes
      n.id -> InventoryNode(n.nodeType, NodeHash.of(n.nodeType, n.id, merged), Some(merged))
    }
    // the same for a relationship: a write merges, so one that held more keeps the extra
    // properties. When the target did not report the relationship's property hashes the merge
    // cannot be computed and the run's own hash is used.
    val writtenEdges = written.edges.map { e =>
      before.edges.get(e.id).flatMap(_.propertyHashes) match
        case Some(held) =>
          val merged = held ++ e.propertyHashes
          e.id -> InventoryEdge(
            e.edgeType,
            e.fromId,
            e.toId,
            EdgeHash.of(e.edgeType, e.id, e.fromId, e.toId, merged),
            Some(merged)
          )
        case None =>
          e.id -> InventoryEdge(
            e.edgeType,
            e.fromId,
            e.toId,
            e.contentHash,
            Some(e.propertyHashes)
          )
    }
    val afterLoad = GraphInventory(before.nodes ++ writtenNodes, before.edges ++ writtenEdges)
    // after the approved removals a node holds exactly the run's properties
    val runNodesById = run.nodes.map(n => n.id -> n).toMap
    val cleaned = removals.map { r =>
      val n = runNodesById(r.id)
      r.id -> InventoryNode(n.nodeType, n.contentHash, Some(n.propertyHashes))
    }
    val expectedAfter = GraphInventory(
      (afterLoad.nodes -- nodeDeletions.map(_.id)) ++ cleaned,
      afterLoad.edges -- edgeDeletions.map(_.id)
    )
    GraphDeletionPlan(
      runId,
      scope,
      GraphCounts.of(before),
      InventoryDigest.of(before),
      GraphCounts.of(afterLoad),
      InventoryDigest.of(afterLoad),
      GraphCounts.of(expectedAfter),
      InventoryDigest.of(expectedAfter),
      nodeDeletions,
      edgeDeletions,
      removals
    )
