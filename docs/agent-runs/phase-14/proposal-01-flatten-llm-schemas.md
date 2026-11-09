# Proposal 01: flatten the LLM output schemas; Haiku as an option (D-07 item 2)

The orchestrator assembled this on 2026-11-09, read-only and without sbt, from `tests/target/bedrock-spike/spike-2026-11-09T063537589787400Z.json` (`bedrock-spike-report-v3`, spike attempt 6). **It is a proposal only.** Both schema changes need the human's approval, and nothing has been dispatched.

## (a) Planner: what still fails after 14-F1 and query-planner-v3

| Question | Plan calls | Cause (from `typeReturnedByPath` and `planInvalidByPathCode`) | Outcome |
|---|---|---|---|
| M01, D01, P01, P02, C01, CM01 | 3 each | `$.targets` **returned as a `string`**, 3 of 3 | `PLANNER_OUTPUT_REJECTED` |
| TF01 | 3 | `$.targets` as a `string` ×2; one schema-valid plan failed `PLAN_INVALID`: `$.targets[0].rankingMetric / Inconsistent`, `$.targets[1].rankingMetric / Inconsistent`, `$.windows / Inconsistent` | `PLANNER_OUTPUT_REJECTED` |
| B01 | 3 | `PLAN_INVALID` ×3: `$.windows / Inconsistent` ×3, `$.targets[1].rankingMetric / Inconsistent` ×1 | `PLANNER_OUTPUT_REJECTED` (it planned validly in attempts 4 and 5) |
| A01, U01, I01 | 3 each | `$.targets` as a `string` ×1 each, then throttling | `PLANNER_MODEL_FAILED` |
| R01 | 1 | valid plan | `NO_EVIDENCE` (empty fixture graph, expected) |
| T01 | 1 | **valid plan** | `NO_EVIDENCE`. **Unexpected:** the benchmark fixture has graph data for T01. The cause is not visible, because the harness does not record evidence-stage reasons. Follow-up below. |
| IF01, S01 | 1 and 3 | valid plans; these reached SYNTHESIZE | see (b) |

What the table shows:
- **Nova 2 Lite serializes the array of objects `targets` into a JSON string inside the tool input.** The schema copy and the v3 prompt rules did not change that. The `windows` array of objects passes the type check, but its rules are violated.
- **The remaining `PLAN_INVALID` failures:**
  - a `rankingMetric` on a target whose operation takes none, typically a second target that Nova adds (`targets[1]`);
  - **`windows / Inconsistent`**, meaning more than one window without TEMPORAL_COMPARISON (B01: "from 2020 to 2023" was probably split into two windows), or TEMPORAL_COMPARISON with fewer than two.

## (b) Synthesis: the 4 schema failures

| Question | Synthesis calls | Violations (`path:rule`, counts across attempts) | Outcome |
|---|---|---|---|
| IF01 | 3 | `$.claims[0]:required` ×21, `$.claims[1]:required` ×9 | `SYNTHESIS_OUTPUT_REJECTED` |
| S01 | 3 (1 judged) | `$.claims[0]:required` ×10 | `SYNTHESIS_MODEL_FAILED` (the other calls failed at the model) |

- **Rule:** `required`. Nova **leaves out required properties** in each claim object, about 7 to 10 per claim.
- A claim item (`answer-synthesis-output-v2`) requires about 15 properties: `claimType`, `evidenceIds[]`, `metric`, `metricVersion`, `value`, `window{startYear,endYear}`, `baseWindow{…}`, `researcherIds[]`, `pathNodes[]`, `rankPositions[]`, `hopCount`, `jointCount`, `shortest`, `limitationCode`, `identityStance`.
- Most of them are nullable or empty for any one claim type. The missing ones are almost certainly the not-applicable fields, which Nova omits instead of writing `null` or `[]`.
- `window` and `baseWindow` are objects nested inside the claim (root → claims[] → claim → window → startYear), which is four levels.

## (c) Proposal: flatten to at most two nesting levels, with no arrays of objects in the planner

### Planner: `query-planner-output-v2` (new schema), `query-planner-v4` (new prompt)
Every field is top-level. Arrays hold only strings or integers. There is no object inside the root.

```json
{
  "schemaVersion": "query-planner-output-v2",
  "operations": ["DIRECT_COAUTHORS"],
  "researcherNames": ["Carla Cobb"],
  "rankingMetric": null,
  "resultLimit": null,
  "windows": ["2020-2021"],
  "topics": [], "institutions": [], "venues": []
}
```
- **`windows`:** strings `"YYYY-YYYY"` (the local schema keeps a `pattern`). This replaces the array of objects.
- **`targets` is removed.** The decoder builds one core `OperationTarget` per operation that needs one:
  - operations that take names (SHORTEST_PATH, COMMUNITY_COMPARISON, DIRECT_COAUTHORS, COMPONENT_LOOKUP, MAXIMUM_TEAM_SIZE, TEMPORAL_COMPARISON) take the plan's `researcherNames`;
  - RESEARCHER_RANKING takes `rankingMetric` and `resultLimit`;
  - BRIDGE_RANKING takes `BRIDGE`, plus `resultLimit` if one is given;
  - DIRECT_COAUTHORS takes `resultLimit` if one is given.
