package scholarchain.services.wiring

import java.util.concurrent.atomic.AtomicInteger

import scala.collection.mutable.ArrayBuffer
import scala.util.control.NonFatal

import scholarchain.core.config.{
  AwsSettings,
  DeploymentEnvironment,
  ModelSettings,
  RuntimeBounds,
  ServicesConfig
}
import scholarchain.core.ids.IdSyntax
import scholarchain.core.modelcall.{EmbeddingModelIdentity, LlmPort, ModelCallLimits, TextEmbedder}
import scholarchain.rag.graph.GraphSession
import scholarchain.rag.runtime.VectorSession
import scholarchain.services.ServicePorts
import scholarchain.services.ServiceClock
import scholarchain.services.auth.{CachedApiKeyStore, HashedApiKeyVerifier, KeySecretReader}
import scholarchain.storage.StorageError
import scholarchain.storage.aws.{
  NeptuneAdapters,
  S3Adapters,
  SecretSource,
  SecretsAdapters,
  VectorAdapters
}
import scholarchain.storage.dynamodb.{DynamoAdapters, DynamoStore, LedgerLayout, RetryPolicy}
import scholarchain.storage.modelcall.{BedrockLlmPort, SdkConverseClient, TitanTextEmbedder}
import scholarchain.storage.neptune.{
  CredentialRef,
  GraphEndpoint,
  GraphScope,
  ReadOnlyGraphConnection,
  ReaderCredential
}
import scholarchain.storage.neptune.read.{ExecutorGraphReadPort, GraphQueryExecutor}
import scholarchain.storage.s3.{ObjectStore, RuntimeKeys}
import scholarchain.storage.vectors.{
  DynamoVectorPointerReader,
  ExecutorVectorQueryPort,
  ObjectStoreEmbeddingTextSource,
  RawVectorHit,
  ReadOnlyVectorConnection,
  RenderedVectorQuery,
  VectorIndexAdmin,
  VectorLayout,
  VectorLimits,
  VectorPointerReader,
  VectorQueryBounds,
  VectorQueryExecutor,
  VectorQueryPort,
  VectorReaderCredential
}

/** The vector side the runtime reads: the query executor and the describe-only index admin. */
final case class VectorReaders(executor: VectorQueryExecutor, admin: VectorIndexAdmin)

/** Builds the raw (one wire attempt per call) clients of the production adapters. This is the only
  * seam between the wiring and the AWS adapters: [[AwsAdapterFactories]] is the production
  * implementation, and a test supplies one over in-process doubles. A factory makes no network call
  * and reads no credential (the SDK resolves credentials lazily). Every problem text it returns
  * names a configuration key or a setting, never a value.
  *
  * Whatever it returns for a store is the RAW adapter: [[AwsWiring]] adds the one retry layer.
  */
trait AdapterFactories:
  def dynamo(aws: AwsSettings, attemptTimeoutMs: Int): Either[Vector[String], DynamoStore]
  def objects(aws: AwsSettings, attemptTimeoutMs: Int): Either[Vector[String], ObjectStore]
  def graph(
      aws: AwsSettings,
      connection: ReadOnlyGraphConnection,
      attemptTimeoutMs: Int
  ): Either[Vector[String], GraphQueryExecutor]
  def vectors(
      aws: AwsSettings,
      connection: ReadOnlyVectorConnection,
      attemptTimeoutMs: Int
  ): Either[Vector[String], VectorReaders]

  /** The model port for planner and synthesis (`settings.synthesisModelId`); the call timeout is
    * `runtime.stage_timeout_ms`.
    */
  def llm(
      aws: AwsSettings,
      settings: ModelSettings,
      runtime: RuntimeBounds,
      limits: ModelCallLimits
  ): Either[Vector[String], LlmPort]
  def embedder(
      aws: AwsSettings,
      model: EmbeddingModelIdentity,
      callTimeoutMs: Int
  ): Either[Vector[String], TextEmbedder]
  def secrets(
      aws: AwsSettings,
      secretArn: String,
      attemptTimeoutMs: Int
  ): Either[Vector[String], SecretSource]

  /** Releases every client built so far. Safe to call more than once. */
  def close(): Unit

/** The production factories over storage's real adapters. The runtime is read-only for the graph:
  * it takes a [[ReadOnlyGraphConnection]] and calls [[NeptuneAdapters.reader]], never the loader
  * factory; for vectors it takes the read side only.
  */
