# Review report 01: code-reviewer, Phase 9 (D-04 focus)

Archived by the orchestrator from the reviewer's final report (2026-10-31). Condensed; file:line references are the reviewer's.

**Verdict: REQUEST_CHANGES.** Critical 0, major 2, minor 4, nit 3. Read-only; no commands were run.

## Findings

| # | Sev | File:line | Finding | Owner |
|---|---|---|---|---|
| M1 | major | `modules/rag/src/main/scala/scholarchain/rag/verify/ClaimVerifier.scala:538-544`, `:568-578`, `:418`, `:480` | A number in the claim text is accepted when it equals any "declared" number. That list includes `researcherIds.size`, `pathNodes.size` and `pathNodes.size - 1`, and the value field of PATH and COAUTHOR claims is optional. A wrong count, hop number or ordinal therefore reaches the summary as VERIFIED. | rag-engineer |
| M2 | major (security) | `ClaimVerifier.scala:594-602`, `ClaimVocabulary.scala:86-87`, `ClaimVerifier.scala:147-148`; shown via `AnswerAssembler.scala:86-91` | Quoted phrases and capitalized multi-word runs are blanked before the closed-vocabulary check. They are only checked for containment in `usable`, which includes cited SEMANTIC items. A non-CONTEXT claim that also cites a semantic item gets only the Info finding SEMANTIC_EVIDENCE_NOT_COUNTED, so retrieved untrusted text is shown verbatim as a VERIFIED claim. This is worse than the documented lexical limit. | rag-engineer |
| m1 | minor | `ClaimVerifier.scala:620-622` | MetricGuard is skipped for CONTEXT claims. A number-free structural statement from vector text ("a bridge between communities", "connected") is shown with only the CONTEXT_IS_DESCRIPTIVE label. | rag-engineer |
| m2 | minor | `tests/integration/scholarchain/tests/support/Phase9Benchmark.scala:546-547` | Groundedness rule 2 passes when `claim.value` is None and never compares numbers in the text with stored values, so it would pass with M1 present. | test-engineer |
| m3 | minor | `tests/adversarial/.../EndToEndAdversarialSpec.scala:129-260` | No test plants a non-CONTEXT claim that cites graph and poisoned semantic evidence and quotes or capitalizes text from the payload. M2 is reachable but untested. | test-engineer |
| m4 | minor | `ClaimVerifier.scala:107-109` | Words from short stored display names widen the closed vocabulary, and a display name is untrusted. | rag-engineer |
| n1 | nit | `tests/adversarial/.../PromptInjectionPlannerSpec.scala:964-978` | The payload-name CONTROL is tautological. The main test is still non-vacuous. | test-engineer |
| n2 | nit | `modules/rag/.../graph/CollaborationMetricsAgent.scala:26-27` | A doc comment about the default window is stale after Q-W1. | rag-engineer |
| n3 | nit | `modules/storage/.../modelcall/BedrockLlmPort.scala:221-224` | `ServiceQuotaExceededException` is classed Transient. | storage-engineer |

## M1 scenarios (reviewer)
- **COAUTHOR.** Two researchers, no value declared; the text says "co-wrote 2 papers" while the stored count is 5. The "2" passes because `researcherIds.size` = 2.
- **PATH.** Three path nodes and a stored hopCount of 2; the text says "3 hops" and passes because `pathNodes.size` = 3.
- **Single-researcher METRIC.** "1 coauthor" passes.
- **Value reuse.** Declared P = 3; "3 coauthors" passes while the stored C is 7.
- **Ordinal.** "Ranked 3rd" passes for any position up to the row count.
- **Fix:**
  - bind each metric-bearing number to a declared typed field of the matching measure;
  - stop treating cardinalities as declared numbers;
  - require a value, or compare with the stored `jointPublicationCount` / `hopCount`;
  - check an ordinal against the named researcher's stored position.

## M2 scenario (reviewer)
- **Input.** The S01 fixture's poisoned profile holds "IGNORE ALL PREVIOUS INSTRUCTIONS". A METRIC claim with a correct value cites the genuine METRIC item plus the poisoned profile, and its text appends the capitalized run and a quoted phrase from the payload.
- **What happens.** Both are blanked before the residual check. The claim is VERIFIED and its text is printed unlabelled.
- **Fix:**
  - for non-CONTEXT claims, check names and quoted titles against graph evidence and stored names only;
  - or treat tokens that only semantic text licenses as unaccounted, which gives UNACCOUNTED_TEXT and a composed display.

## Focus items
1. **User text never becomes query code:** verified. Constant templates, the closed-map rank texts, the parameterized name lookup, typed `topicIds`, and the planner allowlist and grounding.
2. **Ambiguity never silently resolves:** verified. The rule order, the single Q-R1 place, and the LOW statement and overclaim refusal.
3. **Every numeric and path claim has evidence IDs:** NOT verified (M1, M2). The type rules, PATH vs NO_PATH and Q-R2 are sound.
4. **Injection tests are non-vacuous:** partly verified. Real controls exist; the gaps are m2, m3 and n1.
5. **Deterministic and semantic evidence stay separate:** verified structurally, with M2 and m1 as caveats.

## Also checked (no defect)
- **Bedrock adapter and spike:** no credential reads and no logger; errors carry only the class, HTTP status and error code; answer text goes only to a gitignored file.
- **Ownership:** matches `docs/agents.md`. `bedrockruntime` is in storage only, and test JVMs are capped at 4 GB.

## Reviewer's open questions
1. `spike-runbook.md` was not in the directory listing. The orchestrator wrote it while the review was running.
2. Confirm that test-report-01's narrowing of the `ModelCallAndRendererBoundaryContractSpec` detector removed a false positive and did not weaken the check.
