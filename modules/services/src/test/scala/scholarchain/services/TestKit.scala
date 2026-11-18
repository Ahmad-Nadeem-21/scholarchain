package scholarchain.services

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{ConcurrentHashMap, CountDownLatch}
import java.util.concurrent.atomic.AtomicInteger

import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*

import scholarchain.core.config.{ConfigLoader, DeploymentEnvironment, ServicesConfig}
import scholarchain.core.ids.{CanonicalOrder, Digest}
import scholarchain.core.model.{EmbeddingDistanceMetric, RunScope, YearWindow}
import scholarchain.core.modelcall.{
  DeterministicTextEmbedder,
  EmbeddingModelIdentity,
  LlmModelIdentity,
  LlmPort,
  LlmRequest,
  LlmResponse,
  ModelCallError,
  TokenUsage
}
import scholarchain.rag.graph.GraphSession
import scholarchain.rag.runtime.VectorSession
import scholarchain.services.auth.{
  ApiKeyStore,
  ApiKeys,
  HashedApiKeyVerifier,
  Permission,
  StoredApiKey
}
import scholarchain.services.ops.{AccessEntry, ServiceLog}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{DynamoStore, InMemoryDynamoStore, LedgerLayout}
import scholarchain.storage.neptune.read.*
import scholarchain.storage.s3.{InMemoryObjectStore, RuntimeKeys}
import scholarchain.storage.vectors.{
  DroppedHits,
  EmbeddingTextSource,
  EmbeddingWorkItem,
  VectorQuery,
  VectorQueryPort,
  VectorQueryResult
}

/** Fixtures of the services tests. Everything here is an in-process fake, and it lives in the TEST
  * tree only: services main never names any of it.
  */
