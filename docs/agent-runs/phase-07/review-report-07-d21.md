# Phase 7 D-21 S2 repair: code-reviewer scoped re-review

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision.

**Verdict: APPROVE.** Critical 0, major 0, minor 3, nit 3. All D-21 items are closed as decided. The full `sbt check` has not run yet.

## Ruling on `<` vs `<=`: keep `<=`

1. **It matches the module's single definition of expired.** `isExpired` is `now >= expiresAt` (`QuerySession.scala:718`). At the boundary instant, `get` returns `Expired` and every transition refuses with `StaleState` (`QuerySessionSpec.scala:214-219`). A session at the boundary can no longer move forward, so replacing it is not clobbering a live session.
2. **A strict `<` used only in the DynamoDB condition would introduce a failure at the boundary second.** The in-code gate (`:758`) treats the item as expired. The store condition is false, so `ConditionFailed` repeats until `MaxReplaces`, and the free key gets a spurious `StaleState`. A strict `<` would only work if the whole module changed together: `isExpired`, the `get`/transition boundaries, the tests, and `simulateTtlDeletion`.
3. **Safety does not depend on that one second.** Clock skew between callers is far larger than one second. What actually protects a live or refreshed session is the set of equality clauses on `expiresAt`, `version`, `createdAt` and `startedBy` (`:781-794`), plus the n3 `expiresAt` clause on transitions (`:1048-1056`). Real TTL deletes only after expiry.

**Recommendation:** the human records this as a wording amendment to D-21 item 1.

## Per-check results

| # | Check | Result |
|---|---|---|
| 1 | M1 | Closed. Guarded replace → `Started` (`QuerySession.scala:752-775`). The race paths behave as described. `Begun.Expired` is removed. No "never re-executed" text remains under `modules/`. The TTL-equivalence test (`QuerySessionSpec.scala:178-197`) compares the outcome, stored items and live record for 3 variants. The attempt bound has no test (m-1). |
| 2 | m1 | Closed (`:758`). Test at `QuerySessionSpec:303-322`. |
| 3 | m2 | Closed (`:87-100`, `:817-845`). `checkNow` refusal added. |
| 4 | m3 | Closed. Probe evidence is plausible. Two-claim, `semanticContext` and error assertions added (`:564-569`, `:592-632`). |
| 5 | Q1 | Implemented (`QuerySession.scala:945-952`, `EvidenceBundle.scala:397-443`). A same-session lost-ack retry of `record()` returns Unchanged; `recordAnswer` returns AlreadyApplied. No dead end. Doc gaps in m-3. |
| 6 | Q2 | `final class` (so no `apply`/`copy`/`unapply`) with a `private[dynamodb]` constructor. The `assertDoesNotCompile` tests are meaningful. Residual issue in n-1. |
| 7 | n1 | Closed (`InMemoryDynamoStore.scala:162-184`; tests `DynamoStoreContractSpec:174-195`). |
| 8 | n2 | Closed (`DynamoModel.scala:252-258`, `:583-588`). |
| 9 | n3 | Closed (`QuerySession.scala:1053-1055`; test `:337-350`, which fails only on the stored condition). |
| 10 | n4 | `putIfAbsent` always conditions on the partition key (`DynamoModel.scala:243-245`), and all write-once sites use it. The only direct `put` is the guarded replace (`QuerySession.scala:768`). The guard scan is not vacuous: it finds DynamoModel, at least 15 files, and the exact caller set. It is lexically fragile (m-2). |
| 11 | `AttributeAtMost` | Correct. It returns false for an absent item, an absent attribute or a non-Number value. One operator; the name is checked. Tests at `DynamoStoreContractSpec:68-73`. The adapter note is missing from the backlog (n-3). |
| 12 | Regressions | None. No outside callers of the changed APIs. No SDK imports. No new non-ASCII characters. |

## Findings

| # | Sev | Where | Finding | Owner |
|---|---|---|---|---|
| m-1 | minor | `QuerySession.scala:759-766` | The bounded-replace `StaleState` branch, where the item keeps changing beyond `MaxReplaces` (3), has no test, although `repair-24` claims it is covered. A regression to an unbounded loop would pass. Fix: a `RacingStore` variant whose rival writes a fresh expired item before every replace. Assert `Left(StaleState)`, the number of attempts, and that the rival's item is the one stored. | storage-engineer |
| m-2 | minor | `WriteOnceGuardSpec.scala:50, 66-68` | The lexical scan can be bypassed: `import Condition.*` followed by `AttributeNotExists("sk")`; `put (` with a space or infix `put`; `.put(` on the same line as `putIfAbsent`; a second direct `put` in `QuerySession.scala`, which is allowlisted as a whole file. The current sources are clean. Fix: a structural guard where the port, fake and adapters refuse a `put` whose condition has `AttributeNotExists` on a non-partition-key attribute. Or harden the scan with `\bAttributeNotExists\s*\(` and `\bput\s*\(`, and require exactly one direct `put` in QuerySession, using `replaceCondition`. | storage-engineer |
| m-3 | minor | `QuerySession.scala:462-464`, `:896-899`; `EvidenceBundle.scala:34-36`, `:261-263` | The Q1 docs are inaccurate. "The bundle never points at a session" is now false (`originSessionId`). "Every field here is derived from the object" is false, because `originSessionId` is not in the S3 object. "Another session's bundle … cannot back this answer" is false under M1(a): the next session after retention has the **same** session ID (principal + Idempotency-Key), so the predecessor's bundle for the same query ID passes. Integrity impact is low (same principal, same key, real evidence), but the docs and provenance claims are wrong. Fix (a): correct the docs (binding is per session ID, shared by successive sessions; `originSessionId` is index-only provenance). Or fix (b): bind to the session incarnation (`createdAt` or `startedBy`). Also: the obligation for callers to use a distinct query ID per query is not yet in rag's backlog. | storage-engineer; human/orchestrator for the backlog |
| n-1 | nit | `ArtifactRegistry.scala:361` | A `private[dynamodb]` constructor can be called from any file in the package, including split packages elsewhere. Fix: nest the class in `object ArtifactRegistry` with an object-private constructor. Optionally use `assertTypeError` with the access-error text. | storage-engineer |
| n-2 | nit | `InMemoryDynamoStore.scala:58-68` | `simulateTtlDeletion` is a public removal method in main scope. Move it to a test-scope helper, or document that the fake must never be wired into services. | storage-engineer |
| n-3 | nit | `decisions.md` backlog | The gap-3 adapter note does not mention translating `AttributeAtMost` to `#a <= :v` or keeping the replace as a conditional PutItem. | human/orchestrator |

## Unverified

**Q-A.** It is not confirmed whether real DynamoDB reports an oversize merged `UpdateItem` before or after evaluating the condition. If the condition comes first, the fake is stricter, which is fail-safe. The gap-3 adapter's contract tests should settle this.
