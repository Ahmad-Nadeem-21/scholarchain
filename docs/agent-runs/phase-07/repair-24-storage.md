# Phase 7 D-21: storage-engineer S2 review repairs

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run.

**Scope:** only `modules/storage/**` changed. S3 and S4 were not started. No new dependencies, no SDK client, no AWS calls.

## Files

- **New:** `src/test/.../WriteOnceGuardSpec.scala` (3 tests).
- **Main sources changed:**
  - `QuerySession.scala`: M1, m1, m2, Q1 check, n3, doc corrections.
  - `DynamoModel.scala`: `Condition.AttributeAtMost`, `DynamoStore.putIfAbsent`, n2 docs.
  - `InMemoryDynamoStore.scala`: n1 validation order, `simulateTtlDeletion` test hook.
  - `EvidenceBundle.scala`: `originSessionId`.
  - `ArtifactRegistry.scala`: `DerivedArtifact`.
  - `RunLedger.scala`, `DynamoRunLoader.scala`, `EntityLinkCache.scala`: write-once puts now go through `putIfAbsent`.
- **Tests changed:** `QuerySessionSpec`, `EvidenceBundleSpec`, `ArtifactRegistrySpec`, `DynamoStoreContractSpec`.
- **Formatting:** scalafmt was applied.

## Per finding

### M1 (option a: the key is free after retention)

- `begin` checks expiry first. An expired item is replaced by a conditional put, and the call returns `Started`, the same result as after TTL deletion.
- "Expired" has one definition everywhere: `expiresAt <= now`.
- The replace condition requires all of these to hold:
  - stored `expiresAt <= now`;
  - `expiresAt`, `version`, `createdAt` and `startedBy` still equal the values that were read.
- To express this, a new `Condition.AttributeAtMost(attr, limit)` was added. It is false when the attribute is absent or is not a Number.

**Races** (up to 3 replace attempts):
- 8 threads racing: 1 `Started`, 7 `Replay`. A loser with a different digest gets `ConflictingContent`.
- TTL deletes the item between the read and the replace: the condition fails with `ConditionFailed(None)`, the session is claimed fresh, and the call returns `Started`.
- The acknowledgement for the replace itself is lost: the retry sees its own item and returns `Started`.
- The item keeps changing beyond the attempt bound: `StaleState`.

**Other changes:**
- `Begun.Expired` is removed, because it can no longer occur.
- The scaladoc that said "never re-executed under the old key" was rewritten. A new "Contract after retention" paragraph was added.

**Tests:**
- An expired item is replaced with the new-session shape.
- The outcome is identical with and without TTL deletion for three request variants (same digest, other digest, the original request ID), including the stored item.
- A live session is never replaced. Up to the `expiresAt` boundary it gets Replay or ConflictingContent with zero writes.
- An expired answered session also frees its key.

### m1

- Expiry is now judged before the conflict check and before the own-write rule.
- A lost-ack retry at `Now + Ttl` gets a new `Started` with a new `createdAt`.
- Inside the retention window, a lost-ack retry is still recognised as the caller's own write.

### m2

- `get(store, layout, id, now)` now returns `SessionLookup.Live(r) | Expired(r) | NotFound`, plus `liveRecord`.
- The doc says a service must treat Expired and NotFound identically.
- An invalid `now` is refused.

### m3

- Probe done (see the probe table).
- New two-claim case: only the second claim's second ID is outside the bundle. It is refused with `Invalid`; the message contains the escaped outside ID and not the in-bundle ID; nothing is written. The all-inside variant is accepted.
- New positive case citing a `semanticContext` ID.
- The original outside-ID case now also asserts `Invalid`, the escaped ID and ASCII-only text.

### Q1

- `BundleRecord` and the item gain `originSessionId`. Core `BundleId` is unchanged, and the bundle carries no reference to the session item or its lifetime.
- `EvidenceBundles.record(..., sessionId, bundle)`.
- `recordAnswer` requires `stored.sessionId == current.sessionId` in addition to the queryId check.
- **Consequence:** the same evidence and query ID recorded by a second session now gives `ConflictingContent`, because the bundle ID is derived from content. Callers must use a distinct query ID per query.
- **Tests:**
  - another session's bundle is refused, and the session cannot take it over;
  - the session's own bundle is accepted;
  - serialization with a missing or bad `originSessionId`.

### Q2

- `register`/`registerAll` take `DerivedArtifact`, a `final class` with a `private[dynamodb]` constructor. `fromS3RunRecord` is its only producer, and `register` still runs `check`.
- **Tests:**
  - `assertCompiles` on the derived call, as a control;
  - `assertDoesNotCompile` for a raw descriptor passed to `register` or `registerAll`, for `new DerivedArtifact`, and for an anonymous subclass.

