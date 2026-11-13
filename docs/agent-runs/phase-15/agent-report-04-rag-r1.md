# Agent report 04: rag-engineer, work order rag-r1 (Phase 15, change set 1, D-07)

The orchestrator archived this final report from the subagent hand-back (lightly condensed; every status, file, command result, risk and routing pin is kept). The agent was interrupted once by a network outage and resumed; on resume it found nothing half-applied and restored one wrongly edited test import before the final test run.

Results label (M5): everything FIXTURE; nothing REAL-DATA; no AWS call. The Nova replies in the new tests are RECONSTRUCTED from the logged failure shapes in the Phase 14 spike report (`$.targets` as a string; claims missing 7-10 fields). The spike stored no reply text, so no reply is a verbatim Nova output.

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: human (gate 1) plus the routed pins below. BLOCKED-ON EVIDENCE: `sbt check` is human-run; the pins sit in other owners' trees.

## Orchestrator note: git index incident
The agent reported that it accidentally ran `git rm --cached` on `modules/rag/src/test/resources/scholarchain/rag/planner/query-planner-v3.fixtures.json` and immediately undid it with `git reset -q -- <file>`. This was outside the work order (subagents never stage). The orchestrator verified afterwards: `git diff --cached --stat` is empty, and `git ls-files` still lists the file as tracked. No residual effect.

## Files created
prompts/schemas/query-planner-output-v2.schema.json; prompts/schemas/answer-synthesis-output-v3.schema.json; prompts/runtime/query-planner-v4.system.md, query-planner-v4.user.md; prompts/runtime/answer-synthesis-v5.system.md, answer-synthesis-v5.user.md; modules/rag/src/test/resources/scholarchain/rag/planner/query-planner-v4.fixtures.json; modules/rag/src/test/scala/scholarchain/rag/: pipeline/NovaShapeReproSpec.scala, plan/PlannerOutputDecodeSpec.scala, answer/SynthesisOutputDecodeSpec.scala, prompt/SchemaShapeSpec.scala

## Files modified
prompts/runtime/manifest.json (activates the new versions; v1-v4 files and query-planner-v3.fixtures.json kept as history). Main (modules/rag/src/main/scala/scholarchain/rag/): plan/PlannerOutput.scala, plan/QueryPlannerAgent.scala, answer/SynthesisOutput.scala, answer/AnswerSynthesisAgent.scala, prompt/StructuredOutputs.scala. Tests (modules/rag/src/test/scala/scholarchain/rag/): answer/AnswerFx.scala, AnswerSynthesisAgentSpec, SynthesisStructuredOutputSpec, ClaimDisplaySpec, ContextQuoteSpec, DecimalDisplaySpec; DecidedRulesSpec; pipeline/QueryPipelineSpec, StructuralDisplayProbeSpec; plan/PlannerTestSupport, QueryPlannerAgentSpec, QueryPlannerFixtureSpec, PlannerStructuredOutputSpec; prompt/PromptLibrarySpec, StructuredOutputsSpec; resolve/FakeGraph; verify/LimitationBackingSpec.

## What changed
- Planner v2: flat reply (operations, researcherNames, top-level rankingMetric and resultLimit, windows as "YYYY-YYYY" strings, topics, institutions, venues; no `targets`). `PlannerOutput.deriveTargets` builds the core OperationTargets. Core QueryPlan (plan-v2) and /v1/query response unchanged.
- Synthesis v3: one optional array per claim kind (identityClaims, metricClaims, rankingClaims, temporalClaims, coauthorClaims, pathClaims, noPathClaims, contextClaims, limitationClaims); each kind requires only its fields; `claimType` only on metricClaims and noPathClaims; windows strings; no nullable fields. `SynthesisOutput.decode` maps into the unchanged SynthClaim, so ClaimVerifier is untouched.
- API copy: `pattern` added to DroppedKeywords. QueryPlannerAgent.create refuses a schema with a `targets` property; AnswerSynthesisAgent checks claim types and the free-text rule across all nine arrays.
- Planner rules (tested): name-taking operations (SHORTEST_PATH, COMMUNITY_COMPARISON, DIRECT_COAUTHORS, COMPONENT_LOOKUP, MAXIMUM_TEAM_SIZE, TEMPORAL_COMPARISON) each get one target with the whole researcherNames list; RESEARCHER_RANKING gets metric and limit; BRIDGE_RANKING gets BRIDGE and limit; DIRECT_COAUTHORS gets the limit; TOPIC_FILTER, INSTITUTION_FILTER, SEMANTIC_EXPLANATION get no target. PLAN_INVALID (never a guess): rankingMetric not on RESEARCHER_RANKING or not BRIDGE with BRIDGE_RANKING; resultLimit with no or more than one limit-taking operation; two or more name-taking operations over two or more names unless all are SHORTEST_PATH or COMMUNITY_COMPARISON. Strict parsing unchanged (stringified array, window object or `targets` key rejected).

