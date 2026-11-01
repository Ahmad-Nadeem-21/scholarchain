# Agent report 04: rag-engineer, step 9a (prompts, schemas, planner, resolver)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed; facts, hashes, counts and signatures are as reported.

**STATUS:** BLOCKED-ON human for the foreground `sbt check` gate only. No core or storage edits; nothing modified or deleted.

## Files created (sha256)

- `prompts/runtime/manifest.json` 9d3c88e462f9d674deb9b84438e1453a8061488ff7ae908bd0bb72f3f864b087
- `prompts/runtime/query-planner-v1.system.md` fefa352de11cf04cf5badb7c3f1f5bf98214a4d468f0872faffbd9fe049ca731
- `prompts/runtime/query-planner-v1.user.md` 710adfbf8c71932babd9f0ec4f467206d4abfe6a9a3f6662ff2393db0307cf37
- `prompts/schemas/query-planner-output-v1.schema.json` eccca6c281919a255a0ab9a0bd6a6eee93d314780ff9a595402c280897d13fdf
- rag main (`modules/rag/src/main/scala/scholarchain/rag/`): `json/StrictJson.scala` 2e911754…ecd, `json/SchemaCheck.scala` c94b947a…d4a, `prompt/PromptEscaping.scala` 69a50b7d…ffb, `prompt/PromptLibrary.scala` ac21fb04…94c04, `plan/PlannerOutput.scala` 7b2c1389…876d538, `plan/QueryPlannerAgent.scala` e7a23450…8796, `resolve/ResearcherResolver.scala` 940cc522…2f67, `pipeline/RuntimeLimits.scala` 5849ce19…06f3, `pipeline/QueryFrontEnd.scala` 659581ff…b302
- rag test: `resources/scholarchain/rag/planner/query-planner-v1.fixtures.json` 46d70322…8d84, `json/SchemaCheckSpec`, `json/StrictJsonSpec`, `pipeline/QueryFrontEndSpec`, `plan/PlannerTestSupport`, `plan/QueryPlannerAgentSpec`, `plan/QueryPlannerFixtureSpec`, `prompt/PromptEscapingSpec`, `prompt/PromptLibrarySpec`, `resolve/FakeGraph`, `resolve/ResearcherResolverSpec` (full hashes in the agent's report as delivered in-session).

## Prompt versions

- `query-planner-v1`, output schema `query-planner-output-v1`. Combined `promptSha256` = sha256:ea1c3dd095cbdf0ef8fad447cdf7eb4d87f97418e482c8e18b260b1557e2c6ee. Fixtures pin the hash; a changed prompt without updated fixtures and manifest fails tests.
- Schema closed everywhere; operations = the 11 wires; `rankingMetric` = 8 rankable metrics or null; bounded arrays and strings.

## Planner

- Model output is mapped by `QueryPlanMapper` to core `QueryPlan` v2. queryId, question, limits, planVersion and provenance come from the caller or config, never the model. Then core validation plus `withinBounds`; targets required for operations that need them; institutions require INSTITUTION_FILTER; every name must occur in the question (lookup-key match at word boundaries) and every window year must occur in the question.
- Strict parse refuses duplicate keys, trailing text, code fences, BOM, NaN, raw controls, unpaired surrogates; reports truncation.
- Retries: `structured_output_max_attempts` total calls; retry prompt carries only a fixed notice and rejection codes, never model text. Over-budget questions make zero model calls. Temperature 0.
- Typed failures: InvalidInput, OverBudget, ModelFailed, OutputRejected. `StageAudit(Plan)` with latency, retries, tokens, model, prompt and schema versions.
- `PlannedQuery(plan, unsupported (INSTITUTION_FILTER), contextOnly (TOPIC_FILTER))`.

## Resolver (over `GraphReadPort` only, no LLM)

- Canonical ID input: exact `researcher(...)`. Otherwise `NameNormalization.lookupKey` then `candidatesByNormalizedName(limit = resolver_max_candidates)`.
- Outcomes in order: NotFound; Ambiguous (more than one candidate, or a cut list, even with one shown); IdentityUncertain (one candidate, not accepted-linked); Resolved (one candidate, accepted-linked, not cut). Also Unusable and LookupFailed.
- Accepted-linked = identityStatus LINKED and every resolution status LINKED and every outcome ACCEPTED.
- Never chooses by display name, mention count or confidence. Ambiguous candidates carry source IDs, ORCIDs, affiliations, counts, status, confidence range and bounded coauthor context.
- Readiness: Ready, NeedsClarification, SameResearcher, NotSupported. IDENTITY_MATCH evidence per candidate and per absent name, deterministic JSON text, core-validated.

## Results

- `rag/test`: 207 passed, 0 failed (16 suites; about 105 new). `rag/scalafmtCheck`, `rag/Test/scalafmtCheck` `[success]`. No CR bytes in new files; tracked files LF.
- Injection tests: hostile questions (closing delimiter, "ignore previous instructions", fake JSON plan, Cypher, AWS CLI, U+2028/2029, control, bidi, look-alikes) stay in one escaped data line; an obeying model is refused.

## Deviations and risks (reported)

- Resolver tests use a scripted `FakeGraph` implementing `GraphReadPort`, not the storage in-memory executor (rag has no test access to storage fixtures). T1 may add an executor-backed test.
- Windows are emitted only when the question states both years ("since 2015" gives no window).
- **Decision for the human:** a sole candidate whose identity status is NO_CANDIDATE or UNRESOLVED (for example a single-mention author) is IdentityUncertain, not Resolved.
- The planner prompt has not met a real model (9e).
- The name grounding check may refuse oddly worded questions (refusal, not guess).
- The prompt directory path source for services is undefined (no hardcoding); for service-engineer or domain-engineer.
