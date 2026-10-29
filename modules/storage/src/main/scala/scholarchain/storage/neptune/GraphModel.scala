package scholarchain.storage.neptune

import scala.collection.immutable.SortedMap

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.ids.RunId
import scholarchain.core.model.{EdgeType, NodeType, RunScope, YearWindow}
import scholarchain.storage.{PointerBounds, StorageError}
import scholarchain.storage.s3.{ObjectHash, ObjectStoreRules}

/** One scalar property value. openCypher bulk-load CSV has no list or map type, so lists and maps
  * from Spark are either dropped (when a relationship already carries them) or stored as a JSON
  * string property whose name ends in `Json`.
  */
enum PropValue:
  case Text(value: String)
  case Whole(value: Long)
  case Real(value: Double)
  case Flag(value: Boolean)

  /** The Neptune openCypher CSV column type for this value. */
  def csvType: String = this match
    case Text(_) => "String"
    case Whole(_) => "Long"
    case Real(_) => "Double"
    case Flag(_) => "Bool"

  /** The CSV cell text (before CSV quoting). */
  def cell: String = this match
    case Text(v) => v
    case Whole(v) => v.toString
    case Real(v) => java.lang.Double.toString(v)
    case Flag(v) => if v then "true" else "false"

object GraphProps:
  /** A property name is a column header: no space, comma, colon or line break (Neptune's rule). */
  private val Name = "^[A-Za-z][A-Za-z0-9_]{0,127}$".r

  def isValidName(name: String): Boolean = name != null && Name.matches(name)

  /** Sorted properties; a malformed name or a duplicate is an error, never silently merged. */
  def of(entries: Seq[(String, PropValue)]): Either[StorageError, SortedMap[String, PropValue]] =
    val bad = entries.map(_._1).filterNot(isValidName)
    val dups = entries.map(_._1).diff(entries.map(_._1).distinct).distinct
    if bad.nonEmpty then
      Left(StorageError.InvalidArgument(
        s"malformed graph property name(s): ${bad.map(ObjectStoreRules.show).mkString(", ")}"
      ))
    else if dups.nonEmpty then
      Left(
        StorageError.InvalidArgument(s"duplicate graph property name(s): ${dups.mkString(", ")}")
      )
    else Right(SortedMap.from(entries))

  /** Canonical text of a property map: one `name=Type:value` line per property, sorted by name. */
  def canonical(props: SortedMap[String, PropValue]): String =
    props.iterator.map((k, v) => s"$k=${v.csvType}:${v.cell}").mkString("\n")

  /** Hash of one property value (its Neptune type and cell text). A target reports these instead of
    * the values, so a plan can name a property it would remove without copying its content.
    */
  def valueHash(v: PropValue): String = ObjectHash.ofText(s"${v.csvType}:${v.cell}")

  /** Hashes of every property of a map, sorted by name. */
  def hashes(props: SortedMap[String, PropValue]): SortedMap[String, String] =
    props.map((k, v) => k -> valueHash(v))

object NodeHash:
  /** Content hash of a node from its per-property value hashes (not from the values). Because it
    * only needs the hashes, a plan can compute the hash a node will have after a merge or after a
    * property removal from what a target reports.
    */
  def of(nodeType: NodeType, id: String, propertyHashes: Map[String, String]): String =
    val lines = propertyHashes.toVector.sortBy(_._1).map((k, h) => s"$k=$h")
    ObjectHash.ofText(s"node\n${nodeType.wire}\n$id\n${lines.mkString("\n")}")

object EdgeHash:
  /** Content hash of a relationship from its per-property value hashes (not from the values), like
    * [[NodeHash]]. Because it only needs the hashes, a plan can compute the hash a relationship
    * will have after a merge (a write sets the properties it carries and removes none) from what a
    * target reports.
    */
  def of(
      edgeType: EdgeType,
      id: String,
      fromId: String,
      toId: String,
      propertyHashes: Map[String, String]
  ): String =
    val lines = propertyHashes.toVector.sortBy(_._1).map((k, h) => s"$k=$h")
    ObjectHash.ofText(s"edge\n${edgeType.wire}\n$id\n$fromId\n$toId\n${lines.mkString("\n")}")

/** A graph node as the loader writes it. `id` is the Spark/core identifier used verbatim; it is
  * never recomputed here.
  */
final case class GraphNodeRecord(
    nodeType: NodeType,
    id: String,
    properties: SortedMap[String, PropValue]
):
  def propertyHashes: SortedMap[String, String] = GraphProps.hashes(properties)

  /** Hash of the node's type, ID and every property. Equal hash means "nothing to write". */
  def contentHash: String = NodeHash.of(nodeType, id, propertyHashes)

