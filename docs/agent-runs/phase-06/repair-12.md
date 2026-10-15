# Phase 6 repair-12: test-engineer, MIN-B, MIN-C, NIT-A, NIT-C

Assembled by the orchestrator. The owner's report is summarized faithfully in `test-report.md` §4, labeled there as a summary; it is not verbatim. Agent-generated, not a human decision.

## Trigger
`review-report-05.md`:
- MIN-B: remaining lexical and API gaps.
- MIN-C: `summaryId` was still volatile in the cross-module test.
- NIT-A: the residual risk was undocumented.
- NIT-C: no probe collided with a real pinned entry.

## Owner
test-engineer (`tests/**`).

## Human decisions (binding)
- `reduce`, `fold`, `aggregate`, `treeAggregate` and `treeReduce` are receiver-checked collecting names that fail closed.
- Pin `Anchors.scala:111`, with its reason.
- `executeCollect`, `executeTake` and `executeToIterator` are Forbidden in every form.
- Negative tests on a real Dataset/RDD, including the Anchors shape.
- MIN-C derived via code.
- NIT-A and NIT-C as specified.

## Before dispatch
The orchestrator snapshotted `tests/**`; the snapshot is archived as a tar in the scratchpad.

## Files changed
- `tests/adversarial/.../SparkDriverSafetySpec.scala` (from 20 tests to 28)
- `tests/integration/.../SparkPipelineAdversarialSpec.scala` (from 24 tests to 25)

## Diff
`evidence/tests-r12.diff`, against the snapshot taken just before this repair.

## Test results
- Isolated:
  - `evidence/r12-run1.log`: 24 passed, 4 failed, the expected first run before the new pins existed;
  - `evidence/r12-run2.log`: 28/0;
  - `evidence/r12-run3.log`: 25/0.
- Format: `r12-fmt.log`, `r12-fmt2.log`.
- Full check run 11 (`evidence/full-check-r12.log`): EXIT=0, crossModuleTests 34 suites, 328/0, FRESH.

## Review
`review-report-06.md`: APPROVE.
- All 4 new pins and all 11 new allowlist entries were verified as non-actions.
- MIN-C would catch a regression of the key.
- New m1 and m2 (storage hand-off) became human decision D-04.
- Nits n1, n2 and n4 are in the Phase 7 backlog.

## Outcome
Resolved.
