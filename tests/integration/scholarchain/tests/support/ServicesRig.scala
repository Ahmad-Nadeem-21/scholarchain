package scholarchain.tests.support

import java.util.concurrent.{ConcurrentHashMap, CountDownLatch}
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}

import scala.jdk.CollectionConverters.*

import scholarchain.core.config.{ConfigLoader, DeploymentEnvironment, ServicesConfig}
import scholarchain.core.model.{EmbeddingDistanceMetric, RunScope}
import scholarchain.core.modelcall.{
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
import scholarchain.services.{ServiceClock, ServiceComposition, ServicePorts}
import scholarchain.services.auth.{
  ApiKeyStore,
  ApiKeys,
  HashedApiKeyVerifier,
  Permission,
  StoredApiKey
}
import scholarchain.services.http.RunningServer
import scholarchain.services.ops.Slf4jServiceLog
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{
  AttrValue,
  Condition,
  DynamoItem,
  DynamoStore,
  InMemoryDynamoStore,
  ItemKey,
  LedgerLayout,
  SortCondition,
  TableDef
}
import scholarchain.storage.neptune.read.*
import scholarchain.storage.s3.{InMemoryObjectStore, ObjectRef, ObjectStore, RuntimeKeys}

/** Fault injection shared by the store wrappers. Calls are counted per operation. `failNext` fails
  * the next n calls with a transient error, `failAll` fails every call, `hang` holds each call
  * until its latch opens. The error text carries a marker that no response or log may repeat.
  *
  * Per-operation faults (T2): `failOnly` restricts `failNext` and `failAll` to the calls whose
  * operation name (`put`, `update`, `get`, ...) or one of whose tags is in the set. The dynamo
  * wrapper tags an `update` by what it writes (`update:stage`, `update:stage:<STAGE>`,
  * `update:plan`, `update:answer`, `update:failure`) and a `put` by its table (`put@<table>`); the
  * tags are counted like operations. `applyThenReport` makes an injected fault land first: the call
  * is applied to the inner store and the caller is told Transient anyway (a lost acknowledgement).
  * `injected` counts the faults actually injected, so a test can show that its fault was hit.
  */
trait SvcFaults:
  @volatile var failNext: Int = 0
  @volatile var failAll: Boolean = false
  @volatile var failOnly: Option[Set[String]] = None
  @volatile var applyThenReport: Boolean = false
  @volatile var hang: Option[CountDownLatch] = None
  private val counts = new ConcurrentHashMap[String, AtomicInteger]()
  private val injectedCount = new AtomicInteger(0)

  /** Diagnostic trace of refused writes (T-D5): one entry per store write that did not apply. */
  val refusals = new java.util.concurrent.ConcurrentLinkedQueue[SvcRefusal]()

  def calls(op: String): Int = Option(counts.get(op)).fold(0)(_.get)
  def totalCalls: Int = counts.values().asScala.map(_.get).sum
  def injected: Int = injectedCount.get

  /** Switches every injected fault off (counters stay). */
  def clearFaults(): Unit =
    synchronized {
      failNext = 0
      failAll = false
      failOnly = None
      applyThenReport = false
    }

  protected def faulty[A](op: String, tags: Seq[String] = Nil)(
      f: => Either[StorageError, A]
  ): Either[StorageError, A] =
    (op +: tags).foreach(t =>
      counts.computeIfAbsent(t, _ => new AtomicInteger(0)).incrementAndGet()
    )
    hang.foreach(_.await())
    val fail = synchronized {
      if failOnly.exists(only => !(only.contains(op) || tags.exists(only.contains))) then false
      else if failAll then true
      else if failNext > 0 then
        failNext -= 1
        true
      else false
    }
    if fail then
      injectedCount.incrementAndGet()
      if applyThenReport then f: Unit
      Left(StorageError.Transient(SvcFaults.Marker))
    else f

object SvcFaults:
  /** Text a leaking error mapper would copy into a response or a log. */
  val Marker = "injected-downstream-detail-q7x"

/** A store write that was refused (condition failed or an error), with both contents. */
final case class SvcRefusal(
    store: String,
    op: String,
    table: String,
    key: String,
    outcome: String,
    attempted: Map[String, String],
    existing: Map[String, String]
)

final class SvcFaultyDynamo(val inner: InMemoryDynamoStore) extends DynamoStore with SvcFaults:
  def limits = inner.limits
  private def flat(i: DynamoItem): Map[String, String] =
    i.attributes.map((k, v) => k -> v.toString)
  def put(table: TableDef, item: DynamoItem, condition: Condition) =
    val refTag =
      if item.str("sk").contains(SvcFaultyDynamo.QueryRefSort) then
        Seq(SvcFaultyDynamo.QueryRefPutTag)
      else Nil
    val r = faulty("put", Seq(s"put@${table.name}") ++ refTag)(inner.put(table, item, condition))
    val k = s"${table.schema.partitionKey}=${item.str(table.schema.partitionKey).getOrElse("?")}" +
      table.schema.sortKey.fold("")(s => s" $s=${item.str(s).getOrElse("?")}")
    r match
      case Right(scholarchain.storage.dynamodb.WriteResult.ConditionFailed(ex)) =>
        refusals.add(
          SvcRefusal(
            "dynamo",
            "put",
            table.name,
            k,
            "ConditionFailed",
            flat(item),
            ex.map(flat).getOrElse(Map.empty)
          )
        )
      case Left(e) =>
        refusals.add(SvcRefusal("dynamo", "put", table.name, k, e.toString, flat(item), Map.empty))
      case _ => ()
    r
  def get(table: TableDef, key: ItemKey) = faulty("get")(inner.get(table, key))
  def update(table: TableDef, key: ItemKey, set: Map[String, AttrValue], condition: Condition) =
    val r =
      faulty("update", SvcFaultyDynamo.updateTags(set))(inner.update(table, key, set, condition))
    val k = s"${key.partition} ${key.sort.getOrElse("")}"
    r match
      case Right(scholarchain.storage.dynamodb.WriteResult.ConditionFailed(ex)) =>
        refusals.add(
          SvcRefusal(
            "dynamo",
            "update",
            table.name,
            k,
            "ConditionFailed",
            set.map((a, v) => a -> v.toString),
            ex.map(flat).getOrElse(Map.empty)
          )
        )
      case Left(e) =>
        refusals.add(
          SvcRefusal(
            "dynamo",
            "update",
            table.name,
            k,
            e.toString,
            set.map((a, v) => a -> v.toString),
            Map.empty
          )
        )
      case _ => ()
    r
  def query(
      table: TableDef,
      partition: String,
      sort: Option[SortCondition],
      pageSize: Int,
      startAfter: Option[ItemKey]
  ) = faulty("query")(inner.query(table, partition, sort, pageSize, startAfter))

object SvcFaultyDynamo:
  /** Sort key of the query-ID lookup item (`QueryRef.Sort`), and the `failOnly` tag of a put of it.
    */
  val QueryRefSort: String = "query-ref#v1"
  val QueryRefPutTag: String = "put:queryRef"

  /** What a session update writes, as tags: a stage report, the plan, the answer or a failure. */
  def updateTags(set: Map[String, AttrValue]): Seq[String] =
    val b = Seq.newBuilder[String]
    set.get("stage").foreach {
      case AttrValue.S(stage) =>
        b += "update:stage"
        b += s"update:stage:$stage"
      case _ => b += "update:stage"
    }
    if set.contains("planHash") then b += "update:plan"
    if set.contains("answerHash") then b += "update:answer"
    if set.contains("failureCode") then b += "update:failure"
    b.result()

final class SvcFaultyObjects(val inner: InMemoryObjectStore) extends ObjectStore with SvcFaults:
  @volatile var tamperBundles: Boolean = false
  def limits = inner.limits
  def putIfAbsent(
      ref: ObjectRef,
      bytes: Array[Byte],
      contentType: String,
      userMetadata: Map[String, String]
  ) =
    val r = faulty("putIfAbsent")(inner.putIfAbsent(ref, bytes, contentType, userMetadata))
    r match
      case Left(e) =>
        val ex = inner.get(ref, Long.MaxValue).toOption.flatten
        refusals.add(
          SvcRefusal(
            "object",
            "putIfAbsent",
            ref.bucket,
            ref.key,
            e.toString,
            Map("body" -> new String(bytes, "UTF-8")),
            ex.map(o => Map("body" -> o.text)).getOrElse(Map.empty)
          )
        )
      case _ => ()
    r
  def head(ref: ObjectRef) = faulty("head")(inner.head(ref))
  def get(ref: ObjectRef, maxBytes: Long) =
    faulty("get")(inner.get(ref, maxBytes)).map(_.map { o =>
      if tamperBundles && ref.uri.contains("evidence-bundles") then
        val flipped = o.bytes.clone()
        flipped(flipped.length / 2) = (flipped(flipped.length / 2) ^ 1).toByte
        o.copy(bytes = flipped)
      else o
    })
  def list(bucket: String, prefix: String, continuation: Option[String], pageSize: Int) =
    faulty("list")(inner.list(bucket, prefix, continuation, pageSize))

final class SvcFaultyGraph(@volatile var inner: GraphReadPort) extends GraphReadPort with SvcFaults:
  def researcher(q: ResearcherLookup) = faulty("researcher")(inner.researcher(q))
  def coauthors(q: CoauthorsQuery) = faulty("coauthors")(inner.coauthors(q))
  override def coauthorsPage(q: CoauthorsPageQuery) =
    faulty("coauthorsPage")(inner.coauthorsPage(q))
  def coauthorEdge(q: CoauthorEdgeQuery) = faulty("coauthorEdge")(inner.coauthorEdge(q))
  def neighbourhood(q: NeighbourhoodQuery) = faulty("neighbourhood")(inner.neighbourhood(q))
  def candidatesByNormalizedName(q: MentionsByNormalizedNameQuery) =
    faulty("candidates")(inner.candidatesByNormalizedName(q))
  def rankByMetric(q: RankByMetricQuery) = faulty("rank")(inner.rankByMetric(q))

/** A clock that moves only when a test moves it; `nanoTime` also keeps real elapsed time, so a
  * request deadline still runs out in real time.
  */
final class SvcClock(startEpochMillis: Long = 1_800_000_000_000L) extends ServiceClock:
  private val millis = new AtomicLong(startEpochMillis)
  private val realBase = System.nanoTime()
  private val skewNanos = new AtomicLong(0L)
  def epochMillis(): Long = millis.get()
  def nanoTime(): Long = System.nanoTime() - realBase + skewNanos.get()
  def advance(ms: Long): Unit =
    millis.addAndGet(ms)
    skewNanos.addAndGet(ms * 1_000_000L)

/** The API keys of the tests. The secret halves are placeholders made only for these tests. */
object SvcKeys:
  val AliceSecret = "a" * 40
  val BobSecret = "b" * 40
  val ScrapeSecret = "s" * 40
  val ReaderSecret = "r" * 40
  val CarolSecret = "c" * 40

  /** query + read + audit */
  val Alice = s"alice~$AliceSecret"

  /** query only */
  val Bob = s"bob~$BobSecret"

  /** metrics only */
  val Scrape = s"scrape~$ScrapeSecret"

  /** read only */
  val Reader = s"reader~$ReaderSecret"

  /** query + read + audit, a second full principal */
  val Carol = s"carol~$CarolSecret"

  final class Store(@volatile var fail: Boolean = false) extends ApiKeyStore:
    private def key(id: String, secret: String, perms: Set[Permission]) =
      StoredApiKey.of(id, ApiKeys.sha256Hex(secret), perms).fold(m => sys.error(m), identity)
    private val stored = Vector(
      key("alice", AliceSecret, Set(Permission.Query, Permission.Read, Permission.Audit)),
      key("bob", BobSecret, Set(Permission.Query)),
      key("scrape", ScrapeSecret, Set(Permission.Metrics)),
      key("reader", ReaderSecret, Set(Permission.Read)),
      key("carol", CarolSecret, Set(Permission.Query, Permission.Read, Permission.Audit))
    )
    def keys(): Either[String, Vector[StoredApiKey]] =
      if fail then Left("the secret store is down") else Right(stored)

/** A model whose reply is computed from the request, as a real one reads its prompt. `gate` holds
  * every call until the latch opens; `fail` answers every call with a permanent error.
  */
final class ScriptedModel(
    val model: LlmModelIdentity,
    reply: LlmRequest => String
) extends LlmPort:
  val calls = new AtomicInteger(0)
  @volatile var gate: Option[CountDownLatch] = None
  @volatile var fail: Boolean = false

  /** When set, every call throws with this message (an untyped fault). */
  @volatile var boom: Option[String] = None
  val prompts = new java.util.concurrent.ConcurrentLinkedQueue[String]()

  def complete(request: LlmRequest): Either[ModelCallError, LlmResponse] =
    calls.incrementAndGet()
    prompts.add(request.prompt)
    gate.foreach(_.await())
    boom.foreach(m => throw new IllegalStateException(m))
    if fail then Left(ModelCallError.Permanent("the model is not available"))
    else Right(LlmResponse(reply(request), model, Some(TokenUsage(10, 10)), truncated = false))

/** The questions of the services tests and the scripted planner and synthesis replies. The planner
  * reads the question out of its prompt, so each question below gets its own plan; a question with
  * `[[a|b]]` plans exactly the names `a` and `b` (so a hostile name reaches the resolver).
  */
object SvcQuestions:
  val Ok = "Compare the communities of Alice Arden and Bruno Brandt between 2020 and 2021."
  val Variant = Ok + " Thanks."
  val Unsupported = "Which researchers at Institute Zorblax collaborate the most?"
  val UnknownName =
    "Compare the communities of Nobody Known and Bruno Brandt between 2020 and 2021."

  /** Two researchers' different operations in one question: the flat plan cannot say it (D-07). */
  val Mixed: String =
    "Who are the direct coauthors of Alice Arden between 2020 and 2021, and is there a path " +
      "between Alice Arden and Gus Gale?"

  def named(names: String*): String =
    s"Compare the communities of [[${names.mkString("|")}]] between 2020 and 2021."

  private val Marker = """\[\[(.*?)\]\]""".r

  private def plan(
      ops: Seq[String],
      names: Seq[String] = Seq.empty,
      windows: Seq[(Int, Int)] = Seq.empty,
      institutions: Seq[String] = Seq.empty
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
        "institutions" -> ujson.Arr.from(institutions.map(ujson.Str(_))),
        "venues" -> ujson.Arr()
      )
    )

  def plannerReply(request: LlmRequest): String =
    val p = request.prompt
    val w = Seq((2020, 2021))
    if p.contains(Mixed) then
      plan(Seq("DIRECT_COAUTHORS", "SHORTEST_PATH"), Seq("Alice Arden", "Gus Gale"), w)
    else
      Marker.findFirstMatchIn(p) match
        case Some(m) =>
          plan(Seq("COMMUNITY_COMPARISON"), m.group(1).split("\\|", -1).toSeq, w)
        case None =>
          if p.contains("Institute Zorblax") then
            plan(Seq("INSTITUTION_FILTER"), institutions = Seq("Institute Zorblax"))
          else if p.contains("Nobody Known") then
            plan(Seq("COMMUNITY_COMPARISON"), Seq("Nobody Known", "Bruno Brandt"), w)
          else plan(Seq("COMMUNITY_COMPARISON"), Seq("Alice Arden", "Bruno Brandt"), w)

  private def graphLines(prompt: String): Vector[ujson.Value] =
    val block =
      prompt.split("<<<GRAPH_EVIDENCE_BEGIN>>>\n")(1).split("\n<<<GRAPH_EVIDENCE_END>>>")(0)
    block.split("\n").toVector.filter(_.startsWith("{")).map(ujson.read(_))

  /** One answer-synthesis-output-v3 metric claim (the `metricClaims` array): a closed record, a
    * single researcher ID, the window as the string "YYYY-YYYY".
    */
  private def claim(id: String, who: String, value: String, window: ujson.Value): ujson.Obj =
    ujson.Obj(
      "evidenceIds" -> ujson.Arr(id),
      "researcherId" -> who,
      "metric" -> "DISTINCT_COAUTHOR_COUNT",
      "value" -> value,
      "window" -> s"${window("startYear").num.toInt}-${window("endYear").num.toInt}"
    )

  /** An honest model: it states the distinct coauthor count that each cited collaboration item
    * itself holds, and nothing else.
    */
  def synthesisReply(request: LlmRequest): String =
    val claims = graphLines(request.prompt).flatMap { l =>
      val t = l("text").obj
      if t.get("measureGroup").exists(_.str == "collaboration") then
        Some(
          claim(
            l("evidenceId").str,
            t("researcherId").str,
            t("distinctCoauthorCount").num.toLong.toString,
            t("window")
          )
        )
      else None
    }
    // v3 needs at least one claim; an honest model with nothing to state says so with a limitation
    val body =
      if claims.nonEmpty then ujson.Obj("metricClaims" -> ujson.Arr.from(claims))
      else
        ujson.Obj(
          "limitationClaims" -> ujson.Arr(ujson.Obj("limitationCode" -> "EVIDENCE_INCOMPLETE"))
        )
    body("schemaVersion") = "answer-synthesis-output-v3"
    ujson.write(body)

