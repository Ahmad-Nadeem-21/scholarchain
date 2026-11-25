# Phase 7 D-20 item 1 / D-18 item 2: test-engineer, real-Spark DynamoDB contract pin

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is deferred (D-17).

**Production defects:** none. Storage's `DynamoManifestReader` and `DynamoRunLoader` accept Spark's real `dynamodb.json` with no hand edits.

## What changed

Only `tests/contracts/scholarchain/tests/contracts/SparkStorageLoadContractSpec.scala` (untracked) was modified. No production file changed.

**Fixtures added:**
- Six DynamoDB tests, reusing the suite's single Spark run.
- `TablePrefix = "sc-m3"`.
- The two attribute sets: 10 declared, 20 stored.
- `dynamoValues(scope)`, which is the core loader plus three store env placeholders. The Spark run itself still uses `values(scope)`, so its run ID is unchanged.
- `ledgerLayout` through `Settings` and `LedgerLayout.from`.
- `readChanged`, which parses fresh and then mutates. The compiler caught a copy bug in an earlier draft, and it was fixed.

**Unchanged:** the existing S3 tests, the single pipeline run, and the s3a restore, which still runs last.

## The six tests

1. **The real `dynamodb.json` is accepted.**
   - Header: version, target, runId, outputRoot, Bounded, rule, COMPLETE/loadable, marker, LoadRule, and no tables.
   - Run record: role, key `runId`, condition `attribute_not_exists(runId)`, and stage, codeVersion, configDigest, attempt, policy and invariantFailures all equal to the real run files' values.
   - Raw shape: exactly 10 declared attributes.
2. **Strictness.** An unchanged re-serialised copy is accepted. Each of the following is refused with exactly one problem:
   - an added top-level field
   - a removed `loadRule`
   - an added attribute
   - a removed `graphPolicyVersion`
   - the condition changed to `attribute_not_exists(sk)`
3. **Constants pinned both ways.**
   - version, marker, path and target;
   - the condition: reader == `RunLedger` == the real item;
   - key names and the `run-record`/`scope` values; `scholarchain-target` is not a valid RunId;
   - record versions `dynamodb-run-record-v1` and `dynamodb-target-scope-v1`;
   - the D-05 sentence, which appears in Spark's `RunScopeRule` and in the real `runScopeRule`, and mentions `DynamoDB {runId}`.
4. **Load into `InMemoryDynamoStore`.**
   - Table `sc-m3-dev-bounded-run-ledger`; the report is `DynamoLoadReport(runId, table, Claimed, Created, 0)`; `writeCount == 2`.
   - The scope item equals `LedgerScope.itemFor(Dev, Bounded)`.
   - The stored item has exactly 20 attributes and round-trips.
   - runManifestHash, runMetricsHash and loadManifestHash each equal the sha256 of the real bytes, and all three are distinct.
   - stage, codeVersion, configDigest, attempt, graphPolicyVersion, invariantFailures and snapshot (`adv-spark-snap`) equal the real values.
5. **Reload.** `Verified, Unchanged, 0`. No new writes, and the items are unchanged.
6. **Full-scope refusal.** `Left(ScopeMismatch("run <id>", "full", "bounded"))` with `writeCount == 0` and `callCount == 0`.
   - Both tables are empty.
   - `LedgerScope.verify` returns `TargetNotClaimed` for `sc-m3-dev-full-run-ledger`.

## Commands

All commands ran with Temurin 17.0.20.1.

| # | Run | Result |
|---|---|---|
| 1 | `scalafmtOnly` | The repo-relative path failed. The path is relative to the `tests/` project base. |
| 2 | Compile | 3 errors from the copy bug, fixed. |
| 3 | Pre-probe gate: `crossModuleTests/testOnly SparkStorageLoadContractSpec TestRegistrationSpec` + `crossModuleTests/Test/scalafmtCheck` | EXIT=0, 16/16 passed, scalafmt `[success]`. |
| 4 | Probe 1 | EXIT=1, 8 passed / 6 failed. |
| 5 | Probe 2 | EXIT=1, 13 passed / 1 failed. |
| 6 | Post-revert gate (same command as 3) | **EXIT=0**, 16/16 passed (14 in this spec: 8 existing and 6 new; 2 in TestRegistrationSpec). Both tasks `[success]`. |

## Probes (test-local only)

- **Probe 1.** In `dynamodb.json`, the condition was changed to `attribute_not_exists(sk)`.
  - All 6 DynamoDB tests failed, including `storage refused Spark's real dynamodb.json: Invalid(...condition...) (:534)` and the expected ScopeMismatch becoming Invalid (`:731`).
  - The 8 S3 and restore tests passed.
- **Probe 2.** A `\n` was appended to `run/run-metrics.json`.
  - Only the load test failed, at the runMetricsHash pin (`:680`).
- **Restore.**
  - The spec's sha256 before and after the probes is `f755824f96a506ae0bb376eb8f6d872480d0a95934a9b927327bae9c04e4649d`.
  - `grep -c PROBE` returns 0.
  - `git diff --stat -- modules` is byte-identical before and after.

## Risks

- The expected problem strings depend on the current escape quoting and path format, so they fail deliberately if that wording changes.
- `callCount == 0` pins the loader's check order: the gate runs before the ledger is touched.
