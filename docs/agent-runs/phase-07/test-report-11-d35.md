# Phase 7 S3: test-engineer D-35 pass (m2, n4, pin changes)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator. The gate is deferred (D-26 item 1, D-29 item 1). There are no production findings.

## Orchestrator verification (2026-10-27)

- **Scope.** `find` for files newer than `agent-report-16-storage-d35.md` lists exactly 2 files under `tests/contracts/`. Both sha256 values match the agent's:
  - `StoragePackageBoundaryContractSpec.scala`: `aa23a78911eb…`
  - `SparkStorageLoadContractSpec.scala`: `1caa46f05337…`
- **JVMs.** No `java.exe` is running.

## Results

Command, run with Temurin 17:

```
crossModuleTests/Test/scalafmt
crossModuleTests/testOnly StoragePackageBoundaryContractSpec SparkStorageLoadContractSpec SparkPipelineAdversarialSpec
crossModuleTests/Test/scalafmtCheck
```

EXIT=0. 75 tests succeeded, 0 failed, 0 canceled.

| Suite | Passed |
|---|---|
| StoragePackageBoundaryContractSpec | 10 |
| SparkStorageLoadContractSpec | 31 |
| SparkPipelineAdversarialSpec | 34 |

## Changes

### m2

- **Rule (b).** It now scans the main sources of every module except storage. Before, it scanned services only. It forbids the three in-memory fakes and `NoLedgerForTests`, matched as whole words. The test assembles the name `NoLedgerForTests` at run time.
- **Scope.** 76 main files: core 11, entity-resolution 20, hadoop 27, rag 0, services 0, spark 18. 0 violations.
- **New tests.**
  - A detector test plants files in a temporary modules tree. It checks that a clean tree passes, that each plant fails, that matching is whole-word only, and that a module outside the list is not scanned.
  - A positive control checks that storage main names exactly the 4 forbidden names.
- **Guards kept.** The non-vacuity guards remain. New ones: at least 50 main files are scanned outside storage, and no storage path is in that scan.

### Pin

- **Previous assertions.** No literal `current-run-v1` was present, and no assertion depended on a rerun that writes returning AlreadyCurrent.
- **New assertions (end of the F1 test).**
  - Reloading A over B moves the pointer from (B, g2) to (A, g3). `previousPointer` is B's pointer, and the token is new.
  - An unchanged rerun of A leaves the pointer identical and makes zero upserts.
- **Read order.** Not asserted in the pin, because the order is not observable outside storage's own tests. It is covered there.

## Probes

Each probe was restored, and the sha256 after restore equals the original.

| Probe | Mutation | Result |
|---|---|---|
| m2-A1 | Rule (b) scan widened to include storage | "(b) ..." failed |
| m2-A2 | Forbidden name changed to `NoLedgerForTestsX` | Detector test and positive control failed (3 failed in total with A1) |
| n4 | F1 fixture `f1Cfg("b", 2020)` changed to `2022`, so Mo keeps 2022-2023 | The F1 lost-window setup assertion failed at `:2002` |

No physical file was planted under another owner's `modules/*/src/main`.

## Notes

- The scans read source text only. A reference built by reflection or string concatenation is not seen.
- rag and services have 0 main files, so for them the widened rule is covered by the detector test only.
- Backlog note (D-35 item 4): with a single loader, the pin sequence A, B, A, A behaved as D-35 specifies.
