package scholarchain.tests.adversarial

import java.io.{ByteArrayOutputStream, PrintStream}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigError, ConfigLoader, ServicesConfig}
import scholarchain.core.modelcall.DeterministicTextEmbedder
import scholarchain.services.{Main, ServiceClock, ServiceComposition}
import scholarchain.services.query.StaleBound
import scholarchain.services.resilience.Resilience
import scholarchain.tests.support.*

/** T-C category 21: configuration omissions and wrong values, across `core` and `services`. The
  * module tests of `core` (`ServicesConfigSpec`) check the loader. These tests check what a
  * deployment gets:
  *
  *   - every key of a complete services deployment file is removed, one at a time: a key that has
  *     no reference default must be refused, naming the key and its environment variable, and no
  *     other value of the file may appear in the message;
  *   - a value that is the wrong kind of thing, including something that looks like a secret pasted
  *     into the wrong variable, is refused and never echoed;
  *   - `Main` (the process entry) turns a refusal into exit 2 and names keys only;
  *   - the extreme legal values of the services keys give a composition that can be built, and a
  *     stale bound that neither overflows nor passes the retention;
  *   - the composition refuses an embedder that is not the configured model.
  */
class ServicesConfigOmissionSpec extends AnyFunSuite:

  /** (section, key, value) of a complete services deployment file, in file order. */
  private val Deploy: Vector[(String, String, String)] = Vector(
    ("aws", "region", "xx-test-1"),
    ("aws", "account_id", "\"000000000000\""),
    ("storage", "curated_bucket", "sc-test-curated"),
    ("storage", "artifact_bucket", "sc-test-artifacts"),
    ("stores", "neptune_endpoint", "graph.example.invalid:8182"),
    ("stores", "dynamodb_table_prefix", "sc-test"),
    ("stores", "vector_bucket", "sc-test-vectors"),
    ("stores", "neptune_reader_role_arn", "arn:aws:iam::000000000000:role/sc-neptune-reader"),
    ("graph", "windows", "\"2015-2019, 2020-2024\""),
    ("graph", "policy_version", "graph-test-v1"),
    ("identity", "policy_version", "id-test-v1"),
    ("models", "embedding_model_id", "p9-embed-model"),
    ("models", "embedding_model_version", "v1"),
    ("models", "embedding_dimension", "8"),
    ("models", "embedding_distance_metric", "cosine"),
    ("models", "synthesis_model_id", "test-synthesis-model"),
    ("query", "max_graph_limit", "100"),
    ("query", "max_vector_limit", "30"),
    ("query", "max_path_depth", "6"),
    (
      "services",
      "api_auth_secret_arn",
      "arn:aws:secretsmanager:xx-test-1:000000000000:secret:sc/api-key-AbCdEf"
    ),
    ("services", "snapshot_label", "snap-a+snap-b")
  )

  private def render(rows: Vector[(String, String, String)]): String =
    val sb = new StringBuilder("config_version: 1\n")
    rows.map(_._1).distinct.foreach { s =>
      sb ++= s"$s:\n"
      rows.filter(_._1 == s).foreach((_, k, v) => sb ++= s"  $k: $v\n")
    }
    sb.toString

  private def load(
      rows: Vector[(String, String, String)] = Deploy,
      env: Map[String, String] = Map.empty
  ): Either[Vector[ConfigError], ServicesConfig] =
    ServicesConfig.load(env, ServicesRig.reference, Some("deploy.yaml" -> render(rows)))

  private def referenceValue(key: String): Option[String] =
    ConfigLoader.load(Map.empty, ServicesRig.reference, None).toOption.flatMap(_.get(key))

  test("21. non-vacuity: the complete file loads and every value in it reaches the typed result") {
    val c = load().fold(es => fail(es.mkString("\n")), identity)
    assert(
      c.dataPlane.curatedBucket == "sc-test-curated" && c.dataPlane.vectorBucket == "sc-test-vectors"
    )
    assert(c.neptuneEndpoint == "graph.example.invalid:8182" && c.embedding.dimension == 8)
    assert(c.services.authSecretArn.endsWith("api-key-AbCdEf"))
  }

  // keys the services view never reads, so omitting them is not an error (none today: even
  // identity.policy_version is required by the services view)
  private val NotReadByServices = Set.empty[String]

  test(
    "21. omitting any one key of the deployment is refused when it has no default, naming the key and its variable"
  ) {
    Deploy.foreach { (section, key, _) =>
      val name = s"$section.$key"
      val r = load(Deploy.filterNot(x => x._1 == section && x._2 == key))
      val defaulted = referenceValue(name).isDefined
      if defaulted || NotReadByServices.contains(name) then
        assert(
          r.isRight,
          s"$name has a default or is unused but its omission is refused: ${r.left.toOption}"
        )
      else
        val es = r.left.getOrElse(fail(s"$name was omitted and the services view still booted"))
        val named = es.filter(_.key == name)
        assert(named.nonEmpty, s"$name: errors name ${es.map(_.key)}")
        assert(
          named.exists(_.message.contains("SCHOLARCHAIN_")),
          s"$name: the message does not name the environment variable: ${named.map(_.message)}"
        )
        // no other value of the file is repeated in any message
        val values = Deploy.filterNot(_._2 == key).map(_._3.replace("\"", "")).filter(_.length >= 6)
        val text = es.map(_.toString).mkString("\n")
        values.foreach(v => assert(!text.contains(v), s"$name: the message repeats the value '$v'"))
    }
  }

  test(
    "21. a malformed snapshot label is refused naming the key and never echoed; a valid set loads"
  ) {
    val bad =
      Vector("snap-b+snap-a", "snap-a+snap-a", "snap HOSTILE9/x", "", "+", "a+b+c+d+e+f+g+h+i")
    bad.foreach { v =>
      val r = load(env = Map("SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL" -> v))
      val es = r.left.getOrElse(fail(s"snapshot label '$v' was accepted"))
      assert(
        es.exists(e =>
          e.key == "services.snapshot_label" || e.key == "SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL"
        ),
        s"'$v': errors name ${es.map(_.key)}"
      )
      if v.length >= 6 then
        assert(!es.map(_.toString).mkString("\n").contains(v), s"'$v' is echoed: $es")
    }
    assert(load(env = Map("SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL" -> "snap-a")).isRight)
  }

  test("21. omitting a whole section is refused, with every missing key reported together") {
    val r = load(Deploy.filterNot(_._1 == "stores"))
    val es = r.left.getOrElse(fail("a deployment without the stores section booted"))
    val keys = es.map(_.key).toSet
    assert(
      Set(
        "stores.neptune_endpoint",
        "stores.dynamodb_table_prefix",
        "stores.vector_bucket",
        "stores.neptune_reader_role_arn"
      ).subsetOf(keys),
      keys.toString
    )
  }

  test(
    "21. an empty environment and no file: refused, never booted on defaults, and no secret-shaped text in the errors"
  ) {
    val r = ServicesConfig.load(Map.empty, ServicesRig.reference, None)
    val es = r.left.getOrElse(fail("the services view booted with no deployment at all"))
    assert(es.map(_.key).contains("services.api_auth_secret_arn"))
    assert(es.map(_.key).contains("stores.neptune_endpoint"))
    assert(es.forall(e => !e.message.matches("(?s).*(AKIA|BEGIN|password|Bearer).*")), es.toString)
  }

  // a value pasted into the wrong variable: an API key or access key where an ARN belongs
  private val Pasted = "AKIAHOSTILE0123456789SECRETPASTE"

  test(
    "21. a secret pasted into an ARN, bucket, endpoint or table-prefix variable is refused and never echoed"
  ) {
    val envs = Vector(
      "SCHOLARCHAIN_API_AUTH_SECRET_ARN" -> "services.api_auth_secret_arn",
      "SCHOLARCHAIN_NEPTUNE_READER_ROLE_ARN" -> "stores.neptune_reader_role_arn",
      "SCHOLARCHAIN_NEPTUNE_ENDPOINT" -> "stores.neptune_endpoint",
      "SCHOLARCHAIN_CURATED_BUCKET" -> "storage.curated_bucket",
      "SCHOLARCHAIN_VECTOR_BUCKET" -> "stores.vector_bucket",
      "SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX" -> "stores.dynamodb_table_prefix"
    )
    val echoed = envs.flatMap { (env, key) =>
      val hostile = s"$Pasted/${"x" * 20} secret=$Pasted"
      val r = load(env = Map(env -> hostile))
      val es = r.left.getOrElse(fail(s"$env accepted '$hostile'"))
      assert(es.exists(_.key == key), s"$env: errors name ${es.map(_.key)}")
      val text = es.map(_.toString).mkString("\n")
      Option.when(text.contains(Pasted))(s"$env: $text")
    }
    assert(
      echoed.isEmpty,
      s"KNOWN DEFECT D-C4: ${echoed.size} of ${envs.size} variables echo the refused value: ${echoed.mkString(" || ")}"
    )
  }

  test(
    "21. wrong kinds of value for the numeric services keys are refused with the key (or the blank variable) named"
  ) {
    val bad = Vector("12abc", "1e3", "0x10", "", " ", "+5", "99999999999999999999", "5.0")
    Vector(
      "SCHOLARCHAIN_SERVICES_REQUEST_TIMEOUT_MS" -> "services.request_timeout_ms",
      "SCHOLARCHAIN_SERVICES_RETRY_MAX_ATTEMPTS" -> "services.retry_max_attempts",
      "SCHOLARCHAIN_SERVICES_BREAKER_OPEN_MS" -> "services.breaker_open_ms",
      "SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS" -> "runtime.stage_timeout_ms",
      "SCHOLARCHAIN_RUNTIME_STRUCTURED_OUTPUT_MAX_ATTEMPTS" -> "runtime.structured_output_max_attempts",
      "SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT" -> "query.max_graph_limit"
    ).foreach { (env, key) =>
      bad.foreach { v =>
        val r = load(env = Map(env -> v))
        r match
          case Left(es) =>
            // a blank environment value is refused under the variable's own name
            assert(
              es.exists(e => e.key == key || (v.trim.isEmpty && e.key == env)),
              s"$env='$v': errors name ${es.map(_.key)}"
            )
          case Right(c) =>
            // a form the loader normalizes to a legal number must give a legal number, not a surprise
            assert(v.trim == "+5" || v == "5.0", s"$env='$v' was accepted: $c")
      }
    }
  }

  test(
    "21. ceilings: one above the largest legal value is refused for the runtime keys that bound a call"
  ) {
    Vector(
      "SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS" -> "600001",
      "SCHOLARCHAIN_RUNTIME_STRUCTURED_OUTPUT_MAX_ATTEMPTS" -> "11",
      "SCHOLARCHAIN_SERVICES_REQUEST_TIMEOUT_MS" -> "600001",
      "SCHOLARCHAIN_SERVICES_RETRY_MAX_ATTEMPTS" -> "11",
      "SCHOLARCHAIN_SERVICES_MAX_CONCURRENT_REQUESTS" -> "1001",
      "SCHOLARCHAIN_SERVICES_ASYNC_WORKERS" -> "65",
      "SCHOLARCHAIN_SERVICES_SESSION_RETENTION_SECONDS" -> "2592001",
      "SCHOLARCHAIN_SERVICES_BREAKER_FAILURE_THRESHOLD" -> "101"
    ).foreach { (env, v) =>
      assert(load(env = Map(env -> v)).isLeft, s"$env=$v was accepted")
    }
  }

  test(
    "21. the extreme legal values give a composition that builds, and a stale bound that is positive and within the retention"
  ) {
    val extremes = Vector(
      Map(
        "SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS" -> "600000",
        "SCHOLARCHAIN_RUNTIME_STRUCTURED_OUTPUT_MAX_ATTEMPTS" -> "10",
        ServicesRig.svc("REQUEST_TIMEOUT_MS", 600000),
        ServicesRig.svc("SESSION_RETENTION_SECONDS", 2592000),
        ServicesRig.svc("RETRY_MAX_ATTEMPTS", 10),
        ServicesRig.svc("MAX_CONCURRENT_REQUESTS", 1000),
        ServicesRig.svc("ASYNC_WORKERS", 64)
      ),
      Map(
        "SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS" -> "1",
        "SCHOLARCHAIN_RUNTIME_STRUCTURED_OUTPUT_MAX_ATTEMPTS" -> "1",
        ServicesRig.svc("REQUEST_TIMEOUT_MS", 100),
        ServicesRig.svc("SYNC_WAIT_MS", 0),
        ServicesRig.svc("SESSION_RETENTION_SECONDS", 60),
        ServicesRig.svc("RETRY_MAX_ATTEMPTS", 1),
        ServicesRig.svc("MAX_CONCURRENT_REQUESTS", 1),
        ServicesRig.svc("ASYNC_WORKERS", 1),
        ServicesRig.svc("ASYNC_QUEUE_CAPACITY", 1)
      )
    )
    extremes.foreach { env =>
      val c = ServicesConfig.load(env, ServicesRig.reference, Some("deploy.yaml" -> render(Deploy)))
        .fold(es => fail(s"$env: ${es.mkString("; ")}"), identity)
      val s = StaleBound.of(c).seconds
      assert(s >= 1 && s <= c.services.sessionRetentionSeconds, s"$env: stale bound $s")
      val res = new Resilience(
        c.services,
        math.min(c.runtime.stageTimeoutMs.toLong, c.services.requestTimeoutMs.toLong),
        ServiceClock.system
      )
      try
        assert(res.callTimeoutMs >= 1L)
        assert(res.breakers.size == 5)
      finally res.close()
    }
  }

  test(
    "21. the composition refuses an embedder that is not the configured model, naming no credential"
  ) {
    val rig = new ServicesRig()
    try
      val other = new DeterministicTextEmbedder(ServicesRig.OtherEmbedModel)
      val r = ServiceComposition.build(rig.config, rig.ports.copy(embedder = other))
      val ps = r.left.getOrElse(fail("a composition with the wrong embedder was built"))
      assert(ps.exists(_.toLowerCase.contains("embed")), ps.toString)
      assert(
        ps.forall(p => !p.contains("arn:aws") && !p.contains(SvcKeys.AliceSecret)),
        ps.toString
      )
    finally rig.close()
  }

  test(
    "21. Main: a refused configuration exits 2 and prints key names only; a good one does not boot without adapters"
  ) {
    val secret = s"$Pasted-in-arn"
    val bad = load(env = Map("SCHOLARCHAIN_API_AUTH_SECRET_ARN" -> secret))
    val err = new ByteArrayOutputStream
    val old = System.err
    val code =
      try
        System.setErr(new PrintStream(err, true, "UTF-8"))
        Main.run(bad.map(_ => ()))
      finally System.setErr(old)
    assert(code == Main.ExitConfig && code == 2)
    val text = err.toString("UTF-8")
    assert(text.contains("services.api_auth_secret_arn"), text)
    assert(
      !text.contains(secret) && !text.contains(Pasted),
      s"the process output echoes the value: $text"
    )
    // a valid configuration does not start a server in this build: it exits 3, and says why
    assert(Main.run(load().map(_ => ())) == Main.ExitNoAdapters)
  }
