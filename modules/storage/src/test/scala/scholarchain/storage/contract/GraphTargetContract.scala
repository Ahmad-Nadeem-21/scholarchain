package scholarchain.storage.contract

import scala.collection.immutable.SortedMap

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.{EdgeType, NodeType, RunScope}
import scholarchain.storage.StorageError
import scholarchain.storage.contract.Capability.*
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.neptune.*
import scholarchain.storage.neptune.PropValue.*

/** What [[GraphTargetContract]] needs from a graph write target under test. */
trait GraphTargetHarness:
  /** A target that has never been used: nothing claimed, no pointer, no records. */
  def target: GraphTarget

  /** The scope the cases claim. */
  def scope: GraphScope = GraphScope(DeploymentEnvironment.Dev, RunScope.Bounded)

  /** A scope that differs from [[scope]]. */
  def otherScope: GraphScope = GraphScope(DeploymentEnvironment.Dev, RunScope.Full)

  /** Makes the next `n` calls fail with `StorageError.Transient` ([[Capability.FaultInjection]]).
    */
  def failNext(n: Int): Unit = throw new UnsupportedOperationException("failNext")

  /** Pointer calls that reached the store, whether applied or refused ([[Capability.Counters]]). */
  def pointerCalls: Int = throw new UnsupportedOperationException("pointerCalls")

  /** Calls that could write ([[Capability.Counters]]). */
  def writeCalls: Int = throw new UnsupportedOperationException("writeCalls")

  /** Read calls: scope, inventory, pointer ([[Capability.Counters]]). */
  def readCalls: Int = throw new UnsupportedOperationException("readCalls")

  /** Records created or replaced ([[Capability.Counters]]). */
  def recordsChanged: Long = throw new UnsupportedOperationException("recordsChanged")

  /** Releases held resources. Never deletes graph data. */
  def cleanup(): Unit = ()

/** The in-process target as a credentialed target (it holds a writer connection), so the contract
  * covers the shape the real Neptune loader adapter must have (D-29 item 3).
  */
final class InMemoryCredentialedTarget(val inner: InMemoryGraphTarget)
    extends CredentialedGraphTarget:
  private val ref =
    CredentialRef.parse("arn:aws:iam::123456789012:role/scholarchain-test-graph-write").toOption.get
  val connection: WriterGraphConnection =
    new WriterGraphConnection(
      GraphEndpoint.parse("graph.example.internal:8182").toOption.get,
      WriterCredential(ref)
    )
  def limits: GraphTargetLimits = inner.limits
  def recordedScope: Either[StorageError, Option[GraphScope]] = inner.recordedScope
  def claimScope(scope: GraphScope): Either[StorageError, GraphClaim] = inner.claimScope(scope)
  def inventory: Either[StorageError, GraphInventory] = inner.inventory
  def upsert(scope: GraphScope, batch: GraphWriteBatch): Either[StorageError, GraphWriteResult] =
    inner.upsert(scope, batch)
  def currentPointer: Either[StorageError, Option[RunPointer]] = inner.currentPointer
  def advancePointer(
      scope: GraphScope,
      expected: Option[RunPointer],
      next: RunPointer
  ): Either[StorageError, PointerStep] = inner.advancePointer(scope, expected, next)

final class InMemoryGraphTargetHarness extends GraphTargetHarness:
  private val fake = new InMemoryGraphTarget()
  private val credentialed = new InMemoryCredentialedTarget(fake)
  def target: GraphTarget = credentialed
  override def failNext(n: Int): Unit = fake.failNext(n)
  override def pointerCalls: Int = fake.pointerCalls
  override def writeCalls: Int = fake.writeCalls
  override def readCalls: Int = fake.readCalls
  override def recordsChanged: Long = fake.recordsChanged

