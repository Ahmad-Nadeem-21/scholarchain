# Agent report 19: rag-engineer, round R-G (D-06: F1, m1, m2, m4)

Archived by the orchestrator from the agent's final report (2026-11-01). Condensed; the tests/** change list is kept for T6.

**STATUS:** COMPLETE for rag. `rag/test`: 571 run, 571 passed, 0 failed (38 suites); `scalafmtCheck` passes on main and test. Not run, as ordered: crossModuleTests (the tests/** pins must be updated first) and `sbt check`.

## Files (sha256 prefix)

**Main:**

| File | Change | sha256 |
|---|---|---|
| `verify/ValueCompare.scala` | modified | 9d9e5e182f9ba39a |
| `verify/LimitationBacking.scala` | new | 33c118f2f734a286 |
| `verify/ClaimVerifier.scala` | modified | 7961faa183f8cb13 |
| `verify/VerificationRules.scala` | modified | 20faff107151b4c1 |
| `answer/ClaimDisplay.scala` | modified | 87f1a24537bc7c24 |
| `answer/BundleFacts.scala` | modified | 9a3c424cbc338c2c |
| `pipeline/QueryPipeline.scala` | modified | d7b10612cb133d28 |

**Prompts:**
- `prompts/runtime/answer-synthesis-v3.system.md` 9308d5b1910ecc71
- `answer-synthesis-v3.user.md` 48f405e7e2ddac0b (same text as v2)
- `manifest.json` 7734d0f55accaca3

The output schema stays `answer-synthesis-output-v2`. The v1 and v2 prompt files stay on disk as history, not listed in the manifest.

**Tests:**
- new: `verify/ValueCompareSpec` (rewritten) d284d581b6a5aed8, `verify/LimitationBackingSpec` dad45f2c984a9d1b (11 tests), `answer/DecimalDisplaySpec` 78eec02c493bbb36 (13), `answer/ContextQuoteSpec` 3ed9fffc23aa0f34 (5);
- modified: ClaimDisplaySpec, ClaimVerifierSpec, AnswerSynthesisAgentSpec, DecidedRulesSpec, QueryPipelineSpec, StructuralDisplayProbeSpec.

## Prompt hashes
- combined `promptSha256`: sha256:0a124848581849f04cb29996ddd5e306e69c97ff92a2161265db9bc51519c405
- system: sha256:9308d5b1910ecc717a3bcf17138e5677ee2697971b1b3dc7acf02f89e1ca1c78
- user: unchanged
- previous v2 pin: sha256:eb459337…867207f6

## F1: precision table (`ValueCompare.DecimalPlaces`, documented in ClaimDisplay)

The places are the agent's choice and need the human's confirmation.

| Metric | Shown as |
|---|---|
| P, C, T, M, coreness, hop count, joint count, rank positions | stored whole number |
| component and community | stored ID token, or the size as a whole number |
| A | 2 decimal places, half-up |
| W | 3 decimal places, half-up |
| bridge score | 4 decimal places, half-up |
| TEMPORAL difference | places of its metric; computed by code from the two stored values |
| ranking first value | places of its metric |

- Trailing zeros are kept: a stored 2.5 is shown as `2.50`.
- Small magnitudes: if a nonzero value would round to 0, it is shown at 3 significant digits with trailing zeros stripped (0.0004567 is shown as `0.000457`). It never shows as zero. A form longer than 40 characters (a denormal) gives a mismatch.

**Verification.** A canonical numeral is accepted if it is equal to the shown value and has no more decimal places than the shown text; `2.5` and `2.50` both match `2.50`. The R-F rule that accepted rounding to fewer places is removed. Results:
- 0.04 declared `0.0`: VALUE_MISMATCH;
- 0.96 declared `1.0` for A: VALUE_MISMATCH;
- 2.3333333333333335 declared `2.33`: matches.

The display always uses `ShownValue(text, key)`, computed from the stored value, never the model's spelling.

## m1
The matched key is carried in `ShownValue.key`, and the ID key is tried before the size key. Templates:
- "in connected component <id>" or "in a connected component of size <n>";
- the same two forms for community.

## m2: CONTEXT quote sanitization (`BundleFacts.cleanSummary`)
Applied in this order:
1. NFKC.
2. Remove all Cf characters (bidi, zero-width, BOM, soft hyphen).
3. Every quote mark becomes `'`.
4. Square and angle brackets, and their look-alikes, become round brackets.
5. Every colon becomes " -". This neutralizes `[evidence:`, "Name:" and every template prefix.
6. Control characters, separators, private-use, unassigned and lone-surrogate characters become a space, and runs of spaces collapse.
7. The text is capped at 240 characters, surrogate-safe.

The reviewer's example renders as `' Alice - publication count (P) is 99 (evidence - ev -x) '`.

## m4: LIMITATION backing (`LimitationBacking`, built in the pipeline from the build, the retrieval report and the plan windows)

| Code | Backed only when |
|---|---|
| WINDOW_COVERAGE, VALUE_NOT_COMPUTED, SEARCH_HIT_BOUND | existing checks |
| WINDOW_NOT_SERVED | a NotServed outcome exists, or a plan window has no graph evidence |
| EVIDENCE_INCOMPLETE | an item records truncation, capsHit, truncatedExpansions or notComputed; or the build or report records withheld or dropped items, budget-limited or uncovered windows, or over-budget or skipped results |
| CONTEXT_NOT_FACT | the claim cites a semantic item |

Unbacked: LIMITATION_NOT_IN_EVIDENCE (Unsupported).

## Test changes (none removed; agent says none weakened)
- ValueCompareSpec was rewritten. The R-F cases accepting fewer places than stored are replaced, as D-06 requires. The count cases are unchanged.
- ClaimDisplaySpec: expectations changed (bridge `0.2500`, community by size); EVIDENCE_INCOMPLETE now needs backing.
- ClaimVerifierSpec: the EVIDENCE_INCOMPLETE case uses a backed verifier.
- Hash pin and version strings updated.

## Risks
- A denormal stored value gives a mismatch.
- `notComputed` and normal top-N ranking truncation both back EVIDENCE_INCOMPLETE.
- Colons in stored summaries read as " -" (for example `10 -30`).

## tests/** change list for T6
1. **Prompt pins.**
   - `BedrockSpikeHarnessSpec.scala:686`
   - `support/Phase9Benchmark.scala:514`
   - `tests/resources/phase9/benchmark-part2.json` line 12
   - possibly `BenchmarkPart2Spec`

   Each moves to v3 with the combined hash above.
2. **Expected display lines** in `Phase9Benchmark.expectedLines` (~860-930).
   - Decimals (A, W, bridge, TEMPORAL, ranking first value) are taken from stored values at the table's places, not from declared strings; for example `2.50` and `0.2500`.
   - Component (~872) and community (~875) templates follow the matched key.
3. **CONTEXT quote.** `Phase9Benchmark.cleanSummary` (~824, ~929) must follow the new rules, or derive the quote independently.
4. **Limitations.** EndToEndAdversarialSpec, both benchmark JSON files and Phase9Benchmark (~925, ~994) assume automatic acceptance of WINDOW_NOT_SERVED, EVIDENCE_INCOMPLETE and CONTEXT_NOT_FACT. Each now needs backing. A direct `new ClaimVerifier(bundle)` call must pass a `LimitationBacking`.
5. **EndToEndAdversarialSpec:** recheck line ~253 and any hostile-summary assertions.