object TestKit:
  val RunId: String = "run:v1:" + "a" * 32
  val Snapshot: String = "2024-06-01"
  val W1: YearWindow = YearWindow(2015, 2019)
  val W2: YearWindow = YearWindow(2020, 2024)

  // placeholder values only; none of them is a credential
  val SecretArn = "arn:aws:secretsmanager:xx-test-1:000000000000:secret:sc/api-key-AbCdEf"
  val ReaderArn = "arn:aws:iam::000000000000:role/sc-neptune-reader"
  val NeptuneHost = "graph.example.invalid:8182"

  /** Test API keys. The secret halves are random-looking placeholders made only for these tests. */
  val QuerySecret = "q" * 40
  val OtherSecret = "r" * 40
  val MetricsSecret = "m" * 40
  val ReadOnlySecret = "o" * 40
  val CarolSecret = "c" * 40
  val QueryKey = s"alice~$QuerySecret"
  val OtherKey = s"bob~$OtherSecret"
  val MetricsKey = s"scrape~$MetricsSecret"
  val ReadOnlyKey = s"reader~$ReadOnlySecret"
  val CarolKey = s"carol~$CarolSecret"

  // ---------------------------------------------------------------- configuration

  lazy val reference: String =
    ConfigLoader.readReference().fold(es => sys.error(es.mkString), identity)

  private val deployFile: String =
    s"""config_version: 1
       |aws:
       |  region: xx-test-1
       |  account_id: "000000000000"
       |storage:
       |  curated_bucket: sc-test-curated
       |  artifact_bucket: sc-test-artifacts
       |stores:
       |  neptune_endpoint: $NeptuneHost
       |  dynamodb_table_prefix: sc-test
       |  vector_bucket: sc-test-vectors
       |  neptune_reader_role_arn: $ReaderArn
       |graph:
       |  windows: "2015-2019, 2020-2024"
       |  policy_version: graph-test-v1
       |identity:
       |  policy_version: id-test-v1
       |models:
       |  embedding_model_id: test-embed
       |  embedding_model_version: v1
       |  embedding_dimension: 8
       |  embedding_distance_metric: cosine
       |  synthesis_model_id: test-synthesis-model
       |query:
       |  max_graph_limit: 100
       |  max_vector_limit: 30
       |  max_path_depth: 6
       |services:
       |  api_auth_secret_arn: $SecretArn
       |  snapshot_label: "$Snapshot"
       |""".stripMargin

  def config(env: Map[String, String] = Map.empty): ServicesConfig =
    ServicesConfig.load(env, reference, Some("deploy.yaml" -> deployFile))
      .fold(es => sys.error(es.mkString("\n")), identity)

  val EmbedModel: EmbeddingModelIdentity =
    EmbeddingModelIdentity.of("test-embed", "v1", 8, EmbeddingDistanceMetric.Cosine)
      .fold(p => sys.error(p.mkString), identity)

  val OtherEmbedModel: EmbeddingModelIdentity =
    EmbeddingModelIdentity.of("test-embed", "v2", 8, EmbeddingDistanceMetric.Cosine)
      .fold(p => sys.error(p.mkString), identity)

  def llmModel(id: String): LlmModelIdentity =
    LlmModelIdentity.of(id, "v1").fold(p => sys.error(p.mkString), identity)

  // ---------------------------------------------------------------- keys

  final class FakeKeyStore(var fail: Boolean = false) extends ApiKeyStore:
    private def key(id: String, secret: String, perms: Set[Permission]) =
      StoredApiKey.of(id, ApiKeys.sha256Hex(secret), perms).fold(m => sys.error(m), identity)
    val stored: Vector[StoredApiKey] = Vector(
      key("alice", QuerySecret, Set(Permission.Query, Permission.Read, Permission.Audit)),
      key("bob", OtherSecret, Set(Permission.Query)),
      key("scrape", MetricsSecret, Set(Permission.Metrics)),
      key("reader", ReadOnlySecret, Set(Permission.Read)),
      key("carol", CarolSecret, Set(Permission.Query, Permission.Read, Permission.Audit))
    )
    def keys(): Either[String, Vector[StoredApiKey]] =
      if fail then Left("the secret store is down") else Right(stored)

  // ---------------------------------------------------------------- models

  /** A model whose reply is computed from the request, like a real one reads its prompt. `gate`
    * holds every call until the latch opens; `fail` answers every call with a permanent error.
    */
  final class ScriptedLlm(
      val model: LlmModelIdentity,
      reply: LlmRequest => String,
      var gate: Option[CountDownLatch] = None,
      var fail: Boolean = false,
      var failTransient: Boolean = false
  ) extends LlmPort:
    val calls = new AtomicInteger(0)

    def complete(request: LlmRequest): Either[ModelCallError, LlmResponse] =
      calls.incrementAndGet()
      gate.foreach(_.await())
      if failTransient then Left(ModelCallError.Transient("the model is throttled"))
      else if fail then Left(ModelCallError.Permanent("the model is not available"))
      else
        val text = reply(request)
        Right(LlmResponse(text, model, Some(TokenUsage(10, 10)), truncated = false))

  // ---------------------------------------------------------------- the graph

  def rid(n: Int): String = "scr:v2:" + f"$n%032x"

  /** A researcher with seven coauthors in the first window, for the paging tests. */
  val HubId: Int = 10
  val PagerIds: Vector[Int] = (11 to 17).toVector

  def metrics(
      window: YearWindow,
      p: Long = 5,
      c: Long = 3,
      bridge: Option[Double] = Some(0.25)
  ): WindowMetricsView =
    WindowMetricsView(
      window,
      p,
      c,
      9,
      2.5,
      4,
      6.0,
      "cmp:v1:" + "1" * 32,
      "metrics-test-v1",
      Some("cmty:v1:" + "2" * 32),
      bridge,
      Some("betweenness-test-v1"),
      Some(3),
      40,
      true,
      Some(12),
      2,
      3,
      1,
      1,
      0,
      Vector("scw:v1:" + "a" * 32)
    )

  private def link(a: String, b: String, window: YearWindow, joint: Long): CoauthorLink =
    val key = Digest.fields("test-edge", Seq(a, b, window.key))
    val id = "cae:v1:" + key
    CoauthorLink(
      id,
      window,
      joint,
      window.startYear,
      window.endYear,
      "graph-test-v1",
      Vector("scw:v1:" + key),
      EvidencePointer("coauthor_edges", id)
    )

  private def candidate(n: Int, name: String): NameCandidate =
    NameCandidate(
      rid(n),
      name,
      "LINKED",
      "identity-test-v1",
      2,
      2,
      ResolutionSummary(
        Vector("LINKED"),
        Vector("ACCEPTED"),
        Vector("er-test-v1"),
        0.9,
        0.9
      ),
      BoundedIds(Vector.empty, 0),
      BoundedIds(Vector.empty, 0),
      BoundedIds(Vector.empty, 0)
    )

  /** A small coauthorship graph: Alda Quorvane, Sered Vask and Tamar Quill; one edge Alda-Sered in
    * the first window. It implements the real `GraphReadPort` and answers with fixed data.
    */
  final class FixtureGraph extends GraphReadPort:
    private val people = Vector(
      (1, "Alda Quorvane", Vector(metrics(W1), metrics(W2, p = 8))),
      (2, "Sered Vask", Vector(metrics(W1, c = 9, bridge = Some(0.1)))),
      (3, "Tamar Quill", Vector(metrics(W1, p = 2)))
    ) ++ (HubId +: PagerIds).zipWithIndex.map { (n, i) =>
      (n, if n == HubId then "Hub Person" else s"Pager Number$i", Vector(metrics(W1, p = 1)))
    }
    private val researchers: Map[String, ResearcherView] = people.map { (n, name, ms) =>
      rid(n) -> ResearcherView(rid(n), name, "identity-test-v1", "LINKED", 3L, Vector("dblp"), ms)
    }.toMap
    private val edge: (String, String) =
      CanonicalOrder.pair(rid(1), rid(2)).toOption.get
    private val edgeLink = link(edge._1, edge._2, W1, 1)

    def researcher(q: ResearcherLookup): Either[StorageError, Option[ResearcherView]] =
      Right(researchers.get(q.researcherId).map { v =>
        v.copy(metrics = q.window.fold(v.metrics)(w => v.metrics.filter(_.window == w)))
      })

    private def linksOf(id: String, window: YearWindow): Vector[CoauthorView] =
      if window != W1 then Vector.empty
      else if id == edge._1 || id == edge._2 then
        val other = if id == edge._1 then edge._2 else edge._1
        Vector(CoauthorView(other, researchers(other).displayName, edgeLink))
      else if id == rid(HubId) then
        PagerIds.map { n =>
          val (a, b) = CanonicalOrder.pair(id, rid(n)).toOption.get
          CoauthorView(rid(n), researchers(rid(n)).displayName, link(a, b, window, n.toLong))
        }.sortBy(_.coauthorId)
      else Vector.empty

    def coauthors(q: CoauthorsQuery): Either[StorageError, Vector[CoauthorView]] =
      Right(linksOf(q.researcherId, q.window).take(q.limit))

    /** The real page contract: ordered by coauthor ID, and the opaque cursor is bound to the run,
      * the window and the researcher; a cursor that was altered or issued for another chain is
      * refused.
      */
    override def coauthorsPage(q: CoauthorsPageQuery): Either[StorageError, CoauthorPage] =
      if q.limit < 1 || q.limit > 100 then Left(StorageError.InvalidArgument("limit"))
      else
        val after: Either[StorageError, String] = q.cursor match
          case None => Right("")
          case Some(c) =>
            CoauthorCursor.decode(c).flatMap { f =>
              if f.runId == RunId && f.window == q.window.key && f.researcherId == q.researcherId
              then Right(f.after)
              else Left(StorageError.InvalidArgument("the cursor is for another page chain"))
            }
        after.map { a =>
          val rows = linksOf(q.researcherId, q.window).filter(_.coauthorId > a)
          val page = rows.take(q.limit)
          val next = Option.when(rows.size > q.limit)(
            CoauthorCursor.encode(
              CoauthorCursor.Fields(RunId, q.window.key, q.researcherId, page.last.coauthorId)
            )
          )
          CoauthorPage(page, next)
        }

    def coauthorEdge(q: CoauthorEdgeQuery): Either[StorageError, Option[CoauthorEdgeView]] =
      val (x, y) = CanonicalOrder.pair(q.researcherA, q.researcherB).toOption.get
      Right(Option.when(q.window == W1 && (x, y) == edge)(CoauthorEdgeView(x, y, edgeLink)))

    def neighbourhood(q: NeighbourhoodQuery): Either[StorageError, Vector[NeighbourView]] =
      Left(StorageError.InvalidArgument("not used by the query path"))

    def candidatesByNormalizedName(
        q: MentionsByNormalizedNameQuery
    ): Either[StorageError, NameCandidates] =
      val found = people.collect {
        case (n, name, _) if name.toLowerCase == q.normalizedName => candidate(n, name)
      }
      Right(NameCandidates(q.normalizedName, q.limit, found.take(q.limit), found.size > q.limit))

    def rankByMetric(q: RankByMetricQuery): Either[StorageError, RankedResearchers] =
      Left(StorageError.InvalidArgument("not used by the query path"))

  /** A vector port that holds no vectors: every query is served and finds nothing. */
  final class EmptyVectorPort(runId: String) extends VectorQueryPort:
    def query(q: VectorQuery): Either[StorageError, VectorQueryResult] =
      Right(VectorQueryResult(runId, Vector.empty, DroppedHits(0, 0, 0, 0)))

  /** The one text every fixture hit points at (FIXTURE; the hash in the metadata is its hash). */
  val HitText: String = "FIXTURE summary text of a retrieved document."

  /** A vector port that serves one hit per query, of the queried document type, in the run it is
    * pinned to. The entity is the query's own filter, or a fixed researcher. FIXTURE data.
    */
  final class HitVectorPort(runId: String) extends VectorQueryPort:
    def query(q: VectorQuery): Either[StorageError, VectorQueryResult] =
      val entity = q.entityId.getOrElse(
        if q.documentType == "paper" then "scw:v1:" + "b" * 32 else rid(3)
      )
      val hash = scholarchain.core.ids.ContentHash.of(HitText)
      val chunk = scholarchain.core.ids.ChunkId
        .of(entity, "fixture-source-v1", q.documentType, None, hash)
        .fold(m => sys.error(m), identity)
      val ref = RuntimeKeys
        .from(config().dataPlane, DeploymentEnvironment.Dev, RunScope.Bounded)
        .fold(e => sys.error(e.message), identity)
        .summaryText(chunk)
        .fold(e => sys.error(e.message), identity)
      val meta = scholarchain.storage.vectors.VectorMetadata(
        q.documentType,
        entity,
        q.window.map(_.key),
        runId,
        Snapshot,
        "fixture-source-v1",
        "metrics-test-v1",
        q.model.modelId,
        q.model.modelVersion,
        Vector.empty,
        hash
      )
      Right(
        VectorQueryResult(
          runId,
          Vector(scholarchain.storage.vectors.VectorHit(chunk, 0.25, meta, ref)),
          DroppedHits(0, 0, 0, 0)
        )
      )

  object HitTexts extends EmbeddingTextSource:
    def text(item: EmbeddingWorkItem): Either[StorageError, String] = Right(HitText)

  object NoTexts extends EmbeddingTextSource:
    def text(item: EmbeddingWorkItem): Either[StorageError, String] =
      Left(StorageError.NotFound(item.textRef.uri))

  // ---------------------------------------------------------------- faults

  /** What a fault-injecting port does to a call. Calls are counted per operation name. `failNext`
    * fails the next n calls with a transient error; `failAll` fails every call; `hang` holds every
    * call until the latch opens (a call that never answers).
    */
  trait Faults:
    @volatile var failNext: Int = 0
    @volatile var failAll: Boolean = false
    @volatile var failWith: Option[StorageError] = None

    /** When set, `failNext` and `failAll` apply to these operations only. */
    @volatile var failOnly: Option[Set[String]] = None

    /** The first n calls of the selected operations pass before `failNext` / `failAll` apply. */
    @volatile var passFirst: Int = 0
    @volatile var hang: Option[CountDownLatch] = None
    private val counts = new ConcurrentHashMap[String, AtomicInteger]()

    def calls(op: String): Int = Option(counts.get(op)).fold(0)(_.get)
    def totalCalls: Int = counts.values().asScala.map(_.get).sum

    protected def faulty[A](op: String)(f: => Either[StorageError, A]): Either[StorageError, A] =
      counts.computeIfAbsent(op, _ => new AtomicInteger(0)).incrementAndGet()
      hang.foreach(_.await())
      val fail = synchronized {
        if failOnly.exists(!_.contains(op)) then false
        else if passFirst > 0 then
          passFirst -= 1
          false
        else if failAll then true
        else if failNext > 0 then
          failNext -= 1
          true
        else false
      }
      if fail then Left(StorageError.Transient("injected fault: secret-downstream-detail"))
      else failWith.fold(f)(e => Left(e))

  final class FaultyDynamo(val inner: InMemoryDynamoStore) extends DynamoStore with Faults:
    def limits = inner.limits
    def put(
        table: scholarchain.storage.dynamodb.TableDef,
        item: scholarchain.storage.dynamodb.DynamoItem,
        condition: scholarchain.storage.dynamodb.Condition
    ) =
      faulty("put")(inner.put(table, item, condition))
    def get(
        table: scholarchain.storage.dynamodb.TableDef,
        key: scholarchain.storage.dynamodb.ItemKey
    ) =
      faulty("get")(inner.get(table, key))
    def update(
        table: scholarchain.storage.dynamodb.TableDef,
        key: scholarchain.storage.dynamodb.ItemKey,
        set: Map[String, scholarchain.storage.dynamodb.AttrValue],
        condition: scholarchain.storage.dynamodb.Condition
    ) = faulty("update")(inner.update(table, key, set, condition))
    def query(
        table: scholarchain.storage.dynamodb.TableDef,
        partition: String,
        sort: Option[scholarchain.storage.dynamodb.SortCondition],
        pageSize: Int,
        startAfter: Option[scholarchain.storage.dynamodb.ItemKey]
    ) = faulty("query")(inner.query(table, partition, sort, pageSize, startAfter))

  /** An object store with faults, and the means to tamper with a stored evidence bundle on read. */
  final class FaultyObjects(val inner: InMemoryObjectStore)
      extends scholarchain.storage.s3.ObjectStore
      with Faults:
    @volatile var tamperBundles: Boolean = false
    def limits = inner.limits
    def putIfAbsent(
        ref: scholarchain.storage.s3.ObjectRef,
        bytes: Array[Byte],
        contentType: String,
        userMetadata: Map[String, String]
    ) = faulty("putIfAbsent")(inner.putIfAbsent(ref, bytes, contentType, userMetadata))
    def head(ref: scholarchain.storage.s3.ObjectRef) = faulty("head")(inner.head(ref))
    def get(ref: scholarchain.storage.s3.ObjectRef, maxBytes: Long) =
      faulty("get")(inner.get(ref, maxBytes)).map(_.map { o =>
        if tamperBundles && ref.uri.contains("evidence-bundles") then
          val flipped = o.bytes.clone()
          flipped(flipped.length / 2) = (flipped(flipped.length / 2) ^ 1).toByte
          o.copy(bytes = flipped)
        else o
      })
    def list(bucket: String, prefix: String, continuation: Option[String], pageSize: Int) =
      faulty("list")(inner.list(bucket, prefix, continuation, pageSize))

  final class FaultyGraph(val inner: GraphReadPort) extends GraphReadPort with Faults:
    def researcher(q: ResearcherLookup) = faulty("researcher")(inner.researcher(q))
    def coauthors(q: CoauthorsQuery) = faulty("coauthors")(inner.coauthors(q))
    override def coauthorsPage(q: CoauthorsPageQuery) =
      faulty("coauthorsPage")(inner.coauthorsPage(q))
    def coauthorEdge(q: CoauthorEdgeQuery) = faulty("coauthorEdge")(inner.coauthorEdge(q))
    def neighbourhood(q: NeighbourhoodQuery) = faulty("neighbourhood")(inner.neighbourhood(q))
    def candidatesByNormalizedName(q: MentionsByNormalizedNameQuery) =
      faulty("candidates")(inner.candidatesByNormalizedName(q))
    def rankByMetric(q: RankByMetricQuery) = faulty("rank")(inner.rankByMetric(q))

  /** A clock that only moves when a test moves it. `nanoTime` and `epochMillis` move together. */
  final class ManualClock(startEpochMillis: Long = 1_800_000_000_000L) extends ServiceClock:
    private val millis = new java.util.concurrent.atomic.AtomicLong(startEpochMillis)
    private val realBase = System.nanoTime()
    private val skewNanos = new java.util.concurrent.atomic.AtomicLong(0L)
    def epochMillis(): Long = millis.get()

    /** Real elapsed time plus every advance, so a request deadline still runs out in real time. */
    def nanoTime(): Long = System.nanoTime() - realBase + skewNanos.get()
    def advance(ms: Long): Unit =
      millis.addAndGet(ms)
      skewNanos.addAndGet(ms * 1000000L)

  /** A clock with no real-time component: `nanoTime` and `epochMillis` change only through
    * `advance`, so a unit test of elapsed time (a breaker's open period) is exact whatever the
    * machine does meanwhile. Use [[ManualClock]] where a request deadline must still run out.
    */
  final class PureClock(startEpochMillis: Long = 1_800_000_000_000L) extends ServiceClock:
    private val millis = new java.util.concurrent.atomic.AtomicLong(startEpochMillis)
    private val nanos = new java.util.concurrent.atomic.AtomicLong(0L)
    def epochMillis(): Long = millis.get()
    def nanoTime(): Long = nanos.get()
    def advance(ms: Long): Unit =
      millis.addAndGet(ms)
      nanos.addAndGet(ms * 1000000L)

  /** A clock that never moves, for the example files: session times and stage latencies are exact
    * (every latency is 0 ms) and no request deadline can run out.
    */
  final class FixedEpochClock(epochMs: Long = 1_800_000_000_000L) extends ServiceClock:
    def epochMillis(): Long = epochMs
    def nanoTime(): Long = 0L

  // ---------------------------------------------------------------- prompts and replies

  val CommunityQuestion: String =
    "Compare the communities of Alda Quorvane and Sered Vask between 2015 and 2019."
  val InstitutionQuestion: String = "What do researchers at Quorvane Institute publish?"
  val UnknownNamesQuestion: String = "Compare the communities of Nobody Known and Sered Vask."
  val SecondQuestion: String = "Compare the communities of Sered Vask and Alda Quorvane."

  /** Another question the planner fixture answers with the same plan (a different request body). */
  val VariantQuestion: String = CommunityQuestion + " Thanks."

  def plan(
      ops: Seq[String],
      names: Seq[String] = Seq.empty,
      windows: Seq[(Int, Int)] = Seq.empty
  ): String =
    ujson.write(
      ujson.Obj(
        "schemaVersion" -> "query-planner-output-v2",
        "operations" -> ujson.Arr.from(ops.map(ujson.Str(_))),
        "researcherNames" -> ujson.Arr.from(names.map(ujson.Str(_))),
        "rankingMetric" -> ujson.Null,
        "resultLimit" -> ujson.Null,
        "windows" -> ujson.Arr.from(windows.map((s, e) => ujson.Str(s"$s-$e"))),
        "topics" -> ujson.Arr(),
        "institutions" -> ujson.Arr(),
        "venues" -> ujson.Arr()
      )
    )

  /** The planner: reads the question out of its prompt and answers a fixed plan for each question
    * of these tests.
    */
  def plannerReply(request: LlmRequest): String =
    val p = request.prompt
    if p.contains("Quorvane Institute") then plan(Seq("INSTITUTION_FILTER"))
    else if p.contains("Nobody Known") then
      val names = Seq("Nobody Known", "Sered Vask")
      plan(Seq("COMMUNITY_COMPARISON"), names, Seq((2015, 2019)))
    else
      val names = Seq("Alda Quorvane", "Sered Vask")
      plan(Seq("COMMUNITY_COMPARISON"), names, Seq((2015, 2019)))

  private def graphLines(prompt: String): Vector[ujson.Value] =
    val block =
      prompt.split("<<<GRAPH_EVIDENCE_BEGIN>>>\n")(1).split("\n<<<GRAPH_EVIDENCE_END>>>")(0)
    block.split("\n").toVector.filter(_.startsWith("{")).map(ujson.read(_))

  private def metricId(lines: Vector[ujson.Value], rid: String, start: Int): String =
    lines.find { l =>
      val t = l("text").obj
      t.get("measureGroup").exists(_.str == "collaboration") &&
      t.get("researcherId").exists(_.str == rid) &&
      t.get("window").exists(_.obj("startYear").num.toInt == start)
    }.map(_("evidenceId").str).getOrElse(throw new AssertionError(s"no item for $rid"))

  private def claim(id: String, who: String, value: String): ujson.Obj =
    ujson.Obj(
      "evidenceIds" -> ujson.Arr(id),
      "researcherId" -> who,
      "metric" -> "DISTINCT_COAUTHOR_COUNT",
      "value" -> value,
      "window" -> "2015-2019"
    )

  /** The synthesis model: reads the evidence IDs out of its prompt and states the two distinct
    * coauthor counts, as an honest model would.
    */
  def synthesisReply(request: LlmRequest): String =
    val lines = graphLines(request.prompt)
    ujson.write(
      ujson.Obj(
        "schemaVersion" -> "answer-synthesis-output-v3",
        "metricClaims" -> ujson.Arr(
          claim(metricId(lines, rid(1), 2015), rid(1), "3"),
          claim(metricId(lines, rid(2), 2015), rid(2), "9")
        )
      )
    )

  // ---------------------------------------------------------------- the rig

  /** A recording log: what the service would write, kept for assertions. */
  final class RecordingLog extends ServiceLog:
    val entries: ArrayBuffer[AccessEntry] = ArrayBuffer.empty
    val faults: ArrayBuffer[String] = ArrayBuffer.empty
    def access(entry: AccessEntry): Unit = synchronized { entries += entry }
    def fault(requestId: String, traceId: String, where: String, cause: Throwable): Unit =
      synchronized { faults += s"$requestId $traceId $where ${cause.getClass.getName}" }
    val stageFailures: ArrayBuffer[String] = ArrayBuffer.empty
    def stageWriteFailure(sessionId: String, stage: String, errorClass: String): Unit =
      synchronized { stageFailures += s"$sessionId $stage $errorClass" }
    val queryRefEvents: ArrayBuffer[(String, String, String)] = ArrayBuffer.empty
    def queryRefMissing(sessionId: String, phase: String, kind: String): Unit =
      synchronized { queryRefEvents += ((sessionId, phase, kind)) }

    /** A copy taken under the lock `access` takes: safe to read while the server still appends. */
    def entriesSnapshot: Vector[AccessEntry] = synchronized(entries.toVector)

    /** Poll the locked snapshot until `ready` holds or the timeout passes; returns the last
      * snapshot.
      */
    def awaitEntries(
        ready: Vector[AccessEntry] => Boolean,
        timeoutMillis: Long = 5000L
    ): Vector[AccessEntry] =
      val deadline = System.nanoTime() + timeoutMillis * 1000000L
      var snap = entriesSnapshot
      while !ready(snap) && System.nanoTime() < deadline do
        Thread.sleep(10)
        snap = entriesSnapshot
      snap

    def text: String =
      synchronized(
        (entries.map(_.toString) ++ faults ++ stageFailures ++ queryRefEvents.map(_.toString))
          .mkString("\n")
      )

  /** One complete service over in-process fakes, listening on an ephemeral loopback port. */
  final class Rig(
      env: Map[String, String] = Map.empty,
      graphOpens: Boolean = true,
      vectorModel: EmbeddingModelIdentity = EmbedModel,
      limits: Option[ServiceLimits] = None,
      clock: ServiceClock = ServiceClock.system,
      refreshTimer: Boolean = false,
      evaluation: Boolean = false,
      vectorHits: Boolean = false,
      plannerReplyFn: LlmRequest => String = TestKit.plannerReply
  ):
    val config: ServicesConfig = TestKit.config(
      if evaluation then env + ("SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED" -> "true") else env
    )
    val log = new RecordingLog
    val sleeps = new java.util.concurrent.ConcurrentLinkedQueue[java.lang.Long]()
    val keyStore = new FakeKeyStore
    val plannerLlm = new ScriptedLlm(llmModel("test-planner"), plannerReplyFn)
    val synthLlm = new ScriptedLlm(llmModel("test-synth"), synthesisReply)
    val ledger = new LedgerLayout("sc-test", DeploymentEnvironment.Dev, RunScope.Bounded)
    val keys: RuntimeKeys = RuntimeKeys
      .from(config.dataPlane, DeploymentEnvironment.Dev, RunScope.Bounded)
      .fold(e => throw new AssertionError(e.message), identity)
    val dynamo = new InMemoryDynamoStore(
      ledger.allTables.fold(e => throw new AssertionError(e.message), identity).toSet
    )
    val objects =
      new InMemoryObjectStore(Set("sc-test-raw", "sc-test-curated", "sc-test-artifacts"))

    /** The ports the service sees: the in-memory stores behind fault injectors. */
    val faultyDynamo = new FaultyDynamo(dynamo)
    val faultyObjects = new FaultyObjects(objects)
    val faultyGraph = new FaultyGraph(new FixtureGraph)
    val graphOpenCount = new AtomicInteger(0)
    @volatile var graphUp: Boolean = graphOpens

    /** The run the graph port serves when it is next opened (a test moves it to simulate a load).
      */
    @volatile var graphRunId: String = RunId

    private def graphSession = GraphSession.of(faultyGraph, graphRunId, Vector(W1.key, W2.key))
    private val vectorSession =
      VectorSession(
        if vectorHits then new HitVectorPort(RunId) else new EmptyVectorPort(RunId),
        RunId,
        vectorModel,
        1L
      )

    val ports: ServicePorts = ServicePorts(
      faultyDynamo,
      faultyObjects,
      Snapshot,
      () =>
        graphOpenCount.incrementAndGet()
        if graphUp then Right(graphSession)
        else Left(StorageError.Transient("the graph is down"))
      ,
      () => Right(vectorSession),
      plannerLlm,
      synthLlm,
      new DeterministicTextEmbedder(EmbedModel),
      if vectorHits then HitTexts else NoTexts,
      new HashedApiKeyVerifier(keyStore)
    )
    val composition: ServiceComposition = ServiceComposition
      .build(
        config,
        ports,
        clock = clock,
        log = log,
        limits = limits,
        sleep = ms => { sleeps.add(ms); () }
      )
      .fold(ps => throw new AssertionError(ps.mkString("; ")), identity)
    val server: scholarchain.services.http.RunningServer =
      composition.start("127.0.0.1", 0, refreshTimer)
    val base = s"http://127.0.0.1:${server.port}"

    def close(): Unit = server.close()

  /** The minimal HTTP client of the tests. */
  final case class Reply(status: Int, headers: Map[String, String], body: String):
    def json: ujson.Value = ujson.read(body)
    def header(name: String): Option[String] = headers.get(name.toLowerCase)

  object Http:
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

    def send(
        base: String,
        method: String,
        path: String,
        headers: Map[String, String] = Map.empty,
        body: Option[Array[Byte]] = None,
        bodyStream: Option[() => java.io.InputStream] = None
    ): Reply =
      val b = HttpRequest.newBuilder(URI.create(base + path))
      val publisher = (body, bodyStream) match
        case (Some(bytes), _) => HttpRequest.BodyPublishers.ofByteArray(bytes)
        case (_, Some(s)) => HttpRequest.BodyPublishers.ofInputStream(() => s())
        case _ => HttpRequest.BodyPublishers.noBody()
      b.method(method, publisher)
      headers.foreach((k, v) => b.header(k, v))
      val r = client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray())
      val hs = r.headers().map().asScala.map((k, v) => k.toLowerCase -> v.asScala.mkString(", "))
      Reply(r.statusCode(), hs.toMap, new String(r.body(), UTF_8))

    def post(
        rig: Rig,
        question: String,
        key: String,
        auth: String = QueryKey,
        extra: Map[String, String] = Map.empty
    ): Reply =
      postRaw(
        rig,
        ujson.write(ujson.Obj("question" -> question)).getBytes(UTF_8),
        key,
        auth,
        extra
      )

    def postRaw(
        rig: Rig,
        bytes: Array[Byte],
        key: String,
        auth: String = QueryKey,
        extra: Map[String, String] = Map.empty
    ): Reply =
      send(
        rig.base,
        "POST",
        "/v1/query",
        Map(
          "Authorization" -> s"Bearer $auth",
          "Content-Type" -> "application/json",
          "Idempotency-Key" -> key
        ) ++ extra,
        Some(bytes)
      )

  /** Request helpers for the read routes. */
  object Calls:
    def get(
        rig: Rig,
        path: String,
        auth: String = QueryKey,
        extra: Map[String, String] = Map.empty
    ): Reply =
      Http.send(rig.base, "GET", path, Map("Authorization" -> s"Bearer $auth") ++ extra)

    def postAsync(rig: Rig, question: String, key: String, auth: String = QueryKey): Reply =
      Http.postRaw(
        rig,
        ujson.write(ujson.Obj("question" -> question, "mode" -> "async")).getBytes(UTF_8),
        key,
        auth
      )

    /** Polls the job until its status is one of `until` (or fails after `seconds`). */
    def awaitJob(
        rig: Rig,
        jobId: String,
        until: Set[String],
        auth: String = QueryKey,
        seconds: Int = 10
    ): Reply =
      val deadline = System.nanoTime() + seconds * 1_000_000_000L
      var last = get(rig, s"/v1/jobs/$jobId", auth)
      while !until.contains(
          Try(last.json("status").str).getOrElse("")
        ) && System.nanoTime() < deadline
      do
        Thread.sleep(25)
        last = get(rig, s"/v1/jobs/$jobId", auth)
      last

  private object Try:
    def apply[A](f: => A): Option[A] = scala.util.Try(f).toOption

  /** An object store whose writes throw, to model a fault the ports did not type. */
  final class ThrowingObjectStore(inner: scholarchain.storage.s3.ObjectStore)
      extends scholarchain.storage.s3.ObjectStore:
    def limits: scholarchain.storage.s3.ObjectStoreLimits = inner.limits
    def putIfAbsent(
        ref: scholarchain.storage.s3.ObjectRef,
        bytes: Array[Byte],
        contentType: String,
        userMetadata: Map[String, String]
    ): Either[StorageError, scholarchain.storage.s3.PutOutcome] =
      throw new IllegalStateException("boom-secret")
    def head(ref: scholarchain.storage.s3.ObjectRef) = inner.head(ref)
    def get(ref: scholarchain.storage.s3.ObjectRef, maxBytes: Long) = inner.get(ref, maxBytes)
    def list(bucket: String, prefix: String, continuation: Option[String], pageSize: Int) =
      inner.list(bucket, prefix, continuation, pageSize)
