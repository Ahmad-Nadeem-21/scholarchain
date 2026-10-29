package scholarchain.tests.contracts

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{BridgeSettings, GraphSettings}
import scholarchain.core.ids.ContentHash
import scholarchain.core.model.{RunScope, YearWindow}
import scholarchain.spark.config.{EffectiveConfig, InputPaths, PathQuery, SparkJobSettings}

/** Phase 7 review N5 (test-engineer): a fixed expected value (golden) for
  * `EffectiveConfig.summaryConfigJson` and `summaryConfigDigest`.
  *
  * Why it matters: `summaryConfigDigest` is the configuration part of the semantic-summary source
  * version (InputDigests.summarySourceVersion), written as the `sourceVersion` metadata column of
  * EVERY summary and in run metrics, and overwritten by the vector loader on every load (D-02,
  * D-03). Any change to the JSON below changes `sourceVersion` for every summary of every run,
  * although `summaryId` (the key) does not change. Such a change must be a reviewed decision
  * (spark-engineer, code-reviewer, human), never a side effect: update these literals only together
  * with that decision, and record it in the phase evidence.
  *
  * How the literals were derived (once, 2026-10-19, from the code at spark settings
  * `spark-job-settings-v2`, repair-02-spark.md): the test was first run with a placeholder
  * expectation, and the JSON that `summaryConfigJson` returned for the explicit configuration
  * `Fixed` below was pasted here; its digest was computed outside the JVM with `sha256sum` over the
  * same bytes (so the digest literal does not come from the code under test). The JSON was checked
  * by hand against the documented construction (EffectiveConfig scaladoc): keys sorted at every
  * level; `job` = every SparkJobSettings field EXCEPT the operational keys (outputRoot,
  * checkpointDir, shufflePartitions, checkpointInterval, maxPathQueries, maxInputFiles) and the
  * manifest keys (codeVersion, attempt); `core` = graph.windows (sorted by start, then end year),
  * graph.policy_version, identity.policy_version, bridge.algorithm, query.max_path_depth; no
  * bridge.sample_size or bridge.random_seed (the exact participation coefficient does not sample);
  * never `run.scope` and never `graph.max_windows` (a limit). The digest is core
  * `ContentHash.of(json)`.
  *
  * `Fixed` is built here field by field, not from the reference defaults or the fixture, so a
  * change to either of those cannot move the golden value.
  */
