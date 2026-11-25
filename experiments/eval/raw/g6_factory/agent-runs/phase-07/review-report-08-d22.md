# Phase 7 D-22: code-reviewer scoped re-review (m-2, n-1, n-2 main change)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run yet.

**Verdict: APPROVE.** Critical 0, major 0, minor 2, nit 3. m-1 and m-3 showed no change to main behaviour.

## Verified

### m-2: `checkPutCondition` (`DynamoModel.scala:528-549`)

- **Coverage of the condition tree.** `notExists` recurses through `And` to any depth. It refuses `AttributeNotExists` on the sort key and allows it on the partition key, including tables whose partition key is not `pk` (the test at `DynamoStoreContractSpec.scala:247-251` uses `id`).
- **Order of checks.** In `InMemoryDynamoStore.put` (`InMemoryDynamoStore.scala:110`), `checkCondition` runs first, then the guard. The guard runs before `tableExists` and before the lock or fault hook, so a refusal means zero writes and zero calls (test assertion at line 244). Error messages are escaped.
- **Existing callers are unaffected.**
  - `putIfAbsent` conditions on the partition key.
  - The QuerySession replace (`replaceCondition`, `QuerySession.scala:782ff`) uses `AttributeAtMost`/`AttributeEquals`.
  - RunLedger uses `attribute_not_exists(runId)`, and `runId` is its partition key (`RunLedger.scala:89,101`).
- **Why the guard is complete for `put`.** Every other `Condition` case evaluates to false against a missing item, so `AttributeNotExists` is the only case that lets a `put` succeed on a missing item.
- **`update` is correctly left unrestricted.** It always adds `AttributeExists(partitionKey)` (`InMemoryDynamoStore.scala:168-169`), so it can never create an item.
- **Adapter contract.** The scaladoc (`DynamoModel.scala:230-238`, `520-527`) states MUST, names both rule methods, and says the error class and zero writes. This is clear enough for the gap-3 adapter.
- **Tests.** The four refusal cases are asserted individually, each with `c.toString` as the failure clue, so a partial mutation would still fail the test. This was reasoned, not probed.
- **Removal.** `WriteOnceGuardSpec` is gone, and nothing references it.

### n-1: `ArtifactRegistry.DerivedArtifact` (`ArtifactRegistry.scala:127`)

- The class is `final` with a `private[ArtifactRegistry]` constructor, nested in `object ArtifactRegistry` (line 42). There is no class or trait companion, so the access set is exactly the object body.
- It is not a case class: no `apply`, `copy` or `unapply`.
- The only producer is `fromS3RunRecord` (line 177).
- Tests include positive controls (`DerivedArtifactProbe.control`, `ArtifactRegistrySpec.scala:532-533,554-555`). The subclass probe asserts both "final" and "cannot be accessed".

### n-2: test-scope TTL fake

- Today there is no subclass outside test scope. The only `extends InMemoryDynamoStore` is `TtlFakeStore.scala:12`, and no other main source references the class.
- `TtlFakeStore` and `Fixtures.ttlLedgerStore()` are correct. They remove an item only when `expiresAt` is a Number `<= now`, under the lock.
- The guarantee is weakened in principle; see finding 2.

## Findings

| # | Sev | Where | Finding | Owner |
|---|---|---|---|---|
| 1 | minor | `DynamoModel.scala:536` | `case _ => Vector.empty` in `notExists` fails open. If a future `Or` or `Not` case were added to `Condition`, something like `Or(AttributeNotExists("pk"), AttributeNotExists("v"))` would pass silently. The build has no `-Werror`, so nothing would catch it. Fix: match every case explicitly, or fail closed by refusing any shape the guard does not model. | storage-engineer |
| 2 | minor | `InMemoryDynamoStore.scala:28` (`open class`); non-final port methods at `:103,125,133,181`; `underLock` at `:58-60` | Any subclass, including one in services, could override `put` and skip the checks. `underLock` also hands over the live `mutable.Map`, which allows unvalidated inserts, arbitrary removals (the port has no delete), and escape from the lock (breaking atomicity). `underLock` skips `tableExists`, so it can create phantom tables. As a result, no-delete and validation rest on a scaladoc note. Fixes, in order of preference: **(a)** make every port method and hook `final`; **(b)** replace `underLock` with a narrow `protected final` removal-only hook, for example `expireIf(table, key)(pred): Boolean`, which runs `tableExists`/`checkKey` and cannot leak the map; **(c)**, optional, an architecture test that fails if `modules/services/src/main/**` references or extends `InMemoryDynamoStore` (test-engineer if placed under `tests/**`). (a) plus (b) make the note adequate. The alternative is to keep the class `final` and add a test-only expiry flag to the fake. | storage-engineer; (c) test-engineer |
| 3 | nit | `DynamoStoreContractSpec.scala:230-243` | The ASCII-only message check uses only ASCII names. Add a refusal case with a control or non-ASCII attribute name. | storage-engineer |
| 4 | nit | `ArtifactRegistry.scala:216-231` | `register(..., null)` or `registerAll(..., Vector(null))` throws an NPE instead of returning `Left(InvalidArgument)`. No forged fact is possible. Fix: null-check and return `InvalidArgument`. | storage-engineer |
| 5 | nit | `DynamoStoreContractSpec.scala:19-20` | The refusal cases are tied to the concrete fake. When the gap-3 adapter lands, extract them into a reusable contract trait parameterised by a store factory. | storage-engineer (with gap 3) |

## Unverified

- The "cannot be accessed" message text depends on the pinned Scala 3 version, so a compiler bump could change it.
- The partial m-2 mutations (no `And` recursion; sort key allowed) were not probed. Their effect was reasoned, not observed.
