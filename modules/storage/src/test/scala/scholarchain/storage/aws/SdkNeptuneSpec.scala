package scholarchain.storage.aws

import java.lang.reflect.Modifier
import java.time.Duration

import scala.compiletime.testing.typeCheckErrors
import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite
import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.core.exception.{ApiCallTimeoutException, SdkClientException}
import software.amazon.awssdk.services.neptunedata.model.{
  ExecuteOpenCypherQueryRequest,
  ExecuteOpenCypherQueryResponse,
  GetLoaderJobStatusRequest,
  GetLoaderJobStatusResponse,
  StartLoaderJobRequest,
  StartLoaderJobResponse
}

import scholarchain.core.config.{AwsSettings, DeploymentEnvironment}
import scholarchain.core.model.{NodeType, RunScope}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.neptune.*
import scholarchain.storage.neptune.NeptuneFixtures.*
import scholarchain.storage.neptune.PropValue.*
import scholarchain.storage.neptune.read.*
import scholarchain.storage.s3.InMemoryObjectStore

/** The Neptune adapters with no network: the closed statements, parameter binding, the read-only
  * executor, the compare-and-set, the bulk load request and its polling, the inventory hashes, and
  * the error mapping. The contract suites run in `SdkNeptuneContractSpecs`; the live spec checks
  * Neptune itself.
  */
