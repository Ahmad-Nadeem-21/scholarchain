# Phase 7 S3 (Neptune): full `sbt -batch clean check` gate, run by the human in the foreground

Verified by the orchestrator on 2026-10-28.

## Evidence

**Log.** `tests/artifacts/check-gate.log` is in UTF-16, written from PowerShell. I converted it with `iconv -f UTF-16 -t UTF-8` into the scratchpad. The result has 5339 lines.

- **JDK.** Line 1 reads `welcome to sbt 1.10.11 (Eclipse Adoptium Java 17.0.20.1)`.
- **Final lines:**
  - `markTestRun: all checks passed; wrote C:\Users\konum\Documents\scholarchain\.claude\.last-test-run`
  - `[success] Total time: 1941 s (0:32:21.0), completed Oct 28, 2026, 1:20:03 AM`
  - `EXIT=0`

**Whole-log counts:**
- `[error]` lines: 0.
- `failed N`: 6 occurrences, all of them `failed 0`.
- `canceled N`: 5 × `canceled 0` and 1 × `canceled 1`, which makes exactly 1 canceled test.
- That canceled test is at line 676: "review A7: a symbolic link into a labels directory is refused (real path resolved) !!! CANCELED !!!".

| Log lines | Block (inferred from suite counts) | Suites | Succeeded | Failed | Canceled |
|---|---|---|---|---|---|
| 775-776 | core | 14 | 330 | 0 | 0 |
| 1297-1298 | storage | 35 | 691 | 0 | 0 |
| 1332-1333 | entity resolution | 13 | 153 | 0 | 1 |
| 5324-5325 | hadoop | 19 | 139 | 0 | 0 |
| 5329-5330 | tests/** (crossModuleTests) | 39 | 400 | 0 | 0 |
| 5334-5335 | spark | 11 | 88 | 0 | 0 |

**Total:** 1801 succeeded, 0 failed, 1 canceled.

**Marker:**
- A separate run of `bash .claude/hooks/verify-tests-ran.sh --check` printed `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.`
- `ls -la --time-style=full-iso .claude/.last-test-run` shows `2026-10-28 01:20:02.837297600 -0500`.
- `markTestRun` writes the marker just before sbt prints its completion line (1:20:03 AM), so the marker belongs to this run.

**Counts against the last targeted runs:**
- storage 691: matches `agent-report-17`.
- tests/** 400: matches `test-report-12`.
- spark 88: 87 at the S2 gate, plus 1 from the D-26 `neptune.json` test.

## Verdict

The gate passed:
- EXIT=0;
- final `[success]`;
- 0 failed;
- exactly 1 canceled (A7);
- FRESH marker from this run.
