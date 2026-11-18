package scholarchain.core.config

import scholarchain.core.ids.SnapshotLabel
import scholarchain.core.model.RunScope

/** Authentication mode of the REST runtime: a closed set (Phase 10 D-02, design P-1).
  *
  * The only mode is a bearer API key whose secret is referenced by ARN
  * (`services.api_auth_secret_arn`) and read from Secrets Manager at run time. There is
  * deliberately no "none" mode, and no test-only mode reachable from configuration or environment
  * variables: a test that needs a different authenticator builds it in code, in the services test
  * tree.
  */
enum ServicesAuthMode(val wire: String):
  case BearerApiKey extends ServicesAuthMode("bearer_api_key")

object ServicesAuthMode:
  /** Exact, case-sensitive match of a wire value; anything else is an error naming the closed set.
    */
  def parse(s: String): Either[String, ServicesAuthMode] =
    values.find(_.wire == s).toRight(
      s"must be exactly one of ${values.map(_.wire).mkString(", ")}"
    )

/** The REST runtime's own limits (`services.*`), read by [[ProfileSettings.services]].
  *
  * @param httpPort
  *   listen port, in [1024, 65535]
  * @param requestTimeoutMs
  *   wall-clock limit of one request
  * @param maxConcurrentRequests
  *   size of the bounded request pool
  * @param asyncWorkers
  *   workers of the bounded async executor
  * @param asyncQueueCapacity
  *   queued jobs before a submission is rejected
  * @param syncWaitMs
  *   how long a query waits before it returns a job reference; 0 means always return a job
  *   reference; at most `requestTimeoutMs`
  * @param graphPageDefault
  *   default graph page size, at most `graphPageMax`
  * @param graphPageMax
  *   largest graph page size, at most [[ConfigContract.MaxGraphPage]]
  * @param portRefreshIntervalMs
  *   interval between graph and vector port refreshes
  * @param retryMaxAttempts
  *   attempts of one downstream call, first included
  * @param retryBackoffMs
  *   initial backoff, at most `retryBackoffMaxMs`
  * @param retryBackoffMaxMs
  *   largest backoff
  * @param breakerFailureThreshold
  *   consecutive failures that open a circuit breaker
  * @param breakerOpenMs
  *   how long an open breaker rejects calls
  * @param maxRequestBodyBytes
  *   largest HTTP request body in bytes, at least 6 x `maxQuestionChars`
  * @param maxQuestionChars
  *   longest question in UTF-16 code units, at most `runtime.prompt_budget_chars`
  * @param sessionRetentionSeconds
  *   TTL of query sessions created by the API (the storage session limits are 60 s to 30 days)
  * @param staleRefreshMinGapMs
  *   minimum gap between stale-hint port refreshes, at most `portRefreshIntervalMs`
  * @param authMode
  *   closed set, see [[ServicesAuthMode]]
  * @param authSecretArn
  *   Secrets Manager ARN of the API bearer key (a reference, never the secret)
  * @param neptuneReaderRoleArn
  *   ARN of the read-only Neptune IAM role
  * @param snapshotLabel
  *   the served snapshot-set label (`services.snapshot_label`), validated by
  *   [[scholarchain.core.ids.SnapshotLabel.parseSet]]; required by the services profile only
  * @param evaluationEnabled
  *   `services.evaluation_enabled` (env `SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED`): registers the
  *   retrieval-evaluation route; default false
  */
final case class ServicesSettings(
    httpPort: Int,
    requestTimeoutMs: Int,
    maxConcurrentRequests: Int,
    asyncWorkers: Int,
    asyncQueueCapacity: Int,
    syncWaitMs: Int,
    graphPageDefault: Int,
    graphPageMax: Int,
    portRefreshIntervalMs: Int,
    retryMaxAttempts: Int,
    retryBackoffMs: Int,
    retryBackoffMaxMs: Int,
    breakerFailureThreshold: Int,
    breakerOpenMs: Int,
    maxRequestBodyBytes: Int,
    maxQuestionChars: Int,
    sessionRetentionSeconds: Int,
    staleRefreshMinGapMs: Int,
    authMode: ServicesAuthMode,
    authSecretArn: String,
    neptuneReaderRoleArn: String,
    snapshotLabel: String,
    evaluationEnabled: Boolean
)

