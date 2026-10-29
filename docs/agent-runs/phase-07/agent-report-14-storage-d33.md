# Phase 7 S3, D-33 items 1-3: storage-engineer report

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator. The gate is deferred (D-26 item 1, D-29 item 1).

## Orchestrator verification (2026-10-26)

**Scope.** A `find` newer than `decisions.md` (D-33, edited just before dispatch) lists exactly the agent's 12 files, all under `modules/storage/src/`.
- Main:
  - `StorageError.scala`
  - `dynamodb/GraphLoadLedger.scala` (new)
  - `dynamodb/RunLedger.scala` (doc comment only)
  - `neptune/NeptuneRunLoader.scala`
  - `neptune/GraphDeletionPlan.scala`
  - `neptune/read/GraphQuery.scala`
- Test:
  - new: `neptune/NeptuneLoadLedgerSpec.scala` (17 tests) and `consumer/WindowNotServedConsumerSpec.scala` (3 tests)
  - changed: `NeptuneRunLoaderSpec`, `NeptuneRunPointerLoadSpec`, `GraphReadPortSpec`, `RunPointerReadSpec`

**Checksums.** The sha256 prefixes of the 6 main files match the agent's final values:

| File | sha256 prefix |
|---|---|
| `StorageError.scala` | `cef19a0b80f2` |
| `GraphLoadLedger.scala` | `aeb760213e38` |
| `RunLedger.scala` | `cdba9b112dc5` |
| `NeptuneRunLoader.scala` | `82b75db16bcf` |
| `GraphDeletionPlan.scala` | `226846c63b7b` |
| `GraphQuery.scala` | `29d14b1633f5` |

**Processes.** No `java.exe` running.

## Gate (targeted)

`storage/clean storage/test storage/scalafmtCheck storage/Test/scalafmtCheck crossModuleTests/Test/compile`, run with Temurin 17:
- EXIT=0.
- 657 succeeded, 0 failed, 35 suites.
- No warnings.

**Probes.** Each was restored by sha256, and the classifier denied none.

| # | Mutation | Result |
|---|---|---|
| 1 | Ledger failure record skipped | 8 failed |
| 2 | Generic `InvalidArgument` returned instead of `WindowNotServed` | 7 failed |

## Design

### 1. Failed loads in the RunLedger (D-33 item 1)

**Storage.** A new item kind in the existing RunLedger table and run partition:
- key `runId`, `sk = "load#neptune"`;
- `recordVersion` = `dynamodb-graph-load-status-v1`;
- `status` is FAILED or LOADED.

No new table, TTL or index.

**Fields:** `target`, environment, runScope, `version` (optimistic lock), `failureCount`, `lastFailedStep` (`upsert-batch-<n>-of-<total>` or `advance-pointer`), `lastErrorClass`, `lastErrorMessage` (ASCII, at most 512 characters), `lastFailedAt`, the previous pointer, and `lastLoadedAt`. Reads are strict.

**When a failure is written.**
- Recorded: a failure after the first data write attempt, or at the pointer advance, including a CAS conflict.
- Not recorded: a refusal before any data write. That covers manifest, gate, scope, decode, inventory, the claim and the marker. A test asserts zero ledger calls for these.

**Success and idempotency.**
- A later success moves FAILED to LOADED with a conditional update, and the history is kept.
- The first write is `putIfAbsent`. Later writes are version-conditioned updates, with at most 3 attempts.
- A lost acknowledgement is recognised, so a failure is not double-counted.
- A ledger-scope mismatch gives `ScopeMismatch` with no write.

**When the ledger write itself fails.**
- The load result is never masked. `loadReported(root)` returns `NeptuneLoadAttempt(result, ledger: LedgerOutcome)`, where the outcome is NotConfigured, NotRecorded, Recorded or Failed.
- `load(root)` is unchanged.

**Wiring.**
- `GraphLoadLedger` is a port; `DynamoGraphLoadLedger` implements it.
- The `NeptuneRunLoader` constructor gains two new trailing parameters with defaults: `ledger = GraphLoadLedger.Unconfigured` and `clock`.

**Contract change (explicit, additive).** There is a new item kind. `RunRecord`, `RunLedger.get`, the key schema, the scope item and `DynamoRunLoader` are all unchanged.

### 2. Deletion plan format

`neptune-deletion-plan-v3`. The doc comment says v2 and v3 digests are not comparable (edge hashes now come from `EdgeHash`).

### 3. Out-of-set windows (D-33 item 3)

**New error.** `StorageError.WindowNotServed(window, runId, servedWindows)`, ASCII-escaped and not transient. It is returned before any query by all four window-bound templates.

**Telling it apart.** `WindowNotServedConsumerSpec`, in `scholarchain.consumer` outside the storage package, matches it distinctly from InvalidArgument, Transient and IntegrityFailure. Its `classify` function is exhaustive over the sealed `StorageError`.

**Other modules.** None of rag, services, core or spark references `StorageError`.

## For the pin (test-engineer)

- The 1990-1991 researcher and coauthors calls (~1423 and ~1462 in `SparkStorageLoadContractSpec`) now return `Left(WindowNotServed(...))`.
- No `planVersion` assertion exists in `tests/**`.
- The new `NeptuneLoadReport.ledger` field has a default.
- The D-32 pin list is unchanged.

## Risks the agent raised (for the gate)

- **Unconfigured default.** The default ledger is `Unconfigured`. Until a composition root passes a real `DynamoGraphLoadLedger`, failed loads are recorded nowhere. Tests make this visible as `NotConfigured`. Wiring belongs to services or Phase 12.
- **Crash window.** A crash between the graph outcome and the ledger write leaves no record. Without a cross-store transaction this cannot be closed. A "load started" record would close it, but that was not requested.
- **Lost-ack recognition on update.** The real adapter must use `ReturnValuesOnConditionCheckFailure=ALL_OLD`, which is already in the backlog.
