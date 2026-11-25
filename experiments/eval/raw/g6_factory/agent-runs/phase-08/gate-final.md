# Phase 8 gate: foreground `sbt -batch clean check` (attempt 02, counted)

Verified by the orchestrator, read-only, on 2026-10-31. The human ran the command in the foreground.

**Command:** `sbt -batch clean check`. The log is at `tests/artifacts/check-gate.log`, UTF-16, decoded with iconv.

## Result

- `EXIT=0`, as the last line of the log.
- Final line: `[success] Total time: 2198 s (0:36:38.0), completed Oct 31, 2026, 10:50:56 AM`.
- `[error]` lines in the log: **0**.
- `markTestRun: all checks passed; wrote C:\Users\konum\Documents\scholarchain\.claude\.last-test-run`.
- **Marker:** `.claude/.last-test-run` was modified at 2026-10-31 10:50:55.95 -0500, one second before the run's final `[success]`, so it comes from this run. `bash .claude/hooks/verify-tests-ran.sh --check` prints `FRESH` with exit 0.

| Block | Tests | Failed | Canceled | Phase 7 `gate-final` |
|---|---|---|---|---|
| core | 380 | 0 | 0 | 353 |
| rag | 97 | 0 | 0 | 0 (new) |
| storage | 967 | 0 | 0 | 906 |
| entity resolution | 153 | 0 | **1** (A7, "a symbolic link into a labels directory is refused (real path resolved)") | 153 (+A7) |
| crossModuleTests | 468 | 0 | 0 | 419 |
| hadoop | 149 | 0 | 0 | 149 |
| spark | 88 | 0 | 0 | 88 |
| **Total** | **2302** | **0** | **exactly 1 (A7)** | 2068 |

- Entity resolution, hadoop and spark are unchanged from Phase 7 `gate-final`.
- The difference is +234 tests: core +27, storage +61, rag +97, crossModuleTests +49.

## Earlier attempt (not counted)

Attempt 01 (`gate-attempt-01-fmt.md`) failed at `storage/Compile/scalafmtCheck` (6 files) and `storage/Test/scalafmtCheck` (11 files) before any test ran.
- **Cause:** 16 storage files had CRLF line endings in the working tree, and `S3VectorsRunLoader.scala` had one real formatting difference.
- **Why the agents' checks missed it:** no agent had run storage's scalafmtCheck.
- **Repaired** by formatting only (`agent-report-08-storage-fmt.md`). It was verified as whitespace and layout only.