/** Buckets and table prefix of the data plane that a runtime (not a batch job) uses. Unlike
  * [[StorageSettings]] it has no raw bucket.
  */
final case class DataPlaneSettings(
    curatedBucket: String,
    artifactBucket: String,
    vectorBucket: String,
    dynamodbTablePrefix: String
)

/** Everything the REST runtime (`services`) needs to boot, and nothing else (integration contract
  * C-9). It reads no Spark, Hadoop or entity-resolution key (`storage.raw_bucket`, `match.*`,
  * `bridge.*`, `storage.vector_max_rejects`, the Neptune writer role, the queue URL), so it boots
  * without them. Every key it does use is required and validated by the same readers as the batch
  * jobs use; no existing check is weakened.
  */
final case class ServicesConfig(
    environment: DeploymentEnvironment,
    runScope: RunScope,
    aws: AwsSettings,
    dataPlane: DataPlaneSettings,
    neptuneEndpoint: String,
    graph: GraphSettings,
    embedding: EmbeddingModelSettings,
    synthesisModelId: String,
    queryBounds: QueryBounds,
    runtime: RuntimeBounds,
    rag: RagBounds,
    services: ServicesSettings
)

object ServicesConfig:
  /** Loads and validates the services view from explicit layers (same layering as
    * [[ConfigLoader.load]]).
    */
  def load(
      env: Map[String, String],
      referenceText: String,
      fileLayer: Option[(String, String)]
  ): Either[Vector[ConfigError], ServicesConfig] =
    ConfigLoader.load(env, referenceText, fileLayer).flatMap(from)

  /** Loads the services view from the process environment, the classpath reference and the optional
    * file named by `SCHOLARCHAIN_CONFIG_FILE`.
    */
  def fromSystem(): Either[Vector[ConfigError], ServicesConfig] =
    ConfigLoader.loadFromSystem().flatMap(from)

  /** Validates the services sections of already merged values. All errors of all services sections
    * are reported together.
    */
  def from(v: ConfigValues): Either[Vector[ConfigError], ServicesConfig] =
    val environment = Settings.environment(v)
    val scope = Settings.runScope(v)
    val aws = Settings.aws(v)
    val data = ProfileSettings.dataPlane(v)
    val endpoint = ProfileSettings.neptuneEndpoint(v)
    val graph = Settings.graph(v)
    val embedding = Settings.embedding(v)
    val synthesis = ProfileSettings.synthesisModelId(v)
    val query = Settings.queryBounds(v)
    val runtime = Settings.runtimeBounds(v)
    val rag = Settings.ragBounds(v)
    val services = ProfileSettings.services(v)
    val cross = crossChecks(query, services) ++ questionVsPrompt(runtime, services)
    val errors = ProfileSettings.errorsOf(
      environment,
      scope,
      aws,
      data,
      endpoint,
      graph,
      embedding,
      synthesis,
      query,
      runtime,
      rag,
      services
    ) ++ cross
    if errors.nonEmpty then Left(errors.distinct)
    else
      Right(
        ServicesConfig(
          environment.toOption.get,
          scope.toOption.get,
          aws.toOption.get,
          data.toOption.get,
          endpoint.toOption.get,
          graph.toOption.get,
          embedding.toOption.get,
          synthesis.toOption.get,
          query.toOption.get,
          runtime.toOption.get,
          rag.toOption.get,
          services.toOption.get
        )
      )

  /** A question must fit the planner prompt: `services.max_question_chars` may not exceed
    * `runtime.prompt_budget_chars` (checked when both read cleanly).
    */
  private def questionVsPrompt(
      runtime: Either[Vector[ConfigError], RuntimeBounds],
      services: Either[Vector[ConfigError], ServicesSettings]
  ): Vector[ConfigError] =
    (for
      rt <- runtime.toOption
      s <- services.toOption
      if s.maxQuestionChars > rt.promptBudgetChars
    yield ConfigError(
      "services.max_question_chars",
      "must not exceed runtime.prompt_budget_chars " +
        s"(env ${ConfigContract.byName("services.max_question_chars").envVar})"
    )).toVector

  /** `services.graph_page_max` may not exceed `query.max_graph_limit` (checked when both read
    * cleanly), so the page cap cannot lift the query cap.
    */
  private def crossChecks(
      query: Either[Vector[ConfigError], QueryBounds],
      services: Either[Vector[ConfigError], ServicesSettings]
  ): Vector[ConfigError] =
    (for
      q <- query.toOption
      s <- services.toOption
      if s.graphPageMax > q.maxGraphLimit
    yield ConfigError(
      "services.graph_page_max",
      "must not exceed query.max_graph_limit"
    )).toVector

