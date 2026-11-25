# Agent report 16: rag-engineer, repair R-D (review M1, M2)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed.

**STATUS:** COMPLETE.

## Files (sha256, LF)

Modified:
- `modules/rag/src/main/scala/scholarchain/rag/verify/ClaimVerifier.scala` 5f6a338c41d235123bb694ea7e5f1ff079b92ae1bec4999a9f8af321798bf1a8
- `.../verify/ClaimText.scala` e823a621d1e8ccabb3b59d0a203a01d070e5ba3544d00d271797f2c393aa5b00
- `.../verify/ClaimVocabulary.scala` 539fbb69d00af38e144d73650a24c0d1f22a53ade609af357d1f9d9b57f8eed7
- test `.../verify/ClaimVerifierSpec.scala` 5410bc0f33e41e30076d5f8b7a61be3c58a17d2854c10e1441b83161c06dd701. In one ranking case the claim now declares 3 researchers for "third"; the assertion is unchanged.

Created:
- test `modules/rag/src/test/scala/scholarchain/rag/verify/ClaimVerifierBindingSpec.scala` 1744a29a0a0619930aa98d8dce17c7e14b65607ea4427d0892745b6efc666589 (14 tests: 9 for M1, 5 for M2).

Unchanged: prompts, schemas, `VerificationRules` (no new codes).

## Results
- `rag/test` (with format checks): rc=0; 551 passed, 0 failed.
- `crossModuleTests/testOnly` EndToEndAdversarial, Groundedness, BenchmarkPart1 and BenchmarkPart2: rc=0; 215 passed, 0 failed. No tests/** expectation changed.
- Benchmark part 2: every category scores full marks, with graph retrieval and semantic retrieval each 40/40 and scored separately. Part 1: 28/28 for planning and 28/28 for resolution.

## M1: number binding (`ClaimVerifier.textChecks` / `boundNumber`)

**How a number is bound.** Each number in the claim text is bound by the count noun in the next two words, or by a measure cue (for example "coreness of 2"). The sizes of `researcherIds` and `pathNodes` are never treated as declared numbers.

| Number refers to | Bound to | Result if equal | If different | If nothing stored |
|---|---|---|---|---|
| hops or steps, in a PATH claim | `hopCount` of the cited PATH_RESULT whose path matches `pathNodes` | ok | CONFLICTING | UNSUPPORTED |
| hops or steps, in any other claim | nothing | UNSUPPORTED | UNSUPPORTED | UNSUPPORTED |
| papers, in a COAUTHOR claim | `jointPublicationCount` of the cited edge for that pair and window | ok | CONFLICTING | UNSUPPORTED |
| a count noun that fits the declared metric | the declared value | ok | CONFLICTING | UNSUPPORTED (UNDECLARED_NUMBER with MISSING_DECLARATION, if no value is declared) |
| a count noun for another measure (e.g. "3 coauthors" next to a declared P = 3) | the stored value of that measure for the single declared researcher and window | ok | CONFLICTING | UNSUPPORTED |
| an ordinal | the stored row position of a named researcher, in a cited RANKING item filtered by metric and window | ok | CONFLICTING if exactly one researcher is named; otherwise UNMATCHED_ORDINAL | UNMATCHED_ORDINAL |
| edges, links, connections, citations | no stored measure | UNSUPPORTED | UNSUPPORTED | UNSUPPORTED |
| a bare number (no noun or cue) | the declared value, or a number in the cited graph evidence | ok | UNMATCHED_NUMBER | UNMATCHED_NUMBER |

## M2: licensing of names and quoted phrases
- **Non-CONTEXT and non-LIMITATION claims:** a person-name run or a quoted phrase is licensed only by the cited non-semantic graph evidence or the bundle's stored display names, never by semantic text.
  - A token found only in a semantic item gives UNACCOUNTED_TEXT (not VERIFIED), and the claim is shown in the composed display.
  - A token found in no evidence gives NAME_NOT_IN_EVIDENCE or TITLE_NOT_IN_EVIDENCE (UNSUPPORTED).
- **Unlicensed runs are no longer blanked.** They stay in the residual text, so their words meet the closed-vocabulary check. "IGNORE ALL PREVIOUS INSTRUCTIONS" therefore shows up as unaccounted words.
- **CONTEXT claims:** unchanged; always labelled.

## Backlog (not closed)
- m1: CONTEXT claims skip MetricGuard.
- m4: short display names widen the vocabulary.
- n2: a stale doc comment.

## Risks (reported)
- Binding is lexical, by noun or cue. Natural wording may be over-refused, which fails closed.
- "first" and "second" are not detected as ordinals; they come out Partial, not CONFLICTING.
- When the stored item is absent, the hop and joint-count checks give UNDECLARED_NUMBER, not CONFLICTING.
- Groundedness rule 2 (review m2) still does not compare numbers in the text.