### n1

The fake's `update` now validates the names and values in `set`, and the merged item (size included), before it evaluates the condition. With a failing condition:

| Input | Result |
|---|---|
| Empty name | `InvalidArgument` |
| 256-byte name | `TooLarge` |
| Oversize value | `TooLarge` |
| Valid set | `ConditionFailed` |

### n2

The docs now say:
- `set` must include a field whose value cannot already be stored (a version bump or a token);
- the adapter must request `ALL_OLD`.

### n3

- The transition condition now includes `AttributeEquals("expiresAt", current.expiresAt)`.
- A caller copy carrying a later `expiresAt` cannot move an expired session forward. Tested for `recordPlan` and `recordFailure`.

### n4

- New `final def DynamoStore.putIfAbsent(table, item)`, which always uses `AttributeNotExists(partitionKey)`.
- Routed through it: ArtifactRegistry, DynamoRunLoader, EntityLinkCache, EvidenceBundles, the RunLedger scope claim, and the QuerySessions claim.
- The only remaining direct `put` is the guarded QuerySession replace.
- `WriteOnceGuardSpec` fails if:
  - any main file other than `DynamoModel` builds `AttributeNotExists(`;
  - `DynamoModel` uses it other than on the partition key;
  - `.put(` appears anywhere other than `DynamoModel`, the fake, or `QuerySession`.

## Probes (D-17)

Each mutation was applied alone to `QuerySession.scala`, then `testOnly QuerySessionSpec` was run. The file's sha256 is `93496e805d8f1a0472e8b7c0ddf7b2d7ec4ca27108b4e00e11ff491ee2bbbd21` before every probe and after every restore. The permission classifier denied no probe.

| Probe | Mutation | Result |
|---|---|---|
| M1-A | Replace condition loosened to `AttributeExists(sessionId)` | 41 passed / 4 failed (racing replace, rival wins, refreshed session not clobbered, lost-ack on replace) |
| M1-B | Expiry gate removed and replace condition loosened | 33 / 12 (including "live key is never replaced", live Replay, conflict untouched, concurrent begin) |
| m1 | Own-write rule moved before the expiry check | 42 / 3 |
| m3 | `unknown = Vector.empty` | 43 / 2 (outside-ID case, two-claim case) |
| Q1 | Session binding replaced by `true` | 44 / 1 (other-session bundle) |
| n3 | expiresAt clause replaced by `AttributeExists` | 44 / 1 (altered expiresAt) |

- M1-A alone does not make the live-session test fail. The in-code expiry gate protects a live session first, and the DB condition is the second line of defence, covered by the race tests. M1-B removes both.
- n1, n4 and Q2 were not probed. They were not on the required list.

## Gate (targeted)

All commands ran under Temurin 17.0.20.1.

- **First run:** 342 passed, 2 failed, both in the tests themselves:
  - an ArtifactRegistry invalid-descriptor case;
  - the port method-name set picked up the `putIfAbsent$` accessor.

  Both were fixed.
- **Final run, after the last restore:** `storage/testOnly scholarchain.storage.*` with `storage/scalafmtCheck storage/Test/scalafmtCheck`: EXIT=0, 344 passed, 0 failed.
- **Cross-module check:** `crossModuleTests/Test/compile` EXIT=0. No break in `tests/**`, and no outside uses of the changed APIs.
- **Guard:** a 16 KB python heredoc was blocked (`command-too-long`). It was not retried; the agent used the Edit tool instead.

## API changes (all inside storage)

- `Begun.Expired` removed.
- New `SessionLookup`; `get` gains a `now` parameter.
- `EvidenceBundles.record` gains `sessionId`; `BundleRecord.sessionId`.
- `fromS3RunRecord` returns `Vector[DerivedArtifact]`; `register` and `registerAll` take `DerivedArtifact`.
- New `Condition.AttributeAtMost` and `DynamoStore.putIfAbsent`.
- New fake-only hook `simulateTtlDeletion`. It removes an item only if `expiresAt <= now`. The port still has no delete.

## Deviation from the wording of D-21 (flagged for the human)

D-21 says the replace condition must require stored `expiresAt < now`. The agent used `<=`, which matches the module's existing single definition of "expired" (`expiresAt <= now`).

## Risks

- **Q1 consequence:** identical evidence for the same query ID in two sessions conflicts. Query IDs must be unique per query. Q3 stays in the backlog.
- **Adapter (gap 3):** must translate `AttributeAtMost` to `<=`, request `ALL_OLD`, and keep the replace as a conditional PutItem.
- **Phase 10:** service-engineer must treat Expired and NotFound identically.