/** A graph relationship as the loader writes it. For COAUTHORED_WITH `fromId` sorts strictly before
  * `toId` (core CanonicalOrder) and the edge is stored once, in that direction.
  */
final case class GraphEdgeRecord(
    edgeType: EdgeType,
    id: String,
    fromId: String,
    toId: String,
    properties: SortedMap[String, PropValue]
):
  def propertyHashes: SortedMap[String, String] = GraphProps.hashes(properties)

  /** Hash of the relationship's type, ID, endpoints and every property. */
  def contentHash: String = EdgeHash.of(edgeType, id, fromId, toId, propertyHashes)

/** The scope a graph target records about itself (human decision D-05): one Neptune graph serves
  * one run scope in one environment, and bounded and full runs never share a graph.
  */
final case class GraphScope(environment: DeploymentEnvironment, runScope: RunScope):
  def describe: String = s"${environment.wire}/${runScope.wire}"

/** The graph's current-run pointer (human decision D-32 item 1): the run whose data a reader may
  * serve and the window set of that run. It sits next to the immutable scope claim: the claim says
  * which (environment, runScope) the graph is for, the pointer says which run of it is current.
  *
  * Only the loader moves it, and only as the very last step of a load that wrote everything
  * ([[GraphTarget.advancePointer]]). `windows` are the window keys (`2010-2014`) of the run's
  * researcher metrics and coauthor edges: sorted, without duplicates, at most
  * [[GraphDecodeLimits.MaxMetricWindows]]. The constructor is private so that no invalid pointer
  * exists; use [[RunPointer.of]] or [[RunPointer.next]].
  *
  * `generation` is a monotonic counter (D-34 item 2): the first pointer of a graph is generation 1
  * and every advance stores generation + 1. The compare-and-set compares generations, never run
  * IDs, so a pointer that went A to B and back to A (the ABA case) is a different pointer from the
  * first A. `loadToken` is a per-load nonce: together with the generation it lets a load recognise
  * its own earlier write after a lost acknowledgement, and tells it apart from a different load
  * that stored the same run ID.
  */
final case class RunPointer private (
    runId: String,
    windows: Vector[String],
    generation: Long,
    loadToken: String
):
  def serves(window: YearWindow): Boolean = windows.contains(window.key)

  /** The stored text of the window set: a JSON array of window keys. */
  def windowsJson: String = ujson.write(ujson.Arr.from(windows.map(ujson.Str(_))))

  def describe: String = s"run $runId generation $generation"

object RunPointer:
  val MaxWindows: Int = PointerBounds.MaxWindows

  /** The largest generation. The stored number is a JSON/Neptune number that the read side parses
    * as a whole number below 9.0e15, so the counter stops there instead of losing precision.
    */
  val MaxGeneration: Long = PointerBounds.MaxGeneration

  /** A fresh per-load nonce: a random UUID (36 characters of hex digits and '-'). */
  def freshToken(): String = java.util.UUID.randomUUID().toString

  private val Token = "^[A-Za-z0-9_-]{8,64}$".r

  /** What is wrong with a pointer's parts; empty when it is valid. */
  def problems(
      runId: String,
      windows: Vector[String],
      generation: Long,
      loadToken: String
  ): Vector[String] =
    val gen = PointerBounds.generationProblems(generation)
    val token =
      if loadToken == null || !Token.matches(loadToken) then
        Vector(
          s"loadToken ${ObjectStoreRules.show(String.valueOf(loadToken).take(64))} is not 8 to 64 letters, digits, '_' or '-'"
        )
      else Vector.empty
    val run =
      if runId == null || !RunId.isValid(runId) then
        Vector(s"runId ${ObjectStoreRules.show(String.valueOf(runId).take(64))} is not a run ID")
      else Vector.empty
    run ++ gen ++ token ++ PointerBounds.windowProblems(windows)

  def of(
      runId: String,
      windows: Vector[String],
      generation: Long,
      loadToken: String
  ): Either[StorageError, RunPointer] =
    val ps = problems(runId, windows, generation, loadToken)
    if ps.isEmpty then Right(new RunPointer(runId, windows, generation, loadToken))
    else Left(StorageError.Invalid("graph run pointer", ps))

  /** The pointer that follows `previous`: generation + 1 (generation 1 when there is none). A
    * counter at its maximum cannot advance and is refused.
    */
  def next(
      previous: Option[RunPointer],
      runId: String,
      windows: Vector[String],
      loadToken: String
  ): Either[StorageError, RunPointer] =
    val generation = previous.fold(1L)(_.generation + 1)
    of(runId, windows, generation, loadToken)

