# Agent report 10: rag-engineer, repair R-A (defect A1/A2, model free text in the summary)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed.

**STATUS:** COMPLETE for rag gates; the full `sbt check` is the human's gate.

## Design (hybrid)
1. **IDENTITY.** The model's sentence is never displayed. The display is composed by code: "Identity evidence is stored for researcher <ids> (wording not shown)." The verdict is also residual-checked, so an injected sentence becomes PARTIALLY_SUPPORTED with `UNACCOUNTED_TEXT`.
2. **LIMITATION.**
   - A declared window must be one the graph evidence covers; otherwise the claim is UNSUPPORTED with `LIMITATION_WINDOW_NOT_IN_EVIDENCE`.
   - The summary never shows model wording. It shows only "Limitation: the evidence covers the window Y1-Y2." Limitations without a window are withheld and counted.
   - A LIMITATION that cites evidence is shown only in the composed form. This closes a further hole.
3. **All other types except CONTEXT.**
   - After the checked tokens are removed (IDs, year ranges, quoted titles, candidate names, numbers, ordinals), every remaining word must be in a closed vocabulary (`ClaimVocabulary`). The vocabulary has no comparatives, superlatives, negations, modals or imperatives.
   - Per-type extras: TEAM_SIZE "largest", PATH "shortest", NO_PATH "no", "not", "exists", "found".
   - A single name token comes only from a stored display name of at most 5 letter-only words.
   - A leftover word gives `UNACCOUNTED_TEXT` (PARTIALLY_SUPPORTED, labelled). The claim is then shown as a code-composed sentence from its typed fields, built only from safe-shaped tokens.
- **Why not compose every claim:** T2's groundedness rule 4 expects a VERIFIED claim's model text to appear verbatim in the summary.

## Claim-type review

| Type | Before | Now |
|---|---|---|
| METRIC, TEAM_SIZE, BRIDGE, KCORE, COMPONENT, COMMUNITY, RANKING, TEMPORAL, PATH, NO_PATH_*, COAUTHOR | An extra clause after true fields passed | `UNACCOUNTED_TEXT` and a composed display |
| IDENTITY | Verified and shown | Composed; not VERIFIED if words are unaccounted |
| LIMITATION (evidence-free) | "Limitation: <model text>" | Code-defined window sentence only |
| LIMITATION (with evidence) | Model text shown | Composed only |
| CONTEXT | Model wording shown | **Known limit:** always PARTIALLY_SUPPORTED and labelled, semantic evidence only, no numbers. An injected sentence can still appear there, labelled. |

## Known limits
- The residual check is lexical: a misleading sentence made only of allowed words passes.
- LIMITATION verdicts are not residual-checked. Their wording is never shown, but `claim.text` in the verdict can hold attacker text.
- CONTEXT, as above.
- Possible over-downgrading of natural real-model sentences to PARTIALLY_SUPPORTED. The vocabulary is tuned to test phrasing; 9e will show the real rate.

## Files (sha256)
- created `modules/rag/src/main/scala/scholarchain/rag/verify/ClaimVocabulary.scala` bf2c448f059247658aee6e7545928608997321a6bededa7f147b95228a34f09e
- created `modules/rag/src/main/scala/scholarchain/rag/answer/ClaimWording.scala` d308c897351f5903c91c9ab5b9f27908a37082576c474ff69bccd67fd0bfa4ae
- modified `verify/ClaimText.scala` b190db85ca0fe1ed288f78a162d3eab66cd4040fc5f5fed84ba0246622ef5f2c
- modified `verify/ClaimVerifier.scala` d0bb3b10ebab67069ce5503fa6a8a9220d903e01358c8d1a95d5279e7e572467
- modified `verify/VerificationRules.scala` 13b081b6e66460d8c28d3aa38aeecce32d82aa8555532153b00f008395a42dca
- modified `answer/AnswerAssembler.scala` 066620880c15d3765de28a1dbae7fa0eb18dca0d2819a5bb8e9ad6aa07ee7fd5
- created test `answer/ClaimWordingSpec.scala` 499bb8bba910d114237c08dfd2f32a422f5c0085d0320899eb7e48c6d5ab993c (14 tests)
- modified test `pipeline/QueryPipelineSpec.scala` 938c66e03f650fb74179abc7ec0490c969723c3bed709da441aed8f26d5d5462. Line 112 asserted the old model-text limitation; it now asserts the code-defined sentence.
- Prompts, manifest and schemas are unchanged, so T2's fixtures are unaffected.

## Results
- `rag/test`: 504 passed, 0 failed. `rag/scalafmtCheck` and `rag/Test/scalafmtCheck` pass.
- `EndToEndAdversarialSpec`: 40/40, so A1 and A2 pass.
- `BenchmarkPart2Spec` plus `GroundednessSpec`: 82/82.
- No full crossModuleTests run.

## Note for test-engineer
Groundedness rule 4 (`Phase9Benchmark.scala` ~line 642) should be relaxed for IDENTITY and LIMITATION, which are shown composed. Vocabulary-boundary cases are worth adding.
