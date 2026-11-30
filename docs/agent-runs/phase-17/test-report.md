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
