package scholarchain.rag.graph

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.{QueryOperation as Op, RunScope}
import scholarchain.rag.graph.GraphFake.*
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.neptune.{
  CredentialRef,
  GraphEndpoint,
  GraphScope,
  ReadOnlyGraphConnection,
  ReaderCredential,
  RunPointer
}
import scholarchain.storage.neptune.read.*

/** The port provider (Phase 7 backlog D-33 item 4). The real `ExecutorGraphReadPort` is opened over
  * a scripted executor, which answers the scope read and the current-run read like a graph and
  * records every data query: the pointer moves from run A to run B between the queries, as a load
  * does. Storage's own fixtures (and so its in-memory loader) are not on rag's test classpath; the
  * loaded-graph path through the real loader is covered by the integration tests under `tests/`.
  */
class GraphPortProviderSpec extends AnyFunSuite:

  private val RunA = "run:v1:" + "a" * 32
  private val RunB = "run:v1:" + "b" * 32
  private val Scope = GraphScope(DeploymentEnvironment.Dev, RunScope.Bounded)

  private def pointer(run: String, generation: Long): RunPointer =
    RunPointer
      .of(run, Vector(W1.key, W2.key), generation, "token-" + run.takeRight(8))
      .fold(e => fail(e.message), identity)

  /** A graph whose current-run pointer a test can move. */
  private final class ScriptedGraph(var current: Either[StorageError, RunPointer])
      extends GraphQueryExecutor:
    val data: mutable.ArrayBuffer[RenderedQuery] = mutable.ArrayBuffer.empty
    var pointerReads = 0

    def connection: ReadOnlyGraphConnection =
      new ReadOnlyGraphConnection(
        GraphEndpoint.parse("graph.example.internal:8182").toOption.get,
        ReaderCredential(
          CredentialRef.parse("arn:aws:iam::123456789012:role/scholarchain-runtime-graph-read")
            .toOption.get
        )
      )

    def execute(query: RenderedQuery): Either[StorageError, Vector[ujson.Value]] =
      if query.template == GraphTemplate.RecordedScope then
        Right(Vector(ujson.Obj("environment" -> "dev", "runScope" -> "bounded")))
      else if query.template == GraphTemplate.CurrentRun then
        pointerReads += 1
        current.map(p =>
          Vector(
            ujson.Obj(
              "runId" -> p.runId,
              "windowsJson" -> p.windowsJson,
              "generation" -> ujson.Num(p.generation.toDouble),
              "loadToken" -> p.loadToken
            )
          )
        )
      else
        data += query
        Right(Vector.empty)

    def dataRunIds: Vector[String] = data.toVector.map(_.parameters("runId")).map {
      case QueryParam.Text(v) => v
      case other => fail(s"unexpected $other")
    }

  private def provider(g: ScriptedGraph) =
    new ExecutorGraphPortProvider(() => ExecutorGraphReadPort.open(g, Scope, RetryPolicy.NoWait))

  test("a provider opens the port on first use and holds it; nothing reopens it on its own") {
    val g = new ScriptedGraph(Right(pointer(RunA, 1)))
    val p = provider(g)
    assert(p.openCount == 0)
    val s1 = p.current().toOption.get
    assert(s1.runId == RunA && s1.generation == 1 && s1.servedWindows == Vector(W1.key, W2.key))
    g.current = Right(pointer(RunB, 2)) // a load completes; the provider is not told
    val s2 = p.current().toOption.get
    assert(s2.runId == RunA && (s2 eq s1) && p.openCount == 1 && g.pointerReads == 1)
  }

  test("load A, query, load B, refresh, query: the second query is answered from run B") {
    val g = new ScriptedGraph(Right(pointer(RunA, 1)))
    val p = provider(g)
    val a = p.current().toOption.get
    assert(a.port.researcher(ResearcherLookup(rid(1), Some(W1))).isRight)
    g.current = Right(pointer(RunB, 2))
    val b = p.refresh().toOption.get
    assert(b.runId == RunB && b.generation == 2 && p.openCount == 2)
    assert(b.port.researcher(ResearcherLookup(rid(1), Some(W1))).isRight)
    assert(g.dataRunIds == Vector(RunA, RunB))
    assert(p.current().toOption.get eq b, "after the refresh the new port is the one held")
  }

  test("a session handed out before the refresh keeps reading its own run: no mixing") {
    val g = new ScriptedGraph(Right(pointer(RunA, 1)))
    val p = provider(g)
    val old = p.current().toOption.get
    g.current = Right(pointer(RunB, 2))
    p.refresh()
    old.port.coauthors(CoauthorsQuery(rid(1), W1))
    old.port.researcher(ResearcherLookup(rid(2), Some(W2)))
    assert(old.runId == RunA && g.dataRunIds == Vector(RunA, RunA))
    assert(old.context("snap").runId == RunA)
  }

  test(
    "a failed reopen holds no port; the old run is never served again, and the next use retries"
  ) {
    val g = new ScriptedGraph(Right(pointer(RunA, 1)))
    val p = provider(g)
    p.current()
    g.current = Left(StorageError.Transient("pointer read throttled"))
    assert(p.refresh().isLeft)
    assert(p.current().isLeft, "the old run A is not served from a stale port")
    g.current = Right(pointer(RunB, 2))
    assert(p.current().toOption.get.runId == RunB && p.openCount == 4)
  }

  test("an open that throws is a typed storage error, not an exception") {
    val p = new ExecutorGraphPortProvider(() => throw new IllegalStateException("boom"))
    p.current() match
      case Left(_: StorageError.Invalid) => succeed
      case other => fail(s"unexpected $other")
  }

  test("a graph without a pointer does not open, so no query can run") {
    val g = new ScriptedGraph(Left(StorageError.IntegrityFailure("no current-run pointer")))
    assert(provider(g).current().isLeft && g.data.isEmpty)
  }

  test("the session reports the retries of its port and an unserved window") {
    val g = new ScriptedGraph(Right(pointer(RunA, 1)))
    val s = provider(g).current().toOption.get
    assert(s.retries() == 0 && s.serves(W1) && !s.serves(W3))
  }

  // ---------------------------------------------------------------- the stage uses one session

  test("one query takes one session: a refresh in the middle of the stage cannot mix two runs") {
    val a = new GraphFake(runId = RunA)
    val b = new GraphFake(runId = RunB)
    a.addResearcher(1, "Alda Quorvane", Vector(metrics(W1), metrics(W2)))
    b.addResearcher(1, "Alda Quorvane", Vector(metrics(W1, p = 99), metrics(W2, p = 99)))
    var held = session(a)
    val swapping = new GraphPortProvider:
      def current() = Right(held)
      def refresh() =
        held = session(b)
        Right(held)
    a.onCall = _ => swapping.refresh() // a load completes during the first read
    val stage = new DeterministicRetrieval(swapping, limits())
    val q = plan(Op.TemporalComparison, Vector(rid(1)), Vector(W1, W2))
    val report = stage
      .execute(
        session(a),
        session(a).context("snap"),
        q,
        Vector(ready(Op.TemporalComparison, rid(1))),
        0
      )
      .toOption.get
    assert(report.runId == RunA && report.evidence.nonEmpty)
    assert(report.evidence.forall(_.provenance.runId == RunA))
    assert(report.evidence.forall(_.attributes("graphRunId") == RunA))
    assert(b.calls == 0, "the second run's port was never read")
    // the next query takes the refreshed session and is answered from run B only
    val next = stage
      .execute(held, held.context("snap"), q, Vector(ready(Op.TemporalComparison, rid(1))), 0)
      .toOption.get
    assert(next.runId == RunB && next.evidence.forall(_.provenance.runId == RunB))
  }
end GraphPortProviderSpec
