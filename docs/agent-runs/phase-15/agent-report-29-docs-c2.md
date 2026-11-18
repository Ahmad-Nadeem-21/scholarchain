# Agent report 29: documentation-engineer, work order docs-c2 (Phase 15, change set 2)

The orchestrator archived this final report from the subagent hand-back (lightly condensed).

STATUS: COMPLETE (docs only; statements from reading source, not live runs). BLOCKED-ON OWNER: none.
Results label (M5): every result cited is FIXTURE; real-data availability marked not verified.

## Files
Created: docs/limitations.md (section 1 mixed-researcher refusal; section 2 temporal BRIDGE/K_CORE). The contract had no query-contract or limitations section, so a new file was used and the contract links to it.
Modified: docs/integration-contract.md: new section 5.1 with the 11 `storage.graph_load_*` keys (each SCHOLARCHAIN_STORAGE_GRAPH_LOAD_* variable, allowed values, default, bounds, reference-v1.yaml lines 37-47), the reduced_window rule (`GraphLoadConfig.scala:166-170`) and precedence flags > env > default (agent-report-09-domain-c1.md:27,39); corrected citations on the ~228 row; pointer to docs/limitations.md. Contract version not bumped (wording only).

## Task results
1. Mixed-researcher refusal: internal rejection `PLAN_INVALID` raised in `PlannerOutput.deriveTargets` (`PlannerOutput.scala:132-153`, code at :29); caller-visible abstention reasonCode `PLANNER_OUTPUT_REJECTED` (`QueryPlannerAgent.scala:73-79`; `QueryPipeline.scala:403-414` uses failure.code). Test evidence (FIXTURE): `QueryPipelineSpec.scala:311-327` asserts that reasonCode and zero synthesis calls. Alternatives (single-name and per-researcher questions) documented. The decision-4 representative-query test was not checked by this agent.
2. Graph-load keys: defaults and bounds read from GraphLoadConfig.scala and reference-v1.yaml:37-47; they match.
3. Stale citations: thinking only when `disableThinking && isAnthropic(modelId)` (`BedrockLlmPort.scala:239-246`; isAnthropic :178-183; header :56-62); Nova gets inferenceConfig.topK=1 (isNova :191-196, novaGreedy :203-210, applied :247); variables.tf citations now :202-205 (synthesis profile default) and :208-211 (foundation model); the "Haiku denied" claim sourced to docs/agent-runs/phase-12/human-gate.md:58 as last recorded state, not re-verified; phase-09/spike-runbook.md:31,94 kept (still match); tool-use citations :70-74, :249-266, :283 still hold.
4. Temporal BRIDGE/K_CORE: enum in answer-synthesis-output-v3.schema.json:466, :499-509; ClaimVerifier.temporalCheck accepts them (:394-404) and enforces one researcher, two stored windows, matching windows and a code-computed difference (:410-434).

## Commands
Read-only (Read, Grep, sed, grep, ls, git status). Link check on backticked paths: docs/limitations.md none missing; integration-contract.md only older relative shorthand paths missing (untouched); every added full path exists. One read-only Bash call blocked by guard rule `constitutional-file-write` (a `docs/*.md` glob matched docs/agents.md); not retried, used Read/Grep.

## Open issues
The agent noted docs/limitations.md changed on disk after it wrote it (orchestrator checked at 20:47: content is the agent's text, 45 lines; likely a post-write hook). Spike 7 results still placeholders in D-03; Haiku access not re-verified.
