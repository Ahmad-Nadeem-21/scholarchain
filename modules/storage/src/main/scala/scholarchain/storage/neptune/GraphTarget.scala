package scholarchain.storage.neptune

import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer

import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.s3.ObjectStoreRules

/** What a scope check on a graph target did. */
enum GraphClaim:
  /** The target had no recorded scope and this call recorded it. */
  case Claimed

  /** The target already recorded exactly this scope. */
  case Verified

/** The WRITE side of the Neptune graph: the only way ScholarChain puts data into the graph. The
  * loader path is its only caller; runtime services get a separate, read-only port (S3b) that
  * shares nothing with this trait (human decision D-25 item 5).
  *
  * There is deliberately no delete, truncate or clear method (law 10): what the target holds and
  * the run no longer contains goes into a [[GraphDeletionPlan]] that a human approves and an
  * approved operational script performs.
  *
  *   - `recordedScope` and `inventory` are reads.
  *   - `claimScope` is a conditional write: it records the scope only if none is recorded. It never
  *     replaces one.
  *   - `upsert` creates a node or relationship that is absent. For one that exists (same ID, same
  *     type, same endpoints) it sets the properties the record carries and REMOVES NONE, on nodes
  *     and on relationships alike: a property the record no longer has stays (as with Neptune's
  *     bulk load, which only sets the columns it is given). Stale NODE properties are reported in
  *     [[GraphDeletionPlan.propertyRemovals]], and `inventory` must report every node's property
  *     hashes so they can be found. Stale RELATIONSHIP properties are neither planned nor removed
  *     (backlog, D-28 item 4); the read port reads only the relationship properties it names, and
  *     an inventory that reports relationship property hashes lets the loader see that a
  *     relationship already holds a run's properties. `upsert` names the scope it is for, and a
  *     target must refuse the batch, with no effect, when its recorded scope is absent or different
  *     (a second line of defence after the loader's own check).
  *   - `currentPointer` is a read of the current-run pointer ([[RunPointer]]).
  *   - `advancePointer` is a compare-and-set of the pointer, the loader's very last step. It
  *     compares GENERATIONS (D-34 item 2): it succeeds only when the stored pointer has the
  *     generation of `expected` (`None` meaning "no pointer yet"), and `next` is exactly one
  *     generation higher; then it stores `next` ([[PointerStep.Advanced]]). It never compares run
  *     IDs, so a pointer moved A to B to A is not mistaken for the A that was read. When the stored
  *     pointer already equals `next` (generation and load token) it changes nothing and reports
  *     [[PointerStep.AlreadyCurrent]]: the answer a retry gets after a lost acknowledgement, so the
  *     operation is idempotent. When `expected` equals `next` the call only re-checks that nobody
  *     moved the pointer. In every other case it returns [[StorageError.StaleState]] ("another
  *     writer moved the pointer") and changes nothing: the pointer is never overwritten. It names
  *     the scope like `upsert`, and refuses the same way. There is no way to remove or reset the
  *     pointer (law 10).
  *
  * Every method returns `Either[StorageError, _]`; only [[StorageError.Transient]] may be retried.
  */
trait GraphTarget:
  def limits: GraphTargetLimits
  def recordedScope: Either[StorageError, Option[GraphScope]]
  def claimScope(scope: GraphScope): Either[StorageError, GraphClaim]
  def inventory: Either[StorageError, GraphInventory]
  def upsert(scope: GraphScope, batch: GraphWriteBatch): Either[StorageError, GraphWriteResult]
  def currentPointer: Either[StorageError, Option[RunPointer]]
  def advancePointer(
      scope: GraphScope,
      expected: Option[RunPointer],
      next: RunPointer
  ): Either[StorageError, PointerStep]

