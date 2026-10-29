# Phase 7 S3: code-reviewer scoped re-review of M1 and m1 (D-35)

Assembled by the orchestrator from the subagent's final report. This is model output (Opus, read-only), not a human decision.

**Verdict: APPROVE.** Critical 0, major 0, minor 1, nit 3.

## Confirmed

1. **M1 is fixed.**
   - The loader reads scope (`NeptuneRunLoader.scala:301`), then `currentPointer` (`:305`), then `inventory` (`:306`). The delta comes from `before` (`:309`). The CAS expects `previous` (`:321`, `GraphTarget.scala:263-276`).
   - The Spy hook `afterPointerRead` fires once (`NeptuneRunPointerLoadSpec.scala:121-142`).
   - The interleaving tests at `:817-846` and `:848-864` check StaleState, the read order, zero upserts, that the other load's token stays, and that B is still served.
   - The probe was meaningful. Each of its 3 failures has an explained cause.
2. **m1 is fixed.**
   - `nextPointer` (`:347-355`) reuses the pointer only when nothing was written and the run and windows match. Otherwise it creates generation + 1 with a fresh token. An unchanged rerun makes zero calls (`:398`).
   - Tests are at `:591-616` and `:618-632`.
   - The probe was meaningful, with 2 explained failures.
3. **Single-loader correctness holds end to end** for each case:
   - a fresh load;
   - an unchanged rerun;
   - a rerun with writes;
   - an older-run reload;
   - a failure mid-load followed by a retry.

   There are no regressions in F1, F3, Q2 or F2.
4. **n1 to n3 are done.**
   - The docs are accurate.
   - `current-run-v2` is the only version left; v1 appears only in a negative assertion.
   - `PointerBounds` is shared, and no file under `dynamodb/` imports `neptune`.
   - `clock()` is called inside `safely`.
5. **m2 and n4 are adequate.** The widened rule has non-vacuity guards, and the fixture probe trips the lost-window setup guard.
6. **The one-load-per-scope rule and Q-b are documented** in the scaladoc and the README.

## Findings (all auto-fixable under D-31 item 3a)

| # | Sev | Finding | Where | Owner |
|---|---|---|---|---|
| m-1 | minor | **The ledger says FAILED for a load whose pointer advance landed.** The advance applies, but every acknowledgement is lost as Transient, so `RetryingGraphTarget` returns Left. The ledger then records FAILED at `advance-pointer`. Meanwhile `pointerAfter` names (B, g+1), and readers are served B. Readers are correct, and a rerun repairs it. The doc at `:146` and the invariant at `:121` are wrong in this case. This predates D-35. **Fix:** keep `next` in `LoadProgress`. After a failed advance, if the pointer read back equals `next` (generation and token), treat the advance as this load's own write and report success. | `NeptuneRunLoader.scala:230-253, 146, 121`; `GraphTarget.scala:125-137` | storage-engineer |
| n-1 | nit | The `pointerStep` doc says AlreadyCurrent means "nothing was written". After a lost acknowledgement, a load that wrote reports AlreadyCurrent (test `:393`). | `NeptuneRunLoader.scala:45-47` | storage-engineer |
| n-2 | nit | The Q-b wording "order attempts by its `at` timestamp" refers to a single item, so there is nothing to order. It should say: compare its `at` with the per-run items' timestamps. | `README.md:23`, `GraphLastAttempt.scala:112`, `NeptuneRunLoader.scala:155` | storage-engineer |
| n-3 | nit | The pin's unchanged-rerun check asserts only `upsertCalls` and pointer equality. Also assert that `pointerCalls` and `writeCalls` are unchanged and that `pointerStep == AlreadyCurrent`. | `SparkStorageLoadContractSpec.scala:2206-2210` | test-engineer |

## Backlog notes (D-35 item 4; not findings)

- **B-1.** In the `:848` scenario, the losing rerun re-stamps B's records before it hits StaleState. The Phase 12 lease closes this.
- **B-2.** The last-attempt item records the last ledger writer (Q-b, documented).
- **B-3.** After m1, the loader can no longer reach the re-assert branch of `InMemoryGraphTarget.advancePointer` (`GraphTarget.scala:261-262`). It is harmless. Keep it or drop it when the real adapter is built.
