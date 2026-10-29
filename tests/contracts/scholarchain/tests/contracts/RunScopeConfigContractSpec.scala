package scholarchain.tests.contracts

import java.nio.file.{Files, Path}

import scala.util.control.NonFatal

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigError, ConfigLoader, ConfigSource, ConfigValues, Settings}
import scholarchain.core.model.RunScope
import scholarchain.spark.{RunOutcome, SparkAnalytics}
import scholarchain.spark.config.EffectiveConfig
import scholarchain.tests.support.{MrFixture, SparkLocal, SparkPipelineFixture}
import scholarchain.tests.support.SparkPipelineFixture.*

/** The core -> Spark run-scope contract (human decision D-04 m2), cross-module, through the REAL
  * core loader layers (reference file, deployment file, environment) and the Spark job's own
  * start-up path. `main` runs `SparkAnalytics.runConfigured(settingsText, values, execute)` with
  * `execute = cfg => runChecked(spark, cfg)` and exits with `SparkAnalytics.exitCode(result)`
  * (Phase 7 review N3 seam, repair-02-spark.md). This spec drives that same seam, and
  * `SparkAnalytics.configure` (the configuration half of it). modules/spark RunScopeSpec covers the
  * same rule by replacing the loaded entry directly; this spec attacks the environment and file
  * text a deployment really supplies, including look-alike values.
  *
  * Expected (core Settings.runScope and ConfigText docs, repair-01-domain.md):
  *   - the loader strips only leading and trailing U+0020; the value must then be exactly `bounded`
  *     or `full`. A non-printable character anywhere (controls, format characters, non-ASCII
  *     spaces) is rejected by the core section reader, never stripped; a printable look-alike is
  *     rejected by the exact wire match. Nothing is defaulted except the reference file's
  *     `bounded`;
  *   - a blank environment value is a loader error, never a silent fall-back to `bounded`;
  *   - a rejected scope makes `runConfigured` a Left naming `run.scope` WITHOUT calling `execute`,
  *     so `exitCode` is 2, no run starts and no output or checkpoint directory is created;
  *   - a hidden character in ANY core key, also one Spark never reads (`models.*`), fails the same
  *     way (`Settings.checkAllValues`, called by EffectiveConfig.of).
  */
