package scholarchain.storage.aws

import java.time.Duration

import scala.collection.mutable.ArrayBuffer

import org.scalatest.funsuite.AnyFunSuite
import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.core.exception.ApiCallTimeoutException
import software.amazon.awssdk.services.neptunedata.model.{
  ExecuteOpenCypherQueryRequest,
  ExecuteOpenCypherQueryResponse
}

import scholarchain.core.model.{EdgeType, NodeType}
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.read.*

/** FIXTURE: the count executor with no network (D-08 item 1). */
class SdkGraphCountExecutorSpec extends AnyFunSuite:

  private def row(c: Document): Document = Document.fromList(
    java.util.List.of(Document.fromMap(java.util.Map.of("c", c)))
  )

  /** Records every request; answers `answer` or throws `fail`. */
  private final class Wire(answer: Document, fail: Option[Throwable] = None)
      extends NeptuneQueryWire:
    val requests = ArrayBuffer.empty[ExecuteOpenCypherQueryRequest]
    def executeOpenCypher(r: ExecuteOpenCypherQueryRequest): ExecuteOpenCypherQueryResponse =
      requests += r
      fail.foreach(throw _)
      ExecuteOpenCypherQueryResponse.builder().results(answer).build()

  private def executor(w: NeptuneQueryWire) =
    new SdkGraphCountExecutor(w, ReadFixtures.readerConnection)

  test("the closed list is every node label and edge type of the graph model, in enum order") {
    assert(GraphCounts.Nodes.map(_.label) == NodeType.values.toVector.map(_.wire))
    assert(GraphCounts.Edges.map(_.label) == EdgeType.values.toVector.map(_.wire))
    assert(GraphCounts.All == GraphCounts.Nodes ++ GraphCounts.Edges)
    assert(GraphCounts.All.size == 16)
    assert(GraphCounts.Nodes.forall(_.kind == CountKind.Node))
    assert(GraphCounts.Edges.forall(_.kind == CountKind.Edge))
    assert(CountKind.values.map(_.wire).toSet == Set("node", "edge"))
  }

  test("every text is a constant MATCH ... RETURN count with no parameter and no write word") {
    GraphCounts.Nodes.foreach(q =>
      assert(q.text == s"MATCH (n:${q.label}) RETURN count(n) AS c", q.text)
    )
    GraphCounts.Edges.foreach(q =>
      assert(q.text == s"MATCH ()-[r:${q.label}]->() RETURN count(r) AS c", q.text)
    )
    GraphCounts.All.foreach { q =>
      assert(SdkGraphQueryExecutor.readOnlyText(q.text).isRight, q.text)
      assert(!q.text.contains("$") && !q.text.contains("'") && !q.text.contains("\""), q.text)
      // the same character rule the gate script applies to a label
      assert(q.label.matches("^[A-Za-z0-9_]{1,64}$"), q.label)
    }
  }

  test("one count: the text goes out unchanged, no parameters, with the given time budget") {
    val w = new Wire(row(Document.fromNumber(42)))
    val q = GraphCounts.Nodes.head
    assert(executor(w).count(q, 120000L) == Right(42L))
    val r = w.requests.head
    assert(r.openCypherQuery() == q.text)
    assert(r.parameters() == null)
    val cfg = r.overrideConfiguration().get()
    assert(cfg.apiCallTimeout().get() == Duration.ofMillis(120000L))
    assert(cfg.apiCallAttemptTimeout().get() == Duration.ofMillis(120000L))
  }

  test("all sixteen counts send exactly the closed texts, nothing else, one call each") {
    val w = new Wire(row(Document.fromNumber(0)))
    val e = executor(w)
    GraphCounts.All.foreach(q => assert(e.count(q, 1000L) == Right(0L)))
    assert(w.requests.map(_.openCypherQuery()).toVector == GraphCounts.All.map(_.text))
    assert(w.requests.forall(r => r.parameters() == null))
  }

  test("no write call is possible: the executor and its wire expose reads only") {
    assert(
      classOf[GraphCountExecutor].getMethods.map(_.getName).toSet == Set("connection", "count")
    )
    assert(
      classOf[NeptuneQueryWire].getMethods.map(_.getName).toSet == Set("executeOpenCypher")
    )
    // a text that writes or is not a MATCH is refused before the wire is touched
    val w = new Wire(row(Document.fromNumber(1)))
    val bad = Vector(
      "CREATE (n:Researcher) RETURN count(n) AS c",
      "MATCH (n) DETACH DELETE n",
      "MATCH (n:Researcher) SET n.x = 1 RETURN count(n) AS c",
      "match (n:Researcher) return count(n) AS c"
    )
    bad.foreach { text =>
      val q = new CountQuery(CountKind.Node, "Researcher", text)
      assert(executor(w).count(q, 1000L).left.exists(_.isInstanceOf[StorageError.InvalidArgument]))
    }
    assert(w.requests.isEmpty, "the wire was never called")
  }

  test("an answer that is not exactly one whole non-negative count is refused") {
    val q = GraphCounts.Nodes.head
    def run(d: Document) = executor(new Wire(d)).count(q, 1000L)
    def invalid(r: Either[StorageError, Long]) =
      assert(r.left.exists(_.isInstanceOf[StorageError.Invalid]), r.toString)
    invalid(run(Document.fromList(java.util.List.of())))
    invalid(run(row(Document.fromNumber(-1))))
    invalid(run(row(Document.fromNumber(1.5))))
    invalid(run(row(Document.fromString("7"))))
    invalid(run(Document.fromString("not a list")))
    invalid(
      run(
        Document.fromList(
          java.util.List.of(
            Document.fromMap(java.util.Map.of("c", Document.fromNumber(1))),
            Document.fromMap(java.util.Map.of("c", Document.fromNumber(2)))
          )
        )
      )
    )
    invalid(run(Document.fromList(java.util.List.of(Document.fromMap(java.util.Map.of())))))
    // a count above 2^53 cannot be kept exactly by a JSON double: refused, never rounded
    invalid(run(row(Document.fromNumber(1.0e17))))
  }

  test("a call timeout is Transient and a denied call is not; messages never echo the SDK text") {
    val q = GraphCounts.Nodes.head
    val timeout = executor(
      new Wire(null, Some(ApiCallTimeoutException.create(120000L)))
    ).count(q, 120000L)
    assert(timeout.left.exists(_.transient), timeout.toString)
    val other = executor(
      new Wire(null, Some(new IllegalStateException("SECRET-text-from-the-sdk")))
    ).count(q, 1000L)
    assert(other.isLeft && !other.left.toOption.get.message.contains("SECRET"))
  }
