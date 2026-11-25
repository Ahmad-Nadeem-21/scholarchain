# Phase 6 repair-09: spark-engineer, narrowed `summaryId` key (D-02), MIN-2 docstrings, NIT-1 tests

Assembled by the orchestrator. The owner's report below is a **faithful summary, labeled as such**, of spark-engineer's final report from 2026-10-15; it is not verbatim. Agent-generated, not a human decision.

## Trigger
`review-report-04.md`:
- MIN-2: D-01's keying premise was wrong, and the docstrings overstated deduplication.
- NIT-1: the decoder-bypass tests were missing.

Human decision D-02 (`decisions.md`).

## Owner
spark-engineer (`modules/spark/**`).

## Work order summary
- Implement `summaryId = ChunkId(entityId, documentType, textHash, summaryFormatVersion)`, with no config-derived key input.
  - If core's `ChunkId` cannot express this without misusing a parameter, report BLOCKED-ON domain-engineer.
  - Analyze uniqueness per window.
- Correct the docstrings and README.
- NIT-1: test `Identity.run` directly.
- `scalafmtOnly` required; isolated runs only.

## Files changed
- Created: `src/test/.../pipeline/SummaryKeySpec.scala` (6 tests), `src/test/.../pipeline/IdentityUnknownMatchPathSpec.scala` (3 tests).
- Modified: `pipeline/Summaries.scala`, `pipeline/InputDigests.scala`, `pipeline/RunReport.scala`, `src/test/.../PipelineSpec.scala`, `README.md`.

## Diff
`evidence/spark-r09.diff`, against the snapshot taken just before this repair.

## Owner's report (faithful summary)
- **STATUS:** BLOCKED-ON orchestrator, because the full check was pending.
- **Key:** `summaryId = ChunkId.of(entityId, Summaries.FormatVersion = "spark-summary-format-v1", documentType, None, textHash)`. This fits core's contract, because ChunkId's source version only has to be non-blank (`StableIds.scala:839-841, 854`; sibling `EvidenceId` doc `:902-904`). No core change.
- **Uniqueness per window:** every per-window document states its window in its text. New invariant `summary_id_duplicate`.
- **Exports:** `summaryFormatVersion` in run-metrics; `summaryFormatVersion` and `keyFormula` in the s3vectors manifest. `sourceVersion`, `metricVersion` and `evidenceIds` stay as metadata.
- **NIT-1:** `IdentityUnknownMatchPathSpec` feeds BOGUS and NULL paths and finds the per-path counters filtered and the invariant at 2.
- **New finding:** core `CommunityId` includes `metricVersion`, and community IDs appear in profile and community summary text. So a `metricVersion` bump re-keys those summaries. Observed in `evidence/r09-test-1.log` (61 passed, 1 failed; 6 community IDs changed). The test was then redesigned to use a config change that no text shows.
- **Isolated final run:** `evidence/r09-test-2.log`, 7 suites, 62/0, sbt 413 s, wall 438 s.
- **`tests/**`:** no change required.

## Gate rerun evidence
Run 10 (`evidence/full-check-r10.log`): sbt `[success]`, sparkAnalytics 62/0, FRESH. The shell had been stopped for low memory, and the orphaned sbt finished on its own.

## Review
`review-report-05.md`: APPROVE.
- The ChunkId interpretation is within contract.
- Uniqueness is sound.
- The `metricVersion` finding is confirmed, as MIN-A. The human accepted it in D-03 and corrected the reason in D-04.

## Outcome
Resolved.
