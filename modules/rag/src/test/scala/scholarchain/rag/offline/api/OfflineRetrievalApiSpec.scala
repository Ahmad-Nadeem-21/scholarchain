package scholarchain.rag.offline.api

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.offline as impl

/** The public offline API is the same types as the internals (aliases), is complete for a
  * composition root, and `PortsRequest` exposes the two bounds without the settings record.
  */
class OfflineRetrievalApiSpec extends AnyFunSuite:

  test("a composition root can build every port type from the public API alone") {
    val refusal: Refusal = Refusal("no")
    val hook: SpendHook = (_, _, _) => Left(refusal)
    assert(hook.charge(SpendHook.EmbeddingActivity, 1L, 1) == Left(Refusal("no")))
    assert(SpendHook.QueryVectorsActivity == "query-vectors")
    val ports: OfflinePorts = OfflinePorts(None, Vector("i1"), spend = hook)
    assert(ports.vector.isEmpty && ports.indexNames == Vector("i1"))
    val factory: PortsFactory = _ => Right(ports)
    assert(factory(null) == Right(ports))
  }

  test("the aliases are the internal types (no copy, no second definition)") {
    val p: impl.OfflinePorts = OfflinePorts(None, Vector.empty)
    val r: impl.Refusal = Refusal("x")
    val h: impl.SpendHook = SpendHook.Unlimited
    assert(p.vector.isEmpty && r.reason == "x" && h.charge("a", 0L, 0).isRight)
    assert(OfflineRetrievalApp eq impl.OfflineRetrievalApp)
  }

  test("PortsRequest carries the two bounds as accessors, from the settings") {
    val m = classOf[impl.PortsRequest].getMethods.map(_.getName).toSet
    assert(m.contains("maxVectorTopK") && m.contains("requestsPerMinute"))
  }

  test("the run entry point is reachable and refuses bad arguments with exit 3") {
    val err = new ByteArrayOutputStream
    val code = OfflineRetrievalApp.run(
      Seq("--no-such-flag"),
      new ByteArrayInputStream(Array.emptyByteArray),
      new PrintStream(new ByteArrayOutputStream, true, UTF_8),
      new PrintStream(err, true, UTF_8),
      None
    )
    assert(code == 3)
  }