final class AwsAdapterFactories extends AdapterFactories:
  private val closers = ArrayBuffer.empty[() => Unit]

  private def track[A](a: A)(release: A => Unit): A =
    synchronized { closers += (() => release(a)) }
    a

  def dynamo(aws: AwsSettings, attemptTimeoutMs: Int): Either[Vector[String], DynamoStore] =
    DynamoAdapters.fromConfig(aws, attemptTimeoutMs).map(s => track(s)(_.close()))

  def objects(aws: AwsSettings, attemptTimeoutMs: Int): Either[Vector[String], ObjectStore] =
    S3Adapters.fromConfig(aws, attemptTimeoutMs).map(s => track(s)(_.close()))

  def graph(
      aws: AwsSettings,
      connection: ReadOnlyGraphConnection,
      attemptTimeoutMs: Int
  ): Either[Vector[String], GraphQueryExecutor] =
    NeptuneAdapters.reader(aws, connection, attemptTimeoutMs).map(e => track(e)(_.close()))

  def vectors(
      aws: AwsSettings,
      connection: ReadOnlyVectorConnection,
      attemptTimeoutMs: Int
  ): Either[Vector[String], VectorReaders] =
    VectorAdapters
      .readSide(aws, connection, attemptTimeoutMs)
      .map(s => track(s)(_.close()))
      .map(s => VectorReaders(s.executor, s.admin))

  def llm(
      aws: AwsSettings,
      settings: ModelSettings,
      runtime: RuntimeBounds,
      limits: ModelCallLimits
  ): Either[Vector[String], LlmPort] =
    SdkConverseClient.fromConfig(aws, runtime).flatMap { client =>
      // an explicit, token-safe version: the default would be the raw model ID, whose `:` the
      // planner and synthesis agents refuse in a version
      AwsWiring
        .modelVersionToken(settings.synthesisModelId)
        .flatMap(v =>
          BedrockLlmPort.fromConfig(settings, client, limits, modelVersion = Some(v))
        ) match
        case Right(port) =>
          track(client)(_.close())
          Right(port)
        case Left(problems) =>
          client.close()
          Left(problems)
    }

  def embedder(
      aws: AwsSettings,
      model: EmbeddingModelIdentity,
      callTimeoutMs: Int
  ): Either[Vector[String], TextEmbedder] =
    TitanTextEmbedder.fromConfig(aws, model, callTimeoutMs).map(e => track(e)(_.close()))

  def secrets(
      aws: AwsSettings,
      secretArn: String,
      attemptTimeoutMs: Int
  ): Either[Vector[String], SecretSource] =
    SecretsAdapters.fromConfig(aws, secretArn, attemptTimeoutMs).map(s => track(s)(_.close()))

  def close(): Unit =
    val all = synchronized {
      val copy = closers.toVector
      closers.clear()
      copy
    }
    all.foreach(c =>
      try c()
      catch case NonFatal(_) => ()
    )

/** The spend guard of the OFFLINE vector port, as plain functions so this file names no type of the
  * offline entry point. `admit` asks the ledger before a wire call (a `Left` is the reason for a
  * refusal), `failed` says an earlier ledger line could not be written, and `record` is called
  * after each wire call.
  */
final case class OfflineSpendGuard(
    perCallUsd: BigDecimal,
    admit: BigDecimal => Either[String, Unit],
    failed: () => Boolean,
    record: () => Unit
)

/** Counts and records every QueryVectors WIRE call (the port's own retries included). It wraps a
  * [[VectorQueryExecutor]], so it lives here with the only other place that names that type.
  * review-report-08 finding 7: every wire call is admitted against the cap BEFORE it is made; a
  * refusal makes no call and records nothing.
  */
private final class LedgerQueryExecutor(inner: VectorQueryExecutor, guard: OfflineSpendGuard)
    extends VectorQueryExecutor:
  private val n = new AtomicInteger(0)
  def calls: Int = n.get
  def connection: ReadOnlyVectorConnection = inner.connection
  def limits: VectorLimits = inner.limits
  def query(request: RenderedVectorQuery): Either[StorageError, Vector[RawVectorHit]] =
    val admitted: Either[String, Unit] =
      if guard.failed() then
        Left("a spend ledger line could not be written earlier; no further call is made")
      else guard.admit(guard.perCallUsd)
    admitted match
      case Left(why) => Left(StorageError.InvalidArgument("spend refusal: " + why.take(300)))
      case Right(_) =>
        n.incrementAndGet()
        val r = inner.query(request)
        // a failed call may not be billed, but it is counted: the ledger errs on the high side
        guard.record()
        r

/** The ports built, and the way to release the clients behind them. */
final class Wired(val ports: ServicePorts, val close: () => Unit)

