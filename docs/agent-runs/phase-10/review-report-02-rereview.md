# Review report 02: code-reviewer, Phase 10 re-review (F1 and F2 repairs)

Archived by the orchestrator from the reviewer's final report (2026-11-02). Summary, not verbatim.

**Verdict: APPROVE.** 0 critical, 0 major, 3 minor, 2 nit. The verdict in review-report-01 on the rest of the Phase 10 diff still stands. The review was read-only and no commands were run. The reviewer relied on the counts in T2.

## F1: closed

- Every StoreFailed exit after `begin` goes through `storeFailed` (`QueryPipeline.scala:363, 397, 498, 621, 706`).
  - It reads the session once, then makes one `recordFailure(STORE_UNAVAILABLE)` only if the session is Live and not terminal.
  - It ignores the write's result and does not loop.
- `begin` and the two `recordAudit` exits write nothing.
- `adoptLanded` (`:301-309`) adopts a record only when it is the exact next version with the same stage, and only after a Transient result. StaleState is never adopted.

## F2: closed

- No key is poisoned. `accept` and `replayed` return 503 with the new-key text for a board failure or a stale session.
- The stale bound comes from config and is capped by retention.
- Precedence: a final session, then a live run, then the board, then the stale rule.
- The board is a bounded LRU.
- Services stays read-only on sessions.
- A running job cannot read as stale on its own instance. Across instances, the 2× margin covers skew.

## T2 tests

The tests are non-vacuous. The F3 replacement injects a real write fault on `update:plan`. Without `adoptLanded`, the landed-but-Transient tests would fail.

## Findings (all backlog)

| ID | Sev | file:line | Finding | Owner |
|---|---|---|---|---|
| m1 | minor | `QueryPipeline.scala:326-334` | `storeFailed` does not check that the live session belongs to this attempt. An attempt that outlives the TTL could fail a newer attempt's session. Fix: also require `startedBy` and `createdAt` to match. | rag-engineer |
| m2 | minor | `Jobs.scala:41-46, 185` | The board's failure memory has no session generation. After retention, a re-run on another instance could read the old failure. | service-engineer |
| m3 | minor | `QueryService.scala:284-290` | An async same-key POST on a terminal session returns 202 with replay, while sync returns 503 or 200. Inconsistent, but not poisoned. | service-engineer |
| n1 | nit | `QueryService.scala:177-180` | A 500 from StaleState or Invalid carries no new-key text. | service-engineer |
| n2 | nit | `ServicesResilienceSpec.scala:271-279` | The comment says the session ended FAILED, but the view may be served from the board. | test-engineer |

## Open question Q1

Does the RETRIEVE window always fit within attempts × stage_timeout, given the resolver graph calls, read retries and soft-deadline overshoot? Owners: rag-engineer and service-engineer.