/** The graph write port contract (`GraphTarget` and `CredentialedGraphTarget`) as a reusable suite:
  * the scope claim (recording and refusal), the batched upsert (idempotent, atomic, never removes a
  * property), and the run pointer's generation compare-and-set (the first advance, the stale
  * conflict, the ABA case, the lost-acknowledgement retry recognised by generation AND load token).
  * The in-memory target runs it in `InMemoryGraphTargetContractSpec`; the Neptune adapter (step A4)
  * must pass the same cases through a `RequiresAws`-tagged live spec.
  *
  * Capability-gated cases (IGNORED by name on a harness that lacks the capability):
  *   - [[FaultInjection]]: the transient-fault cases and the two retry-decorator cases.
  *   - [[Counters]]: the call-counting case, and the secondary counters inside the retry cases.
  *   - [[PureRules]]: the reflection check that the port cannot remove or reset the pointer.
  *   - [[Costly]]: the over-limit batch (builds `maxBatchRecords + 1` records; a live adapter that
  *     failed to refuse it client-side would try to write them).
  *
  * Live caveat (open point for A4): every case needs a never-used, empty target, because the port
  * has no reset, clear or delete (law 10). A live harness must supply one graph per case, or run a
  * chosen subset once against a graph that infrastructure provisions empty; this suite never
  * deletes anything. The Neptune-specific shape of the claim (a single `ScopeClaim` node with
  * string properties `environment` and `runScope`, which the `recorded-scope-v1` read template
  * expects) belongs to the adapter's own live spec, not to this adapter-neutral suite.
  */
