package scholarchain.core.config

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

import scala.util.Try

import scholarchain.core.ids.IdSyntax
import scholarchain.core.model.{
  EmbeddingDistanceMetric,
  QueryPlanContract,
  RunScope,
  SchemaVersions,
  YearWindow
}

final case class ConfigError(key: String, message: String):
  override def toString: String = s"$key: $message"

/** Where an effective value came from. Later layers win (see ConfigLoader). */
enum ConfigSource:
  case Reference, File, Environment

/** One effective configuration entry. `value = None` means "not set". */
final case class ConfigEntry(value: Option[String], source: ConfigSource)

/** The configuration contract, version 1.
  *
  * Every key is declared here with the environment variable that overrides it. The reference file
  * `scholarchain/config/reference-v1.yaml` (classpath) must declare exactly these keys and may give
  * a value only to `config_version`, `environment`, `run.scope` (default `bounded`, the safe small
  * scope; Phase 7, D-04 m2), `graph.max_windows` (the window-count cap; Phase 7, D-06 a),
  * `storage.vector_max_rejects`, and the Phase 9 `runtime.*` and `rag.*` limits (safe defaults, see
  * `ReferenceValueAllowed`); every bucket, endpoint, threshold, model ID, account ID, graph window,
  * and bridge parameter is `null` there and must come from a deployment file or the environment. A
  * contract test enforces this.
  *
  * Every value, in every layer, is subject to ConfigText: surrounding U+0020 is removed and a
  * forbidden (control or other non-printable) character is an error, never stripped.
  *
  * No key holds a secret. Secrets come from AWS Secrets Manager at run time, never from here.
  */
