# Phase 7 Step 2, sub-step S2c: storage-engineer, fresh run after the stall (QuerySession, EvidenceBundle, D-19 item 2)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. Authority: D-05, D-17 to D-19. The stall is recorded in `repair-23-s2c-stalled.md`.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run after code review.
- No domain-engineer work is needed. Every core type used already exists: `QueryPlan`, `AnswerResponse`, `EvidenceBundle`, `EvidenceItem`, `QueryBounds`, `BundleId`, `ContentHash`, `RunId`, `SnapshotLabel`.
- S3 and S4 were not started.

## Orchestrator verification (2026-10-21)

- The sha256 values of `QuerySession.scala` (`e76d8a82…c863`), `EvidenceBundle.scala` (`c150d891…53c0`) and `EntityLinkCache.scala` (`c0e569e4…71f6`) match the agent's.
- `grep` for `true ||`, `false &&` and `existing == existing` in `modules/storage/src` finds nothing.
- There are no new changes outside `modules/storage/`.

## Inventory of the stalled run's 11 files

- **Kept as they were:** `QuerySession.scala` (955 lines, complete), `EvidenceBundle.scala` (535 lines, complete), `EntityLinkCache.scala` (D-19 NotCached already done), `ItemCodec.scala`, `RunLedger.scala` (5 tables), `KeyLayout.scala`, `StorageError.scala` (adds `StaleState`), `EvidenceFixtures.scala`, `EntityLinkCacheSpec.scala`, `TableLayoutSpec.scala`.
- **Fixed:** `MessageSafetySpec.scala` had an unused `runWith`, which has been removed.
- **Missing, now written:** `QuerySessionSpec.scala` and `EvidenceBundleSpec.scala`.
- **No regression:** the 268 existing tests were green on the state the stalled run left.
- **Production code:** no change apart from scalafmt (3 main sources and 4 test sources reformatted; the file list was not recorded).

## D-19 item 2

**(a) "Not found" means not cached.**
- `LinkLookup.NotCached` means nothing is cached for that pair under that policy version. It never means "no link". The scaladoc of `lookup` and `decisionsFor` says so.
- A REJECTED decision is returned as `Cached(record)`.
- Tests:
  - REJECTED and NotCached are distinct results;
  - another policy version returns NotCached even when v1 holds a REJECTED decision;
  - `assertDoesNotCompile` confirms that `NotCached` has no `decision`, `outcome` or `record` member.

**(b) Crash between the two puts.** The `CrashOnPeerPut` wrapper throws on the peer put, after the source put has landed.
- During that window, the source lookup finds the decision and the peer lookup gets NotCached.
- A rerun gives source Unchanged and peer Created, with exactly one extra write and no duplicate or conflict.
- A second rerun is a no-op.
- A "crash before the first put" test also exists.

## QuerySession (`<prefix>-<env>-<scope>-query-session`)

**Keys and identity.**
- Partition key `sessionId`, sort key `sk = session`. No GSI.
- `sessionId` is `qs:v1:` followed by 128 bits of a domain-separated SHA-256 of (principal, Idempotency-Key). The idempotency claim and the session are one item, so there is nothing to drift apart.

**Access patterns.**
1. Begin or replay with a conditional put.
2. GetItem.
3. Status change with an UpdateItem on `version = :seen AND status = :seen`.

**What is stored.**
- Principal, `startedBy` (the per-request ID, used for lost-ack recognition), `requestDigest`, status, version, `createdAt`, `expiresAt`.
- Recorded bounds and budgets.
- A plan reference and an answer reference. Each is stored as a complete set of fields or not at all.
- `failureCode` as a token.
- **The question and the answer text are never stored.**

**Lifecycle.** RECEIVED → PLANNED → ANSWERED; RECEIVED or PLANNED → FAILED. ANSWERED and FAILED are terminal. Any other transition is refused with zero writes.

**Idempotency.**
- Same key and same digest: `Replay`, no write. Only `Started` executes.
- Same key, different digest: `ConflictingContent`.
- A different principal gets its own session.
- A lost acknowledgement on begin is recognised by `startedBy`. A new request ID gets `Replay`.
- Past `expiresAt`: `Expired`. It is never re-executed, and transitions are refused.
- A repeated transition that already applied returns `AlreadyApplied`. A different transition from an old state returns `StaleState`.
- `recordAnswer` checks, before writing, that the bundle exists for the same query, that every cited ID is in the bundle, and that the prompt and model versions are present.

**Timestamps.** Only `createdAt` and `expiresAt`. The caller supplies both; no clock is read inside storage.

