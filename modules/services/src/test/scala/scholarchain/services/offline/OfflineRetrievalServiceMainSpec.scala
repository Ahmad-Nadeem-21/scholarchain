package scholarchain.services.offline

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{
  AwsSettings,
  ConfigContract,
  ConfigError,
  ConfigLoader,
  ConfigValues,
  DeploymentEnvironment
}
import scholarchain.core.ids.ContentHash
import scholarchain.core.model.{EmbeddingDistanceMetric, RunScope, YearWindow}
import scholarchain.core.modelcall.{
  DeterministicTextEmbedder,
  EmbeddingModelIdentity,
  ModelCallError
}
import scholarchain.rag.offline.{GuardedEmbedder, GuardedQueryPort, OfflineSettings}
import scholarchain.rag.offline.api.{OfflinePorts, PortsRequest}
import scholarchain.services.wiring.VectorReaders
import scholarchain.storage.StorageError
import scholarchain.storage.modelcall.{
  Billing,
  RequestBudget,
  TitanAnswer,
  TitanEmbedding,
  TokenCountingEmbedder
}
import scholarchain.storage.neptune.CredentialRef
import scholarchain.storage.spend.{QuotaLock, SpendActivity, SpendBudget, SpendLedger, SpendRecord}
import scholarchain.storage.vectors.{
  InMemoryVectorIndexAdmin,
  InMemoryVectorQueryExecutor,
  InMemoryVectorStore,
  LoadPricing,
  RawVectorHit,
  ReadOnlyVectorConnection,
  RenderedVectorQuery,
  VectorIndexSpec,
  VectorIndexType,
  VectorLayout,
  VectorLimits,
  VectorMetadata,
  VectorQuery,
  VectorQueryExecutor,
  VectorReaderCredential,
  VectorToPut
}

/** The services entry point of the offline retriever, over in-memory fakes. No AWS client, no
  * network, no model call: the adapters are fakes, the lock and the ledger are files in a temporary
  * directory.
  */
