# Phase 7 D-40 item 3 (n5): test-engineer real-Spark pin through the text writer, vector loader and query port

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run. No storage or Spark defect was found.

## Orchestrator verification (2026-10-28)

- **Scope.** `find .` for files newer than `agent-report-24-storage-d40.md`, with the usual paths pruned. It lists only the new `tests/contracts/scholarchain/tests/contracts/SparkVectorLoadQueryContractSpec.scala` and the orchestrator's own `decisions.md`.
- **Checksum.** The spec's sha256 is `23a168c234f5ce249d17f0ad19c1517e866bfd50825a8bbba0865255f7254a2c`, which matches the agent's value.
- **Unchanged.** The shared `SparkStorageLoadContractSpec` and `SparkPipelineFixture` are untouched, so the S4a and Neptune pins are unchanged.
- **JVMs.** Only the two pre-existing `java.exe` processes are running.

## Results (summary)

**Fixture.** A separate spec makes its own two real Spark runs (three path queries, two windows), so collaboration-path is now covered by real data:

| Run | Windows | collab-path | community | paper | profile | topic | Total |
|---|---|---|---|---|---|---|---|
| A | 2020-2021, 2022-2023 | 3 | 3 | 4 | 7 | 1 | 18 |
| B | 2020-2021 | 2 | 2 | 4 | 5 | 1 | 14 |

**Real reject count: 0.** `VectorLoadSettings(0)` advanced the pointer, and the ledger records LOADED with `rejectedVectors = 0`.

**11 tests ("n5 ..."):**
1. Fixture run A: COMPLETE, with all five document types.
2. Fixture run B: a different COMPLETE run, with A-only keys present.
3. S3 load:
   - texts created 18, matching the accepted rows;
   - every text object equals Spark's text and hash;
   - a rerun creates 0.
4. Vector load: pointer at generation 1 on run A, with the model recorded, and the ledger LOADED.
5. Pointer windows equal Spark's window keys.
6. Read-back for all 5 types and every window:
   - the hits are exactly this run's keys, all with this run's `runId`;
   - every `textRef` resolves, and `ContentHash.of(text)` equals both `textHash` and Spark's hash;
   - `dropped = 0`.
7. Window 1990-1994 gives `WindowNotServed`, with 0 executor queries. An in-set control makes exactly 1 query.
8. A vector load without the text load gives `NotFound`: no pointer, `NoCurrentRun` on open, and the ledger FAILED at `check-summary-text`. After the text load, the same vector load completes.
9. Run B after run A:
   - the pointer moves to generation 2, run B, windows `[2020-2021]`;
   - the deletion plan holds exactly the 4 A-only keys, so the stale vectors are still in the index;
   - a fresh port serves only B's keys;
   - window 2 gives `WindowNotServed` with 0 queries.
10. In-spec negative controls.
11. The test s3a file system is removed from the shared session afterwards.

**Commands.** Temurin 17.0.20.1, plain `sbt -batch`.

| Command | Exit | Result |
|---|---|---|
| `crossModuleTests/Test/compile` | 0 | |
| `testOnly` on the new spec | 0 | 11/11 |
| `crossModuleTests/Test/scalafmtCheck` | 0 | |
| `crossModuleTests/test` | 0 | 419 tests, 40 suites, 0 failed (previously 408, now +11) |

- The full `crossModuleTests/test` took 1273 s. The Bash tool moved it to the background at its 600 s limit, and the captured output records EXIT=0 and "All tests passed".

**Probes.** These were on the test side only. The spec's sha256 is unchanged after restore.

| Probe | Mutation | Result |
|---|---|---|
| A | S3 load without texts | 8 failed, with "object not found: .../summaries/<id>.txt" |
| B1 | One text corrupted | `ContentHash.of(text) != hit textHash` |
| B2 | Wrong pointer windows | Failed |
| B3 | In-set window asserted as refused | Failed |
| B4 | Run B replaced by A | The pointer run assertion failed |

**Risks.**
- The new spec adds about 3 minutes, and crossModuleTests now takes about 21 minutes.
- Test 9 pins the exact deletion-plan key set.
- The in-memory search is exact, while S3 Vectors is approximate.
