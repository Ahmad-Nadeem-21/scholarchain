# Agent report 08: domain-engineer, step 9d-cfg (two runtime keys)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed.

**STATUS:** COMPLETE for the deliverables; the full `sbt check` is the human's gate.

| key | env | default | ceiling |
|---|---|---|---|
| runtime.synthesis_prompt_budget_chars | SCHOLARCHAIN_RUNTIME_SYNTHESIS_PROMPT_BUDGET_CHARS | 48000 | 400000 |
| runtime.semantic_max_calls | SCHOLARCHAIN_RUNTIME_SEMANTIC_MAX_CALLS | 8 | 32 |

- Appended to `RuntimeBounds` as positions 13 (`synthesisPromptBudgetChars`) and 14 (`semanticMaxCalls`). `runtime.prompt_budget_chars` stays 12000, now documented as the planner's budget. `config_version` stays 1.
- Default arithmetic (estimates, not measured bundles): fixed part about 7530 (system prompt 5973, user template about 755, question about 500, retry reserve about 300), 50 graph items about 32150 (about 643 each), 8 semantic items about 7400, total about 47100, so 48000. Ceilings 400000 and 32 are the agent's choice. All four numbers are proposals for the human. 48000 characters is about 12k tokens per synthesis call (cost).
- Files: `modules/core/src/main/scala/scholarchain/core/config/Config.scala` 15ab31bf7569ad7d2ace8f4687109af24c504c9075a4e965cf5fb2966e7a6683; `modules/core/src/main/resources/scholarchain/config/reference-v1.yaml` e2dd416d5e80207294441f1b1d79f6368b47b4e790cca364b009e9f11d5b2906; `modules/core/src/test/scala/scholarchain/core/RuntimeBoundsSpec.scala` b3042b9de4c693b66f54a5de99306cf8d02374d6c30f9047d2609c7e5d45e0b8.
- `sbt "core/test" "core/scalafmtCheck" "core/Test/scalafmtCheck"`: exit 0; 444 succeeded, 0 failed; both format checks `[success]`. 0 CR bytes. Metals compile of rag-test and crossModuleTests-test successful (pre-existing warnings only).
- One `RuntimeBounds(` constructor call outside core main exists in core's own spec, updated; other modules use `Settings.runtimeBounds`.
- Downstream: rag uses `synthesisPromptBudgetChars` in `AnswerSynthesisAgent.scala` (lines 146, 221, 297-299) and `semanticMaxCalls` as the vector call bound.