/** One complete `ServiceComposition` listening on loopback, over the Phase 9 fixtures: the real
  * Spark-built graph behind the real read port (in-memory executor), the real vector query port,
  * in-memory DynamoDB and ordinary S3 behind fault injectors, and scripted models. Everything is
  * reached through the public API of storage, rag, core and services; nothing from the services
  * test tree is used.
  */
final class ServicesRig(
    env: Map[String, String] = Map.empty,
    clock: ServiceClock = ServiceClock.system,
    vectorModel: Option[EmbeddingModelIdentity] = None,
    sleepMs: Long => Unit = _ => (),
    shareStoreWith: Option[ServicesRig] = None
):
  LogCapture.install()
  val config: ServicesConfig = ServicesRig.config(env)
  val keyStore = new SvcKeys.Store
  val plannerLlm = new ScriptedModel(ServicesRig.model("t1-planner"), SvcQuestions.plannerReply)
  val synthLlm = new ScriptedModel(ServicesRig.model("t1-synth"), SvcQuestions.synthesisReply)
  val ledger = new LedgerLayout("sc-test", DeploymentEnvironment.Dev, RunScope.Bounded)
  val keys: RuntimeKeys = RuntimeKeys
    .from(config.dataPlane, DeploymentEnvironment.Dev, RunScope.Bounded)
    .fold(e => throw new AssertionError(e.message), identity)
  // `shareStoreWith`: a second service instance over the same stores (as two tasks share them)
  val dynamo: InMemoryDynamoStore = shareStoreWith.fold(
    new InMemoryDynamoStore(
      ledger.allTables.fold(e => throw new AssertionError(e.message), identity).toSet
    )
  )(_.dynamo)
  val objects: InMemoryObjectStore = shareStoreWith.fold(
    new InMemoryObjectStore(Set("sc-test-raw", "sc-test-curated", "sc-test-artifacts"))
  )(_.objects)
  val faultyDynamo = new SvcFaultyDynamo(dynamo)

  /** The `failOnly` tag of a put into the evidence-bundle table (the bundle write point). */
  def bundleTableTag: String =
    "put@" + ledger.evidenceBundleTable.fold(e => throw new AssertionError(e.message), _.name)
  val faultyObjects = new SvcFaultyObjects(objects)

  /** The executor under the graph port: it keeps every rendered query it received. */
  val graphExecutor = Phase9Graph.executor()
  private val realPort0 = Phase9Graph.port(graphExecutor)
  val faultyGraph = new SvcFaultyGraph(realPort0)
  val graphOpens = new AtomicInteger(0)
  @volatile var graphUp: Boolean = true
  val dep = Phase9Vectors.standard
  @volatile var served: EmbeddingModelIdentity = vectorModel.getOrElse(Phase9Vectors.model)

  /** The pointer generation the vector port reports; a new served model comes with a new one. */
  @volatile var vectorGeneration: Long = dep.session.generation

  /** Serves `model` from the next reopen, as a reload of another run would: a new generation. */
  def serve(model: EmbeddingModelIdentity): Unit =
    served = model
    vectorGeneration += 1

  private def graphSession(): Either[StorageError, GraphSession] =
    graphOpens.incrementAndGet()
    if !graphUp then Left(StorageError.Transient(SvcFaults.Marker))
    else
      val real = Phase9Graph.port(graphExecutor)
      faultyGraph.inner = real
      Right(
        GraphSession(
          faultyGraph,
          real.pointer.runId,
          real.pointer.windows,
          real.pointer.generation,
          () => real.retries
        )
      )

  val ports: ServicePorts = ServicePorts(
    faultyDynamo,
    faultyObjects,
    Phase9Graph.runContext.snapshot,
    () => graphSession(),
    () => Right(dep.session.copy(model = served, generation = vectorGeneration)),
    plannerLlm,
    synthLlm,
    dep.embedder,
    dep.texts,
    new HashedApiKeyVerifier(keyStore)
  )

  val composition: ServiceComposition = ServiceComposition
    .build(config, ports, clock = clock, log = Slf4jServiceLog, sleep = sleepMs)
    .fold(ps => throw new AssertionError(ps.mkString("; ")), identity)
  val server: RunningServer = composition.start("127.0.0.1", 0, refreshTimer = false)
  val base = s"http://127.0.0.1:${server.port}"

  /** Reopens both ports now (as the refresh timer would). */
  def reopen(): Unit =
    composition.openPorts()
    ()

  def close(): Unit = server.close()

  // ---- helpers over the public API

  def post(
      question: String,
      key: String,
      token: String = SvcKeys.Alice,
      mode: Option[String] = None
  ) =
    Api.post(base, question, key, token, mode)

  def get(path: String, token: String = SvcKeys.Alice, extra: Map[String, String] = Map.empty) =
    Api.get(base, path, Some(token), extra)

  /** Every graph query the executor has been asked (monotone; the port-open reads are included). */
  def graphCalls: Int = graphExecutor.callCount

  /** The queries received after the first `calls` executor calls, port-open reads aside. */
  def graphQueriesSince(calls: Int): Vector[RenderedQuery] =
    graphExecutor.received.slice(calls, Int.MaxValue).filterNot { q =>
      val id = q.template.id
      id == GraphTemplate.RecordedScope.id || id == GraphTemplate.CurrentRun.id
    }

  /** Graph queries (by template) the executor received, excluding the two port-open reads. */
  def graphQueries: Vector[RenderedQuery] =
    graphExecutor.received.filterNot { q =>
      val id = q.template.id
      id == GraphTemplate.RecordedScope.id || id == GraphTemplate.CurrentRun.id
    }

