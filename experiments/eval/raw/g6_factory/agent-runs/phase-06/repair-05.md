# Phase 6 repair-05: test-engineer, `tests/**` updated for the Spark adoption

Assembled by the orchestrator. The owner's report is summarized faithfully in `test-report.md` §1, labeled there as a summary; it is not verbatim. Agent-generated, not a human decision.

## Trigger
`commands.md` run 5 (repair-04): crossModuleTests had 281 passing and 12 failing. 1 failure was in `SparkDriverSafetySpec` and 11 in `SparkPipelineAdversarialSpec`. All came from the intended contract change.

## Owner
test-engineer (`tests/**`).

## Human constraints (binding)
- Derive every v2 expectation by calling `ResearcherAnchor.assign` / `ResearcherId.unlinked`; never paste `scr:v2:` strings.
- The temporal test asserts the delta IS null.
- `SparkDriverSafetySpec`: fix the detector for the `RunContext.scala:178` Vector instead of allowlisting it, and give every allowlist entry a row-bound comment.
- Add cross-module checks that metrics and path IDs equal core `ComponentId`/`CommunityId`/`PathId`.
- Touch only `tests/**`.
- Test discipline: isolated runs, then one full check.

## Before dispatch
- The orchestrator snapshotted `tests/**` (`tests-snapshot-pre-r05-src/`). The incomplete `tests-snapshot-pre-r05/` copy is not cited.
- It also checked config-digest consumers at the human's request (`decisions.md` D-01).

## Files changed
- `tests/adversarial/.../SparkDriverSafetySpec.scala` (rewritten)
- `tests/integration/.../SparkPipelineAdversarialSpec.scala`
- `tests/integration/.../support/SparkPipelineFixture.scala`

## Diff
`evidence/tests-r05.diff`, against the pre-repair snapshot: 1,346 lines, 3 files, about 983 lines added and 112 removed. It contains no `scr:v1:` or `scr:v2:` hex literals.

## Test results
- Isolated runs: `SparkDriverSafetySpec` 8/0; `SparkPipelineAdversarialSpec` 24/0 (`evidence/te-r05-adv.log`).
- Full check (`commands.md` run 6, `evidence/te-r05-full-check.log`): EXIT=0, crossModuleTests 304/0, FRESH.

## Review
`review-report-04.md`: the repair-05 constraints are met. m6 is only partly resolved; the scope-blind type proof was raised as MAJ-1 and fixed in repair-08, repair-10 and repair-12.

## Outcome
Resolved.
