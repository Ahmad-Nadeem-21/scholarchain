# Phase 7 Step 2, sub-step S2b: storage-engineer (gap 4, table-name validation, EntityLinkCache, ArtifactRegistry)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. Authority: D-05, D-17, D-18.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run after code review.
- domain-engineer is not needed: every core type and ID already exists.
- S2c, S3 and S4 were not started.

## Orchestrator verification (2026-10-21)

- `sha256sum` of the six probed or created main files matches the agent's values: DynamoModel `1b8667ba…3659`, EntityLinkCache `89f0cf33…f564`, ArtifactRegistry `6ec41b7c…95d2`, RunLedger `78917436…8d45`, InMemoryDynamoStore `b7f88663…8f86`, ItemCodec `22794b01…98f5d`.
- `grep` for `true ||` and `false &&` in `dynamodb/` returns 0 matches.
- No new changes outside `modules/storage/`.

## Files

**New, main:** `dynamodb/ItemCodec.scala`, `EntityLinkCache.scala`, `ArtifactRegistry.scala`.

**New, tests (66 in total):**

| Spec | Tests |
|---|---|
| `DynamoUpdateIdempotencySpec` | 9 |
| `TableLayoutSpec` | 9 |
| `EntityLinkCacheSpec` | 24 |
| `ArtifactRegistrySpec` | 24 |

**Modified:**
- `DynamoModel.scala`:
  - gap-4 recognition in `RetryingDynamoStore`;
  - an informative `checkTableName`;
  - `TableNames.of` refuses an empty prefix;
  - optional sort condition in `listPartition`.
- `InMemoryDynamoStore.scala`: new test hook `injectLostAcknowledgements(n)`. It is not on the port.
- `RunLedger.scala`:
  - `LedgerLayout` gains the new tables, `allTables` and `checked`;
  - `LedgerLayout.from` now returns `Either[StorageError, LedgerLayout]` (an API change; its only callers are inside storage);
  - `LedgerScope` is generalised to each table's key names.
- `Fixtures.scala` and `RunLedgerSpec.scala`: one line each.

## Gap-4 design (lost-acknowledgement update)

**Rule.** `RetryingDynamoStore.update` converts `ConditionFailed(Some(existing))` into `Applied(existing)` only when both hold:
1. an earlier attempt of the same call ended in a transient error; and
2. `existing` already holds every value in the caller's `set`.

**What it guarantees:**
- A first attempt is never recognised.
- A stale writer, or one that wrote different values, still gets ConditionFailed.
- Recognised writes are counted in `recognisedWrites`.

**Residual case.** After a transient error, another writer that set identical values looks the same as the caller's own write. The resulting state is still exactly what the caller asked for. Callers that must tell writers apart add a unique token attribute; a test covers this.

**Why the retry layer.** Only the retry layer knows that an ambiguous attempt happened, so neither the fake nor an adapter needs to change.

**`put` is unchanged.** The caller judges the outcome, and a pinned test covers this.

## Table-name validation

`LedgerLayout.checked` and `from` check every composed name `<prefix>-<env>-<scope>-<table>` against 3–255 characters and `[A-Za-z0-9_.-]`, and also refuse an empty prefix. Each table accessor checks its name again. The validation fails before any store call.

Tests cover:
- illegal characters: space, `/`, `#`, `:`, `$`, newline, NUL, é, `=`, `"`;
- lengths 2, 3, 255 and 256;
- empty and null prefixes;
- a bad configured prefix passed to `from()`;
- an unchanged store call count after a refusal.

Boundaries:
- dev/bounded accepts a 225-character prefix and refuses 226. The run-ledger name would still be valid at 226, which shows that every table is checked.
- staging/bounded accepts 221 and refuses 222.

Core already restricts `stores.dynamodb_table_prefix` to `^[A-Za-z0-9_.-]{1,64}$` (`Config.scala:432`). The longest name that core-valid config can produce is about 98 characters, so **no core change is needed**.

## EntityLinkCache

**Table:** `<prefix>-<env>-<scope>-entity-link-cache`.

**What it stores:** core `MatchDecision` exactly as entity resolution emits it, which is pairwise. All four outcomes are kept as they are, never collapsed.

**Access patterns:**
1. One pair under one policy: `GetItem(entityId, sk = <policy>#<other>)`.
2. Every decision for one record, for one policy or all: `Query(entityId [, begins_with <policy>#])`, bounded.

**Keys:** partition key `entityId`, sort key `sk = <policyVersion>#<otherMemberId>`. There is no `runScope` in the keys.

**No GSI.**
- Each decision is written as two items, a source item and a peer item, by two independent deterministic conditional puts.
- A crash between the two puts is repaired by a rerun, and a test covers this.
- Reasons: reads stay strongly consistent, because GSI reads are eventually consistent only (https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/LSIJavaDocumentAPI.html), and there is no index to provision.

**No TTL.**
- The runtime reads identity evidence only from this table, so an expiring item would silently turn an answer into "unknown".
- The key includes the policy version, so stored items never go stale.
- Retiring a policy version is a human-approved deletion plan.

**Item:** 23 attributes, `dynamodb-entity-link-v1`, with full provenance.

