package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.*
import scholarchain.core.model.{RunScope, YearWindow}

/** Configuration contract tests. All values below are fictional test placeholders. */
class ConfigSpec extends AnyFunSuite:

  private lazy val reference: String =
    ConfigLoader.readReference().fold(es => fail(es.mkString), identity)

  /** A complete deployment file with fictional values. */
  private val deploymentFile: String =
    """config_version: 1
      |environment: staging
      |aws:
      |  region: xx-test-1
      |  account_id: "000000000000"
      |storage:
      |  raw_bucket: file-raw-bucket
      |  curated_bucket: file-curated-bucket
      |  artifact_bucket: file-artifact-bucket
      |stores:
      |  neptune_endpoint: graph.example.invalid:8182
      |  dynamodb_table_prefix: sc-test
      |  vector_bucket: file-vector-bucket
      |graph:
      |  windows: "2000-2010, 2011-2020"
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
      |models:
      |  embedding_model_id: test-embedding-model
      |  synthesis_model_id: 'test-synthesis-model'
      |query:
      |  max_graph_limit: 10
      |  max_vector_limit: 5
      |  max_path_depth: 3
      |""".stripMargin

  private def load(
      env: Map[String, String] = Map.empty,
      file: Option[String] = Some(deploymentFile)
  ) =
    ConfigLoader.load(env, reference, file.map("deploy.yaml" -> _))

  private def values(
      env: Map[String, String] = Map.empty,
      file: Option[String] = Some(deploymentFile)
  ) =
    load(env, file).fold(es => fail(es.mkString("\n")), identity)

  // ------------------------------------------------------------ reference file

  test("reference file is on the classpath and declares exactly the contract keys") {
    val pairs = YamlSubset.parse(reference, "reference").fold(es => fail(es.mkString), identity)
    val keys = pairs.map(_._1).toSet
    assert(keys == ConfigContract.keys.map(_.name).toSet + ConfigContract.VersionKey)
  }

  test(
    "reference file hardcodes no deployment value: only version, environment, scope, window cap"
  ) {
    val pairs = YamlSubset.parse(reference, "reference").fold(es => fail(es.mkString), identity)
    val withValues = pairs.collect { case (k, Some(_)) => k }.toSet
    assert(withValues == ConfigContract.ReferenceValueAllowed)
    assert(pairs.toMap.apply("environment") == Some("dev"))
    assert(pairs.toMap.apply("run.scope") == Some("bounded"))
    assert(pairs.toMap.apply("graph.max_windows") == Some("64"))
  }

  test("every contract key has a distinct SCHOLARCHAIN_ environment variable") {
    val envs = ConfigContract.keys.map(_.envVar)
    assert(envs.distinct.size == envs.size)
    assert(envs.forall(_.startsWith("SCHOLARCHAIN_")))
  }

  test("raw bucket uses the dataset manifest's variable name SCHOLARCHAIN_RAW_BUCKET") {
    assert(ConfigContract.byName("storage.raw_bucket").envVar == "SCHOLARCHAIN_RAW_BUCKET")
    val v = values(Map("SCHOLARCHAIN_RAW_BUCKET" -> "env-raw-bucket"))
    assert(Settings.storage(v).map(_.rawBucket) == Right("env-raw-bucket"))
  }

  // ------------------------------------------------------------ precedence

  test("precedence: environment over file over reference") {
    val refOnly = values(file = None)
    assert(refOnly.get("environment") == Some("dev"))
    assert(refOnly.source("environment") == Some(ConfigSource.Reference))

    val withFile = values()
    assert(withFile.get("environment") == Some("staging"))
    assert(withFile.source("environment") == Some(ConfigSource.File))

    val withEnv = values(Map("SCHOLARCHAIN_ENV" -> "dev"))
    assert(withEnv.get("environment") == Some("dev"))
    assert(withEnv.source("environment") == Some(ConfigSource.Environment))
  }

  test("a fully configured deployment yields every typed section") {
    val v = values()
    assert(Settings.environment(v) == Right(DeploymentEnvironment.Staging))
    assert(Settings.aws(v) == Right(AwsSettings("xx-test-1", "000000000000")))
    assert(Settings.storage(v).map(_.curatedBucket) == Right("file-curated-bucket"))
    assert(Settings.stores(v).map(_.opensearchEndpoint) == Right(None))
    assert(
      Settings.graph(v) ==
        Right(GraphSettings(
          Vector(YearWindow(2000, 2010), YearWindow(2011, 2020)),
          "graph-test-v1",
          "id-test-v1",
          64
        ))
    )
    assert(Settings.matching(v) == Right(MatchSettings("er-test-v1", 0.9, 0.2)))
    assert(Settings.bridge(v) == Right(BridgeSettings("test-bridge", 16, -7L)))
    assert(Settings.models(v) == Right(ModelSettings(
      "test-embedding-model",
      "test-synthesis-model"
    )))
    assert(Settings.queryBounds(v) == Right(QueryBounds(10, 5, 3)))
  }

  test("required values that no layer sets are reported with their environment variable") {
    val v = values(file = None)
    val errs = Settings.storage(v).left.toOption.get
    assert(errs.map(_.key).toSet == Set(
      "storage.raw_bucket",
      "storage.curated_bucket",
      "storage.artifact_bucket"
    ))
    assert(errs.exists(_.message.contains("SCHOLARCHAIN_RAW_BUCKET")))
    assert(Settings.models(v).isLeft && Settings.bridge(v).isLeft && Settings.graph(v).isLeft)
    assert(Settings.environment(v) == Right(DeploymentEnvironment.Dev))
  }

  // ------------------------------------------------------------ run scope (D-04 m2)

  private def scopeFile(value: String): Option[String] =
    Some(s"config_version: 1\nrun:\n  scope: $value\n")

  test("run scope key is run.scope with environment variable SCHOLARCHAIN_RUN_SCOPE") {
    val k = ConfigContract.byName("run.scope")
    assert(k.envVar == "SCHOLARCHAIN_RUN_SCOPE")
    assert(k.required)
  }

  test("run scope defaults to bounded from the reference file, not from code") {
    val v = values(file = None)
    assert(v.get("run.scope") == Some("bounded"))
    assert(v.source("run.scope") == Some(ConfigSource.Reference))
    assert(Settings.runScope(v) == Right(RunScope.Bounded))
    // A reference layer without a value gives no scope at all: the default lives only in the file.
    val noDefault = reference.replace("scope: bounded", "scope: null")
    assert(noDefault != reference)
    val nv = ConfigLoader.load(Map.empty, noDefault, None).fold(es => fail(es.mkString), identity)
    val errs = Settings.runScope(nv).left.toOption.get
    assert(errs.map(_.key) == Vector("run.scope"))
    assert(errs.head.message.contains("SCHOLARCHAIN_RUN_SCOPE"))
  }

  test("run scope precedence: environment over file over reference") {
    val fromFile = values(file = scopeFile("full"))
    assert(fromFile.source("run.scope") == Some(ConfigSource.File))
    assert(Settings.runScope(fromFile) == Right(RunScope.Full))

    val fromEnv = values(Map("SCHOLARCHAIN_RUN_SCOPE" -> "bounded"), scopeFile("full"))
    assert(fromEnv.source("run.scope") == Some(ConfigSource.Environment))
    assert(Settings.runScope(fromEnv) == Right(RunScope.Bounded))

    val envOnly = values(Map("SCHOLARCHAIN_RUN_SCOPE" -> "full"), None)
    assert(Settings.runScope(envOnly) == Right(RunScope.Full))
  }

  test("run scope rejects unknown and wrong-case values from env and file, never defaulting") {
    val bad = Vector("Bounded", "BOUNDED", "Full", "FULL", "partial", "sample", "full-run")
    bad.foreach { b =>
      val fromEnv = Settings.runScope(values(Map("SCHOLARCHAIN_RUN_SCOPE" -> b), None))
      // D-C4: the key and the reason are named; the rejected value is not echoed.
      assert(
        fromEnv.left.exists(
          _.exists(e =>
            e.key == "run.scope" && e.message.contains("exactly one of bounded, full") &&
              !e.message.contains("\"" + b + "\"")
          )
        ),
        b
      )
      assert(Settings.runScope(values(file = scopeFile(b))).isLeft, s"file accepted '$b'")
    }
  }

  test("run scope rejects blank and null values instead of falling back to the default") {
    assert(load(Map("SCHOLARCHAIN_RUN_SCOPE" -> "  "), None).isLeft)
    assert(load(Map("SCHOLARCHAIN_RUN_SCOPE" -> ""), None).isLeft)
    val emptyInFile = values(file = scopeFile("\"\""))
    assert(Settings.runScope(emptyInFile).isLeft)
    val nullInFile = values(file = scopeFile("null"))
    assert(nullInFile.get("run.scope") == None)
    assert(Settings.runScope(nullInFile).isLeft)
  }

  // ------------------------------------------------------------ rejection

  test("graph windows with start year after end year are rejected") {
    val v = values(Map("SCHOLARCHAIN_GRAPH_WINDOWS" -> "2026-2015"))
    assert(
      Settings.graph(v).left.exists(_.exists(_.message.contains("start year exceeds end year")))
    )
    val m = values(Map("SCHOLARCHAIN_GRAPH_WINDOWS" -> "2015..2026"))
    assert(Settings.graph(m).isLeft)
  }

  test("threshold, number, and format rules are enforced") {
    assert(Settings.matching(values(Map("SCHOLARCHAIN_MATCH_ACCEPT_THRESHOLD" -> "1.5"))).isLeft)
    assert(Settings.matching(values(Map("SCHOLARCHAIN_MATCH_REJECT_THRESHOLD" -> "0.95"))).isLeft)
    assert(Settings.bridge(values(Map("SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE" -> "0"))).isLeft)
    assert(Settings.aws(values(Map("SCHOLARCHAIN_AWS_ACCOUNT_ID" -> "1234"))).isLeft)
    assert(Settings.storage(values(Map("SCHOLARCHAIN_RAW_BUCKET" -> "Bad_Bucket"))).isLeft)
    assert(Settings.environment(values(Map("SCHOLARCHAIN_ENV" -> "prod"))).isLeft)
  }

  test("blank environment values, unknown file keys, and unsupported config versions are errors") {
    assert(load(Map("SCHOLARCHAIN_RAW_BUCKET" -> "  ")).isLeft)
    assert(load(file = Some("config_version: 1\nstorage:\n  raw_bukket: x\n")).isLeft)
    assert(load(file = Some("config_version: 2\n")).isLeft)
    assert(load(file = Some("environment: dev\n")).isLeft)
  }

  test("a file layer may set a subset of keys") {
    val v = values(file = Some("config_version: 1\nstorage:\n  raw_bucket: partial-bucket\n"))
    assert(v.get("storage.raw_bucket") == Some("partial-bucket"))
    assert(v.get("storage.curated_bucket") == None)
  }

  // ------------------------------------------------------------ YAML subset

  test("YAML subset: comments, quotes, nulls, and nesting") {
    val text =
      """# comment
        |a: plain value # trailing comment
        |b: "quoted # not a comment \"x\""
        |c: 'it''s'
        |d: null
        |e: ~
        |f:
        |g:
        |  h: 1
        |  i:
        |    j: deep
        |k: 2
        |""".stripMargin
    val r = YamlSubset.parse(text, "t").map(_.toMap)
    assert(
      r == Right(
        Map(
          "a" -> Some("plain value"),
          "b" -> Some("quoted # not a comment \"x\""),
          "c" -> Some("it's"),
          "d" -> None,
          "e" -> None,
          "f" -> None,
          "g.h" -> Some("1"),
          "g.i.j" -> Some("deep"),
          "k" -> Some("2")
        )
      )
    )
  }

  test("YAML subset rejects unsupported or ambiguous constructs") {
    val bad = Seq(
      "a:\n  - x\n",
      "a: [x, y]\n",
      "a: {b: c}\n",
      "a: &anchor x\n",
      "a: *alias\n",
      "a: |\n  text\n",
      "---\na: x\n",
      "a: x\na: y\n",
      "a:\n\tb: x\n",
      "a:\n  b: x\n c: y\n",
      "A: x\n",
      "a: b: c\n",
      "a: \"unterminated\n"
    )
    bad.foreach(t => assert(YamlSubset.parse(t, "t").isLeft, s"accepted: $t"))
  }
