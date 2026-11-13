# Agent report 23: rag-engineer, work order rag-r3 (Phase 15, change set 1 repair: temporal BRIDGE per D-02)

The orchestrator archived this final report from the subagent hand-back (lightly condensed).

Results label (M5): FIXTURE; no REAL-DATA run; no AWS call; no sbt check, no git writes.

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: human (gate 1); follow-up re-pins belong to test-engineer.

## Files
Created: modules/rag/src/test/scala/scholarchain/rag/pipeline/TemporalBridgeSpec.scala (12 tests).
Modified: modules/rag/src/main/scala/scholarchain/rag/verify/ClaimVerifier.scala (temporalCheck accepts CM.Bridge and CM.KCore; nothing else); modules/rag/src/main/scala/scholarchain/rag/graph/CollaborationMetricsAgent.scala (new `structureDifferences`: bridgeScore and coreness DerivedDifference entries); prompts/schemas/answer-synthesis-output-v3.schema.json (temporalClaims.metric enum + "BRIDGE", "K_CORE"; in place, unreleased); prompts/runtime/answer-synthesis-v5.system.md (temporal line: the six metricClaims metrics, or BRIDGE or K_CORE; "who became a bridge" = one temporal BRIDGE claim per researcher citing the two Structure METRIC items, difference at 4 places; in place); prompts/runtime/manifest.json (system, schema, promptSha256 re-pinned; user unchanged); tests AnswerSynthesisAgentSpec (hash pin), SynthesisOutputDecodeSpec (schema-vs-verifier table: temporalClaims accepts BRIDGE, K_CORE, still refuses CONNECTED_COMPONENT, COMMUNITY, SHORTEST_PATH), CollaborationMetricsAgentSpec (distinct-measure count 8; +2 tests: differences computed, NULL not differenced).

## Commands (output seen by the agent)
sha256sum over v5 system, v5 user and v3 schema (LF), combined hash (user hash reproduced the existing manifest value). `sbt -batch -Dsbt.server.forcestart=true "rag/test"`: success; Total 743; Suites completed 54, aborted 0; succeeded 743, failed 0, canceled 0, ignored 0, pending 0 (TemporalBridgeSpec 12).

## Test results (FIXTURE)
Temporal BRIDGE 0.25 -> 0.7125 declared "0.4625": VERIFIED (DERIVED_DIFFERENCE, shown 0.4625); "0.46" CONFLICTING; falling "-0.4625" VERIFIED in the reverse case; wrong differences ("0.5", "0.4626", "0", "0.7125", "-0.4625") CONFLICTING VALUE_MISMATCH, nothing shown; one window or collaboration items instead of Structure items: TEMPORAL_NEEDS_TWO_WINDOWS; bridge NULL in one window: not VERIFIED, TEMPORAL_NEEDS_TWO_WINDOWS; window swap: CONFLICTING WINDOW_MISMATCH only; missing baseWindow: MISSING_DECLARATION; other researcher's id: not VERIFIED; metricVersion on temporal: DECLARATION_INCONSISTENT; K_CORE difference 2 VERIFIED, "3", "2.0", "-2", "5" CONFLICTING; CONNECTED_COMPONENT, COMMUNITY, SHORTEST_PATH as temporal metric: DECLARATION_INCONSISTENT. Pipeline test (scripted LlmPort, "who became a bridge"): Answered, claim VERIFIED, summary "bridge score changed by 0.4625 from window 2015-2019 to window 2020-2024 (later minus earlier; derived from two stored values)" with both evidence IDs and the bridge-group note; wrong value "0.9" CONFLICTING, number not shown, VALUE_MISMATCH. Schema: BRIDGE and K_CORE valid in temporalClaims; maxItems 32 and no metricVersion unchanged.

## New hashes
v5 system sha256:11264f44729f7ac02a19662b8f329c24548b51e7915687b3f4e68258ffbbd914 (was 7f12ba73...); v5 user unchanged sha256:716d404d63a30e7ceda6a0d580538d06703d8c0ccb0570fa2aff22df5923da0c; v3 schema sha256:514eab8ac6fd88a9eaea08286fcf99384de9319d47c270bdefe1a7437715e0cd (was 2cb6791e...); answer-synthesis promptSha256 sha256:66279951d8f51cfd7bdb5697527724307c49dd9942be4a6594abde93e82e9b16 (was sha256:6d16c3f0...aee977); query-planner-v4 unchanged sha256:a9ad2cd3bd5caeccbef850a5403daad99515c422852c7abd770a5064afecc592.

## Assumptions and decisions
1. Evidence: the Structure group was already read per window; GRAPH_METRIC items already carry bridgeScore and coreness, so no evidence-builder change. Nothing in main code consumes `differences` (synthesis does not cite it, the verifier does not read it); code-computed bridgeScore/coreness differences were still added, citing both Structure evidence IDs, only when both windows have a stored value (NULL never 0). The verifier recomputes from the two cited items' stored attribute texts (exact BigDecimal) at Bridge's 4 places (D-06/D-07); the LLM never computes it. No versionChecks (temporal claims have no metricVersion).
2. K_CORE included (same one-line verifier change, one enum value, stored `coreness` exists, integer-exact comparison, same tests). Reversible.
3. A bridge score not computed in one window gives TEMPORAL_NEEDS_TWO_WINDOWS (not NOT_COMPUTED), as for other metrics.

## Pins outside rag's tree (follow-up re-pin, test-engineer)
1. answer-synthesis promptSha256 old 6d16c3f0...aee977 -> new 66279951...9b16: tests/integration/.../ForcedToolPipelineSpec.scala:46; tests/integration/.../BenchmarkPart2Spec.scala:50; tests/resources/phase9/benchmark-part2.json:13.
2. Shape: tests/adversarial/.../PlannerSynthesisV2V3ContractSpec.scala:342-345 expects BRIDGE and K_CORE refused as temporal metrics (now valid; keep CONNECTED_COMPONENT, COMMUNITY, SHORTEST_PATH refused); tests/adversarial/.../DisplayPrecisionAdversarialSpec.scala:418-422 filters out the "TB" temporal-bridge cases (now expressible; remove filter and comment); EndToEndAdversarialSpec.scala:1710-1747 and support/Phase9Pipeline.scala:321-435 are DSL routing only (check on rerun).
3. modules/services and modules/storage: no pin matches.
