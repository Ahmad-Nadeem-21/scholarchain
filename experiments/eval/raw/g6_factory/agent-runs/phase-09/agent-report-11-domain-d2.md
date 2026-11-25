# Agent report 11: domain-engineer, step D-2 (Q-C1 default, Q-W1 window cap)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed.

**STATUS:** COMPLETE.

- Q-C1: `runtime.synthesis_prompt_budget_chars` default 96000 (24,000 tokens x 4 chars per token, conversion stated in the reference file; 9e checks it). Ceiling stays 400000.
- Q-W1: new key `runtime.no_window_max_windows` (env `SCHOLARCHAIN_RUNTIME_NO_WINDOW_MAX_WINDOWS`), default 8, ceiling = `QueryPlanContract.MaxWindows` (8, referenced, not duplicated). `RuntimeBounds` position 15 `noWindowMaxWindows: Int`. `config_version` stays 1.
- Files (sha256): `modules/core/src/main/scala/scholarchain/core/config/Config.scala` e6be315c0136e7612a51d6b9432abfec57db1c184c2912dbb15243eeb93153ea; `modules/core/src/main/resources/scholarchain/config/reference-v1.yaml` fd9ae8d59d172dfe7d2b58936091fbef7018f89a5066abc997d9d94a7d7d2d5b; `modules/core/src/test/scala/scholarchain/core/RuntimeBoundsSpec.scala` 05e9010237de7cc00ca1ade23346b375866f587af4817ed43fd3deb27e9d3de4.
- `sbt core/scalafmt core/Test/scalafmt core/test core/scalafmtCheck core/Test/scalafmtCheck`: rc=0; 445 succeeded, 0 failed. Metals compile of rag-test and crossModuleTests-test successful (pre-existing warnings only). 0 CR bytes.
- Guard refusals, handled without retrying variants: a `secret-read` false positive on key-like text in a heredoc (Edit tool used instead), and `opaque-command-head` on a command substitution (plain commands used).
- Note: rag `QueryPipelineSpec` line 127 asserts the test-rig value 60000 for the synthesis budget (a rig value, not the default).