class RunScopeConfigContractSpec extends AnyFunSuite:
  private lazy val root: Path = MrFixture.tempDir("runscope-contract")
  private val Windows = "2010-2012"

  // Minimal valid inputs on disk. No Spark job runs unless the seam under test (wrongly) calls
  // `execute`: then it runs for real and creates the output and checkpoint directories.
  private lazy val settings =
    SparkPipelineFixture.write(
      root.resolve("in"),
      root.resolve("out"),
      Lines(Vector.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty),
      Vector.empty
    )
  private lazy val settingsJson: String = upickle.default.write(settings)
  private lazy val outRoot = Path.of(settings.outputRoot)
  private lazy val checkpoints = Path.of(settings.checkpointDir)

  private def env(v: String) = Map("SCHOLARCHAIN_RUN_SCOPE" -> v)

  /** Look-alike values: none may become a scope. All non-ASCII characters are written as `\u`
    * escapes (review N2), so the source shows what is attacked.
    */
  private val LookAlikes: Vector[String] = Vector(
    "Full",
    "FULL",
    "Bounded",
    "partial",
    "null",
    "\"full\"",
    "full,bounded",
    "bounded full",
    "full\u00A0", // trailing NO-BREAK SPACE (Zs, not U+0020: not stripped)
    "\u2003bounded", // leading EM SPACE (Zs)
    "full\u200B", // ZERO WIDTH SPACE (Cf)
    "\uFEFFfull", // BYTE ORDER MARK / ZERO WIDTH NO-BREAK SPACE (Cf)
    "\uFF46\uFF55\uFF4C\uFF4C", // FULLWIDTH LATIN SMALL LETTERS f u l l (printable look-alike)
    "bounded\u0301", // COMBINING ACUTE ACCENT after "bounded" (printable, Mn)
    "\u042Counded", // CYRILLIC CAPITAL LETTER SOFT SIGN, not Latin b (printable look-alike)
    "full\u0085" // NEXT LINE (Cc control)
  )

  /** The same characters by code point, independent of the escapes above: a guard that the list
    * really holds what the comments say (an editor that normalizes or drops them would change it).
    */
  test("look-alike fixture holds exactly the documented code points") {
    def cps(s: String) = s.codePoints().toArray.toVector
    assert(cps(LookAlikes(8)).last == 0xa0)
    assert(cps(LookAlikes(9)).head == 0x2003)
    assert(cps(LookAlikes(10)).last == 0x200b)
    assert(cps(LookAlikes(11)).head == 0xfeff)
    assert(cps(LookAlikes(12)) == Vector(0xff46, 0xff55, 0xff4c, 0xff4c))
    assert(cps(LookAlikes(13)).last == 0x301)
    assert(cps(LookAlikes(14)).head == 0x42c)
    assert(cps(LookAlikes(15)).last == 0x85)
    assert(LookAlikes.distinct.size == LookAlikes.size)
  }

  test("reference default is bounded and the environment selects full through the real loader") {
    val dflt = coreConfig(Windows, 3)
    assert(dflt.source("run.scope") == Some(ConfigSource.Reference))
    assert(Settings.runScope(dflt) == Right(RunScope.Bounded))
    val full = coreConfig(Windows, 3, env("full"))
    assert(full.source("run.scope") == Some(ConfigSource.Environment))
    assert(SparkAnalytics.configure(settingsJson, Right(full)).map(_.runScope) ==
      Right(RunScope.Full))
    assert(SparkAnalytics.configure(settingsJson, Right(dflt)).map(_.runScope) ==
      Right(RunScope.Bounded))
  }

  test("look-alike scope values from the environment are rejected by the Spark start-up path") {
    LookAlikes.foreach { v =>
      assert(RunScope.parse(v).isLeft, s"core parse accepted '$v'")
      val values = coreConfigEither(Windows, 3, env(v))
      assert(values.isRight, s"loader refused '$v' before Settings: $values")
      val got = SparkAnalytics.configure(settingsJson, values)
      assert(got.isLeft, s"configure accepted '$v' as ${got.map(_.runScope)}")
      val errs = got.left.toOption.get
      assert(errs.nonEmpty && errs.forall(_.startsWith("run.scope")), (v, errs))
    }
  }

  test("a blank SCHOLARCHAIN_RUN_SCOPE is a loader error, never the bounded default") {
    Seq("", " ", "\t", "\n").foreach { v =>
      val values = coreConfigEither(Windows, 3, env(v))
      assert(
        values.isLeft,
        s"blank '${v.map(_.toInt)}' fell back to ${values.map(Settings.runScope)}"
      )
      assert(values.left.toOption.get.exists(_.key == "SCHOLARCHAIN_RUN_SCOPE"), values)
      val got = SparkAnalytics.configure(settingsJson, values)
      assert(got.isLeft && got.left.toOption.get.exists(_.contains("SCHOLARCHAIN_RUN_SCOPE")), got)
    }
  }

  test("deployment file layer: full and bounded accepted, wrong case and null rejected") {
    val ref = ConfigLoader.readReference().toOption.get
    def fromFile(value: String) =
      ConfigLoader.load(
        Map.empty,
        ref,
        Some("deploy.yaml" -> s"config_version: 1\nrun:\n  scope: $value\n")
      )
    assert(fromFile("full").flatMap(Settings.runScope).map(_.wire) == Right("full"))
    assert(fromFile("bounded").flatMap(Settings.runScope).map(_.wire) == Right("bounded"))
    Seq("Full", "null", "partial").foreach { v =>
      val values = fromFile(v)
      assert(values.isRight, (v, values))
      val got = SparkAnalytics.configure(settingsJson, values)
      assert(got.isLeft && got.left.toOption.get.exists(_.startsWith("run.scope")), (v, got))
    }
    // Environment overrides the file in both directions.
    val both = ConfigLoader.load(
      env("bounded"),
      ref,
      Some("deploy.yaml" -> "config_version: 1\nrun:\n  scope: full\n")
    )
    assert(both.flatMap(Settings.runScope) == Right(RunScope.Bounded))
  }

  // ------------------------------------------------------------------ N3: the main seam

  private type Values = Either[Vector[ConfigError], ConfigValues]
  private type Result = Either[Vector[String], RunOutcome]

  /** A composition shaped like `SparkAnalytics.runConfigured` (the seam `main` runs). */
  private type Seam = (String, Values, EffectiveConfig => Result) => Result

  private val realSeam: Seam = (text, values, execute) =>
    SparkAnalytics.runConfigured(text, values, execute)

  /** Every way `seam` failed to refuse `values` (empty when it refused correctly).
    *
    * `execute` is the job function `main` passes (`runChecked` on a live local session), wrapped to
    * count calls. If a seam called it, the job would really run: `runChecked` lists the inputs,
    * derives the run ID, and creates the checkpoint directory and the run output directory. So a
    * broken seam fails here on the call count, the exit code, AND the directories.
    */
  private def refusalProblems(seam: Seam, values: Values, errorKey: String): Vector[String] =
    var executed = 0
    val execute: EffectiveConfig => Result = cfg =>
      executed += 1
      try SparkAnalytics.runChecked(SparkLocal.session, cfg)
      catch case NonFatal(e) => Left(Vector(s"execute threw: $e"))
    val result = seam(settingsJson, values, execute)
    val code = SparkAnalytics.exitCode(result)
    Vector(
      Option.when(executed != 0)(s"execute ran $executed time(s)"),
      Option.when(code != SparkAnalytics.ConfigurationErrorExit)(s"exit code $code, not 2"),
      Option.when(!result.left.toOption.exists(es =>
        es.nonEmpty && es.exists(_.contains(errorKey))
      ))(
        s"result does not name $errorKey: $result"
      ),
      Option.when(Files.exists(outRoot))(s"output written under $outRoot"),
      Option.when(Files.exists(checkpoints))(s"checkpoints written under $checkpoints")
    ).flatten

  test("a rejected run scope: main's seam never calls the job, exits 2, writes no output") {
    assert(SparkAnalytics.ConfigurationErrorExit == 2)
    (LookAlikes ++ Vector("", "Full")).foreach { v =>
      val key = if v.isEmpty then "SCHOLARCHAIN_RUN_SCOPE" else "run.scope"
      val problems = refusalProblems(realSeam, coreConfigEither(Windows, 3, env(v)), key)
      assert(problems.isEmpty, s"scope '$v': ${problems.mkString("; ")}")
    }
    // Control: with a valid scope the same seam DOES call `execute` exactly once and passes its
    // result through (here a stub, so no job runs and nothing is written).
    var seen = Vector.empty[RunScope]
    val ok = SparkAnalytics.runConfigured(
      settingsJson,
      coreConfigEither(Windows, 3, env("full")),
      cfg => {
        seen :+= cfg.runScope
        Left(Vector("stub: not run"))
      }
    )
    assert(seen == Vector(RunScope.Full) && ok == Left(Vector("stub: not run")))
    assert(!Files.exists(outRoot) && !Files.exists(checkpoints))
  }

  test("a hidden character in a core key Spark never reads (models.*) fails start-up, exit 2") {
    // Settings.checkAllValues (Phase 7 D-06 a, N1) through EffectiveConfig.of: the job never
    // reads `models.*`, but a deployment value with a hidden character there must still stop the
    // run before anything is read or written. Real loader, environment and file layers.
    val Zwsp = "\u200B" // ZERO WIDTH SPACE (Cf)
    val Nbsp = "\u00A0" // NO-BREAK SPACE (Zs)
    val clean = coreConfigEither(
      Windows,
      3,
      Map("SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> "embed-model-v1")
    )
    assert(SparkAnalytics.configure(settingsJson, clean).isRight, clean)
    // Spark does not read the key: it is in neither digest.
    val cfg = SparkAnalytics.configure(settingsJson, clean).toOption.get
    assert(!cfg.canonicalJson.contains("models.") && !cfg.canonicalJson.contains("embed-model"))

    val fromEnv = coreConfigEither(
      Windows,
      3,
      Map("SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> s"embed${Zwsp}model-v1")
    )
    assert(fromEnv.isRight, s"the loader itself refused it (section readers reject): $fromEnv")
    val envErrs = SparkAnalytics.configure(settingsJson, fromEnv).left.toOption
    assert(envErrs.exists(_.exists(_.startsWith("models.embedding_model_id"))), envErrs)
    val p1 = refusalProblems(realSeam, fromEnv, "models.embedding_model_id")
    assert(p1.isEmpty, p1.mkString("; "))

    val ref = ConfigLoader.readReference().toOption.get
    val base = coreConfigEither(Windows, 3, Map.empty).toOption.get
    val baseEnv = Map(
      "SCHOLARCHAIN_GRAPH_WINDOWS" -> Windows,
      "SCHOLARCHAIN_GRAPH_POLICY_VERSION" -> GraphPolicy,
      "SCHOLARCHAIN_IDENTITY_POLICY_VERSION" -> IdentityPolicy,
      "SCHOLARCHAIN_BRIDGE_ALGORITHM" -> "participation-coefficient-v1",
      "SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE" -> "1",
      "SCHOLARCHAIN_BRIDGE_RANDOM_SEED" -> "1",
      "SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT" -> "100",
      "SCHOLARCHAIN_QUERY_MAX_VECTOR_LIMIT" -> "100",
      "SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH" -> "3"
    )
    // Same environment as coreConfig: the file layer below is the only difference.
    assert(ConfigLoader.load(baseEnv, ref, None).map(_.entries) == Right(base.entries))
    val fromFile = ConfigLoader.load(
      baseEnv,
      ref,
      Some("deploy.yaml" -> s"config_version: 1\nmodels:\n  synthesis_model_id: synth${Nbsp}v1\n")
    )
    assert(fromFile.isRight, fromFile)
    assert(fromFile.toOption.get.source("models.synthesis_model_id") == Some(ConfigSource.File))
    val p2 = refusalProblems(realSeam, fromFile, "models.synthesis_model_id")
    assert(p2.isEmpty, p2.mkString("; "))
  }

  test("EffectiveConfig reads the scope once into run identity, never into summary identity") {
    val b = EffectiveConfig.of(settings, coreConfig(Windows, 3, env("bounded"))).toOption.get
    val f = EffectiveConfig.of(settings, coreConfig(Windows, 3, env("full"))).toOption.get
    assert(b.digest != f.digest)
    assert(b.summaryConfigDigest == f.summaryConfigDigest)
    assert(b.summaryConfigJson == f.summaryConfigJson)
    assert(!b.summaryConfigJson.contains(EffectiveConfig.RunScopeKey))
    assert(b.canonicalJson.contains("\"run.scope\":\"bounded\""))
    assert(f.canonicalJson.contains("\"run.scope\":\"full\""))
  }
