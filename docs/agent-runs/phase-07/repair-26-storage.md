# Phase 7 D-23 item 1: storage-engineer final hardening pass

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. Under D-23 there is no re-review; the orchestrator verifies scope and checksums.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run.

## Orchestrator verification of scope and checksums (2026-10-23)

**Scope.** I ran `find modules tests project build.sbt -newer docs/agent-runs/phase-07/review-report-08-d22.md -type f` (excluding `target/` and `artifacts/`). It lists exactly the seven files the agent reported, and nothing else:
- main: `dynamodb/ArtifactRegistry.scala`, `dynamodb/DynamoModel.scala`, `dynamodb/InMemoryDynamoStore.scala`
- test: `ArtifactRegistrySpec.scala`, `DynamoStoreContractSpec.scala`, `TtlFakeStore.scala`, `TtlFakeStoreSpec.scala` (new)

There are no changes outside `modules/storage/`.

**Checksums.** `sha256sum` of the three main files matches the agent's final values:

| File | sha256 |
|---|---|
| `DynamoModel.scala` | `9dea68624d8ee3e338f7ab396ff548c9a08f6a936d9b8292f506c77c9ba7348a` |
| `InMemoryDynamoStore.scala` | `32aad7eceb54bc161debf099e755e4ecb4eb6b78d3a40eb1c55d30b4ba57c6f7` |
| `ArtifactRegistry.scala` | `f8c68b8bbd922730f83c7e7e3fe1c5de97c6baaf1ee20326cf94c99eb1591fd1` |

**Leftovers.** `grep` for `if false then refuse` and `def underLock` in storage main finds no matches.

## Items

### 1. Finding 1: fail closed

`DynamoRules.putConditionKinds` is the single allowlist. It holds AttributeNotExists, AttributeExists, AttributeEquals, AttributeAtMost and And.

`checkPutCondition` delegates to a test-visible `private[storage] checkPutConditionWith(..., modelled)`. A node whose kind is not in `modelled` is refused with `InvalidArgument("a put condition of kind \"<Kind>\" is not modelled by the put guard")`, which is ASCII-escaped.

Each modelled kind has an explicit rule:

| Kind | Rule |
|---|---|
| AttributeNotExists | The named attribute must be the partition key. |
| And | Both branches are walked. |
| AttributeExists, AttributeEquals, AttributeAtMost | Nothing to check: each is false against a missing item. |

**Approach.** Both options were used: the parameterised allowlist entry point, and a production-code mutation probe.

**Unreachable defaults removed.** The `case _` and `case other` defaults were removed because the compiler flagged them unreachable (E121). A new `Condition` case is refused by the allowlist check, which runs before the match. A kind added to the allowlist without a rule gives an incomplete-match warning and then a MatchError at runtime, so it does not fail open.

**Tests.**
- The sample kinds equal the allowlist.
- Each kind has a positive control and is refused when it is removed from the allowlist.
- A kind nested inside `And` is refused.
- The exact refusal message is asserted.
- The public entry point still accepts the nested shape.

### 2. Finding 2(a): final members

`put`, `get`, `update`, `query`, `items`, `writeCount`, `callCount`, `injectTransientFaults` and `injectLostAcknowledgements` are now `final`, and so is `val limits`, which a subclass could previously have overridden to loosen the limits.

The class stays `open` only so that the test-scope `TtlFakeStore` can extend it. `putIfAbsent` is a default method of the port trait, so there is nothing in the fake to override.

### 3. Finding 2(b): `expireIf` replaces `underLock`

`underLock` is removed and replaced by `protected final def expireIf(table, key)(pred): Boolean`.

- It first runs `checkTable`, `checkKey` and `tableExists`. An invalid table or key returns false.
- Under the lock, it removes the single item only if the item exists and `pred(item)` holds. It returns whether anything was removed.
- It reads through `data.get`, never `rowsOf`, so it never creates a map. It exposes no rows and cannot insert or update.

`TtlFakeStore` now uses it, with the same semantics as before: an item is removed only if its `expiresAt` is a Number `<= now`.

New `TtlFakeStoreSpec` has 3 tests:
- a live item survives and an expired item is removed;
- an item without a Number `expiresAt` is never removed;
- an unknown table, a different key schema or a malformed key removes nothing, changes no state and adds no calls or writes.

### 4. Nit 3

New test: a refused put names a non-ASCII or control attribute only in escaped ASCII. The name is built with `Character.toChars` (é and U+0007). The test asserts:
- `InvalidArgument`;
- the message is printable ASCII and does not contain the raw characters;
- the message contains `ObjectStoreRules.show(name)`;
- zero writes and zero calls.

A second name containing only the non-ASCII character is also checked.

### 5. Nit 4

`register(..., null)`, `registerAll(..., null)`, `Vector(null)` and `Vector(valid, null)` all return `Left(InvalidArgument("a derived artifact is missing"))`.

The test asserts zero store calls, with a positive control.

## Probes (D-17 protocol)

Both mutated files were restored from byte copies, and their sha256 matched before and after. The permission classifier denied neither run.

| # | File and mutation | Run | Result | sha256 before / after |
|---|---|---|---|---|
| 1 | DynamoModel: `if !modelled.contains(kindOf(x)) then refuse(x)` changed to `if false then refuse(x)` | `testOnly DynamoStoreContractSpec` | EXIT=1. "the put guard refuses a condition kind it does not model (D-23 fail closed)" FAILED. 38 passed, 1 failed. | `9dea6862…7348a`, identical |
| 2 | InMemoryDynamoStore `expireIf` ignores `pred` | `testOnly TtlFakeStoreSpec QuerySessionSpec` | EXIT=1. 3 FAILED: "a live item survives…", "an item without a Number expiresAt…", "TTL deletion never removes a live session, and the live key is never replaced". 46 passed, 3 failed. | `32aad7ec…c6f7`, identical |

The exact-message assertion was added after probe 1. The final gate ran with it in place.

## Gate (targeted)

All runs used Temurin 17.0.20.1.

**Final run:** `storage/testOnly scholarchain.storage.*` with `storage/scalafmtCheck storage/Test/scalafmtCheck`.
- EXIT=0. 349 passed, 0 failed, 0 canceled.
- scalafmt passed for main and test.
- No `[warn]` or `[error]` lines. The two E121 warnings from the first pass were fixed.

**Also run:**
- `crossModuleTests/Test/compile`: EXIT=0.
- `storage/scalafmt` and `storage/Test/scalafmt`: reformatted 1 main and 3 test sources, all in storage.

## Risks

- `InMemoryDynamoStore` is still `open`. A subclass can add new members, but it cannot override any port method or hook, and `expireIf` can only remove items.
- `putConditionKinds` relies on `productPrefix` matching the case name. If a `Condition` case is renamed, the allowlist must be updated too. The new test ties the two together.