object GraphTargets:
  /** Verifies the target's recorded scope, or records it when the target has none. A recorded scope
    * that differs from `scope` is `ScopeMismatch` (D-05). A target that already records `scope` is
    * only read.
    */
  def verifyOrClaim(target: GraphTarget, scope: GraphScope): Either[StorageError, GraphClaim] =
    target.recordedScope.flatMap {
      case Some(recorded) => compare(recorded, scope).map(_ => GraphClaim.Verified)
      case None => target.claimScope(scope)
    }

  /** Read-only check: the recorded scope must exist and equal `scope`. */
  def verify(target: GraphTarget, scope: GraphScope): Either[StorageError, Unit] =
    target.recordedScope.flatMap {
      case Some(recorded) => compare(recorded, scope)
      case None => Left(StorageError.TargetNotClaimed("neptune graph target"))
    }

  def compare(recorded: GraphScope, wanted: GraphScope): Either[StorageError, Unit] =
    if recorded.environment != wanted.environment then
      Left(
        StorageError.ScopeMismatch(
          "neptune graph target (environment)",
          wanted.environment.wire,
          recorded.environment.wire
        )
      )
    else if recorded.runScope != wanted.runScope then
      Left(
        StorageError.ScopeMismatch(
          "neptune graph target (runScope)",
          wanted.runScope.wire,
          recorded.runScope.wire
        )
      )
    else Right(())

/** Decorates a target with a bounded retry of `StorageError.Transient` results and nothing else
  * (law 7). A retried `upsert` is safe: it replaces properties with the same values, so a first
  * attempt that did apply is simply applied again. `claimScope` is retried too: a lost
  * acknowledgement shows up as `Verified` on the retry, and a lost `advancePointer` acknowledgement
  * as `AlreadyCurrent`. The counters record what happened.
  */
final class RetryingGraphTarget(inner: GraphTarget, policy: RetryPolicy) extends GraphTarget:
  private val lock = new Object
  private var retried = 0
  private var exhausted = 0

  def limits: GraphTargetLimits = inner.limits

  /** Retries performed so far (not counting first attempts). */
  def retries: Int = lock.synchronized(retried)

  /** Calls that still failed after the last attempt. */
  def exhaustedCalls: Int = lock.synchronized(exhausted)

  private def run[A](call: => Either[StorageError, A]): Either[StorageError, A] =
    @scala.annotation.tailrec
    def loop(attempt: Int): Either[StorageError, A] =
      call match
        case Left(e) if e.transient && attempt < policy.maxAttempts =>
          lock.synchronized { retried += 1 }
          policy.sleep(policy.delayBefore(attempt))
          loop(attempt + 1)
        case Left(e) if e.transient =>
          lock.synchronized { exhausted += 1 }
          Left(e)
        case other => other
    loop(1)

  def recordedScope: Either[StorageError, Option[GraphScope]] = run(inner.recordedScope)
  def claimScope(scope: GraphScope): Either[StorageError, GraphClaim] = run(inner.claimScope(scope))
  def inventory: Either[StorageError, GraphInventory] = run(inner.inventory)
  def upsert(scope: GraphScope, batch: GraphWriteBatch): Either[StorageError, GraphWriteResult] =
    run(inner.upsert(scope, batch))
  def currentPointer: Either[StorageError, Option[RunPointer]] = run(inner.currentPointer)
  def advancePointer(
      scope: GraphScope,
      expected: Option[RunPointer],
      next: RunPointer
  ): Either[StorageError, PointerStep] = run(inner.advancePointer(scope, expected, next))

/** An in-process graph target for contract tests: no network, no SDK. It enforces what the real
  * adapter must: the recorded scope guards every write, a batch is bounded, a relationship needs
  * both endpoints, and an ID never changes type or endpoints. A refused call changes nothing.
  *
  * Counters (all read-only to the outside):
  *   - `claimCalls`, `upsertCalls`, `pointerCalls`, `writeCalls` (their sum): every call that could
  *     write, whether it was applied or refused;
  *   - `recordsChanged`: records actually created or replaced (the pointer is not a record);
  *   - `readCalls`: `recordedScope`, `inventory` and `currentPointer` calls.
  *
  * `failNext` makes the next calls return a [[StorageError.Transient]] before they do anything, to
  * test the bounded retry.
  */
