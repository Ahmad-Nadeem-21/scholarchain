# Phase 16 v2: code-reviewer pass on the review-13 decisions 1-3 diff (P16-V2-R8), assembled by the orchestrator

## Scope

The human's decisions on review-13:

1. Cause chain only for the laptop mains, with a test that a non-laptop adapter does not attach it.
2. Mask the bucket and the account ID in the GetIndex failure line.
3. A credentials failure shows its real reason.
4. Everything else is deferred.

Work orders reviewed:

| Work order | Owner | Change |
|---|---|---|
| P16-V2-S6 | storage-engineer | Opt-in `FailureRedaction.enableForLaptopMain`, default off; head-line masking; per-level limit of 1000 characters with head and tail kept; real-provider test. |
| P16-V2-SV6 | service-engineer | The offline main opts in on the live path; `failureText`. |
| P16-V2-T3 | test-engineer | Import pin; new `LaptopFailureRedactionCallSiteContractSpec`. |

The T3 changes were never compiled or run: the sbt boot lock was held by a stale JVM left behind by an agent's background sbt command that timed out.

## Verdict

**APPROVE**, conditional on the gates (critical 0, major 0, minor 3, nit 5).

Verified in code:

- Only the two laptop mains can turn the opt-in on. `AwsWiring` and the ECS runtime cannot reach it, and `clear()` is `private[storage]` and test-only.
- The opt-in-off test would fail if the chain were attached unconditionally.
- Redaction runs before truncation.
- The log-line rule is respected.
- The call-site contract compares the exact set, and the import pin is correct.

Depends on the tests:

- (a) The T3 specs compile and pass.
- (b) The real-provider test for decision 3 actually *succeeds*. It cancels itself when credentials resolve, so a pass count cannot tell a pass from a cancel. Its JUnit report entry must show it succeeded.
- (c) The services opt-in tests pass.

## Findings

| # | Sev | Owner | Finding |
|---|---|---|---|
| 1 | minor | storage-engineer | Decision 2 is incomplete. A GetIndex *NotFound* becomes `IndexMissing(ref.show)` → `vector index "scholarchain-dev-vectors-<12 digits>/<index>" does not exist` (`SdkVectorStore.scala:251`, `VectorIndexAdmin.scala:193`, `StorageError.scala:115-118`). The laptop loader reaches it through `LocalVectorLoadMain.scala:732`. Same shape at `SdkVectorStore.scala:56,230`. |
| 2 | minor | service-engineer | `OfflineRetrievalServiceMainSpec.scala:196-201`: `Env.runtime` uses the real `enableForLaptopMain`, so live-session tests turn the process-wide opt-in on for the rest of the services test JVM. Test results then depend on suite order. |
| 3 | minor | storage-engineer | The same leak exists in the storage test JVM: tests that run `LocalVectorLoadMain.execute` turn the opt-in on, and only `CauseChainSpec` resets it (`CauseChain.scala:28-41`). |
| 4 | nit | storage-engineer | The no-echo test calls `AwsFailures.text` directly instead of going through a real non-laptop adapter (`CauseChainSpec.scala:46-62`). |
| 5 | nit | storage-engineer | `SdkObjectStore.scala:53` still prints `no such bucket "<real bucket>"`. |
| 6 | nit | storage-engineer | A stale "5 levels of 300 characters" comment at `LoaderCommon.scala:283-284`. |
| 7 | nit | service-engineer (or test-engineer pin) | The `" || cause: "` separator is duplicated at `OfflineRetrievalServiceMain.scala:489`. |
| 8 | nit | orchestrator | Item 5 in `deferred-to-phase-17.md` was stale. Corrected in the same session. |

## Unverified

- Q-a: whether the real-provider test isolates the SSO token cache. The SDK may resolve the home directory from `HOME` or `USERPROFILE` before `user.home`.
- Q-b: the call-site contract is lexical.
