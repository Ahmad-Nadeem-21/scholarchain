# Agent report 20: rag-engineer, work order rag-r2 (Phase 15, change set 1 repair: review M2, minors 9 and 10, full prompt/schema audit)

The orchestrator archived this final report from the subagent hand-back (lightly condensed; every change, hash and routing pin is kept).

Results label (M5): FIXTURE; no AWS call; no sbt check or clean; no git writes in this order.

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: human (gate 1) plus the routed re-pins.

## Summary
answer-synthesis-v5 and answer-synthesis-output-v3 edited in place (unreleased; no version numbers changed; manifest hashes updated). The v3 claim arrays are now exactly one per claim type (16 arrays, was 9). Final `sbt -batch "rag/test"`: exit=0; Total 729; Suites completed 53, aborted 0; succeeded 729, failed 0, canceled 0, ignored 0, pending 0 (first run of this order: 2 failures in tests with a hardcoded tiny synthesis budget, fixed).

## Files modified
prompts/schemas/answer-synthesis-output-v3.schema.json; prompts/runtime/answer-synthesis-v5.system.md; prompts/runtime/manifest.json; modules/rag/src/main/scala/scholarchain/rag/answer/SynthesisOutput.scala; AnswerSynthesisAgent.scala; tests: answer/AnswerFx.scala, answer/AnswerSynthesisAgentSpec.scala, answer/SynthesisOutputDecodeSpec.scala (rewritten), prompt/StructuredOutputsSpec.scala, verify/ClaimVerifierSpec.scala. answer-synthesis-v5.user.md and query-planner-v4 files unchanged.

## Changes
1. M2: temporalClaims has no metricVersion in schema or prompt; verifier unchanged (SlotsOf(Temporal) has none; TEMPORAL compares no version). Tests: schema refuses temporal + metricVersion; ClaimVerifierSpec "rag-r2 M2": without -> VERIFIED, with -> UNSUPPORTED DECLARATION_INCONSISTENT.
2. Minor 9 (limitations): `windowCoverageClaims` (window required, evidenceIds optional, implies WINDOW_COVERAGE); `limitationClaims` has the five other codes, optional evidenceIds, window refused; matches ClaimVerifier.limitationChecks; prompt states the rule exactly.
3. Minor 9 (full audit, each fix tested in SynthesisOutputDecodeSpec): closed metric enums per array (metricClaims and temporalClaims the six stored metrics P, C, T, A, M, W; teamSizeClaims A or M; rankingClaims the six plus BRIDGE and K_CORE; SHORTEST_PATH, COMMUNITY, CONNECTED_COMPONENT in no metric enum); componentClaims, communityClaims, bridgeClaims, kcoreClaims write no metric (implied); coauthorClaims.researcherIds exactly 2 distinct; pathClaims.pathNodes >= 2; the two no-path arrays exactly 2 distinct; rankingClaims.researcherIds >= 1 distinct; evidenceIds >= 1 for every non-limitation type (verifier NO_EVIDENCE_CITED); no `claimType` field anywhere (AnswerSynthesisAgent.create refuses a schema with one); split arrays for NO_PATH_WITHIN_BOUNDS / NO_PATH_EXISTS, TEAM_SIZE, COMPONENT, COMMUNITY, BRIDGE, KCORE. Two schema-vs-verifier consistency tests: with every field filled no array carries a slot outside ClaimVerifier.SlotsOf; with only required fields every slot in the verifier's `missing(...)` lists is filled (required-slot table pinned from the verifier). Not expressible without conditionals (stay dynamic verifier checks): rankPositions count = researcherIds count; evidence, value and window correctness.
4. Minor 10: caps aligned with the planner (researcherNames 16, 8 windows): identityClaims 16; rankingClaims 8; temporalClaims 32; pathClaims 16; bridgeClaims and kcoreClaims 32; metricClaims 64; coauthorClaims 64. Test asserts identity >= 16, ranking >= 8, temporal/path/bridge/kcore >= 16. Output-token ceiling still applies (TRUNCATED rejected).

Decode: `SynthesisOutput.Kinds` lists one Kind(array, claimType, impliedMetric, impliedLimitation) per array; ClaimArrays derives from it; decode order = Kinds order; SynthClaim and ClaimVerifier unchanged. `AnswerSynthesisAgent.claimTypeProblems` refuses missing/extra arrays or a claimType field. Compact API schema is 7,677 characters; two tests with a 6,500-character budget raised to 8,000 in AnswerSynthesisAgentSpec.

## New hashes
answer-synthesis-v5: sha256:6d16c3f0d0e17d9139833c0a2888407521a1f2c1829d987bb14fdaed19aee977 (was sha256:f03cc44751d62a823a6c66ab7a7d87e9b728d2a4d475ec7d9d9dc0ffd016d4db); system sha256:7f12ba73580104ef5e536895a4cba259ea725713ea0d850f2c5e374abc93bdcd; user sha256:716d404d63a30e7ceda6a0d580538d06703d8c0ccb0570fa2aff22df5923da0c (unchanged); schema sha256:2cb6791efe9d958cd270b2c2d23f3c5b04f2d4ba42d59ff7c0e20c67b763050a. query-planner-v4 unchanged: sha256:a9ad2cd3bd5caeccbef850a5403daad99515c422852c7abd770a5064afecc592.

## Pins outside rag's tree
- Hash: tests/resources/phase9/benchmark-part2.json:13; tests/integration/.../ForcedToolPipelineSpec.scala:46; BenchmarkPart2Spec.scala:50 (planner hash pins unchanged). No services example carries promptSha256.
- Reply shape (test-engineer): support/Phase9Pipeline.scala (~312-331, ~375-394: noPathClaims, claimType in metricClaims, limitation window); adversarial PlannerSynthesisV2V3ContractSpec.scala (~210-237, ~299-319); SynthesisReplyAdversarialSpec.scala (55 mentions); EndToEndAdversarialSpec.scala (14); DisplayPrecisionAdversarialSpec.scala:414 (caps temporalClaims 8 -> 32, metricClaims 24 -> 64); support/ServicesRig.scala (~383-418: metricClaims builder with claimType; component/community/bridge/kcore to their own arrays without metric); integration BedrockSpikeHarnessSpec.scala (~765 limitationClaims) and support/BedrockSpike.scala; GroundednessSpec.scala:220 (claim-order comment); benchmark-part2.json scripted synthesis replies.
- service-engineer: modules/services/src/test/scala/scholarchain/services/TestKit.scala (~555) if it writes claimType in metric claims or uses noPathClaims.
- documentation-engineer: docs/integration-contract.md:228 as before.

## Risks
16 claim arrays: no live evidence yet that Nova handles a schema this size (each array small, nothing nullable). Readers of rag-r1: `noPathClaims` and `claimType` fields no longer exist.
