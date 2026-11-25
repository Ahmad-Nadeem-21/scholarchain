# Agent report 05: rag-engineer, 14-M3 (forced tools for the planner and synthesis; query-planner-v2, answer-synthesis-v4)

The orchestrator archived this from the agent's final report on 2026-11-07. It is condensed.

**STATUS:** COMPLETE for `modules/rag/**` and `prompts/**`. Test pins in other owners' trees fail, and they are routed below.

## Changes
- **New `rag/prompt/StructuredOutputs.scala`:**
  - the tool names `submit_query_plan` and `submit_answer_synthesis`, with fixed descriptions;
  - `apiSchemaText(spec)` is the only place the API schema is derived. Today it returns the full schema unchanged, and it is the hook for the pre-approved keyword strip (D-03 item 1);
  - `specFor(...)`.
- **`PromptLibrary.scala`:** `PromptSpec.outputSchemaText` holds the hash-checked schema text with LF line endings.
- **`QueryPlannerAgent.scala` and `AnswerSynthesisAgent.scala`:** every request carries the spec. `create` refuses a schema that does not fit the stage's `maxPromptChars`. A blank reply is now rejected as `NOT_JSON` before parsing (it was `Truncated`). `StrictJson` is unchanged, and no new path accepts a reply.
- **Prompts:** new `query-planner-v2` and `answer-synthesis-v4`. Only the output-format lines changed: the model returns its result only through the named tool, with no text outside the call. Every other rule is verbatim. The old files are kept.
  - `manifest.json`: the new versions are active, and the schemas and their sha256 values are unchanged.
  - promptSha256: planner `sha256:8d627e7a...cf9c0b`, synthesis `sha256:35465fcc...c13`. The formula was checked by recomputing the v1 hash.
- **Tests:**
  - new `PlannerStructuredOutputSpec` (7 tests) and `SynthesisStructuredOutputSpec` (6 tests);
  - the v1 planner fixtures are replaced by v2 fixtures, and the pins in 13 rag specs moved to the new versions;
  - two small-budget planner tests now use 4500 characters instead of 2000, because the schema is 4,080.

## Results
- `rag/test`: 679 passed, 0 failed. Rag `scalafmtCheck` (main and test) passes. `services` and `crossModuleTests` pass `Test/compile`.
- `crossModuleTests/testOnly scholarchain.tests.contracts.*`: 226 passed, 0 failed.
- **Schema size against the limits:**
  - planner: 4,080 against `runtime.prompt_budget_chars` (default 12,000);
  - synthesis: 6,225 against `runtime.synthesis_prompt_budget_chars` (default 96,000).
  - Both fit. A planner budget below 4,080 now fails at start-up with a configuration error.
- **Validation:** each request carries exactly one spec whose schema matches the file byte for byte. A valid JSON reply is accepted. An empty reply is rejected `NOT_JSON` and retried up to the bound (3). Fenced, prose-prefixed and trailing-text replies are still rejected.

## Routed failures (pins that name the old versions or hashes)
- **test-engineer:** `crossModuleTests` integration has 37 failures, and the contract suites pass.
  - `BedrockSpikeHarnessSpec.scala:686`;
  - `support/Phase9Benchmark.scala:518`;
  - `BenchmarkPart1Spec.scala:235,239`;
  - `BenchmarkPart2Spec.scala:45,50,175`;
  - `tests/resources/phase9/benchmark-part1.json:6,8`;
  - `tests/resources/phase9/benchmark-part2.json:7,8,12,13`.
- **service-engineer:** `services/test` has 180 passed and 3 failed, all in `ExamplesSpec`.
  - The prompt versions appear at `examples/query-answered.json:51`, `job-result-completed.json:67` and `explain-completed.json:78,100,116`.
  - The derived `planHash` and `answerHash` change too. For explain-completed, the live planHash is `sha256:c20b5913...2ffb` and the live answerHash is `sha256:1e1c8ea1...67a4`.

**Orchestrator check:** `git status` shows changes only under `modules/rag/**` and `prompts/**`, and the sbt lock is released.
