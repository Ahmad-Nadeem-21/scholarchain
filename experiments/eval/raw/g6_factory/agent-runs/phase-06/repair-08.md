# Phase 6 repair-08: test-engineer, `SparkDriverSafetySpec` after repair-06

Assembled by the orchestrator. The owner's report is summarized faithfully in `test-report.md` §2, labeled there as a summary; it is not verbatim. Agent-generated, not a human decision.

## Trigger
`commands.md` run 8 (`evidence/full-check-r07b.log`): crossModuleTests had 303 passing and 1 failing. The detector reported two unreviewed driver collections:
- `Decoders.scala:62` `v.take`, a String, which was a false positive;
- `Identity.scala:241`, the per-path collect with the new `isin(KnownPaths)` filter, whose chain had changed.

## Owner
test-engineer (`tests/**`).

## Human requirements (binding)
1. Update the `Identity` allowlist entry and keep its bound comment, noting that the bound is enforced by `isin` plus `MatchPathRejectSpec`.
2. Fix `Decoders.scala:62` in the detector, narrowly, by resolving `v`'s declared type. No rule keyed on the method name, a constant argument or the file name.
3. Add a negative test with a Dataset/RDD `.take(<constant>)` in the same shape.
4. Touch only `tests/**`; `scalafmtOnly` allowed; isolated runs only.

## Files changed
`tests/adversarial/scholarchain/tests/adversarial/SparkDriverSafetySpec.scala`

## Diff
- `evidence/tests-r08.diff`: 205 lines, against `evidence/SparkDriverSafetySpec.pre-r08.scala.txt` (renamed from `.scala` so it isn't treated as source).

## Test results
- Isolated: 11/0 (`evidence/r08-test1.log`, `evidence/r08-fmt.log`).
- Full check run 9 (`evidence/full-check-r08.log`): EXIT=0, crossModuleTests 307/0, FRESH.

## Review
`review-report-04.md`:
- The new `case ujson.Str(v)` rule itself is correct.
- The scope-blind type proof (nearest declaration anywhere in the file) let real Dataset actions be excluded, as **MAJ-1**. The human chose a pinned-exclusion list (repair-10).

## Outcome
Resolved, with MAJ-1 handled in repair-10.
