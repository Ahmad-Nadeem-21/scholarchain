# Review report 04: code-reviewer, D-06 scoped re-review (F1, m2, m4, test-count mapping)

Archived by the orchestrator from the reviewer's final report (2026-11-01). Condensed; file:line references are the reviewer's. Read-only; no commands were run.

**Verdict: APPROVE.** Critical 0, major 0, minor 4, nit 3.

## Status
- **F1: closed.**
  - The display reads only `ClaimVerdict.shown`. That value is set in three places, each a code-formatted stored value: `ClaimVerifier.scala:332` (metrics), `:381` (ranking first value) and `:433` (the TEMPORAL difference, computed by code).
  - The model's `c.value` is never read in `answer/`.
  - A nonzero value never displays or verifies as zero (`ValueCompare.formatDecimal:84-92`, `decimalShown:114-120`).
  - The rule is "equal to the stored value at that precision". An exact copy of a long double therefore gives VALUE_MISMATCH, which matches the wording of D-06.
- **m2: closed as D-06 specified it.** Cf characters are stripped, quotes normalized, `[`, `<` and `:` neutralized (with full-width forms folded by NFKC), every newline equivalent flattened, and the cut is surrogate-safe. A quote cannot leave its labelled line. The residual is finding 1.
- **m4: closed.** No code is accepted automatically (`ClaimVerifier.scala:612-638`). `LimitationBacking.of` (`QueryPipeline.scala:390-394`) uses only build and report data and the typed plan windows. The residual is finding 3.
- **Test-count mapping: holds, no gap.** Each deleted property, checked against the old test names in the surviving XML reports, is covered at least as strictly. The m4 regression is repaired. No weakened assertion was found in ClaimVerifierSpec, ValueCompareSpec, T6 rule 4(c), rule 3 or the K tests.
- **Non-vacuity:** each new probe fails when its defence is removed. The one exception is the NFKC step at rag unit level (nit 6), which the cross-module tests do catch.

## Findings (all non-blocking under D-01)

| # | Sev | File:line | Finding | Owner |
|---|---|---|---|---|
| 1 | minor, security-adjacent | `BundleFacts.scala:77-98, 144-163` | Look-alike characters with no NFKC folding pass `cleanSummary`: colons U+A789, U+2236, U+02D0; brackets U+3010/3011, U+27E6/7, U+3014/5, U+300A/B; quote marks U+301D-301F, U+2033, U+02BA, U+3003. Combining marks are not limited. A summary can visually fake a closed quote, a fact line or an evidence tag inside the one labelled line. It cannot break the line, reach the prompt, audit or session, or drop the label. Fix: an allow-list instead of deny-lists. The human may reclassify the severity. | rag-engineer |
| 1b | minor | `Phase9Benchmark.scala:921-954` | The oracle's `cleanSummary` copies production's character sets, so it shares gaps such as finding 1. Fix: add an independent property check. | test-engineer |
| 2 | minor | `BundleFacts.scala:145` | NFKC rewrites digits in quotes ("10⁴" becomes "104", "①" becomes "1"). This affects fidelity only, since the quote is labelled "not evidence". | rag-engineer |
| 3 | minor | `LimitationBacking.scala:84,106`; `graph/Results.scala:201`; `evidence/EvidenceBuilderAgent.scala:366` | EVIDENCE_INCOMPLETE is backed by routine top-N truncation and by summary cuts. The resulting statement is untrue but conservative. | rag-engineer |
| 4 | nit | `answer-synthesis-v3.system.md:17,27`; `ValueCompare.scala:85` | The prompt says "half-up", but the code rounds ties away from zero, which matters for negative ties. | rag-engineer |
| 5 | minor | `Phase9Benchmark.scala:1285-1290,1296` | Rule 2b leaves WINDOW_NOT_SERVED unchecked in the sweeps (no asked windows are passed), and it does not model NotServed-outcome backing. | test-engineer |
| 6 | nit | `ContextQuoteSpec.scala:94,99` | The rag unit checks are ASCII-only, so removing NFKC would not fail them. | rag-engineer |
| 7 | nit | `ClaimVerifierSpec.scala:425,214` | Two loose assertions. | rag-engineer |

## Unverified questions
- **Q1.** An exact copy of a long double is a Conflict-severity VALUE_MISMATCH, so the overall answer becomes CONFLICTING. The human should confirm the severity, or decide to accept the exact stored text as well.
- **Q2.** `uncoveredPlanWindows` reads the shown view only. A window covered only by a system-stated operation might back WINDOW_NOT_SERVED. Not traced.
- **Q3 (backlog).** `rankingCheck` uses row order rather than stored positions, which matters for ties.
- **Q4 (human).**
  - Bridge is not covered by TEMPORAL.
  - The precision table (A 2, W 3, bridge 4) needs confirmation.
