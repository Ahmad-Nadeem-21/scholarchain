# Phase 7 D-22 item 2: storage-engineer final S2 pass (m-1, m-2, m-3, n-1, n-2)

Assembled by the orchestrator from the subagent's final report (model output, not a human decision). Status: BLOCKED-ON orchestrator, by design. S3 and S4 not started.

## Orchestrator verification (2026-10-22)

- **Probe restores confirmed.** sha256 values match the agent's after-revert values:
  - QuerySession `5f6707fa…5f6b`
  - DynamoModel `49bad058…a1bd`
  - InMemoryDynamoStore `3b4b910b…df33`
- **No leftover mutations.** A grep for `take(0)` and `else if false then` in storage main finds 0.
- **Removals done.** `WriteOnceGuardSpec.scala` is gone, and there is no `def simulateTtlDeletion` in main.
- **Scope.** No changes outside `modules/storage/`.

## Files

| Change | Files (under `modules/storage/src`) |
|---|---|
| Created (test scope) | `test/.../TtlFakeStore.scala`, `test/.../dynamodb/DerivedArtifactProbe.scala` |
| Modified (main) | `DynamoModel.scala`, `InMemoryDynamoStore.scala`, `ArtifactRegistry.scala`, `QuerySession.scala` (docs only), `EvidenceBundle.scala` (docs only) |
| Modified (test) | `DynamoStoreContractSpec`, `QuerySessionSpec`, `ArtifactRegistrySpec`, `Fixtures` |
| Deleted | `WriteOnceGuardSpec.scala` |

## Items

### m-1 (test only)

- **New test** in QuerySessionSpec: "an expired item that keeps changing: begin gives up after MaxReplaces, StaleState (m-1)".
- **Test-scope `ChurningStore`.** Before each replace, a rival rewrites the item with version+1 and `startedBy` "rival-N". The item stays expired.
- **Assertions:**
  - `Left(StaleState)`;
  - exactly 3 replace attempts;
  - the last stored item is the rival's ("rival-3", old+3, still Expired).
- **Hang protection.** The store throws past 10 attempts, so an unbounded loop fails the test instead of hanging.

### m-3 (docs only, option a)

Three statements were corrected:
- **QuerySession class doc.** The bundle carries the session ID as index-only provenance (`originSessionId`). It is not in the S3 object and holds no reference to the session item.
- **`recordAnswer` doc**, plus the `EvidenceBundles` and `BundleRecord.sessionId` docs. The binding is per session ID, not per incarnation. Incarnation caveat: after retention, the next session with the same ID (same principal and Idempotency-Key) can be backed by the earlier session's bundle for the same query ID. That bundle has the same principal, key and evidence.
- **EvidenceBundle field doc.** "Derived from the object" now reads "except `originSessionId`".

### m-2 (structural guard)

**New `DynamoRules.checkPutCondition`.**
- It runs `checkCondition`, then walks the whole condition tree, including inside `And`.
- It refuses any `AttributeNotExists` on a non-partition-key attribute with `InvalidArgument`. The message is escaped ASCII and names `putIfAbsent`.

**Where it applies.**
- `InMemoryDynamoStore.put` calls it after `checkItem` and before taking the lock, so a refusal makes zero writes and zero calls.
- The `DynamoStore.put` scaladoc now states the adapter contract: an implementation MUST call `checkItem` and `checkPutCondition`.
- `putIfAbsent` is unchanged.
- The guarded QuerySession replace is unaffected, and its tests pass.

**Tests.**
- The old pin "overwrites" became "is refused". It covers four bad conditions:
  - a plain non-key attribute;
  - the sort key;
  - a non-key attribute nested in `And`;
  - a non-key attribute nested deeper in `And`.

  Each is refused with `InvalidArgument`, ASCII text, unchanged write and call counts, and the original item intact. The pin also covers a table whose partition key is `id`, and calls `checkPutCondition` directly.
