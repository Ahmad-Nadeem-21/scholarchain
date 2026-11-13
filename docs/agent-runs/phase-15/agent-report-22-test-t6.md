# Agent report 22: test-engineer, work order test-t6 (Phase 15, change set 1, D-10 re-pin after rag-r2 and spark-k3)

The orchestrator archived this final report from the subagent hand-back (lightly condensed).

Results label (M5): FIXTURE; no AWS call; no sbt check, clean or git write; only tests/** changed.

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: human (gate 1). Nothing else blocks.

## Results (output seen by the agent)
- Full `crossModuleTests/test`: exit 0; 1863 run, 1863 passed, 0 failed, 0 canceled, 0 ignored, 0 pending; 88 suites, 0 aborted (run before the final formatting-only pass).
- `crossModuleTests/Test/scalafmt`: reformatted 2 sources. `crossModuleTests/scalafmtCheckAll`: exit 0. CR-byte grep over tests/ (excluding target): 0.

## 1. Re-pins for the 16-array v3 schema
Synthesis hash sha256:6d16c3f0...ee977 pinned in benchmark-part2.json, ForcedToolPipelineSpec, BenchmarkPart2Spec (planner hash unchanged). support/Phase9Pipeline.scala: ArrayOrder/arrayOf cover 16 arrays; WINDOW_COVERAGE -> windowCoverageClaims; no claimType; implied-metric arrays drop the metric; temporalClaims without metricVersion (a metricVersion set on a temporal test claim is passed through so the schema refuses it; same for a window on a non-coverage limitation; unknown claim type sent with a smuggled claimType). support/ServicesRig.scala: metric claim without claimType. support/BedrockSpike.scala: no change. benchmark-part2.json: X03, E07, E08 scripted claims reordered; "claim N" strings in E07/E08 renumbered; GroundednessSpec no index change. SynthesisReplyAdversarialSpec: 16 good claims (one per array), new caps (17 pathClaims refused, 16 accepted); "a claim that cites nothing" now a schema refusal. EndToEndAdversarialSpec: sweep over 16 arrays with new slots, caps, exact-pair arrays; "ZERO item" reordered. DisplayPrecisionAdversarialSpec: caps 32 temporal, 64 metric, 8 ranking; m1 component/community reordered. PlannerSynthesisV2V3ContractSpec synthesis half rewritten: 16 arrays, no claimType anywhere, minimal good claim per array, 50 refused replies, implied claim type / metric / limitation code per array.

## 2. Adversarial coverage (all refused)
Smuggled claimType on path, metric, ranking, temporal, coauthor, identity, limitation; metric on component/community/bridge/kcore; BRIDGE, K_CORE, CONNECTED_COMPONENT, COMMUNITY where excluded; PUBLICATION_COUNT as team-size metric; window on limitationClaims, missing window on windowCoverageClaims, WINDOW_COVERAGE as a limitationClaims code; 3, 1 or duplicate researcherIds on coauthorClaims; 3 or duplicate nodes on no-path arrays, 1 pathNode; empty evidenceIds on metric, path, context, identity; temporal + metricVersion; retired noPathClaims and claims arrays; wrong-array pairs.
No longer expressible (removed/converted, with reason): DisplayPrecision temporal BRIDGE ("TB") cases (temporalClaims takes the six stored metrics only; filtered, schema refusal of BRIDGE as temporal metric added); m4 limitation window other than WINDOW_COVERAGE now SYNTHESIS_OUTPUT_REJECTED (schema refuses the reply) instead of DECLARATION_INCONSISTENT; NO_EVIDENCE_CITED now refused earlier by the schema; two schema-identical wrong-array pairs dropped (component into community; no-path-exists into no-path-within-bounds; only the array name differs, distinguished by the verifier).

## 3. M2 cross-module regression (SynthesisReplyAdversarialSpec, section T)
Full pipeline on question E07: temporal claim without metricVersion VERIFIED ("changed by -1"); same with metricVersion `metrics-adv-v1` ends SYNTHESIS_OUTPUT_REJECTED within the configured attempts, version string not in the summary.

## 4. Spark pins
The two KnownNeighbours collect pins cite KnownNeighbourRowCeiling = 100000L (SparkJobSettings.scala:205, check :605-610); every other Spark pin still matches after spark-k3 (SemanticCap, Export overwriteText, pointerPath); SparkDriverSafetySpec 33/33 targeted and passes in the full run.

## Next
Human gate 1. Not done: Nova spike re-run with the re-pinned harness (later order).