abstract class GraphTargetContract extends ContractSuite:

  /** A fresh harness with a never-used target. */
  protected def newHarness(): GraphTargetHarness

  private val RunA = "run:v1:" + "a" * 32
  private val RunB = "run:v1:" + "b" * 32
  private val RunC = "run:v1:" + "c" * 32

  private def token(run: String, generation: Long): String =
    s"token-$generation-${run.takeRight(4)}"

  /** A pointer of `run` at `generation`, with a token that differs per (run, generation). */
  private def pointer(run: String, generation: Long, windows: String*): RunPointer =
    RunPointer
      .of(run, windows.toVector, generation, token(run, generation))
      .fold(e => fail(e.message), identity)

  // the history used below: A (generation 1), then B (2), then C (3)
  private val A = pointer(RunA, 1, "2010-2014")
  private val B = pointer(RunB, 2, "2010-2014", "2015-2019")

  private def claimed(): (GraphTargetHarness, GraphTarget) =
    val h = newHarness()
    assert(h.target.claimScope(h.scope).isRight)
    (h, h.target)

  private def stale(r: Either[StorageError, PointerStep]): StorageError.StaleState = r match
    case Left(e: StorageError.StaleState) => e
    case other => fail(s"expected StaleState, got $other")

  private def props(entries: (String, PropValue)*): SortedMap[String, PropValue] =
    GraphProps.of(entries).fold(e => fail(e.message), identity)

  private val W1 = "dblp:work:contract-1"
  private val T1 = "openalex:T-contract-1"
  private def work(extra: (String, PropValue)*) =
    GraphNodeRecord(NodeType.Work, W1, props(("title", Text("A fictional title")) +: extra*))
  private def topic = GraphNodeRecord(NodeType.Topic, T1, props("name" -> Text("Graphs")))
  private def hasTopic(from: String = W1, to: String = T1) =
    GraphEdgeRecord(EdgeType.HasTopic, "ge:v1:" + "1" * 32, from, to, SortedMap.empty)

  // ------------------------------------------------------------------ the scope claim

  contractTest(
    "the scope claim is recorded once: Claimed, then Verified, and another scope is refused"
  ) {
    val h = newHarness()
    val t = h.target
    assert(t.recordedScope == Right(None))
    assert(t.claimScope(h.scope) == Right(GraphClaim.Claimed))
    assert(t.recordedScope == Right(Some(h.scope)))
    assert(t.claimScope(h.scope) == Right(GraphClaim.Verified))
    assert(t.claimScope(h.otherScope).left.exists(_.isInstanceOf[StorageError.ScopeMismatch]))
    assert(t.recordedScope == Right(Some(h.scope)), "a refused claim replaces nothing")
    assert(GraphTargets.verifyOrClaim(t, h.scope) == Right(GraphClaim.Verified))
    assert(GraphTargets.verify(t, h.scope).isRight)
    assert(GraphTargets.verify(t, h.otherScope).isLeft)
  }

  contractTest("an unclaimed target refuses a write with TargetNotClaimed and records nothing") {
    val h = newHarness()
    val t = h.target
    val batch = GraphWriteBatch(Vector(work()), Vector.empty)
    assert(t.upsert(h.scope, batch).left.exists(_.isInstanceOf[StorageError.TargetNotClaimed]))
    assert(t.recordedScope == Right(None))
    assert(t.inventory.exists(_.nodeCounts.isEmpty), "nothing was written")
    assert(GraphTargets.verify(
      t,
      h.scope
    ).left.exists(_.isInstanceOf[StorageError.TargetNotClaimed]))
  }

  contractTest("a credentialed target carries a writer connection that is redacted everywhere") {
    val h = newHarness()
    h.target match
      case c: CredentialedGraphTarget =>
        val shown = c.connection.toString + c.connection.credential.toString
        assert(!shown.contains("123456789012") && shown.contains("redacted"), shown)
        assert(c.claimScope(h.scope).isRight, "the connection does not weaken the scope guard")
        assert(c.upsert(h.otherScope, GraphWriteBatch(Vector(work()), Vector.empty)).isLeft)
      case other => fail(s"the target under test is not credentialed: ${other.getClass}")
  }

  // ------------------------------------------------------------------ upsert

  contractTest("an upsert creates records, and the same upsert again changes nothing") {
    val (h, t) = claimed()
    val batch = GraphWriteBatch(Vector(work(), topic), Vector(hasTopic()))
    assert(t.upsert(h.scope, batch) == Right(GraphWriteResult(2, 0, 1, 0)))
    assert(t.upsert(h.scope, batch) == Right(GraphWriteResult.Zero), "an idempotent rerun")
    val inv = ok(t.inventory)
    assert(inv.nodeCounts == Map("Work" -> 1L, "Topic" -> 1L))
    assert(inv.nodes(W1).contentHash == work().contentHash)
    assert(inv.nodes(W1).propertyHashes.contains(work().propertyHashes), "property hashes reported")
    assert(inv.edges.values.map(_.edgeType.wire).toSet == Set("HAS_TOPIC"))
  }

  contractTest(
    "an upsert sets the properties it carries and removes none (a merge, never a replace)"
  ) {
    val (h, t) = claimed()
    ok(t.upsert(h.scope, GraphWriteBatch(Vector(work("year" -> Whole(2020))), Vector.empty)))
    val narrower = GraphWriteBatch(Vector(work()), Vector.empty)
    assert(ok(t.upsert(h.scope, narrower)) == GraphWriteResult.Zero, "nothing new to set")
    val held = ok(t.inventory).nodes(W1)
    assert(
      held.propertyHashes.exists(_.contains("year")),
      "the stale property stays, and is reported"
    )
    val changed = GraphWriteBatch(Vector(work("year" -> Whole(2021))), Vector.empty)
    assert(ok(t.upsert(h.scope, changed)) == GraphWriteResult(0, 1, 0, 0))
  }

  contractTest(
    "a relationship with an endpoint that is not a node is refused and the batch writes nothing"
  ) {
    val (h, t) = claimed()
    val batch = GraphWriteBatch(Vector(work()), Vector(hasTopic()))
    assert(t.upsert(h.scope, batch).left.exists(_.isInstanceOf[StorageError.IntegrityFailure]))
    assert(
      ok(t.inventory).nodeCounts.isEmpty,
      "the valid node of the refused batch was not written"
    )
  }

  contractTest("an ID never changes type or endpoints, and a batch may not repeat an ID") {
    val (h, t) = claimed()
    ok(t.upsert(h.scope, GraphWriteBatch(Vector(work(), topic), Vector(hasTopic()))))
    val retyped = GraphNodeRecord(NodeType.Venue, W1, props("name" -> Text("V")))
    assert(
      t.upsert(h.scope, GraphWriteBatch(Vector(retyped), Vector.empty)).left.exists(
        _.isInstanceOf[StorageError.IntegrityFailure]
      )
    )
    val moved = hasTopic(to = W1)
    assert(
      t.upsert(h.scope, GraphWriteBatch(Vector.empty, Vector(moved))).left.exists(
        _.isInstanceOf[StorageError.IntegrityFailure]
      )
    )
    assert(
      t.upsert(h.scope, GraphWriteBatch(Vector(work(), work()), Vector.empty)).left.exists(
        _.isInstanceOf[StorageError.InvalidArgument]
      )
    )
    assert(ok(t.inventory).nodes(W1).nodeType == NodeType.Work, "the original type stands")
  }

  contractTest("a batch over the target's bound is refused as a whole", Costly) {
    val (h, t) = claimed()
    val n = t.limits.maxBatchRecords + 1
    val nodes = (1 to n).toVector.map(i =>
      GraphNodeRecord(NodeType.Topic, s"openalex:T-bulk-$i", props("name" -> Text("t")))
    )
    assert(t.upsert(h.scope, GraphWriteBatch(nodes, Vector.empty)).left.exists(
      _.isInstanceOf[StorageError.TooLarge]
    ))
    assert(ok(t.inventory).nodeCounts.isEmpty)
  }

  // ------------------------------------------------------------------ the run pointer (CAS)

  contractTest(
    "a target with no pointer reads None; the first advance expects None and stores generation 1"
  ) {
    val (h, t) = claimed()
    assert(t.currentPointer == Right(None))
    assert(t.advancePointer(h.scope, None, A) == Right(PointerStep.Advanced))
    assert(t.currentPointer == Right(Some(A)))
  }

  contractTest("an advance succeeds only when the stored generation is the expected one") {
    val (h, t) = claimed()
    assert(t.advancePointer(h.scope, None, A).isRight)
    assert(t.advancePointer(h.scope, Some(A), B) == Right(PointerStep.Advanced))
    assert(t.currentPointer == Right(Some(B)))
  }

  contractTest("the next pointer must be exactly one generation above the expected one") {
    val (h, t) = claimed()
    val skipped = pointer(RunB, 5, "2010-2014")
    val first = t.advancePointer(h.scope, None, skipped)
    assert(first.left.exists(_.isInstanceOf[StorageError.InvalidArgument]), first.toString)
    assert(t.currentPointer == Right(None))
    assert(t.advancePointer(h.scope, None, A).isRight)
    val same = t.advancePointer(h.scope, Some(A), pointer(RunB, 1, "2010-2014"))
    assert(same.left.exists(_.isInstanceOf[StorageError.InvalidArgument]), same.toString)
    assert(t.currentPointer == Right(Some(A)))
  }

  contractTest("a stale expected value is a typed conflict and changes nothing (no overwrite)") {
    val (h, t) = claimed()
    assert(t.advancePointer(h.scope, None, A).isRight)
    // another loader already moved A to B; this one still thinks the pointer is A
    assert(t.advancePointer(h.scope, Some(A), B).isRight)
    val e = stale(t.advancePointer(h.scope, Some(A), pointer(RunC, 2)))
    assert(e.where == "neptune run pointer" && e.expected == A.describe && e.actual == B.describe)
    assert(e.message.forall(c => c >= 0x20 && c <= 0x7e), e.message)
    assert(t.currentPointer == Right(Some(B)), "the racing pointer is intact")
    // expecting None when a pointer exists
    val none = stale(t.advancePointer(h.scope, None, pointer(RunC, 1)))
    assert(none.expected == "no pointer" && none.actual == B.describe)
    // expecting a pointer when there is none
    val (h2, fresh) = claimed()
    val missing = stale(fresh.advancePointer(h2.scope, Some(A), B))
    assert(missing.expected == A.describe && missing.actual == "no pointer")
    assert(fresh.currentPointer == Right(None))
  }

  contractTest(
    "ABA: X reads A (g), Y moves A to B, W moves B to A (g+2); X's advance fails, A (g+2) stays"
  ) {
    val (h, t) = claimed()
    val a1 = pointer(RunA, 1, "2010-2014")
    assert(t.advancePointer(h.scope, None, a1).isRight)
    // X reads the pointer: run A, generation 1. It is about to load run C.
    val xRead = t.currentPointer.toOption.flatten
    assert(xRead.contains(a1))
    // Y moves A to B, then W reloads A and moves B to A. The pointer names run A again, with the
    // same run ID and window set as when X read it, but it is another pointer: generation 3.
    val b2 = pointer(RunB, 2, "2010-2014")
    val a3 = RunPointer
      .of(RunA, Vector("2010-2014"), 3L, "token-w-0003")
      .fold(e => fail(e.message), identity)
    assert(t.advancePointer(h.scope, Some(a1), b2) == Right(PointerStep.Advanced))
    assert(t.advancePointer(h.scope, Some(b2), a3) == Right(PointerStep.Advanced))
    assert(a3.runId == a1.runId && a3.windows == a1.windows && a3 != a1)
    // X's compare-and-set still expects the pointer it read (A, generation 1)
    val xNext = pointer(RunC, 2, "2010-2014")
    val e = stale(t.advancePointer(h.scope, xRead, xNext))
    assert(e.expected == a1.describe && e.actual == a3.describe, e.message)
    assert(t.currentPointer == Right(Some(a3)), "the pointer is still (A, generation 3)")
  }

  contractTest(
    "an advance to the pointer that is already stored is a no-op, whatever was expected"
  ) {
    val (h, t) = claimed()
    assert(t.advancePointer(h.scope, None, A).isRight)
    // the rerun of a run that is already current re-asserts the pointer it read
    assert(t.advancePointer(h.scope, Some(A), A) == Right(PointerStep.AlreadyCurrent))
    // a retry after a lost acknowledgement: the first attempt applied, the retry still expects A
    assert(t.advancePointer(h.scope, Some(A), B).isRight)
    assert(t.advancePointer(h.scope, Some(A), B) == Right(PointerStep.AlreadyCurrent))
    assert(t.currentPointer == Right(Some(B)))
  }

  contractTest(
    "a lost-acknowledgement retry is recognised by generation AND load token, never by run ID"
  ) {
    val (h, t) = claimed()
    assert(t.advancePointer(h.scope, None, A).isRight)
    // a DIFFERENT load of the same run and windows (another token) is not "already current"
    val sameRunOtherLoad = RunPointer.of(RunB, B.windows, 2L, "token-other-load").toOption.get
    assert(t.advancePointer(h.scope, Some(A), B).isRight)
    val r = stale(t.advancePointer(h.scope, Some(A), sameRunOtherLoad))
    assert(r.actual == B.describe)
    assert(t.currentPointer == Right(Some(B)), "the first load's pointer is intact")
    // re-asserting a pointer that is no longer the stored one is a conflict, not a no-op
    val reassert = stale(t.advancePointer(h.scope, Some(A), A))
    assert(reassert.actual == B.describe)
  }

  contractTest("an advance is refused with no effect when the scope is absent or different") {
    val h0 = newHarness()
    val unclaimed = h0.target
    assert(
      unclaimed
        .advancePointer(h0.scope, None, A)
        .left
        .exists(_.isInstanceOf[StorageError.TargetNotClaimed])
    )
    assert(unclaimed.currentPointer == Right(None))
    val (h, t) = claimed()
    assert(
      t.advancePointer(
        h.otherScope,
        None,
        A
      ).left.exists(_.isInstanceOf[StorageError.ScopeMismatch])
    )
    assert(t.currentPointer == Right(None))
  }

  contractTest(
    "a transient fault changes nothing, and the pointer is moved by no other method",
    FaultInjection
  ) {
    val (h, t) = claimed()
    h.failNext(1)
    assert(t.advancePointer(h.scope, None, A).left.exists(_.transient))
    assert(t.currentPointer == Right(None))
    // claimScope, upsert and inventory leave the pointer alone
    assert(t.advancePointer(h.scope, None, A).isRight)
    assert(t.claimScope(h.scope) == Right(GraphClaim.Verified))
    assert(t.upsert(h.scope, GraphWriteBatch(Vector.empty, Vector.empty)).isRight)
    assert(t.inventory.isRight)
    assert(t.currentPointer == Right(Some(A)))
  }

  contractTest(
    "calls are counted: a pointer call is a write call, a pointer read is a read",
    Counters
  ) {
    val (h, t) = claimed()
    val writes = h.writeCalls
    val reads = h.readCalls
    t.advancePointer(h.scope, None, A)
    t.advancePointer(h.scope, None, pointer(RunB, 1, "2010-2014")) // refused, still a write call
    t.currentPointer
    assert(h.pointerCalls == 2 && h.writeCalls == writes + 2 && h.readCalls == reads + 1)
    assert(h.recordsChanged == 0L, "the pointer is not a record")
  }

  contractTest("the write port can neither remove nor reset the pointer", PureRules) {
    val names = classOf[GraphTarget].getMethods.map(_.getName.toLowerCase).toSet
    val bad =
      Set("delete", "remove", "clear", "truncate", "drop", "purge", "destroy", "wipe", "reset")
    assert(names.forall(n => !bad.exists(n.contains)), names.toString)
    assert(names.contains("advancepointer") && names.contains("currentpointer"))
  }

  // ------------------------------------------------------------------ bounded retry (law 7)

  contractTest(
    "the retrying decorator retries a transient advance and reports a lost acknowledgement as such",
    FaultInjection,
    Counters
  ) {
    val (h, inner) = claimed()
    val retrying = new RetryingGraphTarget(inner, RetryPolicy.NoWait)
    h.failNext(2)
    assert(retrying.advancePointer(h.scope, None, A) == Right(PointerStep.Advanced))
    assert(retrying.retries == 2 && h.pointerCalls == 3)
    // an acknowledgement lost after the write: the next attempt finds next already stored
    assert(retrying.advancePointer(h.scope, None, A) == Right(PointerStep.AlreadyCurrent))
    // a conflict is final, never retried
    val before = retrying.retries
    assert(
      retrying
        .advancePointer(h.scope, None, pointer(RunB, 1, "2010-2014"))
        .left
        .exists(_.isInstanceOf[StorageError.StaleState])
    )
    assert(retrying.retries == before)
    assert(inner.currentPointer == Right(Some(A)))
  }

  contractTest(
    "a fault that outlasts the bound is returned as Transient and the pointer is untouched",
    FaultInjection,
    Counters
  ) {
    val (h, inner) = claimed()
    val retrying = new RetryingGraphTarget(inner, RetryPolicy.NoWait)
    h.failNext(100)
    val r = retrying.advancePointer(h.scope, None, A)
    assert(r.left.exists(_.transient))
    assert(h.pointerCalls == RetryPolicy.NoWait.maxAttempts && retrying.exhaustedCalls == 1)
    h.failNext(0)
    assert(inner.currentPointer == Right(None))
  }
