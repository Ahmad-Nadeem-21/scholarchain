package scholarchain.storage.aws

import java.util.concurrent.{Callable, Executors, TimeUnit}

import org.scalatest.exceptions.TestCanceledException
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{AwsSettings, DeploymentEnvironment}
import scholarchain.core.model.{NodeType, RunScope}
import scholarchain.storage.{Fixtures, StorageError}
import scholarchain.storage.contract.{
  Capability,
  GraphReadHarness,
  GraphReadPortContract,
  RequiresAws
}
import scholarchain.storage.dynamodb.{GraphLoadLedger, RetryPolicy}
import scholarchain.storage.neptune.*
import scholarchain.storage.neptune.PropValue.*
import scholarchain.storage.neptune.read.*

/** Shared state of the live Neptune specs. Nothing is built before the opt-in and the settings
  * pass, and building a client makes no call (credentials are resolved lazily by the SDK).
  */
private[aws] object LiveNeptune:
  private val placeholder =
    CredentialRef.parse("arn:aws:iam::123456789012:role/scholarchain-live-placeholder").toOption.get

  final case class Live(
      cfg: LiveAwsConfig.NeptuneConfig,
      target: SdkGraphTarget,
      retrying: RetryingGraphTarget,
      reader: SdkGraphQueryExecutor,
      staging: BulkStaging
  )

  lazy val live: Either[Vector[String], Live] =
    for
      cfg <- LiveAwsConfig.neptune(sys.env.get)
      aws = AwsSettings(cfg.region, "")
      s3 <- S3Adapters.fromConfig(aws, cfg.timeoutMs)
      staging = BulkStaging(S3Adapters.retrying(s3), cfg.staging)
      writer = new WriterGraphConnection(cfg.endpoint, WriterCredential(placeholder))
      t <- NeptuneAdapters.loader(aws, writer, staging, cfg.bulkRole, cfg.timeoutMs)
      r <- NeptuneAdapters.reader(
        aws,
        new ReadOnlyGraphConnection(cfg.endpoint, ReaderCredential(placeholder)),
        cfg.timeoutMs
      )
    yield
      sys.addShutdownHook { t.close(); r.close(); s3.close() }
      Live(cfg, t, NeptuneAdapters.retrying(t), r, staging)

  def require(): Live =
    live match
      case Left(problems) =>
        throw new TestCanceledException(
          "live Neptune spec not run: " + problems.mkString("; "),
          0
        )
      case Right(l) => l

/** The Neptune loader target run against a REAL cluster, as one ordered scenario on a
  * pre-provisioned EMPTY test cluster. The port has no reset, clear or delete (law 10), so the
  * contract suite's independent "fresh target" cases are replaced by one serial sequence that
  * covers the same rules. It deletes nothing and leaves everything it wrote.
  *
  * Tagged `scholarchain.RequiresAws` (excluded by `sbt check`); refuses to run unless
  * `SCHOLARCHAIN_LIVE_NEPTUNE=1`, `SCHOLARCHAIN_LIVE_NEPTUNE_FRESH=1`, the Region, the endpoint
  * (`SCHOLARCHAIN_NEPTUNE_ENDPOINT`, host containing `test`), the staging prefix
  * (`SCHOLARCHAIN_LIVE_NEPTUNE_STAGING_URI`, bucket containing `test`) and the cluster's bulk-load
  * role (`SCHOLARCHAIN_LIVE_NEPTUNE_BULK_ROLE_ARN`) are set. It is NOT run by the work order that
  * wrote it. A human enables it for a bounded dev run, seed first, then the read spec:
  * {{{
  * sbt 'set storage / Test / testOptions := Seq(Tests.Argument(TestFrameworks.ScalaTest, "-n", "scholarchain.RequiresAws", "-oD"))' "storage/testOnly *NeptuneLiveSpec"
  * (then, in a second invocation) "storage/testOnly *NeptuneReadLiveSpec"
  * }}}
  *
  * What it answers (the live-check list of the A4 report):
  *   - the openCypher forms of D-29 item 4 (`id(n) = $p`, `LIMIT $limit`, `all(...)`,
  *     `min(length(p))`) through the read spec, and the cost of the neighbourhood query (printed);
  *   - the `MERGE ... {`~id`: $x} ON CREATE SET` form of the claim and the pointer;
  *   - atomicity of the pointer compare-and-set under real concurrency;
  *   - Q1: whether an empty CSV cell is an absent property; Q2: whether `Double.toString`
  *     scientific notation is accepted by the loader and read back as the same value;
  *   - the bulk-load request itself (format, mode, parallelism, role, `s3BucketRegion`) and the
  *     status payload shape.
  */