/** Builds the [[ServicePorts]] of the running service from the real adapters.
  *
  * '''Retry layering (phase-12 review Q6; Phase 10 "3x3"; Phase 11 "3x4").''' Each port has exactly
  * ONE retry layer, and it is the storage one, built from `services.retry_max_attempts`,
  * `services.retry_backoff_ms` and `services.retry_backoff_max_ms` (one [[RetryPolicy]] for all):
  *   - DynamoDB and S3: the raw adapter wrapped ONCE (`DynamoAdapters.retrying`,
  *     `S3Adapters.retrying`). The text source reads through the wrapped object store; it adds
  *     none.
  *   - graph: the read port retries each read with the policy; the raw executor is used under it.
  *   - vectors: the query port retries with the policy; the pointer reader sits on the RAW DynamoDB
  *     store, because the port's open already retries the pointer read (wrapping it as well would
  *     make 3 x 3).
  *   - secret: `SecretsAdapters.retrying`, once, under the key store's cache.
  *   - models (Converse, Titan): the SDK makes one attempt, and there is no retry here; the rag
  *     agents bound their own model calls (`runtime.structured_output_max_attempts`).
  * The composition is then built with `RetryOwner.Ports`, so
  * [[scholarchain.services.resilience .Resilience]] adds only the timeout and the breaker. The
  * worst case of ONE port call is therefore `services.retry_max_attempts` wire attempts (3 with the
  * reference values).
  *
  * '''Time.''' The per-attempt SDK timeout is `call timeout / retry_max_attempts` (at least 100
  * ms), where the call timeout is `min(runtime.stage_timeout_ms, services.request_timeout_ms)`. The
  * graph executor overrides this per-attempt timeout with the query timeout (storage backlog m2).
  * The services layer still cuts a whole port call (all attempts and pauses) at the call timeout
  * and at the request's deadline, so no retry can outlive either.
  *
  * Read-only: the graph connection is a `ReadOnlyGraphConnection` and the vector connection a
  * `ReadOnlyVectorConnection`; the loader factories are not referenced. Nothing here reads a secret
  * or logs a configuration value; problem texts name keys only.
  */
