# Phase 7 S3: test-engineer pin updates, m6 and n1 (D-31 item 3a, D-32, D-33)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator. The gate is deferred (D-26 item 1, D-29 item 1). There are no production findings.

## Orchestrator verification (2026-10-26)

**Scope.** `find` for files newer than `agent-report-14-storage-d33.md` lists exactly 2 files, both under `tests/contracts/`. Their sha256 values match the agent's report.
- `SparkStorageLoadContractSpec.scala`: `8a5ff25cd454…`
- `StoragePackageBoundaryContractSpec.scala` (new): `a72b78e8bfbd…`

**Probe cleanup.** No probe file remains in `tests/contracts/`.

**JVMs.** No `java.exe` is running.

## Results

The final run used Temurin 17 and plain `sbt -batch`.
- Command: `crossModuleTests/testOnly SparkStorageLoadContractSpec StoragePackageBoundaryContractSpec SparkPipelineAdversarialSpec`, then `crossModuleTests/Test/scalafmtCheck`.
- EXIT=0. 72 succeeded, 0 failed.

| Suite | Passed |
|---|---|
| `SparkStorageLoadContractSpec` | 30/30 |
| `StoragePackageBoundaryContractSpec` | 8/8 |
| `SparkPipelineAdversarialSpec` | 34/34 |

An earlier run named `SparkPipelineAdversarialSpec` under the wrong package. That suite was then run separately, and all three suites were included in the final run.

## Pin updates

- **Opening the port.** A successful open makes 2 calls, and the pointer is pinned to (run A, [2020-2021, 2022-2023]). Each refusal still makes 1 call.
- **Out-of-set window (1990-1991).** All four calls return `WindowNotServed("1990-1991", runId, [W1, W2])`, which is not transient, and the call count does not change.
- **Dropped window.** The expected removals per researcher are now 22, adding `presentOptionalJson`.
- **Plan version.** It is asserted as `neptune-deletion-plan-v3`, in both the constant and the JSON.
- **Strict `mentionIds` check.** It accepted real Spark output.

## n1 evidence

**Fresh-load comparison.** `expectedAfterDigest` equals the fresh-B digest, `sha256:ad56e096ef74…`, and both give 20 nodes and 27 edges.

**After loading B into the same target:**
- The pointer is (runB, [2020-2021]).
- 2022-2023 is refused with `WindowNotServed` on all four calls.
- The Mo–Pat W2 edge is still in the graph, with A's `prov_runId`, and it is not served.
- Every B researcher is served with B's W1 metrics only.
- Every B researcher node and coauthor edge carries B's `prov_runId`. That includes Ned and Oz, whose content is otherwise unchanged.

## m6 (`StoragePackageBoundaryContractSpec`)

**Rule (a).** No module other than storage, and nothing under `tests/**`, declares a `scholarchain.storage` package.
- Scan: core 27, entity-resolution 34, hadoop 50, spark 32, rag 0, services 0; tests adversarial 21, contracts 11, integration 15.
- The split form (`package scholarchain` then `package storage`) and nested clauses are detected.
- Result: 0 violations.

**Rule (b).** `modules/services/src/main` never references `InMemoryGraphTarget`, `InMemoryGraphQueryExecutor` or `InMemoryDynamoStore`.
- Result: 0 hits. Services has no sources yet, so this passes vacuously, but the services source root is required to exist.

**Guards against a vacuous pass:**
- the expected module list is the union of `build.sbt`, `modules/` and the CLAUDE.md table, and a missing `src` fails the test;
- the scan must cover at least 100 files;
- detector tests run on planted text;
- a positive control finds at least 20 of storage's own declarations.

## Probes

| Probe | Mutation | Result | Restore |
|---|---|---|---|
| m6 | A planted `package scholarchain.storage.probe` file | 1 failed | file removed (verified) |
| n1 | Asserting that the A-only W2 edge is served | 1 failed | sha256 back to `8a5ff25c…` |

## Notes

- Rule (b) passes vacuously until Phase 10, and it does not list the other fakes (`InMemoryObjectStore`, `InMemoryGraphRowSource`).
- `crossModuleTests/Test/scalafmtCheck` lists only the changed files. `sbt check` runs `scalafmtCheckAll` (review-report-09 n2).