final class InMemoryGraphTarget(val limits: GraphTargetLimits = GraphTargetLimits.Default)
    extends GraphTarget:
  private val lock = new Object
  private var scope: Option[GraphScope] = None
  private val nodes = mutable.LinkedHashMap.empty[String, GraphNodeRecord]
  private val edges = mutable.LinkedHashMap.empty[String, GraphEdgeRecord]
  private var pointer: Option[RunPointer] = None
  private var claims = 0
  private var upserts = 0
  private var pointerSteps = 0
  private var changed = 0L
  private var reads = 0
  private var faults = 0
  private val batchSizes = ArrayBuffer.empty[Int]

  def claimCalls: Int = lock.synchronized(claims)
  def upsertCalls: Int = lock.synchronized(upserts)
  def pointerCalls: Int = lock.synchronized(pointerSteps)
  def writeCalls: Int = lock.synchronized(claims + upserts + pointerSteps)
  def recordsChanged: Long = lock.synchronized(changed)
  def readCalls: Int = lock.synchronized(reads)
  def sizesOfBatches: Vector[Int] = lock.synchronized(batchSizes.toVector)

  /** The next `n` calls of any kind fail with a transient error. */
  def failNext(n: Int): Unit = lock.synchronized { faults = n }

  def node(id: String): Option[GraphNodeRecord] = lock.synchronized(nodes.get(id))
  def edge(id: String): Option[GraphEdgeRecord] = lock.synchronized(edges.get(id))
  def nodeCount: Int = lock.synchronized(nodes.size)
  def edgeCount: Int = lock.synchronized(edges.size)

  private def transientFault: Option[StorageError] =
    if faults > 0 then
      faults -= 1
      Some(StorageError.Transient("graph target is throttling"))
    else None

  def recordedScope: Either[StorageError, Option[GraphScope]] = lock.synchronized {
    reads += 1
    transientFault.toLeft(scope)
  }

  def claimScope(wanted: GraphScope): Either[StorageError, GraphClaim] = lock.synchronized {
    claims += 1
    transientFault.toLeft(()).flatMap { _ =>
      scope match
        case None =>
          scope = Some(wanted)
          Right(GraphClaim.Claimed)
        case Some(recorded) => GraphTargets.compare(recorded, wanted).map(_ => GraphClaim.Verified)
    }
  }

  def inventory: Either[StorageError, GraphInventory] = lock.synchronized {
    reads += 1
    transientFault.toLeft(
      GraphInventory(
        nodes.view.mapValues(n =>
          InventoryNode(n.nodeType, n.contentHash, Some(n.propertyHashes))
        ).toMap,
        edges.view.mapValues(e =>
          InventoryEdge(e.edgeType, e.fromId, e.toId, e.contentHash, Some(e.propertyHashes))
        ).toMap
      )
    )
  }

  def currentPointer: Either[StorageError, Option[RunPointer]] = lock.synchronized {
    reads += 1
    transientFault.toLeft(pointer)
  }

  /** The compare-and-set (D-34 item 2). It compares GENERATIONS, never run IDs or window sets: the
    * stored pointer is replaced only when its generation is the one of `expected` (`None` meaning
    * no pointer), and `next` must be exactly one generation higher. So a pointer that went A to B
    * and back to A has a higher generation than the A that a slow load read, and that load's
    * advance is refused. A stored pointer that equals `next` (generation and load token included)
    * is left alone and reported as `AlreadyCurrent`: the retry of a write whose acknowledgement was
    * lost. When `expected` equals `next` the call re-asserts the pointer: it succeeds (as
    * `AlreadyCurrent`) only if the stored pointer is still exactly that one. A refused call changes
    * nothing.
    */
  def advancePointer(
      wanted: GraphScope,
      expected: Option[RunPointer],
      next: RunPointer
  ): Either[StorageError, PointerStep] = lock.synchronized {
    pointerSteps += 1
    transientFault.toLeft(()).flatMap(_ => guarded(wanted)).flatMap { _ =>
      def stale(stored: Option[RunPointer]) =
        Left(
          StorageError.StaleState(
            "neptune run pointer",
            expected.fold("no pointer")(_.describe),
            stored.fold("no pointer")(_.describe)
          )
        )
      if expected.contains(next) then
        if pointer == expected then Right(PointerStep.AlreadyCurrent) else stale(pointer)
      else if next.generation != expected.fold(1L)(_.generation + 1) then
        Left(
          StorageError.InvalidArgument(
            s"the next pointer generation ${next.generation} must follow the expected " +
              expected.fold("no pointer")(_.describe)
          )
        )
      else
        pointer match
          case Some(stored) if stored == next => Right(PointerStep.AlreadyCurrent)
          case stored if stored.map(_.generation) == expected.map(_.generation) =>
            pointer = Some(next)
            Right(PointerStep.Advanced)
          case stored => stale(stored)
    }
  }

  def upsert(wanted: GraphScope, batch: GraphWriteBatch): Either[StorageError, GraphWriteResult] =
    lock.synchronized {
      upserts += 1
      batchSizes += batch.size
      transientFault.toLeft(()).flatMap(_ => guarded(wanted)).flatMap(_ => checked(batch)).map(_ =>
        applyBatch(batch)
      )
    }

  private def guarded(wanted: GraphScope): Either[StorageError, Unit] = scope match
    case None => Left(StorageError.TargetNotClaimed("neptune graph target"))
    case Some(recorded) => GraphTargets.compare(recorded, wanted)

  private def show(s: String): String = ObjectStoreRules.show(s)

  private def checked(batch: GraphWriteBatch): Either[StorageError, Unit] =
    val nodeIds = batch.nodes.map(_.id)
    val edgeIds = batch.edges.map(_.id)
    if batch.size > limits.maxBatchRecords then
      Left(StorageError.TooLarge(
        "graph batch records",
        batch.size.toLong,
        limits.maxBatchRecords.toLong
      ))
    else if nodeIds.distinct.size != nodeIds.size || edgeIds.distinct.size != edgeIds.size then
      Left(StorageError.InvalidArgument("a graph batch may not repeat an ID"))
    else
      val typeClash = batch.nodes.collectFirst {
        case n if nodes.get(n.id).exists(_.nodeType != n.nodeType) => n
      }
      val edgeClash = batch.edges.collectFirst {
        case e
            if edges.get(e.id).exists(o =>
              o.edgeType != e.edgeType || o.fromId != e.fromId || o.toId != e.toId
            ) => e
      }
      val known = nodes.keySet ++ nodeIds
      val dangling = batch.edges.collectFirst {
        case e if !known.contains(e.fromId) || !known.contains(e.toId) => e
      }
      typeClash.map(n =>
        Left(StorageError.IntegrityFailure(s"node ${show(n.id)} already exists with another type"))
      ).orElse(edgeClash.map(e =>
        Left(
          StorageError.IntegrityFailure(
            s"relationship ${show(e.id)} already exists with another type or endpoint"
          )
        )
      )).orElse(dangling.map(e =>
        Left(
          StorageError.IntegrityFailure(
            s"relationship ${show(e.id)} has an endpoint that is not a node"
          )
        )
      )).getOrElse(Right(()))

  private def applyBatch(batch: GraphWriteBatch): GraphWriteResult =
    var nc, nu, ec, eu = 0
    batch.nodes.foreach { n =>
      nodes.get(n.id) match
        case None => nodes(n.id) = n; nc += 1
        case Some(o) =>
          // Like Neptune's bulk load, a write sets the properties it carries and removes none:
          // a property the record no longer has stays (see GraphDeletionPlan.propertyRemovals).
          val merged = GraphNodeRecord(o.nodeType, o.id, o.properties ++ n.properties)
          if merged.contentHash != o.contentHash then
            nodes(n.id) = merged
            nu += 1
    }
    batch.edges.foreach { e =>
      edges.get(e.id) match
        case None => edges(e.id) = e; ec += 1
        case Some(o) =>
          // the same merge as for nodes: set the properties carried, remove none
          val merged =
            GraphEdgeRecord(o.edgeType, o.id, o.fromId, o.toId, o.properties ++ e.properties)
          if merged.contentHash != o.contentHash then
            edges(e.id) = merged
            eu += 1
    }
    changed += nc + nu + ec + eu
    GraphWriteResult(nc, nu, ec, eu)
