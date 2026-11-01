# Agent report 17: rag-engineer, step R-E (structural claim display, D-05)

Archived by the orchestrator from the agent's final report (2026-11-01). Condensed. The tests/** change list is kept in full for T5.

**STATUS:** COMPLETE for rag. `rag/test`: 533 passed, 0 failed. `rag/scalafmtCheck` and `rag/Test/scalafmtCheck` pass. Not run: crossModuleTests (T5 must update fixtures first) and `sbt check`.

## Files (sha256 prefix)
- **Created:**
  - `prompts/runtime/answer-synthesis-v2.system.md` 6bc996630f14f4e9
  - `prompts/runtime/answer-synthesis-v2.user.md` 48f405e7e2ddac0b
  - `prompts/schemas/answer-synthesis-output-v2.schema.json` 36b5635a853305fb
  - rag `answer/BundleFacts.scala` eb5f630a6e589351
  - rag `answer/ClaimDisplay.scala` de0ef60c23a228cf
  - tests `answer/ClaimDisplaySpec.scala` a5ae1b82f7e71de2 (12)
  - tests `pipeline/StructuralDisplayProbeSpec.scala` 0b8ad74c7a43416d (9)
- **Modified:**
  - `prompts/runtime/manifest.json` d8488ad546aec32b (v2 only; v1 files kept on disk as history)
  - `SynthesisOutput` 7d1377775219ec7c
  - `AnswerAssembler` aa4377b88e94e88d
  - `AnswerSynthesisAgent` 8f72f0362a5c8367
  - `Abstentions` 6b244813d5c4e04b
  - `ClaimVerifier` 1cd01855163e9292
  - `VerificationRules` 7827b89bd2311522
  - `QueryPipeline` 9736140779707144
  - rag tests: AnswerFx, AnswerSynthesisAgentSpec, AbstentionsSpec, QueryPipelineSpec, ClaimVerifierSpec (rewritten), DecidedRulesSpec
- **Deleted:**
  - main: `verify/ClaimText.scala`, `verify/ClaimVocabulary.scala`, `answer/ClaimWording.scala`
  - test: `ClaimTextSpec`, `ClaimVerifierBindingSpec`, `ClaimWordingSpec`

## Design
- **v2 schema** (`answer-synthesis-output-v2`):
  - `promptSha256` sha256:eb459337836a333270b1ec5956be63f6b11f453e10bfb2a004cb7d12867207f6.
  - The schema is closed and has no free-text field: no text, sentence, narrative, summary or reasoning. `create` refuses any free-text-like property or unbounded string.
  - Claim slots: claimType, evidenceIds, metric (single enum), metricVersion, value, window, baseWindow, researcherIds, pathNodes, rankPositions, hopCount, jointCount, shortest, limitationCode (closed enum), identityStance (CERTAIN or LOW_CONFIDENCE).
  - All string slots must match `^[A-Za-z0-9:_.\-]+$` and have a maxLength.
  - Each claim type has a fixed slot set (`ClaimVerifier.SlotsOf`).
- **Verification** works on typed slots.
  - Text rules removed (11): UNDECLARED_NUMBER, UNMATCHED_NUMBER, UNMATCHED_ORDINAL, TEXT_NUMBER_CONTRADICTS_DECLARATION, YEAR_NOT_IN_EVIDENCE, WINDOW_MISMATCH_IN_TEXT, ID_NOT_IN_EVIDENCE, NAME_NOT_IN_EVIDENCE, TITLE_NOT_IN_EVIDENCE, UNACCOUNTED_TEXT, NO_PATH_OVERCLAIM.
  - Rules added: RANK_POSITION_MISMATCH, HOP_COUNT_MISMATCH, JOINT_COUNT_MISMATCH, LIMITATION_NOT_IN_EVIDENCE.
  - Per type:
    - RANKING: positions are strictly increasing and equal the stored position of each researcher.
    - PATH: hopCount and window are required; `shortest` must agree with shortestGuaranteed.
    - COAUTHOR: jointCount is required.
    - TEMPORAL: window and baseWindow must be the later and earlier stored windows.
    - LIMITATION: the code is checked against the evidence.
    - IDENTITY: identityStance is required.
