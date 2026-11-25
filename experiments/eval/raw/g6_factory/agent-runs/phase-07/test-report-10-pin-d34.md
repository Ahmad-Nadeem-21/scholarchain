# Phase 7 S3: test-engineer pin update for D-34

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator. The gate is deferred (D-26 item 1, D-29 item 1). There are no production findings.

## Orchestrator verification (2026-10-27)

- **Scope.** `find` for files newer than `agent-report-15-storage-d34.md` lists exactly one file: `tests/contracts/.../SparkStorageLoadContractSpec.scala`. Its sha256, `747bf884347029b0…`, matches the agent's.
- **JVMs.** No `java.exe` is running.

## Results

All runs used Temurin 17 with plain `sbt -batch`.

| Step | Result |
|---|---|
| `crossModuleTests/Test/compile` | EXIT=0. The 10 pin errors are gone. |
| `crossModuleTests/testOnly` on the three suites | EXIT=0. 73 succeeded, 0 failed. |
| `crossModuleTests/Test/scalafmtCheck` | EXIT=0 |

Per-suite results:

| Suite | Passed |
|---|---|
| SparkStorageLoadContractSpec | 31/31 (one new F1 test) |
| StoragePackageBoundaryContractSpec | 8/8 |
| SparkPipelineAdversarialSpec | 34/34 |

## Changes

1. **Loader calls.** All 9 loader calls pass `GraphLoadLedger.NoLedgerForTests`, and `.load(...)` is followed by `.result`. Three attempts assert the ledger outcome `NotConfigured`.
2. **Dropped-window removals.** The expected removals now include `runId`.
3. **Pointer generation.**
   - After run A: generation 1, empty `previousPointer`, and a well-formed token.
   - After run B: generation 2, `previousPointer` equals A's, a different token, and `currentPointer` equals `repB.pointer`.
4. **Real-Spark F1 case.** A separate pair of Spark runs under `root/f1-a`, `root/f1-b` and prefix `spark/f1`, all inside `tests/**`. Work F1B is dated 2022 in run A and 2020 in run B.

## F1 evidence

**Windows with metrics, by run:**

| Researcher | Run A | Run B |
|---|---|---|
| Mo | 2020-2021, 2022-2023 | 2020-2021 |
| Pat | 2022-2023 | both |
| Oz | 2022-2023 | 2022-2023 |
| Ned | 2020-2021 | 2020-2021 |

**Pointer after run B:** generation 2. The window set is both windows, so Mo is the only researcher who lost a window.

**Graph after run B:**
- Mo's `m_2022_2023_runId` is A's run ID, and `m_2020_2021_runId` is B's.
- Pat's and Oz's `m_2022_2023_runId` are B's.

**Deletion plan:**
- 23 property removals on Mo, exactly the `m_2022_2023_*` set (including `presentOptionalJson` and `runId`). The plan equals an oracle across all four researchers.
- One edge deletion: the A-only Mo–Pat 2022-2023 edge. It is still in the graph and carries A's run ID.

**Read port after run B:**
- `researcher(Mo)` returns 2020-2021 only.
- `researcher(Mo, 2022-2023)` returns `Some(view)` with empty metrics.
- Pat and Oz are served with B's values.
- `coauthors(Mo, 2022-2023)` is empty.
- `coauthorEdge(Mo, Pat, 2022-2023)` is `None`.
- `neighbourhood(Mo, 2022-2023)` is empty.

## Probe

The probe mutated test code only.

| Mutation | Result | sha256 before and after |
|---|---|---|
| Assert that Mo's lost window is served (line 2135) | F1 test FAILED | `747bf884…0b51`, identical |

## Notes

- **Agent's note: empty metrics on a lost window.** A window-bound `researcher` lookup for a window the researcher lost returns `Some(view)` with empty metrics. A caller might misread that as "no publications".
- **Orchestrator's note on that.** Spark writes a metrics row only when P > 0. So for the current run, "no metrics row in this window" does mean the researcher has no publications there. The empty result is accurate for run B. The reviewer is asked to confirm this.
- **Runtime.** The F1 case adds two real Spark runs, about 1 to 2 minutes. The three-suite run took 5 min 51 s.
- **Guard blocks.** Two commands were blocked: one with a loop variable in `sed`, one with a variable redirect target. Neither was retried; the agent used literal paths and the Edit tool instead.
