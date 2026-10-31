package scholarchain.consumer

import scala.compiletime.testing.{typeCheckErrors, Error}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.RunScope
import scholarchain.core.modelcall.{EmbeddingModelIdentity, TextEmbedder}
import scholarchain.storage.neptune.CredentialRef
import scholarchain.storage.vectors.{
  DistanceMetric,
  ExecutorVectorQueryPort,
  InMemoryVectorQueryExecutor,
  InMemoryVectorStore,
  ReadOnlyVectorConnection,
  RenderedVectorQuery,
  S3VectorsRunLoader,
  VectorIndexAdmin,
  VectorIndexGuard,
  VectorIndexRef,
  VectorIndexSpec,
  VectorIndexType,
  VectorLayout,
  VectorLoadLedger,
  VectorPointerReader,
  VectorQuery,
  VectorQueryBounds,
  VectorQueryExecutor,
  VectorQueryPort,
  VectorReaderCredential,
  VectorRunPointer,
  VectorWriterCredential,
  VectorWritePort,
  WriterVectorConnection
}

/** Compile-time separation of the vector read path and the vector write path (D-38 S4c, the pattern
  * of `ReadOnlySeparationSpec`). This class is in a package OUTSIDE `scholarchain.storage`, like
  * rag and services, so it sees only what those modules see. Each negative snippet has a positive
  * control that differs only in the thing under test, and a refusal must be of the right kind (an
  * access error for a private member, a type error for a wrong argument type, a missing-member
  * error for an operation that does not exist): a snippet that failed for any other reason does not
  * pass.
  */
