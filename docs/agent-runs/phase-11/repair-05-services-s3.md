# Repair 05: service-engineer, S-3 (D-C2, retries within the request deadline)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE for D-C2. The only failure left in the confirm run is the expected D-C5 test. `sbt check` was not run.

## Fix

Three things change for every guarded call:
- An attempt waits at most min(call timeout, remaining request time).
- No call starts once the deadline has passed.
- No retry or backoff starts if the time left cannot cover it.

Retry counts and the breaker policy are unchanged. The 503/504 mapping is unchanged:
- a guarded store fault, transient or timeout, gives 503 DOWNSTREAM_UNAVAILABLE;
- a deadline that passes before the run is accepted gives 504.

## Files changed (`modules/services/**`)

- **`resilience/Resilience.scala`:**
  - new `RequestDeadline`, a ThreadLocal deadline with `within(deadline)(body)` that restores the previous value afterwards;
  - `guarded` reads the deadline on the calling thread;
  - `timed` takes a limit for each attempt.
- **`http/ApiServer.scala`:** `serve` wraps `dispatch` (authentication, body read, route) in `RequestDeadline.within(...)`.
- **`ResilienceSpec.scala`:** four new tests, mostly on an injected clock. They cover:
  - a retry that does not fit is not started;
  - a call past its deadline is not started, and the breaker stays closed;
  - an attempt waits only the time left;
  - no deadline is set outside a request, and none leaks.

## Results

| Run | Result |
|---|---|
| services/test and scalafmt checks | 148 passed, 0 failed, 12 suites |
| crossModuleTests: ServicesFaultPathsSpec, ServicesResilienceSpec, ServicesLifecycleSpec (all in package `adversarial`) | 37 run, 36 passed, 1 failed: the expected D-C5 test at `:374` |
| D-C2 test 15 | passes (652 ms against the 800 ms deadline) |
| The second D-C5 test (`:397`) | not seen in the filtered output, so its status is unknown |

The three touched files have 0 CR bytes.

## Open

- **Async and worker threads do not carry the deadline.** Job runs are not cut by the originating request's deadline. The sync wait was already bounded. Bounding job runs too is a policy question.
- The 3 × 4 retry product is untouched (human decision).
- The QuerySpec 504 flake is not addressed.

## Orchestrator note for the review

The deadline is a ThreadLocal. The review checks that every guarded call made on behalf of a sync request runs on the thread that holds it. Calls made on a pool thread would silently lose the deadline.
