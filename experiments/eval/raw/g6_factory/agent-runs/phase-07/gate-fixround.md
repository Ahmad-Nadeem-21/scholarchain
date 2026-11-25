# Phase 7 fix round: full `sbt check` gate (D-10 item 3), the human's foreground run

The human ran the check. The orchestrator verified the result on 2026-10-20.

## Evidence

**Log.** `tests/artifacts/check-gate.log` was written in UTF-16 by PowerShell. A UTF-8 copy was made with `iconv -f UTF-16 -t UTF-8` into the scratchpad, giving 3229 lines. `tests/artifacts/` is git-ignored (D-09 item 7).

**End of the log.**
- Line 3227: `markTestRun: all checks passed; wrote C:\Users\konum\Documents\scholarchain\.claude\.last-test-run`
- Line 3228: `[success] Total time: 1706 s (0:28:26.0), completed Oct 20, 2026, 12:20:13 PM`
- Line 3229: `EXIT=0`

**Whole-log counts.**
- `[error]` lines: 0
- `failed N`: 5 occurrences, all `failed 0`
- `canceled N`: 4 occurrences of `canceled 0` and 1 of `canceled 1`, so exactly 1 test was canceled
- The canceled test is at line 96: "review A7: a symbolic link into a labels directory is refused (real path resolved) !!! CANCELED !!!", the known symlink test

| Log line | Block | Suites | Succeeded | Failed | Canceled |
|---|---|---|---|---|---|
| 481-482 | core | 12 | 304 | 0 | 0 |
| 552-553 | entity resolution | 11 | 145 | 0 | 1 |
| 3214-3215 | spark | 9 | 79 | 0 | 0 |
| 3219-3220 | hadoop | 18 | 135 | 0 | 0 |
| 3224-3225 | tests/** | 36 | 354 | 0 | 0 |

Block names are inferred from suite counts in earlier runs. The log does not label the blocks.

**Marker.**
- `bash .claude/hooks/verify-tests-ran.sh --check`, run on its own: `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.` (exit 0)
- `ls -la --time-style=full-iso .claude/.last-test-run`: `2026-10-20 12:20:13.055753800 -0500`

The marker time matches the completion time of this 12:20:13 PM run, not the orphaned 04:43:36 AM run.

## Verdict

The gate is satisfied: EXIT=0, a final `[success]`, 0 failed, exactly 1 canceled (the known A7 test), and a FRESH marker from this run.
