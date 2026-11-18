package scholarchain.services

import scholarchain.core.config.ServicesConfig
import scholarchain.core.modelcall.{EmbeddingModelIdentity, LlmPort, TextEmbedder}
import scholarchain.rag.answer.AnswerSynthesisAgent
import scholarchain.rag.embedding.PinnedQueryEmbedder
import scholarchain.rag.evidence.EvidenceBuilderAgent
import scholarchain.rag.graph.GraphSession
import scholarchain.rag.pipeline.{
  ObjectStoreAnswerArchive,
  PipelineClock,
  PipelineStores,
  QueryPipeline,
  QueryRefWarning,
  RuntimeLimits
}
import scholarchain.rag.plan.QueryPlannerAgent
import scholarchain.rag.prompt.PromptLibrary
import scholarchain.rag.retrieval.SemanticRetriever
import scholarchain.rag.runtime.{PortRefresher, RefreshOutcome, RuntimeHealth, VectorSession}
import scholarchain.rag.semantic.{SemanticContextAgent, SemanticContextBounds}
import scholarchain.services.auth.ApiKeyVerifier
import scholarchain.rag.evaluation.{EvaluationBounds, RetrievalEvaluator}
import scholarchain.services.evaluation.{EvaluationRoute, EvaluationService}
import scholarchain.services.evidence.EvidenceRoute
import scholarchain.services.explain.{ExplainRoute, ExplainService}
import scholarchain.services.graph.{
  GraphApiBounds,
  GraphNeighborsRoute,
  GraphNodeRoute,
  GraphReader
}
import scholarchain.services.http.{ApiServer, Route, RunningServer}
import scholarchain.services.ops.{
  HealthzRoute,
  Metrics,
  MetricsRoute,
  Readiness,
  ReadyzRoute,
  ServiceLog,
  Slf4jServiceLog
}
import scholarchain.services.query.{
  AnswerReader,
  BoundedJobRunner,
  JobBoard,
  JobJudge,
  JobResultRoute,
  JobStatusRoute,
  JobsService,
  QueryRoute,
  QueryService,
  StaleBound
}
import scholarchain.services.read.StoreReads
import scholarchain.services.resilience.{GuardedPorts, PortRefreshScheduler, Resilience, RetryOwner}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{DynamoStore, LedgerLayout}
import scholarchain.storage.s3.{ObjectStore, RuntimeKeys}
import scholarchain.storage.vectors.EmbeddingTextSource

/** Everything the services reach through a port. Production code builds this from real adapters
  * (the Nov 12-14 step); a test builds it from in-process fakes in the services TEST tree. Nothing
  * in `services` main names an implementation: only these traits and storage's layout values.
  *
  * @param snapshot
  *   the snapshot label recorded in provenance; the adapter step reads it from the served run
  * @param openGraph
  *   reopens the graph read port (usually over storage's `ExecutorGraphReadPort`)
  * @param openVector
  *   reopens the vector read port
  * @param embedder
  *   embeds the question; its model must be the configured embedding model
  * @param texts
  *   reads the summary text a vector hit points at
  * @param apiKeys
  *   the authentication port (`HashedApiKeyVerifier` over a Secrets Manager store in production)
  */
final case class ServicePorts(
    dynamo: DynamoStore,
    objects: ObjectStore,
    snapshot: String,
    openGraph: () => Either[StorageError, GraphSession],
    openVector: () => Either[StorageError, VectorSession],
    plannerLlm: LlmPort,
    synthesisLlm: LlmPort,
    embedder: TextEmbedder,
    texts: EmbeddingTextSource,
    apiKeys: ApiKeyVerifier
)

/** The services, built from ports and configuration. It is the one place that knows how the parts
  * connect; routes see only application services.
  *
  * Dependency graph (arrows point at what is used):
  * {{{
  * ApiServer -> Route[] -> QueryService -> QueryPipeline (rag) -> storage ports
  *           -> ApiKeyVerifier (port)                         -> PortRefresher -> open functions (ports)
  *           -> Metrics, ServiceLog
  * Readiness -> RuntimeHealth (written by PortRefresher and QueryPipeline), PromptLibrary
  * }}}
  *
  * Contract section 6 on `/metrics`: the route shares the one listener (port 8080) with the API. A
  * second listener would need a second port, which the approved contract does not have, so
  * `/metrics` is protected by a bearer key with the `metrics` permission, and infrastructure should
  * keep the path off the public load-balancer rule (the VPC-only requirement). Either layer alone
  * is not what the contract asks for; together they are.
  *
  * Resilience. `build` wraps every port in [[GuardedPorts]] (timeout, bounded retry of reads, one
  * circuit breaker per downstream) before anything uses it, so production wiring and tests get the
  * same behaviour. The scheduler drives `refresher.tick`; graph and vector errors reach
  * `refresher.noteError` through the guarded ports.
  */
