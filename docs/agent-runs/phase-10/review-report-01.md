# Review report 01: code-reviewer, Phase 10 review R (one pass)

The orchestrator archived this from the reviewer's final report on 2026-11-01. It is a summary, not a verbatim copy.

**Verdict: REQUEST_CHANGES.** 0 critical, 2 major, 6 minor, 2 nit. No security finding blocks.

**Scope:** the uncommitted Phase 10 diff in core, storage, rag, services, `build.sbt` and `tests/**`. Infra is excluded. The review was read-only, and the reviewer ran no commands.

## Findings

| ID | Sev | Where | Finding | Owner |
|---|---|---|---|---|
| F1 | major | `QueryPipeline.scala:253,310,344,445,568,601,653,686`; `:271-283` | Every `StoreFailed` exit after `begin` leaves the session RECEIVED or PLANNED, with no terminal write. A stage write that lands but returns Transient (a timeout) leaves `trail.rec` stale, so the terminal write then fails with StaleState. A same-key retry gets `Begun.Replay` of a session that never finishes. | rag-engineer |
| F2 | major | `QueryService.scala:225-227, 307-308, 320-321`; `Jobs.scala:142-154` | Services makes F1 permanent. The async worker's result is discarded. A sync StoreFailed gives 503 "retry later". A same-key retry gets a 202 pointing at a job that shows QUEUED or RUNNING until retention ends (24 h), so the key is poisoned. | service-engineer (rag for the terminal write) |
| F3 | minor | `ServicesResilienceSpec.scala:232-248` | The test "a write is not retried" never injects a write fault. `failNext` hits the first dynamo call, which is a read. This is why F1 and F2 went unseen. | test-engineer |
| F4 | minor | services `ResilienceSpec.scala:59,61`; `TestKit.scala:431` | The flake is confirmed: `ManualClock.nanoTime` includes real time, so 1999 vs 2000 under contention. | service-engineer |
| F5 | minor | `QueryService.scala:215-227` | Async race. Two concurrent posts with the same key and different bodies both get 202. The loser's ConflictingContent result is discarded, and the loser gets the winner's job. This is limited to a single principal. | service-engineer |
| F6 | minor | `QueryService.scala:192`; `Observability.scala:28-37` | `attemptId` is not logged, so the stored `startedBy` cannot be traced. | service-engineer |
| F7 | minor | `QueryPipeline.scala:601` | A `recordAudit` failure after ANSWERED gives 503, while a replay gives 200 and explain shows `audit: null`. | rag-engineer |
| F8 | minor | `Resilience.scala:188-196` | The call pool has no room for the refresh thread. At full load, a refresh returns PoolFull and counts against the graph breaker. | service-engineer |
| N1 | nit | `ApiServer.scala:346-357` | A replayed failure has no `Idempotent-Replay` header. | service-engineer |
| N2 | nit | `CoauthorCursor.scala:19-25` | The cursor checksum is unkeyed. It grants nothing (record only). | storage-engineer |

## Verified clean

- **Routes:** validated parameters only, with no query text built from input.
- **Auth and principal scoping:** constant-time compare, a dummy hash for unknown keys, and failing closed. 410 is returned to the owner only. `ownSession` is checked before `getAudit`.
- **Idempotency digest and 409:** correct.
- **R-1 classification:** correct. The PathFinder `Failed` result applies only to infrastructure errors.
- **Hygiene:** fixed error texts. Trace IDs are on every error. Logs contain class names only. The D-3 bypass is bounded.
- **Resilience:** retries for reads only, a single half-open breaker trial, and an atomic refresh swap.
- **Contract specs:** not vacuous.

## Gate checklist

All Phase 10 gate items pass:
- routes do not embed retrieval;
- trace IDs are present;
- no secrets appear in health responses;
- the examples match the contract tests;
- an end-to-end evidence-backed answer is produced.

Module boundaries and the packaging merge rules also pass.

## Open questions

- **Q1:** under overload, `ex.close()` on the accepting thread might drain a slow body (JDK internals, unverified).
- **Q2:** 3×3 graph retry multiplication, to be settled in the adapter step.
- **Infra review:** keep `/metrics` off the public ALB rule.