object ConfigContract:
  final case class Key(name: String, envVar: String, required: Boolean, description: String)

  /** Environment variable naming an override file (absolute or working-directory-relative). */
  val ConfigFileEnvVar: String = "SCHOLARCHAIN_CONFIG_FILE"

  /** Classpath resource holding the reference (lowest-precedence) layer. */
  val ReferenceResource: String = "scholarchain/config/reference-v1.yaml"

  val VersionKey: String = "config_version"

  val SupportedVersions: Set[Int] = Set(SchemaVersions.ConfigContract)

  /** Key of the configured cap on the number of graph windows (Phase 6 NIT-3, Phase 7 D-06 a). */
  val MaxWindowsKey: String = "graph.max_windows"

  /** Contract ceiling for `graph.max_windows` itself, so the configurable cap is bounded too. It is
    * not the cap: the cap is the configured value, which must lie in [1, MaxWindowsCeiling].
    */
  val MaxWindowsCeiling: Int = 1024

  /** Contract ceiling for `models.embedding_dimension`: the current Amazon S3 Vectors limit on the
    * dimension of a vector index (1 to 4096; agent-report-18, storage S4a, open question 1). It is
    * a bound, not a value: the dimension itself comes from configuration.
    */
  val MaxEmbeddingDimension: Int = 4096

  /** Key of the vector loader's reject tolerance (Phase 7 D-40 item 1). */
  val VectorMaxRejectsKey: String = "storage.vector_max_rejects"

  /** Contract ceiling for `storage.vector_max_rejects`. The storage module refuses to retain more
    * than 100 decode rejects (its MaxDecodeRejects), so a tolerance above 100 could never be
    * reported in full. It is a bound, not the value: the value comes from configuration.
    */
  val MaxVectorRejectsCeiling: Int = 100

  /** Phase 9 runtime bounds (step 9-0, decision D-02 Q6): key name and contract ceiling of each
    * positive integer. A ceiling bounds the configuration itself (a configured value above it is an
    * error); it is not the value, which comes from the configuration layers. The reference file
    * gives every one of these keys a safe default.
    */
  val RuntimeKeyCeilings: Vector[(String, Int)] = Vector(
    "runtime.planner_max_output_tokens" -> 32768,
    "runtime.synthesis_max_output_tokens" -> 32768,
    "runtime.prompt_budget_chars" -> 1000000,
    "runtime.structured_output_max_attempts" -> 10,
    "runtime.path_search_max_depth" -> 10,
    "runtime.path_per_hop_limit" -> 1000,
    "runtime.path_call_budget" -> 10000,
    "runtime.resolver_max_candidates" -> 100,
    "runtime.max_graph_evidence_items" -> 1000,
    "runtime.max_semantic_evidence_items" -> 100,
    "runtime.vector_top_k" -> 100,
    "runtime.stage_timeout_ms" -> 600000,
    "runtime.synthesis_prompt_budget_chars" -> 400000,
    "runtime.semantic_max_calls" -> 32,
    // Phase 9 D-03 Q-W1: the plan contract cannot hold more windows than QueryPlanContract.MaxWindows.
    "runtime.no_window_max_windows" -> QueryPlanContract.MaxWindows
  )

  /** Promoted rag constants (Phase 8 D-05 item 3): semantic-context and chunking bounds. Same shape
    * as [[RuntimeKeyCeilings]]. `rag.chunk_overlap_chars` may be 0.
    */
  val RagKeyCeilings: Vector[(String, Int)] = Vector(
    "rag.semantic_max_items" -> 100,
    "rag.semantic_max_item_chars" -> 1000000,
    "rag.semantic_max_total_chars" -> 1000000,
    "rag.semantic_max_source_chars" -> 16777216,
    "rag.chunk_max_chars" -> 100000,
    "rag.chunk_overlap_chars" -> 50000,
    "rag.chunk_max_chunks" -> 1000,
    "rag.chunk_max_input_chars" -> 10000000
  )

  private val IntCeilings: Map[String, Int] = (RuntimeKeyCeilings ++ RagKeyCeilings).toMap

  /** Contract ceiling of a Phase 9 runtime or rag integer key; None for any other key. */
  def ceilingOf(key: String): Option[Int] = IntCeilings.get(key)

  /** Largest graph page the REST runtime may serve. It equals the storage `GraphQuery` MaxResults
    * (100); core cannot depend on storage, so a cross-module test pins the equality.
    */
  val MaxGraphPage: Int = 100

  /** Phase 10 `services.*` integer keys (10-0d): name, inclusive minimum, inclusive maximum. The
    * bounds limit the configuration itself; the values (reference defaults) come from
    * `reference-v1.yaml`. The authentication mode and the ARN keys are not integers and are not
    * listed here.
    */
  val ServicesIntBounds: Vector[(String, Int, Int)] = Vector(
    ("services.http_port", 1024, 65535),
    ("services.request_timeout_ms", 100, 600000),
    ("services.max_concurrent_requests", 1, 1000),
    ("services.async_workers", 1, 64),
    ("services.async_queue_capacity", 1, 10000),
    ("services.sync_wait_ms", 0, 60000),
    ("services.graph_page_default", 1, MaxGraphPage),
    ("services.graph_page_max", 1, MaxGraphPage),
    ("services.port_refresh_interval_ms", 1000, 3600000),
    ("services.retry_max_attempts", 1, 10),
    ("services.retry_backoff_ms", 1, 60000),
    ("services.retry_backoff_max_ms", 1, 600000),
    ("services.breaker_failure_threshold", 1, 100),
    ("services.breaker_open_ms", 100, 3600000),
    // 10-1d. Request limits and session retention. The session bounds equal the storage
    // QuerySessions.Bounds (60 s to 30 days); core cannot depend on storage, so a cross-module
    // test may pin the equality.
    ("services.max_request_body_bytes", 1024, 1048576),
    ("services.max_question_chars", 1, 100000),
    ("services.session_retention_seconds", 60, 2592000),
    ("services.stale_refresh_min_gap_ms", 0, 3600000)
  )

  /** Key of the services authentication mode (closed set, see [[ServicesAuthMode]]). */
  val ServicesAuthModeKey: String = "services.auth_mode"

  /** Key of the served snapshot-set label (D-S; required by the services profile only). */
  val ServicesSnapshotLabelKey: String = "services.snapshot_label"

  /** Keys added in Phase 10 (10-0d), in declaration order. They are appended after every earlier
    * key; the earlier keys, their environment variables and meanings are unchanged (pinned by a
    * test).
    */
  val Phase10Keys: Vector[String] =
    Vector(
      "stores.neptune_reader_role_arn",
      "stores.neptune_writer_role_arn",
      "stores.embedding_queue_url",
      "services.api_auth_secret_arn",
      ServicesAuthModeKey
    ) ++ ServicesIntBounds.map(_._1)

  /** Keys added in Phase 12 (D-03 item 4), appended after the Phase 10 keys. */
  val Phase12Keys: Vector[String] =
    Vector("stores.neptune_bulk_load_role_arn", ServicesSnapshotLabelKey)

  /** Keys added in Phase 13 (D-02 item 8), appended after the Phase 12 keys. */
  val Phase13Keys: Vector[String] = Vector("stores.embedding_dlq_url")

  /** Phase 15 graph-load tuning keys (storage S1), appended after the Phase 13 keys. Each is
    * `storage.graph_load_*`; the environment variable is `SCHOLARCHAIN_` plus the key upper-cased
    * with dots replaced by underscores. Names, types, defaults and bounds live in
    * [[GraphLoadContract]]; [[GraphLoadConfig.read]] is the typed reader.
    */
  val Phase15Keys: Vector[String] = GraphLoadContract.AllKeys

  /** Key that enables the services retrieval-evaluation route (Phase 15 change set 2). Boolean,
    * exactly lowercase `true` or `false`; the reference default is `false`.
    */
  val ServicesEvaluationEnabledKey: String = "services.evaluation_enabled"

  /** Phase 15 change set 2 keys, appended after the Phase 15 graph-load keys. */
  val Phase15ServicesKeys: Vector[String] = Vector(ServicesEvaluationEnabledKey)

  /** Keys whose reference value may be non-null. `storage.graph_load_reduced_window` is the one
    * Phase 15 key that stays null (absent means the latest window).
    */
  val ReferenceValueAllowed: Set[String] =
    Set(VersionKey, "environment", "run.scope", MaxWindowsKey, VectorMaxRejectsKey) ++
      (RuntimeKeyCeilings ++ RagKeyCeilings).map(_._1) ++
      ServicesIntBounds.map(_._1) + ServicesAuthModeKey ++
      GraphLoadContract.AllKeys.filterNot(_ == GraphLoadContract.ReducedWindow) +
      ServicesEvaluationEnabledKey

  val keys: Vector[Key] = Vector(
    Key("environment", "SCHOLARCHAIN_ENV", true, "dev or staging"),
    // Phase 7, D-04 m2. Exact lowercase wire value of scholarchain.core.model.RunScope.
    Key("run.scope", "SCHOLARCHAIN_RUN_SCOPE", true, "bounded or full"),
    Key("aws.region", "SCHOLARCHAIN_AWS_REGION", true, "AWS Region"),
    Key("aws.account_id", "SCHOLARCHAIN_AWS_ACCOUNT_ID", true, "12-digit AWS account ID"),
    // Name fixed by datasets/dataset-manifest.yaml s3_layout.bucket_variable (dataset-engineer).
    Key("storage.raw_bucket", "SCHOLARCHAIN_RAW_BUCKET", true, "raw source-data bucket"),
    Key(
      "storage.curated_bucket",
      "SCHOLARCHAIN_CURATED_BUCKET",
      true,
      "curated stage-output bucket"
    ),
    Key("storage.artifact_bucket", "SCHOLARCHAIN_ARTIFACT_BUCKET", true, "job and run artifacts"),
    // Phase 7 D-40 item 1 (additive, D-05 item 2: config_version stays 1). Reference default 0
    // (fail closed, D-39 item 3). Read by Settings.vectorLoad.
    Key(
      "storage.vector_max_rejects",
      "SCHOLARCHAIN_VECTOR_MAX_REJECTS",
      true,
      "maximum rejected records (decode, metadata, embed, put) a vector load may have and still " +
        "advance the shared current-run pointer; integer in [0, MaxVectorRejectsCeiling]"
    ),
    Key("stores.neptune_endpoint", "SCHOLARCHAIN_NEPTUNE_ENDPOINT", true, "Neptune endpoint host"),
    Key(
      "stores.dynamodb_table_prefix",
      "SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX",
      true,
      "prefix for run, audit, and idempotency tables"
    ),
    Key("stores.vector_bucket", "SCHOLARCHAIN_VECTOR_BUCKET", true, "S3 Vectors bucket"),
    Key("stores.opensearch_endpoint", "SCHOLARCHAIN_OPENSEARCH_ENDPOINT", false, "optional tier"),
    Key("graph.windows", "SCHOLARCHAIN_GRAPH_WINDOWS", true, "comma-separated YYYY-YYYY windows"),
    // Phase 6 NIT-3 / Phase 7 D-06 a. Reference default in reference-v1.yaml.
    Key(
      "graph.max_windows",
      "SCHOLARCHAIN_GRAPH_MAX_WINDOWS",
      true,
      "maximum number of graph.windows entries, in [1, MaxWindowsCeiling]"
    ),
    Key("graph.policy_version", "SCHOLARCHAIN_GRAPH_POLICY_VERSION", true, "graph-build policy"),
    Key(
      "identity.policy_version",
      "SCHOLARCHAIN_IDENTITY_POLICY_VERSION",
      true,
      "identity (researcher ID) policy"
    ),
    Key("match.policy_version", "SCHOLARCHAIN_MATCH_POLICY_VERSION", true, "match policy"),
    Key("match.accept_threshold", "SCHOLARCHAIN_MATCH_ACCEPT_THRESHOLD", true, "in [0, 1]"),
    Key("match.reject_threshold", "SCHOLARCHAIN_MATCH_REJECT_THRESHOLD", true, "in [0, accept]"),
    Key("bridge.algorithm", "SCHOLARCHAIN_BRIDGE_ALGORITHM", true, "documented bridge measure"),
    Key("bridge.sample_size", "SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE", true, "positive integer"),
    Key("bridge.random_seed", "SCHOLARCHAIN_BRIDGE_RANDOM_SEED", true, "64-bit integer"),
    Key("models.embedding_model_id", "SCHOLARCHAIN_EMBEDDING_MODEL_ID", true, "embedding model"),
    // Phase 7 D-39 item 4 Q1: the rest of the embedding model's identity (additive keys, D-05
    // item 2: config_version stays 1). Read together by Settings.embedding.
    Key(
      "models.embedding_model_version",
      "SCHOLARCHAIN_EMBEDDING_MODEL_VERSION",
      true,
      "embedding model version"
    ),
    Key(
      "models.embedding_dimension",
      "SCHOLARCHAIN_EMBEDDING_DIMENSION",
      true,
      "integer in [1, MaxEmbeddingDimension]"
    ),
    Key(
      "models.embedding_distance_metric",
      "SCHOLARCHAIN_EMBEDDING_DISTANCE_METRIC",
      true,
      "cosine or euclidean"
    ),
    Key("models.synthesis_model_id", "SCHOLARCHAIN_SYNTHESIS_MODEL_ID", true, "synthesis model"),
    Key("query.max_graph_limit", "SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT", true, "positive integer"),
    Key("query.max_vector_limit", "SCHOLARCHAIN_QUERY_MAX_VECTOR_LIMIT", true, "positive integer"),
    Key("query.max_path_depth", "SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH", true, "positive integer"),
    // Phase 9 step 9-0 (D-02 Q6), additive (config_version stays 1). Reference defaults in
    // reference-v1.yaml; read by Settings.runtimeBounds. Each is a positive integer no larger than
    // its ceiling in RuntimeKeyCeilings.
    Key(
      "runtime.planner_max_output_tokens",
      "SCHOLARCHAIN_RUNTIME_PLANNER_MAX_OUTPUT_TOKENS",
      true,
      "most output tokens the query planner may ask the model for"
    ),
    Key(
      "runtime.synthesis_max_output_tokens",
      "SCHOLARCHAIN_RUNTIME_SYNTHESIS_MAX_OUTPUT_TOKENS",
      true,
      "most output tokens answer synthesis may ask the model for"
    ),
    Key(
      "runtime.prompt_budget_chars",
      "SCHOLARCHAIN_RUNTIME_PROMPT_BUDGET_CHARS",
      true,
      "most characters of context placed in one model prompt (UTF-16 code units)"
    ),
    Key(
      "runtime.structured_output_max_attempts",
      "SCHOLARCHAIN_RUNTIME_STRUCTURED_OUTPUT_MAX_ATTEMPTS",
      true,
      "most model calls per stage to get schema-valid structured output, first call included"
    ),
    Key(
      "runtime.path_search_max_depth",
      "SCHOLARCHAIN_RUNTIME_PATH_SEARCH_MAX_DEPTH",
      true,
      "most hops of the bounded coauthor path search (also capped by query.max_path_depth)"
    ),
    Key(
      "runtime.path_per_hop_limit",
      "SCHOLARCHAIN_RUNTIME_PATH_PER_HOP_LIMIT",
      true,
      "most neighbours read per researcher per hop of the path search"
    ),
    Key(
      "runtime.path_call_budget",
      "SCHOLARCHAIN_RUNTIME_PATH_CALL_BUDGET",
      true,
      "most graph read calls one path search may make"
    ),
    Key(
      "runtime.resolver_max_candidates",
      "SCHOLARCHAIN_RUNTIME_RESOLVER_MAX_CANDIDATES",
      true,
      "most candidate researchers the resolver returns for one name"
    ),
    Key(
      "runtime.max_graph_evidence_items",
      "SCHOLARCHAIN_RUNTIME_MAX_GRAPH_EVIDENCE_ITEMS",
      true,
      "most graph and record evidence items in one evidence bundle"
    ),
    Key(
      "runtime.max_semantic_evidence_items",
      "SCHOLARCHAIN_RUNTIME_MAX_SEMANTIC_EVIDENCE_ITEMS",
      true,
      "most semantic context items in one evidence bundle"
    ),
    Key(
      "runtime.vector_top_k",
      "SCHOLARCHAIN_RUNTIME_VECTOR_TOP_K",
      true,
      "topK of the vector query that feeds semantic context"
    ),
    Key(
      "runtime.stage_timeout_ms",
      "SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS",
      true,
      "wall-clock limit of one query stage, in milliseconds"
    ),
    // Phase 9 step 9d-cfg, additive (config_version stays 1).
    Key(
      "runtime.synthesis_prompt_budget_chars",
      "SCHOLARCHAIN_RUNTIME_SYNTHESIS_PROMPT_BUDGET_CHARS",
      true,
      "most characters of one answer-synthesis prompt, system plus rendered bundle (UTF-16 code units)"
    ),
    Key(
      "runtime.semantic_max_calls",
      "SCHOLARCHAIN_RUNTIME_SEMANTIC_MAX_CALLS",
      true,
      "most vector queries one query may make for semantic context"
    ),
    // Phase 9 D-03 Q-W1, additive (config_version stays 1).
    Key(
      "runtime.no_window_max_windows",
      "SCHOLARCHAIN_RUNTIME_NO_WINDOW_MAX_WINDOWS",
      true,
      "most served windows a question with no window may cover; the rest are listed as not covered"
    ),
    // Phase 9 step 9-0: the rag code constants promoted to configuration (Phase 8 D-05 item 3).
    // Read by Settings.ragBounds. Defaults equal the former rag constants.
    Key(
      "rag.semantic_max_items",
      "SCHOLARCHAIN_RAG_SEMANTIC_MAX_ITEMS",
      true,
      "most items in one semantic context"
    ),
    Key(
      "rag.semantic_max_item_chars",
      "SCHOLARCHAIN_RAG_SEMANTIC_MAX_ITEM_CHARS",
      true,
      "most characters one semantic context item carries"
    ),
    Key(
      "rag.semantic_max_total_chars",
      "SCHOLARCHAIN_RAG_SEMANTIC_MAX_TOTAL_CHARS",
      true,
      "most characters of text over all semantic context items"
    ),
    Key(
      "rag.semantic_max_source_chars",
      "SCHOLARCHAIN_RAG_SEMANTIC_MAX_SOURCE_CHARS",
      true,
      "longest fetched text accepted before hashing"
    ),
    Key(
      "rag.chunk_max_chars",
      "SCHOLARCHAIN_RAG_CHUNK_MAX_CHARS",
      true,
      "longest chunk of the chunking policy (UTF-16 code units)"
    ),
    Key(
      "rag.chunk_overlap_chars",
      "SCHOLARCHAIN_RAG_CHUNK_OVERLAP_CHARS",
      true,
      "overlap between consecutive chunks; non-negative, below half of rag.chunk_max_chars"
    ),
    Key(
      "rag.chunk_max_chunks",
      "SCHOLARCHAIN_RAG_CHUNK_MAX_CHUNKS",
      true,
      "most chunks one text may produce"
    ),
    Key(
      "rag.chunk_max_input_chars",
      "SCHOLARCHAIN_RAG_CHUNK_MAX_INPUT_CHARS",
      true,
      "longest normalized text accepted for chunking"
    ),
    // Phase 10 step 10-0d (integration contract C-9), additive (config_version stays 1). Deploy-time
    // values are null in the reference file; the services.* limits have safe reference defaults.
    // Read by ServicesConfig / ProfileSettings. Never a secret: ARNs and URLs are references.
    Key(
      "stores.neptune_reader_role_arn",
      "SCHOLARCHAIN_NEPTUNE_READER_ROLE_ARN",
      false,
      "read-only Neptune IAM role ARN (services profile requires it); deploy-time"
    ),
    Key(
      "stores.neptune_writer_role_arn",
      "SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN",
      false,
      "Neptune loader IAM role ARN (loader only; the services profile refuses it); deploy-time"
    ),
    Key(
      "stores.embedding_queue_url",
      "SCHOLARCHAIN_EMBEDDING_QUEUE_URL",
      false,
      "SQS embedding work queue URL (embedding worker profile requires it); deploy-time"
    ),
    Key(
      "services.api_auth_secret_arn",
      "SCHOLARCHAIN_API_AUTH_SECRET_ARN",
      false,
      "Secrets Manager ARN of the API bearer key (services profile requires it); never the secret"
    ),
    Key(
      ServicesAuthModeKey,
      "SCHOLARCHAIN_SERVICES_AUTH_MODE",
      false,
      "authentication mode, closed set; only bearer_api_key exists"
    ),
    Key(
      "services.http_port",
      "SCHOLARCHAIN_HTTP_PORT",
      false,
      "HTTP listen port, integer in [1024, 65535]"
    ),
    Key(
      "services.request_timeout_ms",
      "SCHOLARCHAIN_SERVICES_REQUEST_TIMEOUT_MS",
      false,
      "wall-clock limit of one HTTP request, ms, in [100, 600000]"
    ),
    Key(
      "services.max_concurrent_requests",
      "SCHOLARCHAIN_SERVICES_MAX_CONCURRENT_REQUESTS",
      false,
      "size of the bounded request pool, in [1, 1000]"
    ),
    Key(
      "services.async_workers",
      "SCHOLARCHAIN_SERVICES_ASYNC_WORKERS",
      false,
      "workers of the bounded async job executor, in [1, 64]"
    ),
    Key(
      "services.async_queue_capacity",
      "SCHOLARCHAIN_SERVICES_ASYNC_QUEUE_CAPACITY",
      false,
      "queued async jobs before submission is rejected, in [1, 10000]"
    ),
    Key(
      "services.sync_wait_ms",
      "SCHOLARCHAIN_SERVICES_SYNC_WAIT_MS",
      false,
      "how long a query waits before it returns a job reference, ms, in [0, 60000], <= request timeout"
    ),
    Key(
      "services.graph_page_default",
      "SCHOLARCHAIN_SERVICES_GRAPH_PAGE_DEFAULT",
      false,
      "default graph page size, in [1, 100], <= services.graph_page_max"
    ),
    Key(
      "services.graph_page_max",
      "SCHOLARCHAIN_SERVICES_GRAPH_PAGE_MAX",
      false,
      "largest graph page size, in [1, 100]; also <= query.max_graph_limit when that is set"
    ),
    Key(
      "services.port_refresh_interval_ms",
      "SCHOLARCHAIN_SERVICES_PORT_REFRESH_INTERVAL_MS",
      false,
      "interval between graph and vector port refreshes, ms, in [1000, 3600000]"
    ),
    Key(
      "services.retry_max_attempts",
      "SCHOLARCHAIN_SERVICES_RETRY_MAX_ATTEMPTS",
      false,
      "most attempts of one downstream call, first included, in [1, 10]"
    ),
    Key(
      "services.retry_backoff_ms",
      "SCHOLARCHAIN_SERVICES_RETRY_BACKOFF_MS",
      false,
      "initial retry backoff, ms, in [1, 60000], <= services.retry_backoff_max_ms"
    ),
    Key(
      "services.retry_backoff_max_ms",
      "SCHOLARCHAIN_SERVICES_RETRY_BACKOFF_MAX_MS",
      false,
      "largest retry backoff, ms, in [1, 600000]"
    ),
    Key(
      "services.breaker_failure_threshold",
      "SCHOLARCHAIN_SERVICES_BREAKER_FAILURE_THRESHOLD",
      false,
      "consecutive failures that open a circuit breaker, in [1, 100]"
    ),
    Key(
      "services.breaker_open_ms",
      "SCHOLARCHAIN_SERVICES_BREAKER_OPEN_MS",
      false,
      "how long an open circuit breaker rejects calls, ms, in [100, 3600000]"
    ),
    Key(
      "services.max_request_body_bytes",
      "SCHOLARCHAIN_SERVICES_MAX_REQUEST_BODY_BYTES",
      false,
      "largest HTTP request body, bytes, in [1024, 1048576], >= 6 x services.max_question_chars"
    ),
    Key(
      "services.max_question_chars",
      "SCHOLARCHAIN_SERVICES_MAX_QUESTION_CHARS",
      false,
      "longest question, UTF-16 code units, in [1, 100000], <= runtime.prompt_budget_chars"
    ),
    Key(
      "services.session_retention_seconds",
      "SCHOLARCHAIN_SERVICES_SESSION_RETENTION_SECONDS",
      false,
      "retention (TTL) of API query sessions, seconds, in [60, 2592000]"
    ),
    Key(
      "services.stale_refresh_min_gap_ms",
      "SCHOLARCHAIN_SERVICES_STALE_REFRESH_MIN_GAP_MS",
      false,
      "minimum gap between stale-hint port refreshes, ms, in [0, 3600000], <= port_refresh_interval_ms"
    ),
    // Phase 12 (D-03 item 4), additive (config_version stays 1). Appended after every earlier key.
    Key(
      "stores.neptune_bulk_load_role_arn",
      "SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN",
      false,
      "cluster-associated Neptune bulk-load IAM role ARN (graph loader only; the services profile refuses it); deploy-time"
    ),
    // Phase 12 D-S (D-05 item 1, M1 fix), additive (config_version stays 1). Appended last.
    Key(
      ServicesSnapshotLabelKey,
      "SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL",
      false,
      "served snapshot-set label, 1 to 8 sorted labels joined with + (services profile requires it); deploy-time"
    ),
    // Phase 13 D-02 item 8, additive (config_version stays 1). Appended last.
    Key(
      "stores.embedding_dlq_url",
      "SCHOLARCHAIN_EMBEDDING_DLQ_URL",
      false,
      "SQS dead-letter queue URL of the embedding queue (optional; embedding worker and loader); deploy-time"
    )
  ) ++ GraphLoadContract.specs.map((name, env, desc) => Key(name, env, false, desc)) :+
    // Phase 15 change set 2, additive (config_version stays 1). Appended last.
    Key(
      ServicesEvaluationEnabledKey,
      "SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED",
      false,
      "enables POST /v1/evaluation/retrieval, true or false (lowercase); default false (services profile)"
    )
  // ^ Phase 15 graph-load keys, additive (config_version stays 1).

  val byName: Map[String, Key] = keys.map(k => k.name -> k).toMap

