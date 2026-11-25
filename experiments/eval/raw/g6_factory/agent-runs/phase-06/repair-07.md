# Phase 6 repair-07 and repair-07b: domain-engineer, comment-only nits, then scalafmt

Assembled by the orchestrator. The owner's reports below are **faithful summaries, labeled as such**, of domain-engineer's final reports from 2026-10-14; they are not verbatim. Agent-generated, not a human decision.

## Trigger
`review-report-03.md` new nits:
- n1: the `SchemaVersions.scala:29` comment said the v1 decision was "pending human confirmation".
- n2: the `WireContractSpec.scala:18` header said superseded examples "must be rejected".

The human first asked for these to be folded into spark-engineer's repair-04. The orchestrator routed them to domain-engineer instead, because of ownership.

## Owner
domain-engineer (`modules/core/**`).

## Work order summary
- **repair-07:** change comments only, in these 2 files. No test runs.
  - **Orchestrator error:** the work order also said "no scalafmt".
- **repair-07b:** run `scalafmtOnly` on `SchemaVersions.scala` only, and confirm the diff is comment or whitespace only.

## Files changed
- `modules/core/src/main/scala/scholarchain/core/model/SchemaVersions.scala`: scaladoc at `:29-31`.
- `modules/core/src/test/scala/scholarchain/core/WireContractSpec.scala`: header gains 1 line.

## Diffs
- `evidence/core-nits.diff`: repair-07, before formatting.
- `evidence/core-nits-final.diff`: after repair-07b, against the pre-repair-07 copies.
- `evidence/core-nits-final-schema.diff`: `SchemaVersions.scala` only.
- `evidence/SchemaVersions.pre-fmt.scala.txt`: the file before 07b. It was renamed from `.scala` so the test marker and source-coverage checks don't treat it as source.

## Owner's reports (faithful summaries)
- **repair-07.**
  - Only text inside `/** … */` changed:
    - `SchemaVersions`: "Human decision (Phase 6 repair-02, final): v1 stays readable (superseded) …";
    - `WireContractSpec`: "… must be rejected, unless SchemaVersions.stillReadable keeps their version readable (e.g. `researcher-metrics-v1`)".
  - No code changed; no code change was needed.
  - STATUS: BLOCKED-ON orchestrator.
- **repair-07b.**
  - `sbt -batch "core/scalafmtOnly src/main/scala/scholarchain/core/model/SchemaVersions.scala"` exited 0 ("Reformatted 1 Scala sources"), and `core/scalafmtCheck` exited 0.
  - The diff is 3 removed and 3 added lines inside the scaladoc. The words are identical and in the same order; only the line breaks moved.
  - STATUS: BLOCKED-ON orchestrator.

## Gate rerun evidence
- Run 7 (`evidence/full-check-r07.log`): EXIT=1 after 25 s, because `core / Compile / scalafmtCheck` found `SchemaVersions.scala` not formatted. That was the result of the repair-07 "no scalafmt" instruction.
- After 07b, run 8 passed the format check.
- **Rule adopted by the human going forward:** every work order that edits `.scala` files allows `scalafmtOnly` on the touched files.

## Review
`review-report-04.md` (verified as not findings): comment and whitespace only.

## Outcome
Resolved.
