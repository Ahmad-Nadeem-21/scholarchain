# Phase 7 S2 (DynamoDB: S2a, S2b, S2c and the real-Spark pin): code-reviewer

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run for S2 yet.

**Verdict: REQUEST_CHANGES.** Critical 0, major 1, minor 3, nit 4.

## Answers to the human's asks (D-20 item 2)

### A. Probe coverage

**(i) "Every cited ID is in the bundle" (`QuerySession.scala:844-855`)**
- Covered by `QuerySessionSpec.scala:345-368`, case "claim cites evidence outside the bundle". It is not vacuous: the outside ID differs only in its text hash, so this check is the only one that can refuse it. Removing the check would make the test fail.
- **Gap:** the test asserts only `isLeft`, with one claim and one ID. Three weakenings would still pass:
  - checking only the first claim or the first ID;
  - building `known` from `graphEvidence` only.
- **Recommendation: a probe is needed.** Set `unknown` to `Vector.empty`, run `testOnly QuerySessionSpec`, expect that one case to fail, then revert and check sha256. Also add:
  - a two-claim case where only the second claim's second ID is outside the bundle;
  - a positive case that cites a `semanticContext` ID;
  - assertions on `StorageError.Invalid` and the escaped ID.
  - (See m3.)

**(ii) 400 KB refusal, never truncated**
- Covered by:
  - `DynamoStoreContractSpec.scala:300-313`: exactly the limit is Applied, limit+1 is `TooLarge`, and only one item is stored;
  - `DynamoStoreContractSpec.scala:150-166`: an oversize update result;
  - `EvidenceBundleSpec.scala:227-236`: an index item of about 820 KB gives `TooLarge` with `s.writeCount == 0 && o.writeCount == 0`;
  - `QuerySessionSpec.scala:408-414`.
- Removing the pre-check at `EvidenceBundle.scala:404` would let the S3 write happen, so `o.writeCount` would be 1 and the test would fail.
- **Recommendation:** a probe is useful but not essential. Coverage is adequate.

### B. Gap-4 retry acceptance (`DynamoModel.scala:575-613`): confirmed

- **First attempt:** never recognised. `runTracked` flags `attempt > 1`. Pinned by `DynamoUpdateIdempotencySpec:83-91`.
- **Differing values:** never recognised, because the code requires `set.forall(existing.attributes.get(name).contains(value))`. Pinned by `:48-64` and `:66-81`.
- **Other paths checked, all safe:**
  - several transient errors in a row;
  - bound exhausted, which returns `Left(Transient)`;
  - a partial match;
  - a missing attribute;
  - an absent item, `ConditionFailed(None)`, which does not match;
  - an empty `set`;
  - key attributes in `set`, which are refused before the write (`InMemoryDynamoStore.scala:140-144`);
  - nested values: structural equality, with `BigDecimal` numeric equality matching DynamoDB normalisation.
- **Residual cases:**
  - Documented: another writer set identical values.
  - Broader: the item already held all the `set` values and the condition failed for another reason. No current caller can reach this, because QuerySession always bumps `version` (see n2).
  - `QuerySessions.transition` has its own `AlreadyApplied` handling, which accepts on a first attempt by design.

### C. QuerySession expiry: NOT fully confirmed

**What holds:**
- Transitions check `now < current.expiresAt` before any write (`QuerySession.scala:930-934`; test `QuerySessionSpec:322-328`).
- Replay of an existing expired item returns `Expired` (`:722`; test `:141-149`).
- The scope item has no `expiresAt` (`RunLedger.scala:345-359`).
- EvidenceBundle has no TTL and no session dependency (`EvidenceBundle.scala:279-293`).
- Within the retention window a key never executes twice, whether or not TTL has deleted the item.

**What does not hold:**
- After TTL deletes the item, the same key returns `Started` rather than `Expired` (M1).
- The own-write path skips the expiry check (m1).
- `get` has no expiry check of its own (m2).

## Findings