- A new positive test: `AttributeNotExists(partitionKey)` is allowed, both alone and inside `And`. The replace shape is unaffected, and `putIfAbsent` never overwrites.

`WriteOnceGuardSpec.scala` was deleted.

### n-1

- `DerivedArtifact` is now nested as `ArtifactRegistry.DerivedArtifact`, with a `private[ArtifactRegistry]` constructor.
- Tests use `scala.compiletime.testing.typeCheckErrors`:
  - from inside the package (test-scope `DerivedArtifactProbe`), every error contains "cannot be accessed";
  - a subclass attempt gives errors containing "cannot be accessed" and "final";
  - from outside the package, every error contains "cannot be accessed".
- Positive controls assert zero errors.

### n-2

- `simulateTtlDeletion` was removed from main. It now lives in the test-scope `TtlFakeStore`, and `Fixtures.ttlLedgerStore()` was added.
- **Change to main (beyond pure placement):**
  - `InMemoryDynamoStore` changed from `final class` to `open class`;
  - new `protected final def underLock[A](table)(f: mutable.Map[ItemKey, DynamoItem] => A): A`. Only a subclass can call it, and no subclass exists in main. The scaladoc says the fake must never be wired into a runtime service.

## Scope statement (agent)

- m-1 and m-3: test-only and doc-only changes.
- n-2: placement, plus the `open` class and the protected `underLock` hook in main. The port's observable behaviour is unchanged.
- m-2 and n-1: the only items that change main behaviour or API.

**Orchestrator note.** n-2 adds an `open` class and a protected mutation hook to main. That is more than placement, so D-22 brings it into the re-review scope.

## API changes

- New `DynamoRules.checkPutCondition`. The fake's `put` now refuses a non-partition-key `AttributeNotExists`.
- `DerivedArtifact` moved to `ArtifactRegistry.DerivedArtifact`.
- `InMemoryDynamoStore` changed from `final` to `open`. `simulateTtlDeletion` was removed from main. New protected `underLock`.

## Commands

All sbt runs used Temurin 17.0.20.1.

**Fixes along the way:**
- An ArtifactRegistrySpec `forall` bug on the subclass errors.
- A duplicate `val`.
- 4 main files were unformatted. `storage/scalafmt` and `storage/Test/scalafmt` fixed them.

**Final run:**

```
storage/testOnly scholarchain.storage.* storage/scalafmtCheck storage/Test/scalafmtCheck
```

- **EXIT=0.** 343 passed, 0 failed.
- The count is 344 minus the 3 tests in the deleted WriteOnceGuardSpec, plus the new tests.
- scalafmt is clean.
- `crossModuleTests/Test/compile`: EXIT=0.

**Guard refusals** (neither was retried as a variant):
- A sed on QuerySessionSpec was refused as `secret-read`, because the text `QuerySessions.key(` looks like a `.key` path. This is an over-block worth noting for factory-engineer.
- A compound command with a second `cd` was refused (`unknown-cwd-target`).

## Probes

| # | Mutation | Result |
|---|---|---|
| m-1 | `else if replaces <= 0 then` changed to `else if false then` (unbounded loop) | QuerySessionSpec: 45 passed, 1 failed. The failure was fast: "more than 10 replace attempts: the loop is unbounded". No hang. EXIT=1. |
| m-2 | `.filter(_ != partitionKey)` changed to `.filter(_ != partitionKey).take(0)` (check disabled) | DynamoStoreContractSpec: 36 passed, 1 failed ("a put with attribute_not_exists on a non-key attribute is refused, nothing is written"). EXIT=1. |

- n-1 and n-2 were not probed.
- The permission classifier denied neither probe.

## Risks

- **Adapter contract.** A future SDK adapter must call `checkItem` and `checkPutCondition`. This is documented, not machine-enforced. The adapter's contract tests should run the DynamoStoreContractSpec refusal cases against the adapter.
- **`underLock` hook.** It can mutate the fake's rows from a subclass, so the fake must never be wired into services.
