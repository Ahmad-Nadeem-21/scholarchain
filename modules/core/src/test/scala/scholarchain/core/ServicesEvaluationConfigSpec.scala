package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.*

/** Phase 15 change set 2: `services.evaluation_enabled`. FIXTURE results only (synthetic values).
  */
class ServicesEvaluationConfigSpec extends AnyFunSuite:

  private val Key = "services.evaluation_enabled"
  private val Env = "SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED"

  private lazy val reference: String =
    ConfigLoader.readReference().fold(es => fail(es.mkString), identity)

  private val file: String =
    """config_version: 1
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
      |  neptune_reader_role_arn: arn:aws:iam::000000000000:role/sc-neptune-reader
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
      |  api_auth_secret_arn: arn:aws:secretsmanager:xx-test-1:000000000000:secret:sc/api-key-AbCdEf
      |  snapshot_label: "snap-a+snap-b"
      |""".stripMargin

  private def cfg(env: Map[String, String] = Map.empty, text: String = file) =
    ServicesConfig.load(env, reference, Some("deploy.yaml" -> text))

  test("name, env var, optional, appended last, version stays 1") {
    val k = ConfigContract.byName(Key)
    assert(k.envVar == Env && !k.required)
    assert(ConfigContract.Phase15ServicesKeys == Vector(Key))
    assert(ConfigContract.keys.last.name == Key)
    assert(ConfigContract.keys.map(_.name).count(_ == Key) == 1)
    assert(ConfigContract.ReferenceValueAllowed.contains(Key))
    assert(ConfigContract.SupportedVersions == Set(1))
    assert(reference.contains("evaluation_enabled: false") && reference.contains(Env))
  }

  test("default is false") {
    assert(cfg().map(_.services.evaluationEnabled) == Right(false))
  }

  test("environment true and false") {
    assert(cfg(Map(Env -> "true")).map(_.services.evaluationEnabled) == Right(true))
    assert(cfg(Map(Env -> "false")).map(_.services.evaluationEnabled) == Right(false))
  }

  test("file layer true, environment overrides it") {
    val withTrue = file.replace("services:\n", "services:\n  evaluation_enabled: true\n")
    assert(cfg(text = withTrue).map(_.services.evaluationEnabled) == Right(true))
    assert(
      cfg(Map(Env -> "false"), withTrue).map(_.services.evaluationEnabled) == Right(false)
    )
  }

  test("any other spelling is a ConfigError naming key and variable, never the value") {
    val bad = Vector("TRUE", "True", "FALSE", "yes", "no", "1", "0", "on", "off", "truee", " ", "")
    bad.foreach { b =>
      val r = cfg(Map(Env -> b))
      val es = r.left.getOrElse(Vector.empty).filter(_.key == Key)
      if b.trim.isEmpty then
        // blank values are not a spelling: they fall back to unset handling, never to true
        assert(r.map(_.services.evaluationEnabled) != Right(true), s"[$b]")
      else
        assert(es.nonEmpty, s"[$b] not rejected")
        es.foreach { e =>
          assert(e.message.contains(Env), e.toString)
          val text = e.key + " | " + e.message
          if b.length >= 4 then assert(!text.contains(b), s"[$b] echoed: $text")
        }
    }
    val secretShaped = "AKIAHOSTILE0123456789SECRETPASTE"
    val es = cfg(Map(Env -> secretShaped)).left.getOrElse(Vector.empty).filter(_.key == Key)
    assert(es.nonEmpty)
    es.foreach(e => assert(!(e.key + e.message).contains("AKIAHOSTILE"), e.toString))
  }

  test("a hidden character is rejected through the services reader") {
    val hidden = "tr" + 0x200b.toChar + "ue"
    val es = cfg(Map(Env -> hidden)).left.getOrElse(Vector.empty)
    assert(es.exists(_.key == Key))
    assert(Settings.checkAllValues(
      ConfigLoader.load(Map(Env -> hidden), reference, None).toOption.get
    ).left.map(_.map(_.key)) == Left(Vector(Key)))
  }

  test("the other services settings are unchanged when the key is set") {
    val a = cfg().toOption.get.services
    val b = cfg(Map(Env -> "true")).toOption.get.services
    assert(a.copy(evaluationEnabled = true) == b)
  }