object ServicesRig:
  val EmbedModelId = "p9-embed-model"

  /** The served snapshot-set label of the rig (`services.snapshot_label`; 2 labels, ascending). */
  val SnapshotLabel = "snap-a+snap-b"

  def model(id: String): LlmModelIdentity =
    LlmModelIdentity.of(id, "v1").fold(p => sys.error(p.mkString), identity)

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
       |  neptune_endpoint: graph.example.invalid:8182
       |  dynamodb_table_prefix: sc-test
       |  vector_bucket: sc-test-vectors
       |  neptune_reader_role_arn: arn:aws:iam::000000000000:role/sc-neptune-reader
       |graph:
       |  windows: "${Phase9Graph.W1.key}, ${Phase9Graph.W2.key}"
       |  policy_version: graph-test-v1
       |identity:
       |  policy_version: id-test-v1
       |models:
       |  embedding_model_id: $EmbedModelId
       |  embedding_model_version: v1
       |  embedding_dimension: 8
       |  embedding_distance_metric: cosine
       |  synthesis_model_id: test-synthesis-model
       |query:
       |  max_graph_limit: 100
       |  max_vector_limit: 30
       |  max_path_depth: 6
       |services:
       |  api_auth_secret_arn: arn:aws:secretsmanager:xx-test-1:000000000000:secret:sc/api-key-AbCdEf
       |  snapshot_label: ${ServicesRig.SnapshotLabel}
       |""".stripMargin

  def config(env: Map[String, String] = Map.empty): ServicesConfig =
    ServicesConfig
      .load(env, reference, Some("deploy.yaml" -> deployFile))
      .fold(es => sys.error(es.mkString("\n")), identity)

  /** A different embedding model than the served run's (same shape, another version). */
  val OtherEmbedModel: EmbeddingModelIdentity =
    EmbeddingModelIdentity
      .of(EmbedModelId, "v2", 8, EmbeddingDistanceMetric.Cosine)
      .fold(p => sys.error(p.mkString), identity)

  def svc(key: String, value: Any): (String, String) =
    s"SCHOLARCHAIN_SERVICES_$key" -> value.toString
end ServicesRig