**Idempotency:**
- Writes use `attribute_not_exists(entityId)`.
- The same decision is Unchanged, ignoring only `decidedAt` and `provRunId`. The original run and time are kept.
- Any other difference is `ConflictingContent`, and the stored item is left untouched.
- A changed decision must be published under a new policy version, which means a new key.

**Validation, all before any write:**
- core `Validation`;
- exactly one other candidate;
- valid ID kinds and policy token;
- `SnapshotLabel.isValidSet`;
- size bounds and port limits.

**Other:** a scope item exactly as in RunLedger; an item recorded under another scope or environment is refused when read; error text is escaped.

**Not covered:** multi-candidate decisions, which entity resolution never emits. They are refused.

## ArtifactRegistry

**Table:** `<prefix>-<env>-<scope>-artifact-registry`.

**Access patterns:**
1. `GetItem(runId, artifactId)`.
2. `Query(runId [, begins_with dir/])`.

**Keys:** partition key `runId`, sort key `sk` = the artifact ID, which is a run-relative path.

**No GSI.** No TTL, because the table is the durable lookup.

**Item:** 15 attributes, `dynamodb-artifact-record-v1`:
- location, contentHash, sizeBytes, contentType, schemaVersion;
- runScope, environment, snapshot, sourceUri;
- provenance fields, plus optional policy, prompt and model versions.

**Idempotency:**
- Registration uses `attribute_not_exists(runId)`.
- The same descriptor is Unchanged.
- Any difference is a conflict, and the original stays. This covers a different hash, location, size, content type, source or provenance.
- `registerAll` validates everything first, refuses duplicates within one call, and stops at the first conflict.

**Which record is authoritative:**
- The S3 bytes and their sha256 are the truth.
- The S3 `index/s3-run-record.json` is the authoritative record of the S1 load.
- The registry is a **derived index**: `ArtifactRegistry.fromS3RunRecord` builds it from that record.
  - A test loads a fixture through `S3RunLoader` and checks hash, size and URI against the real objects.
  - If they disagree, S3 wins.

## Probes (D-17 protocol)

Each mutation was applied on its own, followed by `testOnly` on the affected suites, then reverted. The file's sha256 was identical after every revert. The permission classifier denied no probe.

| # | Mutation | Observed (pass/fail) |
|---|---|---|
| 1a | Update recognition disabled (`false &&`) | 78/2: lost-ack retry, concurrent lost-ack |
| 1b | Value comparison replaced with `true \|\|` | 78/2: conflicting update, token |
| 1c | "Earlier attempt was transient" condition dropped | 128/2: first attempt, lost ack outlasts bound |
| 2 | Table-name length check disabled | 53/6: 4 TableLayout, 1 RunLedger, 1 DynamoStoreContract |
| 3a | EntityLinkCache conflict check replaced with `true \|\|` | 21/3: changed decision, peer disagrees, concurrent conflict |
| 3b | `ProvenanceOnly` emptied | 23/1: another run at another time is Unchanged |
| 4 | ArtifactRegistry identical check replaced with `true \|\|` | 20/4: hash conflict, changed descriptor, registerAll, concurrent conflict |
| 5 | RunLedger scope comparison disabled | 46/2: the scope test for each new table |

## Gate (targeted)

The command was:

```
sbt -batch "storage/testOnly scholarchain.storage.*" storage/scalafmtCheck storage/Test/scalafmtCheck > gate.txt 2>&1; echo EXIT=$?
```

- **EXIT=0.** 14 suites, 263 passed, 0 failed (up from 197).
- Both scalafmtCheck tasks report `[success]`.
- An unused private `runWith` warning in `MessageSafetySpec` was already there before this work.
- The guard refused one python heredoc that was followed by a relative `sbt` call (`unknown-cwd-target`). The agent split the command and did not retry it.

## Service limits added (aws-docs, accessed 2026-10-21)

- https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ServiceQuotas.html:
  - 20 GSIs and 5 LSIs per table.
  - 100 projected non-key attributes.
  - 2,500 tables per Region, raisable to 10,000. ScholarChain needs 12.
  - 40k on-demand RRU/WRU per table.
  - Provisioned-capacity decreases: 4 initially, then 1 per hour, 27 per day.
- https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/TTL.html: deletion happens "typically within a few days". The TTL attribute is a Number in epoch seconds.
- https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/LSIJavaDocumentAPI.html: GSI reads are eventually consistent only.

## Assumptions and risks

**Assumptions:**
- The cache unit is ER's pairwise `MatchDecision`. A mention→researcher mapping is Spark's canonical output, not this table. A separate mapping table would be a human decision.
- `ProvenanceOnly = {decidedAt, provRunId}` defines what counts as "the same decision".

**Risks:**
- There is no SDK adapter yet (D-18 backlog item 4).
- The mirror writes are not atomic.
- Lost-ack recognition is based on state, not identity.
- There is no real-Spark DynamoDB pin yet (D-18 item 2).
- The new tables are library APIs that no loader uses yet.

## For infra-engineer (Phase 12)

Per (env, scope), with string keys, on-demand capacity, no TTL and no GSI:
- `run-ledger`: partition key `runId`, sort key `sk`
- `entity-link-cache`: partition key `entityId`, sort key `sk`
- `artifact-registry`: partition key `runId`, sort key `sk`
