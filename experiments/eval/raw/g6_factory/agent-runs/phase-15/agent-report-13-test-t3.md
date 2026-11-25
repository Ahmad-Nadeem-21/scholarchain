# Agent report 13: test-engineer, work order test-t3 (Phase 15, change set 1: pin the two bounded collects)

The orchestrator archived this final report from the subagent hand-back (verbatim content, lightly formatted).

Results label (M5): all FIXTURE; no AWS call; no sbt check, clean or git write.

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: human (gate 1). Nothing else blocks.

## Verified in the code
- SparkJobSettings.scala:182 defines `SummaryTopKCeiling = 100`; :325-326 reject summaryTopK above it.
- KnownNeighbours.scala:56 clamps `val k = math.min(ctx.cfg.job.summaryTopK, SparkJobSettings.SummaryTopKCeiling)`.
- The `rk <= k` collects are at lines 98 (coauthors) and 115 (topics); each returns at most 200 x windows (graph.max_windows <= 1024) x 100 rows.
- Other KnownNeighbours pins match by receiver and exact chain, not line number; unaffected by the shift (confirmed by the spec run).

## Files modified
tests/adversarial/scholarchain/tests/adversarial/SparkDriverSafetySpec.scala: two allowlist pins in the existing review style (`ends ... rk <= k ... .collect` for coauthors; `analytics.metricWorks ... rk <= k ... .collect` for topics), each citing the clamp, the validation and the bound. No production file touched.

## Test results (output seen by the agent)
- `crossModuleTests/testOnly scholarchain.tests.adversarial.SparkDriverSafetySpec`: 33 run, 33 passed, 0 failed, exit 0.
- Full `crossModuleTests/test`: exit 0; 1802 run, 1802 passed, 0 failed, 0 canceled, 0 ignored, 0 pending; 88 suites, 0 aborted. Covers all non-AWS tests/contracts, tests/integration and tests/adversarial, including the test-t1 D-10 re-pin and the test-t2 reviews.
