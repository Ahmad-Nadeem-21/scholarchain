package scholarchain.consumer

import scala.compiletime.testing.{typeCheckErrors, Error}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.RunScope
import scholarchain.storage.neptune.{
  CredentialRef,
  GraphEndpoint,
  GraphScope,
  InMemoryGraphTarget,
  ReadOnlyGraphConnection,
  ReaderCredential,
  RunPointer
}
import scholarchain.storage.neptune.read.{
  ExecutorGraphReadPort,
  GraphReadPort,
  InMemoryGraphQueryExecutor,
  ResearcherLookup
}

/** Compile-time separation of the read path and the write path (D-25 item 5, D-28). This class is
  * in a package OUTSIDE `scholarchain.storage`, like rag and services, so it sees only what those
  * modules see. Each negative snippet has a positive control that differs only in the credential
  * type (or, for the package-private members, that compiles inside the storage package: see
  * `scholarchain.storage.neptune.StoragePackageControlSpec`), so a failure is the credential type's
  * or the package's doing and not a typo. A refusal must also be of the right kind: an access error
  * for a private member, a type error for a wrong argument type. A snippet that failed for any
  * other reason (a wrong arity, a misspelt name) does not pass.
  */
class ReadOnlySeparationSpec extends AnyFunSuite:

  /** The compiler names a private or package-private member that cannot be reached. A
    * package-private `apply` is invisible from outside, so for a call such as `Companion(x)` the
    * compiler says that the object takes no parameters: that is the same refusal, and the
    * in-package control (`StoragePackageControlSpec`) shows that the call is fine inside.
    */
  private def isAccess(m: String): Boolean =
    m.contains("cannot be accessed") || m.contains("is not accessible") || m.contains("private") ||
      m.contains("does not take parameters")

  /** The compiler reports a value of the wrong type (found/required) or no matching overload. */
  private def isType(m: String): Boolean =
    (m.contains("Found:") && m.contains("Required:")) ||
      m.contains("None of the overloaded alternatives") || m.contains("Type Mismatch")

  private def assertAccess(errs: List[Error], what: String): Unit =
    assert(errs.nonEmpty, s"$what: expected a compile error")
    assert(
      errs.exists(e => isAccess(e.message)),
      s"$what: not an access error: ${errs.map(_.message)}"
    )

  private def assertType(errs: List[Error], what: String): Unit =
    assert(errs.nonEmpty, s"$what: expected a compile error")
    assert(
      errs.exists(e => isType(e.message)),
      s"$what: not a type error: ${errs.map(_.message)}"
    )

  // The snippets below are type-checked at compile time from strings, so sbt's incremental compiler
  // does not see which classes they depend on. This test uses the same API as real code, so a
  // change to those signatures recompiles this file and re-runs the snippets.
  test("real code: a reader credential builds the read path") {
    val ref = CredentialRef.parse("arn:aws:iam::123456789012:role/read").toOption.get
    val endpoint = GraphEndpoint.parse("graph.example.internal").toOption.get
    val connection = ReadOnlyGraphConnection(endpoint, ReaderCredential(ref))
    val executor = new InMemoryGraphQueryExecutor(new InMemoryGraphTarget(), connection)
    val scope = GraphScope(DeploymentEnvironment.Dev, RunScope.Bounded)
    // an unloaded graph records no scope, so the port refuses to open and no data query is sent
    assert(ExecutorGraphReadPort.open(executor, scope).isLeft)
    assert(executor.callCount == 1, "only the scope read was sent")
    val target = new InMemoryGraphTarget()
    assert(target.claimScope(scope).isRight)
    // a claimed graph without a completed load has no current-run pointer: still no port
    val unloaded = new InMemoryGraphQueryExecutor(target, connection)
    assert(ExecutorGraphReadPort.open(unloaded, scope).isLeft && unloaded.callCount == 2)
    val run =
      RunPointer.of("run:v1:" + "a" * 32, Vector("2010-2014"), 1L, "token-1234").toOption.get
    assert(target.advancePointer(scope, None, run).isRight)
    val loaded = new InMemoryGraphQueryExecutor(target, connection)
    val port: GraphReadPort = ExecutorGraphReadPort.open(loaded, scope).toOption.get
    // the scope read and the pointer read, then a refused request that sends nothing
    assert(port.researcher(ResearcherLookup("not an id")).isLeft && loaded.callCount == 2)
  }

  test("positive controls: a reader credential builds a read-only connection, port and executor") {
    val errs = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.neptune.read.*
      (r: ReaderCredential, e: GraphEndpoint, t: InMemoryGraphTarget, s: GraphScope) =>
        val c = ReadOnlyGraphConnection(e, r)
        ExecutorGraphReadPort.open(new InMemoryGraphQueryExecutor(t, c), s)
    """)
    assert(errs.isEmpty, errs.map(_.message).toString)
  }

  test("a read port cannot be obtained without the scope check: no public constructor") {
    val control = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.neptune.read.*
      (x: GraphQueryExecutor, s: GraphScope) => ExecutorGraphReadPort.open(x, s)
    """)
    assert(control.isEmpty, control.map(_.message).toString)
    val viaNew = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.neptune.read.*
      import scholarchain.storage.dynamodb.RetryPolicy
      (x: GraphQueryExecutor, s: GraphScope) => new ExecutorGraphReadPort(x, RetryPolicy.Default, s)
    """)
    assertAccess(viaNew, "new ExecutorGraphReadPort(executor, policy, scope)")
    // the same constructor with a different, equally well-formed argument list
    val viaNewNoWait = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.neptune.read.*
      import scholarchain.storage.dynamodb.RetryPolicy
      (x: GraphQueryExecutor, s: GraphScope) => new ExecutorGraphReadPort(x, RetryPolicy.NoWait, s)
    """)
    assertAccess(viaNewNoWait, "new ExecutorGraphReadPort(executor, NoWait, scope)")
  }

  test("a writer credential does not type-check as the credential of a read-only connection") {
    val errs = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      (w: WriterCredential, e: GraphEndpoint) => ReadOnlyGraphConnection(e, w)
    """)
    assertType(errs, "ReadOnlyGraphConnection(endpoint, writerCredential)")
    assert(errs.exists(_.message.contains("WriterCredential")), errs.map(_.message).toString)
  }

  test("a writer connection is not accepted by the executor, the fake executor or the read port") {
    val asExecutor = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.neptune.read.*
      (w: WriterGraphConnection, t: InMemoryGraphTarget) =>
        new InMemoryGraphQueryExecutor(t, w)
    """)
    assertType(asExecutor, "InMemoryGraphQueryExecutor(target, writerConnection)")
    val asPort = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.neptune.read.*
      (w: WriterGraphConnection, s: GraphScope) => ExecutorGraphReadPort.open(w, s)
    """)
    assertType(asPort, "ExecutorGraphReadPort.open(writerConnection, scope)")
    val asTarget = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.neptune.read.*
      (w: GraphTarget, s: GraphScope) => ExecutorGraphReadPort.open(w, s)
    """)
    assertType(asTarget, "the write port is not a query executor")
  }

  test("a reader credential does not type-check where a writer credential is wanted") {
    val errs = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      (r: ReaderCredential) => (r: WriterCredential)
    """)
    assertType(errs, "reader as writer")
    val back = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      (w: WriterCredential) => (w: ReaderCredential)
    """)
    assertType(back, "writer as reader")
  }

  test("a loader cannot be built without naming a ledger (F2): no default, a clear compile error") {
    val control = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.dynamodb.GraphLoadLedger
      import scholarchain.storage.s3.{KeyLayout, ObjectStore}
      (s: ObjectStore, rows: GraphRowSource, t: GraphTarget, l: KeyLayout) =>
        new NeptuneRunLoader(s, rows, t, l, GraphLoadLedger.NoLedgerForTests)
    """)
    assert(control.isEmpty, control.map(_.message).toString)
    val without = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.s3.{KeyLayout, ObjectStore}
      (s: ObjectStore, rows: GraphRowSource, t: GraphTarget, l: KeyLayout) =>
        new NeptuneRunLoader(s, rows, t, l)
    """)
    assert(without.nonEmpty, "a loader without a ledger must not compile")
    assert(
      without.exists(_.message.contains("missing argument for parameter ledger")),
      without.map(_.message).toString
    )
    val withRetryOnly = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.dynamodb.RetryPolicy
      import scholarchain.storage.s3.{KeyLayout, ObjectStore}
      (s: ObjectStore, rows: GraphRowSource, t: GraphTarget, l: KeyLayout) =>
        new NeptuneRunLoader(s, rows, t, l, RetryPolicy.NoWait)
    """)
    assertType(withRetryOnly, "a retry policy is not a ledger")
  }

  test("the loader cannot be given a reader credential, a read-only connection or the read port") {
    val control = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.dynamodb.GraphLoadLedger
      import scholarchain.storage.s3.{KeyLayout, ObjectStore}
      (s: ObjectStore, rows: GraphRowSource, t: GraphTarget, l: KeyLayout, g: GraphLoadLedger) =>
        new NeptuneRunLoader(s, rows, t, l, g)
    """)
    assert(control.isEmpty, control.map(_.message).toString)
    val withCredential = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.dynamodb.GraphLoadLedger
      import scholarchain.storage.s3.{KeyLayout, ObjectStore}
      (s: ObjectStore, rows: GraphRowSource, r: ReaderCredential, l: KeyLayout, g: GraphLoadLedger) =>
        new NeptuneRunLoader(s, rows, r, l, g)
    """)
    assertType(withCredential, "loader with a reader credential")
    val withConnection = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.dynamodb.GraphLoadLedger
      import scholarchain.storage.s3.{KeyLayout, ObjectStore}
      (s: ObjectStore, rows: GraphRowSource, c: ReadOnlyGraphConnection, l: KeyLayout, g: GraphLoadLedger) =>
        new NeptuneRunLoader(s, rows, c, l, g)
    """)
    assertType(withConnection, "loader with a read-only connection")
    val withPort = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.neptune.read.*
      import scholarchain.storage.dynamodb.GraphLoadLedger
      import scholarchain.storage.s3.{KeyLayout, ObjectStore}
      (s: ObjectStore, rows: GraphRowSource, p: GraphReadPort, l: KeyLayout, g: GraphLoadLedger) =>
        new NeptuneRunLoader(s, rows, p, l, g)
    """)
    assertType(withPort, "loader with the read port")
    val asCredentialed = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      (c: ReadOnlyGraphConnection) => (c: CredentialedGraphTarget)
    """)
    assertType(asCredentialed, "read-only connection as a credentialed target")
  }

  test("code outside the storage package cannot make a writer credential or connection") {
    val credential = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      (r: CredentialRef) => WriterCredential(r)
    """)
    assertAccess(credential, "WriterCredential(ref)")
    val viaNew = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      (r: CredentialRef) => new WriterCredential(r)
    """)
    assertAccess(viaNew, "new WriterCredential(ref)")
    val connection = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      (w: WriterCredential, e: GraphEndpoint) => new WriterGraphConnection(e, w)
    """)
    assertAccess(connection, "new WriterGraphConnection(endpoint, credential)")
  }

  test("a reference cannot be forged around the validator") {
    val ref = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      new CredentialRef("AKIAIOSFODNN7EXAMPLE")
    """)
    assertAccess(ref, "new CredentialRef(text)")
    val reader = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      (r: CredentialRef) => new ReaderCredential(r)
    """)
    assertAccess(reader, "new ReaderCredential(ref)")
  }

  test(
    "a rendered query cannot be made outside the storage package, so values cannot skip validation"
  ) {
    // a RenderedQuery takes (template, text, parameters, timeoutMillis, maxRows)
    val viaNew = typeCheckErrors("""
      import scholarchain.storage.neptune.read.*
      import scala.collection.immutable.SortedMap
      val none = SortedMap.empty[String, QueryParam]
      new RenderedQuery(GraphTemplate.ResearcherById, "MATCH (n) DETACH DELETE n", none, 1L, 1)
    """)
    assertAccess(viaNew, "new RenderedQuery(...)")
    // bind takes (template, parameters, timeoutMillis, maxRows)
    val viaBind = typeCheckErrors("""
      import scholarchain.storage.neptune.read.*
      GraphQueries.bind(GraphTemplate.ResearcherById, Map.empty[String, QueryParam], 1L, 1)
    """)
    assertAccess(viaBind, "GraphQueries.bind(...)")
    // the scope and current-run reads are package-private too
    val scopeRead = typeCheckErrors("""
      import scholarchain.storage.neptune.read.*
      GraphQueries.renderRecordedScope()
    """)
    assertAccess(scopeRead, "GraphQueries.renderRecordedScope()")
    val runRead = typeCheckErrors("""
      import scholarchain.storage.neptune.read.*
      GraphQueries.renderCurrentRun()
    """)
    assertAccess(runRead, "GraphQueries.renderCurrentRun()")
  }

  test("the write port's pointer operations are not on the read port") {
    val advance = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.neptune.read.*
      (p: GraphReadPort, s: GraphScope, n: RunPointer) => p.advancePointer(s, None, n)
    """)
    assert(advance.nonEmpty, "the read port has no advancePointer")
    assert(
      advance.exists(_.message.contains("advancePointer")),
      advance.map(_.message).toString
    )
  }
