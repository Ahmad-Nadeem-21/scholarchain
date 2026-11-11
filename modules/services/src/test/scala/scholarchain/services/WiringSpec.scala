package scholarchain.services

import java.io.{ByteArrayOutputStream, PrintStream}
import java.net.ServerSocket
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicInteger

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{
  AwsSettings,
  ConfigError,
  ModelSettings,
  RuntimeBounds,
  ServicesConfig
}
import scholarchain.core.modelcall.{
  DeterministicTextEmbedder,
  EmbeddingModelIdentity,
  LlmPort,
  LlmModelIdentity,
  ModelCallLimits,
  TextEmbedder
}
import scholarchain.rag.runtime.PortChange
import scholarchain.services.auth.{ApiKeys, CachedApiKeyStore, KeySecretReader}
import scholarchain.services.resilience.{GuardedPorts, Resilience, RetryOwner}
import scholarchain.services.wiring.{
  AdapterFactories,
  AwsAdapterFactories,
  AwsWiring,
  VectorReaders,
  Wired
}
import scholarchain.storage.StorageError
import scholarchain.storage.aws.{RetryingObjectStore, SecretSource, SecretValue}
import scholarchain.storage.dynamodb.{
  DynamoStore,
  InMemoryDynamoStore,
  ItemKey,
  LedgerLayout,
  RetryingDynamoStore
}
import scholarchain.storage.neptune.{GraphEndpoint, ReadOnlyGraphConnection, RunPointer}
import scholarchain.storage.neptune.read.{
  GraphQueryExecutor,
  GraphTemplate,
  RenderedQuery,
  ResearcherLookup
}
import scholarchain.storage.s3.{InMemoryObjectStore, ObjectRef, ObjectStore}
import scholarchain.storage.vectors.{
  InMemoryVectorIndexAdmin,
  InMemoryVectorQueryExecutor,
  InMemoryVectorStore,
  ReadOnlyVectorConnection,
  VectorLayout
}

/** The production wiring (`AwsWiring`), the composition `Main.launch` builds from it, the API key
  * store over a secret, and the retry layering. Everything runs over in-process doubles through the
  * [[AdapterFactories]] seam: no network, no AWS call, no credential. The doubles live here, in the
  * TEST tree.
  */
