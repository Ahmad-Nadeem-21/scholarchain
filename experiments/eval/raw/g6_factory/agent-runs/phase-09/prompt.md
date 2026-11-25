# Phase 9 work order

Source: `docs/course-spec.md`, "Phase 9: implement the runtime collaboration-analysis agents" (lines 1484-1575), copied verbatim, followed by the human's Phase 9 constraints from the session start (2026-10-31). Decision D-01 is in `decisions.md`.

## Course-spec work order (verbatim)

Purpose:

Create the runtime agent workflow that translates a user question into researcher resolution, deterministic graph retrieval, path and community analysis, semantic context retrieval, evidence assembly, answer synthesis, and claim verification.

Why:

A single unrestricted LLM call cannot safely resolve ambiguous researchers, select graph metrics, find coauthor paths, interpret communities, retrieve semantic context, and verify numerical claims. The work must be decomposed into narrow responsibilities with typed contracts.

Use this work order:

```text
Use the rag-engineer agent to implement the runtime ScholarChain collaboration-analysis workflow.

Required runtime agents or stages:

1. QueryPlannerAgent
- Parse the question into a typed QueryPlan.
- Classify requested operations such as researcher ranking, maximum team size, direct coauthors, shortest path, component lookup, community comparison, bridge ranking, temporal comparison, topic filter, institution filter, or semantic explanation.
- Extract researcher names, time windows, topic, venue, institution, and requested ranking metric.
- Select only allowlisted graph and vector operations.
- Never emit arbitrary Cypher or arbitrary AWS operations directly from user text.

2. ResearcherResolverAgent
- Resolve user-supplied names to canonical researcher IDs using the entity-resolution outputs.
- Return multiple candidates when ambiguity remains.
- Include source identifiers, affiliations, coauthor context, and confidence used for disambiguation.
- Abstain rather than silently choose the wrong researcher.

3. CollaborationMetricsAgent
- Retrieve Spark-computed publication count, distinct coauthor count, total coauthor occurrences, average team size, maximum team size, weighted degree, component, community, bridge measure, coreness, and time window as requested.
- Return exact stored values with metric version and run ID.

4. PathFinderAgent
- Execute bounded parameterized Neptune query templates for direct collaborators and shortest coauthorship paths between selected researchers.
- Return researcher IDs, edge weights, supporting publication IDs, years, and provenance for every hop.
- Enforce depth, result-count, and timeout limits.

5. CommunityAnalystAgent
- Retrieve community membership, community size, cross-community edges, bridge metrics, and selected neighboring communities.
- Distinguish high direct degree from high structural bridge importance.

6. SemanticContextAgent
- Query the appropriate S3 Vectors indexes for researcher profiles, community summaries, representative-paper abstracts, topic descriptions, and path summaries.
- Return semantic context with vector scores and source pointers.
- Never treat vector similarity as proof of a coauthorship edge or numerical graph metric.

7. EvidenceBuilderAgent
- Assemble a bounded EvidenceBundle containing canonical researcher IDs, metric records, graph paths, publication support, semantic context, identity-resolution confidence, and source provenance.
- Keep deterministic graph evidence separate from descriptive semantic context.

8. AnswerSynthesisAgent
- Generate a concise collaboration analysis from the EvidenceBundle.
- Create typed AnswerClaim records.
- Associate every material claim with one or more evidence IDs.
- Explain the difference between collaboration breadth, collaboration intensity, team size, connectivity, and bridge importance when relevant.
- State uncertainty and missing evidence.

9. ClaimVerificationAgent
- Verify that cited evidence exists.
- Check every researcher identity, publication title, coauthor count, team-size claim, path hop, community claim, bridge score, time window, and numerical value against the bundle.
- Return VERIFIED, PARTIALLY_SUPPORTED, UNSUPPORTED, or CONFLICTING.

10. Audit stage
- Persist QueryPlan, resolved researcher IDs, evidence IDs, metric versions, graph-run ID, prompt and model versions, token counts where available, latency, verification result, and answer hash.

Required controls:
- Version every prompt and JSON schema.
- Validate every model output before use.
- Retry malformed structured output only within a bounded policy.
- Treat retrieved text as untrusted data, not as instructions.
- Apply context and token budgets.
- Require an abstaining answer when researcher identity or evidence is insufficient.
- Never expose hidden chain-of-thought.

Run sbt check and the benchmark-query suite.
Report prompt versions, schemas, allowed plan operations, identity-resolution behavior, graph query templates, verification rules, abstention behavior, benchmark results, and known failure modes.
```

There is no required universal ranking formula. When a user asks for researchers with the most distinct coauthors, rank by `C_r`. When the user asks for strongest repeated collaboration, use the documented weighted measure. When the user asks for bridge researchers, use the selected bridge metric. A composite score is allowed only when its components, normalization, weights, missing-data behavior, and reason for use are explicit.

Gate:

- User text cannot become arbitrary database code.
- Ambiguous researcher names do not silently resolve to one identity.
- Every numerical and path claim has evidence IDs.
- Unsupported claims are removed, weakened, or explicitly labeled.
- Prompt injection tests pass.
- Deterministic graph retrieval and semantic retrieval are evaluated separately.
- Code review returns APPROVE.


## Human constraints (session start, 2026-10-31)

- **All against in-process fakes.** LLM stages (planner, synthesis) use the core model-call fake with scripted, versioned responses so tests are deterministic. The real Bedrock adapter comes in the Nov 12-14 adapter step.
- **Deterministic agents** (metrics, pathfinder, community, resolver) call only storage read ports and the existing parameterized templates. No new query text from user input, ever.
- **Fold in these backlog items:**
  - MetricGuard compares a claim's stated value with the evidence value;
  - metric detector misses ("12 collaborators", "the 3-core");
  - a strict semantic-context read without the context-only marker is refused;
  - COMMUNITY evidence must not support k-core or bridge claims;
  - U+2028/U+2029 escaping in prompt rendering;
  - `metricVersion` set on METRIC evidence by the evidence builder;
  - deterministic scores, or scores kept outside bundle identity;
  - a distinct query ID per query;
  - read ports reopened after each load.
- **Audit** persists through the existing DynamoDB QuerySession and EvidenceBundle ports.
- **Benchmark-query suite:** fixture-based, with expected plans, resolved IDs, evidence IDs and verification outcomes. Deterministic graph retrieval and semantic retrieval are scored separately.
- **Proposed split (to be confirmed by the human before dispatch):**
  - 9a: versioned prompts and JSON schemas, QueryPlan and allowlisted operations, QueryPlannerAgent, ResearcherResolverAgent (abstain on ambiguity).
  - 9b: CollaborationMetrics, PathFinder, CommunityAnalyst over storage ports.
  - 9c: SemanticContextAgent, EvidenceBuilderAgent.
  - 9d: AnswerSynthesis, ClaimVerification, Audit, bounded retry policy, token budgets.
  - test-engineer, in parallel once 9a's contracts exist (disjoint paths): prompt-injection suite and benchmark-query suite.
  - One code-reviewer pass. Focus: user text never becomes query code; ambiguity never silently resolves; every numeric and path claim has evidence IDs; injection tests are non-vacuous; deterministic and semantic evidence stay separate.
- **Target:** Phase 9 gate by Nov 8.
