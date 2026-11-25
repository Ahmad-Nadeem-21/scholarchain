# Test report 03: test-engineer, T2 (F3 write faults, F1 and F2 regressions, job-status-failed case)

Archived by the orchestrator from the agent's final report (2026-11-02). Summary, not verbatim.

- **STATUS:** COMPLETE. No new production defect. Writes were confined to `tests/**`. All files have LF endings.

## Files

| File | Change |
|---|---|
| `ServicesRig.scala` | `failOnly` per operation or tag, `applyThenReport`, an `injected` counter, `clearFaults`, per-tag call counts, update tags (`update:stage[:X]`, `plan`, `answer`, `failure`), `shareStoreWith` for a second instance |
| `ServicesStoreFailureSpec.scala` | New, 17 tests |
| `ServicesResilienceSpec.scala` | The F3 test is replaced: one fault on the plan update, written once, work runs once, 503, job FAILED `STORE_UNAVAILABLE`, with a control. The wrong comment is removed. The D-1 to D-3 tests are renamed as regressions. |
| `ServicesContractSpec.scala` | Live case for `job-status-failed`, plus a test derived from the example file |
| `ServicesLifecycleSpec.scala` | Concrete stages (VERIFY at the end, monotone rank) |
| `ServicesLogRedactionSpec.scala` | D-4 renamed |

## New tests in ServicesStoreFailureSpec (17)

1. **Plan, bundle and answer write fails, sync and async (6 tests).** The session ends FAILED with `STORE_UNAVAILABLE`. The job and result say "use a new key" with a 503. A same-key repeat never returns a 202 for a job that cannot finish. A new key then succeeds.
2. **The write point and the terminal write both fail (6 tests).**
   - The same instance reads the job from its board as FAILED with `STORE_UNAVAILABLE`.
   - A second instance reads RUNNING up to exactly 780 s (the bound, computed independently from config).
   - At 781 s it reads `STALE_SESSION`, and every route returns 503 with the new-key text.
   - The clock is deterministic.
3. **A stage write lands but reports Transient (5 tests, at PLAN, RETRIEVE, SYNTHESIZE, VERIFY, plus one async).** Each ends ANSWERED with the landed stage, and has a control.

## Results

| Run | Tests | Passed | Failed | Notes |
|---|---|---|---|---|
| Services adversarial and contract specs | 140 | 140 | 0 | 12 suites |
| Full `crossModuleTests/test` | 1128 | 1128 | 0 | 65 suites, 0 aborted, 23 min 17 s (1402 s total) |

The scalafmt checks pass after a formatting pass on the agent's own 3 files. The first run had 9 failures, all in the agent's own test: a same-key repeat in the other mode returns 409 by design.

## Observations (not defects)

1. An async same-key POST on an already-FAILED session may return a 202 to a job that reads FAILED, where the sync path returns a 503. The job is final, not stuck, and the test accepts either.
2. A sync repeat on another instance before the stale bound returns 202. This is by design.
3. A cross-mode same-key repeat returns 409, because the mode is part of the digest.
4. The new tests were not run against the pre-fix code. Their non-vacuity comes from in-test controls.
5. The services-module flakes (`ResilienceSpec` before F4, and `QuerySpec` 504) were not rechecked here.