| # | Sev | Where | Finding | Owner |
|---|---|---|---|---|
| M1 | major | `QuerySession.scala:73-74`, `:452-455`, `:685-686`; `agent-report-06` lines 64, 74 | After retention and TTL deletion ("typically within a few days"), `begin` with the same key does `put(attribute_not_exists)`, gets Applied and returns `Started`, so the query re-executes. Before deletion it returns `Expired`. The documented "never re-executed under the old key" is false, and the outcome depends nondeterministically on when TTL deletion happens, contradicting ask C. **Fix (human contract choice):** (a) after retention the key is free, and `begin` on an existing expired item behaves the same as on a deleted one (for example, a conditional replace on the stored `expiresAt`/`version`, returning `Started`); or (b) "never re-executed" is permanent, via a durable key record with no TTL. Add a test that simulates TTL deletion. Fix the report wording. | storage-engineer (after the human chooses) |
| m1 | minor | `QuerySession.scala:719-722` | After a lost acknowledgement on `begin`, a retry with the same `requestId` after `expiresAt` matches the own-write rule first and returns `Started` for an expired session. The service then runs the query, and every transition fails with `StaleState`. Fix: check expiry before the own-write rule, and test it. | storage-engineer |
| m2 | minor | `QuerySession.scala:725-746` | `get` of an expired session returns the record before deletion and `None` after it. The read path has no expiry check. Fix: take `now` and return a typed live/expired result, or make the caller-side check an explicit service contract tested in Phase 10. | storage-engineer (contract); service-engineer (Phase 10) |
| m3 | minor | `QuerySessionSpec.scala:345-368` | The weakenings described in A(i) would still pass, and the check has no probe. | storage-engineer |
| n1 | nit | `InMemoryDynamoStore.scala:146-161` | When the condition fails, `update` with an invalid name or an oversize result returns `ConditionFailed`. Real DynamoDB validates first and returns `ValidationException`. Validate `set` before evaluating the condition. | storage-engineer |
| n2 | nit | `DynamoModel.scala:536-553` | Document that `set` must include a field that changes (a version bump or a unique token). The real adapter must request `ReturnValuesOnConditionCheckFailure=ALL_OLD` (gap 3), otherwise recognition never fires (fail-safe). | storage-engineer |
| n3 | nit | `QuerySession.scala:930-942` | The expiry check uses the caller's copy of `current`, but the condition matches only version and status. Add `AttributeEquals("expiresAt", …)` to the condition. | storage-engineer |
| n4 | nit | `DynamoModel.scala:205-207`; `DynamoStoreContractSpec.scala:491-501` | `put(..., AttributeNotExists("unusedAttr"))` overwrites an existing item. Write-once depends on every caller passing `AttributeNotExists(<partition key>)`, which all current callers do. Add a guard or a dedicated `putIfAbsent`. | storage-engineer |

## General checks: OK

- **D-05:**
  - `runScope` is required (`LoadManifest.scala:240,419`).
  - Table names are validated (`DynamoModel.scala:496-507`, `RunLedger.scala:56-69`).
  - The scope item is claimed once and never replaced (`RunLedger.scala:437-466`).
  - A mismatch is refused before any ledger call (contract spec `:733`).
  - The `_RUN_SUCCESS` marker and the verbatim D-05 sentence are pinned.
- **Port:**
  - `Condition` is a closed ADT.
  - `update` cannot upsert and cannot set key attributes.
  - Query is bounded.
  - Limits match the AWS documentation.
- **Fake:** atomic check-and-set; `lastEvaluatedKey` behaves as in DynamoDB.
- **EntityLinkCache:** outcomes are kept distinct; `NotCached` is separate from REJECTED; mirror-pair repair is tested.
- **ArtifactRegistry:** a mechanical derivation of the S3 load.
- **EvidenceBundle:** text stripped; `textHash` validated; S3 object written before the item; `load` checks the stored data.
- **Hygiene:**
  - errors are ASCII-escaped;
  - the table prefix comes from config;
  - no AWS SDK references in storage;
  - no non-ASCII literals in S2 files.
- **Real-Spark pin:** genuine. It uses real bytes, both probes are meaningful, and the Spark run ID is unaffected.

## Unverified questions

1. `recordAnswer` matches the bundle by `queryId` only. Is `queryId` unique per session? If not, a bundle from an earlier session could back a later answer.
2. `ArtifactRegistry.register`/`registerAll` accept descriptors that were not built by `fromS3RunRecord`, with no existence or hash check at registration. Is that intended?
3. Nondeterministic retrieval scores for the same evidence IDs would cause `ConflictingContent` and block answer recording. Does rag guarantee deterministic scores per (query, evidence set)?