- **Display** is composed by code (`ClaimDisplay`), with one template per claim type and the evidence IDs appended.
  - Names come from stored display names only, and only when the name has a plain personal-name shape; otherwise the ID is shown.
  - Metric labels state the distinctions: breadth for C, intensity for W and T, team size for A and M.
  - By status:
    - VERIFIED: stated plainly.
    - PARTIALLY_SUPPORTED: stated with a label.
    - UNSUPPORTED or CONFLICTING: not stated. The answer instead shows "Withheld, not stated as fact: claim N (TYPE) is STATUS (rules: CODES)."
  - Templates also render the Uncertainty, Missing evidence and distinction notes. System statements (abstentions, Q-R1, Q-W1, no-path) are unchanged.
- **Free text:** dropped entirely. The only model "wording" left is the closed `limitationCode` enum, which maps to fixed phrases.
- **CONTEXT:** carries no model words and no slots except evidenceIds, and is always PARTIALLY_SUPPORTED. The display shows the cited item's stored summary, quoted and labelled as retrieved text that is not a fact, cleaned and capped at 240 characters.
- **Lexical checks:** removed from the claim path. MetricGuard is kept as a metric-class check.
- **Probes** (assert on the final displayed answer):
  - free text in every slot is rejected by the schema;
  - a SNEAK-MARKER token placed in every string slot of every claim type never appears in the answer;
  - M1-a: number words in slots are withheld or weakened;
  - M1-b and M1-c: the metric is a single enum and the label comes from code;
  - M1-d: swapped ranks give CONFLICTING (RANK_POSITION_MISMATCH or RANK_ORDER_MISMATCH) and are not displayed;
  - hostile CONTEXT text appears only quoted and labelled.

## Risks
- v2 has not been tested against a real model (9e). Real IDs must fit the slot pattern.
- v2 output is larger, with more output tokens.
- IDENTITY_LOW_CONFIDENCE applies to IDENTITY claims only. The system statement always states the confidence.
- API changes: `AnswerAssembler.assemble(..., facts: BundleFacts)` and the `SynthClaim` constructor, so tests/** callers break until T5.

## tests/** change list for T5 (line numbers approximate)
1. **`tests/resources/phase9/benchmark-part2.json`:**
   - L11-13: pin the v2 prompt id, version and hash.
   - Every scripted claim (L139-2216) becomes a typed v2 record with no text.
   - Expected summaries with old composed wording (L253, L1159, and the old IDENTITY_LOW_CONFIDENCE label) become the new templates.
   - Removed codes UNDECLARED_NUMBER (L2117) and NO_PATH_OVERCLAIM (L1949) are replaced by the new codes.
   - Add rank-position, hop-count and joint-count cases.
2. **`BenchmarkPart2Spec`:** L49-50 hash pin; L72-77 expected-rule list; L298 a v1-shaped claim.
3. **`support/Phase9Pipeline.scala`:** L211-224 and L309-322 build v1 replies (text, v1 schemaVersion, the old shape).
4. **`support/Phase9Benchmark.scala`:**
   - L493: prompt version.
   - L577-600: `yearsOf` and `numberTokens` scan `SynthClaim.text`, which no longer exists.
   - L805-870: the composed-display model must become the `ClaimDisplay` templates and withheld lines.
   - Add the Uncertainty, Missing evidence, Note and Withheld fragments.
5. **`GroundednessSpec`:**
   - L354-430: replace rule 4 with "every displayed line of a model claim is a template line over verified slots".
   - Re-derive rule 2 on the typed slots.
6. **`BedrockSpikeHarnessSpec` and `support/BedrockSpike.scala`:**
   - Scripted replies at L45-49 use v1 and text.
   - L118 and BedrockSpike L386: the schema is now v2.
   - The report must use the typed fields. The v2 system text is about 40% longer, which affects budget measurements.
7. **`EndToEndAdversarialSpec`:**
   - L62: reply builder.
   - L313: re-express A2 as a sneaked-token absence probe.
   - L686: v1 schemaVersion.
   - L1005: withheld lines.
   - L1060-1131: `SynthClaim(...)` constructors, including `pZero`.
   - L1440-1451: UNACCOUNTED_TEXT is no longer produced.
   - Re-point the M1-a to M1-d probes and the section J probes at the displayed answer.
8. **`ModelCallAndRendererBoundaryContractSpec`:** no v1 references found.
