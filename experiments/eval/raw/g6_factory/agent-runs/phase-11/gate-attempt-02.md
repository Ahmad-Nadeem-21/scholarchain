# Phase 11 gate attempt 02 (does not count)

Run by the human in the foreground: `sbt -batch clean check`. The log is `tests/artifacts/check-gate.log` (UTF-16), which the orchestrator converted for reading.

- **Result:** EXIT=1. services: 153 passed, 1 failed. Everything else is green:

  | Block | Passed | Failed |
  |---|---|---|
  | crossModuleTests | 1469 | 0 |
  | spark | 99 | 0 |
  | storage | 1143 | 0 |
  | rag | 666 | 0 |
  | hadoop | 154 | 0 |
  | entity resolution | 154 | 0 |

  Core is green as well. The finish time was 2:28:21 AM, Nov 3.
- **Human decision (D-08):** the attempt does not count.

## The failure

- **Test:** `scholarchain.services.QuerySpec` "504 TIMEOUT only when the request deadline is used up before the run is accepted" (`QuerySpec.scala:212`).
- **Message:** `200 did not equal 504 {"queryId":"qi:v1:…","status":"ANSWERED",…} (SpecSupport.scala:31)`.

## Read-only checks

- **Recent edits.** No services file, and no file it depends on, changed after QuerySpec last passed.
  - The services main files were last modified at 21:56-21:57 on Nov 2, by S-9s. S-9s's own run then had services at 154 of 154, and so did the probe after it (`decisions.md`).
  - R-S3 touched only `modules/spark/**`, and T-G only `tests/contracts/**`.
- **Isolated runs.** Orchestrator, under the lock, released afterwards: `sbt -batch "services/testOnly scholarchain.services.QuerySpec"` ×3.
  - 14 of 14 passed each time. The 504 test passed each time, in 452, 437 and 448 ms.

## Classification: **flaky**, not a regression

- The test passes every time in isolation and fails under the load of the full gate.
- It is timing-based by construction. The client body stream calls `Thread.sleep(400)`, the services deadline uses real time (request timeout 100 ms, sync wait 50 ms), and the expected 504 depends on where the server takes its deadline timestamp relative to the stalled body read.
- This is the "QuerySpec 504 flake" on the backlog since Phase 10, and it was also seen under load in R-D2.

## Route

**S-10 (service-engineer):** remove the timing dependence. The deadline is driven by an injected deterministic clock and latches, with no wall-clock sleeps and no races. The test must not be retried until green, and its assertion must not be loosened.
