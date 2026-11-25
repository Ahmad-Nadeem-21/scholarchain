# Test report 03: test-engineer, T-C (failures and API, categories 15-21)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** BLOCKED-ON. Five failing tests expose four production defects: D-C1, D-C2, D-C4 and D-C5.
- **New suites** under `tests/adversarial/scholarchain/tests/adversarial/`:
  - PortFaultInjectionSpec
  - ServicesFaultPathsSpec
  - ServicesMalformedInputSpec
  - ServicesFaultLogSpec
  - ServicesConfigOmissionSpec
  - FaultInjectionLiveSpec (RequiresAws, not run)
- **Modified:** nothing. No production file, no `modules/*/src/test`, no build file, no existing assertion.
- **Checks:** scalafmtCheck passes. 0 CR and 0 non-ASCII bytes. The lock was released. No AWS call.

## Results (final targeted run)

| Suite | Run | Passed | Failed |
|---|---|---|---|
| PortFaultInjectionSpec | 23 | 22 | 1 (D-C1) |
| ServicesFaultPathsSpec | 16 | 13 | 3 (D-C2; D-C5 ×2) |
| ServicesMalformedInputSpec | 10 | 10 | 0 |
| ServicesFaultLogSpec | 6 | 6 | 0 |
| ServicesConfigOmissionSpec | 10 | 9 | 1 (D-C4) |
| TestRegistrationSpec | 2 | 2 | 0 |
| FaultInjectionLiveSpec | 3 declared, excluded by tag | | |

## Coverage by category (new tests)

| # | Category | New coverage |
|---|---|---|
| 15 | Neptune timeout | Port retries: 1 to 3 timeouts then success; exhaustion at exactly 4 calls; a permanent error is not retried. The **retry product is pinned: 3 service attempts × 4 port attempts = 12 executor calls per logical read.** Persistent and transient faults on each graph operation. The deadline is D-C2. |
| 16 | DynamoDB conditional conflict | Cross-instance replay; a race between two instances runs once (4 rounds); 409 across instances; lost acknowledgements on the bundle and on begin. |
| 17 | S3 Vectors throttling | Port: throttled then success; always throttled stops at exactly 4 calls; IndexMissing is not retried. Pipeline: the VERIFIED graph claim is kept and nothing is invented. Outage visibility is D-C1. |
| 18 | Replay and idempotency | Cross-instance; async then sync gives 409; 20 replays make 0 model or graph calls; expiry is D-C5. |
| 19 | API auth, bodies, timeouts | 27 malformed bodies all give 400, with nothing started or echoed. This includes nesting bombs, invalid UTF-8 and UTF-16. Hostile but well-formed questions never give a 5xx. Verifier bounds hold, the digest compare uses `MessageDigest.isEqual` only, and duplicate key IDs never union permissions. |
| 20 | Log redaction | Captured Throwables and their cause chains across every failure scenario. Events are a closed set of 3 with exact fields. A planted-record control proves the check is not vacuous. |
| 21 | Configuration omissions | Every key removed one at a time; whole sections; wrong types; ceilings + 1; extreme legal values; `Main` exits 2 naming keys only. Secret echo is D-C4. |

## Defects

| ID | Owner | Test | Finding |
|---|---|---|---|
| D-C1 | rag-engineer | PortFaultInjectionSpec:348 | An always-throttled vector store drops the semantic context with no limitation line, and the bundle records no failed semantic call. An outage reads as "no context". Only `EMBEDDING_MODEL_MISMATCH` gets a limitation. Nothing is fabricated, and the graph claim stays VERIFIED. |
| D-C2 | service-engineer | ServicesFaultPathsSpec:201 | Read routes do not check `RequestContext.remainingMs`. `Resilience.guarded` retries past the deadline. Measured: 1837 ms against an 800 ms deadline (3 × 600 ms). With the reference config, up to about 90 s against a 30 s deadline. |
| D-C4 | domain-engineer | ServicesConfigOmissionSpec "21. a secret pasted…" | Core `ConfigError` messages echo the rejected value (for example `got "AKIAHOSTILE…"`) for the auth secret ARN, the reader role ARN, the Neptune endpoint, the buckets and the table prefix. A mis-pasted secret would reach logs through the batch entry points. Services `Main` prints keys only. |
| D-C5 | storage-engineer (rag consulted) | ServicesFaultPathsSpec:374, :397 | After the retention window, the same key re-executes and then returns 409 IDEMPOTENCY_CONFLICT "used with a different request", even for an identical request. This contradicts the documented contract ("after retention the key is free"). The probable cause is write-once bundle or answer artifacts keyed by (principal, key) that outlive the session. Not confirmed to the line. |

## RequiresAws (Nov 17-19, not run)

- **Tests:** three, in FaultInjectionLiveSpec: a Neptune server timeout, concurrent DynamoDB begin, and an S3 Vectors throttle burst.
- **Gating:** they need `SCHOLARCHAIN_FAULT_LIVE=1` and caps of at most 200 calls and USD 2.
- **Gap:** only test 16 has real assertions. Tests 15 and 17 end in a `cancel("wire … when the adapter exists")` placeholder.
- **Dependency:** `LiveAdapters.*` return Left until the adapter step links the real adapters.

## Residual risks

- **Retry multiplication.** The 3 × 4 = 12 calls per read is pinned, not fixed (Phase 10 open item). The human decides.
- **Not covered:** DynamoDB TTL lag, and S3 conditional-put races beyond the in-memory fake.
- **Mid-query test.** It accepts a whole answer or a clean 503, so it guards only against partial output.
- **Timing margin.** The D-C2 test has about 500 ms of margin. The QuerySpec 504 flake is untouched.