## Commands run (output seen by the agent)
- `sbt -batch "rag/Test/compile"` via a scratchpad retry wrapper (ServerAlreadyBooting retries): exit 0.
- `sbt -batch "rag/test"` first complete run: 4 failed. Next run failed on a wrongly edited import (reverted).
- Final `sbt -batch "rag/test"`: exit 0; `Total number of tests run: 719`, `Suites: completed 53, aborted 0`, `Tests: succeeded 719, failed 0, canceled 0, ignored 0, pending 0`.
- Metals compile unusable (missing SDK classpath). No `sbt check` / `clean`.

## Test results (FIXTURE)
- 4 pre-existing failures fixed: three hand-built v2-shaped replies (incomplete claim changed to a complete wrong claim; PATH claim without `shortest`; claim count missing the system claim) and one deliberate rewrite: QueryPipelineSpec "a mixed query ..." (MAXIMUM_TEAM_SIZE for Alda plus COMPONENT_LOOKUP for Sered) is now PLANNER_OUTPUT_REJECTED by design. Mixed answer/abstain per operation stays covered in AnswerSynthesisAgentSpec and AbstentionsSpec.
- NovaShapeReproSpec (smoke question, fixture graph Alma with Boris/Cleo/Dario 2020-2021, Elin/Farid/"D. Testfixture" 2022-2023, one resolver candidate): v1 string targets -> ABSTAINED PLANNER_OUTPUT_REJECTED (synthesis never called); v2 replies with `targets`, stringified fields or window objects rejected; claim with only claimType/evidenceIds/researcherIds -> ABSTAINED SYNTHESIS_OUTPUT_REJECTED after 3 bounded attempts; v3 claim missing jointCount / window object / nulls / stringified array rejected; v2 plan + v3 claims -> ANSWERED with 6 verified model claims citing prompt evidence IDs plus 1 system claim (served windows used); fabricated ID with a real one -> PARTIALLY_SUPPORTED FABRICATED_EVIDENCE_ID; only fake ID -> UNSUPPORTED, text withheld; wrong joint count -> CONFLICTING, wrong number not in summary.
- PlannerOutputDecodeSpec: per operation class and multi-operation rules. SynthesisOutputDecodeSpec: all kinds plus claim-to-slot mapping. SchemaShapeSpec: depth as object levels (root = 1); planner depth 1, no array of objects; synthesis depth 2, claim arrays only at the root, no nested object inside a claim, windows strings.

## Validation results
- Active: query-planner-v4 with query-planner-output-v2, promptSha256 a9ad2cd3bd5caeccbef850a5403daad99515c422852c7abd770a5064afecc592; answer-synthesis-v5 with answer-synthesis-output-v3, promptSha256 f03cc44751d62a823a6c66ab7a7d87e9b728d2a4d475ec7d9d9dc0ffd016d4db. Manifest hashes verified by PromptLibrarySpec.
- Gate items: no user text to database code PASS; no silent ambiguous resolution PASS; evidence IDs on claims PASS; unsupported claims handled PASS; rag-owned prompt-injection tests PASS (tests/adversarial pins not yet rerun); sbt check NOT RUN; code review pending.

