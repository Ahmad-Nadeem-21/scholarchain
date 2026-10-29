package scholarchain.storage.neptune

import scala.collection.immutable.SortedMap
import scala.collection.mutable.ArrayBuffer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.{EdgeType, NodeType, RunScope}
import scholarchain.storage.Fixtures
import scholarchain.storage.Fixtures.SparkRun
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{GraphLoadLedger, RetryPolicy}
import scholarchain.storage.neptune.NeptuneFixtures.*
import scholarchain.storage.s3.{
  InMemoryObjectStore,
  KeyLayout,
  ListPage,
  ObjectHead,
  ObjectRef,
  ObjectStore,
  ObjectStoreLimits,
  PutOutcome,
  StoredObject
}

/** The Neptune run loader end to end against in-memory stores: gates, D-05 scope refusal with zero
  * writes, idempotent reload, deletion plans, bounded retry.
  */
class NeptuneRunLoaderSpec extends AnyFunSuite:

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private val Dev = GraphScope(DeploymentEnvironment.Dev, RunScope.Bounded)

  private def loader(
      nr: NeptuneRun,
      target: GraphTarget,
      layout: KeyLayout = Fixtures.layout(),
      rows: GraphRowSource = null
  ) =
    new NeptuneRunLoader(
      nr.run.store,
      if rows == null then nr.rows else rows,
      target,
      layout,
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.NoWait
    )

  private def load(nr: NeptuneRun, target: GraphTarget) =
    loader(nr, target).load(nr.run.outputRoot).result

  /** The target saw no call that could write, and holds nothing. */
  private def assertUntouched(t: InMemoryGraphTarget): Unit =
    assert(t.writeCalls == 0, "no claim and no upsert call")
    assert(t.recordsChanged == 0 && t.nodeCount == 0 && t.edgeCount == 0)

  // ------------------------------------------------------------------ the happy path

  test("a complete bounded run is written: scope claimed, nodes and relationships created") {
    val nr = neptuneRun()
    val t = new InMemoryGraphTarget()
    val r = ok(load(nr, t))
    assert(r.runId == nr.run.runId && r.targetScope == GraphClaim.Claimed)
    assert(r.nodes == ChangeCounts(12, 0, 0) && r.edges == ChangeCounts(15, 0, 0))
    assert(r.batches == 2 && r.retries == 0)
    assert(t.nodeCount == 12 && t.edgeCount == 15 && t.recordsChanged == 27)
    assert(t.recordedScope == Right(Some(Dev)))
    assert(r.notLoaded.map(_._1).toSet == Set("components/members", "communities/members"))
    assert(r.windows == Vector(WindowKey))
    assert(t.node(R1).exists(_.nodeType == NodeType.Researcher), "the Spark ID is the node ID")
  }

  test("the stored COAUTHORED_WITH edges are traceable: endpoints exist, evidence works exist") {
    val nr = neptuneRun()
    val t = new InMemoryGraphTarget()
    ok(load(nr, t))
    val inv = ok(t.inventory)
    val coauthor = inv.edges.filter(_._2.edgeType == EdgeType.CoauthoredWith)
    assert(coauthor.size == 2)
    coauthor.foreach { (id, e) =>
      assert(inv.nodes.get(e.fromId).exists(_.nodeType == NodeType.Researcher))
      assert(inv.nodes.get(e.toId).exists(_.nodeType == NodeType.Researcher))
      val rec = t.edge(id).get
      val works = ujson.read(rec.properties("representativeWorkIdsJson").cell).arr.map(_.str)
      assert(works.nonEmpty && works.forall(w =>
        inv.nodes.get(w).exists(_.nodeType == NodeType.Work)
      ))
    }
  }

  test("the loader reads the manifest, the run files and the listed tables, and nothing else") {
    val nr = neptuneRun()
    ok(load(nr, new InMemoryGraphTarget()))
    assert(nr.rows.reads.toSet == NeptuneTables.All.filter(_.loaded).map(_.name).toSet)
    assert(!nr.rows.reads.contains("components/members"))
  }

  // ------------------------------------------------------------------ idempotency

  test("reloading the same run writes nothing: zero changes, no write call, empty deletion plan") {
    val nr = neptuneRun()
    val t = new InMemoryGraphTarget()
    ok(load(nr, t))
    val writes = t.writeCalls
    val changed = t.recordsChanged
    val again = ok(load(nr, t))
    assert(again.nodes == ChangeCounts(0, 0, 12) && again.edges == ChangeCounts(0, 0, 15))
    assert(again.targetScope == GraphClaim.Verified)
    assert(t.writeCalls == writes, "an unchanged rerun makes no claim and no upsert call")
    assert(t.recordsChanged == changed)
    assert(again.batches == 0 && again.bulkPlan.isEmpty)
    assert(again.deletionPlan.isEmpty && again.deletionPlan.requiresHumanApproval)
    assert(again.deletionPlan.propertyRemovals.isEmpty, "no property removals either")
    assert(t.nodeCount == 12 && t.edgeCount == 15, "no duplicates")
  }

  test("a rerun after a half-finished load writes only what is missing") {
    val nr = neptuneRun()
    val t = new InMemoryGraphTarget()
    // a first load that died after the nodes: write the nodes through the port by hand
    ok(t.claimScope(Dev))
    val graph = ok(
      new GraphRunDecoder(nr.run.runId, Fixtures.Snapshot).decode(
        ok(NeptuneManifestReader.parse(ujson.write(manifestJson(nr.run, nr.tables)))),
        ok(scholarchain.storage.s3.S3Location.parse(nr.run.outputRoot)),
        nr.rows
      )
    )
    ok(t.upsert(Dev, GraphWriteBatch(graph.nodes, Vector.empty)))
    val r = ok(load(nr, t))
    assert(r.nodes == ChangeCounts(0, 0, 12) && r.edges == ChangeCounts(15, 0, 0))
    assert(t.nodeCount == 12 && t.edgeCount == 15)
  }

  // ------------------------------------------------------------------ D-05: scope refusal

  test("a bounded run is refused by a target claimed for full, and nothing is written (D-05)") {
    val nr = neptuneRun()
    val t = new InMemoryGraphTarget()
    ok(t.claimScope(GraphScope(DeploymentEnvironment.Dev, RunScope.Full)))
    val before = t.writeCalls
    err(load(nr, t)) match
      case StorageError.ScopeMismatch(where, expected, recorded) =>
        assert(where.contains("runScope") && expected == "bounded" && recorded == "full")
      case other => fail(s"wrong result: $other")
    assert(t.writeCalls == before, "a refusal makes no claim and no upsert call")
    assert(t.recordsChanged == 0 && t.nodeCount == 0 && t.edgeCount == 0 && t.upsertCalls == 0)
  }

  test("a full run is refused by a target claimed for bounded, and nothing is written") {
    val nr = neptuneRun(scope = "full")
    val t = new InMemoryGraphTarget()
    ok(t.claimScope(Dev))
    val before = t.writeCalls
    val e = err(loader(nr, t, Fixtures.layout(RunScope.Full)).load(nr.run.outputRoot).result)
    assert(e.isInstanceOf[StorageError.ScopeMismatch])
    assert(t.writeCalls == before && t.recordsChanged == 0 && t.nodeCount == 0)
  }

  test("a target claimed for another environment refuses the load, and nothing is written") {
    val nr = neptuneRun()
    val t = new InMemoryGraphTarget()
    ok(t.claimScope(GraphScope(DeploymentEnvironment.Staging, RunScope.Bounded)))
    val before = t.writeCalls
    err(load(nr, t)) match
      case StorageError.ScopeMismatch(where, expected, recorded) =>
        assert(where.contains("environment") && expected == "dev" && recorded == "staging")
      case other => fail(s"wrong result: $other")
    assert(t.writeCalls == before && t.recordsChanged == 0 && t.nodeCount == 0)
  }

  test(
    "a manifest whose runScope differs from the loader's scope is refused before any target call"
  ) {
    val nr = neptuneRun(scope = "full")
    val t = new InMemoryGraphTarget()
    assert(err(load(nr, t)).isInstanceOf[StorageError.ScopeMismatch])
    assertUntouched(t)
    assert(t.readCalls == 0, "not even a read")
    assert(nr.rows.reads.isEmpty, "no table is read")
  }

  test("bounded and full runs load into separate graphs and never share one") {
    val bounded = neptuneRun(scope = "bounded")
    val full = neptuneRun(scope = "full", attempt = 2)
    val tb = new InMemoryGraphTarget()
    val tf = new InMemoryGraphTarget()
    ok(load(bounded, tb))
    ok(loader(full, tf, Fixtures.layout(RunScope.Full)).load(full.run.outputRoot).result)
    assert(tb.recordedScope == Right(Some(Dev)))
    assert(tf.recordedScope == Right(Some(GraphScope(DeploymentEnvironment.Dev, RunScope.Full))))
    assert(err(load(full, tb)).isInstanceOf[StorageError.ScopeMismatch])
  }

  test(
    "the target itself refuses a write for another scope, with no effect (second line of defence)"
  ) {
    val t = new InMemoryGraphTarget()
    ok(t.claimScope(Dev))
    val other = GraphScope(DeploymentEnvironment.Dev, RunScope.Full)
    val node = GraphNodeRecord(NodeType.Topic, Topic1, SortedMap.empty)
    assert(err(t.upsert(
      other,
      GraphWriteBatch(Vector(node), Vector.empty)
    )).isInstanceOf[StorageError.ScopeMismatch])
    assert(t.nodeCount == 0 && t.recordsChanged == 0)
    val fresh = new InMemoryGraphTarget()
    assert(err(fresh.upsert(
      Dev,
      GraphWriteBatch(Vector(node), Vector.empty)
    )).isInstanceOf[StorageError.TargetNotClaimed])
  }

  // ------------------------------------------------------------------ gates: status and marker

  test("a run that is not COMPLETE is refused with no target call and no table read") {
    val nr = neptuneRun(status = "COMPLETED_WITH_INVARIANT_FAILURES", loadable = false)
    val t = new InMemoryGraphTarget()
    assert(err(load(nr, t)).isInstanceOf[StorageError.NotLoadable])
    assertUntouched(t)
    assert(t.readCalls == 0 && nr.rows.reads.isEmpty)
  }

  test("a COMPLETE run that is not loadable is refused") {
    val nr = neptuneRun(manifestEdit = o => o("loadable") = false)
    val t = new InMemoryGraphTarget()
    assert(err(load(nr, t)).isInstanceOf[StorageError.Invalid], "loadable disagrees with runStatus")
    assertUntouched(t)
  }

  test("a run without its _RUN_SUCCESS marker is refused with no target call") {
    val nr = neptuneRun(withMarker = false)
    val t = new InMemoryGraphTarget()
    err(load(nr, t)) match
      case StorageError.NotLoadable(reason) => assert(reason.contains("_RUN_SUCCESS"))
      case other => fail(s"wrong result: $other")
    assertUntouched(t)
    assert(t.readCalls == 0 && nr.rows.reads.isEmpty)
  }

  test("the marker name is fixed: a manifest that names another marker is refused") {
    val nr = neptuneRun(manifestEdit = o => o("completionMarker") = "DONE")
    val t = new InMemoryGraphTarget()
    assert(err(load(nr, t)).isInstanceOf[StorageError.Invalid])
    assertUntouched(t)
  }

  test("a manifest that waives the marker is refused") {
    val nr = neptuneRun(manifestEdit = o => o("requiresCompletionMarker") = false)
    assert(err(load(nr, new InMemoryGraphTarget())).isInstanceOf[StorageError.Invalid])
  }

  test("a manifest copied to another run directory is refused") {
    val nr = neptuneRun()
    val other = Fixtures.sparkRun(attempt = 5)
    val bytes = ujson.write(manifestJson(nr.run, nr.tables), indent = 2)
    Fixtures.write(other.store, other.key("load-manifests/neptune.json"), bytes)
    val t = new InMemoryGraphTarget()
    val l = new NeptuneRunLoader(
      other.store,
      nr.rows,
      t,
      Fixtures.layout(),
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.NoWait
    )
    assert(err(l.load(other.outputRoot).result).isInstanceOf[StorageError.IntegrityFailure])
    assertUntouched(t)
  }

  test("a missing neptune.json is NotFound") {
    val run = Fixtures.sparkRun()
    val t = new InMemoryGraphTarget()
    val l = new NeptuneRunLoader(
      run.store,
      new InMemoryGraphRowSource(Map.empty),
      t,
      Fixtures.layout(),
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.NoWait
    )
    assert(err(l.load(run.outputRoot).result).isInstanceOf[StorageError.NotFound])
    assertUntouched(t)
  }

  // ------------------------------------------------------------------ run files (D-13, D-14)

  test("input snapshot labels must equal the metrics snapshot label") {
    val nr = neptuneRun(metricsSnapshot = "2024-07-01")
    val t = new InMemoryGraphTarget()
    assert(err(load(nr, t)).isInstanceOf[StorageError.Invalid])
    assertUntouched(t)
  }

  test("an input snapshot that is not the label#kind form is refused") {
    val nr = neptuneRun(inputSnapshots = Vector("2024-06-01+2024-06-02#works"))
    val t = new InMemoryGraphTarget()
    assert(err(load(nr, t)).isInstanceOf[StorageError.Invalid])
    assertUntouched(t)
  }

  // ------------------------------------------------------------------ validation refusals write nothing

  test("a coauthor edge to an unloaded researcher refuses the whole run and writes nothing") {
    val stranger = scholarchain.core.ids.ResearcherId
      .unlinked(
        IdentityPolicy,
        scholarchain.core.ids.MentionId.of("dblp:journals/sc/Zeta13", 1).fold(identity, identity)
      )
      .fold(identity, identity)
    val nr = neptuneRun(edit =
      ofTable("edges/coauthor")(es =>
        es :+ coauthorRow(
          Fixtures.sparkRun(),
          R1,
          stranger,
          Vector(W1),
          count = 1,
          first = 2011,
          last = 2011
        )
      )
    )
    val t = new InMemoryGraphTarget()
    err(load(nr, t)) match
      case StorageError.Invalid(_, ps) =>
        assert(ps.exists(_.contains("not a loaded Researcher")), ps.toString)
      case other => fail(s"wrong result: $other")
    assertUntouched(t)
  }

  test("a row without provenance refuses the whole run and writes nothing") {
    val nr = neptuneRun(edit = dropWorkProvenance)
    val t = new InMemoryGraphTarget()
    assert(err(load(nr, t)).isInstanceOf[StorageError.Invalid])
    assertUntouched(t)
  }

  private def dropWorkProvenance(t: Tables): Tables =
    val row = copyRow(t("nodes/works")(0))
    row.value.remove("provenance")
    t.updated("nodes/works", t("nodes/works").updated(0, row))

  private def ofTable(table: String)(f: Vector[ujson.Obj] => Vector[ujson.Obj])(t: Tables): Tables =
    t.updated(table, f(t(table)))

  // ------------------------------------------------------------------ conflicts with the target

  test(
    "a node ID that exists in the graph with another label is refused, nothing more is written"
  ) {
    val nr = neptuneRun()
    val t = new InMemoryGraphTarget()
    ok(t.claimScope(Dev))
    ok(t.upsert(
      Dev,
      GraphWriteBatch(Vector(GraphNodeRecord(NodeType.Venue, R1, SortedMap.empty)), Vector.empty)
    ))
    val calls = t.upsertCalls
    assert(err(load(nr, t)).isInstanceOf[StorageError.IntegrityFailure])
    assert(t.upsertCalls == calls && t.nodeCount == 1)
  }

  test("a relationship ID that exists with other endpoints is refused") {
    val nr = neptuneRun()
    val t = new InMemoryGraphTarget()
    ok(load(nr, t))
    val edge = t.edge(nr.tables("edges/published_in")(0)("edgeId").str).get
    val other = neptuneRun(attempt = 3)
    // same edge ID, endpoints swapped in the target is not constructible through the port, so the
    // check is exercised on the comparison itself
    val inv = ok(t.inventory)
    val clash = inv.copy(edges = inv.edges.updated(edge.id, inv.edges(edge.id).copy(toId = Inst1)))
    val graph = ok(
      new GraphRunDecoder(other.run.runId, Fixtures.Snapshot).decode(
        ok(NeptuneManifestReader.parse(ujson.write(manifestJson(other.run, other.tables)))),
        ok(scholarchain.storage.s3.S3Location.parse(other.run.outputRoot)),
        other.rows
      )
    )
    assert(GraphDelta.compute(
      clash,
      graph
    ).left.exists(_.isInstanceOf[StorageError.IntegrityFailure]))
  }

  // ------------------------------------------------------------------ deletion plans (D-03)

  test("a relationship that the next run no longer has is planned for deletion, not deleted") {
    val a = neptuneRun()
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val removed = a.tables("edges/coauthor")(1)("edgeId").str
    val b = neptuneRun(attempt = 2, edit = ofTable("edges/coauthor")(_.take(1)))
    val r = ok(load(b, t))
    val plan = r.deletionPlan
    assert(plan.edgeDeletions.map(_.id) == Vector(removed))
    assert(plan.nodeDeletions.isEmpty)
    assert(
      plan.edgeDeletions.head.kind == "relationship" && plan.edgeDeletions.head.label == "COAUTHORED_WITH"
    )
    assert(plan.edgeDeletions.head.fromId.isDefined && plan.edgeDeletions.head.toId.isDefined)
    assert(t.edge(removed).isDefined, "the edge is still in the graph")
    assert(t.edgeCount == 15 && t.nodeCount == 12)
    assert(plan.before.totalEdges == 15 && plan.afterLoad.totalEdges == 15)
    assert(plan.expectedAfter.totalEdges == 14 && plan.expectedAfter.totalNodes == 12)
    assert(plan.expectedAfter.edges("COAUTHORED_WITH") == 1)
    assert(plan.beforeDigest != plan.expectedAfterDigest)
    assert(plan.requiresHumanApproval)
  }

  test("a node that the next run no longer has is planned for deletion with its relationships") {
    val a = neptuneRun()
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val b = neptuneRun(
      attempt = 2,
      edit = tables =>
        tables.updated("nodes/topics", Vector.empty).updated("edges/has_topic", Vector.empty)
    )
    val plan = ok(load(b, t)).deletionPlan
    assert(plan.nodeDeletions.map(_.id) == Vector(Topic1))
    assert(
      plan.edgeDeletions.map(_.label).toSet == Set("HAS_TOPIC") && plan.edgeDeletions.size == 2
    )
    assert(t.node(Topic1).isDefined && t.nodeCount == 12 && t.edgeCount == 15)
    assert(plan.expectedAfter.totalNodes == 11 && plan.expectedAfter.totalEdges == 13)
  }

  test(
    "a second run of the same content with another run ID replaces provenance and plans no deletion"
  ) {
    val a = neptuneRun()
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val r = ok(load(neptuneRun(attempt = 2), t))
    // derived rows (3 researchers, 2 works, every relationship) carry the run ID; the 7
    // pass-through nodes keep their upstream provenance and are unchanged
    assert(r.nodes == ChangeCounts(0, 5, 7) && r.edges == ChangeCounts(0, 15, 0))
    assert(r.deletionPlan.isEmpty)
    assert(t.node(R1).get.properties("prov_runId").cell != a.run.runId)
  }

  test(
    "the deletion plan is data: its JSON has the version, the approval flag, digests and entries"
  ) {
    val a = neptuneRun()
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val removed = a.tables("edges/coauthor")(1)("edgeId").str
    val b = neptuneRun(attempt = 2, edit = ofTable("edges/coauthor")(_.take(1)))
    val json = ok(load(b, t)).deletionPlan.toJson
    assert(json("planVersion").str == "neptune-deletion-plan-v3")
    assert(json("propertyRemovals").arr.isEmpty, "this plan removes no properties")
    assert(json("requiresHumanApproval").bool && json("runScope").str == "bounded")
    assert(json("environment").str == "dev")
    assert(json("beforeDigest").str.startsWith("sha256:") && json(
      "expectedAfterDigest"
    ).str.startsWith("sha256:"))
    assert(json("relationshipDeletions").arr.map(_("id").str).toVector == Vector(removed))
    assert(json("before")("totalRelationships").num == 15 && json("expectedAfter")(
      "totalRelationships"
    ).num == 14)
  }

  test("an unchanged rerun's before, afterLoad and expectedAfter inventories are identical") {
    val a = neptuneRun()
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val plan = ok(load(a, t)).deletionPlan
    assert(
      plan.beforeDigest == plan.afterLoadDigest && plan.afterLoadDigest == plan.expectedAfterDigest
    )
  }

  test("a refused run produces no deletion plan at all") {
    val nr = neptuneRun(withMarker = false)
    assert(load(nr, new InMemoryGraphTarget()).isLeft)
  }

  test("the write port has no delete, truncate or clear") {
    val names = classOf[GraphTarget].getMethods.map(_.getName.toLowerCase).toSet
    val cls = classOf[InMemoryGraphTarget].getMethods.map(_.getName.toLowerCase).toSet
    val bad = Set("delete", "remove", "clear", "truncate", "drop", "purge", "destroy", "wipe")
    assert(names.forall(n => !bad.exists(n.contains)), names.toString)
    assert(cls.forall(n => !bad.exists(n.contains)), cls.toString)
  }

  // ------------------------------------------------------------------ batching and retry (law 7)

  test("writes are bounded batches and every node batch precedes every relationship batch") {
    val nr = neptuneRun()
    val t = new InMemoryGraphTarget(GraphTargetLimits(5))
    val r = ok(load(nr, t))
    assert(t.sizesOfBatches.forall(_ <= 5), t.sizesOfBatches.toString)
    assert(r.batches == 3 + 3 && t.sizesOfBatches == Vector(5, 5, 2, 5, 5, 5))
    assert(t.nodeCount == 12 && t.edgeCount == 15)
  }

  /** Fails the first `n` upserts with a transient error, then delegates. */
  private final class FlakyUpsert(inner: InMemoryGraphTarget, var n: Int) extends GraphTarget:
    def limits = inner.limits
    def recordedScope = inner.recordedScope
    def claimScope(s: GraphScope) = inner.claimScope(s)
    def inventory = inner.inventory
    def upsert(s: GraphScope, b: GraphWriteBatch) =
      if n > 0 then
        n -= 1
        Left(StorageError.Transient("throttled"))
      else inner.upsert(s, b)
    def currentPointer = inner.currentPointer
    def advancePointer(s: GraphScope, expected: Option[RunPointer], next: RunPointer) =
      inner.advancePointer(s, expected, next)

  test("transient faults are retried under a bounded policy, and the count is reported") {
    val nr = neptuneRun()
    val inner = new InMemoryGraphTarget()
    val r = ok(load(nr, new FlakyUpsert(inner, 2)))
    assert(r.retries == 2)
    assert(inner.nodeCount == 12 && inner.edgeCount == 15 && inner.recordsChanged == 27)
  }

  test(
    "a fault that outlasts the bound is returned as Transient, after exactly maxAttempts tries"
  ) {
    val nr = neptuneRun()
    val inner = new InMemoryGraphTarget()
    val flaky = new FlakyUpsert(inner, 100)
    val e = err(load(nr, flaky))
    assert(e.isInstanceOf[StorageError.Transient] && e.transient)
    assert(flaky.n == 100 - RetryPolicy.NoWait.maxAttempts)
    assert(inner.recordsChanged == 0 && inner.upsertCalls == 0)
  }

  test("a read fault is retried too, and only transient faults are retried") {
    val nr = neptuneRun()
    val t = new InMemoryGraphTarget()
    t.failNext(2)
    assert(ok(load(nr, t)).retries == 2)
    val bad = new InMemoryGraphTarget()
    ok(bad.claimScope(GraphScope(DeploymentEnvironment.Dev, RunScope.Full)))
    val before = bad.readCalls
    assert(err(load(nr, bad)).isInstanceOf[StorageError.ScopeMismatch])
    assert(bad.readCalls == before + 1, "a refusal is not retried")
  }

  test("the target rejects an oversized batch and a dangling relationship, changing nothing") {
    val t = new InMemoryGraphTarget(GraphTargetLimits(2))
    ok(t.claimScope(Dev))
    val n =
      (1 to 3).toVector.map(i => GraphNodeRecord(NodeType.Topic, s"openalex:T$i", SortedMap.empty))
    assert(err(t.upsert(Dev, GraphWriteBatch(n, Vector.empty))).isInstanceOf[StorageError.TooLarge])
    val e =
      GraphEdgeRecord(EdgeType.HasTopic, "ge:v1:" + "0" * 32, W1, "openalex:T1", SortedMap.empty)
    assert(err(t.upsert(
      Dev,
      GraphWriteBatch(Vector.empty, Vector(e))
    )).isInstanceOf[StorageError.IntegrityFailure])
    assert(t.nodeCount == 0 && t.edgeCount == 0 && t.recordsChanged == 0)
  }

  // ------------------------------------------------------------------ manifest paths (D-26 item 4)

  /** Records the URI of every object read, so a test can say which files the loader opened. */
  private final class GetLog(inner: InMemoryObjectStore) extends ObjectStore:
    val gets: ArrayBuffer[String] = ArrayBuffer.empty
    def limits: ObjectStoreLimits = inner.limits
    def putIfAbsent(
        ref: ObjectRef,
        bytes: Array[Byte],
        contentType: String,
        userMetadata: Map[String, String]
    ): Either[StorageError, PutOutcome] = inner.putIfAbsent(ref, bytes, contentType, userMetadata)
    def head(ref: ObjectRef): Either[StorageError, Option[ObjectHead]] = inner.head(ref)
    def get(ref: ObjectRef, maxBytes: Long): Either[StorageError, Option[StoredObject]] =
      gets += ref.uri
      inner.get(ref, maxBytes)
    def list(
        bucket: String,
        prefix: String,
        continuation: Option[String],
        pageSize: Int
    ): Either[StorageError, ListPage] = inner.list(bucket, prefix, continuation, pageSize)

  private def loadLogged(nr: NeptuneRun, t: GraphTarget) =
    val log = new GetLog(nr.run.store)
    val l = new NeptuneRunLoader(
      log,
      nr.rows,
      t,
      Fixtures.layout(),
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.NoWait
    )
    (l.load(nr.run.outputRoot).result, log)

  /** The manifest is refused as Invalid, before the run files, the tables or the target are
    * touched: zero target calls, zero table reads, and only `neptune.json` was opened.
    */
  private def refusedEarly(nr: NeptuneRun, needle: String): Unit =
    val t = new InMemoryGraphTarget()
    val (r, log) = loadLogged(nr, t)
    err(r) match
      case StorageError.Invalid(_, ps) =>
        assert(ps.exists(_.contains(needle)), s"no problem mentions '$needle': $ps")
      case other => fail(s"wrong result: $other")
    assertUntouched(t)
    assert(t.readCalls == 0, "not even a read of the target")
    assert(nr.rows.reads.isEmpty, "no table is read")
    assert(log.gets.forall(_.endsWith("load-manifests/neptune.json")), log.gets.toString)

  test("a manifest without runFiles, or without either run file, is refused before any read") {
    refusedEarly(neptuneRun(manifestEdit = _.value.remove("runFiles")), "runFiles")
    refusedEarly(neptuneRun(manifestEdit = _("runFiles").obj.remove("runManifest")), "runManifest")
    refusedEarly(neptuneRun(manifestEdit = _("runFiles").obj.remove("runMetrics")), "runMetrics")
    refusedEarly(neptuneRun(manifestEdit = _("runFiles") = ujson.Obj()), "runFiles")
  }

  test("a manifest without edges/coauthor_support, or with it wrongly typed, is refused") {
    refusedEarly(
      neptuneRun(manifestEdit =
        o =>
          o("tables") = ujson.Arr.from(
            o("tables").arr.filterNot(_("name").str == "edges/coauthor_support")
          )
      ),
      "edges/coauthor_support"
    )
    refusedEarly(
      neptuneRun(manifestEdit =
        o =>
          o("tables").arr.find(_("name").str == "edges/coauthor_support").foreach(t =>
            t.obj("role") = "edge"
          )
      ),
      "role"
    )
    refusedEarly(
      neptuneRun(manifestEdit =
        o =>
          o("tables").arr.find(_("name").str == "edges/coauthor_support").foreach(t =>
            t.obj("idColumn") = "windowKey"
          )
      ),
      "idColumn"
    )
    refusedEarly(
      neptuneRun(manifestEdit =
        o =>
          o("tables").arr.append(
            ujson.copy(o("tables").arr.find(_("name").str == "edges/coauthor_support").get)
          )
      ),
      "listed twice"
    )
  }

  test("a v2 neptune.json (v2 version, no runFiles, no support table) is refused before any read") {
    refusedEarly(
      neptuneRun(manifestEdit =
        o =>
          o("manifestVersion") = "spark-load-manifest-v2"
          o.value.remove("runFiles")
          o("tables") = ujson.Arr.from(
            o("tables").arr.filterNot(_("name").str == "edges/coauthor_support")
          )
      ),
      "spark-load-manifest-v2"
    )
  }

  test("the literal spark-load-manifest-v3 is accepted") {
    val nr = neptuneRun(manifestEdit = _("manifestVersion") = "spark-load-manifest-v3")
    assert(ok(load(nr, new InMemoryGraphTarget())).nodes.created == 12)
  }

  private val AltRunFiles = ("run/alt-manifest.json", "meta/alt-metrics.json")

  test("the run files are read from the paths neptune.json names, not from fixed paths") {
    val nr = neptuneRun(runFilePaths = AltRunFiles)
    assert(
      nr.run.store.head(nr.run.key("run/run-manifest.json")).map(_.isDefined) == Right(false),
      "nothing exists at Spark's default location"
    )
    val t = new InMemoryGraphTarget()
    val (r, log) = loadLogged(nr, t)
    ok(r)
    assert(log.gets.exists(_.endsWith("/run/alt-manifest.json")), log.gets.toString)
    assert(log.gets.exists(_.endsWith("/meta/alt-metrics.json")), log.gets.toString)
    assert(!log.gets.exists(_.endsWith("run/run-manifest.json")), "no fixed-path read")
    assert(!log.gets.exists(_.endsWith("run/run-metrics.json")), "no fixed-path read")
    assert(t.nodeCount == 12 && t.edgeCount == 15)
  }

  test(
    "a manifest that names run files that do not exist is NotFound; fixed paths are no fallback"
  ) {
    // files only at the alternative paths, manifest names Spark's default paths
    val a = neptuneRun(
      runFilePaths = AltRunFiles,
      manifestEdit = o =>
        o("runFiles") = ujson.Obj(
          "runManifest" -> "run/run-manifest.json",
          "runMetrics" -> "run/run-metrics.json"
        )
    )
    val ta = new InMemoryGraphTarget()
    assert(err(load(a, ta)).isInstanceOf[StorageError.NotFound])
    assertUntouched(ta)
    assert(a.rows.reads.isEmpty)
    // files at the default paths, manifest names others
    val b = neptuneRun(manifestEdit =
      o =>
        o("runFiles") =
          ujson.Obj("runManifest" -> AltRunFiles._1, "runMetrics" -> AltRunFiles._2)
    )
    val tb = new InMemoryGraphTarget()
    assert(err(load(b, tb)).isInstanceOf[StorageError.NotFound])
    assertUntouched(tb)
    assert(b.rows.reads.isEmpty)
  }

  test("the coauthor evidence pointer is the support table the manifest lists") {
    val nr = neptuneRun()
    val t = new InMemoryGraphTarget()
    ok(load(nr, t))
    val ids = ok(t.inventory).edges.filter(_._2.edgeType == EdgeType.CoauthoredWith).keys
    assert(ids.size == 2)
    ids.foreach { id =>
      val p = t.edge(id).get.properties
      assert(p("evidenceTable").cell == nr.run.key("edges/coauthor_support").uri)
      assert(p("evidenceKey").cell == id)
    }
  }

  // ------------------------------------------------------------------ property removals (D-26 item 2)

  private def runWithMetrics(attempt: Int)(rows: SparkRun => Vector[ujson.Obj]): NeptuneRun =
    neptuneRun(
      attempt = attempt,
      editWithRun = (run, t) => t.updated("metrics/researcher", rows(run))
    )

  private val Researchers = Vector(R1, R2, R3)

  test("a dropped metric window is planned as property removals, never removed directly") {
    val a = runWithMetrics(1)(run =>
      Researchers.flatMap(id =>
        Vector(metricsRow(run, id, window = Window), metricsRow(run, id, window = Window2))
      )
    )
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val held = t.node(R1).get.properties
    val stale = held.keys.filter(_.startsWith("m_2015_2019_")).toVector.sorted
    // every per-window property the contract lists for this row (community present, bridge absent)
    val contractWindowProps = GraphColumnContract.ResearcherMetrics.storedProperties
      .filterNot(Set("bridgeScore", "bridgeMethod"))
    // 16 always-present metrics, the 3 optional ones this row holds, the present list and the
    // window's run ID (D-34 item 1)
    assert(stale.size == 21 && stale == contractWindowProps.map("m_2015_2019_" + _).sorted)
    assert(held("m_2015_2019_runId") == PropValue.Text(a.run.runId))
    assert(held("m_2010_2014_runId") == PropValue.Text(a.run.runId))
    assert(held(
      "m_2015_2019_presentOptionalJson"
    ).cell == """["communityId","communitySize","coreness"]""")
    // the properties D-31 added are planned for removal with the dropped window, like the rest
    Vector(
      "componentSize",
      "inLargestComponent",
      "communitySize",
      "crossCommunityDegree",
      "crossCommunityWeight",
      "otherCommunitiesConnected",
      "maximumTeamWorkCount",
      "oversizeWorkCount",
      "maximumTeamWorkIdsJson"
    ).foreach(n => assert(stale.contains("m_2015_2019_" + n), n))
    val invBefore = ok(t.inventory)

    val b = runWithMetrics(2)(run => Researchers.map(id => metricsRow(run, id)))
    val r = ok(load(b, t))
    val plan = r.deletionPlan
    assert(plan.nodeDeletions.isEmpty && plan.edgeDeletions.isEmpty)
    assert(plan.propertyRemovals.map(_.id) == Researchers.sorted)
    val r1 = plan.propertyRemovals.find(_.id == R1).get
    assert(r1.label == "Researcher")
    assert(r1.properties.map(_.name) == stale)
    assert(r1.properties.forall(p => p.valueHash == GraphProps.valueHash(held(p.name))))
    assert(r1.beforeContentHash == invBefore.nodes(R1).contentHash)
    assert(!plan.isEmpty && plan.requiresHumanApproval)

    // never removed: the properties are still in the graph after the load
    assert(stale.forall(t.node(R1).get.properties.contains), "no property was removed")
    // the digests model that: afterLoad is what the graph holds now, expectedAfter is a clean load
    assert(plan.afterLoadDigest == InventoryDigest.of(ok(t.inventory)))
    val fresh = new InMemoryGraphTarget()
    ok(load(b, fresh))
    assert(plan.expectedAfterDigest == InventoryDigest.of(ok(fresh.inventory)))
    assert(r1.afterContentHash == fresh.node(R1).get.contentHash)
    assert(plan.beforeDigest != plan.afterLoadDigest)
    assert(plan.afterLoadDigest != plan.expectedAfterDigest)
    assert(plan.before.totalNodes == 12 && plan.expectedAfter.totalNodes == 12)

    // the JSON is data: version, and one entry per node with names and value hashes only
    val json = plan.toJson
    assert(json("planVersion").str == "neptune-deletion-plan-v3")
    val entry = json("propertyRemovals").arr.find(_("id").str == R1).get
    assert(entry("kind").str == "node-properties" && entry("label").str == "Researcher")
    assert(entry("properties").arr.map(_("name").str).toVector == stale)
    assert(entry("properties").arr.forall(_("valueHash").str.startsWith("sha256:")))
    assert(!ujson.write(json).contains(held("m_2015_2019_componentId").cell))

    // a rerun of B writes nothing even though the stale properties are still there, and the
    // removals stay in the plan until a human has them performed
    val writes = t.writeCalls
    val again = ok(load(b, t))
    assert(t.writeCalls == writes, "no claim and no upsert")
    assert(again.nodes == ChangeCounts(0, 0, 12) && again.edges == ChangeCounts(0, 0, 15))
    assert(again.deletionPlan.propertyRemovals.map(r => r.id -> r.properties) ==
      plan.propertyRemovals.map(r => r.id -> r.properties))
    assert(again.deletionPlan.beforeDigest == again.deletionPlan.afterLoadDigest)
    assert(again.deletionPlan.afterLoadDigest == plan.afterLoadDigest)
  }

  test("a dropped optional metric is planned as a property removal for that researcher only") {
    val a = runWithMetrics(1)(run => Researchers.map(id => metricsRow(run, id)))
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val b = runWithMetrics(2)(run =>
      Researchers.map(id =>
        if id == R1 then metricsRow(run, id, community = false, coreness = false)
        else metricsRow(run, id)
      )
    )
    val plan = ok(load(b, t)).deletionPlan
    assert(plan.propertyRemovals.map(_.id) == Vector(R1))
    assert(plan.propertyRemovals.head.properties.map(_.name) == Vector(
      "m_2010_2014_communityId",
      "m_2010_2014_communitySize",
      "m_2010_2014_coreness"
    ))
    assert(t.node(R1).get.properties.contains("m_2010_2014_coreness"), "not removed directly")
  }

  test("another dropped optional property (a Work's recordType) is planned as well") {
    val a = neptuneRun()
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val b = neptuneRun(
      attempt = 2,
      edit = tables =>
        val row = copyRow(tables("nodes/works")(0))
        row("recordType") = ujson.Null
        tables.updated("nodes/works", tables("nodes/works").updated(0, row))
    )
    val plan = ok(load(b, t)).deletionPlan
    assert(plan.propertyRemovals.map(r => r.id -> r.properties.map(_.name)) ==
      Vector(W1 -> Vector("recordType")))
    assert(plan.propertyRemovals.head.label == "Work")
  }

  test("a run that only adds a property or changes a value plans no property removal") {
    val a = runWithMetrics(1)(run => Researchers.map(id => metricsRow(run, id, community = false)))
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val b = runWithMetrics(2)(run => Researchers.map(id => metricsRow(run, id)))
    val plan = ok(load(b, t)).deletionPlan
    assert(plan.propertyRemovals.isEmpty && plan.isEmpty)
    assert(plan.afterLoadDigest == plan.expectedAfterDigest)
  }

  /** A target that does not report property hashes (an adapter that forgot to). */
  private final class NoPropertyReport(inner: InMemoryGraphTarget) extends GraphTarget:
    def limits: GraphTargetLimits = inner.limits
    def recordedScope: Either[StorageError, Option[GraphScope]] = inner.recordedScope
    def claimScope(s: GraphScope): Either[StorageError, GraphClaim] = inner.claimScope(s)
    def inventory: Either[StorageError, GraphInventory] =
      inner.inventory.map(i =>
        i.copy(nodes = i.nodes.view.mapValues(_.copy(propertyHashes = None)).toMap)
      )
    def upsert(s: GraphScope, b: GraphWriteBatch): Either[StorageError, GraphWriteResult] =
      inner.upsert(s, b)
    def currentPointer: Either[StorageError, Option[RunPointer]] = inner.currentPointer
    def advancePointer(
        s: GraphScope,
        expected: Option[RunPointer],
        next: RunPointer
    ): Either[StorageError, PointerStep] = inner.advancePointer(s, expected, next)

  test("a target that does not report property hashes cannot change a node: refused, no write") {
    val a = runWithMetrics(1)(run => Researchers.map(id => metricsRow(run, id)))
    val inner = new InMemoryGraphTarget()
    ok(load(a, inner))
    val blind = new NoPropertyReport(inner)
    val b = runWithMetrics(2)(run => Researchers.map(id => metricsRow(run, id)))
    val calls = inner.writeCalls
    err(load(b, blind)) match
      case e: StorageError.IntegrityFailure =>
        assert(e.message.contains("property hashes"), e.message)
        assert(e.message.forall(c => c >= 0x20 && c <= 0x7e))
      case other => fail(s"wrong result: $other")
    assert(inner.writeCalls == calls && inner.recordsChanged == 27)
    // an identical run still loads (nothing to change, so nothing to hide)
    val same = ok(load(a, blind))
    assert(same.deletionPlan.isEmpty && same.nodes == ChangeCounts(0, 0, 12))
  }

  test("the write port never removes a property: a later write of fewer properties keeps them") {
    val t = new InMemoryGraphTarget()
    ok(t.claimScope(Dev))
    def write(props: (String, PropValue)*) =
      ok(t.upsert(
        Dev,
        GraphWriteBatch(
          Vector(GraphNodeRecord(NodeType.Topic, Topic1, SortedMap.from(props))),
          Vector.empty
        )
      ))
    write("a" -> PropValue.Text("x"), "b" -> PropValue.Whole(1))
    val second = write("a" -> PropValue.Text("y"))
    assert(second.nodesUpdated == 1)
    val held = t.node(Topic1).get.properties
    assert(held("a") == PropValue.Text("y") && held("b") == PropValue.Whole(1))
    val inv = ok(t.inventory).nodes(Topic1)
    assert(inv.propertyHashes.exists(_.keySet == Set("a", "b")))
    assert(write("a" -> PropValue.Text("y")) == GraphWriteResult.Zero, "same content: no change")
  }

  // ------------------------------------------------------------------ relationship properties (m2)

  test("the write port merges relationship properties like node properties, removing none") {
    val t = new InMemoryGraphTarget()
    ok(t.claimScope(Dev))
    ok(t.upsert(
      Dev,
      GraphWriteBatch(
        Vector(
          GraphNodeRecord(NodeType.Work, W1, SortedMap.empty),
          GraphNodeRecord(NodeType.Topic, Topic1, SortedMap.empty)
        ),
        Vector.empty
      )
    ))
    val id = "ge:v1:" + "0" * 32
    def edge(props: (String, PropValue)*) =
      GraphEdgeRecord(EdgeType.HasTopic, id, W1, Topic1, SortedMap.from(props))
    def write(props: (String, PropValue)*) =
      ok(t.upsert(Dev, GraphWriteBatch(Vector.empty, Vector(edge(props*)))))
    assert(write("a" -> PropValue.Text("x"), "b" -> PropValue.Whole(1)).edgesCreated == 1)
    val second = write("a" -> PropValue.Text("y"))
    assert(second.edgesUpdated == 1)
    val held = t.edge(id).get.properties
    assert(held("a") == PropValue.Text("y") && held("b") == PropValue.Whole(1), held.toString)
    val reported = ok(t.inventory).edges(id)
    assert(reported.propertyHashes.exists(_.keySet == Set("a", "b")))
    // the same content again, and a subset of what it holds, change nothing
    assert(write("a" -> PropValue.Text("y")) == GraphWriteResult.Zero)
    assert(write("b" -> PropValue.Whole(1)) == GraphWriteResult.Zero)
    // the write port still has no way to remove a relationship property
    assert(classOf[GraphTarget].getMethods.map(_.getName.toLowerCase).forall(!_.contains("remove")))
  }

  test("afterLoad models the merge of a relationship, so it equals the graph after the load") {
    val a = neptuneRun()
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    // another writer left a property the run does not have, and a wrong value for one it does
    val victim = a.tables("edges/published_in")(0)("edgeId").str
    val held = t.edge(victim).get
    ok(t.upsert(
      Dev,
      GraphWriteBatch(
        Vector.empty,
        Vector(held.copy(properties =
          SortedMap(
            "zzLeftover" -> PropValue.Text("x"),
            "evidenceCount" -> PropValue.Whole(99)
          )
        ))
      )
    ))
    assert(t.edge(victim).get.properties.contains("zzLeftover"))
    val r = ok(load(a, t))
    assert(r.edges == ChangeCounts(0, 1, 14), r.edges.toString)
    val plan = r.deletionPlan
    // the write restored the run's value and kept the leftover, as the model says
    assert(t.edge(victim).get.properties("evidenceCount") == held.properties("evidenceCount"))
    assert(t.edge(victim).get.properties.contains("zzLeftover"))
    assert(plan.afterLoadDigest == InventoryDigest.of(ok(t.inventory)))
    // relationship property removals are backlog: nothing is planned, so expectedAfter keeps it
    assert(plan.propertyRemovals.isEmpty && plan.afterLoadDigest == plan.expectedAfterDigest)
    assert(plan.afterLoadDigest != plan.beforeDigest)
    // a relationship that already holds the run's properties is unchanged, extras or not: the next
    // load does not write it again (it used to be rewritten on every load)
    val writes = t.writeCalls
    val again = ok(load(a, t))
    assert(again.edges == ChangeCounts(0, 0, 15) && again.nodes == ChangeCounts(0, 0, 12))
    assert(t.writeCalls == writes && again.batches == 0 && again.bulkPlan.isEmpty)
    assert(again.deletionPlan.beforeDigest == again.deletionPlan.afterLoadDigest)
  }

  test(
    "a relationship hash follows its property hashes; unreported hashes fall back to the whole"
  ) {
    val e = GraphEdgeRecord(
      EdgeType.HasTopic,
      "ge:v1:" + "0" * 32,
      W1,
      Topic1,
      SortedMap("a" -> PropValue.Text("x"), "b" -> PropValue.Whole(1))
    )
    assert(e.contentHash == EdgeHash.of(e.edgeType, e.id, e.fromId, e.toId, e.propertyHashes))
    val merged = e.propertyHashes ++ Map("c" -> GraphProps.valueHash(PropValue.Flag(true)))
    assert(EdgeHash.of(e.edgeType, e.id, e.fromId, e.toId, merged) != e.contentHash)
    // reported: a superset covers; a different value does not
    val inv = InventoryEdge(e.edgeType, e.fromId, e.toId, "other", Some(merged))
    assert(inv.covers(e))
    val changed = e.copy(properties = e.properties.updated("a", PropValue.Text("z")))
    assert(!inv.covers(changed))
    // not reported: only the whole hash can say "unchanged"
    val blind = InventoryEdge(e.edgeType, e.fromId, e.toId, "other", None)
    assert(!blind.covers(e) && blind.copy(contentHash = e.contentHash).covers(e))
  }

  // ------------------------------------------------------------------ messages

  test("a scope refusal message is printable ASCII") {
    val nr = neptuneRun()
    val t = new InMemoryGraphTarget()
    ok(t.claimScope(GraphScope(DeploymentEnvironment.Staging, RunScope.Full)))
    val m = err(load(nr, t)).message
    assert(m.forall(c => c >= 0x20 && c <= 0x7e), m)
  }
