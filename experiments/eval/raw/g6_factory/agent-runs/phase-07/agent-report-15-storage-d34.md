# Phase 7 S3, D-34: storage-engineer report (resumed after repair-27)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator.
- The gate is deferred (D-26 item 1, D-29 item 1).
- `crossModuleTests/Test/compile` fails in `tests/**`, which test-engineer owns. All 10 errors are in `SparkStorageLoadContractSpec`. They are expected, because the F2 signature changed.

## Orchestrator verification (2026-10-27)

**Scope.** A `find` for files newer than `repair-27-storage-d34-interrupted.md`, with `target` and `artifacts` pruned, lists exactly the agent's 21 files, all under `modules/storage/src/`.
- Main, 10 files: `dynamodb/GraphLastAttempt.scala` (new), `dynamodb/GraphLoadLedger.scala`, `neptune/GraphColumnContract.scala`, `neptune/GraphModel.scala`, `neptune/GraphRunDecoder.scala`, `neptune/GraphTarget.scala`, `neptune/NeptuneRunLoader.scala`, `neptune/read/GraphQuery.scala`, `neptune/read/GraphReadPort.scala`, `neptune/read/InMemoryGraphQueryExecutor.scala`.
- Test, 11 files: `ReadOnlySeparationSpec`, `GraphColumnContractSpec`, `GraphColumnDecodeSpec`, `NeptuneLoadLedgerSpec`, `NeptuneRunLoaderSpec`, `NeptuneRunPointerLoadSpec`, `GraphReadPortSpec`, `ReadFixtures`, `RunPointerReadSpec`, `RunPointerSpec`, `StoragePackageControlSpec`.

**Checksums.** The sha256 prefixes of all 10 main files match the agent's final values:

| File | sha256 prefix |
|---|---|
| GraphLastAttempt | `33198a264ea4` |
| GraphModel | `b15c8c31e5d8` |
| GraphTarget | `0d4a69b79e2c` |
| GraphColumnContract | `4f2da7990c84` |
| GraphRunDecoder | `0b9a4662ee1d` |
| NeptuneRunLoader | `cc639706b801` |
| GraphLoadLedger | `3f109e6b28b7` |
| GraphReadPort | `78cd8dc8ee16` |
| GraphQuery | `75044a47e5d7` |
| InMemoryGraphQueryExecutor | `7b08a55c529c` |

**Processes.** `tasklist` shows no `java.exe`.

**Recovery.** The agent verified `GraphModel.scala` at the repair-27 hash (`b4245fb3…`). It kept all of the partial F3 work and added `RunPointer.freshToken()`.

## Gate (targeted)

The final command was `storage/clean storage/test storage/scalafmtCheck storage/Test/scalafmtCheck crossModuleTests/Test/compile`. It exited 1 because of the pin compile only.
- `storage/test`: 681 succeeded, 0 failed.
- Both scalafmt checks: success.
- `crossModuleTests/Test/compile`: 10 errors in `SparkStorageLoadContractSpec`, at lines 545, 1258, 1285, 1299, 1317, 1338, 1611, 1634, 1665 (a cascade) and 1725.

**Probes.** Each was restored, with the sha256 equal before and after. The permission classifier denied none.

| # | Mutation | Result |
|---|---|---|
| 1 (F1) | Read-side per-window run-ID check bypassed | 4 failed |
| 2 (F3) | CAS compares on (runId, windows) | exactly the 2 ABA tests failed |
| 3 (Q2) | Last-attempt record skipped | 18 failed |

## Design

### F3: the pointer and its CAS

The stored RunPointer holds `runId`, `windowsJson`, `generation` (1 to 8999999999999999) and `loadToken` (8 to 64 characters from `[A-Za-z0-9_-]`).

`current-run-v1` returns all four fields. Its text is constant, and its ID was kept, not bumped. The strict decoder takes exactly these four keys.

**Advancing.**
- The loader reads generation g at the start. Its next pointer is (run, windows, g+1, a fresh token), or generation 1 when there is no pointer.
- If the pointer already names this run and window set, the next pointer is the same pointer, and the load only re-checks it.

**`advancePointer` rules.**
- `next.generation` must equal expected + 1.
- A stored pointer equal to `next`, including generation and token, returns `AlreadyCurrent`. Lost-ack recognition therefore never relies on the runId.
- The pointer advances only if the stored generation equals the expected generation. Any other case returns `StaleState`, with no change.

