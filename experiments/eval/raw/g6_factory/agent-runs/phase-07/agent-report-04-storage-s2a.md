# Phase 7 Step 2, sub-step S2a: storage-engineer (DynamoDB port, fake, conditional writes, RunLedger)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. Authority: `prompt.md` Step 2 item 3, D-05, D-17.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run after code review.
- domain-engineer is **not** needed: core already has `stores.dynamodb_table_prefix` (`StoreSettings.dynamodbTablePrefix`).
- S2b, S2c, S3 and S4 were not started.

## Orchestrator verification (2026-10-21)

- **Probe reverts.** `sha256sum` of the four probed files matches the agent's values:
  - `InMemoryDynamoStore` cc588219…dad6
  - `DynamoRunLoader` 5847fa76…aa5
  - `RunLedger` 5b4fea71…acfd
  - `LoadManifest` 951d733c…55a2
- **No leftover mutations.** `grep` for `true ||`, `false &&` and `noSuchAttribute` in storage main code finds 0.
- **Scope.** `git status` shows no new changes outside `modules/storage/`.

## Files

**New in `modules/storage/src/main/scala/scholarchain/storage/dynamodb/`:**
- `DynamoModel.scala`
- `InMemoryDynamoStore.scala`
- `RunLedger.scala`
- `DynamoRunLoader.scala`

**New tests:**

| Spec | Tests |
|---|---|
| `DynamoStoreContractSpec` | 36 |
| `RunLedgerSpec` | 14 |
| `DynamoManifestSpec` | 14 |
| `DynamoRunLoaderSpec` | 23 |

**Modified:**
- `manifest/LoadManifest.scala`:
  - adds `DynamoManifestReader`;
  - `readHeader` gains an optional `tablesRequired`;
  - `LoadGate` gets overloads that take a `RunScope`.

  S3 behaviour is unchanged, and its tests still pass.
- `Fixtures.scala`

## Port: `scholarchain.storage.dynamodb.DynamoStore`

The port has exactly five members: `limits`, `put`, `get`, `update`, `query`. A test pins this set.

- **`put`** always requires a `Condition`.
- **`update`** adds `attribute_exists(pk)`, so it never inserts a new item. It also cannot set key attributes.
- **`get`** is strongly consistent.
- **`query`** reads a single partition. Page size is 1–1000, and a page is also cut at 1 MB.
- **Deletes:** none, and no unconditional put. Removal is possible only through `DynamoOps.planDeletion`, which returns data and requires human approval.
- **Failed condition:** reported as `WriteResult.ConditionFailed(existing)`, an ordinary outcome rather than an error.
- **`AttrValue`** is S | N(BigDecimal) | Bool | Null | L | M.
- **`Condition`** is a closed ADT. Callers cannot supply expression strings.
- **`RetryingDynamoStore`:**
  - retries `Transient` only, 4 attempts, delays 50/100/200 ms, capped at 800 ms, `maxAttempts` at most 10;
  - counts its retries;
  - never retries a refusal or a failed condition.
- **`InMemoryDynamoStore`:** check and apply run under one lock, so exactly one concurrent writer wins. It applies the same rules and the 1 MB page cut, and provides fault-injection hooks.
- **SDK adapter:** none was written. The order allowed one, but an untested adapter would be dead code.

## RunLedger schema

- **Table name:** `<stores.dynamodb_table_prefix>-<env>-<scope>-run-ledger`. That gives four tables for dev and staging × bounded and full.
- **Keys:** partition key `runId` (S), sort key `sk` (S). The run record uses `sk = run-record`.
- **Indexes and TTL:** no GSI. No TTL, because the ledger is the audit trail.
- **Record:** `dynamodb-run-record-v1`, 20 attributes, deterministic, with no timestamp. It includes:
  - stage, status, runScope, environment, invariantFailures and snapshot;
  - codeVersion, configDigest, graphPolicyVersion and attempt;
  - outputRoot, runManifest and runMetrics, with their sha256 hashes;
  - loadManifestUri and loadManifestHash.
