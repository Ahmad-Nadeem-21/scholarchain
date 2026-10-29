package scholarchain.storage.neptune

import scala.collection.mutable.ArrayBuffer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.{EdgeType, NodeType, RunScope, YearWindow}
import scholarchain.storage.Fixtures
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{GraphLoadLedger, RetryPolicy}
import scholarchain.storage.neptune.NeptuneFixtures.*
import scholarchain.storage.neptune.read.*
import scholarchain.storage.neptune.read.ReadFixtures.{executorOver, openPort}

/** M1 of the S3 review (human decision D-32): the loader advances the current-run pointer as its
  * very last step, and the read port serves only that run. Everything here goes through the real
  * loader, the in-memory graph and the real read port.
  *
  *   - a failure mid-load leaves the pointer on the previous run, and what readers are served is
  *     the previous run's or nothing, never data of the run that failed to finish;
  *   - a racing pointer change makes the advance fail and is never overwritten;
  *   - run A then run B: every Researcher node and COAUTHORED_WITH edge B produces carries B's
  *     `prov_runId` even when nothing else changed, and the reader serves exactly those, in the
  *     windows B has, with the optional metrics B has;
  *   - stale windows beyond `MaxMetricWindows` do not make a researcher unreadable;
  *   - an unchanged rerun stays idempotent;
  *   - D-34 item 1: a window is served for a researcher only if that researcher's own `m_<w>_runId`
  *     is the pointer's run, so a researcher that loses a window the run keeps for others is not
  *     served the older run's values;
  *   - D-34 item 2: the pointer carries a monotonic generation and the compare-and-set compares it,
  *     so a pointer that went A to B and back to A is not mistaken for the A that was read.
  */