**Tests.**
- ABA at unit level (`RunPointerSpec`) and at loader level (`NeptuneRunPointerLoadSpec`): the pointer stays (A, g+2).
- A different load of the same run is not mistaken for this one, because the token differs.
- Reloading an older run moves the generation forward (A, B, A gives 3).

### F1: per-window run ID

Each window stores `m_<start>_<end>_runId`. It is a loader property (`GraphColumnContract.RunIdProperty`), so Spark cannot supply it. The per-window property count is now 23 (18 always present, 5 optional).

**Writing.** It is written for every window the run produces for that researcher, on every load.

**Reading.** A window is served only if it is in the pointer's set and its `m_<w>_runId` equals the pointer's runId. The node-level `prov_runId` check stays.
- If the window's run ID is absent or names another run, the window is not present for that researcher: no view, and its keys are not read.
- If it is malformed, the read returns `StorageError.Invalid`.

**Deletion plan.** Stale windows show up in it with their `runId` property.

**Tests (`NeptuneRunPointerLoadSpec`).**
- A researcher loses a window that the run keeps for others (checked with and without a window).
- A coauthor-only window.
- Reloading an older run.
- The window run ID is written on every load.
- An absent or other-run window run ID means "not present"; a malformed one is refused.
- The unchanged-rerun idempotency test still passes.

### Q2: the per-target last attempt

**Storage.** An additive item in the RunLedger table, with no new table and no TTL.
- Partition `runId = "scholarchain-target"`.
- Sort key `last-attempt#neptune#<env>#<runScope>`.
- Fixed attributes: `attemptRunId`, `outcome`, `at`, `failedStep`, `errorClass`, and the pointer before and after (state, runId, generation, windows).

**Reading the pointer after a failure.** It is read once, best effort. If the read fails, the record says Unknown and never guesses.

**Writing.**
- First write: `putIfAbsent`, with own-write recognition.
- Later writes: updates conditioned on the version, with up to 3 attempts.
- An unchanged rerun writes nothing.
- Reads are strict.

**Ledger port.**
- The port returns `LedgerResult(run, lastAttempt)`, and both writes are always attempted.
- The ledger never masks the load result. A refusal before any data write records nothing.
- The record keeps no history; the per-run items keep the history.

**Tests.** 10 Q2 tests in `NeptuneLoadLedgerSpec`.

### F2 and N1

**F2.**
- The constructor is `NeptuneRunLoader(source, rows, target, layout, ledger, retry, clock, loadTokens)`. The ledger is required and has no default.
- `Unconfigured` is renamed `GraphLoadLedger.NoLedgerForTests`. It stays in main, because `crossModuleTests` sees only storage main.
- `load(root)` returns `NeptuneLoadAttempt(result, ledger)`, on Left as well, and `loadReported` is removed.
- Compile-time test (`ReadOnlySeparationSpec`): "missing argument for parameter ledger", with a positive control.

**N1.** The class doc now names `WindowNotServed` and the per-window run-ID rule.

## For the pin (test-engineer)

1. Add `GraphLoadLedger.NoLedgerForTests,` before `RetryPolicy.NoWait` in all 9 `new NeptuneRunLoader(...)` calls, and import `scholarchain.storage.dynamodb.GraphLoadLedger`.
2. Append `.result` to every `NeptuneRunLoader.load(...)`. The error at line 1665 is a cascade from the missing `.result`.
3. Add `dropped + "runId"` to the dropped-window expected removals.
4. Optional:
   - check the pointer generation: 1 after run A, 2 after run B;
   - add a real-Spark F1 case. Spark writes a metrics row only when P > 0, so this needs an author with publications in one of the two windows only.

## Risks and notes

- **`NoLedgerForTests` lives in main.** A production composition could pass it by mistake. It is clearly named.
- **Real adapter.** It must implement the generation CAS as an atomic conditional write, and store `generation` and `loadToken` (gap 3, D-33 item 4).
- **Node width.** A node can carry up to 736 window properties (23 × 32). This is unmeasured; it is already in the bounded-AWS backlog.
- **Guard false blocks during the run.** `secret-read` (on `a.key`), `unknown-cwd-target` and `command-too-long`. Each was handled with the Edit tool. None was retried.