object AwsWiring:
  /** The provenance version token of a model: its ID with every character outside `[A-Za-z0-9._-]`
    * replaced by `-` (a Bedrock ID such as `us.amazon.nova-2-lite-v1:0` holds a `:`, which the
    * planner and synthesis agents refuse in a version). Deterministic; the model ID sent to Bedrock
    * is not changed. A result that is still not a version token is refused with a fixed text that
    * names no value.
    */
  def modelVersionToken(modelId: String): Either[Vector[String], String] =
    val token = Option(modelId).getOrElse("").map(c => if isTokenChar(c) then c else '-')
    if IdSyntax.isVersionToken(token) then Right(token)
    else Left(Vector("models.synthesis_model_id cannot be turned into a model version token"))

  private def isTokenChar(c: Char): Boolean =
    (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
      c == '.' || c == '_' || c == '-'

  /** The one retry policy of every port. */
  def retryPolicy(config: ServicesConfig, sleep: Long => Unit): RetryPolicy =
    val s = config.services
    RetryPolicy(s.retryMaxAttempts, s.retryBackoffMs.toLong, s.retryBackoffMaxMs.toLong, sleep)

  /** The longest one downstream call may take, retries included. */
  def callTimeoutMs(config: ServicesConfig): Int =
    math.min(config.runtime.stageTimeoutMs, config.services.requestTimeoutMs)

  /** The SDK timeout of one wire attempt. */
  def attemptTimeoutMs(config: ServicesConfig): Int =
    math.max(
      DynamoAdapters.MinCallTimeoutMs,
      callTimeoutMs(config) / config.services.retryMaxAttempts
    )

  /** The most wire attempts one call of a retried port can make. */
  def worstCaseAttempts(config: ServicesConfig): Int = config.services.retryMaxAttempts

  /** The vector query port of the OFFLINE retriever (S3 Vectors read side only). The caller passes
    * a pointer reader that answers with the one run it is pinned to (no pointer is read or
    * written); the port is opened over the ledger-admitting executor, so every wire call (retries
    * included) is admitted first and recorded after. Returns only the port type and the running
    * count of wire calls.
    */
  def openOfflineVectorPort(
      readers: VectorReaders,
      pointers: VectorPointerReader,
      layout: VectorLayout,
      keys: RuntimeKeys,
      bounds: VectorQueryBounds,
      policy: RetryPolicy,
      guard: OfflineSpendGuard
  ): Either[StorageError, (VectorQueryPort, () => Int)] =
    val counting = new LedgerQueryExecutor(readers.executor, guard)
    ExecutorVectorQueryPort
      .open(counting, pointers, readers.admin, layout, keys, bounds, policy)
      .map(port => (port: VectorQueryPort, () => counting.calls))

  private def fixed[A](r: Either[StorageError, A], problem: String): Either[Vector[String], A] =
    r.left.map(_ => Vector(problem))

  def build(
      config: ServicesConfig,
      factories: AdapterFactories,
      snapshot: String,
      sleep: Long => Unit = ms => Thread.sleep(ms),
      clock: ServiceClock = ServiceClock.system
  ): Either[Vector[String], Wired] =
    val result =
      try assemble(config, factories, snapshot, sleep, clock)
      catch
        case NonFatal(e) =>
          Left(Vector(s"the adapters could not be built (${e.getClass.getSimpleName})"))
    result match
      case Right(ports) => Right(new Wired(ports, () => factories.close()))
      case Left(problems) =>
        factories.close()
        Left(problems)

  private def assemble(
      config: ServicesConfig,
      f: AdapterFactories,
      snapshot: String,
      sleep: Long => Unit,
      clock: ServiceClock
  ): Either[Vector[String], ServicePorts] =
    val aws = config.aws
    val policy = retryPolicy(config, sleep)
    val attempt = attemptTimeoutMs(config)
    val call = callTimeoutMs(config)
    val env: DeploymentEnvironment = config.environment
    for
      ledger <- fixed(
        LedgerLayout.checked(config.dataPlane.dynamodbTablePrefix, env, config.runScope),
        "stores.dynamodb_table_prefix is not acceptable for the table layout"
      )
      keys <- fixed(
        RuntimeKeys.from(config.dataPlane, env, config.runScope),
        "the storage bucket settings are not acceptable for the key layout"
      )
      layout <- fixed(
        VectorLayout.checked(config.dataPlane.vectorBucket, env, config.runScope),
        "stores.vector_bucket is not acceptable for the vector layout"
      )
      vectorBounds <- fixed(
        VectorQueryBounds.fromConfig(config.queryBounds),
        "query.max_vector_limit is not acceptable for the vector port"
      )
      endpoint <- fixed(
        GraphEndpoint.parse(config.neptuneEndpoint),
        "stores.neptune_endpoint is not a valid endpoint"
      )
      readerRef <- fixed(
        CredentialRef.parse(config.services.neptuneReaderRoleArn),
        "stores.neptune_reader_role_arn is not a role ARN"
      )
      embeddingModel <- EmbeddingModelIdentity.fromSettings(config.embedding)
      limits <- ModelCallLimits.of(
        config.rag.semanticMaxItemChars,
        math.max(config.runtime.promptBudgetChars, config.runtime.synthesisPromptBudgetChars),
        math.max(config.runtime.promptBudgetChars, config.runtime.synthesisPromptBudgetChars),
        math.max(config.runtime.plannerMaxOutputTokens, config.runtime.synthesisMaxOutputTokens)
      )
      rawDynamo <- f.dynamo(aws, attempt)
      rawObjects <- f.objects(aws, attempt)
      graphConnection = new ReadOnlyGraphConnection(endpoint, ReaderCredential(readerRef))
      graphExecutor <- f.graph(aws, graphConnection, attempt)
      vectorConnection = new ReadOnlyVectorConnection(VectorReaderCredential(readerRef))
      vectorReaders <- f.vectors(aws, vectorConnection, attempt)
      llm <- f.llm(
        aws,
        ModelSettings(config.embedding.modelId, config.synthesisModelId),
        config.runtime,
        limits
      )
      embedder <- f.embedder(aws, embeddingModel, call)
      secret <- f.secrets(aws, config.services.authSecretArn, attempt)
    yield
      val dynamo = DynamoAdapters.retrying(rawDynamo, policy)
      val objects = S3Adapters.retrying(rawObjects, policy)
      val scope = GraphScope(env, config.runScope)
      val openGraph = () =>
        ExecutorGraphReadPort.open(graphExecutor, scope, policy).map(GraphSession.fromPort)
      val pointers = new DynamoVectorPointerReader(rawDynamo, ledger, layout)
      val openVector = () =>
        ExecutorVectorQueryPort
          .open(
            vectorReaders.executor,
            pointers,
            vectorReaders.admin,
            layout,
            keys,
            vectorBounds,
            policy
          )
          .map(VectorSession.of)
      val source = SecretsAdapters.retrying(secret, policy)
      val reader = new KeySecretReader:
        def read(): Either[String, Array[Byte]] =
          source.read().left.map(_ => CachedApiKeyStore.Unreadable).map(_.bytes)
      val store = new CachedApiKeyStore(
        reader,
        config.services.portRefreshIntervalMs.toLong,
        config.services.retryBackoffMaxMs.toLong,
        clock
      )
      ServicePorts(
        dynamo,
        objects,
        snapshot,
        openGraph,
        openVector,
        llm,
        llm,
        embedder,
        new ObjectStoreEmbeddingTextSource(objects),
        new HashedApiKeyVerifier(store)
      )