class VectorReadOnlySeparationSpec extends AnyFunSuite:

  private def isAccess(m: String): Boolean =
    m.contains("cannot be accessed") || m.contains("is not accessible") || m.contains("private") ||
      m.contains("does not take parameters")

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

  /** The compiler says the member does not exist on the type (and names it). */
  private def assertNoMember(errs: List[Error], member: String, what: String): Unit =
    assert(errs.nonEmpty, s"$what: expected a compile error")
    assert(
      errs.exists(e => e.message.contains(member) && e.message.contains("not a member")),
      s"$what: expected 'value $member is not a member': ${errs.map(_.message)}"
    )

  // The snippets are type-checked from strings, so sbt does not see which classes they depend on.
  // This test uses the same API as real code, so a signature change recompiles this file and
  // re-runs the snippets.
  test(
    "real code: a reader credential builds the read connection, the fake executor and a layout"
  ) {
    val ref = CredentialRef.parse("arn:aws:iam::123456789012:role/read").toOption.get
    val connection = new ReadOnlyVectorConnection(VectorReaderCredential(ref))
    val store = new InMemoryVectorStore(Set.empty, 8)
    val executor = new InMemoryVectorQueryExecutor(store, connection, DistanceMetric.Cosine)
    assert(executor.queryCalls == 0 && executor.connection.toString.contains("redacted"))
    val layout =
      VectorLayout.checked(
        "sc-test-vectors",
        DeploymentEnvironment.Dev,
        RunScope.Bounded
      ).toOption.get
    val port: Option[VectorQueryPort] = None
    assert(layout.bucket == "sc-test-vectors" && port.isEmpty)
    assert(ExecutorVectorQueryPort.getClass.getSimpleName.nonEmpty)
    // naming these types here makes sbt recompile this file (and so re-run the snippets below)
    // whenever one of their APIs changes
    assert(
      Vector(
        classOf[VectorIndexAdmin],
        classOf[VectorQueryPort],
        classOf[VectorQueryExecutor],
        classOf[VectorWritePort],
        classOf[VectorPointerReader]
      ).forall(_.isInterface)
    )
    assert(VectorIndexGuard.getClass.getSimpleName.nonEmpty)
    // n4 (review-report-13): every other type the snippets below depend on
    assert(
      Vector(
        classOf[RenderedVectorQuery],
        classOf[VectorQueryBounds],
        classOf[VectorWriterCredential],
        classOf[WriterVectorConnection],
        classOf[S3VectorsRunLoader],
        classOf[VectorIndexRef],
        classOf[VectorIndexSpec],
        classOf[VectorQuery],
        classOf[VectorRunPointer],
        classOf[EmbeddingModelIdentity],
        classOf[TextEmbedder],
        classOf[VectorLoadLedger],
        classOf[VectorIndexType]
      ).forall(_.getSimpleName.nonEmpty)
    )
    assert(VectorQueryBounds.of(10).isRight)
  }

  test("positive controls: the read path is built from a reader credential") {
    val errs = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      import scholarchain.storage.dynamodb.RetryPolicy
      import scholarchain.storage.s3.KeyLayout
      (r: VectorReaderCredential, s: InMemoryVectorStore, p: VectorPointerReader, a: VectorIndexAdmin,
       l: VectorLayout, k: KeyLayout, b: VectorQueryBounds) =>
        val c = new ReadOnlyVectorConnection(r)
        val e = new InMemoryVectorQueryExecutor(s, c, DistanceMetric.Cosine)
        ExecutorVectorQueryPort.open(e, p, a, l, k, b, RetryPolicy.NoWait)
    """)
    assert(errs.isEmpty, errs.map(_.message).toString)
  }

  test("a read port cannot be obtained without the open checks: no public constructor") {
    val viaNew = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      import scholarchain.storage.dynamodb.RetryPolicy
      import scholarchain.storage.s3.KeyLayout
      (e: VectorQueryExecutor, l: VectorLayout, k: KeyLayout, b: VectorQueryBounds, p: VectorRunPointer) =>
        new ExecutorVectorQueryPort(e, RetryPolicy.NoWait, l, k, b, p)
    """)
    assertAccess(viaNew, "new ExecutorVectorQueryPort(...)")
  }

  test("a writer credential does not type-check as the credential of a read-only connection") {
    val errs = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      (w: VectorWriterCredential) => new ReadOnlyVectorConnection(w)
    """)
    assertType(errs, "ReadOnlyVectorConnection(writerCredential)")
    assert(errs.exists(_.message.contains("VectorWriterCredential")), errs.map(_.message).toString)
  }

  test("a writer connection is not accepted by the fake executor") {
    val errs = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      (w: WriterVectorConnection, s: InMemoryVectorStore) =>
        new InMemoryVectorQueryExecutor(s, w, DistanceMetric.Cosine)
    """)
    assertType(errs, "InMemoryVectorQueryExecutor(store, writerConnection, metric)")
  }

  test("the write port is not a query executor, so it cannot open the read port") {
    val control = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      import scholarchain.storage.dynamodb.RetryPolicy
      import scholarchain.storage.s3.KeyLayout
      (x: VectorQueryExecutor, p: VectorPointerReader, a: VectorIndexAdmin, l: VectorLayout,
       k: KeyLayout, b: VectorQueryBounds) =>
        ExecutorVectorQueryPort.open(x, p, a, l, k, b, RetryPolicy.NoWait)
    """)
    assert(control.isEmpty, control.map(_.message).toString)
    val asPort = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      import scholarchain.storage.dynamodb.RetryPolicy
      import scholarchain.storage.s3.KeyLayout
      (w: VectorWritePort, p: VectorPointerReader, a: VectorIndexAdmin, l: VectorLayout,
       k: KeyLayout, b: VectorQueryBounds) =>
        ExecutorVectorQueryPort.open(w, p, a, l, k, b, RetryPolicy.NoWait)
    """)
    assertType(asPort, "the write port as a query executor")
  }

  test("the loader cannot be given the read side where it wants the write port") {
    val control = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      import scholarchain.core.modelcall.TextEmbedder
      import scholarchain.storage.dynamodb.{DynamoStore, LedgerLayout}
      import scholarchain.storage.neptune.GraphRowSource
      import scholarchain.storage.s3.{ObjectStore, SummaryTextCheck}
      (s: ObjectStore, r: GraphRowSource, l: VectorLayout, a: VectorIndexAdmin, w: VectorWritePort,
       t: TextEmbedder, d: DynamoStore, g: LedgerLayout, n: VectorLoadLedger,
       x: SummaryTextCheck) =>
        new S3VectorsRunLoader(s, r, l, a, w, t, d, g, n, x)
    """)
    assert(control.isEmpty, control.map(_.message).toString)
    val withExecutor = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      import scholarchain.core.modelcall.TextEmbedder
      import scholarchain.storage.dynamodb.{DynamoStore, LedgerLayout}
      import scholarchain.storage.neptune.GraphRowSource
      import scholarchain.storage.s3.{ObjectStore, SummaryTextCheck}
      (s: ObjectStore, r: GraphRowSource, l: VectorLayout, a: VectorIndexAdmin, x: VectorQueryExecutor,
       t: TextEmbedder, d: DynamoStore, g: LedgerLayout, n: VectorLoadLedger,
       c: SummaryTextCheck) =>
        new S3VectorsRunLoader(s, r, l, a, x, t, d, g, n, c)
    """)
    assertType(withExecutor, "loader with a query executor")
    val asCredentialed = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      (c: ReadOnlyVectorConnection) => (c: WriterVectorConnection)
    """)
    assertType(asCredentialed, "read-only connection as a writer connection")
  }

  test("a reader credential does not type-check where a writer credential is wanted, nor back") {
    val errs = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      (r: VectorReaderCredential) => (r: VectorWriterCredential)
    """)
    assertType(errs, "reader as writer")
    val back = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      (w: VectorWriterCredential) => (w: VectorReaderCredential)
    """)
    assertType(back, "writer as reader")
  }

  test("code outside the storage package cannot make a writer credential or connection") {
    val credential = typeCheckErrors("""
      import scholarchain.storage.neptune.CredentialRef
      import scholarchain.storage.vectors.*
      (r: CredentialRef) => VectorWriterCredential(r)
    """)
    assertAccess(credential, "VectorWriterCredential(ref)")
    val viaNew = typeCheckErrors("""
      import scholarchain.storage.neptune.CredentialRef
      import scholarchain.storage.vectors.*
      (r: CredentialRef) => new VectorWriterCredential(r)
    """)
    assertAccess(viaNew, "new VectorWriterCredential(ref)")
    val connection = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      (w: VectorWriterCredential) => new WriterVectorConnection(w)
    """)
    assertAccess(connection, "new WriterVectorConnection(credential)")
  }

  test("the read port has no put, list, get, create or delete") {
    val put = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      (p: VectorQueryPort) => p.put(null, null)
    """)
    assertNoMember(put, "put", "VectorQueryPort.put")
    val list = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      (p: VectorQueryPort) => p.list(null, null, 1)
    """)
    assertNoMember(list, "list", "VectorQueryPort.list")
    val get = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      (p: VectorQueryPort) => p.get(null, null)
    """)
    assertNoMember(get, "get", "VectorQueryPort.get")
    val create = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      (p: VectorQueryPort) => p.createIfAbsent(null)
    """)
    assertNoMember(create, "createIfAbsent", "VectorQueryPort.createIfAbsent")
    val delete = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      (p: VectorQueryPort) => p.delete(null, null)
    """)
    assertNoMember(delete, "delete", "VectorQueryPort.delete")
    val control = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      (p: VectorQueryPort, q: VectorQuery) => p.query(q)
    """)
    assert(control.isEmpty, control.map(_.message).toString)
  }

  test("the index administration port cannot create: no createIfAbsent, no verifyOrCreate") {
    val control = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      (a: VectorIndexAdmin, r: VectorIndexRef) => a.describe(r)
    """)
    assert(control.isEmpty, control.map(_.message).toString)
    val create = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      (a: VectorIndexAdmin, s: VectorIndexSpec) => a.createIfAbsent(s)
    """)
    assertNoMember(create, "createIfAbsent", "VectorIndexAdmin.createIfAbsent")
    val guard = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      import scholarchain.core.modelcall.EmbeddingModelIdentity
      (a: VectorIndexAdmin, l: VectorLayout, m: EmbeddingModelIdentity) =>
        VectorIndexGuard.verifyOrCreate(a, l, VectorIndexType.PaperAbstract, m, true)
    """)
    assertNoMember(guard, "verifyOrCreate", "VectorIndexGuard.verifyOrCreate")
  }

  test(
    "a rendered query cannot be made outside the storage package, so a filter cannot skip validation"
  ) {
    val viaApply = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      (r: VectorIndexRef) => RenderedVectorQuery(r, Vector(1f), 1, ujson.Obj(), 1)
    """)
    assertAccess(viaApply, "RenderedVectorQuery(...)")
    val viaNew = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      (r: VectorIndexRef) => new RenderedVectorQuery(r, Vector(1f), 1, ujson.Obj(), 1)
    """)
    assertAccess(viaNew, "new RenderedVectorQuery(...)")
    val render = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      VectorQueries.render(null, null, null, null, null)
    """)
    // a private[storage] object is not even visible outside the package: the compiler says so
    // with "Not found" (the access-error wording is for members of visible types)
    assert(
      render.exists(e => e.message.contains("Not found: VectorQueries")),
      s"VectorQueries.render must be invisible outside storage: ${render.map(_.message)}"
    )
  }

  test("a top-K bound cannot be forged around the service limit") {
    val viaNew = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      new VectorQueryBounds(1000000)
    """)
    assertAccess(viaNew, "new VectorQueryBounds(1000000)")
    val control = typeCheckErrors("""
      import scholarchain.storage.vectors.*
      VectorQueryBounds.of(10)
    """)
    assert(control.isEmpty, control.map(_.message).toString)
  }
