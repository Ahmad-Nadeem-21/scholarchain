# Phase 10 gate (foreground, run by the human)

Verified by the orchestrator on 2026-11-02 from the human's log. The log is `tests/artifacts/check-gate.log`, which is UTF-16 and git-ignored. The orchestrator converted it to UTF-8 to read it.

- **Command:** `sbt -batch clean check`, run by the human in the foreground.
- **Result:** `EXIT=0`. The final line is `[success] Total time: 1454 s (0:24:14.0), completed Nov 2, 2026, 2:11:22 AM`.
- **Errors:** 0 `[error]` lines.
- **Tests:** 3891 passed, 0 failed, exactly 1 canceled.
  - The canceled test is A7, in the entity-resolution block: "review A7: a symbolic link into a labels directory is refused (real path resolved) !!! CANCELED !!!". It is the known, accepted cancellation.
  - The text "CANCELED" also appears in a spike-harness test *name* ("…the live spike is CANCELED…"), but that test passed.
- **markTestRun:** "all checks passed; wrote …\.claude\.last-test-run".

| Block | Passed | Failed | Canceled | Change from Phase 9 |
|---|---|---|---|---|
| core | 466 | 0 | 0 | +21 |
| entity resolution | 153 | 0 | 1 (A7) | unchanged |
| crossModuleTests | 1128 | 0 | 0 | +142 |
| storage | 1119 | 0 | 0 | +53 |
| services | 144 | 0 | 0 | new (was 0) |
| rag | 644 | 0 | 0 | +69 |
| hadoop | 149 | 0 | 0 | unchanged |
| spark | 88 | 0 | 0 | unchanged |

## Marker

`.claude/.last-test-run`:
- modified 2026-11-02 02:11:22.115 -0600, which matches this run's `markTestRun` at 2:11:22 AM;
- `completed-utc: 2026-11-02T08:11:22Z`;
- `source-files: 497`;
- `source-digest-sha256: 2cba0b23…baafc`.

`bash .claude/hooks/verify-tests-ran.sh --check` printed "FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source." with rc=0.
