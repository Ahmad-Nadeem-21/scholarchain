# Agent report 11: test-engineer, work order test-t2 (Phase 15, change set 1, Spark driver-safety review)

The orchestrator archived this final report from the subagent hand-back (lightly condensed).

Results label (M5): all FIXTURE; no AWS call; no sbt check, clean or git write.

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: spark-engineer (two unbounded collects) and human (gate 1).

FILES MODIFIED: tests/adversarial/scholarchain/tests/adversarial/SparkDriverSafetySpec.scala only. No production file changed.

## Test results (output seen by the agent)
- `crossModuleTests/testOnly scholarchain.tests.adversarial.SparkDriverSafetySpec`: 33 run, 29 passed, 4 failed (before: 28 passed, 5 failed).
- Full `crossModuleTests/test`: 1802 run, 1798 passed, 4 failed, 0 canceled, 0 ignored, 0 pending; 88 suites, 0 aborted (before: 1797 passed, 5 failed).
- Remaining 4 failures (all SparkDriverSafetySpec): "every driver-side collection ... is allowlisted as bounded"; "every call excluded as proven Scala ... (MAJ-1)"; "n1: the Anchors map{...}.reduce ..."; "NIT-C: a misclassified Dataset v.take ...". All four fail because the two unreviewed calls below remain in the baseline (n1 and NIT-C compare against the exact baseline list). "Anchors.scala:121" in n1's output is the test's own planted probe.

## Review decisions
Allowlisted (provably bounded; justifications in spec comments): KnownNeighbours.scala:58 (`.limit(n)`, knownNeighbourCount <= 200); :73 (metrics semi-joined to <= 200 seeds, <= 200 x windows); :114 (profile summaries, <= 200 x windows); :152 (Scala Map Option fold, no action; not prefixed "not an action:" because n4 needs an explicit Either/Option receiver type); RunStats.scala:58 (one row per configured window, <= graph.max_windows); RunStats.scala:90 (Scala Vector Option fold); Summaries.scala:787, :795 (maps keyed by <= 5 document types, Option folds).
Pinned as proven-Scala exclusions: RunContext.scala:181 (`Vector[StageRow].take(StageListLimit)`, same shape as the existing toJson pin); KnownNeighbours.scala:127 (Option over one driver-side Row cell); Summaries.scala profileSel.fold x2, communitySel.fold, pathSel.fold, paperSel.fold x2, topicSel.fold (Option folds choosing a DataFrame plan, no rows moved).
Bookkeeping, no rule weakened: NIT-A notes and pinned-file set name pipeline/KnownNeighbours.scala and pipeline/Summaries.scala; the RunContext `.take(limit)` test now expects 2 takes and checks each (count update).

## BLOCKED-ON spark-engineer
modules/spark/src/main/scala/scholarchain/spark/pipeline/KnownNeighbours.scala: line 93 (`ends.withColumn("rk", row_number()...).where(col("rk") <= k).collect()`, top-k coauthors) and line 110 (topic rows, same `rk <= k` filter and collect). `k` is `summaryTopK`, validated in SparkJobSettings only as >= 1 (near line 313) with no ceiling, so rows are at most 200 x windows x k with k unbounded, contradicting the "bounded aggregates" claim. Fix: a summaryTopK ceiling in SparkJobSettings, or clamp k inside KnownNeighbours; then a test-engineer work order adds the two allowlist pins.

## Rerun after repair
`crossModuleTests/testOnly scholarchain.tests.adversarial.SparkDriverSafetySpec`, then full `crossModuleTests/test`. Expected 0 failures after the two pins.
