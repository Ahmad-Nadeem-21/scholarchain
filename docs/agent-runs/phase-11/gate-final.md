# Phase 11 gate (attempt 03): verification

The human ran `sbt -batch clean check` in the foreground. The log is `tests/artifacts/check-gate.log` (UTF-16). The orchestrator converted it to UTF-8 and verified it read-only on 2026-11-03.

| Check | Result |
|---|---|
| Exit code | **EXIT=0** |
| Final line | `[success] Total time: 1755 s (0:29:15.0), completed Nov 3, 2026, 3:31:05 AM` |
| `[error]` lines | **0** |
| Failed tests | **0** in every block |
| Canceled tests | **exactly 1**: entity resolution, the long-standing A7 platform cancel |
| Marker | `bash .claude/hooks/verify-tests-ran.sh --check` gives `FRESH`, rc=0. `.claude/.last-test-run` was written at 03:31:04, one second before the run's final line, so it comes from this run. |

## Block counts

| Block | Succeeded | Failed | Canceled | Expected (D-09 and the probes) |
|---|---|---|---|---|
| core | 487 | 0 | 0 | 487 |
| entity resolution | 154 | 0 | 1 (A7) | 154 |
| hadoop | 154 | 0 | 0 | 154 |
| crossModuleTests | 1469 | 0 | 0 | 1469 (attempt 02) |
| services | 154 | 0 | 0 | 154 |
| storage | 1143 | 0 | 0 | 1143 |
| spark | 99 | 0 | 0 | 99 |
| rag | 666 | 0 | 0 | 666 |
| **Total** | **4326** | **0** | **1** | |

**Phase 10 gate, for comparison:** 3891 passed. Phase 11 adds 435 tests.

## Earlier attempts (do not count)

- **01:** 2 crossModuleTests contract failures, recorded in `gate-attempt-01.md`.
  - R-S3: a missing settings key was no longer named in its error.
  - T-G: the services import allowlist had not been updated.
- **02:** the timing flake in services QuerySpec 504, recorded in `gate-attempt-02.md`. Fixed by S-10, with a deterministic clock and a latch.

**Phase 11 is accepted** (D-10).