final class ServiceComposition private (
    val config: ServicesConfig,
    val routes: Vector[Route],
    val health: RuntimeHealth,
    val refresher: PortRefresher,
    val runner: BoundedJobRunner,
    val metrics: Metrics,
    val readiness: Readiness,
    val resilience: Resilience,
    val scheduler: PortRefreshScheduler,
    val board: JobBoard,
    server: ApiServer,
    clock: ServiceClock
):
  /** Opens (or reopens) both read ports now. The refresher records the result in `health`; a
    * failure leaves the service alive and not ready.
    */
  def openPorts(): RefreshOutcome = refresher.refreshNow(clock.epochMillis())

  /** Opens the ports, then starts listening and (unless `refreshTimer` is false) the refresh timer.
    * Closing the result stops the listener, the timer, the runner and the call pool.
    */
  def start(host: String, port: Int, refreshTimer: Boolean = true): RunningServer =
    openPorts()
    val running = server.start(host, port)
    if refreshTimer then scheduler.start()
    new RunningServer(
      running.port,
      () =>
        scheduler.stop()
        running.close()
        runner.close()
        resilience.close()
    )

object ServiceComposition:
  private val QueryRefPhases = Set("begin", "recordAnswer", "recordFailure")

  /** The hook for a query reference storage could not confirm: one counter step and one log event.
    * Only the session ID, the phase and the kind leave this method. The warning's free text (the
    * store's reason) is read for its kind and dropped. An unknown phase is logged as `unknown`.
    */
  private[services] def queryRefHook(metrics: Metrics, log: ServiceLog): QueryRefWarning => Unit =
    w =>
      val kind =
        if w.warning.startsWith("query reference not written (transient)") then
          Metrics.KindTransient
        else Metrics.KindIntegrity
      val phase = if QueryRefPhases.contains(w.phase) then w.phase else "unknown"
      metrics.queryRefMissing(kind)
      log.queryRefMissing(w.sessionId, phase, kind)

  def build(
      config: ServicesConfig,
      rawPorts: ServicePorts,
      clock: ServiceClock = ServiceClock.system,
      ids: IdSource = IdSource.secure,
      log: ServiceLog = Slf4jServiceLog,
      limits: Option[ServiceLimits] = None,
      sleep: Long => Unit = ms => Thread.sleep(ms),
      retryOwner: RetryOwner = RetryOwner.Services
  ): Either[Vector[String], ServiceComposition] =
    val svc = config.services
    val serviceLimits = limits.getOrElse(ServiceLimits.of(config))
    // One downstream call may take as long as one runtime stage, and never longer than a request.
    val callTimeoutMs =
      math.min(config.runtime.stageTimeoutMs.toLong, svc.requestTimeoutMs.toLong)
    val resilience = new Resilience(svc, callTimeoutMs, clock, sleep, retryOwner)
    val ports = GuardedPorts.wrap(rawPorts, resilience)
    for
      ledger <- LedgerLayout
        .checked(config.dataPlane.dynamodbTablePrefix, config.environment, config.runScope)
        .left
        .map(e => Vector(e.message))
      keys <- RuntimeKeys
        .from(config.dataPlane, config.environment, config.runScope)
        .left
        .map(e => Vector(e.message))
      runtimeLimits <- RuntimeLimits.of(config.runtime, config.queryBounds, config.graph.maxWindows)
      configured <- EmbeddingModelIdentity.fromSettings(config.embedding)
      _ <- Either.cond(
        ports.embedder.model == configured,
        (),
        Vector("the embedder's model is not the configured embedding model")
      )
      library <- PromptLibrary.loadFromClasspath()
      planner <- QueryPlannerAgent.create(
        ports.plannerLlm,
        library,
        runtimeLimits,
        clock.nanoTime
      )
      synthesis <- AnswerSynthesisAgent.create(
        ports.synthesisLlm,
        library,
        runtimeLimits,
        clock.nanoTime
      )
      semanticBounds <- SemanticContextBounds.fromRag(config.rag)
      pinned <- PinnedQueryEmbedder.of(ports.embedder, configured).left.map(e => Vector(e.message))
      evalBounds <- EvaluationBounds.fromLimits(runtimeLimits).flatMap { b =>
        // the evaluation never outlasts one request
        EvaluationBounds.of(b.maxK, math.min(b.deadlineMs, svc.requestTimeoutMs.toLong))
      }
      health = new RuntimeHealth()
      refresher <- PortRefresher
        .of(
          ports.openGraph,
          ports.openVector,
          configured,
          health,
          svc.portRefreshIntervalMs.toLong,
          svc.staleRefreshMinGapMs.toLong
        )
        .left
        .map(Vector(_))
    yield
      val semantic = new SemanticContextAgent(
        SemanticRetriever.over(pinned, refresher.vectorPorts, ports.texts, semanticBounds),
        runtimeLimits,
        clock.nanoTime
      )
      val metrics = new Metrics()
      val builder = new EvidenceBuilderAgent(runtimeLimits, config.rag)
      val pipeline = new QueryPipeline(
        planner,
        synthesis,
        refresher,
        semantic,
        builder,
        runtimeLimits,
        PipelineStores(ports.dynamo, ports.objects, ledger, keys),
        new ObjectStoreAnswerArchive(ports.objects, keys),
        ports.snapshot,
        PipelineClock(() => clock.epochSeconds(), clock.nanoTime),
        health,
        onStageWriteFailure = f =>
          metrics.stageWriteFailed()
          log.stageWriteFailure(f.sessionId, f.stage.wire, f.error.getClass.getSimpleName)
        ,
        onQueryRefWarning = queryRefHook(metrics, log)
      )
      resilience.onStorageError(refresher.noteError)
      val scheduler = new PortRefreshScheduler(
        refresher,
        clock,
        svc.portRefreshIntervalMs.toLong,
        svc.staleRefreshMinGapMs.toLong,
        log
      )
      val runner = new BoundedJobRunner(svc.asyncWorkers, svc.asyncQueueCapacity)
      metrics.addSource(() => resilience.render())
      val readiness = new Readiness(
        Vector(
          Readiness.ports(health),
          Readiness.graphBreaker(resilience),
          Readiness.prompts(
            library,
            Vector(QueryPlannerAgent.PromptId, AnswerSynthesisAgent.PromptId)
          )
        )
      )
      val board = new JobBoard(svc.asyncWorkers + svc.asyncQueueCapacity)
      val judge = new JobJudge(board, StaleBound.of(config), clock)
      val answers = new AnswerReader(ports.objects)
      val queryService = new QueryService(
        pipeline,
        runner,
        answers,
        serviceLimits,
        svc.syncWaitMs.toLong,
        log,
        board,
        judge,
        ports.dynamo,
        ledger,
        clock
      )
      val reads = new StoreReads(ports.dynamo, ports.objects, ledger, keys, clock)
      val jobs = new JobsService(reads, board, judge, answers)
      val graphReader = new GraphReader(refresher)
      val graphBounds = GraphApiBounds(svc.graphPageDefault, svc.graphPageMax, callTimeoutMs)
      val routes: Vector[Route] = Vector(
        new HealthzRoute,
        new ReadyzRoute(readiness),
        new MetricsRoute(metrics),
        new QueryRoute(queryService, serviceLimits),
        new JobStatusRoute(jobs),
        new JobResultRoute(jobs),
        new EvidenceRoute(reads, config.rag.semanticMaxItemChars),
        new GraphNodeRoute(graphReader, graphBounds),
        new GraphNeighborsRoute(graphReader, graphBounds),
        new ExplainRoute(new ExplainService(reads, judge))
      ) ++ Option.when(config.services.evaluationEnabled) {
        // Read-only: the planner, graph provider, semantic agent and builder the pipeline uses.
        // No store, synthesis model or write port is passed. Not registered when off (404).
        new EvaluationRoute(
          new EvaluationService(
            new RetrievalEvaluator(
              planner,
              refresher,
              semantic,
              builder,
              runtimeLimits,
              ports.snapshot,
              evalBounds,
              clock.nanoTime
            )
          ),
          serviceLimits
        )
      }
      val server =
        new ApiServer(routes, ports.apiKeys, svc, serviceLimits, clock, ids, metrics, log)
      new ServiceComposition(
        config,
        routes,
        health,
        refresher,
        runner,
        metrics,
        readiness,
        resilience,
        scheduler,
        board,
        server,
        clock
      )
