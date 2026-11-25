# Phase 9 gate: `sbt -batch clean check` (human, foreground)

Verified by the orchestrator, 2026-11-01, from the human's log `tests/artifacts/check-gate.log` (UTF-16, decoded read-only; the `tests/artifacts/` directory is gitignored).

- **Command:** `sbt -batch clean check`, run by the human in the foreground.
- **Result:** `EXIT=0`, final line `[success] Total time: 2019 s (0:33:39.0), completed Nov 1, 2026, 3:11:05 PM`. The log contains 0 `[error]` lines.
- **Tests:** 3462 succeeded, 0 failed, exactly 1 canceled (A7). Per block:

| Block | Succeeded | Failed | Canceled |
|---|---|---|---|
| core | 445 | 0 | 0 |
| entity resolution | 153 | 0 | 1 (A7: "a symbolic link into a labels directory is refused (real path resolved)") |
| storage | 1066 | 0 | 0 |
| hadoop | 149 | 0 | 0 |
| spark | 88 | 0 | 0 |
| crossModuleTests (tests/**) | 986 | 0 | 0 |
| rag | 575 | 0 | 0 |

  - Entity resolution, hadoop and spark are unchanged from Phase 8.
  - One passing test name contains the word "CANCELED" ("opt-in: without the opt-in variable the live spike is CANCELED and builds nothing"). It is not a cancellation.
- **Marker:** `markTestRun: all checks passed; wrote ...\.claude\.last-test-run`, with marker mtime 2026-11-01 15:11:04.44.
  - `bash .claude/hooks/verify-tests-ran.sh --check` printed `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.` (rc=0).
  - The marker comes from this run.
- **AWS:** none. No AWS resource was created and no AWS or model call was made. The live Bedrock spike stayed cancelled behind its opt-in and tag.