class SdkNeptuneSpec extends AnyFunSuite:
  import SdkNeptuneFixtures.*

  private val Scope = GraphScope(DeploymentEnvironment.Dev, RunScope.Bounded)
  private val OtherScope = GraphScope(DeploymentEnvironment.Dev, RunScope.Full)
  private val RunA = "run:v1:" + "a" * 32
  private val RunB = "run:v1:" + "b" * 32
  private val RunC = "run:v1:" + "c" * 32

  private def ptr(run: String, generation: Long, token: String): RunPointer =
    RunPointer.of(run, Vector("2010-2014"), generation, token).toOption.get
  private val A = ptr(RunA, 1, "token-a-0001")
  private val B = ptr(RunB, 2, "token-b-0002")
  private val C = ptr(RunC, 2, "token-c-0002")

  private def props(es: (String, PropValue)*) = GraphProps.of(es).toOption.get
  private def topic(i: Int, extra: (String, PropValue)*) =
    GraphNodeRecord(
      NodeType.Topic,
      s"openalex:T-unit-$i",
      props(("name" -> Text(s"topic $i")) +: extra*)
    )
  private def batchOf(ns: GraphNodeRecord*) = GraphWriteBatch(ns.toVector, Vector.empty)

  private final class Rig(poll: LoadPollPolicy = LoadPollPolicy.NoWait, pageSize: Int = 500):
    val store: InMemoryObjectStore = SdkNeptuneFixtures.store()
    val wire = new NeptuneModelWire(new InMemoryGraphTarget(), store)
    val target = new SdkGraphTarget(
      wire,
      writerConnection,
      staging(store),
      bulkRole,
      "us-east-1",
      poll = poll,
      pageSize = pageSize
    )
    def claimed(): Rig =
      assert(target.claimScope(Scope).isRight)
      this
    def sent(text: String): Vector[ujson.Obj] =
      wire.statements.toVector.collect { case (t, p) if t == text => p }

  private def ok[A](e: Either[StorageError, A]): A = e.fold(x => fail(x.message), identity)
  private def printable(s: String) = s.forall(c => c >= 0x20 && c <= 0x7e)

  // ------------------------------------------------------------------ the closed statements

  test("write statements are constants: every value is a named parameter, none is text") {
    val names = "\\$([A-Za-z]+)".r
    def params(s: String) = names.findAllMatchIn(s).map(_.group(1)).toSet
    import NeptuneStatements.*
    assert(params(ClaimScope) == Set("claimId", "environment", "runScope"))
    assert(
      params(PointerCreate) == Set("pointerId", "runId", "windowsJson", "generation", "loadToken")
    )
    assert(
      params(PointerAdvance) ==
        Set("pointerId", "expectedGeneration", "runId", "windowsJson", "generation", "loadToken")
    )
    assert(params(NodePage) == Set("after", "pageSize") && params(EdgePage) == params(NodePage))
    assert(params(NodeLookup) == Set("ids") && params(EdgeLookup) == Set("ids"))
    All.foreach { s =>
      assert(!s.contains("'") && !s.contains("\"") && !s.contains(";"), s)
      assert(
        // the only CREATE is the conditional `ON CREATE SET` of the two MERGE statements
        "\\b(CREATE|DELETE|DETACH|REMOVE|DROP|CALL|LOAD|FOREACH)\\b".r
          .findFirstIn(s.replace("ON CREATE SET", ""))
          .isEmpty,
        s
      )
    }
    assert(All.size == 7 && All.distinct.size == 7)
  }

  test("the pointer advance is ONE statement: the generation check comes before the SET") {
    val s = NeptuneStatements.PointerAdvance
    assert(s.count(_ == ';') == 0 && "\\bMATCH\\b".r.findAllIn(s).size == 1)
    val check = s.indexOf("p.generation = $expectedGeneration")
    assert(check > 0 && check < s.indexOf(" SET "), s)
    assert(s.contains("id(p) = $pointerId"))
    // the first pointer is a conditional create: ON CREATE only, never a bare SET
    assert(NeptuneStatements.PointerCreate.contains("ON CREATE SET"))
    assert(NeptuneStatements.ClaimScope.contains("ON CREATE SET"))
  }

  // ------------------------------------------------------------------ the read-only path

  test("every read template passes the executor's read-only check; a write text does not") {
    GraphTemplate.All.foreach(t =>
      assert(SdkGraphQueryExecutor.readOnlyText(t.text).isRight, t.id)
    )
    Vector(
      NeptuneStatements.NodePage,
      NeptuneStatements.EdgePage,
      NeptuneStatements.NodeLookup,
      NeptuneStatements.EdgeLookup
    ).foreach(s => assert(SdkGraphQueryExecutor.readOnlyText(s).isRight, s))
    Vector(
      "MATCH (n) DETACH DELETE n",
      "MATCH (n) SET n.x = 1 RETURN n",
      "MATCH (n) REMOVE n.x",
      "CREATE (n:X)",
      "MATCH (n) CALL db.labels()",
      "match (n) return n",
      "MATCH (n) merge (m:X)",
      NeptuneStatements.ClaimScope,
      NeptuneStatements.PointerAdvance
    ).foreach(s => assert(SdkGraphQueryExecutor.readOnlyText(s).isLeft, s))
  }

  test("a hostile value travels only in the parameter JSON; the text is the constant template") {
    val h = new SdkGraphReadHarness
    val hostile = "x') MATCH (n) DETACH DELETE n //"
    assert(ok(
      h.port.candidatesByNormalizedName(MentionsByNormalizedNameQuery(hostile))
    ).candidates.isEmpty)
    val last = h.wire.requests.last
    assert(last.openCypherQuery() == GraphTemplate.MentionsByNormalizedName.text)
    assert(!last.openCypherQuery().contains("DETACH"))
    assert(ujson.read(last.parameters())("normalizedName").str == hostile)
    // every query the port sent is one of the constants of the closed set
    val texts = h.wire.requests.map(_.openCypherQuery()).toSet
    val known =
      GraphTemplate.All.map(_.text).toSet ++ RankTexts.of(ReadFixtures.LoadedPointer).all.map(_._2)
    assert(texts.subsetOf(known), texts.diff(known).toString)
  }

  test("the client-side time budget is set on the request") {
    val h = new SdkGraphReadHarness
    ok(h.port.coauthors(CoauthorsQuery(R1, NeptuneFixtures.Window, timeoutMillis = 1234L)))
    val cfg = h.wire.requests.last.overrideConfiguration().get()
    assert(cfg.apiCallTimeout().get() == Duration.ofMillis(1234L))
    assert(cfg.apiCallAttemptTimeout().get() == Duration.ofMillis(1234L))
    assert(AwsClientOptions.clientOverride(1000).retryStrategy().get().maxAttempts() == 1)
  }

  private final class ThrowingWire(error: => Throwable) extends NeptuneLoaderWire:
    def executeOpenCypher(r: ExecuteOpenCypherQueryRequest): ExecuteOpenCypherQueryResponse =
      throw error
    def startLoaderJob(r: StartLoaderJobRequest): StartLoaderJobResponse = throw error
    def getLoaderJobStatus(r: GetLoaderJobStatusRequest): GetLoaderJobStatusResponse = throw error

  private final class FixedWire(results: Document) extends NeptuneLoaderWire:
    def executeOpenCypher(r: ExecuteOpenCypherQueryRequest): ExecuteOpenCypherQueryResponse =
      val b = ExecuteOpenCypherQueryResponse.builder()
      if results != null then b.results(results)
      b.build()
    def startLoaderJob(r: StartLoaderJobRequest): StartLoaderJobResponse =
      throw new UnsupportedOperationException
    def getLoaderJobStatus(r: GetLoaderJobStatusRequest): GetLoaderJobStatusResponse =
      throw new UnsupportedOperationException

  private def oneQuery(): RenderedQuery =
    ReadFixtures.render(ResearcherLookup(R1)).toOption.get

  private def failures(
      e: => Throwable
  ): StorageError =
    new SdkGraphQueryExecutor(new ThrowingWire(e), ReadFixtures.readerConnection)
      .execute(oneQuery())
      .left
      .getOrElse(fail("expected a failure"))

  test("executor errors: transient vs permanent, class, status and code only, nothing echoed") {
    val transient = Vector(
      (500, "InternalFailureException"),
      (500, "ConcurrentModificationException"),
      (400, "ThrottlingException"),
      (429, "TooManyRequestsException"),
      (500, "TimeLimitExceededException"),
      (400, "QueryLimitExceededException"),
      (503, "ServerShutdownException")
    )
    transient.foreach { (st, code) =>
      val e = failures(NeptuneErrors.service(st, code))
      assert(e.isInstanceOf[StorageError.Transient], s"$code $e")
      assert(
        e.message.contains(code) && e.message.contains(st.toString) && !e.message.contains("SECRET")
      )
      assert(printable(e.message))
    }
    Vector(
      (400, "MalformedQueryException"),
      (400, "ConstraintViolationException"),
      (400, "ReadOnlyViolationException"),
      (400, "ParsingException")
    ).foreach { (st, code) =>
      val e = failures(NeptuneErrors.service(st, code))
      assert(e.isInstanceOf[StorageError.InvalidArgument] && !e.transient, s"$code $e")
      assert(!e.message.contains("SECRET"))
    }
    val denied = failures(NeptuneErrors.service(403, "AccessDeniedException"))
    assert(denied.isInstanceOf[StorageError.InvalidArgument] && !denied.transient)
    assert(denied.message.contains("access denied; permanent"))
    assert(failures(ApiCallTimeoutException.create(1000L)).transient)
    assert(
      failures(
        SdkClientException.create("connect SECRET-DETAIL", new java.io.IOException("SECRET-DETAIL"))
      ).transient
    )
    val other = failures(new IllegalStateException("SECRET-DETAIL"))
    assert(!other.transient && !other.message.contains("SECRET"))
  }

  test("a result that is not a list of rows is refused, never defaulted") {
    def run(results: Document) =
      new SdkGraphQueryExecutor(new FixedWire(results), ReadFixtures.readerConnection)
        .execute(oneQuery())
    assert(run(Document.fromString("x")).left.exists(_.isInstanceOf[StorageError.Invalid]))
    assert(run(null).left.exists(_.isInstanceOf[StorageError.Invalid]))
    assert(run(Document.fromList(java.util.List.of())) == Right(Vector.empty))
  }

  test("the runtime path has no write call: wire, executor and factory") {
    assert(classOf[NeptuneQueryWire].getMethods.map(_.getName).toSet == Set("executeOpenCypher"))
    assert(
      classOf[NeptuneLoaderWire].getMethods.map(_.getName).toSet ==
        Set("executeOpenCypher", "startLoaderJob", "getLoaderJobStatus")
    )
    val names = classOf[SdkGraphQueryExecutor].getDeclaredMethods
      .filter(m => Modifier.isPublic(m.getModifiers) && !m.isSynthetic)
      .map(_.getName)
      .toSet
    // `readOnlyText` is the companion's pure text check (a static forwarder), not a call to Neptune
    assert(
      names.filterNot(_.startsWith("$")).subsetOf(
        Set("execute", "connection", "close", "readOnlyText")
      ),
      names.toString
    )
    val bad = Set(
      "delete",
      "remove",
      "clear",
      "truncate",
      "drop",
      "purge",
      "reset",
      "cancel",
      "write",
      "put"
    )
    val wireNames = classOf[NeptuneLoaderWire].getMethods.map(_.getName.toLowerCase)
    assert(wireNames.forall(n => !bad.exists(n.contains)), wireNames.toString)
    val targetNames = classOf[SdkGraphTarget].getDeclaredMethods
      .filter(m => Modifier.isPublic(m.getModifiers) && !m.isSynthetic)
      .map(_.getName.toLowerCase)
    assert(targetNames.forall(n =>
      !Set("delete", "remove", "clear", "truncate", "drop", "purge", "reset").exists(n.contains)
    ))
    val control = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.aws.*
      import scholarchain.core.config.AwsSettings
      (c: ReadOnlyGraphConnection, a: AwsSettings) => NeptuneAdapters.reader(a, c, 1000)
    """)
    assert(control.isEmpty, control.map(_.message).toString)
    val writer = typeCheckErrors("""
      import scholarchain.storage.neptune.*
      import scholarchain.storage.aws.*
      import scholarchain.core.config.AwsSettings
      (c: WriterGraphConnection, a: AwsSettings) => NeptuneAdapters.reader(a, c, 1000)
    """)
    assert(writer.nonEmpty, "a writer connection must not type-check as a reader connection")
  }

  test("the factories refuse a bad configuration and build without a call") {
    val conn = ReadFixtures.readerConnection
    assert(NeptuneAdapters.reader(
      AwsSettings("", ""),
      conn,
      1000
    ).left.exists(_.exists(_.contains("aws.region"))))
    assert(NeptuneAdapters.reader(AwsSettings("us-east-1", ""), conn, 10).isLeft)
    assert(NeptuneAdapters.reader(AwsSettings("us-east-1", "12"), conn, 1000).isLeft)
    val reader = NeptuneAdapters.reader(AwsSettings("us-east-1", "123456789012"), conn, 1000)
    reader.foreach(_.close())
    assert(reader.isRight)
    val st = staging(store())
    assert(NeptuneAdapters.loader(AwsSettings("", ""), writerConnection, st, bulkRole, 1000).isLeft)
    val loader =
      NeptuneAdapters.loader(AwsSettings("us-east-1", ""), writerConnection, st, bulkRole, 1000)
    loader.foreach(_.close())
    assert(loader.isRight)
    assert(
      NeptuneAdapters.retrying(loader.toOption.get, RetryPolicy.NoWait).limits ==
        GraphTargetLimits.Default
    )
    assertThrows[IllegalArgumentException](LoadPollPolicy(0, 0L, _ => ()))
  }

  test("read port: a transient fault is retried under the port's bounded policy, then answered") {
    val h = new SdkGraphReadHarness
    val port =
      ReadFixtures.openPort(new SdkGraphQueryExecutor(h.wire, ReadFixtures.readerConnection))
    h.wire.failNext(1)
    assert(ok(port.researcher(ResearcherLookup(R1))).isDefined)
    assert(port.retries == 1 && port.exhaustedCalls == 0)
    h.wire.failNext(100)
    assert(port.researcher(ResearcherLookup(R1)).left.exists(_.transient))
    assert(port.exhaustedCalls == 1)
  }

  // ------------------------------------------------------------------ scope claim and pointer

  test("the scope claim is a ScopeClaim node by fixed ID; a second claim writes nothing") {
    val r = new Rig
    assert(r.target.claimScope(Scope) == Right(GraphClaim.Claimed))
    val s = r.sent(NeptuneStatements.ClaimScope)
    assert(s.size == 1)
    assert(s.head("claimId").str == NeptuneStatements.ClaimId)
    assert(s.head("environment").str == "dev" && s.head("runScope").str == "bounded")
    assert(r.target.claimScope(Scope) == Right(GraphClaim.Verified))
    assert(r.sent(NeptuneStatements.ClaimScope).size == 1, "a recorded scope is only read")
    assert(r.target.claimScope(OtherScope).left.exists(_.isInstanceOf[StorageError.ScopeMismatch]))
    assert(r.sent(NeptuneStatements.ClaimScope).size == 1, "a mismatch writes nothing")
  }

  test("pointer statements carry the expected generation as a number and the rest as parameters") {
    val r = new Rig().claimed()
    assert(ok(r.target.advancePointer(Scope, None, A)) == PointerStep.Advanced)
    val create = r.sent(NeptuneStatements.PointerCreate).head
    assert(create("generation").num == 1.0 && !create.value.contains("expectedGeneration"))
    assert(create("pointerId").str == NeptuneStatements.PointerId)
    assert(create("runId").str == RunA && create("loadToken").str == A.loadToken)
    assert(ujson.read(create("windowsJson").str).arr.map(_.str).toVector == A.windows)
    assert(ok(r.target.advancePointer(Scope, Some(A), B)) == PointerStep.Advanced)
    val adv = r.sent(NeptuneStatements.PointerAdvance).head
    assert(adv("expectedGeneration").num == 1.0 && adv("generation").num == 2.0)
    assert(adv("runId").str == RunB && adv("loadToken").str == B.loadToken)
    assert(r.target.currentPointer == Right(Some(B)))
  }

  test("a writer that wins the race makes the advance a StaleState, and its pointer stays") {
    val r = new Rig().claimed()
    ok(r.target.advancePointer(Scope, None, A))
    var armed = true
    r.wire.beforeStatement = (text, _) =>
      if armed && text == NeptuneStatements.PointerAdvance then
        armed = false
        // another loader moves A to C between this loader's read and its write
        assert(r.wire.graph.advancePointer(Scope, Some(A), C).isRight)
    val e = r.target.advancePointer(Scope, Some(A), B).left.getOrElse(fail("expected a conflict"))
    e match
      case s: StorageError.StaleState =>
        assert(s.expected == A.describe && s.actual == C.describe, s.message)
      case other => fail(s"expected StaleState, got $other")
    assert(r.target.currentPointer == Right(Some(C)))
  }

  test("an advance whose acknowledgement is lost is recognised on the retry (generation + token)") {
    val r = new Rig().claimed()
    ok(r.target.advancePointer(Scope, None, A))
    var lost = true
    r.wire.afterStatement = (text, _) =>
      if lost && text == NeptuneStatements.PointerAdvance then
        lost = false
        throw NeptuneErrors.service(500, "InternalFailureException")
    val retrying = NeptuneAdapters.retrying(r.target, RetryPolicy.NoWait)
    assert(retrying.advancePointer(Scope, Some(A), B) == Right(PointerStep.AlreadyCurrent))
    assert(retrying.retries == 1)
    assert(r.target.currentPointer == Right(Some(B)))
  }

  test("re-asserting the stored pointer (expected == next) is a read: no write statement") {
    val r = new Rig().claimed()
    ok(r.target.advancePointer(Scope, None, A))
    val writes = r.wire.statements.count(s =>
      s._1 == NeptuneStatements.PointerAdvance || s._1 == NeptuneStatements.PointerCreate
    )
    assert(r.target.advancePointer(Scope, Some(A), A) == Right(PointerStep.AlreadyCurrent))
    assert(
      r.wire.statements.count(s =>
        s._1 == NeptuneStatements.PointerAdvance || s._1 == NeptuneStatements.PointerCreate
      ) == writes
    )
    assert(r.target.advancePointer(
      Scope,
      Some(B),
      B
    ).left.exists(_.isInstanceOf[StorageError.StaleState]))
  }

  test("a write with the wrong scope is refused before any write statement or load") {
    val r = new Rig().claimed()
    val before = r.wire.statements.size
    assert(r.target.upsert(
      OtherScope,
      batchOf(topic(1))
    ).left.exists(_.isInstanceOf[StorageError.ScopeMismatch]))
    assert(r.target.advancePointer(
      OtherScope,
      None,
      A
    ).left.exists(_.isInstanceOf[StorageError.ScopeMismatch]))
    assert(r.wire.statements.size == before + 2, "only the two scope reads were sent")
    assert(r.wire.loaderStarts.isEmpty)
  }

  test("Neptune errors on the target map the same way and echo nothing") {
    val r = new Rig()
    def failWith(st: Int, code: String): StorageError =
      r.wire.beforeStatement = (text, _) =>
        if text == GraphQueryText.RecordedScope then throw NeptuneErrors.service(st, code)
      r.target.recordedScope.left.getOrElse(fail("expected a failure"))
    assert(failWith(500, "ConcurrentModificationException").transient)
    assert(failWith(400, "MalformedQueryException").isInstanceOf[StorageError.InvalidArgument])
    val denied = failWith(403, "AccessDeniedException")
    assert(
      denied.message.contains("access denied; permanent") && !denied.message.contains("SECRET")
    )
    assert(failWith(
      400,
      "ConstraintViolationException"
    ).message.contains("ConstraintViolationException"))
  }

  // ------------------------------------------------------------------ the bulk load

  test(
    "the loader request matches the BulkLoadPlan: opencypher, NEW, MEDIUM, the role from config"
  ) {
    val r = new Rig().claimed()
    assert(ok(r.target.upsert(Scope, batchOf(topic(1)))) == GraphWriteResult(1, 0, 0, 0))
    val req = r.wire.loaderStarts.head
    val source = "^s3://" + Bucket + "/" + Prefix + "/[0-9a-f]{32}/$"
    assert(req.source().matches(source), req.source())
    assert(req.formatAsString() == "opencypher" && req.modeAsString() == "NEW")
    assert(req.parallelismAsString() == "MEDIUM" && req.iamRoleArn() == BulkRole)
    assert(
      req.failOnError() && req.updateSingleCardinalityProperties() && req.userProvidedEdgeIds()
    )
    assert(!req.queueRequest() && req.s3BucketRegionAsString() == "us-east-1")
    // the files are staged under that prefix, named by the batch's content
    val id = req.source().stripSuffix("/").split('/').last
    assert(r.store.keys(Bucket) == Vector(s"$Prefix/$id/nodes/Topic/part-00000.csv"))
    // the same batch (in another order) is the same prefix on a fresh rig
    val r2 = new Rig().claimed()
    ok(r2.target.upsert(Scope, batchOf(topic(1))))
    assert(r2.wire.loaderStarts.head.source() == req.source())
  }

  test("a batch already in the graph writes nothing: no staging, no load") {
    val r = new Rig().claimed()
    val b = batchOf(topic(1), topic(2))
    ok(r.target.upsert(Scope, b))
    val keys = r.store.keys(Bucket)
    assert(ok(r.target.upsert(Scope, b)) == GraphWriteResult.Zero)
    assert(r.wire.loaderStarts.size == 1 && r.store.keys(Bucket) == keys)
    // a subset of the properties is also unchanged: a write sets and removes none
    assert(ok(r.target.upsert(Scope, batchOf(topic(1)))) == GraphWriteResult.Zero)
    // a changed value is an update
    assert(ok(r.target.upsert(Scope, batchOf(topic(1, "year" -> Whole(1))))) == GraphWriteResult(
      0,
      1,
      0,
      0
    ))
  }

  test("lookups are chunked and the inventory is paged") {
    val r = new Rig(pageSize = 100).claimed()
    val nodes = (1 to 250).map(i => topic(i))
    assert(ok(r.target.upsert(Scope, batchOf(nodes*))) == GraphWriteResult(250, 0, 0, 0))
    assert(r.sent(NeptuneStatements.NodeLookup).size == 3)
    assert(r.sent(NeptuneStatements.NodeLookup).forall(_("ids").arr.size <= 100))
    val inv = ok(r.target.inventory)
    assert(inv.nodeCounts == Map("Topic" -> 250L) && inv.edges.isEmpty)
    assert(r.sent(NeptuneStatements.NodePage).size == 3, "100 + 100 + 51 rows (claim included)")
    assert(r.sent(NeptuneStatements.NodePage).map(_("after").str).head == "")
  }

  test("the inventory reports per-property hashes and never the two control nodes") {
    val r = new Rig().claimed()
    ok(r.target.advancePointer(Scope, None, A))
    val n = topic(
      1,
      "count" -> Whole(7),
      "ratio" -> Real(2.0),
      "tiny" -> Real(1.0e-5),
      "flag" -> Flag(true)
    )
    ok(r.target.upsert(Scope, batchOf(n)))
    val inv = ok(r.target.inventory)
    assert(inv.nodes.keySet == Set(n.id), "the claim and the pointer are not model nodes")
    val held = inv.nodes(n.id)
    assert(held.propertyHashes == Some(n.propertyHashes.toMap))
    assert(held.contentHash == n.contentHash && held.covers(n))
    assert(
      held.propertyHashes.get("count") == GraphProps.valueHash(Whole(7)) &&
        held.propertyHashes.get("tiny") == GraphProps.valueHash(Real(1.0e-5))
    )
  }

  test("Q2 (model): scientific notation round-trips through the CSV cell and the hash") {
    assert(Real(1.0e-5).cell == "1.0E-5")
    assert(NeptuneTranslation.propValue(Document.fromNumber(1.0e-5)) == Some(Real(1.0e-5)))
    assert(NeptuneTranslation.propValue(Document.fromNumber(2.0)) == Some(Real(2.0)))
    assert(NeptuneTranslation.propValue(Document.fromNumber(2)) == Some(Whole(2)))
    assert(NeptuneTranslation.propValue(Document.fromNumber("1E3")) == Some(Real(1000.0)))
    assert(NeptuneTranslation.propValue(Document.fromString("s")) == Some(Text("s")))
    assert(NeptuneTranslation.propValue(Document.fromBoolean(false)) == Some(Flag(false)))
    assert(NeptuneTranslation.propValue(Document.fromNull()).isEmpty)
    assert(NeptuneTranslation.propValue(Document.fromList(java.util.List.of())).isEmpty)
    assert(
      NeptuneTranslation.propValue(
        Document.fromNumber(new java.math.BigInteger("99999999999999999999"))
      ).isEmpty
    )
  }

  test("Q1 (model): an empty string read back as absent is rewritten on every load (known risk)") {
    // If the live bulk loader treats an empty cell as an absent property, a Text("") property can
    // never be read back, `covers` never holds, and the record is staged and loaded again on every
    // run. This test documents the consequence under that reading; the live spec settles it.
    val absent = new Rig().claimed()
    val withEmpty = batchOf(topic(1, "note" -> Text("")))
    ok(absent.target.upsert(Scope, withEmpty))
    assert(ok(absent.target.upsert(Scope, withEmpty)) != GraphWriteResult.Zero)
    val kept = new Rig().claimed()
    kept.wire.emptyCellIsAbsent = false
    ok(kept.target.upsert(Scope, withEmpty))
    assert(ok(kept.target.upsert(Scope, withEmpty)) == GraphWriteResult.Zero)
  }

  test("a staging fault is Transient and no load is started") {
    val r = new Rig().claimed()
    r.store.injectTransientFaults(1)
    assert(r.target.upsert(Scope, batchOf(topic(1))).left.exists(_.transient))
    assert(r.wire.loaderStarts.isEmpty)
    // the retry stages and loads
    assert(ok(r.target.upsert(Scope, batchOf(topic(1)))) == GraphWriteResult(1, 0, 0, 0))
  }

  test("StartLoaderJob errors map like the rest and echo nothing") {
    val r = new Rig().claimed()
    r.wire.startError = Some(NeptuneErrors.service(400, "LoadUrlAccessDeniedException"))
    val denied =
      r.target.upsert(Scope, batchOf(topic(1))).left.getOrElse(fail("expected a failure"))
    assert(!denied.transient && !denied.message.contains("SECRET"))
    r.wire.startError = Some(NeptuneErrors.service(500, "InternalFailureException"))
    assert(r.target.upsert(Scope, batchOf(topic(1))).left.exists(_.transient))
  }

  private def waited(
      statuses: List[String],
      maxPolls: Int = 50
  ): (Either[StorageError, GraphWriteResult], Vector[Long], Rig) =
    val slept = scala.collection.mutable.ArrayBuffer.empty[Long]
    val r = new Rig(LoadPollPolicy(maxPolls, 7L, ms => slept += ms)).claimed()
    r.wire.statuses = statuses
    (r.target.upsert(Scope, batchOf(topic(1))), slept.toVector, r)

  test("polling: waits while the job runs, bounded, and reports each end state") {
    val (done, slept, _) = waited(List("LOAD_IN_PROGRESS", "LOAD_NOT_STARTED", "LOAD_COMPLETED"))
    assert(done.isRight && slept == Vector(7L, 7L))
    val (stuck, _, rig) = waited(List.fill(10)("LOAD_IN_PROGRESS"), maxPolls = 3)
    val e = stuck.left.getOrElse(fail("expected a failure"))
    assert(e.isInstanceOf[StorageError.IntegrityFailure] && !e.transient)
    assert(e.message.contains("still running") && rig.wire.statusCalls == 3)
    Vector("LOAD_DATA_DEADLOCK", "LOAD_COMMITTED_W_WRITE_CONFLICTS").foreach { st =>
      val (r, _, _) = waited(List(st))
      assert(r.left.exists(_.transient), st)
    }
    Vector("LOAD_FAILED", "LOAD_CANCELLED_DUE_TO_ERRORS", "LOAD_WEIRD_NEW_STATUS").foreach { st =>
      val (r, _, _) = waited(List(st))
      val f = r.left.getOrElse(fail(s"expected a failure for $st"))
      assert(f.isInstanceOf[StorageError.IntegrityFailure] && !f.transient, st)
      assert(printable(f.message))
    }
    val (denied, _, _) = waited(List("LOAD_S3_ACCESS_DENIED_ERROR"))
    assert(denied.left.exists(e =>
      e.isInstanceOf[StorageError.InvalidArgument] && e.message.contains("access denied; permanent")
    ))
  }

  test("polling: two failed status reads are tolerated, the third ends the wait non-transiently") {
    val r = new Rig().claimed()
    r.wire.statusFailures = 2
    assert(r.target.upsert(Scope, batchOf(topic(1))).isRight)
    val r2 = new Rig().claimed()
    r2.wire.statusFailures = 3
    val e = r2.target.upsert(Scope, batchOf(topic(1))).left.getOrElse(fail("expected a failure"))
    assert(e.isInstanceOf[StorageError.IntegrityFailure] && !e.transient)
    assert(e.message.contains("load-1") && !e.message.contains("SECRET"))
    assert(r2.wire.statusCalls == 3)
  }

  test("polling: exhausted status tolerance after a started job never starts a second job") {
    val r = new Rig().claimed()
    r.wire.statusFailures = 10
    val retrying = NeptuneAdapters.retrying(r.target, RetryPolicy.NoWait)
    val e = retrying.upsert(Scope, batchOf(topic(1))).left.getOrElse(fail("expected a failure"))
    assert(e.isInstanceOf[StorageError.IntegrityFailure] && !e.transient)
    assert(e.message.contains("load-1"))
    assert(r.wire.loaderStarts.size == 1 && retrying.retries == 0)
  }

  test("polling: a status failure at the last poll is non-transient and starts no second job") {
    val r = new Rig(LoadPollPolicy(2, 7L, _ => ())).claimed()
    r.wire.statusFailures = 2
    val retrying = NeptuneAdapters.retrying(r.target, RetryPolicy.NoWait)
    val e = retrying.upsert(Scope, batchOf(topic(1))).left.getOrElse(fail("expected a failure"))
    assert(e.isInstanceOf[StorageError.IntegrityFailure] && !e.transient)
    assert(e.message.contains("load-1"))
    assert(r.wire.loaderStarts.size == 1 && r.wire.statusCalls == 2)
  }

  // ------------------------------------------------------------------ inventory decoding

  private def row(entries: (String, Document)*): Document = Docs.map(entries*)

  /** Answers the node page with `nodeRows` and every other statement with no rows. */
  private final class InventoryWire(nodeRows: Document) extends NeptuneLoaderWire:
    def executeOpenCypher(r: ExecuteOpenCypherQueryRequest): ExecuteOpenCypherQueryResponse =
      val rows =
        if r.openCypherQuery() == NeptuneStatements.NodePage then nodeRows
        else Document.fromList(java.util.List.of())
      ExecuteOpenCypherQueryResponse.builder().results(rows).build()
    def startLoaderJob(r: StartLoaderJobRequest): StartLoaderJobResponse =
      throw new UnsupportedOperationException
    def getLoaderJobStatus(r: GetLoaderJobStatusRequest): GetLoaderJobStatusResponse =
      throw new UnsupportedOperationException

  private def inv(rows: Document*)(maxRows: Int = 1000) =
    new SdkGraphTarget(
      new InventoryWire(Document.fromList(rows.toVector.asJava)),
      writerConnection,
      staging(store()),
      bulkRole,
      "us-east-1",
      maxInventoryRows = maxRows
    ).inventory

  private def nodeRow(id: String, labels: Vector[String], p: Document = Docs.map()) =
    row(
      "id" -> Document.fromString(id),
      "labels" -> Document.fromList(labels.map(Document.fromString).asJava),
      "props" -> p
    )

  test("inventory decoding is strict: unknown labels, bad values, order and bounds are refused") {
    val good =
      nodeRow("openalex:T-1", Vector("Topic"), Docs.map("name" -> Document.fromString("x")))
    assert(ok(inv(good)()).nodes.keySet == Set("openalex:T-1"))
    val bad = Vector(
      nodeRow("openalex:T-1", Vector("Topic"), Docs.map("name" -> Document.fromNull())),
      nodeRow("openalex:T-1", Vector("Nonsense")),
      nodeRow("openalex:T-1", Vector("Topic", "Venue")),
      nodeRow("openalex:T-1", Vector.empty)
    )
    bad.foreach { b =>
      val e = inv(b)().left.getOrElse(fail("expected a refusal"))
      assert(
        e.isInstanceOf[StorageError.IntegrityFailure] && !e.message.contains("SECRET"),
        e.toString
      )
    }
    val tooMany = inv(
      good,
      nodeRow("openalex:T-2", Vector("Topic")),
      nodeRow("openalex:T-3", Vector("Topic"))
    )(2)
    assert(tooMany.left.exists(_.isInstanceOf[StorageError.TooLarge]))
    val notRows = new SdkGraphTarget(
      new FixedWire(Document.fromString("x")),
      writerConnection,
      staging(store()),
      bulkRole,
      "us-east-1"
    ).inventory
    assert(notRows.left.exists(_.isInstanceOf[StorageError.Invalid]))
  }