/** Effective configuration after layering. Section readers below turn it into typed settings. */
final case class ConfigValues(entries: Map[String, ConfigEntry]):
  def get(key: String): Option[String] = entries.get(key).flatMap(_.value)
  def source(key: String): Option[ConfigSource] = entries.get(key).map(_.source)

/** Loads configuration. Precedence, lowest to highest:
  *
  *   1. reference layer: classpath `scholarchain/config/reference-v1.yaml` (placeholders only);
  *   2. file layer: the YAML-subset file named by `SCHOLARCHAIN_CONFIG_FILE`, if set;
  *   3. environment layer: each key's declared environment variable (for example
  *      `SCHOLARCHAIN_RAW_BUCKET` overrides `storage.raw_bucket`).
  *
  * A higher layer replaces a lower one per key. Both files must declare a supported
  * `config_version`; unknown keys, blank environment values, and malformed files are errors.
  * Nothing is guessed: a required key that no layer sets is reported by the section reader.
  *
  * Value hygiene (Phase 7, N1): the loader removes only leading and trailing U+0020 from a value
  * and keeps every other character. The typed section readers (Settings) reject a value that
  * contains a forbidden character (ConfigText) with an error naming the key and its environment
  * variable; Settings.checkAllValues checks every contract key at once.
  */