- **Validation:**
  - `snapshot` must pass `SnapshotLabel.parse`.
  - Inputs must pass `InputSnapshot.parse`, and each input label must equal the metrics label (D-14 item 1).

## Scope record in each table

- Each table holds one item with `runId = "scholarchain-target"`, `sk = "scope"`, record version `dynamodb-target-scope-v1`, plus `environment` and `runScope`.
  - That partition value is not a valid run ID, so it cannot collide with a run record.
- The item is claimed with `attribute_not_exists(runId)` and is never replaced.
- A mismatch is reported as `ScopeMismatch` and nothing is written. A malformed item is reported as `Invalid`.
- There are two defences: the scope is part of the table name and is also recorded inside the table.

## Load order and idempotency

1. Strictly parse `dynamodb.json`:
   - v2 manifest, target `dynamodb`;
   - `runScope` plus the verbatim rule sentence;
   - marker pinned to `_RUN_SUCCESS`;
   - exactly one `run-record` item, with the exact condition text.
2. Check that the manifest sits in its own run directory.
3. `LoadGate.admit`: COMPLETE, loadable, matching scope, marker present.
4. Cross-check the manifest attributes against the run files.
5. Verify or claim the table's scope.
6. Write the record in one conditional put with `attribute_not_exists(runId)`.

**On reruns:**
- An identical rerun returns `Unchanged` and writes nothing.
- Different content under the same run ID returns `ConflictingContent`, and the stored item is left untouched.
- If an acknowledgement was lost, the retry also returns `Unchanged`.
- After a failure, only the scope claim can remain, and a rerun completes the load.

## Commands

All commands ran under Temurin 17.0.20.1.

**Iterations:**
- Compile and format: one compile fix and one unused-import fix.
- First test run: 190 passed, 7 failed. All 7 failures were mistakes in the new tests, and were fixed.

**Final run:** `storage/testOnly scholarchain.storage.*` plus both scalafmtCheck tasks.
- **EXIT=0**, captured.
- 10 suites, 197 passed, 0 failed. That is 110 before this step plus 87 new.

**Guard refusals,** neither retried:
- a 9.3k-character Python heredoc (`command-too-long`);
- a redirect to a variable path (`opaque-redirect-target`).

## Tests (87 new)

- **Conditional writes:** both outcomes for every condition case. The original is left intact when a condition fails. Version-match put and update. `update` never inserts.
- **Concurrency:**
  - 16 concurrent `attribute_not_exists` puts: 1 wins.
  - 12 concurrent version updates: 1 wins.
  - 6 concurrent loaders: 1 Created and 5 Unchanged, with 2 writes in total.
- **Query:** sort order, `BeginsWith`/`Equals`, paging, the 1 MB cut.
- **Limits:**
  - item size of exactly 400 KiB versus one byte more;
  - key sizes and attribute-name length;
  - number range and precision, nesting depth;
  - expression operator count, table-name rules.
- **Serialization:** round trip of all 20 attributes. A missing, extra or wrongly typed attribute is refused.
- **Manifest:** every field, unknown fields, exact condition text, escaped messages.
- **Gating:** each gate refuses before any ledger call.
- **Scope:** refusal both ways, environment mismatch, a malformed item is never replaced, claim race.
- **Idempotency:** rerun, conflict, a seeded different record.
- **Integrity:** cross-checks of code version, config digest, attempt, stage, policy and invariant failures. Snapshot labels validated.
- **Transient faults:** surfaced, retried within the bound, an exhausted bound writes nothing, rerun after a failure, lost acknowledgement.
- **No delete:** the deletion plan is data only.

## Non-vacuity probe (D-17)

Each mutation was applied on its own, followed by `testOnly` on the affected suites, then a revert. The sha256 of every probed file was identical before and after.

