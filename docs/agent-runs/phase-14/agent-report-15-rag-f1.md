# Agent report 15: rag-engineer, 14-F1 (API schema copy; query-planner-v3; flattening proposal)

The orchestrator archived this from the agent's final report on 2026-11-08. It is condensed.

**STATUS:** COMPLETE for `modules/rag/**` and `prompts/**`. Pins outside rag's tree are routed below.

## Changes
- **`StructuredOutputs.apiSchemaText`** changes the API-sent copy only:
  - it removes `minimum`, `maximum`, `minLength`, `maxLength`, `maxItems` and `uniqueItems` from schema positions. Property names and enum, const, required and type values are never touched;
  - a typeless enum that contains `null` gets `type: [<non-null member types>, "null"]`;
  - a non-object text is returned unchanged.
  - Planner copy: `rankingMetric` becomes `{"type":["string","null"], enum...}` and `resultLimit` becomes `{"type":["integer","null"]}`. The `pattern`, `minItems`, `const`, `enum` and `required` keywords stay.
  - Synthesis copy: the same removals, plus `type: ["string","null"]` on `metric`, `limitationCode` and `identityStance`.
  - The full schemas on disk and the local `SchemaCheck` are unchanged. A test shows the full planner schema still rejects `resultLimit` 0 and 1001, duplicate names, a 201-character name, an empty name, a year below 1000, and a string `targets`.
- **`query-planner-v3`:** only the system prompt changed; the user prompt is byte-identical to v2. New explicit rules:
  - `targets` is always an array of objects;
  - there is at most one entry per listed operation;
  - every target name also appears in the top-level `researcherNames`;
  - name counts per operation;
  - the `rankingMetric` and `resultLimit` rules;
  - the window rules.
  
  Untrusted-data, allowlist and no-Cypher lines are verbatim. v2 is kept as history. In the manifest the planner entry is now v3: system `sha256:e836f233...270e`, **promptSha256 `sha256:b4c7b6e4c124b97ab7f85a87109aa2dd0b31a3d1c42ab3cbf8ec046d93d3e1c0`**.
- **Tests:**
  - new `StructuredOutputsSpec`, which pins the exact planner copy structurally and checks determinism;
  - `PlannerStructuredOutputSpec` and `SynthesisStructuredOutputSpec` now compare against `apiSchemaText`, plus a v3 rules test;
  - version and hash pins moved in 6 rag specs;
  - the v2 fixtures were renamed to v3.

## Results
- `rag/test`: 685 passed, 0 failed. Rag `scalafmtCheck` (main and test) passes.
- Contracts: 226 passed, 0 failed.
- `services/test`: 182 passed, 1 failed (an `ExamplesSpec` pin).
- The spike, benchmark, forced-tool and injection set: 175 passed, 6 failed (pins only).

## Routed pins
- **service-engineer:** `examples/explain-completed.json:78` (promptVersion v3) and `:42` (planHash, now `sha256:427afba7c1875202a6dbbdeb84e2699c58043540ae86fe4fa8f3ec6beb1f5c32`).
- **test-engineer:**
  - `tests/resources/phase9/benchmark-part1.json:6,8` and `benchmark-part2.json:7,8` (v3 and the new promptSha256);
  - `support/Phase9Benchmark.scala:518`;
  - `ForcedToolPipelineSpec.scala:35,37,40` (version and hash) and `:68,:74`. These must now compare the sent schema with `StructuredOutputs.apiSchemaText(spec)`, not the full text.

## Contingency design note (D-06 item 5: a proposal only, needing human approval)
- **Option A:** flatten the per-operation fields onto the plan, for example a plan-level `rankingMetric` (plus `bridgeMetric`), `resultLimit`, `targetOperations`, and names by index.
- **Option B (judged more robust):** keep top-level `researcherNames` and replace `targets[]` with index-aligned parallel arrays, each at most two levels deep:
  - `targetOperations: [op]`;
  - `targetNameIndexes: [[int]]`;
  - `targetRankingMetrics: [metric|null]`;
  - `targetResultLimits: [int|null]`.
- **Impact:**
  - new `query-planner-output-v2` schema and `query-planner-v4` prompt;
  - `PlannerOutput.decode` zips the arrays and rejects length mismatches and invalid indexes as `PLAN_INVALID`;
  - the core `QueryPlan`, storage and services are unchanged;
  - new fixtures and decode tests;
  - `tests/**` pins;
  - the contract's planner-output version string changes.
- **Trade-off:** index misalignment becomes a new failure mode. Decide after spike attempt 6.

**Orchestrator check:** the sbt lock was released.