object ConfigLoader:
  def load(
      env: Map[String, String],
      referenceText: String,
      fileLayer: Option[(String, String)]
  ): Either[Vector[ConfigError], ConfigValues] =
    for
      ref <- layer("reference", referenceText, requireAllKeys = true)
      file <-
        fileLayer.fold[Either[Vector[ConfigError], Map[String, Option[String]]]](Right(Map.empty))(
          (origin, text) => layer(origin, text, requireAllKeys = false)
        )
      envLayer <- environment(env)
    yield
      val merged = ConfigContract.keys.map { k =>
        val entry =
          envLayer.get(k.name).map(v => ConfigEntry(Some(v), ConfigSource.Environment))
            .orElse(file.get(k.name).map(v => ConfigEntry(v, ConfigSource.File)))
            .getOrElse(ConfigEntry(ref.getOrElse(k.name, None), ConfigSource.Reference))
        k.name -> entry
      }
      ConfigValues(merged.toMap)

  /** Reads the real process environment, the classpath reference, and the optional file. */
  def loadFromSystem(): Either[Vector[ConfigError], ConfigValues] =
    val env = sys.env
    for
      ref <- readReference()
      file <- env.get(ConfigContract.ConfigFileEnvVar) match
        case None => Right(None)
        case Some(p) =>
          Try(new String(Files.readAllBytes(Paths.get(p)), UTF_8)).toEither.left
            .map(e => Vector(ConfigError(ConfigContract.ConfigFileEnvVar, cannotRead(p, e))))
            .map(t => Some(p -> t))
      values <- load(env, ref, file)
    yield values

  /** Error text for an unreadable configuration file (Phase 11 D-C4). Neither the path nor the
    * exception message (which usually repeats the path) is shown; only the exception class is.
    */
  private[config] def cannotRead(path: String, e: Throwable): String =
    // Neither the path nor the exception text is echoed (Phase 11 D-C4): the variable may hold a
    // mispasted secret, and the exception message repeats it.
    s"cannot read the configuration file named by this variable: ${e.getClass.getSimpleName}"

  /** ASCII decimal digits only (Phase 7 D-09, Q1). The JDK and Scala parsers also accept every
    * other Unicode decimal digit (for example Arabic-Indic, Devanagari, or fullwidth digits), so
    * every numeric reader checks this pattern before parsing.
    */
  private[config] val AsciiDigits: String = "^[0-9]+$"

  /** Parses `config_version`: ASCII digits only, then a supported version. */
  private[config] def parseVersion(v: String): Option[Int] =
    if v.matches(AsciiDigits) then v.toIntOption.filter(ConfigContract.SupportedVersions.contains)
    else None

  def readReference(): Either[Vector[ConfigError], String] =
    Option(getClass.getClassLoader.getResourceAsStream(ConfigContract.ReferenceResource)) match
      case None =>
        Left(Vector(ConfigError(ConfigContract.ReferenceResource, "reference file missing")))
      case Some(in) =>
        try Right(new String(in.readAllBytes(), UTF_8))
        finally in.close()

  private def layer(
      origin: String,
      text: String,
      requireAllKeys: Boolean
  ): Either[Vector[ConfigError], Map[String, Option[String]]] =
    // The origin (for example a configuration file path) appears in error keys only as a label:
    // unchanged when printable ASCII, otherwise escaped (Phase 7 D-09, m2).
    val o = ConfigText.label(origin)
    YamlSubset.parse(text, origin).flatMap { pairs =>
      val m = pairs.toMap
      val version = m.get(ConfigContract.VersionKey).flatten
      val versionErr =
        if version.flatMap(parseVersion).isDefined then Vector.empty
        else
          Vector(
            ConfigError(
              s"$o:${ConfigContract.VersionKey}",
              "unsupported or missing config_version " +
                s"(supported: ${ConfigContract.SupportedVersions.mkString(", ")}, " +
                "written with ASCII digits 0-9)"
            )
          )
      val unknown =
        m.keySet.filterNot(k => k == ConfigContract.VersionKey || ConfigContract.byName.contains(k))
          .toVector.sorted.map(k => ConfigError(s"$o:$k", "unknown configuration key"))
      val missing =
        if !requireAllKeys then Vector.empty
        else
          ConfigContract.keys.map(_.name).filterNot(m.contains)
            .map(k => ConfigError(s"$o:$k", "reference file does not declare this key"))
      val es = versionErr ++ unknown ++ missing
      if es.isEmpty then Right(m - ConfigContract.VersionKey) else Left(es)
    }

  /** Environment layer. A variable whose value has no character above U+0020 (empty, spaces, or
    * only control whitespace such as TAB or LF) is a blank error here. Otherwise only surrounding
    * U+0020 is removed: any other character, visible or not, is kept so that the typed reader
    * rejects a forbidden one (ConfigText) instead of it being silently trimmed (Phase 7, N1).
    */
  private def environment(env: Map[String, String])
      : Either[Vector[ConfigError], Map[String, String]] =
    val found = ConfigContract.keys.flatMap(k => env.get(k.envVar).map(v => k -> v))
    val blank =
      found.collect {
        case (k, v) if v.forall(_ <= ' ') =>
          ConfigError(k.envVar, "is set but blank (only spaces or control characters)")
      }
    if blank.nonEmpty then Left(blank)
    else Right(found.map((k, v) => k.name -> ConfigText.stripSpaces(v)).toMap)

