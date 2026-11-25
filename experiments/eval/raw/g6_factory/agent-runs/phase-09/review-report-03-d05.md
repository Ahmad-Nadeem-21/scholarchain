# Review report 03: code-reviewer, D-05 focused re-review

Archived by the orchestrator from the reviewer's final report (2026-11-01). Condensed; file:line references are the reviewer's. The reviewer ran no commands.

**Verdict:** REQUEST_CHANGES. Critical 0, major 1, minor 6, nit 1.
- M1-a to M1-d are closed.
- D-05 items 1 to 6 are met.
- F1 blocks.

## Findings

| # | Sev | File:line | Finding | Owner |
|---|---|---|---|---|
| F1 | major | `ClaimDisplay.scala:106,114,124,130,132,144`; `ValueCompare.scala:62-72`; `GraphEvidence.scala:48`; `answer-synthesis-v2.system.md:17` | The displayed decimal is the model's own rounding. (a) A stored bridge score of 0.04 declared as "0.0" is VERIFIED and displayed as 0.0. The same collapse happens for TEMPORAL differences, and 0.96 becomes "1.0". (b) A, W and bridge are stored with `Double.toString` (for example 2.3333333333333335, 16 places). An exact copy, which the prompt asks for ("Do not round"), exceeds `MaxDecimals` 6, so a correct claim is CONFLICTING and withheld. (c) Test rule 2 accepts rounding while rule 4(c) would flag it, and no fixture covers either. **Fix:** code renders the stored value at one documented precision from config. The model's value is only an agreement check: either the exact stored token, or a rounding that does not turn a nonzero value into zero. Align the prompt. | rag-engineer |
| m1 | minor | `ClaimDisplay.scala:125-128`; `ClaimVerifier.scala:151-152` | A COMPONENT or COMMUNITY size is displayed as if it were an identifier. The template should depend on which key matched. | rag-engineer |
| m2 | minor (security-adjacent) | `BundleFacts.scala:77-83`; `ClaimDisplay.scala:176` | In a CONTEXT quote, typographic quotes, bidi and zero-width characters, a fake `[evidence: ...]` and delimiter text pass through, so a quote can visually mimic a fact line. | rag-engineer |
| m3 | minor | `BundleFacts.scala:68-69`; `Abstentions.scala:180` | The display-name filter is too loose: up to 80 characters is allowed, and `candidateLine` does no shape check. DBLP names with a digit suffix fall back to the ID. | rag-engineer |
| m4 | minor | `ClaimVerifier.scala:549-559` | The LIMITATION codes WINDOW_NOT_SERVED, EVIDENCE_INCOMPLETE and CONTEXT_NOT_FACT are VERIFIED with no check. | rag-engineer |
| m5 | minor | `ClaimDisplay.scala:93-95,104`; `ClaimVerifier.scala:119,131` | A semantic item ID is listed as evidence on VERIFIED metric lines. | rag-engineer |
| m6 | minor | `Phase9Benchmark.scala:836-932,554-558,950-958` | `expectedLines` re-implements `ClaimDisplay`, so a template defect would be shared. There are no decimal fixtures. | test-engineer |
| n1 | nit | `MetricGuard.scala:138-148,185-236`; `ClaimVerifier.scala:578-581` | `MetricClaimDetector` is dead in the claim path; its documentation is stale and `enforce` is unused. | rag-engineer |

## M1 status
- **M1-a: closed.** A number word gives VALUE_MISMATCH, and an ID slot must match the bundle exactly.
- **M1-b: closed.** The metric is a single enum, and its label comes from code.
- **M1-c: closed** for P/C/T/A/M/W. The residue is m1.
- **M1-d: closed.** Ranks must be strictly increasing and equal each researcher's stored position.

## D-05 items
1. Typed records only: met.
2. Code-composed display: met.
3. No model free text: met by construction. The model's decimal spelling (F1) is the one exception.
4. Templates for uncertainty, missing evidence and the distinctions: met, with m1.
5. No sneaked number or ID reaches the display: met.
6. No scanning guard as the primary control: met.

The R-F rounding rule is judged not compatible with the intent of D-05.

## Also verified
- Withheld lines show only the claim number, type, status and rule codes.
- System statements and failure text contain no model text.
- The lexical code has no remaining callers.
- Q-R1, Q-R2, Q-W1, type fit and M2 still hold.
- The test controls are non-vacuous.

## Unverified
- `rankingCheck` uses row order, while the stored rows carry a `position` field. It is not checked whether ties, or two ranking items for the same metric and window, make them diverge.
