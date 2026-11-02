package scholarchain.rag.runtime

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.core.model.YearWindow
import scholarchain.rag.TestSupport
import scholarchain.rag.embedding.{HashingTextEmbedder, ModelMismatch, PinnedQueryEmbedder}
import scholarchain.rag.graph.{GraphFake, GraphSession}
import scholarchain.rag.retrieval.{SemanticRequest, SemanticRetriever}
import scholarchain.rag.semantic.SemanticContextBounds
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.read.ResearcherLookup
import scholarchain.storage.vectors.{
  DroppedHits,
  EmbeddingTextSource,
  EmbeddingWorkItem,
  VectorQuery,
  VectorQueryPort,
  VectorQueryResult
}

/** Phase 10 10-0r, P-6: the port refresher, with fakes and a caller-supplied tick. A "load" is a
  * move of the pointer variables; no thread, timer or store is involved.
  */
class PortRefresherSpec extends AnyFunSuite:

  private val RunA = "run:v1:" + "a" * 32
  private val RunB = "run:v1:" + "b" * 32
  private val ModelV1: EmbeddingModelIdentity = TestSupport.model()
  private val ModelV2: EmbeddingModelIdentity = TestSupport.model(version = "v2")
  private val W1: YearWindow = GraphFake.W1

  /** A vector port that serves nothing and says which run it is. */
  private final class RunPort(val runId: String) extends VectorQueryPort:
    var queries = 0
    def query(q: VectorQuery): Either[StorageError, VectorQueryResult] =
      queries += 1
      Right(VectorQueryResult(runId, Vector.empty, DroppedHits(0, 0, 0, 0)))

  /** The world: the graph and vector pointers a test moves, and switches that make a reopen fail.
    */
  private final class World:
    var graphRun: String = RunA
    var graphGen: Long = 1L
    var vectorRun: String = RunA
    var vectorGen: Long = 1L
    var vectorModel: EmbeddingModelIdentity = ModelV1
    var graphFails: Option[StorageError] = None
    var vectorFails: Option[StorageError] = None
    var graphThrows = false
    var graphOpens = 0
    var vectorOpens = 0
    val graphs = scala.collection.mutable.Map.empty[String, GraphFake]
    val vectorPorts = scala.collection.mutable.Map.empty[String, RunPort]

    def graphOf(run: String): GraphFake = graphs.getOrElseUpdate(
      run, {
        val g = new GraphFake(run)
        g.addResearcher(1, "Alda Quorvane", Vector(GraphFake.metrics(W1)))
        g
      }
    )

    def openGraph(): Either[StorageError, GraphSession] =
      graphOpens += 1
      if graphThrows then throw new IllegalStateException("boom")
      graphFails.toLeft {
        val g = graphOf(graphRun)
        GraphSession(g, g.runId, g.served.map(_.key), graphGen, () => 0)
      }

    def openVector(): Either[StorageError, VectorSession] =
      vectorOpens += 1
      vectorFails.toLeft {
        val p = vectorPorts.getOrElseUpdate(vectorRun, new RunPort(vectorRun))
        VectorSession(p, vectorRun, vectorModel, vectorGen)
      }

    /** A load completes: both pointers move to run B. */
    def loadB(): Unit =
      graphRun = RunB; graphGen = 2L; vectorRun = RunB; vectorGen = 2L

  private val Interval = 1000L
  private val StaleGap = 250L

  private def refresher(
      w: World,
      health: RuntimeHealth = new RuntimeHealth(),
      queryModel: EmbeddingModelIdentity = ModelV1
  ): PortRefresher =
    PortRefresher
      .of(() => w.openGraph(), () => w.openVector(), queryModel, health, Interval, StaleGap)
      .fold(m => fail(m), identity)

  private val Bounds = SemanticContextBounds.of(10, 3000, 30000, 5000).toOption.get
  private val NeverRead = new EmbeddingTextSource:
    def text(item: EmbeddingWorkItem): Either[StorageError, String] = fail("must not be read")

  private def retrieverOver(r: PortRefresher, model: EmbeddingModelIdentity = ModelV1) =
    SemanticRetriever.over(
      PinnedQueryEmbedder.of(new HashingTextEmbedder(model), model).toOption.get,
      r.vectorPorts,
      NeverRead,
      Bounds
    )

  private def ask(r: SemanticRetriever): String =
    r.retrieve(SemanticRequest("any question", "researcher-profile", 3))
      .fold(e => fail(e.message), _.runId)

  // ---------------------------------------------------------------- the interval trigger

  test(
    "P-6 probe: a load advances the pointer; the interval tick swaps BOTH ports to the new run"
  ) {
    val w = new World
    val r = refresher(w)
    assert(r.tick(0).graph == PortChange.Opened(RunA) && r.current().toOption.get.runId == RunA)
    assert(r.currentVector().toOption.get.runId == RunA)
    w.loadB()
    // before the interval nothing is reopened: no store read, the held ports are served
    assert(!r.tick(Interval - 1).attempted && w.graphOpens == 1 && w.vectorOpens == 1)
    assert(r.current().toOption.get.runId == RunA)
    // at the interval both ports are reopened and swapped
    val out = r.tick(Interval)
    assert(out.graph == PortChange.Swapped(RunA, RunB))
    assert(out.vector == PortChange.Swapped(RunA, RunB))
    assert(r.current().toOption.get.runId == RunB && r.current().toOption.get.generation == 2L)
    assert(r.currentVector().toOption.get.runId == RunB)
    // the pointer did not move again: the next due tick keeps the held ports
    assert(r.tick(2 * Interval).graph == PortChange.Unchanged(RunB))
    val s = r.healthSignal.snapshot()
    assert(s.graph.runId.contains(RunB) && s.graph.refreshes == 3 && s.vector.refreshes == 3)
  }

  test("P-6 probe: a query in flight keeps its run; the next query gets the new one") {
    val w = new World
    val r = refresher(w)
    r.tick(0)
    // graph: a query takes ONE session, as the pipeline does
    val inflight = r.current().toOption.get
    // vector: a query takes ONE snapshot of the retriever, as the semantic agent does
    val retriever = retrieverOver(r)
    val pinnedForQuery = retriever.snapshot()

    w.loadB()
    r.tick(Interval)

    assert(inflight.runId == RunA)
    inflight.port.researcher(ResearcherLookup(GraphFake.rid(1), Some(W1)))
    assert(w.graphOf(RunA).count("researcher") == 1 && w.graphOf(RunB).count("researcher") == 0)
    assert(ask(pinnedForQuery) == RunA, "the in-flight vector call still reads the old run")
    // the next query: new run, on both sides
    val next = r.current().toOption.get
    next.port.researcher(ResearcherLookup(GraphFake.rid(1), Some(W1)))
    assert(next.runId == RunB && w.graphOf(RunB).count("researcher") == 1)
    assert(ask(retriever.snapshot()) == RunB)
    assert(ask(retriever) == RunB, "an unpinned retriever follows the refresher")
    assert(w.vectorPorts(RunA).queries == 1 && w.vectorPorts(RunB).queries == 2)
  }

  // ---------------------------------------------------------------- failure keeps the old port

  test("P-6 probe: a failed refresh keeps the old ports, records the failure, and retries later") {
    val w = new World
    val health = new RuntimeHealth()
    val r = refresher(w, health)
    r.tick(0)
    val before = r.current().toOption.get
    val vBefore = r.currentVector().toOption.get
    w.loadB()
    w.graphFails = Some(StorageError.Transient("pointer read throttled"))
    w.vectorFails = Some(StorageError.Transient("vector pointer read throttled"))

    val out = r.tick(Interval)
    assert(out.failed && out.graph.isInstanceOf[PortChange.Failed])
    // nothing is null or half-open: the OLD sessions are still the held ones
    assert((r.current().toOption.get eq before) && (r.currentVector().toOption.get eq vBefore))
    assert(r.current().toOption.get.runId == RunA)
    val s = health.snapshot()
    assert(s.graph.failures == 1 && s.graph.lastFailure.exists(_.contains("throttled")))
    assert(s.vector.failures == 1 && s.vector.runId.contains(RunA))
    assert(s.ready, "an old port that still serves is not a reason to be not ready")

    // the next due tick succeeds: swapped, and the failure text is cleared
    w.graphFails = None
    w.vectorFails = None
    val ok = r.tick(2 * Interval)
    assert(ok.graph == PortChange.Swapped(RunA, RunB) && !ok.failed)
    val s2 = health.snapshot()
    assert(s2.graph.lastFailure.isEmpty && s2.graph.failures == 1 && s2.graph.runId.contains(RunB))
  }

  test("P-6: the graph and the vector side fail independently; an open that throws is typed") {
    val w = new World
    val r = refresher(w)
    r.tick(0)
    w.loadB()
    w.vectorFails = Some(StorageError.Transient("no"))
    val out = r.tick(Interval)
    assert(out.graph == PortChange.Swapped(
      RunA,
      RunB
    ) && out.vector.isInstanceOf[PortChange.Failed])
    assert(r.current().toOption.get.runId == RunB && r.currentVector().toOption.get.runId == RunA)

    w.graphThrows = true
    val t = r.tick(2 * Interval)
    t.graph match
      case PortChange.Failed(_: StorageError.Invalid) => succeed
      case other => fail(other.toString)
    assert(r.current().toOption.get.runId == RunB, "the throw left the held port alone")
  }

  test("P-6: with no port held, a failed open holds nothing and the next use tries again") {
    val w = new World
    val r = refresher(w)
    w.graphFails = Some(StorageError.NoCurrentRun("graph"))
    assert(r.current().isLeft && r.currentVector().isRight)
    w.graphFails = None
    assert(r.current().toOption.exists(_.runId == RunA))
    assert(w.graphOpens == 2)
  }

  test("P-6: refresh() (the GraphPortProvider contract) reports a failure but keeps the old port") {
    val w = new World
    val r = refresher(w)
    r.tick(0)
    w.loadB()
    w.graphFails = Some(StorageError.Transient("down"))
    assert(r.refresh().isLeft)
    assert(r.current().toOption.get.runId == RunA)
    w.graphFails = None
    assert(r.refresh().toOption.get.runId == RunB)
  }

  // ---------------------------------------------------------------- the stale-run signal

  test("P-6: storage has no exact stale-run error; two typed errors are rate-limited hints") {
    assert(StaleRun.isHint(StorageError.NoCurrentRun("x")))
    assert(StaleRun.isHint(StorageError.WindowNotServed("2010-2011", RunA, Vector("2015-2019"))))
    Seq(
      StorageError.Transient("t"),
      StorageError.NotFound("s3://b/k"),
      StorageError.InvalidArgument("x"),
      StorageError.EmbeddingModelMismatch("a", "b"),
      StorageError.Invalid("row", Vector("prov_runId is not the current run"))
    ).foreach(e => assert(!StaleRun.isHint(e), e.toString))
  }

  test(
    "P-6 probe: a stale-run hint refreshes before the interval, but not more often than the gap"
  ) {
    val w = new World
    val r = refresher(w)
    r.tick(0)
    w.loadB()
    r.noteError(StorageError.Transient("not a hint"))
    assert(!r.tick(StaleGap).attempted, "a non-hint changes nothing")
    r.noteError(StorageError.WindowNotServed("2010-2011", RunA, Vector.empty))
    assert(!r.tick(StaleGap - 1).attempted, "inside the gap the hint waits")
    val out = r.tick(StaleGap)
    assert(out.graph == PortChange.Swapped(RunA, RunB) && out.vector == PortChange.Swapped(
      RunA,
      RunB
    ))
    // the hint is consumed; a new one inside the gap of the new attempt waits again
    r.markStale()
    assert(!r.tick(StaleGap + StaleGap - 1).attempted)
    assert(r.tick(2 * StaleGap).attempted)
  }

  // ---------------------------------------------------------------- readiness (P-7 d)

  test(
    "P-7d probe: a refresh onto a run of another embedding model reports not-ready, with both identities"
  ) {
    val w = new World
    val health = new RuntimeHealth()
    val r = refresher(w, health)
    r.tick(0)
    assert(health.ready && health.snapshot().semantic == SemanticHealth.Ok)

    // a load with another embedding model completes
    w.loadB()
    w.vectorModel = ModelV2
    r.tick(Interval)
    val s = health.snapshot()
    assert(!s.ready && !health.ready)
    assert(s.semantic == SemanticHealth.ModelMismatchDetected(
      ModelMismatch(ModelV2.fingerprint, ModelV1.fingerprint)
    ))
    assert(s.notReadyCodes == Vector("EMBEDDING_MODEL_MISMATCH"))
    // the new port is held (so queries get the typed refusal), and the graph path is unaffected
    assert(r.currentVector().toOption.get.model == ModelV2 && r.current().isRight)

    // a later load with the deployment's model clears it
    w.vectorModel = ModelV1
    w.vectorGen = 3L
    r.tick(2 * Interval)
    assert(health.ready && health.snapshot().semantic == SemanticHealth.Ok)
  }

  test("PortRefresher.of refuses a missing part and a non-positive interval") {
    val w = new World
    val h = new RuntimeHealth()
    def of(i: Long, gap: Long, model: EmbeddingModelIdentity = ModelV1) =
      PortRefresher.of(() => w.openGraph(), () => w.openVector(), model, h, i, gap)
    assert(of(0, 0).isLeft && of(-1, 0).isLeft && of(10, -1).isLeft && of(10, 0, null).isLeft)
    assert(of(10, 0).isRight)
    assert(PortRefresher.of(null, () => w.openVector(), ModelV1, h, 10, 0).isLeft)
  }
end PortRefresherSpec
