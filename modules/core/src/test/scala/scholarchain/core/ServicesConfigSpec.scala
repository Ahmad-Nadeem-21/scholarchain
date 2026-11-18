package scholarchain.core

import java.nio.charset.StandardCharsets.UTF_8

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.*
import scholarchain.core.ids.Digest

/** Phase 10 step 10-0d (integration contract C-9, decision D-02 P-1 P-2 P-6): the `services.*`
  * keys, the five C-9 keys, and the per-runtime configuration views. All values are fictional.
  */
class ServicesConfigSpec extends AnyFunSuite:

  private lazy val reference: String =
    ConfigLoader.readReference().fold(es => fail(es.mkString), identity)

  private val SecretArn = "arn:aws:secretsmanager:xx-test-1:000000000000:secret:sc/api-key-AbCdEf"
  private val ReaderArn = "arn:aws:iam::000000000000:role/sc-neptune-reader"
  private val WriterArn = "arn:aws:iam::000000000000:role/svc/sc-neptune-loader"
  private val QueueUrl = "https://sqs.xx-test-1.amazonaws.com/000000000000/sc-embedding"

  /** Only the keys a services deployment sets: no raw bucket, match, bridge or vector_max_rejects.
    */
  private val servicesFile: String =
    s"""config_version: 1
       |aws:
       |  region: xx-test-1
       |  account_id: "000000000000"
       |storage:
       |  curated_bucket: file-curated-bucket
       |  artifact_bucket: file-artifact-bucket
       |stores:
       |  neptune_endpoint: graph.example.invalid:8182
       |  dynamodb_table_prefix: sc-test
       |  vector_bucket: file-vector-bucket
       |  neptune_reader_role_arn: $ReaderArn
       |graph:
       |  windows: "2000-2010, 2011-2020"
       |  policy_version: graph-test-v1
       |identity:
       |  policy_version: id-test-v1
       |models:
       |  embedding_model_id: test-embedding-model
       |  embedding_model_version: test-v1
       |  embedding_dimension: 1024
       |  embedding_distance_metric: cosine
       |  synthesis_model_id: test-synthesis-model
       |query:
       |  max_graph_limit: 100
       |  max_vector_limit: 5
       |  max_path_depth: 3
       |services:
       |  api_auth_secret_arn: $SecretArn
       |  snapshot_label: "snap-a+snap-b"
       |""".stripMargin

  /** A batch deployment file: everything the batch profiles use, and no services key. */
  private val batchFile: String =
    """config_version: 1
      |aws:
      |  region: xx-test-1
      |  account_id: "000000000000"
      |storage:
      |  raw_bucket: file-raw-bucket
      |  curated_bucket: file-curated-bucket
      |  artifact_bucket: file-artifact-bucket
      |graph:
      |  windows: "2000-2010"
      |  policy_version: graph-test-v1
      |identity:
      |  policy_version: id-test-v1
      |match:
      |  policy_version: er-test-v1
      |  accept_threshold: 0.9
      |  reject_threshold: 0.2
      |bridge:
      |  algorithm: test-bridge
      |  sample_size: 16
      |  random_seed: -7
      |query:
      |  max_graph_limit: 10
      |  max_vector_limit: 5
      |  max_path_depth: 3
      |""".stripMargin

  private def values(env: Map[String, String] = Map.empty, file: Option[String] = None) =
    ConfigLoader.load(env, reference, file.map("deploy.yaml" -> _))
      .fold(es => fail(es.mkString("\n")), identity)

  private def services(env: Map[String, String] = Map.empty, file: String = servicesFile) =
    ServicesConfig.load(env, reference, Some("deploy.yaml" -> file))

  private val ServicesDefaults: Vector[(String, String, Int)] = Vector(
    ("services.http_port", "SCHOLARCHAIN_HTTP_PORT", 8080),
    ("services.request_timeout_ms", "SCHOLARCHAIN_SERVICES_REQUEST_TIMEOUT_MS", 30000),
    ("services.max_concurrent_requests", "SCHOLARCHAIN_SERVICES_MAX_CONCURRENT_REQUESTS", 64),
    ("services.async_workers", "SCHOLARCHAIN_SERVICES_ASYNC_WORKERS", 4),
    ("services.async_queue_capacity", "SCHOLARCHAIN_SERVICES_ASYNC_QUEUE_CAPACITY", 32),
    ("services.sync_wait_ms", "SCHOLARCHAIN_SERVICES_SYNC_WAIT_MS", 5000),
    ("services.graph_page_default", "SCHOLARCHAIN_SERVICES_GRAPH_PAGE_DEFAULT", 25),
    ("services.graph_page_max", "SCHOLARCHAIN_SERVICES_GRAPH_PAGE_MAX", 100),
    ("services.port_refresh_interval_ms", "SCHOLARCHAIN_SERVICES_PORT_REFRESH_INTERVAL_MS", 60000),
    ("services.retry_max_attempts", "SCHOLARCHAIN_SERVICES_RETRY_MAX_ATTEMPTS", 3),
    ("services.retry_backoff_ms", "SCHOLARCHAIN_SERVICES_RETRY_BACKOFF_MS", 200),
    ("services.retry_backoff_max_ms", "SCHOLARCHAIN_SERVICES_RETRY_BACKOFF_MAX_MS", 2000),
    (
      "services.breaker_failure_threshold",
      "SCHOLARCHAIN_SERVICES_BREAKER_FAILURE_THRESHOLD",
      5
    ),
    ("services.breaker_open_ms", "SCHOLARCHAIN_SERVICES_BREAKER_OPEN_MS", 30000),
    (
      "services.max_request_body_bytes",
      "SCHOLARCHAIN_SERVICES_MAX_REQUEST_BODY_BYTES",
      32768
    ),
    ("services.max_question_chars", "SCHOLARCHAIN_SERVICES_MAX_QUESTION_CHARS", 4000),
    (
      "services.session_retention_seconds",
      "SCHOLARCHAIN_SERVICES_SESSION_RETENTION_SECONDS",
      86400
    ),
    (
      "services.stale_refresh_min_gap_ms",
      "SCHOLARCHAIN_SERVICES_STALE_REFRESH_MIN_GAP_MS",
      5000
    )
  )

  // ------------------------------------------------------------ keys: default, env, bounds

  test("every services integer key: reference default, env override, out-of-bounds refusal") {
    assert(ServicesDefaults.map(_._1) == ConfigContract.ServicesIntBounds.map(_._1))
    ServicesDefaults.zip(ConfigContract.ServicesIntBounds).foreach {
      case ((k, env, dflt), (_, lo, hi)) =>
        val key = ConfigContract.byName(k)
        assert(key.envVar == env, k)
        assert(ConfigContract.ReferenceValueAllowed.contains(k), k)
        assert(lo <= dflt && dflt <= hi, s"default of $k is outside its bounds")
        val ref = values()
        assert(
          ref.get(k) == Some(dflt.toString) && ref.source(k) == Some(ConfigSource.Reference),
          k
        )
        // the default is served when the file does not set the key
        assert(services().isRight, k)
        // out of bounds, in both directions, and malformed values
        val bad = Vector((hi.toLong + 1).toString, "x", "-1", "1.5", "٣") ++
          (if lo > 0 then Vector((lo - 1).toString) else Vector.empty)
        bad.foreach { b =>
          val r = services(Map(env -> b))
          assert(r.left.exists(_.exists(e => e.key == k)), s"$k accepted '$b'")
        }
        // the bounds themselves are accepted (a relation may still refuse the extreme: see below)
        // (the body minimum is refused by its 6 x question relation; the cross-key test covers it)
        if k != "services.max_request_body_bytes" then
          assert(!services(Map(env -> lo.toString)).left.exists(_.exists(_.key == k)), k)
    }
  }

  test("env override wins over file over reference, and reaches the typed result") {
    val r = services(
      Map("SCHOLARCHAIN_HTTP_PORT" -> "9090", "SCHOLARCHAIN_SERVICES_ASYNC_WORKERS" -> "8"),
      servicesFile + "  http_port: 7070\n  async_workers: 2\n"
    ).fold(es => fail(es.mkString("\n")), identity)
    assert(r.services.httpPort == 9090 && r.services.asyncWorkers == 8)
    assert(values(file = Some(servicesFile + "  http_port: 7070\n")).source("services.http_port") ==
      Some(ConfigSource.File))
  }

  test("reference defaults are as documented") {
    val s = services().fold(es => fail(es.mkString("\n")), _.services)
    assert(s.httpPort == 8080 && s.requestTimeoutMs == 30000 && s.maxConcurrentRequests == 64)
    assert(s.asyncWorkers == 4 && s.asyncQueueCapacity == 32 && s.syncWaitMs == 5000)
    assert(s.graphPageDefault == 25 && s.graphPageMax == 100 && s.portRefreshIntervalMs == 60000)
    assert(s.retryMaxAttempts == 3 && s.retryBackoffMs == 200 && s.retryBackoffMaxMs == 2000)
    assert(s.breakerFailureThreshold == 5 && s.breakerOpenMs == 30000)
    assert(s.maxRequestBodyBytes == 32768 && s.maxQuestionChars == 4000)
    assert(s.sessionRetentionSeconds == 86400 && s.staleRefreshMinGapMs == 5000)
    assert(s.authMode == ServicesAuthMode.BearerApiKey)
    assert(s.authSecretArn == SecretArn && s.neptuneReaderRoleArn == ReaderArn)
  }

  test("10-1d keys: env override reaches the typed result") {
    val s = services(
      Map(
        "SCHOLARCHAIN_SERVICES_MAX_REQUEST_BODY_BYTES" -> "65536",
        "SCHOLARCHAIN_SERVICES_MAX_QUESTION_CHARS" -> "8000",
        "SCHOLARCHAIN_SERVICES_SESSION_RETENTION_SECONDS" -> "3600",
        "SCHOLARCHAIN_SERVICES_STALE_REFRESH_MIN_GAP_MS" -> "0"
      )
    ).fold(es => fail(es.mkString("\n")), _.services)
    assert(s.maxRequestBodyBytes == 65536 && s.maxQuestionChars == 8000)
    assert(s.sessionRetentionSeconds == 3600 && s.staleRefreshMinGapMs == 0)
  }

  test("10-1d refusals name the key and the environment variable") {
    Vector(
      "services.max_request_body_bytes" -> "1023",
      "services.max_question_chars" -> "0",
      "services.session_retention_seconds" -> "59",
      "services.session_retention_seconds" -> "2592001",
      "services.stale_refresh_min_gap_ms" -> "3600001"
    ).foreach { (k, bad) =>
      val env = ConfigContract.byName(k).envVar
      val r = services(Map(env -> bad))
      assert(
        r.left.exists(_.exists(e => e.key == k && e.toString.contains(env))),
        s"$k $bad: $r"
      )
    }
  }

  test(
    "10-1d cross-keys: question <= planner prompt budget, body >= 6 x question, gap <= refresh"
  ) {
    def keys(r: Either[Vector[ConfigError], ServicesConfig]) = r.left.toOption.get.map(_.key)
    // question above the planner prompt budget (default 12000)
    val q = services(
      Map(
        "SCHOLARCHAIN_SERVICES_MAX_QUESTION_CHARS" -> "12001",
        "SCHOLARCHAIN_SERVICES_MAX_REQUEST_BODY_BYTES" -> "1048576"
      )
    )
    assert(keys(q) == Vector("services.max_question_chars"))
    assert(
      services(
        Map(
          "SCHOLARCHAIN_SERVICES_MAX_QUESTION_CHARS" -> "12000",
          "SCHOLARCHAIN_SERVICES_MAX_REQUEST_BODY_BYTES" -> "72000"
        )
      ).isRight
    )
    // raising the budget makes the larger question legal
    assert(
      services(
        Map(
          "SCHOLARCHAIN_RUNTIME_PROMPT_BUDGET_CHARS" -> "20000",
          "SCHOLARCHAIN_SERVICES_MAX_QUESTION_CHARS" -> "12001",
          "SCHOLARCHAIN_SERVICES_MAX_REQUEST_BODY_BYTES" -> "1048576"
        )
      ).isRight
    )
    // body below 6 x question (default question 4000 -> 24000)
    val b = services(Map("SCHOLARCHAIN_SERVICES_MAX_REQUEST_BODY_BYTES" -> "23999"))
    assert(keys(b) == Vector("services.max_request_body_bytes"))
    assert(services(Map("SCHOLARCHAIN_SERVICES_MAX_REQUEST_BODY_BYTES" -> "24000")).isRight)
    // stale gap above the refresh interval (default 60000)
    val g = services(Map("SCHOLARCHAIN_SERVICES_STALE_REFRESH_MIN_GAP_MS" -> "60001"))
    assert(keys(g) == Vector("services.stale_refresh_min_gap_ms"))
    assert(services(Map("SCHOLARCHAIN_SERVICES_STALE_REFRESH_MIN_GAP_MS" -> "60000")).isRight)
  }

  test("graph page ceiling is 100 and a page above the query cap is refused") {
    assert(ConfigContract.MaxGraphPage == 100)
    assert(services(Map("SCHOLARCHAIN_SERVICES_GRAPH_PAGE_MAX" -> "101")).isLeft)
    val r = services(Map("SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT" -> "50"))
    assert(r.left.exists(_.exists(e =>
      e.key == "services.graph_page_max" && e.message.contains(
        "query.max_graph_limit"
      ) && !e.message.contains("50")
    )))
    assert(services(Map("SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT" -> "100")).isRight)
  }

  test("relations: sync wait <= timeout, page default <= page max, backoff <= backoff max") {
    def key(r: Either[Vector[ConfigError], ServicesConfig]) = r.left.toOption.get.map(_.key)
    assert(key(services(Map("SCHOLARCHAIN_SERVICES_SYNC_WAIT_MS" -> "30001"))) ==
      Vector("services.sync_wait_ms"))
    assert(key(services(Map(
      "SCHOLARCHAIN_SERVICES_GRAPH_PAGE_DEFAULT" -> "26",
      "SCHOLARCHAIN_SERVICES_GRAPH_PAGE_MAX" -> "25"
    ))) ==
      Vector("services.graph_page_default"))
    assert(key(services(Map("SCHOLARCHAIN_SERVICES_RETRY_BACKOFF_MS" -> "2001"))) ==
      Vector("services.retry_backoff_ms"))
    assert(services(Map("SCHOLARCHAIN_SERVICES_SYNC_WAIT_MS" -> "0")).isRight)
  }

  // ------------------------------------------------------------ auth mode: closed set

  test("auth mode is a closed set with exactly bearer_api_key") {
    assert(ServicesAuthMode.values.toVector == Vector(ServicesAuthMode.BearerApiKey))
    assert(ServicesAuthMode.parse("bearer_api_key") == Right(ServicesAuthMode.BearerApiKey))
    val k = ConfigContract.byName("services.auth_mode")
    assert(k.envVar == "SCHOLARCHAIN_SERVICES_AUTH_MODE")
    assert(values().get("services.auth_mode") == Some("bearer_api_key"))
    // no "none", no test-only mode, no wrong-case or padded spelling, from env or from a file
    Vector(
      "none",
      "None",
      "NONE",
      "off",
      "disabled",
      "test",
      "test-only",
      "noop",
      "bearer",
      "Bearer_Api_Key",
      "BEARER_API_KEY",
      "bearer-api-key",
      "bearer_api_key2"
    ).foreach { m =>
      assert(ServicesAuthMode.parse(m).isLeft, m)
      val e = services(Map("SCHOLARCHAIN_SERVICES_AUTH_MODE" -> m))
      assert(e.left.exists(_.exists(_.key == "services.auth_mode")), m)
      val f = services(file = servicesFile + s"  auth_mode: $m\n")
      assert(f.left.exists(_.exists(_.key == "services.auth_mode")), m)
    }
    // an empty or null mode is not a default
    assert(services(file = servicesFile + "  auth_mode: null\n").isLeft)
  }

  // ------------------------------------------------------------ the five C-9 keys

  test("C-9 keys: names, null defaults, and no hardcoded account or Region") {
    val expected = Vector(
      "stores.neptune_reader_role_arn" -> "SCHOLARCHAIN_NEPTUNE_READER_ROLE_ARN",
      "stores.neptune_writer_role_arn" -> "SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN",
      "stores.embedding_queue_url" -> "SCHOLARCHAIN_EMBEDDING_QUEUE_URL",
      "services.api_auth_secret_arn" -> "SCHOLARCHAIN_API_AUTH_SECRET_ARN",
      "services.http_port" -> "SCHOLARCHAIN_HTTP_PORT"
    )
    val ref = values()
    expected.foreach { (k, env) =>
      assert(ConfigContract.byName(k).envVar == env, k)
    }
    expected.take(4).foreach { (k, _) =>
      assert(ref.get(k).isEmpty && !ConfigContract.ReferenceValueAllowed.contains(k), k)
    }
    // the embedding model stays unset in the reference (C-8 is a deploy-time value)
    Vector(
      "models.embedding_model_id",
      "models.embedding_model_version",
      "models.embedding_dimension",
      "models.embedding_distance_metric",
      "models.synthesis_model_id"
    ).foreach(k => assert(ref.get(k).isEmpty, k))
    assert(!reference.contains("amazon.titan") && !reference.contains("anthropic"))
  }

  test("ARN and URL shapes: valid accepted, malformed refused, env wins") {
    val okArns = Vector(
      "arn:aws:iam::123456789012:role/r",
      "arn:aws-us-gov:iam::123456789012:role/a/b/role_name+=,.@-"
    )
    okArns.foreach { a =>
      val v = values(Map("SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN" -> a))
      assert(ProfileSettings.neptuneWriterRoleArn(v) == Right(a), a)
    }
    Vector(
      "",
      "role/r",
      "arn:aws:iam::1234:role/r",
      "arn:aws:iam::123456789012:user/u",
      "arn:aws:iam::123456789012:role/",
      "arn:aws:iam::123456789012:role/x y",
      "arn:aws:secretsmanager:xx-test-1:000000000000:secret:s"
    ).filter(_.nonEmpty).foreach { a =>
      val v = values(Map("SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN" -> a))
      assert(ProfileSettings.neptuneWriterRoleArn(v).isLeft, a)
    }
    assert(ProfileSettings.neptuneWriterRoleArn(values()).left.exists(
      _.exists(_.message.contains("SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN"))
    ))
    // queue URL
    Vector(QueueUrl, QueueUrl + ".fifo", "https://sqs.us-east-1.amazonaws.com/123456789012/q-1_a")
      .foreach { u =>
        val v = values(Map("SCHOLARCHAIN_EMBEDDING_QUEUE_URL" -> u))
        assert(ProfileSettings.embeddingQueueUrl(v) == Right(u), u)
      }
    Vector(
      "http://sqs.xx-test-1.amazonaws.com/000000000000/q",
      "https://example.com/000000000000/q",
      "https://sqs.xx-test-1.amazonaws.com/0000/q",
      "https://sqs.xx-test-1.amazonaws.com/000000000000/",
      "https://sqs.xx-test-1.amazonaws.com/000000000000/q/extra",
      "sqs://q"
    ).foreach { u =>
      val v = values(Map("SCHOLARCHAIN_EMBEDDING_QUEUE_URL" -> u))
      assert(ProfileSettings.embeddingQueueUrl(v).isLeft, u)
    }
    // secret ARN (services profile)
    Vector(
      "arn:aws:secretsmanager:xx-test-1:000000000000:secret",
      "arn:aws:iam::000000000000:role/r",
      "secret-value-not-an-arn",
      "arn:aws:secretsmanager:xx-test-1:00:secret:s"
    ).foreach { a =>
      val r = services(Map("SCHOLARCHAIN_API_AUTH_SECRET_ARN" -> a))
      assert(r.left.exists(_.exists(_.key == "services.api_auth_secret_arn")), a)
    }
    assert(
      services(Map("SCHOLARCHAIN_NEPTUNE_READER_ROLE_ARN" -> "not-an-arn")).isLeft
    )
  }

  // ------------------------------------------------------------ the services view

  test("the services view boots with no Spark, Hadoop, entity-resolution or writer keys") {
    val r = services().fold(es => fail(es.mkString("\n")), identity)
    assert(r.dataPlane.curatedBucket == "file-curated-bucket")
    assert(r.graph.windows.size == 2 && r.queryBounds.maxGraphLimit == 100)
    val v = values(file = Some(servicesFile))
    // the batch-only keys are genuinely unset in this deployment
    Vector(
      "storage.raw_bucket",
      "match.policy_version",
      "match.accept_threshold",
      "bridge.algorithm",
      "bridge.sample_size",
      "bridge.random_seed",
      "stores.neptune_writer_role_arn",
      "stores.embedding_queue_url",
      "stores.opensearch_endpoint"
    )
      .foreach(k => assert(v.get(k).isEmpty, k))
    assert(Settings.matching(v).isLeft && Settings.bridge(v).isLeft && Settings.storage(v).isLeft)
    assert(RuntimeProfile.validate(RuntimeProfile.Services, v) == Right(()))
  }

  test("a services key that is missing or invalid is refused, naming key and variable") {
    def missing(drop: String): Either[Vector[ConfigError], ServicesConfig] =
      // An empty `services:` mapping would be an unknown key, so keep the section non-empty.
      val kept = if drop == "api_auth_secret_arn" then "  retry_max_attempts: 3\n" else ""
      val lines = servicesFile.linesIterator.filterNot(_.contains(drop)).mkString("\n") + "\n"
      services(file = lines + kept)
    Vector(
      "file-curated-bucket" -> "storage.curated_bucket",
      "file-artifact-bucket" -> "storage.artifact_bucket",
      "file-vector-bucket" -> "stores.vector_bucket",
      "graph.example.invalid" -> "stores.neptune_endpoint",
      "sc-test" -> "stores.dynamodb_table_prefix",
      "neptune_reader_role_arn" -> "stores.neptune_reader_role_arn",
      "api_auth_secret_arn" -> "services.api_auth_secret_arn",
      "snapshot_label" -> "services.snapshot_label",
      "windows:" -> "graph.windows",
      "graph-test-v1" -> "graph.policy_version",
      "embedding_model_id" -> "models.embedding_model_id",
      "embedding_dimension" -> "models.embedding_dimension",
      "synthesis_model_id" -> "models.synthesis_model_id",
      "max_graph_limit" -> "query.max_graph_limit",
      "region:" -> "aws.region"
    ).foreach { (needle, key) =>
      val r = missing(needle)
      assert(r.left.exists(_.exists(_.key == key)), s"$key not reported when '$needle' is dropped")
    }
    // the environment variable is named
    val e = missing("api_auth_secret_arn").left.toOption.get
    assert(e.exists(_.message.contains("SCHOLARCHAIN_API_AUTH_SECRET_ARN")))
    // invalid values of existing sections are still refused by the services view
    assert(services(Map("SCHOLARCHAIN_CURATED_BUCKET" -> "Bad_Bucket")).isLeft)
    assert(services(Map("SCHOLARCHAIN_GRAPH_WINDOWS" -> "2026-2015")).isLeft)
    assert(services(Map("SCHOLARCHAIN_EMBEDDING_DIMENSION" -> "5000")).isLeft)
    assert(services(Map("SCHOLARCHAIN_RUNTIME_VECTOR_TOP_K" -> "101")).isLeft)
    assert(services(Map("SCHOLARCHAIN_ENV" -> "prod")).isLeft)
  }

  test("the services view refuses a configured Neptune writer role: runtime graph is read-only") {
    val r = services(Map("SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN" -> WriterArn))
    assert(r.left.exists(_.exists(_.key == "stores.neptune_writer_role_arn")))
  }

  test("D-03 item 4: stores.neptune_bulk_load_role_arn name, env var, null default, loader-only") {
    val k = ConfigContract.byName("stores.neptune_bulk_load_role_arn")
    assert(k.envVar == "SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN" && !k.required)
    assert(ConfigContract.Phase12Keys == Vector(k.name, "services.snapshot_label"))
    assert(values().get(k.name).isEmpty && !ConfigContract.ReferenceValueAllowed.contains(k.name))
    assert(reference.contains("neptune_bulk_load_role_arn: null"))
    assert(reference.contains("SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN"))
    // distinct from the loader process role
    assert(k.envVar != ConfigContract.byName("stores.neptune_writer_role_arn").envVar)
    // optional at load time: nothing else requires it
    assert(Settings.checkAllValues(values()) == Right(()))
    assert(services().isRight)
    // only the loader reader requires it, naming key and variable
    assert(ProfileSettings.neptuneBulkLoadRoleArn(values()).left.exists(
      _.exists(e => e.key == k.name && e.message.contains(k.envVar))
    ))
  }

  test("D-03 item 4: bulk-load role ARN shape, env wins, services profile refuses it") {
    val role = "arn:aws:iam::123456789012:role/bulk-load"
    val ok = values(Map("SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN" -> role))
    assert(ProfileSettings.neptuneBulkLoadRoleArn(ok) == Right(role))
    Vector(
      "role/r",
      "arn:aws:iam::1234:role/r",
      "arn:aws:iam::123456789012:user/u",
      "arn:aws:iam::123456789012:role/",
      "arn:aws:secretsmanager:xx-test-1:000000000000:secret:s"
    ).foreach { a =>
      val v = values(Map("SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN" -> a))
      val es = ProfileSettings.neptuneBulkLoadRoleArn(v).left.getOrElse(Vector.empty)
      assert(es.nonEmpty, a)
      es.foreach(e => assert(!e.message.contains(a) && !e.key.contains(a), a))
    }
    val r = services(Map("SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN" -> role))
    assert(r.left.exists(_.exists(_.key == "stores.neptune_bulk_load_role_arn")))
    assert(r.left.exists(_.forall(!_.message.contains(role))))
    // the file layer carries it too
    val f = values(file =
      Some(servicesFile.replace("stores:\n", s"stores:\n  neptune_bulk_load_role_arn: $role\n"))
    )
    assert(ProfileSettings.neptuneBulkLoadRoleArn(f) == Right(role))
  }

  private val DlqUrl = "https://sqs.xx-test-1.amazonaws.com/000000000000/embedding-dlq"

  test("Phase 13 D-02 item 8: stores.embedding_dlq_url name, env var, null default, last key") {
    val k = ConfigContract.byName("stores.embedding_dlq_url")
    assert(k.envVar == "SCHOLARCHAIN_EMBEDDING_DLQ_URL" && !k.required)
    assert(ConfigContract.Phase13Keys == Vector(k.name))
    // the last Phase 13 key; Phase 15 appended its keys after it
    assert(
      ConfigContract.keys
        .map(_.name)
        .dropRight(ConfigContract.Phase15ServicesKeys.size + ConfigContract.Phase15Keys.size)
        .last == k.name
    )
    assert(values().get(k.name).isEmpty && !ConfigContract.ReferenceValueAllowed.contains(k.name))
    assert(reference.contains("embedding_dlq_url: null"))
    assert(reference.contains("SCHOLARCHAIN_EMBEDDING_DLQ_URL"))
    assert(k.envVar != ConfigContract.byName("stores.embedding_queue_url").envVar)
    // additive: config_version stays 1, and unset is valid everywhere
    assert(Settings.checkAllValues(values()) == Right(()))
    assert(services().isRight)
    // the strict reader names key and variable when unset
    assert(ProfileSettings.embeddingDlqUrl(values()).left.exists(
      _.exists(e => e.key == k.name && e.message.contains(k.envVar))
    ))
    // the optional reader treats unset as None, nothing defaulted
    assert(ProfileSettings.optionalEmbeddingDlqUrl(values()) == Right(None))
  }

  test("Phase 13 D-02 item 8: DLQ URL uses the queue URL check, env wins, never echoed") {
    val k = ConfigContract.byName("stores.embedding_dlq_url")
    Vector(DlqUrl, DlqUrl + ".fifo", "https://sqs.us-east-1.amazonaws.com/123456789012/q-1_a")
      .foreach { u =>
        val v = values(Map(k.envVar -> u))
        assert(ProfileSettings.embeddingDlqUrl(v) == Right(u), u)
        assert(ProfileSettings.optionalEmbeddingDlqUrl(v) == Right(Some(u)), u)
      }
    Vector(
      "http://sqs.xx-test-1.amazonaws.com/000000000000/q",
      "https://example.com/000000000000/q",
      "https://sqs.xx-test-1.amazonaws.com/0000/q",
      "https://sqs.xx-test-1.amazonaws.com/000000000000/",
      "https://sqs.xx-test-1.amazonaws.com/000000000000/q/extra",
      "sqs://q",
      "SECRETvalue-pasted"
    ).foreach { u =>
      val v = values(Map(k.envVar -> u))
      Vector(ProfileSettings.embeddingDlqUrl(v), ProfileSettings.optionalEmbeddingDlqUrl(v))
        .foreach { r =>
          val es = r.left.getOrElse(Vector.empty)
          assert(es.nonEmpty, u)
          es.foreach { e =>
            assert(e.key == k.name && e.message.contains(k.envVar), e.toString)
            assert(!e.message.contains(u) && !e.key.contains(u), e.toString)
          }
        }
    }
    // file layer carries it; the environment wins over the file
    val f = values(file =
      Some(servicesFile.replace("stores:\n", s"stores:\n  embedding_dlq_url: $DlqUrl\n"))
    )
    assert(ProfileSettings.embeddingDlqUrl(f) == Right(DlqUrl))
    val other = "https://sqs.xx-test-1.amazonaws.com/000000000000/other-dlq"
    val both = values(
      Map(k.envVar -> other),
      Some(servicesFile.replace("stores:\n", s"stores:\n  embedding_dlq_url: $DlqUrl\n"))
    )
    assert(ProfileSettings.embeddingDlqUrl(both) == Right(other))
  }

  test(
    "Phase 13 D-02 item 8: embedding worker accepts the DLQ optionally; services does not read it"
  ) {
    val file = "config_version: 1\naws:\n  region: xx-test-1\n  account_id: \"000000000000\"\n" +
      "storage:\n  curated_bucket: file-curated-bucket\n  artifact_bucket: file-artifact-bucket\n" +
      "models:\n  embedding_model_id: m\n  embedding_model_version: v1\n" +
      "  embedding_dimension: 1024\n  embedding_distance_metric: cosine\n" +
      "stores:\n  dynamodb_table_prefix: sc-test\n  vector_bucket: file-vector-bucket\n"
    val base = Map("SCHOLARCHAIN_EMBEDDING_QUEUE_URL" -> QueueUrl)
    val absent = values(base, Some(file))
    val present = values(base + ("SCHOLARCHAIN_EMBEDDING_DLQ_URL" -> DlqUrl), Some(file))
    val bad = values(base + ("SCHOLARCHAIN_EMBEDDING_DLQ_URL" -> "not-a-url"), Some(file))
    assert(RuntimeProfile.validate(RuntimeProfile.EmbeddingWorker, absent) == Right(()))
    assert(RuntimeProfile.validate(RuntimeProfile.EmbeddingWorker, present) == Right(()))
    val es = RuntimeProfile.validate(RuntimeProfile.EmbeddingWorker, bad).left
      .getOrElse(Vector.empty)
    assert(es.exists(_.key == "stores.embedding_dlq_url"))
    assert(es.forall(!_.message.contains("not-a-url")))
    // the services profile neither requires nor refuses it (same as the queue URL)
    assert(services(Map("SCHOLARCHAIN_EMBEDDING_DLQ_URL" -> DlqUrl)).isRight)
  }

  test("D-S: services.snapshot_label name, env var, null default, required by services only") {
    val k = ConfigContract.byName("services.snapshot_label")
    assert(k.envVar == "SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL" && !k.required)
    assert(ConfigContract.ServicesSnapshotLabelKey == k.name)
    assert(ConfigContract.Phase12Keys.last == k.name)
    // Phase 13 appended one key after it, Phase 15 appended its keys after that
    assert(
      ConfigContract.keys
        .map(_.name)
        .dropRight(ConfigContract.Phase15ServicesKeys.size + ConfigContract.Phase15Keys.size)
        .init
        .last == k.name
    )
    assert(values().get(k.name).isEmpty && !ConfigContract.ReferenceValueAllowed.contains(k.name))
    assert(reference.contains("snapshot_label: null"))
    assert(reference.contains("SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL"))
    // optional at load time and for every other profile
    assert(Settings.checkAllValues(values()) == Right(()))
    val b = values(file = Some(batchFile))
    Vector(
      RuntimeProfile.SparkJob,
      RuntimeProfile.Hadoop,
      RuntimeProfile.EntityResolution
    ).foreach(p => assert(RuntimeProfile.validate(p, b) == Right(()), p.wire))
    // the services profile requires it, naming key and variable only
    val noLabel = servicesFile.linesIterator.filterNot(_.contains("snapshot_label"))
      .mkString("\n") + "\n"
    val miss = services(file = noLabel).left.getOrElse(Vector.empty)
    assert(miss.exists(e => e.key == k.name && e.message.contains(k.envVar)))
    // typed value, file layer and environment (env wins)
    assert(services().map(_.services.snapshotLabel) == Right("snap-a+snap-b"))
    assert(
      services(Map(k.envVar -> "2024-06-01")).map(_.services.snapshotLabel) == Right("2024-06-01")
    )
  }

  test("D-S: services.snapshot_label is validated by SnapshotLabel.parseSet, never echoed") {
    val k = ConfigContract.byName("services.snapshot_label")
    val tooMany = (1 to 9).map(i => s"zq$i").mkString("+")
    Vector(
      "snap-b+snap-a", // unsorted
      "snap-a+snap-a", // duplicate
      "snap-a+",
      "+snap-a",
      "bad label",
      "-lead",
      "SECRETvalue/9x",
      tooMany
    ).foreach { bad =>
      assert(scholarchain.core.ids.SnapshotLabel.parseSet(bad).isLeft, bad)
      val es = services(Map(k.envVar -> bad)).left.getOrElse(Vector.empty)
        .filter(_.key == k.name)
      assert(es.nonEmpty, bad)
      es.foreach { e =>
        assert(e.message.contains(k.envVar), e.toString)
        assert(!e.message.contains(bad) && !e.key.contains(bad), e.toString)
      }
      val f = services(file = servicesFile.replace("snap-a+snap-b", bad))
      assert(f.left.exists(_.exists(_.key == k.name)), bad)
    }
    // an empty or null value is missing, not defaulted
    assert(services(file = servicesFile.replace("\"snap-a+snap-b\"", "null")).isLeft)
  }

  test("the services view does not echo a secret: only the ARN reference is held") {
    val r = services().fold(es => fail(es.mkString), identity)
    assert(r.services.authSecretArn.startsWith("arn:"))
    assert(ConfigContract.keys.forall(k => !k.name.toLowerCase.contains("password")))
  }

  // ------------------------------------------------------------ the other views

  test("batch profiles validate their own sections, with no services key present") {
    val v = values(file = Some(batchFile))
    assert(RuntimeProfile.validate(RuntimeProfile.SparkJob, v) == Right(()))
    assert(RuntimeProfile.validate(RuntimeProfile.Hadoop, v) == Right(()))
    assert(RuntimeProfile.validate(RuntimeProfile.EntityResolution, v) == Right(()))
    // the services view of a batch deployment is refused: it lacks the services-only keys
    assert(RuntimeProfile.validate(RuntimeProfile.Services, v).isLeft)
    // each profile still refuses its own bad key
    val bad = values(Map("SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE" -> "0"), Some(batchFile))
    assert(RuntimeProfile.validate(RuntimeProfile.SparkJob, bad).isLeft)
    val noRaw = values(file = Some(batchFile.replace("  raw_bucket: file-raw-bucket\n", "")))
    assert(RuntimeProfile.validate(RuntimeProfile.Hadoop, noRaw).isLeft)
    assert(RuntimeProfile.validate(RuntimeProfile.SparkJob, noRaw) == Right(()))
  }

  test("embedding worker profile needs the queue URL and the embedding identity, not Neptune") {
    val file = "config_version: 1\naws:\n  region: xx-test-1\n  account_id: \"000000000000\"\n" +
      "storage:\n  curated_bucket: file-curated-bucket\n  artifact_bucket: file-artifact-bucket\n" +
      "models:\n  embedding_model_id: m\n  embedding_model_version: v1\n" +
      "  embedding_dimension: 1024\n  embedding_distance_metric: cosine\n" +
      "stores:\n  dynamodb_table_prefix: sc-test\n  vector_bucket: file-vector-bucket\n"
    val noQueue = values(file = Some(file))
    val withQueue = values(Map("SCHOLARCHAIN_EMBEDDING_QUEUE_URL" -> QueueUrl), Some(file))
    assert(RuntimeProfile.validate(RuntimeProfile.EmbeddingWorker, withQueue) == Right(()))
    assert(RuntimeProfile.validate(RuntimeProfile.EmbeddingWorker, noQueue).left.exists(
      _.exists(_.key == "stores.embedding_queue_url")
    ))
  }

  test("profile set is closed and named") {
    assert(RuntimeProfile.values.map(_.wire).toVector ==
      Vector("services", "spark-job", "hadoop", "entity-resolution", "embedding-worker"))
  }

  // ------------------------------------------------------------ batch semantics unchanged

  private def sha(s: String): String = Digest.sha256Hex(s.getBytes(UTF_8))

  test("every pre-Phase-10 key, environment variable and flag is unchanged and keeps its place") {
    val later =
      ConfigContract.Phase10Keys ++ ConfigContract.Phase12Keys ++ ConfigContract.Phase13Keys ++
        ConfigContract.Phase15Keys ++ ConfigContract.Phase15ServicesKeys
    val legacy = ConfigContract.keys.filterNot(k => later.contains(k.name))
    assert(
      ConfigContract.keys.take(legacy.size) == legacy,
      "new keys must be appended after old ones"
    )
    assert(ConfigContract.keys.drop(legacy.size).map(_.name) == later)
    val text = legacy.map(k => s"${k.name}|${k.envVar}|${k.required}").mkString("\n")
    assert(legacy.size == 53, s"legacy key count ${legacy.size}")
    assert(sha(text) == LegacyKeyDigest, s"legacy key table digest ${sha(text)}")
  }

  test("batch typed settings, and any digest taken over them, do not depend on services keys") {
    def snapshot(v: ConfigValues): String =
      List(
        Settings.runScope(v),
        Settings.graph(v),
        Settings.bridge(v),
        Settings.queryBounds(v),
        Settings.matching(v),
        Settings.storage(v),
        Settings.runtimeBounds(v)
      ).mkString("\n")
    val plain = values(file = Some(batchFile))
    val noisy = values(
      Map(
        "SCHOLARCHAIN_HTTP_PORT" -> "9000",
        "SCHOLARCHAIN_SERVICES_ASYNC_WORKERS" -> "9",
        "SCHOLARCHAIN_SERVICES_AUTH_MODE" -> "bearer_api_key",
        "SCHOLARCHAIN_API_AUTH_SECRET_ARN" -> SecretArn,
        "SCHOLARCHAIN_NEPTUNE_READER_ROLE_ARN" -> ReaderArn,
        "SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN" -> WriterArn,
        "SCHOLARCHAIN_EMBEDDING_QUEUE_URL" -> QueueUrl
      ),
      Some(batchFile)
    )
    assert(sha(snapshot(plain)) == sha(snapshot(noisy)))
    assert(Settings.checkAllValues(noisy) == Right(()))
    // exact legacy values still hold
    assert(Settings.bridge(plain) == Right(BridgeSettings("test-bridge", 16, -7L)))
    assert(Settings.queryBounds(plain) == Right(QueryBounds(10, 5, 3)))
    assert(Settings.matching(plain) == Right(MatchSettings("er-test-v1", 0.9, 0.2)))
    assert(Settings.storage(plain).map(_.rawBucket) == Right("file-raw-bucket"))
  }

  test("existing loaders still require nothing new: the old readers ignore the new keys") {
    val v = values(file = Some(batchFile))
    assert(Settings.stores(v).isLeft) // unchanged: neptune endpoint etc. still required there
    assert(Settings.stores(values(file =
      Some(servicesFile)
    )).map(_.opensearchEndpoint) == Right(None))
    assert(Settings.vectorLoad(v) == Right(VectorLoadSettings(0)))
  }

  private val LegacyKeyDigest = "af024236c4a79f93b07cdea374f8e66a63a727b9b65716f4f52384e0cd20d151"
