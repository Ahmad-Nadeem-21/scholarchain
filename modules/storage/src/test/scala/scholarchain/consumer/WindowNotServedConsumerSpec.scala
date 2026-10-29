package scholarchain.consumer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.YearWindow
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.NeptuneFixtures
import scholarchain.storage.vectors.{Deployment, VectorFixtures, VectorQuery}
import scholarchain.storage.neptune.read.{
  CoauthorEdgeQuery,
  CoauthorsQuery,
  NeighbourhoodQuery,
  ReadFixtures,
  ResearcherLookup
}

/** D-33 item 3, from the consumer's side. This class is in a package OUTSIDE
  * `scholarchain.storage`, like rag and services, so it uses only the public error type: a service
  * that serves a request must be able to tell "this graph holds no data of the current run for that
  * window" from "the request is malformed" and from a store fault, with a pattern match.
  */
class WindowNotServedConsumerSpec extends AnyFunSuite:

  /** What a service would do with a read failure. The match is exhaustive over the sealed type, so
    * adding a StorageError case without deciding it here does not compile.
    */
  private def classify(e: StorageError): String = e match
    case _: StorageError.WindowNotServed => "window-not-available"
    case _: StorageError.InvalidArgument => "bad-request"
    case _: StorageError.Transient => "retry-later"
    // a vector deployment with no completed load has nothing to serve yet (S4c)
    case _: StorageError.NoCurrentRun => "not-ready"
    // a missing Terraform index, or a query vector from the wrong model: deployment faults (S4c)
    case _: StorageError.IndexMissing | _: StorageError.EmbeddingModelMismatch => "server-error"
    case _: StorageError.TooLarge | _: StorageError.ConflictingContent | _: StorageError.NotFound |
        _: StorageError.Invalid | _: StorageError.NotLoadable | _: StorageError.ScopeMismatch |
        _: StorageError.TargetNotClaimed | _: StorageError.StaleState |
        _: StorageError.IntegrityFailure =>
      "server-error"

  private val Served = NeptuneFixtures.Window
  private val Other = NeptuneFixtures.Window2
  private val R1 = NeptuneFixtures.R1
  private val R2 = NeptuneFixtures.R2

  private lazy val fixture = ReadFixtures.loaded()

  test("every window-bound read of a window outside the run is WindowNotServed, with no query") {
    val exec = ReadFixtures.executorOver(fixture._2)
    val port = ReadFixtures.openPort(exec)
    val sent = exec.callCount
    val results = Vector(
      port.researcher(ResearcherLookup(R1, Some(Other))),
      port.coauthors(CoauthorsQuery(R1, Other)),
      port.coauthorEdge(CoauthorEdgeQuery(R1, R2, Other)),
      port.neighbourhood(NeighbourhoodQuery(R1, Other))
    )
    results.foreach {
      case Left(e: StorageError.WindowNotServed) =>
        assert(classify(e) == "window-not-available")
        assert(e.window == Other.key && e.servedWindows == Vector(Served.key), e.toString)
        assert(e.runId == port.pointer.runId, e.toString)
        assert(!e.isInstanceOf[StorageError.InvalidArgument] && !e.transient)
      case other => fail(s"expected WindowNotServed, got $other")
    }
    assert(exec.callCount == sent, "nothing was queried")
  }

  test(
    "D-40 item 4: a vector query for an uncovered window is the same typed refusal, nothing sent"
  ) {
    val d = new Deployment
    d.loadOk(VectorFixtures.vectorRun())
    val port = d.open().fold(e => fail(e.message), identity)
    val sent = d.executor.queryCalls
    val q = VectorQuery(
      "researcher-profile",
      d.vectorOf("any question"),
      d.model,
      5,
      window = Some(Other)
    )
    port.query(q) match
      case Left(e: StorageError.WindowNotServed) =>
        assert(classify(e) == "window-not-available")
        assert(e.window == Other.key && e.servedWindows == Vector(Served.key), e.toString)
        assert(e.runId == port.pointer.runId)
      case other => fail(s"expected WindowNotServed, got $other")
    assert(d.executor.queryCalls == sent, "nothing was queried")
    // a malformed window is still a bad request, and a served window still answers
    val bad = port.query(q.copy(window = Some(YearWindow(2020, 2010))))
    assert(bad.left.exists(e => classify(e) == "bad-request"), bad.toString)
    assert(port.query(q.copy(window = Some(Served))).isRight)
  }

  test("a malformed request is still InvalidArgument and a served window still answers") {
    val port = ReadFixtures.openPort(ReadFixtures.executorOver(fixture._2))
    val badWindow = port.coauthors(CoauthorsQuery(R1, YearWindow(2020, 2010)))
    val badId = port.researcher(ResearcherLookup("not an id"))
    Vector(badWindow, badId).foreach {
      case Left(e) =>
        assert(e.isInstanceOf[StorageError.InvalidArgument], e.toString)
        assert(classify(e) == "bad-request")
      case other => fail(s"expected InvalidArgument, got $other")
    }
    val served = port.coauthors(CoauthorsQuery(R1, Served))
    assert(served.isRight, served.toString)
  }

  test("the classification tells the three apart, and the message is printable ASCII") {
    val odd = Character.toString(0x202e)
    val e = StorageError.WindowNotServed("2015-2019", "run" + odd, Vector("2010-2014" + odd))
    assert(classify(e) == "window-not-available")
    assert(classify(StorageError.InvalidArgument("x")) == "bad-request")
    assert(classify(StorageError.Transient("x")) == "retry-later")
    assert(classify(StorageError.IntegrityFailure("x")) == "server-error")
    assert(e.message.forall(c => c >= 0x20 && c <= 0x7e), e.message)
    assert(e.message.contains("is not served") && e.message.contains("2015-2019"))
    assert(StorageError.WindowNotServed(
      "2015-2019",
      "r",
      Vector.empty
    ).message.endsWith("no window"))
  }