class OfflineRetrievalServiceMainSpec extends AnyFunSuite:
  private val Bucket = "sc-test-vectors"
  private val Run = "run:v1:" + "a" * 32
  private val OtherRun = "run:v1:" + "b" * 32
  private val Window = "2015-2019"
  private val AccountId = "000000000000"

  private val model: EmbeddingModelIdentity =
    EmbeddingModelIdentity.of("test-embed", "v1", 8, EmbeddingDistanceMetric.Cosine)
      .fold(p => sys.error(p.mkString), identity)
  private val layout: VectorLayout =
    VectorLayout.checked(Bucket, DeploymentEnvironment.Dev, RunScope.Bounded)
      .fold(e => sys.error(e.message), identity)

  // ---------------------------------------------------------------- configuration

  private lazy val reference: String =
    ConfigLoader.readReference().fold(es => sys.error(es.mkString), identity)

  private def envVar(key: String): String = ConfigContract.byName(key).envVar

  private val baseEnv: Map[String, String] = Map(
    "environment" -> "dev",
    "run.scope" -> "bounded",
    "aws.region" -> "xx-test-1",
    "aws.account_id" -> AccountId,
    "stores.vector_bucket" -> Bucket,
    "models.embedding_model_id" -> "test-embed",
    "models.embedding_model_version" -> "v1",
    "models.embedding_dimension" -> "8",
    "models.embedding_distance_metric" -> "cosine"
  ).map((k, v) => envVar(k) -> v)

  private def config(without: Set[String] = Set.empty)
      : Either[Vector[ConfigError], ConfigValues] =
    ConfigLoader.load(baseEnv -- without.map(envVar), reference, None)

  // ---------------------------------------------------------------- fakes

  /** A Titan stand-in: a fixed token count per call, or an answer billed but unreadable. */
  private final class FakeTitan(
      identity: EmbeddingModelIdentity = model,
      tokens: Int = 7,
      unreadable: Boolean = false
  ) extends TokenCountingEmbedder:
    val inner = new DeterministicTextEmbedder(identity)
    var wireCalls = 0
    def model: EmbeddingModelIdentity = identity
    def embed(text: String) = embedCounted(text).map(_.vector)
    def embedCounted(text: String) =
      embedBilled(text).result
    override def embedBilled(text: String): TitanAnswer =
      wireCalls += 1
      if unreadable then
        TitanAnswer(
          Left(ModelCallError.Permanent("the embedding answer is unusable: test")),
          Billing.AnsweredUncounted
        )
      else
        TitanAnswer(
          inner.embed(text).map(v => TitanEmbedding(v, tokens)),
          Billing.Counted(tokens)
        )

  private final class CountingExecutor(inner: VectorQueryExecutor) extends VectorQueryExecutor:
    var queries: Vector[RenderedVectorQuery] = Vector.empty
    def connection = inner.connection
    def limits: VectorLimits = inner.limits
    def query(request: RenderedVectorQuery): Either[StorageError, Vector[RawVectorHit]] =
      queries = queries :+ request
      inner.query(request)

  private final class FakeAdapters(titan: FakeTitan = new FakeTitan) extends OfflineAdapters:
    var vectorBuilds = 0
    var embedderBuilds = 0
    var closed = 0
    val role = CredentialRef.parse(s"arn:aws:iam::$AccountId:role/test-reader")
      .fold(e => sys.error(e.message), identity)
    val admin = new InMemoryVectorIndexAdmin(Set(Bucket))
    VectorIndexSpec.all(layout, model).foreach(s => admin.adopt(s.toInfo))
    val store = new InMemoryVectorStore(layout.allIndexes.toSet, model.dimension)
    private def meta(run: String, entity: String) =
      VectorMetadata(
        VectorIndexType.ResearcherProfile.documentType,
        entity,
        Some(Window),
        run,
        "2024-06-01",
        "src-digest#all-years",
        "metrics-test-v1",
        model.modelId,
        model.modelVersion,
        Vector.empty,
        ContentHash.of(entity)
      )
    private val text = "quantum optics"
    private val vec = new DeterministicTextEmbedder(model).embed(text).toOption.get
    store.seed(
      layout.indexRef(VectorIndexType.ResearcherProfile),
      Vector(
        VectorToPut("chk:v1:" + "1" * 32, vec, meta(Run, "r1")),
        // the very same vector in ANOTHER run: it must never be served
        VectorToPut("chk:v1:" + "2" * 32, vec, meta(OtherRun, "r1"))
      )
    )
    val executor = new CountingExecutor(
      new InMemoryVectorQueryExecutor(
        store,
        new ReadOnlyVectorConnection(VectorReaderCredential(role)),
        model.metric
      )
    )
    def vectors(aws: AwsSettings, connection: ReadOnlyVectorConnection, callTimeoutMs: Int) =
      vectorBuilds += 1
      Right(VectorReaders(executor, admin))
    def embedder(aws: AwsSettings, m: EmbeddingModelIdentity, callTimeoutMs: Int) =
      embedderBuilds += 1
      Right(titan)
    def close(): Unit = closed += 1
    def built: Int = vectorBuilds + embedderBuilds
    val titanFake: FakeTitan = titan

  private final class Env:
    val dir: Path = Files.createTempDirectory("offline-svc-spec")
    val lock: Path = dir.resolve("quota.lock")
    val ledger: Path = dir.resolve("spend.jsonl")
    val outDir: Path = dir.resolve("raw").resolve("E-RETRIEVAL-x").toAbsolutePath.normalize
    val adapters = new FakeAdapters
    val logs = Vector.newBuilder[String]
    val options: OfflineServiceOptions = OfflineServiceOptions(
      Right(ledger),
      Right(lock),
      Some(outDir),
      newSpendLedger = true
    )
    var now = 0L
    val runtime: OfflineRuntime = OfflineRuntime(
      adapters = () => adapters,
      budget = n => RequestBudget.of(n, 60000L, () => now, ms => now += ms),
      profileName = () => Some("test-profile"),
      now = () => "2026-11-26T00:00:00Z"
    )
    def request: PortsRequest =
      PortsRequest(
        OfflineSettings.load().fold(p => sys.error(p.mkString), identity),
        Run,
        Vector(Window),
        m => logs += m
      )
    def open(
        cfg: Either[Vector[ConfigError], ConfigValues] = config(),
        opts: OfflineServiceOptions = options
    ) = OfflineRetrievalServiceMain.factory(cfg, opts, runtime)(request)
    def log: String = logs.result().mkString("\n")
    def entries = SpendLedger.read(ledger).fold(e => sys.error(e.message), identity)

  private def opened(env: Env): OfflinePorts =
    env.open().fold(f => fail(s"expected ports, got $f"), identity)

  private def window: YearWindow = YearWindow(2015, 2019)

  private def vectorQuery(topK: Int = 5, w: Option[YearWindow] = Some(window)) =
    VectorQuery(
      VectorIndexType.ResearcherProfile.documentType,
      new DeterministicTextEmbedder(model).embed("quantum optics").toOption.get,
      model,
      topK,
      Some("r1"),
      w
    )

  // ---------------------------------------------------------------- tests

  test("a busy quota lock is exit 5 and no client is built, no ledger is opened") {
    val env = new Env
    val other = QuotaLock.tryAcquire(env.lock, "vector-load").toOption.get
    try
      val r = env.open()
      assert(r.left.exists(_._1 == 5), r.toString)
      assert(r.left.exists(_._2.contains("quota lock")), r.toString)
      assert(env.adapters.built == 0 && env.adapters.closed == 0)
      assert(!Files.exists(env.ledger))
    finally other.close()
  }

  test("a live session holds the lock until its ports are closed, then releases it") {
    val env = new Env
    val ports = opened(env)
    assert(QuotaLock.tryAcquire(env.lock, "second").isLeft)
    ports.close()
    assert(env.adapters.closed == 1)
    val again = QuotaLock.tryAcquire(env.lock, "second")
    assert(again.isRight)
    again.foreach(_.close())
  }

  test("the lock is released when opening fails after it was taken") {
    val env = new Env
    val bad = new FakeAdapters(new FakeTitan(identity =
      EmbeddingModelIdentity.of("other-model", "v1", 8, EmbeddingDistanceMetric.Cosine).toOption.get
    ))
    val runtime = env.runtime.copy(adapters = () => bad)
    val r = OfflineRetrievalServiceMain.factory(config(), env.options, runtime)(env.request)
    assert(r.left.exists(_._1 == 2), r.toString)
    assert(bad.closed == 1)
    val again = QuotaLock.tryAcquire(env.lock, "second")
    assert(again.isRight)
    again.foreach(_.close())
  }

  test("a spent budget stops the session before any client is built") {
    val env = new Env
    val ledger = SpendLedger.open(env.ledger).toOption.get
    ledger.record(
      SpendRecord(SpendActivity.VectorLoad, "titan-billed", "/x", 1L, 1L, SpendBudget.MaxUsd)
    )
    val r = env.open()
    assert(r.left.exists(_._1 == 5), r.toString)
    assert(env.adapters.built == 0)
    // and the lock is free again
    val again = QuotaLock.tryAcquire(env.lock, "second")
    assert(again.isRight)
    again.foreach(_.close())
  }

  test("a spend refusal stops the call: no Titan call, no QueryVectors call") {
    val env = new Env
    val ledger = SpendLedger.open(env.ledger).toOption.get
    // leave USD 0.000001: less than one call is allowed to cost
    ledger.record(
      SpendRecord(
        SpendActivity.VectorLoad,
        "titan-billed",
        "/x",
        1L,
        1L,
        SpendBudget.MaxUsd - BigDecimal("0.0000001")
      )
    )
    val ports = opened(env)
    val v = ports.vector.get
    val guardedEmbedder = new GuardedEmbedder(v.embedder, v.budget, ports.spend)
    val e = guardedEmbedder.embed("quantum optics")
    assert(e.left.exists(_.isInstanceOf[ModelCallError.Permanent]), e.toString)
    assert(env.adapters.titanFake.wireCalls == 0)
    val guardedPort = new GuardedQueryPort(v.query, ports.spend)
    val q = guardedPort.query(vectorQuery())
    assert(q.isLeft, q.toString)
    assert(env.adapters.executor.queries.isEmpty)
    assert(v.queryWireCalls.get() == 0)
    assert(env.entries.size == 1, "nothing was recorded for a refused call")
    ports.close()
  }

  test("calls are recorded after they are made: activity retrieval, billed tokens, runDir") {
    val env = new Env
    val ports = opened(env)
    val v = ports.vector.get
    val guarded = new GuardedEmbedder(v.embedder, v.budget, ports.spend)
    assert(guarded.embed("quantum optics").isRight)
    val q = new GuardedQueryPort(v.query, ports.spend).query(vectorQuery())
    assert(q.isRight, q.toString)
    val lines = env.entries.map(_.record)
    assert(lines.map(_.kind) == Vector("titan-billed", "s3vectors-query"), lines.toString)
    assert(lines.forall(_.activity == SpendActivity.Retrieval))
    assert(lines.forall(_.runDir == env.outDir.toString))
    val titan = lines.head
    assert(titan.tokens == 7L && titan.calls == 1L)
    assert(titan.usd == LoadPricing.RecordedUnverified.titanUsd(7L))
    val query = lines(1)
    assert(query.calls == 1L && query.usd == OfflineRetrievalServiceMain.queryCallUsd(
      LoadPricing.RecordedUnverified
    ))
    assert(v.queryWireCalls.get() == 1)
    ports.close()
  }

  test("an answer that was billed but unreadable is recorded with the estimate") {
    val env = new Env
    val adapters = new FakeAdapters(new FakeTitan(unreadable = true))
    val runtime = env.runtime.copy(adapters = () => adapters)
    val ports = OfflineRetrievalServiceMain.factory(config(), env.options, runtime)(env.request)
      .fold(f => fail(f.toString), identity)
    val v = ports.vector.get
    assert(v.embedder.embed("quantum optics").isLeft)
    assert(env.entries.map(_.record.kind) == Vector("titan-unusable-estimated"))
    ports.close()
  }

  test("the factory pins the query port to the vector run: another run is never served") {
    val env = new Env
    val ports = opened(env)
    val result = ports.vector.get.query.query(vectorQuery()).fold(e => fail(e.message), identity)
    assert(result.runId == Run)
    assert(result.hits.map(_.key) == Vector("chk:v1:" + "1" * 32))
    val sent = env.adapters.executor.queries
    assert(sent.nonEmpty && sent.forall(_.filter.toString.contains(Run)))
    assert(sent.forall(!_.filter.toString.contains(OtherRun)))
    assert(ports.vector.get.vectorRunId == Run)
    // a window outside the key index's windows is refused before any call
    val before = sent.size
    val outside = ports.vector.get.query.query(vectorQuery(w = Some(YearWindow(1990, 1994))))
    assert(outside.left.exists(_.isInstanceOf[StorageError.WindowNotServed]), outside.toString)
    assert(env.adapters.executor.queries.size == before)
    ports.close()
  }

  test("the index names are type-environment-scope and the rate limit is at most 55 per minute") {
    val env = new Env
    val ports = opened(env)
    assert(ports.indexNames.size == 5)
    assert(ports.indexNames.forall(n => n.endsWith("-dev-bounded")), ports.indexNames.toString)
    assert(ports.indexNames == layout.allIndexes.map(_.name))
    ports.close()
    assert(OfflineRetrievalServiceMain.MaxRequestsPerMinute == 55)
  }

  test(
    "the session prints the credentials statement, the unverified-price warning and no account ID"
  ) {
    val env = new Env
    opened(env).close()
    val text = env.log
    assert(text.contains("caller's own profile credentials"), text)
    assert(text.contains("No role is assumed"), text)
    assert(text.contains("prices UNVERIFIED - human re-check required"), text)
    assert(text.contains("aws profile=test-profile"), text)
    assert(text.contains("intendedRole=scholarchain-dev-bounded-offline-local-reader"), text)
    assert(!text.contains(AccountId), "the account ID is not printed")
    assert(text.contains("no pointer is read or written"), text)
  }

  test("the quota lock and ledger paths come from the flags or the defaults") {
    val tmp = Files.createTempDirectory("offline-paths").toAbsolutePath.normalize
    val a = tmp.resolve("a.jsonl")
    val b = tmp.resolve("b.lock")
    val o1 = tmp.resolve("o")
    val Right((o, rest)) = OfflineRetrievalServiceMain.parseOptions(
      Seq(
        "--serve",
        "--spend-ledger",
        a.toString,
        "--quota-lock",
        b.toString,
        "--out-dir",
        o1.toString,
        "--no-aws"
      ),
      Map.empty
    ): @unchecked
    assert(o.spendLedger == Right(a) && o.quotaLock == Right(b))
    assert(o.outDir.contains(o1))
    assert(!o.newSpendLedger)
    assert(rest == Seq("--serve", "--no-aws"))
    // defaults are anchored at the repository root (a directory with build.sbt and .git)
    val root = Files.createDirectory(tmp.resolve("repo"))
    Files.writeString(root.resolve("build.sbt"), "")
    Files.createDirectory(root.resolve(".git"))
    val deep = Files.createDirectories(root.resolve("x").resolve("y"))
    val Right((d, _)) =
      OfflineRetrievalServiceMain.parseOptions(Seq("--serve"), Map.empty, deep): @unchecked
    assert(d.spendLedger == Right(root.resolve(SpendBudget.DefaultPath).normalize))
    assert(d.quotaLock == Right(root.resolve(QuotaLock.DefaultPath).normalize))
    assert(d.spendLedger.exists(_.isAbsolute) && d.outDir.isEmpty)
    // no repository root: the defaults are a refusal, not a working-directory fallback
    val Right((n, _)) =
      OfflineRetrievalServiceMain.parseOptions(Seq("--serve"), Map.empty, tmp): @unchecked
    assert(n.spendLedger.isLeft && n.quotaLock.isLeft)
    val Right((e, _)) = OfflineRetrievalServiceMain.parseOptions(
      Seq("--serve", "--new-spend-ledger"),
      Map(
        OfflineRetrievalServiceMain.PropOutDir -> o1.toString,
        OfflineRetrievalServiceMain.PropSpendLedger -> a.toString
      )
    ): @unchecked
    assert(e.spendLedger == Right(a) && e.newSpendLedger)
    assert(e.outDir.contains(o1))
    val Right((e2, _)) = OfflineRetrievalServiceMain.parseOptions(
      Seq("--serve"),
      Map(OfflineRetrievalServiceMain.PropNewSpendLedger -> "true")
    ): @unchecked
    assert(e2.newSpendLedger)
    // relative explicit paths are refused (exit 3 through run)
    for
      bad <- Seq(
        Seq("--spend-ledger", "a.jsonl"),
        Seq("--quota-lock", "b.lock"),
        Seq("--out-dir", "o")
      )
    do assert(OfflineRetrievalServiceMain.parseOptions(Seq("--serve") ++ bad, Map.empty).isLeft)
    assert(
      OfflineRetrievalServiceMain.parseOptions(
        Seq("--serve"),
        Map(OfflineRetrievalServiceMain.PropSpendLedger -> "prop.jsonl")
      ).isLeft
    )
    assert(
      OfflineRetrievalServiceMain.parseOptions(
        Seq("--serve"),
        Map(OfflineRetrievalServiceMain.PropOutDir -> "from-prop")
      ).isLeft
    )
    assert(OfflineRetrievalServiceMain.parseOptions(Seq("--out-dir"), Map.empty).isLeft)
    assert(OfflineRetrievalServiceMain.parseOptions(Seq("--out-dir", "--serve"), Map.empty).isLeft)
    assert(
      OfflineRetrievalServiceMain.parseOptions(
        Seq("--out-dir", "a", "--out-dir", "b"),
        Map.empty
      ).isLeft
    )
  }

  test(
    "a missing ledger on a live session is exit 5 with no lock and no client, unless acknowledged"
  ) {
    val env = new Env
    val noAck = env.options.copy(newSpendLedger = false)
    val r = env.open(opts = noAck)
    assert(r.left.exists(_._1 == 5), r.toString)
    assert(r.left.exists(_._2.contains("--new-spend-ledger")), r.toString)
    assert(env.adapters.built == 0)
    assert(!Files.exists(env.lock) && !Files.exists(env.ledger))
    // acknowledged: the session starts and says so
    val ports = opened(env)
    assert(env.log.contains("NOTE no spend ledger exists at that path"), env.log)
    ports.close()
    // an existing ledger needs no acknowledgement
    val again = new Env
    Files.writeString(again.ledger, "")
    val ok = again.open(opts = again.options.copy(newSpendLedger = false))
    assert(ok.isRight, ok.toString)
    ok.foreach(_.close())
  }

  test("no repository root for the default paths is exit 5 before any lock or client") {
    val env = new Env
    val r = env.open(opts =
      env.options.copy(
        spendLedger = Left("the repository root was not found"),
        quotaLock = Left("x")
      )
    )
    assert(r.left.exists(_._1 == 5), r.toString)
    assert(env.adapters.built == 0 && !Files.exists(env.lock))
  }

  test("relative explicit paths are exit 3 through run, before rag and any client") {
    val env = new Env
    for flag <- Seq("--spend-ledger", "--quota-lock", "--out-dir") do
      val (code, cap) = run(env, config(), "--serve", flag, "rel/path")
      assert(code == 3, cap.stderr)
      assert(cap.stderr.contains("relative"), cap.stderr)
    assert(env.adapters.built == 0)
  }

  test("the banner records the profile name, leastPrivilege=false and the limitation note") {
    val env = new Env
    opened(env).close()
    val text = env.log
    assert(text.contains("awsProfile=test-profile leastPrivilege=false"), text)
    assert(text.contains("NOT least-privilege"), text)
    assert(text.contains("docs/limitations.md section 10"), text)
    assert(!text.contains("Use a least-privilege profile"), text)
  }

  test("every QueryVectors wire call is admitted before it is made, retries included") {
    val env = new Env
    val perCall = OfflineRetrievalServiceMain.queryCallUsd(LoadPricing.RecordedUnverified)
    val ledger = SpendLedger.open(env.ledger).toOption.get
    // room for exactly one call
    ledger.record(
      SpendRecord(
        SpendActivity.VectorLoad,
        "titan-billed",
        "/x",
        1L,
        1L,
        SpendBudget.MaxUsd - perCall * BigDecimal("1.5")
      )
    )
    val ports = opened(env)
    val v = ports.vector.get
    // the raw port (no GuardedQueryPort in front): the executor itself must refuse
    assert(v.query.query(vectorQuery()).isRight)
    assert(env.adapters.executor.queries.size == 1)
    val second = v.query.query(vectorQuery())
    assert(second.isLeft, second.toString)
    assert(env.adapters.executor.queries.size == 1, "the refused call was not made")
    assert(v.queryWireCalls.get() == 1)
    assert(
      env.entries.size == 2,
      "one prior line plus one recorded call; the refusal records nothing"
    )
    ports.close()
  }

  test("a live session without an out dir is refused (exit 3) before the lock or any client") {
    val env = new Env
    val r = env.open(opts = env.options.copy(outDir = None))
    assert(r.left.exists(_._1 == 3), r.toString)
    assert(env.adapters.built == 0)
    assert(!Files.exists(env.lock))
  }

  test("a missing configuration key is exit 2 and names the key only") {
    val env = new Env
    val r = env.open(cfg = config(without = Set("stores.vector_bucket")))
    assert(r.left.exists(_._1 == 2), r.toString)
    assert(r.left.exists(_._2.contains("stores.vector_bucket")))
    assert(env.adapters.built == 0)
    assert(!Files.exists(env.lock))
  }

  test("a client that cannot be built is exit 4 and releases the lock") {
    val env = new Env
    val failing = new OfflineAdapters:
      def vectors(a: AwsSettings, c: ReadOnlyVectorConnection, t: Int) =
        Left(Vector("the vector client could not be built"))
      def embedder(a: AwsSettings, m: EmbeddingModelIdentity, t: Int) = Left(Vector("x"))
      def close(): Unit = ()
    val r = OfflineRetrievalServiceMain.factory(
      config(),
      env.options,
      env.runtime.copy(adapters = () => failing)
    )(env.request)
    assert(r.left.exists(_._1 == 4), r.toString)
    val again = QuotaLock.tryAcquire(env.lock, "second")
    assert(again.isRight)
    again.foreach(_.close())
  }

  test("a live session enables the laptop cause-chain opt-in once, before any client is built") {
    val env = new Env
    var seen = Vector.empty[Seq[String]]
    var builtAtEnable = -1
    val rt = env.runtime.copy(enableRedaction = vs =>
      seen = seen :+ vs
      builtAtEnable = env.adapters.built)
    val ports = OfflineRetrievalServiceMain.factory(config(), env.options, rt)(env.request)
      .fold(f => fail(s"expected ports, got $f"), identity)
    ports.close()
    assert(seen == Vector(Seq(Bucket, AccountId)), seen.toString)
    assert(builtAtEnable == 0)
  }

  test("a dry run and a configuration refusal do not enable the opt-in") {
    val env = new Env
    var enabled = 0
    val rt = env.runtime.copy(enableRedaction = _ => enabled += 1)
    val bad = OfflineRetrievalServiceMain.factory(
      config(without = Set("stores.vector_bucket")),
      env.options,
      rt
    )(env.request)
    assert(bad.left.exists(_._1 == 2))
    val missing = env.dir.resolve("no-such-run").toString
    def go(args: Seq[String]): (Int, Cap) =
      val cap = new Cap
      val code = OfflineRetrievalServiceMain.run(
        args,
        config(),
        Map.empty,
        new ByteArrayInputStream(Array.emptyByteArray),
        cap.out,
        cap.err,
        rt
      )
      (code, cap)
    val dry = go(
      Seq("--dry-run", "--graph-run-dir", missing, "--key-index", missing, "--queries", missing)
    )
    val noAws = go(
      Seq("--serve", "--no-aws", "--graph-run-dir", missing, "--key-index", missing)
    )
    assert(dry._1 == 2, dry._2.stderr)
    assert(noAws._1 == 2, noAws._2.stderr)
    assert(enabled == 0)
  }

  test("failureText prints the head and one line per cause level, bounded") {
    val sep = " || cause: "
    val msg = "S3 Vectors client-side failure for <vector-bucket>/<index>" +
      (1 to 7).map(i => s"${sep}$i: SdkClientException: level $i <configured-value>").mkString
    val lines = OfflineRetrievalServiceMain.failureText(msg).split("\n").toVector
    assert(lines.head == "S3 Vectors client-side failure for <vector-bucket>/<index>")
    assert(lines.size == 6)
    assert(lines(1) == "  cause 1: SdkClientException: level 1 <configured-value>")
    assert(lines.last.startsWith("  cause 5:"))
    assert(!lines.exists(_.contains(Bucket)) && !lines.exists(_.contains(AccountId)))
    val long = OfflineRetrievalServiceMain.failureText("h" * 5000)
    assert(long.length == 1000)
    assert(OfflineRetrievalServiceMain.failureText("plain").split("\n").toVector == Vector("plain"))
  }

  // ---------------------------------------------------------------- run(): dry run and no-AWS

  private final class Cap:
    val o = new ByteArrayOutputStream
    val e = new ByteArrayOutputStream
    val out = new PrintStream(o, true, UTF_8)
    val err = new PrintStream(e, true, UTF_8)
    def stderr: String = new String(e.toByteArray, UTF_8)

  private def run(
      env: Env,
      cfg: Either[Vector[ConfigError], ConfigValues],
      args: String*
  ): (Int, Cap) =
    val cap = new Cap
    val code = OfflineRetrievalServiceMain.run(
      args.toSeq,
      cfg,
      Map.empty,
      new ByteArrayInputStream(Array.emptyByteArray),
      cap.out,
      cap.err,
      env.runtime
    )
    (code, cap)

  test("a dry run and a no-AWS session build no client and take no lock, with no credentials") {
    val env = new Env
    val missing = env.dir.resolve("no-such-run").toString
    val noConfig: Either[Vector[ConfigError], ConfigValues] =
      Left(Vector(ConfigError("aws.region", "is required")))
    val dry = run(
      env,
      noConfig,
      "--dry-run",
      "--graph-run-dir",
      missing,
      "--key-index",
      missing,
      "--queries",
      missing,
      "--lock-not-a-flag-ignored-by-rag"
    )
    // rag refuses the unknown argument (3) or the missing inputs (2): either way, before any port
    assert(dry._1 == 3, dry._2.stderr)
    val dry2 = run(
      env,
      noConfig,
      "--dry-run",
      "--graph-run-dir",
      missing,
      "--key-index",
      missing,
      "--queries",
      missing
    )
    assert(dry2._1 == 2, dry2._2.stderr)
    assert(dry2._2.stderr.contains("input problem"), dry2._2.stderr)
    val noAws =
      run(env, noConfig, "--serve", "--no-aws", "--graph-run-dir", missing, "--key-index", missing)
    assert(noAws._1 == 2, noAws._2.stderr)
    assert(env.adapters.built == 0)
    assert(!Files.exists(env.lock), "no lock file was even created")
    assert(!Files.exists(env.ledger))
  }

  test("a live argument error is exit 3 and an unknown own flag is refused before rag") {
    val env = new Env
    val (code, cap) = run(env, config(), "--serve", "--out-dir")
    assert(code == 3, cap.stderr)
    assert(env.adapters.built == 0)
  }

  test("this program builds no object store, DynamoDB, Neptune or Converse client (n2)") {
    // the adapters trait is the only way to a client: it names two clients and no store
    val methods = classOf[OfflineAdapters].getDeclaredMethods.map(_.getName).toSet
    assert(methods == Set("vectors", "embedder", "close"), methods.toString)
    assert(OfflineRetrievalServiceMain.NotUsedOffline == "not-used-offline")
  }
