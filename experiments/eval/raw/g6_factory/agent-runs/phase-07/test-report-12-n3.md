# Phase 7 S3: test-engineer n-3 and pin rerun (D-36)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator. The gate is deferred. Auto mode was off, so the human approved each command. There are no production findings.

## Orchestrator verification (2026-10-28)

**Scope.** A repository-wide `find` for files newer than `agent-report-17-storage-m-1.md` (pruning `.git`, `target`, `artifacts`, `node_modules`, `.bsp` and `.metals`) lists exactly one file: `tests/contracts/.../SparkStorageLoadContractSpec.scala`, sha256 `2ee3df31706ea7656c4e2bfef3e6f80411e97dd1cae0b1958a49fad527dabdaa`. This matches the agent's report.

scalafmt reported "Formatting 2 Scala sources" but changed only that one file's content.

**JVMs.** No `java.exe` is running.

## Change

The m1 unchanged-rerun block (around lines 2206-2217) now captures `pointerCalls` and `writeCalls` before the rerun. After the rerun it asserts:
- `upsertCalls`, `pointerCalls` and `writeCalls` are unchanged;
- `pointerStep == PointerStep.AlreadyCurrent`;
- the pointer is equal to its earlier value.

`PointerStep` was added to the imports.

## Runs

All runs used Temurin 17 and `sbt -batch`. Exit codes are sbt's own, with output redirected to the scratchpad.

| # | Command | Exit | Result |
|---|---|---|---|
| 1 | scalafmt, then `testOnly` on SparkStorageLoadContractSpec, StoragePackageBoundaryContractSpec and SparkPipelineAdversarialSpec, then scalafmtCheck | 0 | 75 succeeded, 0 failed |
| 2 | Probe run, SparkStorageLoadContractSpec | 1 | as intended |
| 3 | `crossModuleTests/test` and `crossModuleTests/Test/scalafmtCheck` | 0 | 39 suites, 400 succeeded, 0 failed |

Run 3 is the whole `tests/**` aggregate.

## Probe

| State | sha256 | Result |
|---|---|---|
| original | `2ee3df31…` | green |
| mutated: `pointerCallsBefore = target.pointerCalls - 1` | `0541602a…` | 1 failed: "3 did not equal 2 an unchanged rerun makes zero pointer calls" (`:2214`) |
| restored | `2ee3df31…` | green in run 3 |

## Notes

- **Run time.** `crossModuleTests/test` takes about 24 minutes. SparkStorageLoadContractSpec alone takes about 16.
- **No production findings.**
