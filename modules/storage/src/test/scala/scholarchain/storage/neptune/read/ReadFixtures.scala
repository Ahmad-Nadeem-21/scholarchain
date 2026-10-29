package scholarchain.storage.neptune.read

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.RunScope
import scholarchain.storage.Fixtures
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{GraphLoadLedger, RetryPolicy}
import scholarchain.storage.neptune.*
import scholarchain.storage.neptune.NeptuneFixtures.NeptuneRun

/** A graph loaded by the real loader into the in-memory target, and the read-only connection the
  * runtime would hold. The data is the S3a fixture graph (`NeptuneFixtures`).
  */
object ReadFixtures:
  val RoleArn = "arn:aws:iam::123456789012:role/scholarchain-runtime-graph-read"

  def reference: CredentialRef = CredentialRef.parse(RoleArn).toOption.get

  def endpoint: GraphEndpoint = GraphEndpoint.parse("graph.example.internal:8182").toOption.get

  def readerConnection: ReadOnlyGraphConnection =
    new ReadOnlyGraphConnection(endpoint, ReaderCredential(reference))

  def writerConnection: WriterGraphConnection =
    new WriterGraphConnection(endpoint, WriterCredential(reference))

  /** Runs the real loader on the fixture run and returns the filled target. */
  def loaded(nr: NeptuneRun = NeptuneFixtures.neptuneRun()): (NeptuneRun, InMemoryGraphTarget) =
    val target = new InMemoryGraphTarget()
    val loader = new NeptuneRunLoader(
      nr.run.store,
      nr.rows,
      target,
      Fixtures.layout(),
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.NoWait,
      // a fixed nonce, so every load of the fixture run leaves the same pointer
      loadTokens = () => "token-fixture-load"
    )
    loader.load(nr.run.outputRoot).result match
      case Right(_) => (nr, target)
      case Left(e) => throw new AssertionError(s"fixture load failed: ${e.message}")

  def executorOver(target: InMemoryGraphTarget): InMemoryGraphQueryExecutor =
    new InMemoryGraphQueryExecutor(target, readerConnection)

  /** The scope `loaded()` records: the fixture layout's environment and run scope. */
  val LoadedScope: GraphScope = GraphScope(DeploymentEnvironment.Dev, RunScope.Bounded)

  def claimRow(env: String, runScope: String): ujson.Value =
    ujson.Obj("environment" -> env, "runScope" -> runScope)

  /** The current-run pointer `loaded()` leaves: the fixture run and its one window. */
  lazy val LoadedPointer: RunPointer =
    loaded()._2.currentPointer.fold(e => throw new AssertionError(e.message), identity).getOrElse(
      throw new AssertionError("the fixture load left no pointer")
    )

  /** Renders a request for the fixture graph's current run. */
  def render(q: GraphQuery): Either[StorageError, RenderedQuery] =
    GraphQueries.render(q, LoadedPointer)

  def pointerRow(p: RunPointer): ujson.Value =
    ujson.Obj(
      "runId" -> p.runId,
      "windowsJson" -> p.windowsJson,
      "generation" -> ujson.Num(p.generation.toDouble),
      "loadToken" -> p.loadToken
    )

  /** Opens a read port over `exec`, expecting `LoadedScope`; fails the test if it refuses. */
  def openPort(
      exec: GraphQueryExecutor,
      expected: GraphScope = LoadedScope
  ): ExecutorGraphReadPort =
    ExecutorGraphReadPort.open(exec, expected, RetryPolicy.NoWait) match
      case Right(p) => p
      case Left(e) => throw new AssertionError(s"read port refused to open: ${e.message}")

  /** An executor that returns `reply` to every data query, whatever it asks. The scope read is
    * answered from `claim` (default: the scope `loaded()` records), so a test can use it to feed
    * malformed results to an open port. The current-run read is answered from `pointer` (default:
    * the fixture run's pointer). `calls` counts data queries; `scopeCalls` the scope reads;
    * `pointerCalls` the current-run reads.
    */
  final class StubExecutor(
      var reply: Either[StorageError, Vector[ujson.Value]],
      var claim: Either[StorageError, Vector[ujson.Value]] =
        Right(Vector(claimRow("dev", "bounded"))),
      var pointer: Either[StorageError, Vector[ujson.Value]] =
        Right(Vector(pointerRow(LoadedPointer)))
  ) extends GraphQueryExecutor:
    var calls = 0
    var scopeCalls = 0
    var pointerCalls = 0
    def connection: ReadOnlyGraphConnection = readerConnection
    def execute(query: RenderedQuery): Either[StorageError, Vector[ujson.Value]] =
      if query.template == GraphTemplate.RecordedScope then
        scopeCalls += 1
        claim
      else if query.template == GraphTemplate.CurrentRun then
        pointerCalls += 1
        pointer
      else
        calls += 1
        reply