// ---------------------------------------------------------------- typed sections

enum DeploymentEnvironment(val wire: String):
  case Dev extends DeploymentEnvironment("dev")
  case Staging extends DeploymentEnvironment("staging")

final case class AwsSettings(region: String, accountId: String)
final case class StorageSettings(rawBucket: String, curatedBucket: String, artifactBucket: String)

/** Vector loader tolerance (Phase 7 D-40 item 1), read by [[Settings.vectorLoad]].
  *
  * @param maxRejects
  *   the maximum number of rejected records (decode, metadata, embed or put) a vector load may have
  *   and still advance the shared current-run pointer; in [0,
  *   ConfigContract.MaxVectorRejectsCeiling].
  */
final case class VectorLoadSettings(maxRejects: Int)
final case class StoreSettings(
    neptuneEndpoint: String,
    dynamodbTablePrefix: String,
    vectorBucket: String,
    opensearchEndpoint: Option[String]
)

/** @param maxWindows
  *   the validated cap `graph.max_windows` (Phase 6 NIT-3); `windows.size <= maxWindows` always.
  */
final case class GraphSettings(
    windows: Vector[YearWindow],
    policyVersion: String,
    identityPolicyVersion: String,
    maxWindows: Int
)
final case class MatchSettings(
    policyVersion: String,
    acceptThreshold: Double,
    rejectThreshold: Double
)
final case class BridgeSettings(algorithm: String, sampleSize: Int, randomSeed: Long)
final case class ModelSettings(embeddingModelId: String, synthesisModelId: String)

/** The full identity of the embedding model (Phase 7 D-39 item 4 Q1), read by
  * [[Settings.embedding]] for a vector loader (storage) and the retriever (rag), which share this
  * type through core. `modelId` is the same value as [[ModelSettings.embeddingModelId]].
  * `dimension` is in [1, ConfigContract.MaxEmbeddingDimension].
  */
final case class EmbeddingModelSettings(
    modelId: String,
    modelVersion: String,
    dimension: Int,
    distanceMetric: EmbeddingDistanceMetric
)
final case class QueryBounds(maxGraphLimit: Int, maxVectorLimit: Int, maxPathDepth: Int)

