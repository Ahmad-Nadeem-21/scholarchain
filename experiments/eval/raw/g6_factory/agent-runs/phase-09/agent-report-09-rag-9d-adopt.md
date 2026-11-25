# Agent report 09: rag-engineer, step 9d-adopt (new runtime keys)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed.

**STATUS:** COMPLETE for code and tests. The 48000 default does not fit the largest bundle built at the default config (below); the default was not changed.

## Changes
- `AnswerSynthesisAgent` uses `synthesisPromptBudgetChars` (render budget, retry over-budget check, `ModelCallLimits`). The planner keeps `promptBudgetChars`.
- `SemanticContextAgent` uses `semanticMaxCalls` as the vector query bound; the evidence-item bound stays `maxSemanticEvidenceItems`.
- Beyond the order: `RuntimeLimits.of` validates both new fields are at least 1; `QueryPipeline.budgets` records both in the session.
- Files (sha256), main: `answer/AnswerSynthesisAgent.scala` d38253c4bd2112c7788d1580a4e3c8bd22531cd5dcb4b4330eca519473dc1b72; `semantic/SemanticContextAgent.scala` c9f72aa08feb646015aa06d2615fc3013d93f1794d6e560312876b467dda5442; `pipeline/QueryPipeline.scala` f09ae95988758bbc2262e079c54797a59cdd6741c1f20264aeb3d0fd43613b92; `pipeline/RuntimeLimits.scala` 7688a898046f40fed221231c3bde895925aa779a570a7662867802f8f3956dbc.
- Tests: `AnswerSynthesisAgentSpec` c9dd01a1…, `QueryPlannerAgentSpec` 08847451…, `SemanticContextAgentSpec` 3e08f179…, `PipelineRig` 36fcf8cf… (the 60000 override moved to the synthesis variable; the planner runs at its 12000 default), `QueryPipelineSpec` 55c2fc94…. New tests: budget independence both ways, call bound independent of item bound, and a MEASURE test (reports size via `info`, does not assert fit).

## Results
- `sbt rag/Test/scalafmt rag/test rag/scalafmtCheck rag/Test/scalafmtCheck`: rc=0, 490 tests (agent saw the summary lines, not a printed "succeeded 490" line); both format checks `[success]`. 0 CR bytes.

## Measured synthesis prompt size (default config)
- Largest real graph line (researcher-ranking item): 1025 characters (core estimated about 643).
- 50 such items plus 8 semantic items at 750 characters (the builder's cap): system 5973 + user 61820 = 67793 characters; 68199 with the retry reserve.
- Over the 48000 default by about 20000 (about 42%). Graph evidence is never trimmed, so synthesis refuses with `OverBudget(~68000, 48000)` and makes no model call. 48000 fits only if the average graph line is about 700 characters or less.
- Options named: raise the default to about 70000-75000, lower `max_graph_evidence_items`, or accept the refusal.

## Note for T2
Hand-built synthesis budgets now use `SCHOLARCHAIN_RUNTIME_SYNTHESIS_PROMPT_BUDGET_CHARS`; the planner keeps `SCHOLARCHAIN_RUNTIME_PROMPT_BUDGET_CHARS`.
