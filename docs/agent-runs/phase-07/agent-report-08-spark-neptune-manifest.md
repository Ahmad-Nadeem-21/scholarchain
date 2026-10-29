# Phase 7 D-26 item 4, part 1: spark-engineer, neptune.json paths

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design (D-26 item 1: the gate comes at the end of S3).

## Orchestrator verification (2026-10-24)

- **Scope.** `find` over `modules/*/src`, `modules/spark`, `tests`, `build.sbt` and `project`, newer than `constitutional-files-pending.md` (the last file edited before dispatch), with `target` and `artifacts` pruned. It lists exactly the six files the agent reported, all under `modules/spark/`.
- **Checksums.** All six `sha256sum` values match the agent's final values:

| File | sha256 |
|---|---|
| `README.md` | `e465039df298289005a1ceab865fbfe3511cabb79fe6afbf5931f3b422032bdb` |
| `SparkAnalytics.scala` | `bf5a699b79f519aa509c270c371d59cd57d885cb97095eb2d516e11847d1bbc3` |
| `pipeline/Export.scala` | `d4b1d7ea7b89568110652096d80ff2787c74c2ede6a8119fe040af1f5ef7bdeb` |
| `pipeline/RunReport.scala` | `f21f4ad4e1752e2795effdb8b98013fe9a561a59bc623f52f0e7f25f5a556d20` |
| `PipelineSpec.scala` (test) | `6d016be8c46a9c0a2e487f989c3d18830bf74a75a70c96114232de2e45fc92c9` |
| `RunScopeSpec.scala` (test) | `9b363cca6387eda2e298f396e4404461c55cb37ab3d7bfdfaef9f19e1c52d317` |

- **JVMs.** `tasklist` after the run shows no `java.exe`.

## Change

- **`neptune.json` adds `edges/coauthor_support`.** The entry has role `evidence` (the table's existing role), `idColumn` `edgeId`, and null label, from and to columns. It is identical to the table's `s3.json` entry, and the test asserts that.
- **`neptune.json` adds `runFiles`.** The value is `{"runManifest": "run/run-manifest.json", "runMetrics": "run/run-metrics.json"}`, the same shape and values as in `s3.json`.
- **The version is now `spark-load-manifest-v3`, in all four manifests.** `LoadManifests.Version` is a single constant. Storage's strict readers reject unknown keys and tables, so the change is not additive. The other three manifests change only in the `manifestVersion` string.
- **Unchanged:** stable IDs, run IDs, `summaryId` and table content.
  - These suites passed unchanged: `InputSnapshotRenderSpec` (pinned run IDs `run:v1:716110a9…`, `run:v1:a3f02007…` and `ssv:v1:5ac7c900…`), `PipelineSpec` (RunId consistency), `SummaryKeySpec` and the determinism test.
  - The Parquet files were not hashed before and after.

## Gates

All runs used Temurin 17.0.20.1 and plain `sbt -batch`.

| Run | Result |
|---|---|
| `testOnly` on PipelineSpec, RunScopeSpec, ContractSpec, InputSnapshotRenderSpec and SummaryKeySpec | EXIT=0, 56 succeeded, 0 failed |
| `sparkAnalytics/scalafmtCheck`, `Test/scalafmtCheck` and `crossModuleTests/Test/compile` | EXIT=0 |
| **Probe:** coauthor_support targets changed from `N` to `S` | the D-26 test FAILED, EXIT=1 |

**How the probe was restored.** It was restored with the Edit tool, and the sha256 is `bf5a699b…bbc3` both before and after. The guard blocked a byte-copy `cp` whose path was in a variable (`opaque-write-argument`), and the agent did not retry.

## Downstream updates needed (not edited by spark-engineer)

**storage-engineer (S3b):**
- `LoadManifest.Version` must become v3, and the v2 doc mentions must be updated in `LoadManifest.scala`, `S3RunLoader.scala`, `DynamoRunLoader.scala`, `NeptuneRunLoader.scala` and `NeptuneManifest.scala`.
- `NeptuneManifest`: add `runFiles` to `Keys`, and add `edges/coauthor_support` to `NeptuneTables.All` as an evidence table that is never loaded.
- Tests: `NeptuneManifestSpec.scala:41` will fail, `NeptuneFixtures` and `Fixtures` need the new table and `runFiles`, and the `LoadManifestSpec.scala:133` title must change.

**test-engineer (pin):**
- `SparkPipelineAdversarialSpec.scala` has v2 literals at lines 1119, 1241 and 1258, and a comment at line 337.
- `SparkStorageLoadContractSpec` will fail until storage reads v3.
- `SparkUpstreamWireContractSpec` was not run.

## Effect on the accepted S1 and S2 readers

The S3 and DynamoDB loaders reject real Spark output until storage moves to v3. Their storage-local fixtures use the storage constant, so they keep passing until S3b changes it.
