# Phase 7 repair round, step 2b: spark-engineer (resumed run)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. Authority: `decisions.md` D-05, D-06 b, D-07.

- **STATUS:** BLOCKED-ON
- **OWNER:** spark-engineer
- **BLOCKED-ON OWNER:** build-engineer (with a human decision on Metals), then test-engineer

## Inventory of the interrupted run

- `config/SparkJobSettings.scala`: complete and correct, kept as is.
  - `spark-job-settings-v2` adds the required fields `maxPathQueries` and `maxInputFiles`. Each must lie in `[1, ceiling]`, with ceilings 1000 and 100000.
  - Both limits are in `OperationalJobKeys`. `operationalJson` records `core.graph.max_windows`.
  - `EffectiveConfig.of` calls `Settings.checkAllValues`.
- `pipeline/InputDigests.scala`: sound but unfinished.
  - The bounded `list(conf, inputs, maxFiles)` was kept.
  - The callers in `SparkAnalytics` were finished in this run.
- Not started by the interrupted run, done now: the D-05 manifests, the README, the N3 seam, the Fixture, and the tests.
- No Step 1b work was removed.

## Delivered

1. **D-05.** Every manifest carries `runScope` and `runScopeRule`, because `runScope` is now a required argument of `LoadManifests.of`.
   - The DynamoDB run record has a `runScope` attribute. Its key stays `{runId}`.
   - s3vectors has `snapshotIdRule`: provenance only, never identity or a key.
   - The manifest version stays `spark-load-manifest-v2`.
2. **N4.** README updated.
3. **NIT-3.** Recommended values: `maxPathQueries` 100, `maxInputFiles` 10000 per run. The fixture uses 4 and 11.
   - Exceeding either limit is an error before output, with exit 2.
   - All three limits are in `operationalJson`, not in the digest.
4. **Config check.** `checkAllValues` is merged into the configuration errors.
5. **N3 seam** in `scholarchain.spark.SparkAnalytics`, with `main` delegating to it:
   - `runConfigured(settingsText, values: => Either[...], execute: EffectiveConfig => Either[Vector[String], RunOutcome])`
   - `runChecked(spark, cfg)`
   - `exitCode(result)`, where Left gives 2

   **Deliberate-failure probe:** the broken seam made `RunScopeSpec` fail with "the job ran 4 time(s) on a configuration error (RunScopeSpec.scala:81)", 7 passed and 1 failed. The probe was reverted, and a grep confirms no probe code remains.
6. **NIT-A.** The pins in SparkJobSettings, RunReport and Export are unchanged by inspection. In the InputDigests allowlist chain, `all` is now bounded by `maxInputFiles`. `SparkDriverSafetySpec` has not been rerun yet.

## Side effect

The v2 settings bump changes `summaryConfigJson`, and therefore `summaryConfigDigest` and every `sourceVersion` value, compared with a Phase 6 build. This is metadata only; `summaryId` does not change. N5's golden digest must be derived after this change.

## Commands

| Command | Result |
|---|---|
| `sparkAnalytics/scalafmtCheckAll sparkAnalytics/test` | EXIT=0, 79 passed, 0 failed (was 70) |
| `sbt check` | Stopped at `verifyBuildPins`: `./project/metals.sbt:6: version-shaped literal '2.1.2'; reference project/Versions.scala instead` |
| `sbt Test/compile` | crossModuleTests has 3 errors: `SparkUpstreamWireContractSpec.scala:137,170` and `SparkPipelineFixture.scala:342` (missing `maxPathQueries` and `maxInputFiles`) |
| `verify-tests-ran.sh --check` | STALE |

## Final top-level manifest fields (for storage-engineer)

| Manifest | Fields |
|---|---|
| neptune | manifestVersion, target, runId, outputRoot, tables, runScope, runScopeRule, runStatus, loadable, completionMarker, requiresCompletionMarker, loadRule, note |
| s3 | the common fields, plus runFiles |
| s3vectors | the common fields, plus snapshotId, snapshotIdRule, keyColumn, keyFormula, summaryFormatVersion, textColumn, textHashColumn, metadataColumns, keyBoundMetadataColumns, overwrittenMetadataColumns, metadataRule, embeddingModel, note |
| dynamodb | manifestVersion, target, runId, outputRoot, items, runScope, runScopeRule, runStatus, loadable, completionMarker, requiresCompletionMarker, loadRule |

The DynamoDB run-record item:
- key `{runId}`, written with `attribute_not_exists(runId)`;
- attributes: stage, status, runScope, codeVersion, configDigest, graphPolicyVersion, attempt, invariantFailures, runManifest, runMetrics.

## Stale tests/** items for test-engineer

1. `SparkPipelineFixture.scala:342` and `SparkUpstreamWireContractSpec.scala:137,170`: compile errors. Add the two new fields.
2. `RunScopeConfigContractSpec.scala`:
   - `:128-138`: N3 through `runConfigured`, plus a probe.
   - `:14-27`, `:132-133` and `:44-45`: stale comments.
3. `SparkDriverSafetySpec.scala:1018-1030` and `:802-812`: pin comments.
4. `SparkPipelineAdversarialSpec.scala`:
   - `:1099-1102` and `:1206-1221`: cover all four manifests' `runScope`/`runScopeRule`, the DynamoDB run record and `snapshotIdRule`.
   - `:1213-1214`: keep `snapshotId` scoped to s3vectors.
5. New: the input-file limit at count and count−1 through `runConfigured`.

## Blocker evidence

`project/metals.sbt` and `project/project/metals.sbt` were generated by Metals (sbt-bloop), dated Oct 19 15:38. They arrived with the D-07 grant. They break `verifyBuildPins` for every agent.
