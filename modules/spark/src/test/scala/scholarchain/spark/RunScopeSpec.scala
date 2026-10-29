package scholarchain.spark

import java.nio.file.{Files, Path}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigEntry, ConfigSource, ConfigValues}
import scholarchain.core.ids.RunId
import scholarchain.core.model.{RunInput, RunManifest, RunScope, SchemaVersions, SourceType}
import scholarchain.spark.config.EffectiveConfig
import scholarchain.spark.pipeline.{InputDigests, LoadManifests, S3VectorsManifest}
import scholarchain.spark.testkit.{Fixture, LocalSpark}

/** Run scope (Phase 7, human decisions D-04 m1 and m2, D-05) on the configuration and manifest
  * level. The end-to-end checks (a full-scope run of the Fixture, all four manifests, the DynamoDB
  * run record, per-record metadata) are in PipelineSpec.
  *
  * Hand-checkable expectations:
  *   - core `run.scope` is read by EffectiveConfig.of; the reference layer gives `bounded`; `full`
  *     gives Full; any other value or an explicit null is a configuration error naming `run.scope`;
  *   - `main`'s composition (SparkAnalytics.runConfigured) never runs the job on a configuration
  *     error: the job function is not called, exit code 2, no output or checkpoint directory;
  *   - the scope is in the run identity (config digest, run ID, run directory) and not in the
  *     summary config digest (so not in `sourceVersion` or `summaryId`, D-02);
  *   - every load manifest carries `runScope` and `runScopeRule` (D-05); the s3vectors manifest
  *     also carries `snapshotId` (provenance only) and exactly the five overwritten metadata
  *     columns runId, snapshotId, sourceVersion, metricVersion, evidenceIds.
  */