- **Trade-off:** two name-taking operations in one question can no longer have **different** name sets. That shape is not in the benchmark or spike sets, which have at most one name-taking operation plus context filters such as TOPIC_FILTER. A plan that would need it is rejected with `PLAN_INVALID`, a fixed code.
- **Unchanged:**
  - the core `QueryPlan` wire, the validators, storage and services;
  - the existing name, year and topic grounding checks.
- **Impact by owner:**
  - rag-engineer: schema file, prompt v4, manifest, `PlannerOutput.decode`, fixtures and tests;
  - test-engineer: `tests/**` pins and the harness's plan field allowlist;
  - documentation-engineer: the contract mention of the planner output version;
  - service-engineer: one example re-pin.

### Synthesis: `answer-synthesis-output-v3` (new schema), `answer-synthesis-v5` (new prompt)
- `window` and `baseWindow` become strings `"YYYY-YYYY"` or `null`. This leaves claim items at most one level of arrays deep. Each claim item holds scalars and arrays of strings or integers.
- **Prompt:** "every claim lists every field; use null or [] when it does not apply".
- **This alone may not stop the omissions,** which look like a Nova behaviour (dropping not-applicable required fields) rather than a depth problem. A stronger option is **per-claim-type field sets**, which give smaller objects with few nullable fields: for example `coauthorClaims[]`, `metricClaims[]`, `pathClaims[]`, `contextClaims[]`. Each is an array of objects with only that claim type's fields. That is a larger change to the verifier mapping.
- **Not allowed:** the decoder filling missing fields with null. That would be the lenient parsing the human excluded.
- **Impact:** rag-engineer (schema, prompt, `AnswerSynthesisAgent` decode, the claim verifier mapping); test-engineer (benchmark part-2 synthesis fixtures, pins); service-engineer (example pins).

**Confidence (no live evidence yet):**
- planner flattening: **high** that `$.targets / string` disappears, and **moderate** that the plans pass, because the window and metric rules are simpler with top-level fields;
- synthesis with `window` as strings only: **low to moderate**;
- synthesis with per-claim-type sets: **moderate**.

## Haiku: still worth pursuing? Yes, as the lower-effort path to working planning and synthesis
- **Claude models on Bedrock support structured outputs** (`outputConfig.textFormat` with a JSON schema, constrained decoding). The structured-output guide says that with `type: [..., "null"]` "the model returns `null` for any field that it cannot fill". That addresses exactly the synthesis omissions. Claude also handles forced tool use with nested arrays of objects, which addresses the planner's stringified `targets`. Sources:
  - https://docs.aws.amazon.com/bedrock/latest/userguide/structured-output.html
  - https://docs.aws.amazon.com/bedrock/latest/userguide/claude-messages-structured-outputs.html
- Nova 2 Lite's model card lists structured outputs as **not supported**.
- **What the switch would take:**
  - **Configuration only, using the existing forced-tool path:** the Haiku switch-back is already a config and IAM variable (phase-13 D-02 item 1), and the `thinking` handling for Anthropic stays.
  - **Optional, for the strongest guarantee:** an `outputConfig.textFormat` path in `BedrockLlmPort` (storage-engineer).
- **Limits to check:**
  - at most 12 optional properties and 16 union-typed properties per schema. The planner schema has about 2 union-typed fields. The synthesis schema has 7 nullable fields, plus objects that need checking;
  - the first-use grammar compile can take up to about 90 s;
  - higher price per token than Nova 2 Lite;
  - **access is still denied** (the support case is open).
- **Recommendation:**
  1. Keep the Haiku case open.
  2. If access arrives, run one spike with Haiku before any schema change. It is configuration only, about USD 0.10 to 0.50 at Haiku prices (not verified).
  3. Start the planner flattening (high confidence, contained) only if Haiku is not available by the time it is needed.
  4. Hold the synthesis redesign until the Haiku question is settled.

## Follow-ups (backlog, not dispatched)
- **T01** planned validly but ended `NO_EVIDENCE` despite fixture data. The harness should record the evidence-stage reason (test-engineer), or rag-engineer checks the plan-to-resolver path for temporal plans.
- **B01** regressed from a valid plan (attempts 4 and 5) to `windows / Inconsistent` under v3. The new window rule wording may have encouraged splitting "2020 to 2023" into two windows (rag-engineer, prompt).
