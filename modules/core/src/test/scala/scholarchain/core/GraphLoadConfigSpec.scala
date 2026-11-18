package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.*

/** Phase 15 (storage S1) graph-load tuning keys. FIXTURE results only (synthetic values). */
class GraphLoadConfigSpec extends AnyFunSuite:

  private lazy val reference: String =
    ConfigLoader.readReference().fold(es => fail(es.mkString), identity)

  private def values(env: Map[String, String] = Map.empty, file: Option[String] = None) =
    ConfigLoader.load(env, reference, file.map("deploy.yaml" -> _))
      .fold(es => fail(es.mkString("\n")), identity)

  private def e(key: String): String = ConfigContract.byName(key).envVar

  private val ExpectedEnv = Vector(
    "storage.graph_load_records_per_job" -> "SCHOLARCHAIN_STORAGE_GRAPH_LOAD_RECORDS_PER_JOB",
    "storage.graph_load_rows_per_file" -> "SCHOLARCHAIN_STORAGE_GRAPH_LOAD_ROWS_PER_FILE",
    "storage.graph_load_parallelism" -> "SCHOLARCHAIN_STORAGE_GRAPH_LOAD_PARALLELISM",
    "storage.graph_load_job_timeout_base_seconds" ->
      "SCHOLARCHAIN_STORAGE_GRAPH_LOAD_JOB_TIMEOUT_BASE_SECONDS",
    "storage.graph_load_job_timeout_seconds_per_thousand_records" ->
      "SCHOLARCHAIN_STORAGE_GRAPH_LOAD_JOB_TIMEOUT_SECONDS_PER_THOUSAND_RECORDS",
    "storage.graph_load_poll_interval_millis" ->
      "SCHOLARCHAIN_STORAGE_GRAPH_LOAD_POLL_INTERVAL_MILLIS",
    "storage.graph_load_inventory" -> "SCHOLARCHAIN_STORAGE_GRAPH_LOAD_INVENTORY",
    "storage.graph_load_verify_batches" -> "SCHOLARCHAIN_STORAGE_GRAPH_LOAD_VERIFY_BATCHES",
    "storage.graph_load_scope" -> "SCHOLARCHAIN_STORAGE_GRAPH_LOAD_SCOPE",
    "storage.graph_load_reduced_window" -> "SCHOLARCHAIN_STORAGE_GRAPH_LOAD_REDUCED_WINDOW",
    "storage.graph_load_inmemory_row_limit" ->
      "SCHOLARCHAIN_STORAGE_GRAPH_LOAD_INMEMORY_ROW_LIMIT"
  )

  test("eleven keys, exact names and env vars, optional, appended last, version stays 1") {
    assert(ConfigContract.Phase15Keys == ExpectedEnv.map(_._1))
    ExpectedEnv.foreach { (k, env) =>
      val key = ConfigContract.byName(k)
      assert(key.envVar == env && !key.required, k)
    }
    // the services evaluation key (change set 2) is appended after the graph-load keys
    assert(
      ConfigContract.keys
        .map(_.name)
        .dropRight(ConfigContract.Phase15ServicesKeys.size)
        .takeRight(11) == ConfigContract.Phase15Keys
    )
    assert(ConfigContract.SupportedVersions == Set(1))
  }

  test("defaults from the reference layer") {
    val v = values()
    assert(
      GraphLoadConfig.read(v) == Right(
        GraphLoadSettings(
          recordsPerJob = 100000,
          rowsPerFile = 100000,
          parallelism = "MEDIUM",
          jobTimeoutBaseSeconds = 600,
          jobTimeoutSecondsPerThousandRecords = 6,
          pollIntervalMillis = 5000L,
          inventory = "auto",
          verifyBatches = true,
          scope = "full",
          reducedWindow = None,
          inMemoryRowLimit = 200000L
        )
      )
    )
    assert(v.get("storage.graph_load_reduced_window").isEmpty)
    assert(Settings.checkAllValues(v) == Right(()))
    assert(
      ConfigContract.ReferenceValueAllowed.contains("storage.graph_load_scope") &&
        !ConfigContract.ReferenceValueAllowed.contains("storage.graph_load_reduced_window")
    )
  }

  test("environment overrides every key; file sits between reference and environment") {
    val env = Map(
      e("storage.graph_load_records_per_job") -> "25000",
      e("storage.graph_load_rows_per_file") -> "5000",
      e("storage.graph_load_parallelism") -> "HIGH",
      e("storage.graph_load_job_timeout_base_seconds") -> "120",
      e("storage.graph_load_job_timeout_seconds_per_thousand_records") -> "0",
      e("storage.graph_load_poll_interval_millis") -> "2000",
      e("storage.graph_load_inventory") -> "lazy",
      e("storage.graph_load_verify_batches") -> "false",
      e("storage.graph_load_scope") -> "reduced",
      e("storage.graph_load_reduced_window") -> "2010-2014",
      e("storage.graph_load_inmemory_row_limit") -> "0"
    )
    val v = values(env)
    assert(v.source("storage.graph_load_scope") == Some(ConfigSource.Environment))
    assert(
      GraphLoadConfig.read(v) == Right(
        GraphLoadSettings(
          25000,
          5000,
          "HIGH",
          120,
          0,
          2000L,
          "lazy",
          false,
          "reduced",
          Some("2010-2014"),
          0L
        )
      )
    )
    val file = "config_version: 1\nstorage:\n  graph_load_records_per_job: 50000\n" +
      "  graph_load_parallelism: LOW\n"
    val f = values(file = Some(file))
    assert(f.source("storage.graph_load_records_per_job") == Some(ConfigSource.File))
    assert(GraphLoadConfig.read(f).map(s => (s.recordsPerJob, s.parallelism)) ==
      Right((50000, "LOW")))
    val both = values(Map(e("storage.graph_load_records_per_job") -> "70000"), Some(file))
    assert(GraphLoadConfig.read(both).map(_.recordsPerJob) == Right(70000))
  }

  private val IntKeys = Vector(
    ("storage.graph_load_records_per_job", 1000, 1000000),
    ("storage.graph_load_rows_per_file", 1000, 1000000),
    ("storage.graph_load_job_timeout_base_seconds", 60, 7200),
    ("storage.graph_load_job_timeout_seconds_per_thousand_records", 0, 600),
    ("storage.graph_load_poll_interval_millis", 1000, 60000),
    ("storage.graph_load_inmemory_row_limit", 0, 100000000)
  )

  private def errorsOf(env: Map[String, String]) =
    GraphLoadConfig.read(values(env)).left.getOrElse(Vector.empty)

  test("bounds table equals the contract table and each integer boundary") {
    assert(GraphLoadContract.IntBounds == IntKeys)
    IntKeys.foreach { (k, lo, hi) =>
      val env = e(k)
      Vector(lo, hi, lo + 1, hi - 1).foreach { n =>
        assert(GraphLoadConfig.read(values(Map(env -> n.toString))).isRight, s"$k=$n")
      }
      Vector((lo - 1).toString, (hi + 1).toString, "-1", "abc", "1.5", "1e3", "٣٠٠٠", "0x10")
        .filter(_ != lo.toString)
        .foreach { bad =>
          val es = errorsOf(Map(env -> bad))
          assert(es.nonEmpty && es.forall(_.key == k), s"$k=$bad")
          assert(es.forall(x => x.message.contains(env) || x.message.contains("required")), bad)
          assert(es.forall(x => !x.message.contains(bad) || bad.length <= 2), s"echo $k=$bad")
        }
    }
  }

  test("word and boolean keys accept only the exact set") {
    val words = Vector(
      (
        "storage.graph_load_parallelism",
        Vector("LOW", "MEDIUM", "HIGH"),
        Vector("low", "OVERSUBSCRIBE", "Medium", "")
      ),
      (
        "storage.graph_load_inventory",
        Vector("auto", "full", "lazy"),
        Vector("AUTO", "none", "Full")
      ),
      (
        "storage.graph_load_verify_batches",
        Vector("true", "false"),
        Vector("TRUE", "yes", "1", "False")
      ),
      ("storage.graph_load_scope", Vector("full", "reduced"), Vector("FULL", "partial", "Reduced"))
    )
    words.foreach { (k, good, bad) =>
      good.foreach(w => assert(GraphLoadConfig.read(values(Map(e(k) -> w))).isRight, s"$k=$w"))
      bad.filter(_.nonEmpty).foreach { w =>
        val es = errorsOf(Map(e(k) -> w))
        assert(es.exists(_.key == k), s"$k=$w")
        assert(es.forall(x => !x.message.contains(w)), s"echo $k=$w")
      }
    }
  }

  test("a blank environment value is a loader error, never a default") {
    val r = ConfigLoader.load(
      Map(e("storage.graph_load_scope") -> "  "),
      reference,
      None
    )
    assert(r.left.exists(_.exists(_.key == e("storage.graph_load_scope"))))
  }

  test("reduced_window is accepted only with scope=reduced and must be YYYY-YYYY, ordered") {
    val w = e("storage.graph_load_reduced_window")
    val sc = e("storage.graph_load_scope")
    val rw = "storage.graph_load_reduced_window"
    // rejected with the default scope full
    val full = errorsOf(Map(w -> "2010-2014"))
    assert(full.exists(x => x.key == rw && x.message.contains("scope=reduced")), full.toString)
    assert(errorsOf(Map(w -> "2010-2014", sc -> "full")).exists(_.key == rw))
    // accepted with reduced; absent is fine with reduced (latest window)
    assert(
      GraphLoadConfig.read(values(Map(w -> "2010-2014", sc -> "reduced"))).map(_.reducedWindow) ==
        Right(Some("2010-2014"))
    )
    assert(
      GraphLoadConfig.read(values(Map(w -> "2014-2014", sc -> "reduced"))).map(_.reducedWindow) ==
        Right(Some("2014-2014"))
    )
    assert(GraphLoadConfig.read(values(Map(sc -> "reduced"))).map(_.reducedWindow) == Right(None))
    // malformed shapes and reversed years, even with scope=reduced; never echoed
    Vector(
      "2010",
      "2010-14",
      "10-2014",
      "2010_2014",
      "2010-2014x",
      "a010-2014",
      "2015-2010",
      "٢٠١٠-٢٠١٤"
    ).foreach { bad =>
      val es = errorsOf(Map(w -> bad, sc -> "reduced"))
      assert(es.exists(_.key == rw), bad)
      assert(es.forall(x => !x.message.contains(bad)), s"echo $bad")
    }
    // an invalid scope does not hide the scope error behind a window error
    val badScope = errorsOf(Map(w -> "2010-2014", sc -> "partial"))
    assert(badScope.exists(_.key == "storage.graph_load_scope"))
  }

  test("a file that holds a Phase 15 key is valid under config_version 1") {
    val file = "config_version: 1\nstorage:\n  graph_load_scope: reduced\n" +
      "  graph_load_reduced_window: 2012-2016\n"
    val v = values(file = Some(file))
    assert(GraphLoadConfig.read(v).map(s => (s.scope, s.reducedWindow)) ==
      Right(("reduced", Some("2012-2016"))))
    // an unknown sibling is still refused
    val bad = "config_version: 1\nstorage:\n  graph_load_nonsense: 1\n"
    assert(ConfigLoader.load(Map.empty, reference, Some("deploy.yaml" -> bad)).isLeft)
  }
