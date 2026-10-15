# Phase 6 repair-11: spark-engineer, NIT-B rename of the chunk-ID UDF parameter

Assembled by the orchestrator. The owner's report below is a **faithful summary, labeled as such**, of spark-engineer's final report from 2026-10-15; it is not verbatim. Agent-generated, not a human decision.

## Trigger
`review-report-05.md` NIT-B: `Udfs.scala:98-103` still named the parameter `sourceVersion`, although `Summaries.FormatVersion` is passed there since D-02.

## Owner
spark-engineer (`modules/spark/**`).

## Work order summary
- Rename the parameter and reword its scaladoc.
- No behaviour change.
- `scalafmtOnly` on the file; one isolated `sparkAnalytics/test`.

## Files changed
`modules/spark/src/main/scala/scholarchain/spark/common/Udfs.scala`

## Diff
`evidence/spark-r11.diff`: 11 changed lines, against `evidence/Udfs.pre-r11.scala.txt` (renamed from `.scala` so it isn't treated as source).

## Owner's report (faithful summary)
- **STATUS:** BLOCKED-ON orchestrator, because the full check was pending.
- **Change:** `sourceVersion` → `formatVersion`. The scaladoc now says: "`formatVersion` fills core `ChunkId.of`'s source-version slot, into which Summaries passes `Summaries.FormatVersion` (D-02). Summaries is the only caller."
- **Callers:** the only caller, `Summaries.keyed` (`Summaries.scala:90`), passes the value by position, so it is unchanged. Other `sourceVersion` hits in the module refer to the metadata column and were left as they are.
- **Isolated run:** `evidence/r11-spark-test.log`, 7 suites, 62/0, sbt 545 s, wall 571 s.

## Gate rerun evidence
Run 11, the final gate (`evidence/full-check-r12.log`): EXIT=0, FRESH.

## Review
`review-report-06.md`: APPROVE. NIT-B resolved; behaviour-neutral.

## Outcome
Resolved.
