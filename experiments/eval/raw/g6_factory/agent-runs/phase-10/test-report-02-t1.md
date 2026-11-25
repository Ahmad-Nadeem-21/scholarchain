# Test report 02: test-engineer, T1 (adversarial and cross-module API tests)

The orchestrator archived this from the agent's final report on 2026-11-01. It is a summary, not a verbatim copy.

- **STATUS:** BLOCKED-ON service-engineer and rag-engineer. T1 found 4 production defects. Each is kept as a failing test named "KNOWN DEFECT".
- **Harness:** under `tests/**`, the real `ServiceComposition` runs on loopback. It uses the Phase 9 Spark-built graph and the real vector port, with in-memory DynamoDB and S3 behind fault injectors, and scripted models. It uses no services test code.
- **Files created:**
  - 9 adversarial specs: Contract, Auth, Idempotency, Isolation, Injection, Bounds, Resilience, LogRedaction, Lifecycle;
  - `ServicesRouteBoundaryContractSpec`;
  - support files `ServicesRig` and `ServicesHttp`.
- **File modified:** `Phase9Vectors.scala` (additive only). No production, module-test or build file was touched. Line endings are LF.
- **Results:**

  | Run | Tests | Passed | Failed |
  |---|---|---|---|
  | New Services specs | 120 | 116 | 4 (the known defects) |
  | All adversarial specs | 626 | 622 | 4 (the same) |
  | All integration specs | 295 | 295 | 0 |
  | Contract groups | 189 + 35 + 70 | all except the same 4 | 4 |

  - scalafmt checks pass.
  - Some Spark suites timed out under machine contention. They were rerun and passed.
  - Run the full `crossModuleTests/test` on a quiet machine before the gate.
- **Coverage:**
  - all 21 service examples, each with a live case and a coverage test;
  - auth, idempotency (including concurrent requests), principal isolation, injection, bounds, overload, breakers, readiness, log redaction, end-to-end, and route-boundary architecture;
  - each with a non-vacuity control.

## Defects

| ID | Expected | Actual | Owner | Severity |
|---|---|---|---|---|
| D-1 | A graph outage during a query returns 503 `DOWNSTREAM_UNAVAILABLE`, and no raw error text reaches the client. | 200 ABSTAINED `CLARIFICATION_NEEDED`. The summary quotes the raw storage or breaker text (`Abstentions.scala:251` interpolates `l.error.message`). | rag-engineer | medium |
| D-2 | A graph outage is not stored as a 200 abstention under the idempotency key. | The key replays "needs a researcher to be chosen" for the whole retention window, even after the graph recovers. | rag-engineer | medium |
| D-3 | `/healthz` answers 200 while the process runs. | 503 OVERLOADED when the request pool is full, so a busy task would be restarted. | service-engineer (`ApiServer` dispatch) | medium |
| D-4 | `durationMs` in the access log is a JSON number. | It is a string (ujson writes Long as a string, in `Slf4jServiceLog.access`). | service-engineer | low |

## Observations (no failing test)

- **Cursor check:** the `CoauthorCursor` check is an unkeyed checksum. A cursor can be forged for the same scope, but it grants no extra authority.
- **Accepted characters:** C1 controls, bidi controls and zero-width characters are accepted as data.
- **Replayed failures:** they carry no `Idempotent-Replay` header. Changing sync to async mode under the same key returns 409.
- **Graph page limit:** the services route caps the limit (documented). Storage refuses an over-limit value instead of capping it.
- **Timing:** no timing-statistics test, so as not to add a flaky test.