class RunScopeSpec extends AnyFunSuite:
  // A fresh directory per test JVM: the no-output assertions must not see an earlier run's output.
  private val root = LocalSpark.tempDir("runscope")
  private val written = Fixture.write(root.resolve("in"), root.resolve("out"))
  private val settingsJson = upickle.default.write(written.settings)

  private def withScope(v: Option[String]): ConfigValues =
    ConfigValues(written.config.entries.updated(
      "run.scope",
      ConfigEntry(v, ConfigSource.Environment)
    ))

  private lazy val bounded =
    EffectiveConfig.of(written.settings, withScope(Some("bounded"))).toOption.get
  private lazy val full = EffectiveConfig.of(written.settings, withScope(Some("full"))).toOption.get

  test("run scope is read from core run.scope: reference default bounded, and both wire values") {
    assert(EffectiveConfig.of(written.settings, written.config).map(_.runScope) ==
      Right(RunScope.Bounded))
    assert(bounded.runScope == RunScope.Bounded && bounded.runScope.wire == "bounded")
    assert(full.runScope == RunScope.Full && full.runScope.wire == "full")
    assert(SparkAnalytics.configure(settingsJson, Right(withScope(Some("full"))))
      .map(_.runScope) == Right(RunScope.Full))
  }

  test("an invalid or null run scope: main's composition never runs the job, writes nothing") {
    // Review N3: this drives SparkAnalytics.runConfigured, the composition `main` itself runs,
    // with the real job function `main` passes (runChecked on a live local session). If a
    // configuration Left still reached the job, `executed` would count it and the job would
    // create the output and checkpoint directories, so this test would fail.
    val outRoot = Path.of(written.settings.outputRoot)
    val checkpoints = Path.of(written.settings.checkpointDir)
    var executed = 0
    Seq(Some("Full"), Some("partial"), Some("BOUNDED"), None).foreach { v =>
      val result = SparkAnalytics.runConfigured(
        settingsJson,
        Right(withScope(v)),
        cfg => {
          executed += 1
          SparkAnalytics.runChecked(LocalSpark.session, cfg)
        }
      )
      assert(result.isLeft, v)
      assert(result.left.toOption.get.exists(_.startsWith("run.scope")), (v, result))
      assert(SparkAnalytics.exitCode(result) == SparkAnalytics.ConfigurationErrorExit, v)
      // EffectiveConfig.of alone reports it too (other sections are valid).
      assert(
        EffectiveConfig.of(written.settings, withScope(v)).left.toOption.get
          .forall(_.startsWith("run.scope")),
        v
      )
    }
    assert(executed == 0, s"the job ran $executed time(s) on a configuration error")
    assert(SparkAnalytics.ConfigurationErrorExit == 2)
    assert(!Files.exists(outRoot), outRoot)
    assert(!Files.exists(checkpoints), checkpoints)
  }

  test("main's composition calls the job exactly once on a valid configuration") {
    // Control for the test above: the seam does call `execute` on a Right, and passes its Left
    // (a limit found while listing inputs) and Right (the run's own exit code) through.
    var seen = Vector.empty[RunScope]
    val stubbed = SparkAnalytics.runConfigured(
      settingsJson,
      Right(withScope(Some("full"))),
      cfg => {
        seen :+= cfg.runScope
        Left(Vector("stub: not run"))
      }
    )
    assert(seen == Vector(RunScope.Full))
    assert(stubbed == Left(Vector("stub: not run")))
    assert(SparkAnalytics.exitCode(stubbed) == 2)
    val ok = RunOutcome("run:v1:x", "/out", "COMPLETE", 0, Map.empty, Map.empty)
    val bad = ok.copy(status = "COMPLETED_WITH_INVARIANT_FAILURES", exitCode = 3)
    assert(SparkAnalytics.exitCode(Right(ok)) == 0 && SparkAnalytics.exitCode(Right(bad)) == 3)
  }

  test("a hidden non-printable character in any core key fails configuration (checkAllValues)") {
    // `storage.raw_bucket` is a core key this job never reads; a zero-width space (U+200B) in it
    // must still fail the run before anything is read or written (Phase 7 D-06 a, N1).
    val hidden = ConfigValues(written.config.entries.updated(
      "storage.raw_bucket",
      ConfigEntry(
        Some("raw" + new String(Character.toChars(0x200b)) + "bucket"),
        ConfigSource.Environment
      )
    ))
    val errs = EffectiveConfig.of(written.settings, hidden).left.toOption.get
    assert(errs.exists(_.startsWith("storage.raw_bucket")), errs)
    var executed = 0
    val result = SparkAnalytics.runConfigured(
      settingsJson,
      Right(hidden),
      _ => {
        executed += 1
        Left(Vector("not reached"))
      }
    )
    assert(result.isLeft && executed == 0, result)
    assert(result.left.toOption.get.exists(_.startsWith("storage.raw_bucket")), result)
    // Merged with the other configuration errors, each reported once.
    val both = ConfigValues(hidden.entries.updated(
      "run.scope",
      ConfigEntry(Some("partial"), ConfigSource.Environment)
    ))
    val merged = EffectiveConfig.of(written.settings, both).left.toOption.get
    assert(merged.exists(_.startsWith("storage.raw_bucket")), merged)
    assert(merged.exists(_.startsWith("run.scope")), merged)
    assert(merged.distinct == merged, merged)
    // Without the hidden character the same values are accepted.
    assert(EffectiveConfig.of(written.settings, written.config).isRight)
  }

  test("run scope is run identity: config digest, run ID and run directory differ by scope") {
    assert(bounded.digest != full.digest)
    assert(bounded.canonicalJson.contains("\"run.scope\":\"bounded\""))
    assert(full.canonicalJson.contains("\"run.scope\":\"full\""))
    val inputs = Vector(
      RunInput(SourceType.Scholarchain, "fixture-snap#works", "/in/works", "sha256:" + "1" * 64)
    )
    def runId(c: EffectiveConfig) = RunId.of(RunManifest(
      SchemaVersions.RunManifest,
      SparkAnalytics.Stage,
      c.job.codeVersion,
      c.digest,
      Some(c.graph.policyVersion),
      inputs,
      c.job.attempt
    ))
    assert(runId(bounded) != runId(full))
    assert(SparkAnalytics.runDirName(runId(bounded)) != SparkAnalytics.runDirName(runId(full)))
  }

  test("run scope is not summary metadata or key input: the summary config digest ignores it") {
    assert(bounded.summaryConfigDigest == full.summaryConfigDigest)
    assert(!bounded.summaryConfigJson.contains("run.scope"))
    // The summary config JSON is the run-identity JSON without `core.run.scope`.
    val idJson = ujson.read(full.canonicalJson)
    idJson("core").obj.remove(EffectiveConfig.RunScopeKey)
    assert(ujson.write(idJson) == full.summaryConfigJson)
    val inputs = Vector(
      RunInput(SourceType.Scholarchain, "fixture-snap#works", "/in/works", "sha256:" + "1" * 64)
    )
    assert(InputDigests.summarySourceVersion(bounded.summaryConfigDigest, inputs) ==
      InputDigests.summarySourceVersion(full.summaryConfigDigest, inputs))
  }

  private def manifest(target: String, scope: RunScope, extra: ujson.Obj): ujson.Value =
    ujson.read(LoadManifests.of(
      target,
      "run:v1:example",
      "/out/run=example",
      scope.wire,
      Vector.empty,
      extra,
      LoadManifests.Complete,
      SparkAnalytics.CompletionMarker
    ))

  test("every LoadManifests manifest carries runScope (both values) and the refusal rule") {
    Seq(RunScope.Bounded -> "bounded", RunScope.Full -> "full").foreach { (scope, wire) =>
      Seq("neptune", "s3", "s3vectors").foreach { t =>
        val j = manifest(t, scope, ujson.Obj())
        assert(j("manifestVersion").str == "spark-load-manifest-v3", t)
        assert(j("runScope").str == wire, t)
        assert(j("runScopeRule").str == LoadManifests.RunScopeRule, t)
        assert(j("runId").str == "run:v1:example", t)
      }
    }
    // The rule names the refusal and states exactly where runScope may and may not appear
    // (D-09 item 4, human-approved wording).
    assert(LoadManifests.RunScopeRule.contains("Refuse"))
    assert(
      LoadManifests.RunScopeRule.endsWith(
        "runScope is never part of any stable entity, edge, chunk or summary ID or key; it IS " +
          "part of the run ID (via configDigest), and therefore of run-scoped keys such as " +
          "DynamoDB {runId} and output/checkpoint paths."
      )
    )
    assert(!LoadManifests.RunScopeRule.contains("never part of any key or ID"))
    // The wire form is exactly core RunScope.wire.
    assert(
      LoadManifests.scopeFields(RunScope.Full.wire).toMap.apply("runScope") == ujson.Str("full")
    )
  }

  test("s3vectors manifest: runScope (both values), top-level snapshotId, overwritten metadata") {
    Seq(RunScope.Bounded -> "bounded", RunScope.Full -> "full").foreach { (scope, wire) =>
      val j = manifest("s3vectors", scope, S3VectorsManifest.fields("snap-1"))
      assert(j("manifestVersion").str == "spark-load-manifest-v3")
      assert(j("runScope").str == wire)
      assert(j("snapshotId").str == "snap-1")
      assert(j("snapshotIdRule").str == S3VectorsManifest.SnapshotIdRule)
      assert(j("runId").str == "run:v1:example")
      val overwritten = j("overwrittenMetadataColumns").arr.map(_.str).toVector
      assert(overwritten ==
        Vector("runId", "snapshotId", "sourceVersion", "metricVersion", "evidenceIds"))
      val keyBound = j("keyBoundMetadataColumns").arr.map(_.str).toVector
      assert(keyBound == Vector("documentType", "entityId", "windowKey"))
      assert(j("metadataColumns").arr.map(_.str).toVector == keyBound ++ overwritten)
      assert(j("keyColumn").str == "summaryId")
      assert(j("metadataRule").str.contains("ALWAYS overwritten"))
    }
    // D-05: snapshotId is provenance only, never identity or a key.
    assert(S3VectorsManifest.SnapshotIdRule.contains("provenance only, never identity or a key"))
  }
