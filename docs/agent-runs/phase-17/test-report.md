# Phase 17 test report (P17-T1, test-engineer): confirmation of the frozen gate

Assembled by the orchestrator from test-engineer's final report, 2026-11-29. Nothing was run: per human constraint 6, no sbt.

- STATUS: COMPLETE. The frozen gate is green and its checksums verify. Coverage of HEAD is inferred from mtimes plus an empty `git diff HEAD`. g7-v3 records no commit SHA.
- Gate: full `sbt check`, 2026-11-29 15:22 to 16:30:56 CST, `[success] Total time: 4073 s`, `markTestRun: all checks passed` (`experiments/eval/g7-v3/raw/sbt-check-p16cs6.log.excerpt.txt`, line 8516).
- FROZEN EVIDENCE counts: 5,904 run, 5,904 succeeded, 0 failed, 1 canceled (block 2, not named in the excerpt), 0 ignored, 377 suites completed, 0 aborted. Per block: 517, 172, 172, 233, 144, 1963, 1835, 868.
- `sha256sum -c` passed in `experiments/eval/g7-v3/raw` and `experiments/eval/g7-v3/results` (exit 0, all OK).
- `bash .claude/hooks/verify-tests-ran.sh --check`: exit 0, FRESH (marker mtime 2026-11-29 16:30:56 -0600).
- Sources: the last Scala/sbt commit is a4d8d71 (18:43, after the gate). Its sources were already in the working tree when the gate ran, because no source is newer than the marker. Commits 329161a and b4165c0 are docs and evidence only.
- QuerySpec: the deterministic 504 test (a4d8d71) was in the tree during the gate and passed.
- Count cross-check: phase-16 `human-gate.md:116` matches (5,904). `docs/evaluation.md:607` quotes the older, labelled 2026-11-23 figure of 3,279 and does not cite g7-v3. Routed to documentation-engineer.
- Guard over-block for factory-engineer: `find modules ... -exec ls` was refused (rule constitutional-file-write). Nothing was executed.
- Risks: no SHA recorded in g7-v3; the canceled test is unexplained; mtime-based inference (see documented limitation 6).
- MANUAL ACTION REQUIRED: the human runs `sbt clean check` from a clean checkout and compares it with 5,904 / 0 failed / 1 canceled / 377 suites.

---

# P17-T2 (test-engineer): RefreshSpec runs after the test-only fix, 2026-11-30

STATUS: BLOCKED-ON human. All tests passed. The only open item is a possible orphaned JVM.

- `sbt -J-Xmx6g "services/testOnly *RefreshSpec"`:
  - 6 runs, all exit 0, wall time 29–52 s.
  - Every run: `Tests: succeeded 6, failed 0, canceled 0, ignored 0, pending 0`, `All tests passed.`
  - Runs 4 and 5 were issued together and may have overlapped, so run 6 was added as a clean sequential replacement. That gives at least 5 sequential valid passes.
  - The swap test passed in every run, at 1.4–4.6 s.
- `sbt -J-Xmx6g "services/test"`: exit 0, sbt "Total time: 34 s". `Suites: completed 17, aborted 0`; `Tests: succeeded 233, failed 0, canceled 0, ignored 0, pending 0`.
- `verify-tests-ran.sh --check`: STALE (rc=1), as expected. `RefreshSpec.scala` changed after the last `sbt check`, and `sbt check` was not run.
- java.exe processes:
  - Present before and after: 37504 and 42484.
  - **New: PID 51112.** It first appeared after run 3 and was still alive at the end, growing to about 3.9 GB. Its command line could not be read because the guard refused `wmic` (rule `windows-shell-denied`). It was not killed. The human needs to identify it (sbt server, Metals or Bloop, or an orphan).
