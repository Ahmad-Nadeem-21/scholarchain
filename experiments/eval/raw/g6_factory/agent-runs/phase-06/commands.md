# Phase 6 commands: every full `sbt check` and the isolated diagnostic runs

Assembled by the orchestrator from the command logs. Logs live in `evidence/` (copied from the session scratchpad so they survive cleanup). Times are local (CDT, UTC-5) as printed by sbt. Wall time is computed from the `START=`/`END=` epoch stamps where a log has them. Counts are copied from the logs' `Tests:` lines.

Every full run was started from the repository root with:
```text
sbt -Dsbt.color=false -Dsbt.supershell=false check
```
Agent-run checks used `sbt -batch check` or an equivalent.

Module names: sbt prints no project name on its summary lines, so each block was mapped by its suite count:
- core: 8 suites;
- entityResolution: 11;
- hadoop: 18;
- sparkAnalytics: 3, then 4, 5 and 7 as repairs added suites;
- crossModuleTests: 33, then 34.

## Full `sbt check` runs, in order

| # | When (local) | Run by / tree | Log | Result | core | ER | hadoop | spark | cross | Marker after |
|---|---|---|---|---|---|---|---|---|---|---|
| 0a | 2026-10-12 | spark-engineer, dispatch #1 | not available (other session; values from `agent-report.md`) | exit 0 (per report) | 229 / 0 | 145 / 0 / 1 canc. | 135 / 0 | 30 / 0 | 245 / 0 | FRESH (per report) |
| 0b | 2026-10-12/13 | crossModuleTests after test-engineer's first Spark suites | not available | OOM-killed (per `review-report.md` §3) | - | - | - | - | - | stale |
| 1 | 2026-10-13 01:43-02:03 | orchestrator, status check of the repair-01 tree (no edits) | **lost**: the scratchpad `check.log` was later overwritten by run 2. Results were recorded at the time in `repair-report.md` | exit 0, 1181 s | 250 / 0 | 145 / 0 / 1 | 135 / 0 | 30 / 0 | 293 / 0 | FRESH (`markTestRun` ran; marker check rc=0) |
| 2 | 2026-10-13 16:36:45 → stalled 16:38 | domain-engineer, repair-02 | `evidence/check.log` | **stalled.** No output after entityResolution; both JVMs at 0 CPU (17:17-17:19). The orchestrator stopped the JVMs at 17:20 with human approval; `EXIT=1` was then written | 264 / 0 | 145 / 0 / 1 | - | - | - | stale |
| 3 | 2026-10-13 ~17:22 → 21:29 | orchestrator rerun, repair-02 tree | `evidence/check-repair02.log` | **stopped by Claude Code for low system memory**; no `EXIT=` line. Same stall point as run 2. Orphaned JVMs (51656, 24360) stopped afterwards | 264 / 0 | 145 / 0 / 1 | - | - | - | stale |
| 4 | 2026-10-14 02:06-02:22 | orchestrator, after repair-02 and repair-03 (m1 Spark fix) | `evidence/full-check-0214.log` | **EXIT=0**, sbt 939 s, wall 967 s | 264 / 0 | 145 / 0 / 1 | 135 / 0 | 30 / 0 | 293 / 0 | **FRESH** (rc=0) |
| 5 | 2026-10-14 03:57-04:09 | spark-engineer, repair-04 | `evidence/spark-r04-check.log` | **exit 1**: `crossModuleTests / Test / test TestsFailedException`, sbt 715 s, wall 769 s | 264 / 0 | 145 / 0 / 1 | 135 / 0 | 47 / 0 | **281 / 12** | STALE (rc=1) |
| 6 | 2026-10-14 18:42-18:58 | test-engineer, repair-05 | `evidence/te-r05-full-check.log` | **EXIT=0**, sbt 979 s, wall 1017 s | 264 / 0 | 145 / 0 / 1 | 135 / 0 | 47 / 0 | 304 / 0 | **FRESH** (rc=0) |
| 7 | 2026-10-14 22:26 | orchestrator, after repair-06 and repair-07 | `evidence/full-check-r07.log` | **EXIT=1** after 25 s: `core / Compile / scalafmtCheck: 1 files must be formatted` (`SchemaVersions.scala`) | - | - | - | - | - | STALE (6 files) |
| 8 | 2026-10-14 22:36-22:58 | orchestrator, after repair-07b (scalafmt) | `evidence/full-check-r07b.log` | **EXIT=1**, sbt 1283 s, wall 1342 s: `SparkDriverSafetySpec` 1 failed (unreviewed collections at `Decoders.scala:62`, `Identity.scala:241`) | 264 / 0 | 145 / 0 / 1 | 135 / 0 | 52 / 0 | **303 / 1** | STALE (6 files) |
| 9 | 2026-10-15 00:26-00:41 | orchestrator, after repair-08 | `evidence/full-check-r08.log` | **EXIT=0**, sbt 880 s, wall 916 s | 264 / 0 | 145 / 0 / 1 | 135 / 0 | 52 / 0 | 307 / 0 | **FRESH** (rc=0) |
| 10 | 2026-10-15 01:44-02:06 | orchestrator, after repair-09 and repair-10 | `evidence/full-check-r10.log` | **The wrapping shell was stopped by Claude Code for low memory** about 3 min in. The human chose to let the orphaned sbt JVMs finish. sbt `[success] Total time: 1304 s`; no `EXIT=`/`END=` line | 264 / 0 | 145 / 0 / 1 | 135 / 0 | 62 / 0 | 319 / 0 | **FRESH** (rc=0; `markTestRun` ran) |
| 11 | 2026-10-15 14:00-14:26 | orchestrator, after repair-11 and repair-12. **Final gate.** Pre-run: no java.exe; MemFree 10,158,816 kB of 32,976,056 kB | `evidence/full-check-r12.log` | **EXIT=0**, sbt 1544 s, wall 1592 s | 264 / 0 | 145 / 0 / 1 | 135 / 0 | 62 / 0 | 328 / 0 | **FRESH** (rc=0) |

