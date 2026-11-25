# Agent report 14: test-engineer, 14-H1 (spike harness: violation paths, planner codes, 60 calls)

The orchestrator archived this from the agent's final report on 2026-11-07. It is condensed.

**STATUS:** COMPLETE. Only `tests/**` changed. The live spec and the full `sbt check` were not run.

## Changes (`tests/integration/.../support/BedrockSpike.scala`; `BedrockSpikeHarnessSpec.scala`; `BedrockSpikeLiveSpec.scala`, scaladoc only)
- **Call bound:** `HardMaxCalls = 60` (D-05 item 2). `SCHOLARCHAIN_SPIKE_MAX_CALLS` accepts 1 to 60. The USD 4.99 cap is still enforced.
- **Report:** `bedrock-spike-report-v2`, with all old fields kept.
- **`violations`** (per call): `[{path, keyword}]`, at most 10 per call and 200 characters per path.
  - `Violations.sanitizePath` rebuilds the path from the schema. It keeps only declared property names and array indexes.
  - Anything else becomes `<undeclared>` and ends the path.
  - No message, value or reply text is recorded.
- **`plannerCodes`** (per PLAN call): fixed `RejectionCode.wire` strings. They come from the planner's own public steps in the planner's order: `StrictJson.parse`, `SchemaCheck` with the planner's code mapping, `PlannerOutput.decode`, then `QueryPlanMapper.map`.
  - Every attempt can be attributed, including the last.
  - Tests cross-check the codes against the planner's retry notice.
- **`diagnostics`** (per question): counts by `path:keyword` and by code, for PLAN and SYNTHESIZE.

## Tests
- `BedrockSpikeHarnessSpec`: 54 tests, 12 of them new. `RequiresAwsOptInContractSpec`: 9. Together 63 passed, 0 failed. The first run had 1 failure in the agent's own expectation for a dotted undeclared key, which is recorded as `$.venues.<undeclared>` with nothing leaked. The expectation was corrected.
- Coverage:
  - the 60 and 61 call bounds;
  - the cost cap;
  - the live spec still cancelling without the opt-in;
  - the v2 report shape;
  - a schema-invalid reply giving `{$.targets[0].rankingMetric enum, $.targets[0].resultLimit minimum, $ required}`, with no value leaked;
  - an operation outside the enum giving `OPERATION_NOT_ALLOWED`;
  - undeclared keys recorded only as the placeholder;
  - the 10-violation bound;
  - semantic rejections (`NAME_NOT_IN_QUESTION`, `YEAR_NOT_IN_QUESTION`, `TARGET_MISSING`) with no name leaked;
  - every recorded code being a member of `RejectionCode.values`.
- `crossModuleTests/testOnly scholarchain.tests.contracts.*`: 226 passed, 0 failed. `crossModuleTests/Test/scalafmtCheck` passes.

## Risks
- The harness copies the planner's private keyword-to-code mapping, so the two could drift. The retry-notice cross-check catches most of that.
- A dotted undeclared root key is attributed to the nearest declared prefix.
- The 60-call bound doubles the maximum number of billed calls. The cost cap still bounds spend.