/** The five runtimes, each with its own configuration view (integration contract C-9). A view
  * validates only the sections its runtime uses; every key it uses is still required.
  *
  * Only the Services view has a typed result ([[ServicesConfig]]). The batch profiles validate the
  * sections their jobs read today: they exist so a runtime can refuse a bad configuration for its
  * own sections only, and they change nothing for the existing loaders. The Spark and Hadoop jobs
  * keep deriving their config digests and run IDs from their own typed settings, so adding a
  * profile or a key cannot change them.
  */
enum RuntimeProfile(val wire: String):
  case Services extends RuntimeProfile("services")
  case SparkJob extends RuntimeProfile("spark-job")
  case Hadoop extends RuntimeProfile("hadoop")
  case EntityResolution extends RuntimeProfile("entity-resolution")
  case EmbeddingWorker extends RuntimeProfile("embedding-worker")

object RuntimeProfile:
  /** Validates the sections of `profile`, reporting every error of every section together. */
  def validate(profile: RuntimeProfile, v: ConfigValues): Either[Vector[ConfigError], Unit] =
    import ProfileSettings.errorsOf
    val errors: Vector[ConfigError] = profile match
      case Services => ServicesConfig.from(v).left.getOrElse(Vector.empty)
      case SparkJob =>
        // The sections SparkJobSettings reads today, plus the all-keys hygiene check it applies.
        errorsOf(
          Settings.environment(v),
          Settings.runScope(v),
          Settings.graph(v),
          Settings.bridge(v),
          Settings.queryBounds(v),
          Settings.checkAllValues(v)
        )
      case Hadoop =>
        errorsOf(
          Settings.environment(v),
          Settings.runScope(v),
          Settings.aws(v),
          Settings.storage(v)
        )
      case EntityResolution =>
        errorsOf(
          Settings.environment(v),
          Settings.runScope(v),
          Settings.aws(v),
          Settings.storage(v),
          Settings.matching(v)
        )
      case EmbeddingWorker =>
        errorsOf(
          Settings.environment(v),
          Settings.runScope(v),
          Settings.aws(v),
          ProfileSettings.dataPlane(v),
          Settings.embedding(v),
          ProfileSettings.embeddingQueueUrl(v),
          ProfileSettings.optionalEmbeddingDlqUrl(v)
        )
    if errors.isEmpty then Right(()) else Left(errors.distinct)

  def validateFromSystem(profile: RuntimeProfile): Either[Vector[ConfigError], Unit] =
    ConfigLoader.loadFromSystem().flatMap(validate(profile, _))

/** Section readers added in Phase 10 for the profiles. Each is a plain reader like those in
  * [[Settings]]: an unset or malformed value is an error naming the key and its environment
  * variable, and nothing is defaulted in code.
  */