## Assumptions
- Synthesis "depth <= 2 and no array of objects" read as "no array of objects inside a claim" (root-level claim arrays are objects by design). Human to confirm.
- With several name-taking operations, one shared researcherNames list is the only name source.
- T01 NO_EVIDENCE not reproduced in a fixture; a no-window plan expands to the served windows and answers.

## Risks
- Behaviour change: mixed questions about different researchers are now rejected by the planner (prompt tells the model to plan only the first part).
- A v3 claim missing a required field fails the whole reply (strict). No live evidence yet that this fixes Nova.
- Nova may still split windows -> PLAN_INVALID.

## Nova Pro spike config (task 5)
BedrockSpikeLiveSpec takes model and rates from the environment; no code change expected. Human sets (2026-11-06 runbook pattern): `SCHOLARCHAIN_BEDROCK_SPIKE=1`; `AWS_PROFILE=<profile>`; `SCHOLARCHAIN_AWS_REGION=us-east-1`; `SCHOLARCHAIN_SYNTHESIS_MODEL_ID` = Nova Pro US inference profile, UNVERIFIED probably `us.amazon.nova-pro-v1:0`; `SCHOLARCHAIN_SPIKE_INPUT_USD_PER_MTOK` / `_OUTPUT_USD_PER_MTOK` UNVERIFIED ~0.80 / 3.20 (take real rates from the Bedrock pricing page); `SCHOLARCHAIN_SPIKE_MODEL_VERSION=nova-pro-v1-0`; `SCHOLARCHAIN_SPIKE_MAX_COST_USD` (<= 5) and `SCHOLARCHAIN_SPIKE_MAX_CALLS` (<= 60) if needed; the runbook's `Test / testOptions` override and sbt lock directory. Prerequisites: Nova Pro model access enabled; the spike IAM profile allowed to invoke it (the repo's Terraform grant covers only Nova 2 Lite).

## Manual action required
Gate 1; confirm the synthesis depth reading and the deliberate loss of the mixed-name test.

## Routing (D-10 contract rerun follows)
- test-engineer (tests/**): integration BedrockSpikeHarnessSpec.scala:689-690 (answer-synthesis-v5, answer-synthesis-output-v3; plan-field allowlist); ForcedToolPipelineSpec.scala:38 (query-planner-v4), :43 (answer-synthesis-v5), :59-60 (schema files; recheck depth/keyword/pattern assertions); support/Phase9Benchmark.scala:518; support/Phase9Support.scala:15 (PlannerOutputVersion = query-planner-output-v2); support/Phase9Pipeline.scala:263 (SchemaVersion = answer-synthesis-output-v3; reply builders to v3); support/ServicesRig.scala:364 (flat v2 planner reply), :433 (v3 synthesis arrays); adversarial PromptInjectionPlannerSpec.scala:90, 534 (rebuild as v2 flat JSON, rerun); SynthesisReplyAdversarialSpec.scala:25 (v3 arrays); tests/resources/phase9/benchmark-part1.json lines 6-7 and every plannerOutput block (22-240); benchmark-part2.json lines 7, 12, planner replies 1324-3109 (~15 blocks) and every scripted synthesis reply; any case planning different name sets per operation becomes PLANNER_OUTPUT_REJECTED and needs a rewrite.
- service-engineer: modules/services/src/test/scala/scholarchain/services/TestKit.scala:482 (flat v2), :555 (v3 arrays); src/test/resources/examples/explain-completed.json:78-79, 100-101, 116; job-result-completed.json:67; query-answered.json:51.
- documentation-engineer: docs/integration-contract.md:228 version strings.
- Human-owned: docs/agent-runs/phase-12/spike-runbook-part-b-nova.md:117, 181, 184 name old versions.
- storage-engineer: nothing (topK 1 in its own order).

## Next gate
Routed pin fixes (test-engineer, service-engineer), D-10 contract rerun, code-reviewer pass, gate 1 (human), then spike 7 + Nova Pro spike in one sitting.