/** What a [[GraphTarget.advancePointer]] call did. */
enum PointerStep:
  /** The stored pointer had the generation of `expected` and now equals `next` (one generation
    * higher).
    */
  case Advanced

  /** The stored pointer already equalled `next`, generation and load token included: this very load
    * wrote it, and a retry sees it after a lost acknowledgement. Nothing changed. It is never the
    * answer for a pointer that merely names the same run (D-34 item 2): a different load of the
    * same run has another token. It is also the answer when a load whose pointer already is its run
    * and window set re-asserts that very pointer (`expected == next`) and finds it unchanged; the
    * loader reports it without any call for a rerun that wrote nothing.
    */
  case AlreadyCurrent

/** What the target holds, as hashes: enough to decide create, update, unchanged, or absent.
  *
  * @param propertyHashes
  *   the hash of every property the node holds, by name ([[GraphProps.valueHash]]). `None` means
  *   the target did not report them; the loader then cannot tell a stale property from a current
  *   one, so it refuses to change that node (fail closed) rather than leave a stale property
  *   unreported.
  */
final case class InventoryNode(
    nodeType: NodeType,
    contentHash: String,
    propertyHashes: Option[Map[String, String]] = None
):
  /** True when the node already holds every property of `n` with the same value. Extra properties
    * on the node (stale ones, see [[NodePropertyDiff]]) do not matter here.
    */
  def covers(n: GraphNodeRecord): Boolean =
    contentHash == n.contentHash ||
      propertyHashes.exists(held => n.propertyHashes.forall((k, h) => held.get(k).contains(h)))

/** Properties a target node holds that the run no longer produces. A graph write never removes a
  * property (Neptune's bulk load only sets the columns it is given), so these stay in the graph
  * until a human approves their removal.
  */
object NodePropertyDiff:
  def stale(held: InventoryNode, run: GraphNodeRecord): Vector[(String, String)] =
    held.propertyHashes.fold(Vector.empty[(String, String)])(
      _.toVector.filterNot((k, _) => run.properties.contains(k)).sortBy(_._1)
    )

/** @param propertyHashes
  *   the hash of every property the relationship holds, by name. `None` means the target did not
  *   report them; the loader then compares whole-relationship hashes only (a differing relationship
  *   is written again, which is a harmless merge).
  */
final case class InventoryEdge(
    edgeType: EdgeType,
    fromId: String,
    toId: String,
    contentHash: String,
    propertyHashes: Option[Map[String, String]] = None
):
  /** True when the relationship already holds every property of `e` with the same value. Extra
    * properties on it do not matter here: a write merges and removes none, and relationship
    * property removals are not planned (D-28 item 4, backlog).
    */
  def covers(e: GraphEdgeRecord): Boolean =
    contentHash == e.contentHash ||
      propertyHashes.exists(held => e.propertyHashes.forall((k, h) => held.get(k).contains(h)))

final case class GraphInventory(
    nodes: Map[String, InventoryNode],
    edges: Map[String, InventoryEdge]
):
  def nodeCounts: Map[String, Long] =
    nodes.values.groupBy(_.nodeType.wire).map((k, v) => k -> v.size.toLong)
  def edgeCounts: Map[String, Long] =
    edges.values.groupBy(_.edgeType.wire).map((k, v) => k -> v.size.toLong)

object GraphInventory:
  val Empty: GraphInventory = GraphInventory(Map.empty, Map.empty)

/** One bounded write: nodes and relationships. A batch never mixes huge sets; the loader splits a
  * run into batches of at most [[GraphTargetLimits.maxBatchRecords]] and writes every node batch
  * before any edge batch.
  */
final case class GraphWriteBatch(nodes: Vector[GraphNodeRecord], edges: Vector[GraphEdgeRecord]):
  def size: Int = nodes.size + edges.size
  def isEmpty: Boolean = size == 0

final case class GraphWriteResult(
    nodesCreated: Int,
    nodesUpdated: Int,
    edgesCreated: Int,
    edgesUpdated: Int
):
  def +(o: GraphWriteResult): GraphWriteResult = GraphWriteResult(
    nodesCreated + o.nodesCreated,
    nodesUpdated + o.nodesUpdated,
    edgesCreated + o.edgesCreated,
    edgesUpdated + o.edgesUpdated
  )

object GraphWriteResult:
  val Zero: GraphWriteResult = GraphWriteResult(0, 0, 0, 0)

/** Bounds a graph target enforces. `maxBatchRecords` is ScholarChain's own bound for one write call
  * (a code constant, D-12 item 4); the Neptune loader limits are in the S3a report.
  */
final case class GraphTargetLimits(maxBatchRecords: Int):
  require(maxBatchRecords >= 1, "maxBatchRecords must be at least 1")

object GraphTargetLimits:
  val Default: GraphTargetLimits = GraphTargetLimits(maxBatchRecords = 5000)