/** Runtime bounds of a Phase 9 query (decision D-02 Q6), read by [[Settings.runtimeBounds]]. Every
  * value is a positive integer within its contract ceiling (`ConfigContract.RuntimeKeyCeilings`).
  * They are limits on cost and work, never thresholds of meaning.
  *
  * @param plannerMaxOutputTokens
  *   `runtime.planner_max_output_tokens`, default 1024
  * @param synthesisMaxOutputTokens
  *   `runtime.synthesis_max_output_tokens`, default 2048
  * @param promptBudgetChars
  *   `runtime.prompt_budget_chars`, default 12000 (UTF-16 code units of context in one prompt).
  *   This is the PLANNER's prompt budget; answer synthesis uses [[synthesisPromptBudgetChars]].
  * @param structuredOutputMaxAttempts
  *   `runtime.structured_output_max_attempts`, default 3; model calls per stage, first included
  * @param pathSearchMaxDepth
  *   `runtime.path_search_max_depth`, default 4; hops. The effective depth is also capped by
  *   `query.max_path_depth` ([[QueryBounds.maxPathDepth]]) when that key is set.
  * @param pathPerHopLimit
  *   `runtime.path_per_hop_limit`, default 25; neighbours read per researcher per hop
  * @param pathCallBudget
  *   `runtime.path_call_budget`, default 200; graph read calls per path search
  * @param resolverMaxCandidates
  *   `runtime.resolver_max_candidates`, default 5
  * @param maxGraphEvidenceItems
  *   `runtime.max_graph_evidence_items`, default 50
  * @param maxSemanticEvidenceItems
  *   `runtime.max_semantic_evidence_items`, default 8
  * @param vectorTopK
  *   `runtime.vector_top_k`, default 10
  * @param stageTimeoutMs
  *   `runtime.stage_timeout_ms`, default 30000
  * @param synthesisPromptBudgetChars
  *   `runtime.synthesis_prompt_budget_chars`, default 96000 (24,000 tokens at 4 characters per
  *   token, D-03 Q-C1), ceiling 400000; system plus rendered evidence bundle of the
  *   answer-synthesis prompt (UTF-16 code units)
  * @param semanticMaxCalls
  *   `runtime.semantic_max_calls`, default 8, ceiling 32; vector queries per query
  * @param noWindowMaxWindows
  *   `runtime.no_window_max_windows`, default 8, ceiling `QueryPlanContract.MaxWindows` (8); most
  *   served windows a question without a window covers (D-03 Q-W1)
  */
final case class RuntimeBounds(
    plannerMaxOutputTokens: Int,
    synthesisMaxOutputTokens: Int,
    promptBudgetChars: Int,
    structuredOutputMaxAttempts: Int,
    pathSearchMaxDepth: Int,
    pathPerHopLimit: Int,
    pathCallBudget: Int,
    resolverMaxCandidates: Int,
    maxGraphEvidenceItems: Int,
    maxSemanticEvidenceItems: Int,
    vectorTopK: Int,
    stageTimeoutMs: Int,
    synthesisPromptBudgetChars: Int,
    semanticMaxCalls: Int,
    noWindowMaxWindows: Int
)

/** The rag semantic-context and chunking bounds promoted from code constants to configuration
  * (Phase 8 D-05 item 3), read by [[Settings.ragBounds]]. Defaults equal the former constants:
  * `SemanticContextBounds.Default*` and `ChunkingPolicy.DefaultV1*`. The chunking policy VERSION
  * (`rag-chunking-v1`) stays a code constant: it names the algorithm, not a bound.
  *
  * Relations checked by the reader: `semanticMaxItemChars <= semanticMaxTotalChars`,
  * `semanticMaxItemChars <= semanticMaxSourceChars`, and `chunkOverlapChars * 2 < chunkMaxChars`.
  */
final case class RagBounds(
    semanticMaxItems: Int,
    semanticMaxItemChars: Int,
    semanticMaxTotalChars: Int,
    semanticMaxSourceChars: Int,
    chunkMaxChars: Int,
    chunkOverlapChars: Int,
    chunkMaxChunks: Int,
    chunkMaxInputChars: Int
)

/** Collects every error of one section instead of stopping at the first. */
private[config] final class SectionReader(values: ConfigValues):
  private val errs = Vector.newBuilder[ConfigError]
  private def fail(k: String, m: String): Unit = errs += ConfigError(k, m)

  private def envNote(k: String): String =
    ConfigContract.byName.get(k).fold("")(key => s" (env ${key.envVar})")

  private def forbidden(k: String, m: String): Unit =
    val notes = ConfigContract.byName.get(k).map(key => s"env ${key.envVar}").toVector ++
      values.source(k).map(s => s"source ${s.toString.toLowerCase}")
    fail(k, if notes.isEmpty then m else s"$m (${notes.mkString(", ")})")

  /** Every value passes ConfigText.clean first (Phase 7, N1): surrounding U+0020 is removed, and a
    * forbidden character anywhere is an error naming the key; it is never stripped or defaulted.
    */
  def str(k: String): String =
    values.get(k).map(ConfigText.clean) match
      case Some(Left(m)) => forbidden(k, m); ""
      case Some(Right(v)) if v.nonEmpty => v
      case _ => fail(k, s"required value is not set${envNote(k)}"); ""

  def optStr(k: String): Option[String] =
    values.get(k).map(ConfigText.clean) match
      case Some(Left(m)) => forbidden(k, m); None
      case Some(Right(v)) if v.nonEmpty => Some(v)
      case _ => None

  def matching(k: String, pattern: String, what: String): String =
    val v = str(k)
    if v.nonEmpty && !v.matches(pattern) then fail(k, s"must be $what${envNote(k)}")
    v

  def version(k: String): String =
    val v = str(k)
    if v.nonEmpty && !IdSyntax.isVersionToken(v) then
      fail(k, s"malformed version token${envNote(k)}")
    v

  // Numeric readers (Phase 7 D-09, Q1): the value must match an ASCII-only pattern before it is
  // parsed, because toIntOption, toLongOption, and toDoubleOption accept non-ASCII decimal digits.

  def posInt(k: String): Int =
    val v = str(k)
    (if v.matches(ConfigLoader.AsciiDigits) then v.toIntOption else None) match
      case Some(n) if n > 0 => n
      case _ if v.isEmpty => 0
      case _ =>
        fail(
          k,
          s"must be a positive integer written with ASCII digits 0-9${envNote(k)}"
        )
        0

  /** A positive ASCII-digit integer no larger than `max`; 0 when invalid or unset (an error is
    * recorded in both cases).
    */
  def boundedInt(k: String, max: Int): Int =
    val n = posInt(k)
    if n > max then
      fail(k, s"must be at most $max")
      0
    else n

  /** A non-negative ASCII-digit integer no larger than `max`; 0 when invalid or unset (an error is
    * recorded in both cases). Unlike posInt, 0 is valid.
    */
  def nonNegInt(k: String, max: Int): Int =
    val v = str(k)
    if v.isEmpty then 0
    else
      (if v.matches(ConfigLoader.AsciiDigits) then v.toIntOption else None) match
        case Some(n) if n <= max => n
        case Some(_) =>
          fail(k, s"must be at most $max")
          0
        case None =>
          fail(k, "must be a non-negative integer written with ASCII digits 0-9")
          0

  /** An ASCII-digit integer in [min, max]; 0 when invalid or unset (an error is recorded in both
    * cases). Phase 10 services keys.
    */
  def rangedInt(k: String, min: Int, max: Int): Int =
    val v = str(k)
    if v.isEmpty then 0
    else
      (if v.matches(ConfigLoader.AsciiDigits) then v.toIntOption else None) match
        case Some(n) if n >= min && n <= max => n
        case Some(_) =>
          fail(k, s"must be in [$min, $max]${envNote(k)}")
          0
        case None =>
          fail(k, s"must be an integer in [$min, $max] written with ASCII digits 0-9${envNote(k)}")
          0

  def long(k: String): Long =
    val v = str(k)
    (if v.matches(SectionReader.AsciiSignedInt) then v.toLongOption else None).getOrElse {
      if v.nonEmpty then
        fail(
          k,
          "must be a 64-bit integer written with ASCII digits 0-9 and an optional leading '-'"
        )
      0L
    }

  def unit(k: String): Double =
    val v = str(k)
    (if v.matches(SectionReader.AsciiDecimal) then v.toDoubleOption else None) match
      case Some(d) if d >= 0.0 && d <= 1.0 => d
      case _ if v.isEmpty => 0.0
      case _ =>
        fail(
          k,
          "must be a number in [0, 1] written with ASCII digits 0-9 and an optional '.' " +
            "fraction (for example 0.85)"
        )
        0.0

  def check(cond: Boolean, k: String, m: => String): Unit = if !cond then fail(k, m)

  def result[A](a: => A): Either[Vector[ConfigError], A] =
    val es = errs.result()
    if es.isEmpty then Right(a) else Left(es)

