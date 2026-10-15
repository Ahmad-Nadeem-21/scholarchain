# Phase 6 repair-10: test-engineer, MAJ-1 pinned exclusions, MIN-1, MIN-4, NIT-2

Assembled by the orchestrator. The owner's report is summarized faithfully in `test-report.md` §3, labeled there as a summary; it is not verbatim. Agent-generated, not a human decision.

## Trigger
`review-report-04.md`:
- MAJ-1: the detector's type proof ignored scope.
- MIN-1: lexical gaps and missing RDD actions.
- MIN-4: the ER `matchPath` set was not pinned.
- NIT-2: the file match had no `/` boundary.

## Owner
test-engineer (`tests/**`).

## Human decisions (binding)
- MAJ-1 is fixed with a pinned, reviewed list of excluded production calls, checked both ways. No scope heuristics.
- MIN-1, MIN-4 and NIT-2 as listed.
- Fixtures for the D-02 key change only if needed, with values derived by code.

## Before dispatch
The orchestrator snapshotted `tests/**`; the snapshot is archived as a tar in the scratchpad.

## Files changed
- Created: `tests/contracts/scholarchain/tests/contracts/SparkErMatchPathContractSpec.scala` (3 tests).
- Modified: `tests/adversarial/.../SparkDriverSafetySpec.scala` (from 11 tests to 20).

## Diff
`evidence/tests-r10.diff`, against the snapshot taken just before this repair.

## Test results
- Isolated: the changed specs 23/0; `TestRegistrationSpec` 2/0, with 319 tests registered.
- Logs: `evidence/r10-fmt.log`, `r10-fmt2.log`, `r10-test1.log`, `r10-test2.log`.
- Full check run 10 (`evidence/full-check-r10.log`): crossModuleTests 34 suites, 319/0, FRESH.

## Review
`review-report-05.md`: APPROVE.
- MAJ-1, MIN-1, MIN-4 and NIT-2 are resolved.
- The residual MAJ-1 risk was accepted by the human, with NIT-A.
- New MIN-B and MIN-C went to repair-12.

## Outcome
Resolved.