object ProfileSettings:
  private val SecretArn =
    "^arn:aws(-[a-z]+)*:secretsmanager:[a-z0-9-]+:[0-9]{12}:secret:[A-Za-z0-9/_+=.@-]+$"
  private val RoleArn = "^arn:aws(-[a-z]+)*:iam::[0-9]{12}:role(/[A-Za-z0-9+=,.@_-]+)+$"
  private val SqsUrl =
    "^https://sqs\\.[a-z0-9-]+\\.amazonaws\\.com(\\.cn)?/[0-9]{12}/[A-Za-z0-9_-]{1,80}(\\.fifo)?$"

  private[config] def errorsOf(parts: Either[Vector[ConfigError], Any]*): Vector[ConfigError] =
    parts.toVector.flatMap(_.left.getOrElse(Vector.empty))

  /** Curated and artifact buckets, vector bucket and table prefix (no raw bucket). */
  def dataPlane(v: ConfigValues): Either[Vector[ConfigError], DataPlaneSettings] =
    val r = SectionReader(v)
    val curated = r.matching("storage.curated_bucket", Settings.Bucket, "an S3 bucket name")
    val artifact = r.matching("storage.artifact_bucket", Settings.Bucket, "an S3 bucket name")
    val vector = r.matching("stores.vector_bucket", Settings.Bucket, "a bucket name")
    val prefix =
      r.matching("stores.dynamodb_table_prefix", "^[A-Za-z0-9_.-]{1,64}$", "a table prefix")
    r.result(DataPlaneSettings(curated, artifact, vector, prefix))

  def neptuneEndpoint(v: ConfigValues): Either[Vector[ConfigError], String] =
    val r = SectionReader(v)
    val host =
      r.matching("stores.neptune_endpoint", Settings.Host, "a host name with optional port")
    r.result(host)

  def synthesisModelId(v: ConfigValues): Either[Vector[ConfigError], String] =
    val r = SectionReader(v)
    val id = r.str("models.synthesis_model_id")
    r.result(id)

  /** `stores.neptune_writer_role_arn`: required by the loader, never by the services profile. */
  def neptuneWriterRoleArn(v: ConfigValues): Either[Vector[ConfigError], String] =
    val r = SectionReader(v)
    val arn = r.matching("stores.neptune_writer_role_arn", RoleArn, "an IAM role ARN")
    r.result(arn)

  /** `stores.neptune_bulk_load_role_arn`: the cluster-associated bulk-load role, distinct from the
    * loader process role. Required by the graph loader task only, never by the services profile.
    */
  def neptuneBulkLoadRoleArn(v: ConfigValues): Either[Vector[ConfigError], String] =
    val r = SectionReader(v)
    val arn = r.matching("stores.neptune_bulk_load_role_arn", RoleArn, "an IAM role ARN")
    r.result(arn)

  /** `stores.embedding_queue_url`: an SQS queue URL. */
  def embeddingQueueUrl(v: ConfigValues): Either[Vector[ConfigError], String] =
    val r = SectionReader(v)
    val url = r.matching("stores.embedding_queue_url", SqsUrl, "an SQS queue URL")
    r.result(url)

  /** `stores.embedding_dlq_url` (Phase 13 D-02 item 8): the embedding queue's dead-letter queue
    * URL, same SQS URL check as the queue. Strict form: unset is an error naming key and variable.
    */
  def embeddingDlqUrl(v: ConfigValues): Either[Vector[ConfigError], String] =
    val r = SectionReader(v)
    val url = r.matching("stores.embedding_dlq_url", SqsUrl, "an SQS queue URL")
    r.result(url)

  /** Optional form of [[embeddingDlqUrl]]: unset or null is `Right(None)` (nothing is defaulted), a
    * set value must pass the same URL check. Used by the embedding-worker profile, which does not
    * require the DLQ. The services profile neither needs nor reads it.
    */
  def optionalEmbeddingDlqUrl(v: ConfigValues): Either[Vector[ConfigError], Option[String]] =
    val r = SectionReader(v)
    val url = r.optStr("stores.embedding_dlq_url")
    url.foreach { u =>
      if !u.matches(SqsUrl) then
        r.check(
          false,
          "stores.embedding_dlq_url",
          "must be an SQS queue URL " +
            s"(env ${ConfigContract.byName("stores.embedding_dlq_url").envVar})"
        )
    }
    r.result(url)

  /** The `services.*` section plus `stores.neptune_reader_role_arn`. Refuses a configuration that
    * also sets the Neptune writer role: runtime graph credentials are read-only.
    */
  def services(v: ConfigValues): Either[Vector[ConfigError], ServicesSettings] =
    val r = SectionReader(v)
    val bounds =
      ConfigContract.ServicesIntBounds.map((k, lo, hi) => k -> r.rangedInt(k, lo, hi)).toMap
    def n(k: String): Int = bounds(k)
    val modeText = r.str(ConfigContract.ServicesAuthModeKey)
    val mode = if modeText.isEmpty then None else ServicesAuthMode.parse(modeText).toOption
    r.check(
      modeText.isEmpty || mode.isDefined,
      ConfigContract.ServicesAuthModeKey,
      ServicesAuthMode.parse(modeText).left.getOrElse("")
    )
    val secret =
      r.matching("services.api_auth_secret_arn", SecretArn, "a Secrets Manager secret ARN")
    val reader =
      r.matching("stores.neptune_reader_role_arn", RoleArn, "an IAM role ARN")
    // D-S (Phase 12 D-05 item 1): the served snapshot-set label, required by this profile only.
    // The message states the rule and the variable, never the value.
    val snapshotText = r.str(ConfigContract.ServicesSnapshotLabelKey)
    if snapshotText.nonEmpty then
      SnapshotLabel.parseSet(snapshotText).left.foreach { rule =>
        r.check(
          false,
          ConfigContract.ServicesSnapshotLabelKey,
          s"must be a snapshot-set label: $rule " +
            s"(env ${ConfigContract.byName(ConfigContract.ServicesSnapshotLabelKey).envVar})"
        )
      }
    // Phase 15 change set 2: exactly lowercase true or false; the message never echoes the value.
    val evalKey = ConfigContract.ServicesEvaluationEnabledKey
    val evalText = r.str(evalKey)
    r.check(
      evalText.isEmpty || evalText == "true" || evalText == "false",
      evalKey,
      "must be exactly true or false, lowercase " +
        s"(env ${ConfigContract.byName(evalKey).envVar})"
    )
    r.check(
      v.get("stores.neptune_writer_role_arn").forall(_.trim.isEmpty),
      "stores.neptune_writer_role_arn",
      "must not be set for the services profile: runtime graph credentials are read-only " +
        s"(env ${ConfigContract.byName("stores.neptune_writer_role_arn").envVar})"
    )
    r.check(
      v.get("stores.neptune_bulk_load_role_arn").forall(_.trim.isEmpty),
      "stores.neptune_bulk_load_role_arn",
      "must not be set for the services profile: runtime graph credentials are read-only " +
        s"(env ${ConfigContract.byName("stores.neptune_bulk_load_role_arn").envVar})"
    )
    // Relations are checked only on values that read cleanly (a failed read is 0).
    def le(small: String, big: String): Unit =
      r.check(
        n(small) <= 0 || n(big) <= 0 || n(small) <= n(big),
        small,
        s"must not exceed $big"
      )
    le("services.sync_wait_ms", "services.request_timeout_ms")
    le("services.graph_page_default", "services.graph_page_max")
    le("services.retry_backoff_ms", "services.retry_backoff_max_ms")
    le("services.stale_refresh_min_gap_ms", "services.port_refresh_interval_ms")
    // Worst case of one question in a JSON body: 6 bytes per char (a \uXXXX escape), which also
    // covers 3 bytes per UTF-16 unit in UTF-8. The envelope is on top of that, within the default.
    r.check(
      n("services.max_question_chars") <= 0 || n("services.max_request_body_bytes") <= 0 ||
        n("services.max_question_chars").toLong * 6 <= n("services.max_request_body_bytes"),
      "services.max_request_body_bytes",
      s"${n("services.max_request_body_bytes")} is below 6 x services.max_question_chars " +
        s"${n("services.max_question_chars")} (worst-case JSON bytes of one question; env " +
        s"${ConfigContract.byName("services.max_request_body_bytes").envVar})"
    )
    r.result(
      ServicesSettings(
        n("services.http_port"),
        n("services.request_timeout_ms"),
        n("services.max_concurrent_requests"),
        n("services.async_workers"),
        n("services.async_queue_capacity"),
        n("services.sync_wait_ms"),
        n("services.graph_page_default"),
        n("services.graph_page_max"),
        n("services.port_refresh_interval_ms"),
        n("services.retry_max_attempts"),
        n("services.retry_backoff_ms"),
        n("services.retry_backoff_max_ms"),
        n("services.breaker_failure_threshold"),
        n("services.breaker_open_ms"),
        n("services.max_request_body_bytes"),
        n("services.max_question_chars"),
        n("services.session_retention_seconds"),
        n("services.stale_refresh_min_gap_ms"),
        mode.get,
        secret,
        reader,
        snapshotText,
        evalText == "true"
      )
    )