class NeptuneRunPointerLoadSpec extends AnyFunSuite:

  private val Dev = GraphScope(DeploymentEnvironment.Dev, RunScope.Bounded)
  private val Researchers = Vector(R1, R2, R3)

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private def loaderFor(
      nr: NeptuneRun,
      target: GraphTarget,
      tokens: () => String = () => RunPointer.freshToken()
  ) =
    new NeptuneRunLoader(
      nr.run.store,
      nr.rows,
      target,
      Fixtures.layout(),
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.NoWait,
      loadTokens = tokens
    )

  private def load(nr: NeptuneRun, target: GraphTarget) =
    loaderFor(nr, target).load(nr.run.outputRoot).result

  /** A run with metrics for the three researchers in each of `windows`, and the first `edges`
    * COAUTHORED_WITH rows of the fixture (R1-R2, then R1-R3). `optionalFor` says which researchers
    * hold the optional communityId/communitySize and coreness metrics. Other attempts give other
    * run IDs, so every derived record of two runs differs in `prov_runId`.
    */
  private def runOf(
      attempt: Int,
      windows: Vector[YearWindow] = Vector(Window),
      edges: Int = 2,
      optionalFor: String => Boolean = _ => true,
      windowsFor: Option[String => Vector[YearWindow]] = None
  ): NeptuneRun =
    neptuneRun(
      attempt = attempt,
      editWithRun = (run, t) =>
        t.updated(
          "metrics/researcher",
          Researchers.flatMap(id =>
            windowsFor.fold(windows)(f => f(id)).map(w =>
              metricsRow(
                run,
                id,
                window = w,
                community = optionalFor(id),
                coreness = optionalFor(id)
              )
            )
          )
        ).updated("edges/coauthor", t("edges/coauthor").take(edges))
    )

  /** What a pointer of `nr` at `generation` holds, without the per-load token (a nonce). */
  private def at(
      nr: NeptuneRun,
      generation: Long,
      windows: YearWindow*
  ): (String, Vector[String], Long) =
    (nr.run.runId, windows.map(_.key).toVector.sorted, generation)

  private def shapeOf(p: RunPointer): (String, Vector[String], Long) =
    (p.runId, p.windows, p.generation)

  private def current(t: GraphTarget): Option[(String, Vector[String], Long)] =
    ok(t.currentPointer).map(shapeOf)

  private def pointerNow(t: GraphTarget): RunPointer =
    ok(t.currentPointer).getOrElse(fail("the graph has no pointer"))

  /** Records the calls a load makes and can fail an upsert or interfere before the advance. */
  private final class Spy(val inner: InMemoryGraphTarget) extends GraphTarget:
    val log: ArrayBuffer[String] = ArrayBuffer.empty
    var upserts = 0
    var failUpsertAt: Option[Int] = None
    var beforeAdvance: () => Unit = () => ()

    /** The loader's reads, in order (`pointer`, `inventory`); apart from `log`. */
    val reads: ArrayBuffer[String] = ArrayBuffer.empty

    /** Runs once, right after a pointer read returned and before the loader's next call (D-35 M1:
      * the place where another load can complete between the pointer read and the inventory read).
      */
    var afterPointerRead: () => Unit = () => ()
    def limits: GraphTargetLimits = inner.limits
    def recordedScope: Either[StorageError, Option[GraphScope]] = inner.recordedScope
    def claimScope(s: GraphScope): Either[StorageError, GraphClaim] = inner.claimScope(s)
    def inventory: Either[StorageError, GraphInventory] =
      reads += "inventory"
      inner.inventory
    def upsert(s: GraphScope, b: GraphWriteBatch): Either[StorageError, GraphWriteResult] =
      upserts += 1
      log += s"upsert#$upserts"
      if failUpsertAt.contains(upserts) then Left(StorageError.IntegrityFailure("injected fault"))
      else inner.upsert(s, b)
    def currentPointer: Either[StorageError, Option[RunPointer]] =
      reads += "pointer"
      val read = inner.currentPointer
      val hook = afterPointerRead
      afterPointerRead = () => ()
      hook()
      read
    def advancePointer(
        s: GraphScope,
        expected: Option[RunPointer],
        next: RunPointer
    ): Either[StorageError, PointerStep] =
      log += "advance"
      beforeAdvance()
      inner.advancePointer(s, expected, next)

  private def small() = new InMemoryGraphTarget(GraphTargetLimits(2))

  /** What a reader is served for the fixture researchers in a window. */
  private final case class Served(
      researchers: Vector[Either[StorageError, Option[ResearcherView]]],
      coauthors: Vector[Either[StorageError, Vector[CoauthorView]]],
      edge: Either[StorageError, Option[CoauthorEdgeView]],
      neighbours: Either[StorageError, Vector[NeighbourView]]
  )

  private def served(port: ExecutorGraphReadPort, w: YearWindow = Window): Served =
    Served(
      Researchers.map(id => port.researcher(ResearcherLookup(id))),
      Researchers.map(id => port.coauthors(CoauthorsQuery(id, w))),
      port.coauthorEdge(CoauthorEdgeQuery(R1, R2, w)),
      port.neighbourhood(NeighbourhoodQuery(R2, w))
    )

  private def portOver(t: InMemoryGraphTarget) = openPort(executorOver(t))

  // ------------------------------------------------------------------ the pointer a load leaves

  test("the first load sets the pointer to the run and its window set") {
    val a = runOf(1, windows = Vector(Window, Window2))
    val t = new InMemoryGraphTarget()
    val r = ok(load(a, t))
    assert(r.previousPointer.isEmpty && r.pointerStep == PointerStep.Advanced)
    assert(shapeOf(r.pointer) == at(a, 1, Window, Window2))
    assert(r.pointer.runId == a.run.runId && r.pointer.windows == Vector("2010-2014", "2015-2019"))
    assert(t.currentPointer == Right(Some(r.pointer)))
  }

  test("the window set also holds the windows of the coauthor edges, not only the metrics' ones") {
    val a = runOf(1, windows = Vector(Window2)) // metrics in 2015-2019, the edges are in 2010-2014
    val t = new InMemoryGraphTarget()
    val r = ok(load(a, t))
    assert(r.windows == Vector(Window2.key), "the report keeps the metrics windows")
    assert(r.pointer.windows == Vector(Window.key, Window2.key), r.pointer.windows.toString)
  }

  test("the pointer is advanced once, as the very last step, after every batch") {
    val t = small()
    val spy = new Spy(t)
    val a = runOf(1)
    ok(load(a, spy))
    assert(spy.log.last == "advance" && spy.log.count(_ == "advance") == 1, spy.log.toString)
    assert(spy.log.dropRight(1).forall(_.startsWith("upsert")) && spy.upserts > 3)
    assert(t.pointerCalls == 1)
    // and the next run, over a graph that has a pointer, ends the same way
    val spy2 = new Spy(t)
    ok(load(runOf(2), spy2))
    assert(spy2.log.last == "advance" && spy2.log.count(_ == "advance") == 1, spy2.log.toString)
    assert(spy2.log.dropRight(1).forall(_.startsWith("upsert")) && spy2.upserts > 3)
  }

  test("the records a reader serves are written last: Researcher nodes, then coauthor edges") {
    val t = small()
    val a = runOf(1)
    ok(load(a, t))
    val seen = ArrayBuffer.empty[GraphWriteBatch]
    val recorder = new GraphTarget:
      def limits = t.limits
      def recordedScope = t.recordedScope
      def claimScope(s: GraphScope) = t.claimScope(s)
      def inventory = t.inventory
      def upsert(s: GraphScope, b: GraphWriteBatch) =
        seen += b
        t.upsert(s, b)
      def currentPointer = t.currentPointer
      def advancePointer(s: GraphScope, e: Option[RunPointer], n: RunPointer) =
        t.advancePointer(s, e, n)
    ok(load(runOf(2), recorder))
    val nodes = seen.filter(_.nodes.nonEmpty).flatMap(_.nodes)
    val edges = seen.filter(_.edges.nonEmpty).flatMap(_.edges)
    assert(nodes.map(_.nodeType == NodeType.Researcher) == nodes.map(
      _.nodeType == NodeType.Researcher
    ).sorted)
    assert(nodes.last.nodeType == NodeType.Researcher && nodes.exists(_.nodeType == NodeType.Work))
    assert(edges.map(_.edgeType == EdgeType.CoauthoredWith) == edges.map(
      _.edgeType == EdgeType.CoauthoredWith
    ).sorted)
    assert(edges.last.edgeType == EdgeType.CoauthoredWith && edges.size > 2)
    // all nodes before any edge (unchanged from S3a)
    val firstEdge = seen.indexWhere(_.edges.nonEmpty)
    assert(
      seen.take(firstEdge).forall(_.edges.isEmpty) && seen.drop(firstEdge).forall(_.nodes.isEmpty)
    )
  }

  // ------------------------------------------------------------------ failure mid-load

  test(
    "a failure in any batch leaves the pointer on the previous run, and readers get A or nothing"
  ) {
    val a = runOf(1, windows = Vector(Window, Window2))
    val b = runOf(2, edges = 1, optionalFor = _ != R1)
    // 5 changed nodes in batches of 2 (3 upserts), 14 changed edges (7 upserts): 10 in all
    val total = 10
    (1 to total).foreach { k =>
      val t = small()
      ok(load(a, t))
      val pointerA = pointerNow(t)
      assert(shapeOf(pointerA) == at(a, 1, Window, Window2))
      val port = portOver(t)
      val before = served(port)
      assert(before.researchers.forall(_.exists(_.exists(_.metrics.size == 2))), before.toString)
      assert(before.coauthors.head.exists(_.size == 2) && before.edge.exists(_.nonEmpty))

      val spy = new Spy(t)
      spy.failUpsertAt = Some(k)
      assert(err(load(b, spy)).isInstanceOf[StorageError.IntegrityFailure], s"fault at $k")
      assert(!spy.log.contains("advance"), s"fault at $k: the pointer was advanced")
      assert(t.currentPointer == Right(Some(pointerA)), s"fault at $k moved the pointer")
      assert(t.pointerCalls == 1, "only the load of A moved it")

      // a reader of A sees A's data or nothing: never B's, and never a mix
      val after = served(port)
      after.researchers.zip(before.researchers).foreach { (got, was) =>
        assert(got == was || got == Right(None), s"fault at $k: $got")
      }
      after.coauthors.zip(before.coauthors).foreach { (got, was) =>
        assert(got.exists(vs => vs.forall(v => was.exists(_.contains(v)))), s"fault at $k: $got")
      }
      assert(after.edge == before.edge || after.edge == Right(None), s"fault at $k")
      assert(
        after.neighbours.exists(ns => ns.forall(n => before.neighbours.exists(_.contains(n)))),
        s"fault at $k"
      )
    }
  }

  test("a failure before the records a reader serves leaves a reader of A with exactly A's data") {
    val a = runOf(1, windows = Vector(Window, Window2))
    val b = runOf(2, edges = 1)
    // upsert 1 holds only Work nodes (not served); upsert 2 starts the Researcher nodes
    val t = small()
    ok(load(a, t))
    val port = portOver(t)
    val before = served(port)
    val spy = new Spy(t)
    spy.failUpsertAt = Some(2)
    err(load(b, spy))
    assert(t.recordsChanged > 0 && spy.upserts == 2, "a first batch was applied")
    assert(served(port) == before, "what the reader is served did not change at all")
    assert(
      t.node(W1).get.properties("prov_runId").cell == b.run.runId,
      "a derived Work was written"
    )
  }

  test("a load that failed can be repeated: it writes what is missing, then advances the pointer") {
    val a = runOf(1, windows = Vector(Window, Window2))
    val b = runOf(2, edges = 1)
    val t = small()
    ok(load(a, t))
    val spy = new Spy(t)
    spy.failUpsertAt = Some(5)
    err(load(b, spy))
    assert(current(t) == Some(at(a, 1, Window, Window2)))
    val again = ok(load(b, t))
    assert(again.previousPointer.map(shapeOf).contains(at(a, 1, Window, Window2)))
    assert(again.pointerStep == PointerStep.Advanced && shapeOf(again.pointer) == at(b, 2, Window))
    assert(current(t) == Some(at(b, 2, Window)))
    // what the first attempt wrote is not written again
    assert(again.nodes.created == 0 && again.edges.created == 0)
    assert(again.nodes.unchanged + again.nodes.updated == 12)
    // a fresh reader serves B, exactly as a graph that only ever held B serves it
    val clean = new InMemoryGraphTarget()
    ok(load(b, clean))
    assert(served(portOver(t)) == served(portOver(clean)))
  }

  test("a first load that fails leaves no pointer, and no port can open on the graph") {
    val t = small()
    val spy = new Spy(t)
    spy.failUpsertAt = Some(3)
    err(load(runOf(1), spy))
    assert(t.currentPointer == Right(None) && t.recordedScope == Right(Some(Dev)))
    val exec = executorOver(t)
    val opened = ExecutorGraphReadPort.open(exec, ReadFixtures.LoadedScope, RetryPolicy.NoWait)
    assert(opened.left.exists(_.isInstanceOf[StorageError.IntegrityFailure]), opened.toString)
    assert(exec.received.map(_.template) == Vector(
      GraphTemplate.RecordedScope,
      GraphTemplate.CurrentRun
    ))
  }

  // ------------------------------------------------------------------ racing pointer change

  test("a pointer moved by a concurrent load makes the advance fail, and is never overwritten") {
    val a = runOf(1)
    val b = runOf(2)
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val pa = pointerNow(t)
    val racer = ok(RunPointer.of("run:v1:" + "c" * 32, Vector(Window.key), 2L, "token-racer-2"))
    val spy = new Spy(t)
    // the other load completes between this load's read of the pointer and its advance
    spy.beforeAdvance = () => assert(t.advancePointer(Dev, Some(pa), racer).isRight)
    err(load(b, spy)) match
      case e: StorageError.StaleState =>
        assert(e.expected == pa.describe && e.actual == racer.describe, e.message)
      case other => fail(s"expected StaleState, got $other")
    assert(t.currentPointer == Right(Some(racer)), "the racing load's pointer is intact")
    assert(spy.log.last == "advance")
  }

  test("after a lost race the same run can be loaded again: nothing to write, then it advances") {
    val a = runOf(1)
    val b = runOf(2)
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val pa = pointerNow(t)
    val racer = ok(RunPointer.of("run:v1:" + "c" * 32, Vector(Window.key), 2L, "token-racer-2"))
    val spy = new Spy(t)
    spy.beforeAdvance = () => assert(t.advancePointer(Dev, Some(pa), racer).isRight)
    err(load(b, spy))
    val again = ok(load(b, t))
    assert(again.batches == 0, "B's records are all there")
    assert(again.previousPointer.contains(racer) && again.pointerStep == PointerStep.Advanced)
    assert(current(t) == Some(at(b, 3, Window)))
  }

  test("a lost acknowledgement of the advance is not a conflict: the retry sees AlreadyCurrent") {
    val a = runOf(1)
    val t = new InMemoryGraphTarget()
    val lossy = new GraphTarget:
      def limits = t.limits
      def recordedScope = t.recordedScope
      def claimScope(s: GraphScope) = t.claimScope(s)
      def inventory = t.inventory
      def upsert(s: GraphScope, b: GraphWriteBatch) = t.upsert(s, b)
      def currentPointer = t.currentPointer
      private var lost = true
      def advancePointer(s: GraphScope, e: Option[RunPointer], n: RunPointer) =
        val r = t.advancePointer(s, e, n)
        if lost then
          lost = false
          Left(StorageError.Transient("acknowledgement lost"))
        else r
    val r = ok(load(a, lossy))
    assert(r.retries == 1 && r.pointerStep == PointerStep.AlreadyCurrent)
    assert(current(t) == Some(at(a, 1, Window)))
    assert(
      ok(t.currentPointer).contains(r.pointer),
      "the pointer is this load's own, token included"
    )
  }

  // ------------------------------------------------------------------ run A, then run B

  private lazy val upstreamRun: String =
    scholarchain.core.ids.RunId.of(Fixtures.runManifest(attempt = 9))

  test("run B's records carry B's prov_runId even when nothing else about them changed") {
    val a = runOf(1, windows = Vector(Window, Window2))
    val b = runOf(2, edges = 1, optionalFor = _ != R1)
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val r2Before = t.node(R2).get
    val r3Before = t.node(R3).get
    val r2Edge = a.tables("edges/coauthor")(0)("edgeId").str
    val edgeBefore = t.edge(r2Edge).get
    val rb = ok(load(b, t))
    // every derived record is rewritten: 3 researchers, 2 works, 14 relationships; the 7
    // pass-through nodes (4 mentions, venue, institution, topic) are untouched
    assert(rb.nodes == ChangeCounts(0, 5, 7) && rb.edges == ChangeCounts(0, 14, 0))
    // R2 and R3 are otherwise identical, and still carry B's run ID
    Vector(R2 -> r2Before, R3 -> r3Before).foreach { (id, was) =>
      val now = t.node(id).get
      assert(was.properties("prov_runId").cell == a.run.runId)
      assert(now.properties("prov_runId").cell == b.run.runId, id)
      // ... and so does its window (D-34 item 1); nothing else about the node changed
      val moved = Set("prov_runId", "m_2010_2014_runId")
      assert(was.properties("m_2010_2014_runId").cell == a.run.runId)
      assert(now.properties("m_2010_2014_runId").cell == b.run.runId)
      assert(now.properties -- moved == was.properties -- moved, id)
    }
    // the coauthor edge B keeps (R1-R2) likewise; its evidence pointer is B's support table
    val edgeNow = t.edge(r2Edge).get
    assert(edgeBefore.properties("prov_runId").cell == a.run.runId)
    assert(edgeNow.properties("prov_runId").cell == b.run.runId)
    assert(edgeBefore.properties("evidenceTable").cell == a.run.key("edges/coauthor_support").uri)
    assert(edgeNow.properties("evidenceTable").cell == b.run.key("edges/coauthor_support").uri)
    val same = Set("prov_runId", "evidenceTable")
    assert(edgeNow.properties -- same == edgeBefore.properties -- same)
  }

  test("derived records carry the run's ID, pass-through records keep their upstream provenance") {
    val a = runOf(1)
    val b = runOf(2)
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    ok(load(b, t))
    val derivedNodes = Set(NodeType.Researcher, NodeType.Work)
    val inv = ok(t.inventory)
    inv.nodes.foreach { (id, n) =>
      val run = t.node(id).get.properties("prov_runId").cell
      if derivedNodes.contains(n.nodeType) then assert(run == b.run.runId, s"$id ${n.nodeType}")
      else assert(run == upstreamRun, s"$id ${n.nodeType}: $run")
    }
    // every relationship table is derived, COAUTHORED_WITH included
    inv.edges.keys.foreach(id =>
      assert(t.edge(id).get.properties("prov_runId").cell == b.run.runId, id)
    )
    assert(inv.nodes.values.map(_.nodeType).toSet.size == 6)
  }

  test("after A then B the reader serves all of B and none of A's windows, edges or values") {
    val a = runOf(1, windows = Vector(Window, Window2))
    val b =
      runOf(2, edges = 1, optionalFor = _ != R1) // B: one window, one edge, R1 without optionals
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val portA = portOver(t)
    assert(portA.researcher(ResearcherLookup(R1)).exists(_.exists(_.metrics.size == 2)))
    assert(portA.coauthors(CoauthorsQuery(R1, Window)).exists(_.size == 2))
    val aOnlyEdge = a.tables("edges/coauthor")(1)("edgeId").str // R1-R3, not in B
    ok(load(b, t))
    assert(
      t.node(R1).get.properties.keys.exists(_.startsWith("m_2015_2019_")),
      "A's window is still stored"
    )
    assert(t.edge(aOnlyEdge).isDefined, "A's edge is still stored")
    assert(
      t.node(R1).get.properties.contains("m_2010_2014_communityId"),
      "A's value is still stored"
    )

    val port = portOver(t)
    assert(shapeOf(port.pointer) == at(b, 2, Window))
    // all of B's researchers are served, with B's window only
    Researchers.foreach { id =>
      val v = ok(port.researcher(ResearcherLookup(id))).getOrElse(fail(s"$id is not served"))
      assert(v.metrics.map(_.window) == Vector(Window), s"$id: ${v.metrics.map(_.window)}")
    }
    // A's second window is not served
    val refused = port.researcher(ResearcherLookup(R1, Some(Window2)))
    assert(refused.left.exists(_.isInstanceOf[StorageError.WindowNotServed]), refused.toString)
    assert(
      port.coauthors(CoauthorsQuery(R1, Window2)).left.exists(
        _.isInstanceOf[StorageError.WindowNotServed]
      )
    )
    // A's edge is not served, B's is
    assert(ok(port.coauthors(CoauthorsQuery(R1, Window))).map(_.coauthorId) == Vector(R2))
    assert(ok(port.coauthors(CoauthorsQuery(R3, Window))).isEmpty)
    assert(ok(port.coauthorEdge(CoauthorEdgeQuery(R1, R3, Window))).isEmpty)
    assert(ok(port.coauthorEdge(CoauthorEdgeQuery(R1, R2, Window))).exists(_.link.window == Window))
    assert(ok(port.neighbourhood(NeighbourhoodQuery(R2, Window))).map(_.researcherId) == Vector(R1))
    // within the window B still produces, A's optional values for R1 are not served
    val m = ok(port.researcher(ResearcherLookup(R1))).get.metrics.head
    assert(m.communityId.isEmpty && m.communitySize.isEmpty && m.coreness.isEmpty, m.toString)
    // R2 keeps B's own optional values
    val m2 = ok(port.researcher(ResearcherLookup(R2))).get.metrics.head
    assert(m2.communityId.isDefined && m2.communitySize.contains(3L) && m2.coreness.contains(1L))
    // and the old port, pinned to A, finds nothing of B (never a mix)
    assert(ok(portA.researcher(ResearcherLookup(R1))).isEmpty)
    assert(ok(portA.coauthors(CoauthorsQuery(R1, Window))).isEmpty)
  }

  test("the stale optional values stay in the graph and are planned for removal, not served") {
    val a = runOf(1)
    val b = runOf(2, optionalFor = _ != R1)
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val plan = ok(load(b, t)).deletionPlan
    val removal = plan.propertyRemovals.find(_.id == R1).get
    assert(
      removal.properties.map(_.name) ==
        Vector("m_2010_2014_communityId", "m_2010_2014_communitySize", "m_2010_2014_coreness")
    )
    // the present list is a value that changed, not a property that is removed
    assert(!removal.properties.exists(_.name.endsWith("presentOptionalJson")))
    assert(t.node(R1).get.properties("m_2010_2014_presentOptionalJson") == PropValue.Text("[]"))
    val v = ok(portOver(t).researcher(ResearcherLookup(R1))).get.metrics.head
    assert(v.communityId.isEmpty && v.coreness.isEmpty)
  }

  test("a window with a present list but a missing listed value is refused, not defaulted") {
    val t = new InMemoryGraphTarget()
    ok(load(runOf(1), t))
    val node = t.node(R2).get
    // a graph whose R2 says it holds coreness but does not: a corrupt write
    val broken = node.copy(properties = node.properties - "m_2010_2014_coreness")
    val bare = new InMemoryGraphTarget()
    ok(bare.claimScope(Dev))
    ok(bare.upsert(Dev, GraphWriteBatch(Vector(broken), Vector.empty)))
    ok(bare.advancePointer(
      Dev,
      None,
      ok(RunPointer.of(runOf(1).run.runId, Vector(Window.key), 1L, "token-bare-1"))
    ))
    val port = portOver(bare)
    assert(port.researcher(ResearcherLookup(R2)).left.exists(_.isInstanceOf[StorageError.Invalid]))
  }

  // ------------------------------------------------------------------ window build-up

  test("stale windows beyond MaxMetricWindows do not make a researcher unreadable") {
    val t = new InMemoryGraphTarget()
    val runs =
      (1 to 34).toVector.map(i => runOf(i, windows = Vector(YearWindow(2000 + i, 2000 + i))))
    runs.foreach(r => ok(load(r, t)))
    def windowsHeld(id: String) =
      t.node(id).get.properties.keys.filter(_.startsWith("m_")).map(_.split("_").slice(
        1,
        3
      ).mkString("-")).toSet
    assert(windowsHeld(R1).size == 34 && windowsHeld(R1).size > GraphDecodeLimits.MaxMetricWindows)
    val last = runs.last
    val port = portOver(t)
    assert(shapeOf(port.pointer) == at(last, 34, Window, YearWindow(2034, 2034)))
    val v = ok(port.researcher(ResearcherLookup(R1))).get
    assert(v.metrics.map(_.window) == Vector(YearWindow(2034, 2034)))
    // the same graph read without the pointer's filter would have been refused: 34 > 32 windows
    assert(windowsHeld(R1).size > RunPointer.MaxWindows)
  }

  // ------------------------------------------------------------------ idempotency

  test("an unchanged rerun of the current run writes nothing and makes no pointer call") {
    val a = runOf(1)
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val writes = t.writeCalls
    val pointerCalls = t.pointerCalls
    val again = ok(load(a, t))
    assert(again.pointerStep == PointerStep.AlreadyCurrent && again.previousPointer.contains(
      again.pointer
    ))
    assert(again.batches == 0 && again.nodes.changed == 0 && again.edges.changed == 0)
    assert(
      t.writeCalls == writes && t.pointerCalls == pointerCalls,
      "no claim, upsert or pointer call"
    )
    assert(current(t) == Some(at(a, 1, Window)), "a rerun does not grow the generation")
  }

  test("m1: a rerun that has to write stores a new generation and a fresh token") {
    val a = runOf(1)
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val first = pointerNow(t)
    // something else changed a Researcher property: the rerun writes it back
    val r1 = t.node(R1).get
    val changed =
      r1.copy(properties = r1.properties.updated("displayName", PropValue.Text("Changed")))
    ok(t.upsert(Dev, GraphWriteBatch(Vector(changed), Vector.empty)))
    val calls = t.pointerCalls
    val again = ok(load(a, t))
    assert(again.nodes.updated == 1 && again.nodes.created == 0)
    assert(t.pointerCalls == calls + 1, "the compare-and-set ran once")
    assert(again.pointerStep == PointerStep.Advanced, "a load that wrote is never AlreadyCurrent")
    assert(t.node(R1).get.properties("displayName") == PropValue.Text("Pell Ruskin"))
    assert(current(t) == Some(at(a, 2, Window)), "the same run and windows, one generation higher")
    assert(pointerNow(t).loadToken != first.loadToken, "with this load's own token")
    assert(again.previousPointer.contains(first) && again.pointer == pointerNow(t))
    // and an unchanged rerun after it still keeps the zero-call path
    val writes = t.writeCalls
    val pointerCalls = t.pointerCalls
    assert(ok(load(a, t)).pointerStep == PointerStep.AlreadyCurrent)
    assert(t.writeCalls == writes && t.pointerCalls == pointerCalls)
    assert(current(t) == Some(at(a, 2, Window)))
  }

  test("m1: a slower load of an older pointer cannot advance over a rerun that rewrote records") {
    // Y (a load of B) read (A, g1) and has written partially; X, a rerun of A, rewrites A's
    // records and stores a new generation; Y's advance from g1 then fails instead of hiding them
    val a = runOf(1)
    val b = runOf(2)
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val spy = new Spy(t)
    // after Y has read the pointer and the inventory and written its records, X completes
    spy.beforeAdvance = () => assert(load(a, t).isRight)
    err(load(b, spy)) match
      case e: StorageError.StaleState => assert(e.expected == s"run ${a.run.runId} generation 1")
      case other => fail(s"expected StaleState, got $other")
    assert(shapeOf(pointerNow(t)) == at(a, 2, Window), "X's pointer (a new generation) stays")
  }

  test("loading an older run again moves the pointer back, with that run's records re-stamped") {
    val a = runOf(1)
    val b = runOf(2)
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    ok(load(b, t))
    val back = ok(load(a, t))
    assert(back.previousPointer.map(shapeOf).contains(at(b, 2, Window)))
    // A again is a new pointer: generation 3, not the generation 1 that A had before
    assert(shapeOf(back.pointer) == at(a, 3, Window))
    assert(back.pointerStep == PointerStep.Advanced)
    assert(t.node(R1).get.properties("prov_runId").cell == a.run.runId)
    assert(ok(portOver(t).researcher(ResearcherLookup(R1))).isDefined)
  }

  // ------------------------------------------------------------------ D-34 item 1: window run IDs

  private val Win1 = Window
  private val Win2 = Window2

  /** The run that wrote a window of a researcher, as the node stores it. */
  private def windowRun(t: InMemoryGraphTarget, id: String, w: YearWindow): PropValue =
    t.node(id).get.properties(s"m_${w.startYear}_${w.endYear}_runId")

  test("F1: a researcher that loses a window the run keeps for others is not served A's metrics") {
    val a = runOf(1, windows = Vector(Win1, Win2))
    // B: R1 has only Win1; R2 and R3 keep both, so the pointer's window set stays {Win1, Win2}
    val b = runOf(2, windowsFor = Some(id => if id == R1 then Vector(Win1) else Vector(Win1, Win2)))
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    ok(load(b, t))
    // A's values for R1's second window are still stored, stamped with A's run ID
    assert(t.node(R1).get.properties.keys.exists(_.startsWith("m_2015_2019_")))
    assert(windowRun(t, R1, Win2) == PropValue.Text(a.run.runId))
    assert(windowRun(t, R1, Win1) == PropValue.Text(b.run.runId))
    assert(windowRun(t, R2, Win2) == PropValue.Text(b.run.runId))
    val port = portOver(t)
    assert(shapeOf(port.pointer) == at(b, 2, Win1, Win2))
    // without a window: R1 shows only the window that B produced for it
    assert(ok(port.researcher(ResearcherLookup(R1))).get.metrics.map(_.window) == Vector(Win1))
    // with the window that B keeps for others: R1 exists, with no metrics for it
    val ask = ok(port.researcher(ResearcherLookup(R1, Some(Win2))))
    assert(ask.exists(_.metrics.isEmpty), ask.toString)
    val kept = ok(port.researcher(ResearcherLookup(R1, Some(Win1)))).get
    assert(kept.metrics.map(_.window) == Vector(Win1))
    // the others keep both windows
    Vector(R2, R3).foreach { id =>
      val both = ok(port.researcher(ResearcherLookup(id))).get
      assert(both.metrics.map(_.window) == Vector(Win1, Win2), id)
      val second = ok(port.researcher(ResearcherLookup(id, Some(Win2)))).get
      assert(second.metrics.map(_.window) == Vector(Win2), id)
    }
  }

  test(
    "F1: a window the pointer holds only through coauthor edges is not served from older metrics"
  ) {
    val a = runOf(1, windows = Vector(Win1, Win2))
    // B: metrics only in Win2; its coauthor edges are in Win1, so Win1 is in the pointer's set
    val b = runOf(2, windows = Vector(Win2))
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    ok(load(b, t))
    val port = portOver(t)
    assert(shapeOf(port.pointer) == at(b, 2, Win1, Win2))
    Researchers.foreach { id =>
      assert(windowRun(t, id, Win1) == PropValue.Text(a.run.runId), "A's window is still stored")
      val v = ok(port.researcher(ResearcherLookup(id))).get
      assert(v.metrics.map(_.window) == Vector(Win2), id)
      assert(ok(port.researcher(ResearcherLookup(id, Some(Win1)))).exists(_.metrics.isEmpty), id)
    }
    // the edges of Win1 are B's, and they are served
    val coauthors = ok(port.coauthors(CoauthorsQuery(R1, Win1))).map(_.coauthorId).toSet
    assert(coauthors == Set(R2, R3))
  }

  test("F1: reloading an older run does not serve what a newer run left on a researcher") {
    // A: R1 has only Win1; B: everyone has both; then A is loaded again
    val a = runOf(1, windowsFor = Some(id => if id == R1 then Vector(Win1) else Vector(Win1, Win2)))
    val b = runOf(2, windows = Vector(Win1, Win2))
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    ok(load(b, t))
    val back = ok(load(a, t))
    assert(shapeOf(back.pointer) == at(a, 3, Win1, Win2))
    assert(windowRun(t, R1, Win2) == PropValue.Text(b.run.runId), "B's window stays stored on R1")
    val port = portOver(t)
    assert(ok(port.researcher(ResearcherLookup(R1))).get.metrics.map(_.window) == Vector(Win1))
    assert(ok(port.researcher(ResearcherLookup(R1, Some(Win2)))).exists(_.metrics.isEmpty))
    assert(ok(port.researcher(ResearcherLookup(R2))).get.metrics.map(_.window) == Vector(
      Win1,
      Win2
    ))
    // and loading the newer run once more serves R1's second window again
    ok(load(b, t))
    val again = portOver(t)
    assert(ok(again.researcher(ResearcherLookup(R1))).get.metrics.map(_.window) == Vector(
      Win1,
      Win2
    ))
  }

  test(
    "F1: the window run ID is written on every load, even for a window that is otherwise unchanged"
  ) {
    val a = runOf(1)
    val b = runOf(2)
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val before = t.node(R2).get.properties
    ok(load(b, t))
    val after = t.node(R2).get.properties
    assert(before("m_2010_2014_runId") == PropValue.Text(a.run.runId))
    assert(after("m_2010_2014_runId") == PropValue.Text(b.run.runId))
    val moved = Set("prov_runId", "m_2010_2014_runId")
    assert(after -- moved == before -- moved, "everything else about the window is unchanged")
    // the values are served for B because the window names B
    assert(
      ok(portOver(t).researcher(ResearcherLookup(R2))).get.metrics.map(_.window) == Vector(Win1)
    )
  }

  /** A graph holding R2 as `edit` changes it, with a pointer to run `a`. */
  private def portWithEditedR2(
      a: NeptuneRun,
      t: InMemoryGraphTarget
  )(edit: SortedMapOfProps => SortedMapOfProps) =
    val node = t.node(R2).get
    val bare = new InMemoryGraphTarget()
    ok(bare.claimScope(Dev))
    ok(bare.upsert(
      Dev,
      GraphWriteBatch(Vector(node.copy(properties = edit(node.properties))), Vector.empty)
    ))
    ok(bare.advancePointer(
      Dev,
      None,
      ok(RunPointer.of(a.run.runId, Vector(Win1.key), 1L, "token-bare-1"))
    ))
    portOver(bare)

  private type SortedMapOfProps = scala.collection.immutable.SortedMap[String, PropValue]

  test(
    "F1: a window run ID that is absent or another run's means not present; a malformed one is refused"
  ) {
    val a = runOf(1)
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val key = "m_2010_2014_runId"
    // control: the unedited node is served
    val control = portWithEditedR2(a, t)(identity)
    assert(ok(control.researcher(ResearcherLookup(R2))).get.metrics.map(_.window) == Vector(Win1))
    // absent: the window is not present for the researcher (no view), the researcher still is
    val absent = portWithEditedR2(a, t)(_ - key)
    assert(ok(absent.researcher(ResearcherLookup(R2))).exists(_.metrics.isEmpty))
    // another run's: not present either
    val other = "run:v1:" + "d" * 32
    val elsewhere = portWithEditedR2(a, t)(_.updated(key, PropValue.Text(other)))
    assert(ok(elsewhere.researcher(ResearcherLookup(R2))).exists(_.metrics.isEmpty))
    // malformed: a corrupt write is refused, never defaulted
    Vector(
      PropValue.Text("nope"),
      PropValue.Text(""),
      PropValue.Text(a.run.runId + " "),
      PropValue.Whole(5),
      PropValue.Flag(true)
    ).foreach { bad =>
      val port = portWithEditedR2(a, t)(_.updated(key, bad))
      val r = port.researcher(ResearcherLookup(R2))
      assert(r.left.exists(_.isInstanceOf[StorageError.Invalid]), s"$bad: $r")
    }
  }

  // ------------------------------------------------------------------ D-35 M1: read order

  test("M1: a load reads the pointer before the inventory") {
    val t = new InMemoryGraphTarget()
    val spy = new Spy(t)
    ok(load(runOf(1), spy))
    assert(spy.reads == Vector("pointer", "inventory"), spy.reads.toString)
  }

  test(
    "M1: another load of the run completes between the pointer read and the inventory read: " +
      "StaleState, the pointer stays on that load, and its data is still served"
  ) {
    val a = runOf(1)
    val b = runOf(2)
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val a1 = pointerNow(t)
    val spy = new Spy(t)
    // X (a load of B) has read (A, g1); then Y, another load of B, completes
    spy.afterPointerRead =
      () => assert(loaderFor(b, t, () => "token-y-0001").load(b.run.outputRoot).result.isRight)
    err(loaderFor(b, spy, () => "token-x-0001").load(b.run.outputRoot).result) match
      case e: StorageError.StaleState =>
        assert(e.expected == a1.describe, e.message)
        assert(e.actual == s"run ${b.run.runId} generation 2", e.message)
      case other => fail(s"expected StaleState, got $other")
    assert(spy.reads == Vector("pointer", "inventory"), spy.reads.toString)
    assert(spy.log.last == "advance", "X wrote nothing: Y's records already covered B")
    assert(spy.upserts == 0)
    val now = pointerNow(t)
    assert(shapeOf(now) == at(b, 2, Window) && now.loadToken == "token-y-0001", "Y's pointer")
    // the data Y loaded is still served
    assert(t.node(R1).get.properties("prov_runId").cell == b.run.runId)
    val port = portOver(t)
    assert(port.pointer == now)
    assert(ok(port.researcher(ResearcherLookup(R1))).isDefined)
    assert(ok(port.coauthors(CoauthorsQuery(R1, Window))).nonEmpty)
  }

  test("M1: a load of another run completes between the two reads: the rerun cannot re-point") {
    // the review's scenario: X, a rerun of A, has read (A, g1); Y loads B completely. With the
    // inventory read first, X would have seen an unchanged A, read (B, g2) next, and moved the
    // pointer to A over B's records
    val a = runOf(1)
    val b = runOf(2)
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val spy = new Spy(t)
    spy.afterPointerRead = () => assert(load(b, t).isRight)
    err(load(a, spy)) match
      case e: StorageError.StaleState =>
        assert(e.expected == s"run ${a.run.runId} generation 1", e.message)
        assert(e.actual == s"run ${b.run.runId} generation 2", e.message)
      case other => fail(s"expected StaleState, got $other")
    assert(shapeOf(pointerNow(t)) == at(b, 2, Window), "the pointer stays where Y put it")
  }

  // ------------------------------------------------------------------ D-34 item 2: generations

  test(
    "F3: X reads A (g), Y loads B, W reloads A (g+2): X's advance fails, A (g+2) stays current"
  ) {
    val a = runOf(1)
    val b = runOf(2)
    val c = runOf(3)
    val t = new InMemoryGraphTarget()
    ok(load(a, t))
    val a1 = pointerNow(t)
    assert(a1.generation == 1L)
    val spy = new Spy(t)
    // after X has read the pointer and written its records, Y moves A to B and W moves B to A
    spy.beforeAdvance = () =>
      assert(load(b, t).isRight)
      assert(load(a, t).isRight)
    err(load(c, spy)) match
      case e: StorageError.StaleState =>
        assert(e.expected == a1.describe, e.message)
        assert(e.actual == s"run ${a.run.runId} generation 3", e.message)
      case other => fail(s"expected StaleState, got $other")
    assert(spy.log.last == "advance")
    // the pointer names run A again, with A's windows, but it is the pointer of generation 3
    val now = pointerNow(t)
    assert(shapeOf(now) == at(a, 3, Window))
    assert(now.runId == a1.runId && now.windows == a1.windows && now != a1)
    // and the graph is A's: a reader gets A, not C
    assert(t.node(R1).get.properties("prov_runId").cell == a.run.runId)
    assert(ok(portOver(t).researcher(ResearcherLookup(R1))).isDefined)
  }

  test("F3: a different load of the same run is not mistaken for ours (token, not run ID)") {
    val a = runOf(1)
    val t = new InMemoryGraphTarget()
    val spy = new Spy(t)
    // W, another load of the very same run, completes between X's read of "no pointer" and X's
    // advance; X's next pointer has the same run ID, window set and generation as W's
    spy.beforeAdvance =
      () => assert(loaderFor(a, t, () => "token-w-0001").load(a.run.outputRoot).result.isRight)
    err(loaderFor(a, spy, () => "token-x-0001").load(a.run.outputRoot).result) match
      case e: StorageError.StaleState =>
        assert(
          e.expected == "no pointer" && e.actual == s"run ${a.run.runId} generation 1",
          e.message
        )
      case other => fail(s"expected StaleState, got $other")
    assert(pointerNow(t).loadToken == "token-w-0001", "W's pointer is intact")
  }

  test("F3: the generation grows by one per advance and not for a rerun") {
    val a = runOf(1)
    val b = runOf(2)
    val t = new InMemoryGraphTarget()
    assert(ok(load(a, t)).pointer.generation == 1L)
    assert(ok(load(b, t)).pointer.generation == 2L)
    val before = pointerNow(t)
    assert(ok(load(b, t)).pointer == before, "an unchanged rerun keeps the pointer as it is")
    assert(ok(load(a, t)).pointer.generation == 3L)
    assert(pointerNow(t).loadToken != before.loadToken)
  }
