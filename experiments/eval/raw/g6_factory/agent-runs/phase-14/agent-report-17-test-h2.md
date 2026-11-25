# Agent report 17: test-engineer, 14-H2 (harness: PLAN_INVALID paths, returned types; v3 pins)

The orchestrator archived this from the agent's final report on 2026-11-08. It is condensed.

**STATUS:** COMPLETE. Only `tests/**` changed.

## Part A: harness (`support/BedrockSpike.scala`, report `bedrock-spike-report-v3`, all fields kept)
- **`planErrors`** (per PLAN call; recorded only when the planner codes include `PLAN_INVALID` or `TARGET_MISSING`):
  - each entry is `{path, code}` from core `ValidationError`. The message is never read;
  - `planErrorsFor` runs `PlannerOutput.decode`, builds the `QueryPlan` the way `QueryPlanMapper.map` does (a copy, because the mapper's public API drops the path and code), then runs `Validation.validate` and `Validators.withinBounds`;
  - `sanitizePlanPath` allowlists the core plan field names plus `[n]` indexes. Anything else becomes `<undeclared>`. At most 10 entries per call, and 200 characters per path.
- **`typesReturned`** (per call): `{path, type}` for each `type` violation, with a type name only.
- **Per-question `diagnostics`** adds `planInvalidByPathCode` and `typeReturnedByPath`.
- **How to read an empty `planErrors`:** the `TARGET_MISSING` rule and the "institutions without INSTITUTION_FILTER" `PLAN_INVALID` rule are mapper-only and have no core path. So `PLAN_INVALID` with an empty `planErrors` points at the mapper-only rule.

## Part B: v3 pins
- `benchmark-part1.json`, `benchmark-part2.json`, `BenchmarkPart1Spec`, `Phase9Benchmark.scala:518` and `ForcedToolPipelineSpec` now carry `query-planner-v3` and `sha256:b4c7b6e4...e1c0` (checked against the manifest).
- `ForcedToolPipelineSpec` now compares the schema sent to the API with `StructuredOutputs.apiSchemaText(spec)` for both stages. New stronger assertions: `outputSchemaText` equals the full schema file, and `compiledSchema.schema` equals the parsed full schema. Nothing was weakened.

## Results
- First run: 246 passed, 3 failed. All 3 were defects in the agent's new tests, fixed with no production change.
- Final: the spike harness, opt-in, benchmark, forced-tool, injection and groundedness set **249 passed, 0 failed**. Contracts: 226 passed, 0 failed. `crossModuleTests/Test/scalafmtCheck` passes.
- Samples from the fake run:
  - `"planInvalidByPathCode":{"$.targets[0].rankingMetric / Inconsistent":3}`;
  - `"typeReturnedByPath":{"$.targets / string":3}`.

## Risks
- The mapper-construction copy and the plan field allowlist must follow any change rag makes to them. If they fall behind, the harness fails safe and shows `<undeclared>`.