In every run, the 1 canceled entityResolution test is the known `NoLabelLeakageSpec` "review A7: a symbolic link into a labels directory is refused (real path resolved) !!! CANCELED !!!": this Windows account cannot create symbolic links (`NoLabelLeakageSpec.scala:240`).

Final gate (run 11): 78 suites, 934 succeeded, 0 failed, 1 canceled.
```text
[info] markTestRun: all checks passed; wrote C:\Users\konum\Documents\scholarchain\.claude\.last-test-run
[success] Total time: 1544 s (0:25:44.0), completed Oct 15, 2026, 2:26:11 PM
EXIT=0
```
Marker check, run on its own after the final gate:
```text
$ bash /c/Users/konum/Documents/scholarchain/.claude/hooks/verify-tests-ran.sh --check
FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.
rc=0
```

## Isolated diagnostic runs during the stall investigation (2026-10-14)

All runs were made with no other JVM running, each with a fresh timed log.

| Run | Log | Result |
|---|---|---|
| `sbt hadoop/test` | `evidence/hadoop-test.log` | EXIT=0; 18 suites, 135 / 0 / 0; wall 116 s (sbt 95 s) |
| `sbt sparkAnalytics/test` (before the m1 fix) | `evidence/spark-test.log` | **Hung.** No output after 00:16:01 in `PipelineSpec.scala:331` ("deterministic: a second run into another root …"). JVM CPU did not move in 60 s at the 10-minute check (11068: 0:01:17; 46856: 0:07:53), and barely moved over 49 min. The shell hit its 1-hour limit; the orchestrator stopped the JVMs |
| `sbt sparkAnalytics/test` (after repair-03 m1 fix; run by spark-engineer) | `evidence/repair03-spark-test.log` | EXIT=0; 3 suites, 30 / 0 / 0; wall 154 s; `PipelineSpec:331` passed in 46.4 s |
| `sbt crossModuleTests/test` | `evidence/crossmodule-test.log` | EXIT=0; 33 suites, 293 / 0 / 0; wall 645 s (sbt 631 s). At 10 min one test JVM held about 5.0 GB and was working |

## Other repair-gate runs (isolated, by the repairing agent)

These are listed with each repair in `repair-NN.md`. Logs in `evidence/`:
- `core1.log` (repair-02 targeted core run);
- `spark-r04-test1..3.log`;
- `te-r05-adv.log`;
- `test-r06*.log`;
- `r08-*.log`, `r09-test-*.log`, `r10-*.log`, `r11-spark-test.log`, `r12-*.log`.

## Process notes

- **Guard refusals.** Several orchestrator commands were refused by `guard-dangerous.sh`; none ran. Each was split or rewritten as the guard suggested.
  - The hook check combined with `tasklist` (`constitutional-file-write`).
  - An arithmetic wall-time expression (`arithmetic-unverifiable`).
  - A `cp` after a non-first `cd` (`unknown-cwd-target`).
  - A python transcript extractor touching `~/.claude` (`constitutional-file-write`).
  - A memory write under `~/.claude` (`constitutional-file-write`; not retried).
- **A denied removal.** The permission system denied removing the incomplete scratchpad copy `tests-snapshot-pre-r05/`. That folder is not cited anywhere. The complete snapshot is `tests-snapshot-pre-r05-src/`, also archived as a tar in the scratchpad.