| # | Mutation | Observed |
|---|---|---|
| i | The fake's put condition always passes (`InMemoryDynamoStore.scala:93`). | EXIT=1, 61 passed / 12 failed: condition, version, concurrency, retry, rerun, conflict, seeded and lost-ack tests. |
| ii-a | The loader's manifest scope check always passes (`LoadManifest.scala:491`). | EXIT=1, 52/3. One DynamoDB scope test and two S3 scope tests fail, because the gate is shared. |
| ii-b | `LedgerScope.compare` always passes (`RunLedger.scala:350,352`). | EXIT=1, 35/5: scope both ways, environment, claim race, other scope or environment. |
| iii | Run-record condition replaced with `attribute_not_exists("noSuchAttribute")` (`DynamoRunLoader.scala:313`). | EXIT=1, 17/6: condition pinned, rerun, conflict, seeded, concurrent loaders, lost ack. |
| iv | The reader's condition-text check is disabled (`LoadManifest.scala:435`). | EXIT=1, 13/1: "the condition is exactly attribute_not_exists(runId)". |

The permission classifier did not deny any probe run.

## Service limits (aws-docs MCP, accessed 2026-10-21)

| Topic | Source | Limits used |
|---|---|---|
| Constraints | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Constraints.html | Item 400 KB, including names. Partition key 1-2048 B, sort key 1-1024 B. Table and index names 3-255 characters. Attribute names up to 255 B for keys and placeholders. Numbers: 38 digits, range 1E-130 to 9.99E+125. Nesting depth 32. Expressions: 4 KB, 300 operators. Transactions: 100 items, 4 MB. BatchWrite 25 items / 16 MB, BatchGet 100 / 16 MB. Query/Scan 1 MB per page. 2,500 tables per Region. |
| Item size | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/CapacityUnitCalculations.html | Size formulas, implemented in `DynamoRules.itemSize`. |
| Errors | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Programming.Errors.html | Retryable: throttling and limit errors, 500, 503. Not retryable: ConditionalCheckFailed, Validation, ResourceNotFound. Exponential backoff. An ambiguous 500 on a write must be re-read or guarded by a condition. |
| Conditional writes | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/WorkingWithItems.html | A put replaces an item and an update inserts one unless a condition prevents it. `ReturnValuesOnConditionCheckFailure`. |
| Query pagination | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Query.Pagination.html | 1 MB pages. Only an absent `LastEvaluatedKey` means the end. |
| TTL | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/TTL.html | Expired items are deleted automatically, typically within days. This is why the ledger has no TTL. |
| Service quotas | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ServiceQuotas.html | 40k RCU/WCU per table, 20 GSIs. |

## Assumptions

- The table name `<prefix>-<env>-<scope>-run-ledger` is acceptable.
- The reader matches Spark's `RunReport.scala:196-224`, as read. It has not been proven against real Spark output (see Risks).
- `graphPolicyVersion` and `invariantFailures` in the metrics equal the manifest attributes, because both come from the same `ctx`.
- Reloading from another copy of the same output conflicts with the existing record, because `loadManifestUri` is part of the record. This mirrors S3.

## Risks

- **No cross-module pin.** The DynamoDB reader has not been tested against Spark's real `dynamodb.json`. This is the same gap that review m3 found in S1. A test-engineer pin is needed.
- **Duplicated code.** About 60 lines of run-file and snapshot validation are duplicated from `S3RunLoader`. Sharing them is a later cleanup.
- **No real adapter.** The translation from `Condition` to a DynamoDB expression, and the classification of SDK exceptions, are not yet validated.
- **Retry after a lost acknowledgement.** A retried `update` with version-match would report `ConditionFailed` rather than success. The ledger only uses `put`. Later tables need idempotent updates.
- **scalafmtCheck coverage.** It reported "Checking 4 Scala sources", which looks like it only checked changed files.

## For infra-engineer (Phase 12)

Four RunLedger tables, each with partition key `runId` (S) and sort key `sk` (S), on-demand capacity, no TTL, no GSI.
