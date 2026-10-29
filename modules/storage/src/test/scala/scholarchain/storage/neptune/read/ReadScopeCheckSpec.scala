package scholarchain.storage.neptune.read

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.RunScope
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.neptune.{GraphScope, InMemoryGraphTarget}
import scholarchain.storage.neptune.NeptuneFixtures.*
import scholarchain.storage.neptune.read.ReadFixtures.*

/** D-05 / D-29 item 2: a read port exists only for a graph whose recorded scope claim equals the
  * expected (environment, run scope). The claim is read once, when the port opens. A refusal sends
  * no data query.
  */
class ReadScopeCheckSpec extends AnyFunSuite:

  private val Win = scholarchain.storage.neptune.NeptuneFixtures.Window
  private lazy val fixture = loaded()
  private def graph: InMemoryGraphTarget = fixture._2

  private def printable(s: String): Boolean = s.forall(c => c >= 0x20 && c <= 0x7e)

  private def scopeReads(exec: InMemoryGraphQueryExecutor): Int =
    exec.received.count(_.template == GraphTemplate.RecordedScope)

  private def pointerReads(exec: InMemoryGraphQueryExecutor): Int =
    exec.received.count(_.template == GraphTemplate.CurrentRun)

  private def openWith(exec: GraphQueryExecutor, expected: GraphScope = LoadedScope) =
    ExecutorGraphReadPort.open(exec, expected, RetryPolicy.NoWait)

  private def refusal(r: Either[StorageError, ExecutorGraphReadPort]): StorageError = r match
    case Left(e) =>
      assert(printable(e.message), s"message is not printable ASCII: ${e.message}")
      e
    case Right(_) => fail("expected the port to refuse to open")

  // ------------------------------------------------------------------ match

  test("match: the port opens, reports the verified scope and serves queries") {
    val exec = executorOver(graph)
    val port = openWith(exec).fold(e => fail(e.message), identity)
    assert(port.scope == LoadedScope)
    assert(port.researcher(ResearcherLookup(R1)).exists(_.exists(_.researcherId == R1)))
    assert(port.coauthors(CoauthorsQuery(R1, Win)).exists(_.size == 2))
  }

  test("match: the claim is read once, not per query") {
    val exec = executorOver(graph)
    val port = openWith(exec).fold(e => fail(e.message), identity)
    assert(exec.callCount == 2 && scopeReads(exec) == 1 && pointerReads(exec) == 1)
    (1 to 20).foreach { _ =>
      port.researcher(ResearcherLookup(R1))
      port.coauthors(CoauthorsQuery(R1, Win))
      port.coauthorEdge(CoauthorEdgeQuery(R1, R2, Win))
      port.neighbourhood(NeighbourhoodQuery(R1, Win))
    }
    assert(exec.callCount == 2 + 80)
    assert(scopeReads(exec) == 1, "the scope claim must not be re-read per query")
    // a rejected request does not re-read it either
    port.coauthors(CoauthorsQuery("bad", Win))
    assert(scopeReads(exec) == 1 && exec.callCount == 82)
  }

  test("a graph whose scope was recorded by claimScope is readable for exactly that scope") {
    val target = new InMemoryGraphTarget()
    val staging = GraphScope(DeploymentEnvironment.Staging, RunScope.Full)
    assert(target.claimScope(staging).isRight)
    // the scope matches but no load has completed: no pointer, no port (see RunPointerReadSpec)
    assert(refusal(openWith(
      executorOver(target),
      staging
    )).isInstanceOf[StorageError.IntegrityFailure])
    assert(target.advancePointer(staging, None, LoadedPointer).isRight)
    assert(openWith(executorOver(target), staging).isRight)
    val e = refusal(openWith(executorOver(target), LoadedScope))
    assert(e.isInstanceOf[StorageError.ScopeMismatch])
  }

  // ------------------------------------------------------------------ mismatch

  test("environment mismatch: ScopeMismatch, and only the one scope read was sent") {
    val exec = executorOver(graph)
    val e = refusal(openWith(exec, GraphScope(DeploymentEnvironment.Staging, RunScope.Bounded)))
    e match
      case StorageError.ScopeMismatch(where, expected, recorded) =>
        assert(where.contains("environment") && expected == "staging" && recorded == "dev")
      case other => fail(s"expected ScopeMismatch, got $other")
    assert(exec.callCount == 1 && scopeReads(exec) == 1)
  }

  test("run scope mismatch: ScopeMismatch, and only the one scope read was sent") {
    val exec = executorOver(graph)
    val e = refusal(openWith(exec, GraphScope(DeploymentEnvironment.Dev, RunScope.Full)))
    e match
      case StorageError.ScopeMismatch(where, expected, recorded) =>
        assert(where.contains("runScope") && expected == "full" && recorded == "bounded")
      case other => fail(s"expected ScopeMismatch, got $other")
    assert(exec.callCount == 1 && scopeReads(exec) == 1)
  }

  // ------------------------------------------------------------------ missing claim

  test("missing claim (an unloaded graph): TargetNotClaimed, and only the scope read was sent") {
    val exec = executorOver(new InMemoryGraphTarget())
    val e = refusal(openWith(exec))
    assert(e.isInstanceOf[StorageError.TargetNotClaimed], e.toString)
    assert(exec.callCount == 1 && scopeReads(exec) == 1)
  }

  // ------------------------------------------------------------------ malformed claim

  private def stubWithClaim(claim: Vector[ujson.Value]) =
    new StubExecutor(Right(Vector.empty), Right(claim))

  private def assertMalformed(label: String, claim: Vector[ujson.Value]): Unit =
    val stub = stubWithClaim(claim)
    refusal(openWith(stub)) match
      case _: StorageError.Invalid => ()
      case other => fail(s"$label: expected Invalid, got $other")
    assert(stub.scopeCalls == 1 && stub.calls == 0, label)

  test("the stub path opens with a valid claim, so the refusals below are the claim's doing") {
    val stub = stubWithClaim(Vector(claimRow("dev", "bounded")))
    assert(openWith(stub).isRight && stub.scopeCalls == 1 && stub.calls == 0)
  }

  test("malformed claims refuse: shape, types, unknown names, duplicates") {
    val ok = claimRow("dev", "bounded").obj
    def without(k: String) = ujson.Obj.from(ok.value.toVector.filterNot(_._1 == k))
    assertMalformed("missing environment", Vector(without("environment")))
    assertMalformed("missing runScope", Vector(without("runScope")))
    assertMalformed(
      "extra key",
      Vector(ujson.Obj("environment" -> "dev", "runScope" -> "bounded", "x" -> 1))
    )
    assertMalformed(
      "environment number",
      Vector(ujson.Obj("environment" -> 1, "runScope" -> "bounded"))
    )
    assertMalformed(
      "runScope null",
      Vector(ujson.Obj("environment" -> "dev", "runScope" -> ujson.Null))
    )
    assertMalformed("environment blank", Vector(claimRow(" ", "bounded")))
    assertMalformed("unknown environment", Vector(claimRow("prod", "bounded")))
    assertMalformed("environment case", Vector(claimRow("Dev", "bounded")))
    assertMalformed("environment padded", Vector(claimRow("dev ", "bounded")))
    assertMalformed("unknown runScope", Vector(claimRow("dev", "partial")))
    assertMalformed("row not an object", Vector(ujson.Str("dev/bounded")))
    assertMalformed("null row", Vector(ujson.Null))
    assertMalformed(
      "two identical claims",
      Vector(claimRow("dev", "bounded"), claimRow("dev", "bounded"))
    )
    assertMalformed(
      "two different claims",
      Vector(claimRow("dev", "bounded"), claimRow("dev", "full"))
    )
  }

  test("a claim over the row bound refuses (three rows)") {
    val row = claimRow("dev", "bounded")
    val stub = stubWithClaim(Vector(row, row, row))
    assert(refusal(openWith(stub)).isInstanceOf[StorageError.Invalid])
    assert(stub.scopeCalls == 1 && stub.calls == 0)
  }

  test("hostile claim values never reach the message unescaped") {
    val stub = stubWithClaim(Vector(claimRow("de\u202Ev\n\u0000\ud800", "boundéd")))
    val e = refusal(openWith(stub))
    assert(e.isInstanceOf[StorageError.Invalid])
    val lower = e.message.toLowerCase
    assert(lower.contains("\\u202e") && lower.contains("\\u00e9"), e.message)
    assert(stub.calls == 0)
  }

  // ------------------------------------------------------------------ failed claim read

  test("a transient fault on the claim read is retried under the bounded policy, then answered") {
    val exec = executorOver(graph)
    exec.failNext(2)
    val port = openWith(exec).fold(e => fail(e.message), identity)
    assert(exec.callCount == 4 && scopeReads(exec) == 3 && pointerReads(exec) == 1)
    assert(port.retries == 2 && port.exhaustedCalls == 0)
    // once open, the claim is still not read again
    port.researcher(ResearcherLookup(R1))
    assert(scopeReads(exec) == 3)
  }

  test("a claim read that stays transient refuses: never a match, no data query, bounded") {
    val stub = new StubExecutor(Right(Vector.empty), Left(StorageError.Transient("throttled")))
    val e = refusal(openWith(stub))
    assert(e.transient)
    assert(stub.scopeCalls == RetryPolicy.NoWait.maxAttempts && stub.calls == 0)
  }

  test("a non-transient claim read error refuses without a retry") {
    val stub = new StubExecutor(
      Right(Vector.empty),
      Left(StorageError.IntegrityFailure("boom"))
    )
    assert(refusal(openWith(stub)) == StorageError.IntegrityFailure("boom"))
    assert(stub.scopeCalls == 1 && stub.calls == 0)
  }

  // ------------------------------------------------------------------ invalid expected scope

  test("an invalid expected scope or missing argument is refused with zero executor calls") {
    val exec = executorOver(graph)
    val nullScope = ExecutorGraphReadPort.open(exec, null, RetryPolicy.NoWait)
    assert(refusal(nullScope).isInstanceOf[StorageError.InvalidArgument])
    val nullEnv =
      ExecutorGraphReadPort.open(exec, GraphScope(null, RunScope.Full), RetryPolicy.NoWait)
    assert(refusal(nullEnv).isInstanceOf[StorageError.InvalidArgument])
    val nullRun =
      ExecutorGraphReadPort.open(
        exec,
        GraphScope(DeploymentEnvironment.Dev, null),
        RetryPolicy.NoWait
      )
    assert(refusal(nullRun).isInstanceOf[StorageError.InvalidArgument])
    val nullExec = ExecutorGraphReadPort.open(null, LoadedScope, RetryPolicy.NoWait)
    assert(refusal(nullExec).isInstanceOf[StorageError.InvalidArgument])
    assert(exec.callCount == 0)
  }

  // ------------------------------------------------------------------ no way around the check

  test("even inside the storage package, only open can make an ExecutorGraphReadPort") {
    val control = scala.compiletime.testing.typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.neptune.read.*
      (x: GraphQueryExecutor, s: GraphScope) => ExecutorGraphReadPort.open(x, s)
    """)
    assert(control.isEmpty, control.map(_.message).toString)
    val viaNew = scala.compiletime.testing.typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.neptune.read.*
      import scholarchain.storage.dynamodb.RetryPolicy
      (x: GraphQueryExecutor, s: GraphScope) => new ExecutorGraphReadPort(x, RetryPolicy.Default, s)
    """)
    assert(viaNew.nonEmpty)
  }

  test("the scope read is a read-only constant template with no parameters") {
    val rq = GraphQueries.renderRecordedScope().fold(e => fail(e.message), identity)
    assert(rq.text eq GraphTemplate.RecordedScope.text)
    assert(rq.parameters.isEmpty && rq.maxRows == 2)
    assert(rq.text.startsWith("MATCH ") && rq.text.endsWith(" LIMIT 2"))
  }
