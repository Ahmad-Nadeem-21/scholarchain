# Phase 7 final gate: full `sbt -batch clean check`, run by the human in the foreground (after the Hadoop hygiene change)

Verified by the orchestrator on 2026-10-29.

## Evidence

**Log.** `tests/artifacts/check-gate.log` is in UTF-16. I converted it with `iconv -f UTF-16 -t UTF-8` into the scratchpad. The result has 4931 lines.

- **JDK.** Line 1 reads `welcome to sbt 1.10.11 (Eclipse Adoptium Java 17.0.20.1)`.
- **Final lines:**
  - `[info] All tests passed.`
  - `markTestRun: all checks passed; wrote C:\Users\konum\Documents\scholarchain\.claude\.last-test-run`
  - `[success] Total time: 1332 s (0:22:12.0), completed Oct 29, 2026, 1:49:25 AM`
  - `EXIT=0`

**Whole-log counts:**
- `[error]` lines: 0.
- Every `Tests:` line shows `failed 0`.
- Exactly one line shows a cancel: `canceled 1`, in the entity-resolution block.
- That test is at line 787: "review A7: a symbolic link into a labels directory is refused (real path resolved) !!! CANCELED !!!".
- Every block reports `aborted 0`.

| Log lines | Block | Suites | Succeeded | Failed | Canceled | Expected |
|---|---|---|---|---|---|---|
| 920-921 | core | 16 | 353 | 0 | 0 | 353 |
| 1577-1578 | storage | 46 | 906 | 0 | 0 | 906 |
| 1611-1612 | entity resolution | 13 | 153 | 0 | 1 | 153 + A7 |
| 4916-4917 | hadoop | 20 | 149 | 0 | 0 | 149 (`agent-report-25`) |
| 4921-4922 | tests/** (crossModuleTests) | 40 | 419 | 0 | 0 | 419 |
| 4926-4927 | spark | 11 | 88 | 0 | 0 | 88 |

**Total:** 2068 succeeded, 0 failed, 1 canceled.

**Marker:**
- A separate `bash .claude/hooks/verify-tests-ran.sh --check` printed `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.`
- `ls -la --time-style=full-iso .claude/.last-test-run` shows `2026-10-29 01:49:25.289450500 -0500`.
- That is within the same second as sbt's completion line (1:49:25 AM), so the marker belongs to this run.

## Verdict

The gate passed:
- EXIT=0;
- final `[success]`;
- 0 failed;
- exactly 1 canceled (A7);
- FRESH marker from this run;
- every block count as expected.
