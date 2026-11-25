# Phase 12 gate: final (attempt 01)

Verified by the orchestrator (read-only) from the human's foreground run, 2026-11-05.

- **Command (human, foreground):** `sbt -batch clean check`, under the sbt lock.
- **Log:** `tests/artifacts/check-gate.log`, UTF-16, git-ignored (`.gitignore:28`). The orchestrator converted it to UTF-8 in its scratchpad to read it (8,005 lines).

## Result
- `EXIT=0`. The final line is `[success] Total time: 1959 s (0:32:39.0), completed Nov 5, 2026, 3:29:18 AM`.
- `markTestRun: all checks passed; wrote ...\.claude\.last-test-run` (log line 8003).
- `[error]` lines: **0**. `FAILED ***` lines: **0**.
- **Marker:** `.claude/.last-test-run` has mtime `2026-11-05 03:29:17.58`, one second before the run completed, so it is from this run. `bash .claude/hooks/verify-tests-ran.sh --check` printed `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.`, rc=0.

## Per-block totals (in log order)
| Block (log line) | Run | Succeeded | Failed | Canceled | Last targeted run this phase |
|---|---|---|---|---|---|
| core (967) | 491 | 491 | 0 | 0 | 491/0 (D-S) |
| entity resolution (1099) | 154 | 154 | 0 | **1 (A7)** | not touched this phase |
| spark (7974) | 99 | 99 | 0 | 0 | not touched this phase |
| hadoop (7979) | 154 | 154 | 0 | 0 | not touched this phase |
| services (7984) | 183 | 183 | 0 | 0 | 183/0 (S-A) |
| storage (7989) | 1414 | 1414 | 0 | 0 | 1414/0 (S-m1) |
| crossModuleTests (7994) | 1497 | 1497 | 0 | 0 | 390/390 (contracts + adversarial Services*, S-A); 685 (T-S, before its one-literal fix) |
| rag (7999) | 666 | 666 | 0 | 0 | 666 at the Phase 11 gate; not touched this phase |
| **Total** | **4658** | **4658** | **0** | **1** | |

- **Exactly one canceled test**, the known A7: "review A7: a symbolic link into a labels directory is refused (real path resolved) !!! CANCELED !!!" (log line 758). The only other `CANCELED` text in the log is a test *title* (line 6872, "without the opt-in variable the live spike is CANCELED"), which passed.
- **Phase 11 gate comparison:** 4326 then; 4658 now, which is +332.
- **TestRegistrationSpec:** passed. Its summary (line 3692) reads `TOTAL declared=1015 registered=1500`.
- **QuerySpec:** passed (services 183/0). The flake did not recur.

## No RequiresAws test ran
- The build excludes the tag in every project (`RequiresAwsOptInContractSpec`, "build.sbt excludes the RequiresAws tag from every project's tests", line 6843, passed).
- The eleven live suites print only their header and no tests: for example `SqsWorkQueueLiveSpec:` at line 2137 is followed directly by the next suite, and so is `BedrockSpikeLiveSpec:` at line 3710. The others are at lines 2379, 2396, 2417, 2428, 2667, 2820, 3254, 3285 and 5603.
- No `SPIKE` output appears, and no AWS call was made.