class NeptuneLiveSpec extends AnyFunSuite:
  private val Scope = GraphScope(DeploymentEnvironment.Dev, RunScope.Bounded)
  private val RunA = "run:v1:" + "a" * 32
  private val RunB = "run:v1:" + "b" * 32
  private val RunC = "run:v1:" + "c" * 32
  private def ptr(run: String, generation: Long, token: String) =
    RunPointer.of(run, Vector("2010-2014"), generation, token).toOption.get
  private val unique = java.lang.Long.toHexString(System.nanoTime())

  private def live = LiveNeptune.require()
  private def ok[A](e: Either[StorageError, A]): A = e.fold(x => fail(x.message), identity)
  private def props(es: (String, PropValue)*) = GraphProps.of(es).toOption.get
  private def topic(name: String, extra: (String, PropValue)*) =
    GraphNodeRecord(
      NodeType.Topic,
      s"openalex:T-live-$unique-$name",
      props(("name" -> Text(name)) +: extra*)
    )

  test(
    "01 the cluster is empty and unclaimed (the operator's declaration is checked)",
    RequiresAws
  ) {
    val t = live.retrying
    assert(ok(t.recordedScope) == None, "SCHOLARCHAIN_LIVE_NEPTUNE_FRESH=1 needs an empty cluster")
    assert(ok(t.currentPointer) == None)
    assert(ok(t.inventory).nodes.isEmpty)
  }

  test("02 the scope claim: MERGE with a fixed ~id creates one ScopeClaim, once", RequiresAws) {
    val t = live.retrying
    assert(ok(t.claimScope(Scope)) == GraphClaim.Claimed)
    assert(ok(t.recordedScope) == Some(Scope))
    assert(ok(t.claimScope(Scope)) == GraphClaim.Verified)
    assert(t.claimScope(GraphScope(DeploymentEnvironment.Dev, RunScope.Full)).isLeft)
    // the read template of the runtime sees the same claim (recorded-scope-v1)
    val rows = ok(live.reader.execute(GraphQueries.renderRecordedScope().toOption.get))
    assert(rows.size == 1 && rows.head("environment").str == "dev" && rows.head(
      "runScope"
    ).str == "bounded")
  }

  test("03 the pointer: create, compare-and-set, stale, lost-ack", RequiresAws) {
    val t = live.retrying
    val a = ptr(RunA, 1, "token-live-a1")
    val b = ptr(RunB, 2, "token-live-b2")
    assert(ok(t.advancePointer(Scope, None, a)) == PointerStep.Advanced)
    assert(ok(t.advancePointer(Scope, None, a)) == PointerStep.AlreadyCurrent)
    assert(ok(t.advancePointer(Scope, Some(a), b)) == PointerStep.Advanced)
    assert(ok(t.advancePointer(Scope, Some(a), b)) == PointerStep.AlreadyCurrent)
    val stale = t.advancePointer(Scope, Some(a), ptr(RunC, 2, "token-live-c2"))
    assert(stale.left.exists(_.isInstanceOf[StorageError.StaleState]), stale.toString)
    assert(ok(t.currentPointer) == Some(b))
  }

  test(
    "04 the compare-and-set is atomic under real concurrency: exactly one writer wins",
    RequiresAws
  ) {
    val t = live.target // one wire attempt, no port retry: a lost race must be visible
    val current = ok(t.currentPointer).get
    val pool = Executors.newFixedThreadPool(4)
    try
      val attempts = (1 to 4).map { i =>
        val next = RunPointer
          .of(RunC, current.windows, current.generation + 1, s"token-live-race-$i")
          .toOption
          .get
        pool.submit(new Callable[Either[StorageError, PointerStep]]:
          def call() = t.advancePointer(Scope, Some(current), next))
      }
      val results = attempts.map(_.get(120, TimeUnit.SECONDS))
      val wins = results.count(_ == Right(PointerStep.Advanced))
      val losses =
        results.count(_.left.exists(e => e.isInstanceOf[StorageError.StaleState] || e.transient))
      info(s"results: $results")
      assert(wins == 1 && wins + losses == 4, results.toString)
      assert(ok(t.currentPointer).get.generation == current.generation + 1)
    finally pool.shutdown()
  }

  test(
    "05 Q1: is an empty CSV cell an absent property? (idempotent reload needs it kept)",
    RequiresAws
  ) {
    val t = live.retrying
    val withEmpty = GraphWriteBatch(Vector(topic("q1", "note" -> Text(""))), Vector.empty)
    ok(t.upsert(Scope, withEmpty))
    val held = ok(t.inventory).nodes(withEmpty.nodes.head.id)
    info(s"Q1 observed: the empty-string property is ${
        if held.propertyHashes.exists(_.contains("note")) then "KEPT" else "ABSENT"
      }")
    assert(
      ok(t.upsert(Scope, withEmpty)) == GraphWriteResult.Zero,
      "Q1: an empty cell is read back as absent, so a record with an empty string is rewritten " +
        "on every load; BulkLoadPlan and the comparison need a rule for empty strings"
    )
  }

  test("06 Q2: scientific notation is accepted and read back as the same Double", RequiresAws) {
    val t = live.retrying
    val n = topic(
      "q2",
      "tiny" -> Real(1.0e-5),
      "whole" -> Real(2.0),
      "big" -> Real(1.0e10),
      "odd" -> Real(123456789.123)
    )
    ok(t.upsert(Scope, GraphWriteBatch(Vector(n), Vector.empty)))
    val held = ok(t.inventory).nodes(n.id)
    assert(
      held.covers(n),
      s"Q2: the stored doubles do not hash like the written ones: ${held.propertyHashes}"
    )
    assert(ok(t.upsert(Scope, GraphWriteBatch(Vector(n), Vector.empty))) == GraphWriteResult.Zero)
  }

  test(
    "07 the bulk load of the S3a fixture run, through the real loader (seeds the read spec)",
    RequiresAws
  ) {
    val nr = NeptuneFixtures.neptuneRun()
    val loader = new NeptuneRunLoader(
      nr.run.store,
      nr.rows,
      live.retrying,
      Fixtures.layout(),
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.Default
    )
    val attempt = loader.load(nr.run.outputRoot)
    val report = attempt.result.fold(e => fail(s"load failed: ${e.message}"), identity)
    info(
      s"loaded ${report.nodes} ${report.edges} in ${report.batches} batches; pointer ${report.pointer.describe}"
    )
    // a second load of the same run writes nothing and makes no pointer call
    val again = loader.load(nr.run.outputRoot).result.fold(e => fail(e.message), identity)
    assert(again.nodes.changed == 0 && again.edges.changed == 0, again.toString)
  }