class WiringSpec extends AnyFunSuite:
  import TestKit.*

  private val RunA = "run:v1:" + "a" * 32
  private val RunB = "run:v1:" + "b" * 32

  private val AuthSecret = "s" * 40
  private val AuthKey = s"scrape~$AuthSecret"

  private def keyJson(id: String, secret: String, perms: String*): String =
    val quoted = perms.map(p => "\"" + p + "\"").mkString(",")
    s"""{"keyId":"$id","sha256":"${ApiKeys.sha256Hex(secret)}","permissions":[$quoted]}"""

  private val GoodSecret: String = s"""{"keys":[${keyJson("scrape", AuthSecret, "metrics")}]}"""

  // ---------------------------------------------------------------- doubles

  /** A graph that answers the scope and run-pointer reads and counts its data queries. */
  private final class ScriptedGraph(val connection: ReadOnlyGraphConnection, upAtStart: Boolean)
      extends GraphQueryExecutor:
    @volatile var run: String = RunA
    @volatile var up: Boolean = upAtStart
    @volatile var failData: Boolean = false
    val dataCalls = new AtomicInteger(0)

    def execute(query: RenderedQuery): Either[StorageError, Vector[ujson.Value]] =
      if query.template == GraphTemplate.RecordedScope then
        Right(Vector(ujson.Obj("environment" -> "dev", "runScope" -> "bounded")))
      else if query.template == GraphTemplate.CurrentRun then
        if !up then Left(StorageError.Transient("the graph is down"))
        else
          val p = RunPointer
            .of(run, Vector(W1.key, W2.key), 1L, "token-abcdefgh")
            .fold(e => throw new AssertionError(e.message), identity)
          Right(
            Vector(
              ujson.Obj(
                "runId" -> p.runId,
                "windowsJson" -> p.windowsJson,
                "generation" -> ujson.Num(p.generation.toDouble),
                "loadToken" -> p.loadToken
              )
            )
          )
      else
        dataCalls.incrementAndGet()
        if failData then Left(StorageError.Transient("the graph is throttling"))
        else Right(Vector.empty)

  private final class ScriptedSecret(@volatile var result: Either[StorageError, Array[Byte]])
      extends SecretSource:
    val reads = new AtomicInteger(0)
    def read(): Either[StorageError, SecretValue] =
      reads.incrementAndGet()
      result.map(SecretValue.of)

  /** Factories over doubles. Every raw store is the one the test inspects. */
  private final class Doubles(val config: ServicesConfig) extends AdapterFactories:
    private val ledger = LedgerLayout
      .checked("sc-test", config.environment, config.runScope)
      .fold(e => throw new AssertionError(e.message), identity)
    val dynamoStore = new FaultyDynamo(
      new InMemoryDynamoStore(
        ledger.allTables.fold(e => throw new AssertionError(e.message), identity).toSet
      )
    )
    val objectStore = new FaultyObjects(
      new InMemoryObjectStore(Set("sc-test-curated", "sc-test-artifacts"))
    )
    var graphExec: Option[ScriptedGraph] = None
    var graphUpAtStart = true
    val secret = new ScriptedSecret(Right(GoodSecret.getBytes(UTF_8)))
    val closed = new AtomicInteger(0)
    val attemptTimeouts = scala.collection.mutable.ArrayBuffer.empty[Int]
    var dynamoProblem: Option[Vector[String]] = None
    var embedderModel: Option[EmbeddingModelIdentity] = None
    var vectorConnections = 0
    var graphConnections = 0

    def dynamo(aws: AwsSettings, attemptTimeoutMs: Int): Either[Vector[String], DynamoStore] =
      attemptTimeouts += attemptTimeoutMs
      dynamoProblem.toLeft(dynamoStore)

    def objects(aws: AwsSettings, attemptTimeoutMs: Int): Either[Vector[String], ObjectStore] =
      Right(objectStore)

    def graph(
        aws: AwsSettings,
        connection: ReadOnlyGraphConnection,
        attemptTimeoutMs: Int
    ): Either[Vector[String], GraphQueryExecutor] =
      graphConnections += 1
      val g = new ScriptedGraph(connection, graphUpAtStart)
      graphExec = Some(g)
      Right(g)

    def vectors(
        aws: AwsSettings,
        connection: ReadOnlyVectorConnection,
        attemptTimeoutMs: Int
    ): Either[Vector[String], VectorReaders] =
      vectorConnections += 1
      val layout = VectorLayout
        .checked("sc-test-vectors", config.environment, config.runScope)
        .fold(e => throw new AssertionError(e.message), identity)
      val store = new InMemoryVectorStore(layout.allIndexes.toSet, config.embedding.dimension)
      Right(
        VectorReaders(
          new InMemoryVectorQueryExecutor(store, connection, config.embedding.distanceMetric),
          new InMemoryVectorIndexAdmin(Set("sc-test-vectors"))
        )
      )

    def llm(
        aws: AwsSettings,
        settings: ModelSettings,
        runtime: RuntimeBounds,
        limits: ModelCallLimits
    ): Either[Vector[String], LlmPort] =
      Right(new ScriptedLlm(llmModel(settings.synthesisModelId), _ => "{}"))

    def embedder(
        aws: AwsSettings,
        model: EmbeddingModelIdentity,
        callTimeoutMs: Int
    ): Either[Vector[String], TextEmbedder] =
      Right(new DeterministicTextEmbedder(embedderModel.getOrElse(model)))

    def secrets(
        aws: AwsSettings,
        secretArn: String,
        attemptTimeoutMs: Int
    ): Either[Vector[String], SecretSource] = Right(secret)

    def close(): Unit = closed.incrementAndGet()

  private def wired(d: Doubles, snapshot: String = Snapshot): Wired =
    AwsWiring.build(d.config, d, snapshot, sleep = _ => ()).fold(
      p => throw new AssertionError(p.mkString("; ")),
      identity
    )

  private def captureErr[A](body: => A): (A, String) =
    val saved = System.err
    val buffer = new ByteArrayOutputStream()
    System.setErr(new PrintStream(buffer, true, "UTF-8"))
    try
      val result = body
      (result, buffer.toString("UTF-8"))
    finally System.setErr(saved)

  private def launch(d: Doubles, port: Option[Int] = Some(0)) =
    Main.launch(
      Right(d.config),
      () => d,
      portOverride = port,
      host = "127.0.0.1",
      refreshTimer = false,
      sleep = _ => ()
    )

  private def withServer(d: Doubles)(body: String => Unit): Unit =
    val server = launch(d).fold(c => throw new AssertionError(s"exit $c"), identity)
    try body(s"http://127.0.0.1:${server.port}")
    finally server.close()

  // ---------------------------------------------------------------- the ports

  test("the wiring builds every port from the factories, each store wrapped once for retries") {
    val d = new Doubles(config())
    val w = wired(d)
    assert(w.ports.snapshot == Snapshot)
    assert(w.ports.dynamo.isInstanceOf[RetryingDynamoStore])
    assert(w.ports.objects.isInstanceOf[RetryingObjectStore])
    // one planner/synthesis model, named by configuration, and the configured embedding model
    assert(w.ports.synthesisLlm.model.modelId == "test-synthesis-model")
    assert(w.ports.plannerLlm eq w.ports.synthesisLlm)
    assert(w.ports.embedder.model == EmbedModel)
    // one client per kind; the graph and vector connections are read-only types by construction
    assert(d.graphConnections == 1 && d.vectorConnections == 1)
    assert(d.graphExec.get.connection.endpoint == GraphEndpoint.parse(NeptuneHost).toOption.get)
  }

  test("the wiring makes no call to a store, the graph or the secret while building") {
    val d = new Doubles(config())
    wired(d)
    assert(d.dynamoStore.totalCalls == 0 && d.objectStore.totalCalls == 0)
    assert(d.graphExec.get.dataCalls.get == 0)
    assert(d.secret.reads.get == 0, "the secret is read on first use, not at start-up")
  }

  test("a factory problem stops the wiring and releases the clients") {
    val d = new Doubles(config())
    d.dynamoProblem = Some(Vector("aws.region is missing"))
    val r = AwsWiring.build(d.config, d, Snapshot, sleep = _ => ())
    assert(r.left.toOption.contains(Vector("aws.region is missing")))
    assert(d.closed.get == 1)
  }

  test("a setting the layouts refuse is reported by key name only") {
    val d = new Doubles(config())
    val bad = d.config.copy(neptuneEndpoint = "Not A Host!")
    val r = AwsWiring.build(bad, d, Snapshot, sleep = _ => ())
    assert(r.left.toOption.contains(Vector("stores.neptune_endpoint is not a valid endpoint")))
    assert(d.closed.get == 1)
  }

  // ---------------------------------------------------------------- retry layering

  test("the per-attempt timeout is the call timeout shared out over the attempts") {
    val c = config()
    assert(AwsWiring.callTimeoutMs(c) == 30000)
    assert(c.services.retryMaxAttempts == 3)
    assert(AwsWiring.attemptTimeoutMs(c) == 10000)
    val d = new Doubles(c)
    wired(d)
    assert(d.attemptTimeouts.toVector == Vector(10000))
    val tight = config(
      Map(
        "SCHOLARCHAIN_SERVICES_REQUEST_TIMEOUT_MS" -> "300",
        "SCHOLARCHAIN_SERVICES_SYNC_WAIT_MS" -> "100"
      )
    )
    assert(AwsWiring.attemptTimeoutMs(tight) == 100, "never below the adapters' minimum")
  }

  private def guarded(w: Wired, c: ServicesConfig, owner: RetryOwner) =
    val r = new Resilience(c.services, 30000L, ServiceClock.system, _ => (), owner)
    (GuardedPorts.wrap(w.ports, r), r)

  private def noRetries(downstream: String): String =
    s"""scholarchain_downstream_retries_total{downstream="$downstream"} 0"""

  test(
    "worst case wire attempts of one call: the configured attempts, never a product (DynamoDB)"
  ) {
    val c = config()
    val d = new Doubles(c)
    val w = wired(d)
    val table = LedgerLayout.checked("sc-test", c.environment, c.runScope).toOption.get
      .runLedgerTable.toOption.get
    d.dynamoStore.failAll = true
    val (ports, r) = guarded(w, c, RetryOwner.Ports)
    assert(ports.dynamo.get(table, ItemKey("p", Some("s"))).isLeft)
    assert(d.dynamoStore.calls("get") == AwsWiring.worstCaseAttempts(c))
    assert(d.dynamoStore.calls("get") == 3)
    assert(r.render().contains(noRetries("dynamo")), "the services layer did not retry")
  }

  test("worst case wire attempts of one call: the configured attempts, never a product (S3)") {
    val c = config()
    val d = new Doubles(c)
    val w = wired(d)
    d.objectStore.failAll = true
    val (ports, r) = guarded(w, c, RetryOwner.Ports)
    assert(ports.objects.get(ObjectRef("sc-test-curated", "k"), 100L).isLeft)
    assert(d.objectStore.calls("get") == 3)
    assert(r.render().contains(noRetries("objects")))
  }

  test("worst case wire attempts of one call: the configured attempts, never a product (graph)") {
    val c = config()
    val d = new Doubles(c)
    val w = wired(d)
    val (ports, r) = guarded(w, c, RetryOwner.Ports)
    val session = ports.openGraph().fold(e => throw new AssertionError(e.message), identity)
    d.graphExec.get.failData = true
    assert(session.port.researcher(ResearcherLookup(rid(1))).isLeft)
    assert(d.graphExec.get.dataCalls.get == 3)
    assert(r.render().contains(noRetries("graph")))
  }

  test("the pin has teeth: two retry layers would make 3 x 3 graph attempts") {
    val c = config()
    val d = new Doubles(c)
    val w = wired(d)
    val (ports, _) = guarded(w, c, RetryOwner.Services)
    val session = ports.openGraph().fold(e => throw new AssertionError(e.message), identity)
    d.graphExec.get.failData = true
    assert(session.port.researcher(ResearcherLookup(rid(1))).isLeft)
    assert(d.graphExec.get.dataCalls.get == 9)
  }

  test("opening the vector port reads the pointer through one retry layer, not two") {
    val c = config()
    val d = new Doubles(c)
    val w = wired(d)
    d.dynamoStore.failAll = true
    d.dynamoStore.failOnly = Some(Set("get"))
    val (ports, r) = guarded(w, c, RetryOwner.Ports)
    assert(ports.openVector().isLeft)
    assert(d.dynamoStore.calls("get") == 3, "the pointer read is retried by the port's open only")
    assert(r.render().contains(noRetries("vector")))
  }

  test("the attempt count follows the configured retry_max_attempts") {
    val c = config(Map("SCHOLARCHAIN_SERVICES_RETRY_MAX_ATTEMPTS" -> "5"))
    val d = new Doubles(c)
    val w = wired(d)
    d.objectStore.failAll = true
    assert(w.ports.objects.get(ObjectRef("sc-test-curated", "k"), 100L).isLeft)
    assert(d.objectStore.calls("get") == 5 && AwsWiring.worstCaseAttempts(c) == 5)
  }

  // ---------------------------------------------------------------- reopen after a load

  test("a reopen after a load serves the new run: the refresher swaps the graph port") {
    val d = new Doubles(config())
    val w = wired(d)
    val comp = ServiceComposition
      .build(d.config, w.ports, sleep = _ => (), retryOwner = RetryOwner.Ports)
      .fold(p => throw new AssertionError(p.mkString("; ")), identity)
    try
      assert(comp.openPorts().graph == PortChange.Opened(RunA))
      d.graphExec.get.run = RunB
      assert(comp.openPorts().graph == PortChange.Swapped(RunA, RunB))
      assert(comp.refresher.current().toOption.get.runId == RunB)
    finally comp.resilience.close()
  }

  // ---------------------------------------------------------------- Main

  test("Main no longer refuses: with a complete configuration it starts and serves liveness") {
    val d = new Doubles(config())
    withServer(d)(base => assert(Http.send(base, "GET", "/healthz").status == 200))
    assert(d.closed.get == 1, "closing the server releases the adapter clients")
  }

  test("readiness reflects the real ports: the vector port cannot open on an empty ledger") {
    val d = new Doubles(config())
    withServer(d) { base =>
      val r = Http.send(base, "GET", "/readyz")
      assert(r.status == 503, r.body)
      assert(r.json("notReadyCodes").arr.map(_.str).toVector == Vector("VECTOR_PORT_NOT_OPEN"))
      assert(Http.send(base, "GET", "/healthz").status == 200, "alive while not ready")
    }
  }

  test("readiness names the graph when the graph is down at start, and the process still starts") {
    val d = new Doubles(config())
    d.graphUpAtStart = false
    withServer(d) { base =>
      val r = Http.send(base, "GET", "/readyz")
      assert(r.status == 503)
      assert(r.json("notReadyCodes").arr.map(_.str).toVector.contains("GRAPH_PORT_NOT_OPEN"))
      assert(!r.body.contains(NeptuneHost) && !r.body.contains(SecretArn))
    }
  }

  test("authentication runs over the secret: a stored key is accepted, others are not") {
    val d = new Doubles(config())
    withServer(d) { base =>
      def metrics(token: String) =
        Http.send(base, "GET", "/metrics", Map("Authorization" -> s"Bearer $token")).status
      assert(metrics(AuthKey) == 200)
      assert(metrics(s"scrape~${"t" * 40}") == 401, "wrong secret half")
      assert(metrics(s"nobody~$AuthSecret") == 401, "unknown key ID")
      assert(Http.send(base, "GET", "/metrics").status == 401)
      // the key holds the metrics permission only
      val q = Http.send(base, "GET", "/v1/jobs/none", Map("Authorization" -> s"Bearer $AuthKey"))
      assert(q.status == 403, q.body)
      assert(d.secret.reads.get == 1, "the key set is cached between requests")
    }
  }

  test("an unreadable secret fails closed with 503 and is not read again at once") {
    val d = new Doubles(config())
    d.secret.result = Left(StorageError.Transient("the secret store is throttling"))
    withServer(d) { base =>
      def call() = Http.send(base, "GET", "/metrics", Map("Authorization" -> s"Bearer $AuthKey"))
      val first = call()
      assert(first.status == 503, first.body)
      assert(!first.body.contains("throttling") && !first.body.contains(AuthSecret))
      assert(d.secret.reads.get == 3, "the secret source retries its own transient reads, once")
      call()
      assert(d.secret.reads.get == 3, "the failure is held for a moment, not re-read")
    }
  }

  test("a configuration error exits 2 naming keys only, and builds nothing") {
    val built = new AtomicInteger(0)
    val d = new Doubles(config())
    val (code, err) = captureErr(
      Main.launch(
        Left(Vector(ConfigError("services.http_port", s"bad $NeptuneHost"))),
        () =>
          built.incrementAndGet()
          d
      )
    )
    assert(code == Left(Main.ExitConfig))
    assert(err.contains("services.http_port") && !err.contains(NeptuneHost))
    assert(built.get == 0)
  }

  test(
    "the served snapshot comes from services.snapshot_label; a malformed one exits 2 value-free"
  ) {
    val d = new Doubles(config())
    assert(Main.snapshotFrom(d.config) == Right(Snapshot))
    assert(Main.snapshotFrom(
      config(Map("SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL" -> "snap-a+snap-b"))
    ) == Right("snap-a+snap-b"))
    assert(d.config.services.snapshotLabel == Snapshot)
    val missing = ConfigError("services.snapshot_label", "is required")
    val (c1, e1) = captureErr(Main.launch(Left(Vector(missing)), () => d))
    assert(c1 == Left(Main.ExitConfig) && e1.contains("services.snapshot_label"))
    val bad = d.config.copy(services = d.config.services.copy(snapshotLabel = "bad label!"))
    assert(Main.snapshotFrom(bad) == Left("services.snapshot_label is not valid"))
    val (code, err) = captureErr(Main.launch(Right(bad), () => d))
    assert(code == Left(Main.ExitConfig))
    assert(!err.contains("bad label"))
  }

  test("no services main source reads the environment directly") {
    val root = java.nio.file.Paths.get("modules/services/src/main")
    val base =
      if java.nio.file.Files.isDirectory(root) then root else java.nio.file.Paths.get("src/main")
    val files = java.nio.file.Files.walk(base)
    val offenders =
      try
        scala.jdk.CollectionConverters.IteratorHasAsScala(files.iterator()).asScala
          .filter(_.toString.endsWith(".scala"))
          .filter { p =>
            val t = new String(java.nio.file.Files.readAllBytes(p), UTF_8)
            t.contains("sys." + "env") || t.contains("System." + "getenv")
          }
          .toList
      finally files.close()
    assert(offenders.isEmpty, offenders.mkString(", "))
  }

  test("adapters that cannot be built exit 3, and nothing leaks into the message") {
    val d = new Doubles(config())
    d.dynamoProblem = Some(Vector("aws.region is missing"))
    val (code, err) = captureErr(launch(d))
    assert(code.left.toOption.contains(Main.ExitNoAdapters))
    assert(err.contains("aws.region is missing"))
    assert(!err.contains(NeptuneHost) && !err.contains(SecretArn))
    assert(d.closed.get == 1)
  }

  test("a composition the configuration refuses exits 2 and releases the clients") {
    val d = new Doubles(config())
    d.embedderModel = Some(OtherEmbedModel)
    val (code, err) = captureErr(launch(d))
    assert(code.left.toOption.contains(Main.ExitConfig))
    assert(err.contains("could not be composed (1 problem(s))"))
    assert(err.contains("the embedder's model is not the configured embedding model"), err)
    assert(!err.contains(NeptuneHost) && !err.contains(SecretArn))
    assert(d.closed.get == 1)
  }

  test("the model version token is the model ID with unsafe characters replaced") {
    assert(
      AwsWiring.modelVersionToken("us.amazon.nova-2-lite-v1:0") ==
        Right("us.amazon.nova-2-lite-v1-0")
    )
    assert(AwsWiring.modelVersionToken(":bad").isLeft)
    assert(AwsWiring.modelVersionToken("").isLeft)
    assert(AwsWiring.modelVersionToken("a" * 65).isLeft)
  }

  test("the real Bedrock and Titan model IDs compose; the raw model ID as version does not") {
    val limits = ModelCallLimits.of(50, 30, 40, 100).toOption.get
    val settings = ModelSettings("amazon.titan-embed-text-v2:0", "us.amazon.nova-2-lite-v1:0")
    val d = new Doubles(config())
    val base = wired(d).ports
    // the production factory builds the real Bedrock port (client creation makes no call)
    val factories = new AwsAdapterFactories
    try
      val real = factories.llm(d.config.aws, settings, d.config.runtime, limits)
      val fixed = real.toOption.getOrElse(throw new AssertionError(real.left.toOption.toString))
      assert(fixed.model.modelId == "us.amazon.nova-2-lite-v1:0")
      assert(fixed.model.modelVersion == "us.amazon.nova-2-lite-v1-0")
      val composed = ServiceComposition.build(
        d.config,
        base.copy(plannerLlm = fixed, synthesisLlm = fixed),
        sleep = _ => ()
      )
      assert(composed.isRight, composed.left.toOption.map(_.mkString("; ")).getOrElse(""))
      // the former behaviour: the version was the raw ID, which holds a colon
      val raw =
        LlmModelIdentity
          .of("us.amazon.nova-2-lite-v1:0", "us.amazon.nova-2-lite-v1:0")
          .toOption
          .get
      val rawPort = new ScriptedLlm(raw, _ => "{}")
      val refused = ServiceComposition.build(
        d.config,
        base.copy(plannerLlm = rawPort, synthesisLlm = rawPort),
        sleep = _ => ()
      )
      assert(refused.isLeft)
    finally factories.close()
  }

  test("composition problem text is one line and masks configured names") {
    val out = Main.redacted("bad bucket my-bucket\nnext\tline", Vector("my-bucket", ""))
    assert(out == "bad bucket <configured> next line")
    assert(Main.redacted("x" * 500, Vector.empty).length == 300)
  }

  test("a listener that cannot bind exits 4 and releases the clients") {
    val d = new Doubles(config())
    val taken = new ServerSocket(0)
    try
      val (code, err) = captureErr(launch(d, port = Some(taken.getLocalPort)))
      assert(code.left.toOption.contains(Main.ExitStartup), err)
      assert(d.closed.get == 1)
    finally taken.close()
  }

  test("the result-only entry keeps its exit codes") {
    val (a, _) = captureErr(Main.run(Left(Vector(ConfigError("services.http_port", "bad")))))
    val (b, _) = captureErr(Main.run(Right(())))
    assert(a == Main.ExitConfig && b == Main.ExitNoAdapters)
  }

  // ---------------------------------------------------------------- the API key store

  private final class ScriptedReader(@volatile var next: Either[String, Array[Byte]])
      extends KeySecretReader:
    val reads = new AtomicInteger(0)
    @volatile var lastBytes: Option[Array[Byte]] = None
    def read(): Either[String, Array[Byte]] =
      reads.incrementAndGet()
      val r = next.map(_.clone())
      lastBytes = r.toOption
      r

  private def store(r: ScriptedReader, clock: PureClock, ttl: Long = 1000, hold: Long = 200) =
    new CachedApiKeyStore(r, ttl, hold, clock)

  test("the key store reuses a good key set for the TTL and then reads again") {
    val clock = new PureClock()
    val r = new ScriptedReader(Right(GoodSecret.getBytes(UTF_8)))
    val s = store(r, clock)
    assert(s.keys().toOption.get.map(_.keyId) == Vector("scrape"))
    assert(s.keys().isRight && r.reads.get == 1)
    clock.advance(999)
    assert(s.keys().isRight && r.reads.get == 1)
    clock.advance(2)
    assert(s.keys().isRight && r.reads.get == 2)
  }

  test("the key store zeroes the secret bytes after parsing") {
    val clock = new PureClock()
    val r = new ScriptedReader(Right(GoodSecret.getBytes(UTF_8)))
    store(r, clock).keys()
    assert(r.lastBytes.get.forall(_ == 0.toByte))
  }

  test("a failed read is held briefly, then tried again, and a failure drops the old keys") {
    val clock = new PureClock()
    val r = new ScriptedReader(Right(GoodSecret.getBytes(UTF_8)))
    val s = store(r, clock)
    assert(s.keys().isRight)
    clock.advance(1001)
    r.next = Left("down: s3cr3t-detail")
    assert(s.keys() == Left(CachedApiKeyStore.Unreadable), "no stale key set past the TTL")
    assert(r.reads.get == 2)
    clock.advance(199)
    assert(s.keys() == Left(CachedApiKeyStore.Unreadable) && r.reads.get == 2)
    clock.advance(2)
    r.next = Right(GoodSecret.getBytes(UTF_8))
    assert(s.keys().isRight && r.reads.get == 3)
  }

  test("a thrown fault is a fixed Unreadable, not an exception") {
    val clock = new PureClock()
    val boom = new KeySecretReader:
      def read(): Either[String, Array[Byte]] = throw new IllegalStateException("s3cr3t-detail")
    assert(new CachedApiKeyStore(boom, 1000, 0, clock).keys() == Left(CachedApiKeyStore.Unreadable))
  }

  test("a malformed secret is refused whole, with a fixed text") {
    val h = ApiKeys.sha256Hex("x" * 40)
    def parse(s: String) = CachedApiKeyStore.parse(s.getBytes(UTF_8))
    def entry(id: String, hash: String, perms: String) =
      s"""{"keyId":"$id","sha256":"$hash","permissions":$perms}"""
    def keys(es: String*) = es.mkString("""{"keys":[""", ",", "]}")
    assert(parse(keys(entry("a", h, """["query"]"""))).isRight)
    val bad = Vector(
      "not json",
      "[]",
      """{"keys":[]}""",
      """{"keys":{}}""",
      keys(entry("a", "zz", """["query"]""")),
      keys(entry("a", h, """["root"]""")),
      keys(entry("a", h, "[]")),
      keys(s"""{"keyId":"a","sha256":"$h"}"""),
      keys(entry("bad id", h, """["query"]""")),
      keys(entry("a", h, """["query"]"""), entry("a", h, """["read"]""")),
      keys(entry("a", h, """["query"]"""), entry("b", "zz", """["read"]"""))
    )
    bad.foreach { s =>
      val r = parse(s)
      assert(r == Left(CachedApiKeyStore.Malformed), s)
      assert(!r.left.toOption.get.contains(h))
    }
    def many(from: Int, to: Int) =
      keys((from to to).map(i => entry(s"k$i", h, """["query"]"""))*)
    assert(parse(many(0, CachedApiKeyStore.MaxKeys)) == Left(CachedApiKeyStore.Malformed))
    assert(parse(many(1, CachedApiKeyStore.MaxKeys)).toOption.get.size == CachedApiKeyStore.MaxKeys)
  }
