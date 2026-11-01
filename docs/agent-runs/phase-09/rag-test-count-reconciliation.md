# rag test count: 551 (R-D, 2026-10-31) to 538 (probe, 2026-11-01)

Assembled by the orchestrator at the human's request. The figures come from the surviving sbt XML reports in `modules/rag/target/test-reports/`. The reports of the three deleted suites are still there from the R-D run (timestamped 10-31 22:42); the surviving suites' reports are from the probe (11-01 01:54). The deleted spec files were Phase 9 additions, never committed, so git holds no diff of them.

## Arithmetic

| Step | Change | rag total |
|---|---|---|
| R-D | (baseline) | 551 |
| R-E deleted `verify/ClaimTextSpec` | -10 | |
| R-E deleted `answer/ClaimWordingSpec` | -14 | |
| R-E deleted `verify/ClaimVerifierBindingSpec` | -16 | |
| R-E added `answer/ClaimDisplaySpec` | +13 | |
| R-E added `pipeline/StructuralDisplayProbeSpec` | +9 | |
| R-E rewrote `verify/ClaimVerifierSpec` and edited AnswerFx, AnswerSynthesisAgentSpec, AbstentionsSpec, QueryPipelineSpec and DecidedRulesSpec | net 0 | 533 (R-E report: 533) |
| R-F added `verify/ValueCompareSpec` | +5 | 538 (probe: 538) |

R-E's report gave 12 tests for ClaimDisplaySpec; the XML shows 13. The arithmetic only closes with 13.

## Why the suites were removed

D-05 removed model-written text from claims. The v2 schema has no text field. R-E therefore deleted the code these 40 tests exercised: `ClaimText`, `ClaimVocabulary` and `ClaimWording` (the number, ordinal, year, ID, name, title and vocabulary scanners). The tests were deleted with the code they tested. No test of surviving code was deleted.

## Where each guarded property is covered now

| Deleted tests | Property | Now covered by |
|---|---|---|
| ClaimTextSpec: integer and decimal comparison (4) | stored-value equality | ValueCompareSpec (5); ClaimVerifierSpec "a decimal metric is compared by the documented rounding rule". D-06 F1 replaces this rule. |
| ClaimTextSpec: number, ordinal, year, ID, name and title detection (5) | no unchecked number or ID in text | structural: no text exists. ClaimVerifierSpec "a fabricated researcher ID or path node is caught", "an evidence ID the model was never shown cannot be cited", "a slot the claim type does not use is refused". |
| ClaimTextSpec: "no path exists" overclaim (1) | no-path wording | ClaimVerifierSpec "a search that only ran within bounds supports 'no path within bounds', never 'no path exists'"; "a no-path claim on a found path is UNSUPPORTED". |
| ClaimWordingSpec A1 (2) | the model's identity sentence never shown | structural: no text. StructuralDisplayProbeSpec; cross-module EndToEndAdversarialSpec A1 (slot markers). |
| ClaimWordingSpec A2 (4) | limitations only from code, checked against the bundle | ClaimVerifierSpec "a limitation is a closed code and needs the evidence that backs it". **Gap:** review-report-03 m4 found WINDOW_NOT_SERVED, EVIDENCE_INCOMPLETE and CONTEXT_NOT_FACT VERIFIED without a check. The old A2 tests did check a window that is not in the bundle. This is a real regression, and it is being repaired in the D-06 round. |
| ClaimWordingSpec vocabulary and residual tests (7) | no unaccounted model words shown | structural: no model words. StructuralDisplayProbeSpec; cross-module K sweep (260 claims) and the M1-a/b probes. |
| ClaimWordingSpec CONTEXT label (1) | CONTEXT always labelled descriptive | ClaimVerifierSpec "a context claim declares nothing but evidence, and stands only as descriptive"; ClaimDisplaySpec. D-06 m2 hardens the quote. |
| ClaimVerifierBindingSpec M1 (11) | numbers bound to the right stored measure, ordinals to the right researcher | typed slots: ClaimVerifierSpec "a ranking claim must give the stored rank position of each named researcher", "a path claim must give the stored hops in order", "a coauthor claim names the stored pair, window and joint publication count", "a team-size claim uses the maximum-team group and exact counts"; cross-module E13 to E15 and the M1-a to M1-d probes. |
| ClaimVerifierBindingSpec M2 (5) | semantic text never licenses fact wording | structural: no text. ClaimVerifierSpec "a metric backed only by a vector hit is refused"; cross-module EndToEndAdversarialSpec section J. |

## Was any assertion weakened?
- **Deleted suites.** They tested code that no longer exists. Their properties are covered as mapped above, with one exception: m4, a real regression found by review-report-03 and in repair under D-06.
- **The rewritten ClaimVerifierSpec.** The orchestrator cannot prove "no weakening" from a diff, because the file was never committed and its old content was overwritten. It now holds 31 tests, one of which asserts that no text rule remains in the rules table. review-report-03 judged the controls non-vacuous, but it did not compare with the old file.
- **Follow-up.** The D-06 re-review is asked to confirm, against this mapping and the old test names above, that each surviving property's assertions are at least as strict as before.
