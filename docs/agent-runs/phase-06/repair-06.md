# Phase 6 repair-06: spark-engineer, reject unknown ER `matchPath` values

Assembled by the orchestrator. The owner's report below is a **faithful summary, labeled as such**, of spark-engineer's final report from 2026-10-14; it is not verbatim. Agent-generated, not a human decision.

## Trigger
An advisory in test-engineer's repair-05 report:
- `Decoders.scala:166` copied the ER `matchPath` as a free string.
- So the driver collection at `Identity.scala:227` was bounded only for well-formed input.
- And arbitrary values could become counter names.

The human ordered the fix.

## Owner
spark-engineer (`modules/spark/**`).

## Work order summary
- Reject values outside the known ER set as `decode_failed`, with the value in the reject output and never in counter names.
- Tests: a valid value, an unknown value, and the bound holding under bad input.
- Isolated runs only.

## Before dispatch
The orchestrator snapshotted `modules/spark/**`; the snapshot is archived as a tar in the scratchpad.

## Files changed
- Created: `src/test/.../MatchPathRejectSpec.scala`.
- Modified: `io/Decoders.scala`, `pipeline/Identity.scala`, `src/test/.../ContractSpec.scala`, `README.md`.

## Diff
`evidence/spark-r06.diff`, against the snapshot taken just before this repair.

## Owner's report (faithful summary)
- **STATUS:** BLOCKED-ON orchestrator, because the full check was pending.
- **The known set:** `EXACT_ID`, `DETERMINISTIC_BIBLIOGRAPHIC`, `PROBABILISTIC`, `LLM_ADJUDICATED`, read from `ErDecision.scala:23-36`.
  - Null, absent, blank, a non-string, a different case or padded whitespace are all `decode_failed`.
  - The echoed value is truncated to 200 characters.
- **Identity:** `Identity` filters with `isin(KnownPaths)`. A new invariant, `identity_er_decision_unknown_match_path`, counts any unknown path that reaches it.
- **Interruption:** the run was cut off by an API connection error (`ENOTFOUND`) while restoring the fix after a deliberate without-fix experiment (`evidence/test-r06-nofix.log`: 10 passed, 4 failed, "21 was not less than or equal to 12"). The orchestrator resumed the same agent, which confirmed both fix lines were restored.
- **Isolated runs:**
  - `test-r06.log`: 51 passed, 1 failed, a test bug, fixed;
  - `test-r06-final.log`: 52/0;
  - the resume run, `evidence/test-r06-resume.log`: 5 suites, 52/0/0, wall about 325 s.
- **Stray directories it did not create:**
  - `modules/spark/artifacts/`, created by Spark 4 itself;
  - an orphan, empty `modules/spark/modules/` from an earlier mistyped scalafmt call.

  Both are in the Phase 7 backlog.
- **Recommendation:** a shared core `MatchPath` type (backlog).

## Gate rerun evidence
- Run 7 (`evidence/full-check-r07.log`) failed on formatting from repair-07.
- Run 8 (`evidence/full-check-r07b.log`) passed all 4 `MatchPathRejectSpec` tests and the new `ContractSpec` test, but failed `SparkDriverSafetySpec` on the changed chain (repair-08).
- Run 9: EXIT=0.

## Review
`review-report-04.md`: resolved.

## Outcome
Resolved.