/** The graph read-port contract against a REAL cluster that [[NeptuneLiveSpec]] seeded with the
  * fixture run. It writes nothing. The neighbourhood query is timed and printed (D-29 item 4: the
  * cost of the traversal on a high-degree researcher needs a larger graph than the fixture; the
  * fixture timing is the floor).
  */
class NeptuneReadLiveSpec extends GraphReadPortContract:
  override def contractTags: Seq[org.scalatest.Tag] = Seq(RequiresAws)

  // no query counter, no out-of-band inspection against a live graph
  override def capabilities: Set[Capability] = Set.empty

  test(
    "neighbourhood timing on the fixture graph (the floor; a high-degree graph is a later run)",
    RequiresAws
  ) {
    val port = newHarness().port
    val t0 = System.nanoTime()
    val n = port.neighbourhood(
      NeighbourhoodQuery(NeptuneFixtures.R1, NeptuneFixtures.Window)
    )
    val ms = (System.nanoTime() - t0) / 1000000
    info(s"neighbourhood of R1: ${n.map(_.size)} rows in $ms ms")
    assert(n.isRight)
  }

  protected def newHarness(): GraphReadHarness =
    val l = LiveNeptune.require()
    new GraphReadHarness:
      val port: GraphReadPort =
        ExecutorGraphReadPort
          .open(l.reader, GraphScope(DeploymentEnvironment.Dev, RunScope.Bounded))
          .fold(
            e => throw new AssertionError(s"live read port refused to open: ${e.message}"),
            identity
          )