private object SectionReader:
  /** `bridge.random_seed`: ASCII digits with an optional leading '-' (Phase 7 D-09, Q1). */
  val AsciiSignedInt: String = "^-?[0-9]+$"

  /** Thresholds in [0, 1]: ASCII digits with an optional ASCII '.' fraction, no sign, no exponent,
    * no type suffix (Phase 7 D-09, Q1).
    */
  val AsciiDecimal: String = "^[0-9]+(\\.[0-9]+)?$"

object Settings:
  private[config] val Bucket = "^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$"
  private[config] val Host = "^[A-Za-z0-9.-]+(:[0-9]{1,5})?$"
  private val Window = "^([0-9]{4})-([0-9]{4})$".r

  def environment(v: ConfigValues): Either[Vector[ConfigError], DeploymentEnvironment] =
    val r = SectionReader(v)
    val s = r.str("environment")
    val env = DeploymentEnvironment.values.find(_.wire == s)
    r.check(
      s.isEmpty || env.isDefined,
      "environment",
      "must be dev or staging"
    )
    r.result(env.get)

  /** Run scope (D-04 m2). Like every key, the value first passes ConfigText.clean: leading and
    * trailing U+0020 spaces are removed, and nothing else is; a value containing a forbidden
    * character anywhere (control, format, line or paragraph separator, non-ASCII space, unpaired
    * surrogate, private-use, or unassigned code point; for example TAB, U+001F, U+0085, U+00A0,
    * U+200B, U+FEFF) is an error naming `run.scope`. The remaining value must then be exactly
    * `bounded` or `full`; anything else, including a different case or a look-alike letter, is an
    * error and never falls back to another scope. An empty or null value is reported as not set. In
    * the environment layer, a value with no character above U+0020 (for example TAB alone) is
    * already a loader error keyed by `SCHOLARCHAIN_RUN_SCOPE`.
    */
  def runScope(v: ConfigValues): Either[Vector[ConfigError], RunScope] =
    val r = SectionReader(v)
    val s = r.str("run.scope")
    val scope = if s.isEmpty then None else RunScope.parse(s).toOption
    r.check(
      s.isEmpty || scope.isDefined,
      "run.scope",
      s"must be exactly one of ${RunScope.values.map(_.wire).mkString(", ")}"
    )
    r.result(scope.get)

  def aws(v: ConfigValues): Either[Vector[ConfigError], AwsSettings] =
    val r = SectionReader(v)
    val region = r.matching("aws.region", "^[a-z]{2}(-[a-z]+)+-[0-9]$", "an AWS Region name")
    val account = r.matching("aws.account_id", "^[0-9]{12}$", "a 12-digit account ID")
    r.result(AwsSettings(region, account))

  def storage(v: ConfigValues): Either[Vector[ConfigError], StorageSettings] =
    val r = SectionReader(v)
    val raw = r.matching("storage.raw_bucket", Bucket, "an S3 bucket name")
    val curated = r.matching("storage.curated_bucket", Bucket, "an S3 bucket name")
    val artifact = r.matching("storage.artifact_bucket", Bucket, "an S3 bucket name")
    r.result(StorageSettings(raw, curated, artifact))

  /** Vector loader reject tolerance (Phase 7 D-40 item 1): `storage.vector_max_rejects`, ASCII
    * digits in [0, ConfigContract.MaxVectorRejectsCeiling]. The reference default is 0 (fail
    * closed). The real threshold is a human decision in Phase 14. Separate from [[storage]], which
    * is unchanged, so callers that need only the buckets are not made stricter.
    */
  def vectorLoad(v: ConfigValues): Either[Vector[ConfigError], VectorLoadSettings] =
    val r = SectionReader(v)
    val n = r.nonNegInt(ConfigContract.VectorMaxRejectsKey, ConfigContract.MaxVectorRejectsCeiling)
    r.result(VectorLoadSettings(n))

  def stores(v: ConfigValues): Either[Vector[ConfigError], StoreSettings] =
    val r = SectionReader(v)
    val neptune = r.matching("stores.neptune_endpoint", Host, "a host name with optional port")
    val prefix =
      r.matching("stores.dynamodb_table_prefix", "^[A-Za-z0-9_.-]{1,64}$", "a table prefix")
    val vector = r.matching("stores.vector_bucket", Bucket, "a bucket name")
    val os = r.optStr("stores.opensearch_endpoint")
    os.foreach(h =>
      r.check(
        h.matches(Host),
        "stores.opensearch_endpoint",
        "malformed host"
      )
    )
    r.result(StoreSettings(neptune, prefix, vector, os))

  /** Graph windows, policy versions, and the window-count cap (Phase 6 NIT-3).
    *
    * `graph.max_windows` must be a positive integer no larger than
    * ConfigContract.MaxWindowsCeiling; its value comes from configuration (reference default in
    * `reference-v1.yaml`). More `graph.windows` entries than the cap is an error, reported once and
    * without parsing the entries.
    */
  def graph(v: ConfigValues): Either[Vector[ConfigError], GraphSettings] =
    val r = SectionReader(v)
    val maxWindows = r.posInt(ConfigContract.MaxWindowsKey)
    r.check(
      maxWindows <= ConfigContract.MaxWindowsCeiling,
      ConfigContract.MaxWindowsKey,
      s"must be at most ${ConfigContract.MaxWindowsCeiling}"
    )
    val capOk = maxWindows > 0 && maxWindows <= ConfigContract.MaxWindowsCeiling
    val raw = r.str("graph.windows")
    val entries = raw.split(",").toVector.map(ConfigText.stripSpaces).filter(_.nonEmpty)
    val overCap = capOk && entries.size > maxWindows
    r.check(
      !overCap,
      "graph.windows",
      s"${entries.size} windows exceed ${ConfigContract.MaxWindowsKey} = $maxWindows " +
        s"(env ${ConfigContract.byName(ConfigContract.MaxWindowsKey).envVar})"
    )
    val windows = (if overCap then Vector.empty else entries).flatMap {
      case Window(a, b) =>
        val w = YearWindow(a.toInt, b.toInt)
        r.check(
          w.startYear <= w.endYear,
          "graph.windows",
          s"window ${w.key}: start year exceeds end year"
        )
        Some(w)
      case other =>
        r.check(
          false,
          "graph.windows",
          "malformed window (expected YYYY-YYYY)"
        )
        None
    }
    r.check(raw.isEmpty || overCap || windows.nonEmpty, "graph.windows", "no window given")
    r.check(windows.distinct.size == windows.size, "graph.windows", "duplicate windows")
    val policy = r.version("graph.policy_version")
    val identity = r.version("identity.policy_version")
    r.result(GraphSettings(windows, policy, identity, maxWindows))

  def matching(v: ConfigValues): Either[Vector[ConfigError], MatchSettings] =
    val r = SectionReader(v)
    val policy = r.version("match.policy_version")
    val accept = r.unit("match.accept_threshold")
    val reject = r.unit("match.reject_threshold")
    r.check(
      reject <= accept,
      "match.reject_threshold",
      "reject threshold must not exceed match.accept_threshold"
    )
    r.result(MatchSettings(policy, accept, reject))

  def bridge(v: ConfigValues): Either[Vector[ConfigError], BridgeSettings] =
    val r = SectionReader(v)
    val algorithm = r.version("bridge.algorithm")
    val sample = r.posInt("bridge.sample_size")
    val seed = r.long("bridge.random_seed")
    r.result(BridgeSettings(algorithm, sample, seed))

  def models(v: ConfigValues): Either[Vector[ConfigError], ModelSettings] =
    val r = SectionReader(v)
    val embedding = r.str("models.embedding_model_id")
    val synthesis = r.str("models.synthesis_model_id")
    r.result(ModelSettings(embedding, synthesis))

  /** The embedding model's identity (Phase 7 D-39 item 4 Q1). All four keys are required, like
    * `models.embedding_model_id`: an unset one is an error naming the key and its environment
    * variable. Only consumers that need an embedding model call this; `models` is unchanged and
    * does not read the three added keys. The dimension is ASCII digits in [1,
    * ConfigContract.MaxEmbeddingDimension]; the metric is exactly `cosine` or `euclidean`
    * (case-sensitive, no padding, no default).
    */
  def embedding(v: ConfigValues): Either[Vector[ConfigError], EmbeddingModelSettings] =
    val r = SectionReader(v)
    val id = r.str("models.embedding_model_id")
    val version = r.str("models.embedding_model_version")
    val dimension = r.boundedInt("models.embedding_dimension", ConfigContract.MaxEmbeddingDimension)
    val metricText = r.str("models.embedding_distance_metric")
    val metric =
      if metricText.isEmpty then None else EmbeddingDistanceMetric.parse(metricText).toOption
    r.check(
      metricText.isEmpty || metric.isDefined,
      "models.embedding_distance_metric",
      s"must be exactly one of ${EmbeddingDistanceMetric.values.map(_.wire).mkString(", ")}"
    )
    r.result(EmbeddingModelSettings(id, version, dimension, metric.get))

  def queryBounds(v: ConfigValues): Either[Vector[ConfigError], QueryBounds] =
    val r = SectionReader(v)
    val graphLimit = r.posInt("query.max_graph_limit")
    val vectorLimit = r.posInt("query.max_vector_limit")
    val depth = r.posInt("query.max_path_depth")
    r.result(QueryBounds(graphLimit, vectorLimit, depth))

  private def ceilinged(r: SectionReader, key: String): Int =
    r.boundedInt(key, ConfigContract.ceilingOf(key).get)

  /** Phase 9 runtime bounds (D-02 Q6): every `runtime.*` key is a positive ASCII-digit integer no
    * larger than its contract ceiling. The reference file gives each a default, so an unset key is
    * an error only if a deployment replaced it with an empty value.
    */
  def runtimeBounds(v: ConfigValues): Either[Vector[ConfigError], RuntimeBounds] =
    val r = SectionReader(v)
    val b = RuntimeBounds(
      ceilinged(r, "runtime.planner_max_output_tokens"),
      ceilinged(r, "runtime.synthesis_max_output_tokens"),
      ceilinged(r, "runtime.prompt_budget_chars"),
      ceilinged(r, "runtime.structured_output_max_attempts"),
      ceilinged(r, "runtime.path_search_max_depth"),
      ceilinged(r, "runtime.path_per_hop_limit"),
      ceilinged(r, "runtime.path_call_budget"),
      ceilinged(r, "runtime.resolver_max_candidates"),
      ceilinged(r, "runtime.max_graph_evidence_items"),
      ceilinged(r, "runtime.max_semantic_evidence_items"),
      ceilinged(r, "runtime.vector_top_k"),
      ceilinged(r, "runtime.stage_timeout_ms"),
      ceilinged(r, "runtime.synthesis_prompt_budget_chars"),
      ceilinged(r, "runtime.semantic_max_calls"),
      ceilinged(r, "runtime.no_window_max_windows")
    )
    r.result(b)

  /** Promoted rag bounds (Phase 8 D-05 item 3). Integers within their contract ceilings;
    * `rag.chunk_overlap_chars` may be 0. The relations in [[RagBounds]] are checked only when every
    * value read cleanly.
    */
  def ragBounds(v: ConfigValues): Either[Vector[ConfigError], RagBounds] =
    val r = SectionReader(v)
    val items = ceilinged(r, "rag.semantic_max_items")
    val itemChars = ceilinged(r, "rag.semantic_max_item_chars")
    val totalChars = ceilinged(r, "rag.semantic_max_total_chars")
    val sourceChars = ceilinged(r, "rag.semantic_max_source_chars")
    val chunkChars = ceilinged(r, "rag.chunk_max_chars")
    val overlap = r.nonNegInt(
      "rag.chunk_overlap_chars",
      ConfigContract.ceilingOf("rag.chunk_overlap_chars").get
    )
    val chunks = ceilinged(r, "rag.chunk_max_chunks")
    val inputChars = ceilinged(r, "rag.chunk_max_input_chars")
    // A 0 from a reader means that key already has an error (overlap may legitimately be 0).
    val semanticOk = itemChars > 0 && totalChars > 0 && sourceChars > 0
    r.check(
      !semanticOk || itemChars <= totalChars,
      "rag.semantic_max_item_chars",
      "must not exceed rag.semantic_max_total_chars"
    )
    r.check(
      !semanticOk || itemChars <= sourceChars,
      "rag.semantic_max_item_chars",
      "must not exceed rag.semantic_max_source_chars"
    )
    r.check(
      chunkChars <= 0 || overlap * 2 < chunkChars,
      "rag.chunk_overlap_chars",
      "must be below half of rag.chunk_max_chars"
    )
    r.result(RagBounds(
      items,
      itemChars,
      totalChars,
      sourceChars,
      chunkChars,
      overlap,
      chunks,
      inputChars
    ))

  /** Character hygiene of every contract key at once (Phase 7, N1): an error for each key whose
    * value contains a forbidden character (ConfigText). Unset values and format rules are left to
    * the section readers. A consumer that reads only some sections can call this to refuse a
    * configuration in which any key, read or not, carries a hidden character.
    */
  def checkAllValues(v: ConfigValues): Either[Vector[ConfigError], Unit] =
    val r = SectionReader(v)
    ConfigContract.keys.foreach(k => r.optStr(k.name))
    r.result(())