class SummaryConfigGoldenContractSpec extends AnyFunSuite:
  private val Job = SparkJobSettings(
    settingsVersion = "spark-job-settings-v2",
    codeVersion = "1111111111111111111111111111111111111111",
    attempt = 2,
    snapshot = "golden-snap-1",
    inputs = InputPaths(
      works = Vector("s3://golden/works"),
      teams = Vector("s3://golden/teams"),
      pairs = Vector("s3://golden/pairs"),
      oversizeTeams = Vector("s3://golden/oversize"),
      venues = Vector.empty,
      institutions = Vector.empty,
      topics = Vector("s3://golden/topics"),
      erDecisions = Vector("s3://golden/er")
    ),
    outputRoot = "s3://golden/out",
    checkpointDir = "s3://golden/ckpt",
    shufflePartitions = 8,
    metricVersion = "metrics-golden-v1",
    checkpointInterval = 3,
    maxIdentityIterations = 11,
    maxComponentIterations = 12,
    maxCommunityIterations = 13,
    maxCoreIterations = 14,
    representativeWorkLimit = 5,
    pathQueries = Vector(PathQuery("q-b", "src-2", "dst-2"), PathQuery("q-a", "src-1", "dst-1")),
    pathSampleSources = 6,
    pathSampleSeed = 42L,
    pathSampleMaxDepth = 7,
    summaryTopK = 4,
    maxPathQueries = 100,
    maxInputFiles = 10000
  )

  private val Fixed = EffectiveConfig(
    job = Job,
    // Windows given out of order: the JSON lists them sorted.
    graph = GraphSettings(
      Vector(YearWindow(2014, 2016), YearWindow(2010, 2012), YearWindow(2010, 2011)),
      "graph-golden-v1",
      "identity-golden-v1",
      64
    ),
    bridge = BridgeSettings("participation-coefficient-v1", 9, 99L),
    maxPathDepth = 3,
    runScope = RunScope.Bounded
  )

  /** Derived once (see the header); 912 bytes, ASCII. Split for line length only. */
  private val GoldenJson: String =
    """{"core":{"bridge.algorithm":"participation-coefficient-v1",""" +
      """"graph.policy_version":"graph-golden-v1",""" +
      """"graph.windows":["2010-2011","2010-2012","2014-2016"],""" +
      """"identity.policy_version":"identity-golden-v1","query.max_path_depth":3},""" +
      """"job":{"inputs":{"erDecisions":["s3://golden/er"],"institutions":[],""" +
      """"oversizeTeams":["s3://golden/oversize"],"pairs":["s3://golden/pairs"],""" +
      """"teams":["s3://golden/teams"],"topics":["s3://golden/topics"],"venues":[],""" +
      """"works":["s3://golden/works"]},"maxCommunityIterations":13,""" +
      """"maxComponentIterations":12,"maxCoreIterations":14,"maxIdentityIterations":11,""" +
      """"metricVersion":"metrics-golden-v1","pathQueries":[""" +
      """{"queryId":"q-b","source":"src-2","target":"dst-2"},""" +
      """{"queryId":"q-a","source":"src-1","target":"dst-1"}],""" +
      """"pathSampleMaxDepth":7,"pathSampleSeed":42,"pathSampleSources":6,""" +
      """"representativeWorkLimit":5,"settingsVersion":"spark-job-settings-v2",""" +
      """"snapshot":"golden-snap-1","summaryTopK":4}}"""

  /** SHA-256 of GoldenJson's UTF-8 bytes, computed OUTSIDE the JVM (GNU `sha256sum` over the 912
    * bytes, 2026-10-19), so it also cross-checks core ContentHash.
    */
  private val GoldenDigest: String =
    "sha256:afb4bd85344e620473435a9514e18f042d013abf8707e394ea91ee3c3d26b9bb"

  test("summaryConfigJson and summaryConfigDigest equal the derived golden values") {
    assert(Job.settingsVersion == SparkJobSettings.Version, "settings version moved: see header")
    assert(SparkJobSettings.validate(Job) == Right(Job))
    assert(GoldenJson.length == 912 && GoldenJson.forall(_ < 0x80))
    assert(Fixed.summaryConfigJson == GoldenJson)
    assert(Fixed.summaryConfigDigest == GoldenDigest)
    assert(ContentHash.of(GoldenJson) == GoldenDigest)
  }

  test("the run scope, operational keys and manifest keys do not move the golden digest") {
    val variants = Seq(
      Fixed.copy(runScope = RunScope.Full),
      Fixed.copy(job =
        Job.copy(
          outputRoot = "s3://elsewhere/out",
          checkpointDir = "s3://elsewhere/ckpt",
          shufflePartitions = 200,
          checkpointInterval = 1,
          maxPathQueries = 2,
          maxInputFiles = 7,
          codeVersion = "2222222222222222222222222222222222222222",
          attempt = 9
        )
      ),
      Fixed.copy(graph = Fixed.graph.copy(maxWindows = 3)),
      // Not read by the exact participation coefficient (BridgeAlgorithms.UsesSampling is empty).
      Fixed.copy(bridge = Fixed.bridge.copy(sampleSize = 1, randomSeed = 1L))
    )
    variants.foreach { v =>
      assert(v.summaryConfigJson == GoldenJson, v)
      assert(v.summaryConfigDigest == GoldenDigest, v)
    }
    // The scope is run identity (canonicalJson / digest), so that one DOES differ there.
    assert(Fixed.copy(runScope = RunScope.Full).digest != Fixed.digest)
    assert(!GoldenJson.contains("run.scope") && !GoldenJson.contains("max_windows"))
  }

  test("every logical value moves the digest (the golden value is not insensitive)") {
    val moved = Seq(
      Fixed.copy(job = Job.copy(snapshot = "golden-snap-2")),
      Fixed.copy(job = Job.copy(metricVersion = "metrics-golden-v2")),
      Fixed.copy(job = Job.copy(summaryTopK = 5)),
      Fixed.copy(job = Job.copy(pathQueries = Vector(PathQuery("q-a", "src-1", "dst-9")))),
      Fixed.copy(graph = Fixed.graph.copy(policyVersion = "graph-golden-v2")),
      Fixed.copy(graph = Fixed.graph.copy(windows = Fixed.graph.windows.drop(1))),
      Fixed.copy(maxPathDepth = 4)
    )
    moved.foreach(v => assert(v.summaryConfigDigest != GoldenDigest, v))
    assert(moved.map(_.summaryConfigDigest).distinct.size == moved.size)
  }
