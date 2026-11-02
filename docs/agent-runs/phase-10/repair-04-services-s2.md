# Repair 04: service-engineer, S-2 (F2: stuck jobs and a poisoned key; F4: wall-clock flake)

Archived by the orchestrator from the agent's final report (2026-11-02). This is a summary, not the verbatim report. The findings come from `review-report-01.md`.

- **STATUS:** BLOCKED-ON test-engineer. The new example `job-status-failed.json` needs a live case in T1's `ServicesContractSpec`. The agent did not edit `tests/**`.

## Files changed

All under `modules/services/**`, all with LF line endings.

| File | Change |
|---|---|
| `query/Jobs.scala` | `JobBoard` keeps a bounded memory of failures (workers + queue capacity). New `JobJudge`. `JobView` gets an override reason. |
| `query/QueryService.scala` | `JobFailureCodes`, `StaleBound`, `QueryErrors.newKey` and `fromRun`. The async worker records its outcome; an exception thrown in the worker is recorded as `WORKER_FAILED`. A same-key POST against a stale or failed session gets the new-key error. Placed here because the route-boundary spec allows the rag import only in this file. |
| `explain/ExplainRoute.scala` | Uses the judge. |
| `ServiceComposition.scala` | Builds the board, the judge and the stale bound. |
| `JobFailureSpec.scala` (new) | 10 tests. |
| `ExamplesSpec.scala` | Adds a `session-writes-down` fault and the `job-status-failed` example. |
| `TestKit.scala` and `ResilienceSpec.scala` | `PureClock`, a clock with no real-time component (F4). |
| `examples/job-status-failed.json` (new) | Example body. |

## Failure codes

All three map to 503 DOWNSTREAM_UNAVAILABLE with the detail "The query failed; use a new Idempotency-Key to try again."

| Code | When it applies |
|---|---|
| `STORE_UNAVAILABLE` | Set by R-2, and also recorded on the board |
| `STALE_SESSION` | A session that is not final, held by no worker, and unchanged for longer than the bound |
| `WORKER_FAILED` | The async worker threw an exception |

## Stale bound

- **Formula:** `min(services.session_retention_seconds, ceil(2 × (4 stages × runtime.structured_output_max_attempts × runtime.stage_timeout_ms + services.request_timeout_ms) / 1000))`.
- With the reference config this gives 780 s.
- No new key is needed.
- The bound is applied on the read side only. A board-recorded failure takes precedence, and a final session always wins.

## Results

- `services/test`: 144 passed, 0 failed. The format checks pass.
- crossModule Services specs: 121 run, 119 passed, 2 failed. Both failures are in `ServicesContractSpec` (`:160` coverage list and `:126` "no live case for job-status-failed") and need T2.
- An earlier route-boundary failure was fixed by moving the rag-dependent code into `QueryService.scala`.
- `query-store-failed.json` was deleted. QuerySpec's "504 TIMEOUT only when…" test is timing-based. It passed every run here, but it is a possible flake (backlog).

## Not done

- F5, F6, F8 and N1 are in the backlog.

## Notes

- After an eviction or a restart, the stale rule covers the job once the bound has passed.
- If a StoreFailed write did land, the job can show FAILED early on the instance that ran it. A final session wins.