**TTL: yes, on `expiresAt`, for this table only.** Sessions are working state and an idempotency window, and a crashed RECEIVED session must not block its key forever.
- Retention is bounded between 60 s and 30 days and comes from the caller's configuration.
- Audit and evidence do not depend on it. EvidenceBundle has no TTL. A session points to its bundle, never the other way. Answer text lives in S3.
- The scope item has no `expiresAt`.
- Correctness does not depend on TTL deleting anything: the module compares `expiresAt` with the caller's clock itself.

## EvidenceBundle (`<prefix>-<env>-<scope>-evidence-bundle`)

**Keys.** Partition key `bundleId`, the content-derived core `BundleId.of(queryId, evidence IDs)`. Sort key `sk = bundle`. No GSI.

**Access pattern.** GetItem. Lookup by query goes through the session.

**What is stored.**
- `graphEvidence` and `semanticContext` as lists of maps: ID, type, work ID, subject IDs, source URI, chunk ID, graph path (node and edge IDs), score, `textHash`, attributes (a metric reference or a match confidence), and per-item provenance including prompt and model versions.
- Count, location (an S3 URI), `bundleHash` and size.
- The evidence text and the full bundle JSON live in S3 (zone Reports). The item holds only the reference and hashes.
- **There is no hidden-reasoning field.** An unknown attribute is refused on read; a test uses a `reasoning` attribute.

**Write order.**
1. Scope checks.
2. The S3 object, written with `If-None-Match`.
3. The item, written with `attribute_not_exists(bundleId)`.

**Idempotency.**
- An identical rewrite returns Unchanged in both stores.
- A different bundle under the same ID returns ConflictingContent, and nothing is overwritten.
- A crash between the S3 write and the item write is repaired by a rerun, and this is tested.
- A lost-ack retry is reported as Unchanged.

**TTL:** none. Audit data must not depend on session lifetime.

**Size.**
- A 1.2 MB text produces an item under 20 KB.
- The S3 bundle is capped at 8 MB and at 128 evidence items, and the attribute fields are bounded.
- An item over 400 KB is refused with `TooLarge` and zero writes. It is never truncated.

**Scope and validation (both tables).** Names per environment and scope, validated as in S2b. A `LedgerScope` scope item, with a mismatch refused with zero item writes. A foreign scope or environment is refused on read. Malformed, missing and unknown attributes are refused. Error text is escaped ASCII.

## Probes (D-17)

One mutation at a time. After each, the file was reverted and its sha256 checked against the pre-probe value. All matched. The permission classifier denied no probe.

| # | Mutation | Suite | Result (failed/passed) |
|---|---|---|---|
| 1 | The QuerySession transition condition is replaced by `AttributeExists(pk)` | `QuerySessionSpec` | Killed: 3/27 (stale/AlreadyApplied, lost-ack update, concurrent update) |
| 2 | `judge` returns `Replay` as `Started`, so the request would re-execute | `QuerySessionSpec` | Killed: 4/26 (replay, replay-of-answered, lost-ack begin, concurrent begin) |
| 3 | The EvidenceBundle guard becomes `existing == existing` | `EvidenceBundleSpec` | Killed: 1/21 ("a different item already in the table is a conflict") |
| 4 | D-19 repair path: the peer write is skipped when the source is Unchanged | `EntityLinkCacheSpec` | Killed: 3/25 (crash-between-items repair, lost-ack link write, crash-peer-put repair) |

## Gate (targeted)

All runs used Temurin 17.0.20.1, from the repo root.

**Final run:** `storage/testOnly scholarchain.storage.*` plus both scalafmtCheck tasks.
- **EXIT=0.**
- 320 passed, 0 failed (up from 268).
- Both scalafmtCheck tasks succeeded.

**Iterations on the new specs:**
- 2 compile errors in the agent's own tests, fixed;
- then 6 failures, then 1 failure, all in the agent's own tests, fixed;
- production code was unchanged throughout.

## Service limits (accessed 2026-10-21)

**TTL** (https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/TTL.html):
- The TTL attribute must be a Number in epoch seconds; a non-Number value is ignored.
- Deletion happens "typically within a few days". Until then the item can still be read and updated.
- TTL deletions consume no write throughput, and they appear in Streams as service deletions.

**Other limits:** the 400 KB item limit is unchanged from S2a. The S3 limits are unchanged from S1.

## Risks

- A lost-ack retried put reports Unchanged instead of Created, which understates writes.
- An S3 object and its item are written separately. A crash can leave an unreferenced S3 object, which a rerun repairs, but never a dangling item.
- Two bundles with the same ID but different non-ID content conflict, by design.

## For infra-engineer (Phase 12)

- **QuerySession tables:** TTL enabled on `expiresAt`.
- **EvidenceBundle tables:** no TTL.
- **Both:** key schema `(partition S, sk S)`, no GSI, per-(env, scope) names from `LedgerLayout`.

That makes 5 tables per (env, scope).
