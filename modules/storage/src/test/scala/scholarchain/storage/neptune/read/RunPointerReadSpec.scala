package scholarchain.storage.neptune.read

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.neptune.{InMemoryGraphTarget, NeptuneFixtures, RunPointer}
import scholarchain.storage.neptune.NeptuneFixtures.*
import scholarchain.storage.neptune.read.ReadFixtures.*

/** The read side of M1 (D-32): the port reads the current-run pointer when it opens, serves that
  * run, and decodes the per-window present list.
  *
  *   - a missing or malformed pointer refuses to open, with no data query sent;
  *   - every data query carries the pointer's run ID as a parameter, the text stays constant;
  *   - a node of another run is refused by the decoder as well;
  *   - an optional metric is read only when its window lists it.
  */
class RunPointerReadSpec extends AnyFunSuite:

  private val Win = NeptuneFixtures.Window
  private val M = "m_2010_2014_"

  private lazy val fixture = loaded()
  private def graph: InMemoryGraphTarget = fixture._2

  private def ok[A](e: Either[StorageError, A]): A = e.fold(x => fail(x.message), identity)

  private def openOn(stub: StubExecutor) =
    ExecutorGraphReadPort.open(stub, LoadedScope, RetryPolicy.NoWait)

  private def printable(s: String): Boolean = s.forall(c => c >= 0x20 && c <= 0x7e)

  // ------------------------------------------------------------------ open reads the pointer

  test("open reads the scope, then the pointer, once, and the port is pinned to it") {
    val exec = executorOver(graph)
    val port = openPort(exec)
    assert(port.pointer == LoadedPointer && port.pointer.windows == Vector(Win.key))
    assert(exec.received.map(_.template) == Vector(
      GraphTemplate.RecordedScope,
      GraphTemplate.CurrentRun
    ))
    port.researcher(ResearcherLookup(R1))
    port.coauthors(CoauthorsQuery(R1, Win))
    assert(exec.received.count(_.template == GraphTemplate.CurrentRun) == 1, "not read per query")
  }

  test("a graph with a scope claim but no pointer refuses to open: zero data queries") {
    val target = new InMemoryGraphTarget()
    assert(target.claimScope(LoadedScope).isRight)
    val exec = executorOver(target)
    val r = ExecutorGraphReadPort.open(exec, LoadedScope, RetryPolicy.NoWait)
    r match
      case Left(e: StorageError.IntegrityFailure) =>
        assert(e.message.contains("no current-run pointer") && printable(e.message), e.message)
      case other => fail(s"expected IntegrityFailure, got $other")
    assert(exec.received.map(_.template) == Vector(
      GraphTemplate.RecordedScope,
      GraphTemplate.CurrentRun
    ))
  }

  test("a scope refusal comes first: the pointer is not even read") {
    val stub =
      new StubExecutor(Right(Vector.empty), claim = Right(Vector(claimRow("staging", "full"))))
    assert(openOn(stub).left.exists(_.isInstanceOf[StorageError.ScopeMismatch]))
    assert(stub.scopeCalls == 1 && stub.pointerCalls == 0 && stub.calls == 0)
  }

  private def assertMalformed(label: String, rows: Vector[ujson.Value]): Unit =
    val stub = new StubExecutor(Right(Vector.empty), pointer = Right(rows))
    openOn(stub) match
      case Left(e: StorageError.Invalid) => assert(printable(e.message), label)
      case other => fail(s"$label: expected Invalid, got $other")
    assert(stub.scopeCalls == 1 && stub.pointerCalls == 1 && stub.calls == 0, label)

  test("the stub path opens with a valid pointer, so the refusals below are the pointer's doing") {
    val stub = new StubExecutor(Right(Vector.empty))
    val port = openOn(stub).fold(e => fail(e.message), identity)
    assert(port.pointer == LoadedPointer && stub.pointerCalls == 1 && stub.calls == 0)
  }

  test("malformed pointers refuse to open: shape, types, run ID, window set, duplicates") {
    val good = pointerRow(LoadedPointer).obj
    def with_(k: String, v: ujson.Value) = ujson.Obj.from(good.value.toVector.map {
      case (`k`, _) => k -> v
      case other => other
    })
    def without(k: String) = ujson.Obj.from(good.value.toVector.filterNot(_._1 == k))
    assertMalformed("missing runId", Vector(without("runId")))
    assertMalformed("missing windowsJson", Vector(without("windowsJson")))
    assertMalformed("missing generation", Vector(without("generation")))
    assertMalformed("missing loadToken", Vector(without("loadToken")))
    assertMalformed("generation zero", Vector(with_("generation", 0)))
    assertMalformed("generation negative", Vector(with_("generation", -1)))
    assertMalformed("generation fraction", Vector(with_("generation", 1.5)))
    assertMalformed("generation text", Vector(with_("generation", "1")))
    assertMalformed("generation null", Vector(with_("generation", ujson.Null)))
    assertMalformed("generation over the limit", Vector(with_("generation", 9.5e15)))
    assertMalformed("loadToken number", Vector(with_("loadToken", 5)))
    assertMalformed("loadToken null", Vector(with_("loadToken", ujson.Null)))
    assertMalformed("loadToken short", Vector(with_("loadToken", "abc")))
    assertMalformed("loadToken with a space", Vector(with_("loadToken", "token with space")))
    assertMalformed(
      "extra key",
      Vector(ujson.Obj.from(good.value.toVector :+ ("x" -> ujson.Num(1))))
    )
    assertMalformed("runId number", Vector(with_("runId", 1)))
    assertMalformed("runId null", Vector(with_("runId", ujson.Null)))
    assertMalformed("runId blank", Vector(with_("runId", " ")))
    assertMalformed("runId not a run ID", Vector(with_("runId", "run:v1:zz")))
    assertMalformed("runId padded", Vector(with_("runId", LoadedPointer.runId + " ")))
    assertMalformed("windowsJson number", Vector(with_("windowsJson", 5)))
    assertMalformed("windowsJson not json", Vector(with_("windowsJson", "nope")))
    assertMalformed("windowsJson not an array", Vector(with_("windowsJson", "{}")))
    assertMalformed("windowsJson not strings", Vector(with_("windowsJson", "[1]")))
    assertMalformed("window not a key", Vector(with_("windowsJson", """["2010"]""")))
    assertMalformed("window inverted", Vector(with_("windowsJson", """["2014-2010"]""")))
    assertMalformed(
      "windows unsorted",
      Vector(with_("windowsJson", """["2015-2019","2010-2014"]"""))
    )
    assertMalformed(
      "windows repeated",
      Vector(with_("windowsJson", """["2010-2014","2010-2014"]"""))
    )
    assertMalformed("row not an object", Vector(ujson.Str("run")))
    assertMalformed("null row", Vector(ujson.Null))
    assertMalformed("two pointers", Vector(good, good))
    assertMalformed("hostile run ID", Vector(with_("runId", "run:v1:\u202E\u0000\ud800")))
  }

  /** Throttles the first `faults` current-run reads, then answers from `inner`. */
  private final class FlakyRun(inner: GraphQueryExecutor, var faults: Int)
      extends GraphQueryExecutor:
    var pointerReads = 0
    def connection = inner.connection
    def execute(q: RenderedQuery): Either[StorageError, Vector[ujson.Value]] =
      if q.template == GraphTemplate.CurrentRun then
        pointerReads += 1
        if faults > 0 then
          faults -= 1
          Left(StorageError.Transient("throttled"))
        else inner.execute(q)
      else inner.execute(q)

  test("a pointer read that is transient is retried under the bounded policy, then answered") {
    val flaky = new FlakyRun(executorOver(graph), 2)
    val port = ExecutorGraphReadPort.open(flaky, LoadedScope, RetryPolicy.NoWait)
      .fold(e => fail(e.message), identity)
    assert(port.retries == 2 && flaky.pointerReads == 3 && port.pointer == LoadedPointer)
  }

  test("a pointer read that stays transient refuses; a non-transient error is not retried") {
    val stuck =
      new StubExecutor(Right(Vector.empty), pointer = Left(StorageError.Transient("throttled")))
    val e = openOn(stuck).left.getOrElse(fail("expected a refusal"))
    assert(e.transient && stuck.pointerCalls == RetryPolicy.NoWait.maxAttempts && stuck.calls == 0)
    val broken =
      new StubExecutor(Right(Vector.empty), pointer = Left(StorageError.IntegrityFailure("boom")))
    assert(openOn(broken) == Left(StorageError.IntegrityFailure("boom")))
    assert(broken.pointerCalls == 1 && broken.calls == 0)
  }

  // ------------------------------------------------------------------ the run is a parameter

  test("every data query carries the pointer's run ID as a parameter and the constant text") {
    val exec = executorOver(graph)
    val port = openPort(exec)
    port.researcher(ResearcherLookup(R1))
    port.coauthors(CoauthorsQuery(R1, Win))
    port.coauthorEdge(CoauthorEdgeQuery(R1, R2, Win))
    port.neighbourhood(NeighbourhoodQuery(R1, Win))
    val data = exec.received.drop(2)
    assert(data.size == 4)
    data.foreach { q =>
      assert(q.parameters("runId") == QueryParam.Text(LoadedPointer.runId), q.template.id)
      assert(q.text eq q.template.text)
      assert(q.template.text.contains("$runId") && !q.template.text.contains(LoadedPointer.runId))
      assert(ujson.read(q.parametersJson)("runId").str == LoadedPointer.runId)
    }
  }

  test("a window outside the run's set is refused before any query, whatever the request") {
    val exec = executorOver(graph)
    val port = openPort(exec)
    val sent = exec.callCount
    Vector[GraphQuery](
      ResearcherLookup(R1, Some(Window2)),
      CoauthorsQuery(R1, Window2),
      CoauthorEdgeQuery(R1, R2, Window2),
      NeighbourhoodQuery(R1, Window2)
    ).foreach { q =>
      val r = GraphQueries.render(q, port.pointer)
      r match
        case Left(e: StorageError.WindowNotServed) =>
          val m = e.message
          assert(
            m.contains("2015-2019 is not served") && m.contains("2010-2014") && printable(m),
            m
          )
          assert(e.window == "2015-2019" && e.runId == port.pointer.runId, e.toString)
          assert(e.servedWindows == port.pointer.windows, e.toString)
        case other => fail(s"$q: expected a refusal, got $other")
    }
    assert(port.researcher(ResearcherLookup(R1, Some(Window2))).isLeft)
    assert(exec.callCount == sent, "no query was sent")
  }

  test("a pointer with no window serves no window query but still serves the researcher lookup") {
    val none = ok(RunPointer.of(LoadedPointer.runId, Vector.empty, 1L, "token-empty"))
    assert(GraphQueries.render(CoauthorsQuery(R1, Win), none).isLeft)
    assert(GraphQueries.render(ResearcherLookup(R1), none).isRight)
    assert(GraphQueries.render(ResearcherLookup(R1, Some(Win)), none).isLeft)
    assert(GraphQueries.render(ResearcherLookup(R1), null).isLeft)
  }

  // ------------------------------------------------------------------ the decoder

  private def validRows(q: GraphQuery): Vector[ujson.Value] =
    ok(executorOver(graph).execute(render(q).toOption.get))

  private def copies(rows: Vector[ujson.Value]): Vector[ujson.Obj] = rows.map(r => copyRow(r.obj))

  /** The nested object itself (not a copy), so a test can edit it in place. */
  private def sub(o: ujson.Obj, key: String): ujson.Obj = o.value(key) match
    case x: ujson.Obj => x
    case other => fail(s"$key is not an object: $other")

  private def props(o: ujson.Obj): ujson.Obj = sub(sub(o, "r"), "~properties")

  private def stub(rows: Vector[ujson.Value]) =
    val s = new StubExecutor(Right(rows))
    (s, openPort(s))

  private def invalid(r: Either[StorageError, Any], what: String): Unit = r match
    case Left(StorageError.Invalid(_, ps)) =>
      assert(ps.nonEmpty && r.left.exists(e => printable(e.message)), what)
    case other => fail(s"$what: expected Invalid, got $other")

  test("a Researcher node of another run is refused by the decoder, not just by the query") {
    val rows = copies(validRows(ResearcherLookup(R1)))
    props(rows.head)("prov_runId") = "run:v1:" + "d" * 32
    val (_, port) = stub(rows.toVector)
    val r = port.researcher(ResearcherLookup(R1))
    invalid(r, "other run")
    assert(r.left.exists(_.message.contains("is not the current run")), r.toString)
    // a missing prov_runId is refused too
    val bare = copies(validRows(ResearcherLookup(R1)))
    props(bare.head).value.remove("prov_runId")
    invalid(stub(bare.toVector)._2.researcher(ResearcherLookup(R1)), "no prov_runId")
  }

  test("a window's optional metrics are read only when its present list names them") {
    val rows = copies(validRows(ResearcherLookup(R1)))
    // the fixture window lists communityId, communitySize and coreness
    assert(props(
      rows.head
    )(M + "presentOptionalJson").str == """["communityId","communitySize","coreness"]""")
    // a stale bridge score left by an older run: not listed, so not read, not even validated
    props(rows.head)(M + "bridgeScore") = "stale garbage"
    props(rows.head)(M + "bridgeMethod") = 17
    val v = ok(stub(rows.toVector)._2.researcher(ResearcherLookup(R1))).get.metrics.head
    assert(v.bridgeScore.isEmpty && v.bridgeMethod.isEmpty)
    assert(v.communityId.isDefined && v.coreness.contains(1L) && v.communitySize.contains(3L))
    // an optional metric that is listed is read, and a value that is not valid is refused
    props(rows.head)(M + "presentOptionalJson") =
      """["bridgeMethod","bridgeScore","communityId","communitySize","coreness"]"""
    invalid(stub(rows.toVector)._2.researcher(ResearcherLookup(R1)), "listed but malformed")
    props(rows.head)(M + "bridgeScore") = 0.5
    props(rows.head)(M + "bridgeMethod") = "participation-coefficient-v1"
    val full = ok(stub(rows.toVector)._2.researcher(ResearcherLookup(R1))).get.metrics.head
    assert(
      full.bridgeScore.contains(0.5) && full.bridgeMethod.contains("participation-coefficient-v1")
    )
  }

  test("a value an older run left for an optional metric the list omits is never served") {
    val rows = copies(validRows(ResearcherLookup(R1)))
    props(rows.head)(M + "presentOptionalJson") = "[]"
    // community, size and coreness are still on the node, but the window says it has none
    val v = ok(stub(rows.toVector)._2.researcher(ResearcherLookup(R1))).get.metrics.head
    assert(v.communityId.isEmpty && v.communitySize.isEmpty && v.coreness.isEmpty)
  }

  test("a malformed or missing present list refuses the result") {
    def mutate(label: String)(f: ujson.Obj => Unit): Unit =
      val rows = copies(validRows(ResearcherLookup(R1)))
      f(props(rows.head))
      invalid(stub(rows.toVector)._2.researcher(ResearcherLookup(R1)), label)
    val key = M + "presentOptionalJson"
    mutate("missing")(_.value.remove(key))
    mutate("null")(_(key) = ujson.Null)
    mutate("number")(_(key) = 3)
    mutate("not json")(_(key) = "nope")
    mutate("not an array")(_(key) = "{}")
    mutate("not strings")(_(key) = "[1]")
    mutate("unknown name")(_(key) = """["bogus"]""")
    mutate("a required metric")(_(key) = """["publicationCount"]""")
    mutate("unsorted")(_(key) = """["coreness","communityId","communitySize"]""")
    mutate("repeated")(_(key) = """["communityId","communityId","communitySize","coreness"]""")
    // listed but the value is missing
    mutate("listed coreness missing")(_.value.remove(M + "coreness"))
    mutate("listed communityId null")(_(M + "communityId") = ujson.Null)
    // the pair rule: communityId without communitySize and the reverse
    mutate("communityId without size")(_(key) = """["communityId","coreness"]""")
    mutate("size without communityId")(_(key) = """["communitySize","coreness"]""")
  }

  test("a stale window of an older run is neither validated nor counted; a current one is") {
    val rows = copies(validRows(ResearcherLookup(R1)))
    val p = props(rows.head)
    // a complete second window of an older run, then break it badly
    p.value.toVector.filter(_._1.startsWith(M)).foreach((k, v) =>
      p(k.replace("2010_2014", "2015_2019")) = v
    )
    p.value.keys.filter(_.startsWith("m_2015_2019_")).toVector.foreach(k => p(k) = ujson.Null)
    val (_, port) = stub(rows.toVector)
    val v = ok(port.researcher(ResearcherLookup(R1))).get
    assert(v.metrics.map(_.window) == Vector(Win))
    // the same damage in the current window refuses
    val bad = copies(validRows(ResearcherLookup(R1)))
    props(bad.head).value.keys.filter(_.startsWith(M)).toVector.foreach(k =>
      props(bad.head)(k) = ujson.Null
    )
    invalid(stub(bad.toVector)._2.researcher(ResearcherLookup(R1)), "current window damaged")
  }
