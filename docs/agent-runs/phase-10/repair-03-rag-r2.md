# Repair 03: rag-engineer, R-2 (F1: terminal session write on StoreFailed; stage-write version recovery)

The orchestrator archived this from the agent's final report on 2026-11-01. It is a summary, not a verbatim copy. The finding comes from `review-report-01.md`.

- **Files:**
  - modified `QueryPipeline.scala`: the `storeFailed` and `adoptLanded` helpers, and `StoreUnavailable = "STORE_UNAVAILABLE"`;
  - created `StoreFailureEndsSessionSpec.scala`, which adds `OpFaultStore` for per-operation faults.
  - The reported hashes predate a whitespace-only scalafmt pass, so they need to be computed again.
- **Exit points:**
  - `earlyFailure` and `recordFailure`, `recordPlan`, `recordBundle`, `recordAnswer` (including an archive failure), and `abstainAfterPlan` and `recordFailure`: each re-reads the session once. If the session is live and not terminal, it makes one `recordFailure` with `STORE_UNAVAILABLE`, ignores that write's result, and returns the original StoreFailed.
  - `recordAudit` (the session is already terminal) and `begin` (no session yet): no write.
  - A terminal session is never overwritten. If the best-effort write itself fails, the session may stay non-terminal; services handles that case in S-2.
- **Stage-write recovery:** after a stage write that returned Transient, the pipeline re-reads the session once (`adoptLanded`). It adopts the record only if that record is exactly the held one plus this stage, the next version and a new `updatedAt`. A StaleState is never adopted.
- **Results:**
  - rag: 644 passed, 0 failed. The format checks pass.
  - rag pipeline specs: 85 passed, 0 failed.
  - services: 142 passed, 3 failed. The 3 are S-2 in progress (examples and the 504 test).
  - crossModule Services and Benchmark specs: 199 passed, 3 failed. All 3 are in `ServicesContractSpec`:
    - one fails because a new example file (from S-2) has no live case, which is test-engineer's work in T2;
    - two depend on the `STORE_UNAVAILABLE` mapping.
  - The Benchmark specs pass.
- **Services mapping needed:** in `abstentionFailure`, map `STORE_UNAVAILABLE` to 503 DOWNSTREAM_UNAVAILABLE with "use a new Idempotency-Key".
- **Not done (backlog):** F7. The new tests were not run against the unfixed code.
