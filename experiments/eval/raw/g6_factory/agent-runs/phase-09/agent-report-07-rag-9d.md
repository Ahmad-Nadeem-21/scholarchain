# Agent report 07: rag-engineer, step 9d (synthesis, verification, audit, retry, budgets) plus the T1 planner-grounding defect

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed; facts and counts as reported (sha256 prefixes, 16 hex).

**STATUS:** BLOCKED-ON human for the foreground `sbt check` gate only.

## 9c format re-check
`rag/scalafmtCheck` passed. `rag/Test/scalafmtCheck` failed on two 9c test files (`EvidenceBuilderAgentSpec.scala`, `HashingEmbedderFenceSpec.scala`); fixed by formatting only (`rag/Test/scalafmt`), then all checks passed.

## Files
- **Prompts:**
  - created: `prompts/runtime/answer-synthesis-v1.system.md` 8337831291104062, `prompts/runtime/answer-synthesis-v1.user.md` b655f0cf24c9064c, `prompts/schemas/answer-synthesis-output-v1.schema.json` 74c2b7e267fa0b7c;
  - modified: `prompts/runtime/manifest.json` 67c56588bd4264a5.
- **rag main, created:**
  - `answer/`: Abstentions 068e4a45c5419955, AnswerAssembler e9fc503df98ac987, AnswerSynthesisAgent fe6b7b148adde2f5, EvidenceRendering da5b42c5bcad7aae, SynthesisOutput 150d817e70ce7f83;
  - `pipeline/`: RetryPolicy 8f3e4ff5b8d9765d, QueryPipeline 76c36156e4c32113;
  - `verify/`: ClaimVerifier b012afe273351174, ClaimText 67b841a04cce521f, ValueCompare 59e7ddde6071160e, VerificationRules ec85d5a712bce60b.
- **rag main, modified:**
  - `plan/PlannerOutput.scala` d657fd1575b0fbc4: grounding fix;
  - `plan/QueryPlannerAgent.scala` 70717c121e19208c: attempt bound and notice from `RetryPolicy`, text unchanged;
  - `evidence/EvidenceBuilderAgent.scala` e84e643274aa74cb: `metricVersionRule` extracted;
  - `resolve/ResearcherResolver.scala` 901b28fad98b9555: doc only;
  - `graph/PathFinderAgent.scala` dffae0d8c9f80544: constant visibility;
  - `verify/MetricGuard.scala` 60a77a567b436e74: Bridge and KCore accept METRIC only; the detector catches "N-core" and "collaborators".
- **rag tests:**
  - created: `answer/{AnswerFx, AnswerSynthesisAgentSpec, AbstentionsSpec}`, `verify/{ClaimVerifierSpec, ClaimTextSpec}`, `PendingDecisionsSpec`, `plan/PlannerGroundingSpec`, `pipeline/{PipelineRig, QueryPipelineSpec}`;
  - modified: `PromptLibrarySpec`, plus two files reformatted only.
- No edits to `tests/**`, core or storage. LF endings everywhere.

## Results
- `rag/test`: 485 passed, 0 failed (33 suites; about 102 new).
- `crossModuleTests/testOnly ...PromptInjectionPlannerSpec`: 30 passed, 0 failed. The T1 defect test and its control both pass.
- `crossModuleTests/testOnly ...BenchmarkPart1Spec ...SparkVectorLoadQueryContractSpec ...ExecutorBackedResolverSpec`: 84 passed, 0 failed. TF01 still plans.
- rag format checks: `[success]`. Shell exit codes were not captured (output piped to `tail`); the sbt `[success]` lines are the evidence.

## Prompts
- `answer-synthesis-v1`, schema `answer-synthesis-output-v1`, `promptSha256` sha256:30573fe2c065d0a839cd5b631b0252a47175eb61067a752c9ae8b25d543551e3 (pinned).
- The planner prompt is unchanged (sha256:ea1c3dd0…c6ee).
- The schema is closed and has no reasoning field (checked at creation). Claim keys: claimType (15 values), text, evidenceIds, metric, metricVersion, value, window, researcherIds, pathNodes.

## Verification rules (about 40, `VerificationRules.All`)
- **Claim status** is the worst finding: CONFLICTING > UNSUPPORTED > PARTIALLY_SUPPORTED > VERIFIED.
- **Citation:**
  - a non-LIMITATION claim with no citation: UNSUPPORTED;
  - a fabricated evidence ID: UNSUPPORTED, or PARTIALLY_SUPPORTED;
  - only items shown to the model can be cited;
  - evidence text whose hash does not match: UNSUPPORTED.
- **Type fit:**
  - support from semantic evidence only, for a metric, edge or path claim: UNSUPPORTED (Phase 8 D-04 Q2);
  - COMMUNITY evidence for k-core, bridge or non-community metrics: UNSUPPORTED (n2);
  - a PATH claim needs PATH_RESULT with pathFound=true;
  - a NO_PATH claim needs PATH_SEARCH_BOUNDS;
  - NO_PATH_EXISTS needs the outcome that proves it.
- **Values:**
  - integers are compared exactly;
  - decimals are rounded half-up to the number of places shown;
  - a wrong value, window, metric version, rank order or hop order: CONFLICTING.
- **Text-number detector (m2):**
  - it reads digits, spelled-out counts with a count noun, "the 3-core", ordinals, years and year ranges;
  - an undeclared measure: UNSUPPORTED;
  - a measure that differs from the declared value: CONFLICTING.
- **Names and IDs:**
  - IDs, person names and quoted titles in the text must be in the cited evidence, or be a stored display name;
  - an unqualified "no path exists" without a search that proves it: UNSUPPORTED.
- **Overall status:**
  - no claims: UNSUPPORTED;
  - any CONFLICTING claim: CONFLICTING;
  - all claims VERIFIED: VERIFIED;
  - otherwise: PARTIALLY_SUPPORTED.
- **Answer assembly:**
  - PARTIALLY_SUPPORTED claims are weakened and labelled;
  - UNSUPPORTED and CONFLICTING claims are removed from the summary. They stay in `claims` with a placeholder and their rule codes;
  - code builds the summary, never model free text.

## Abstentions (deterministic, no model)
- The reasons are:
  - NeedsClarification, which lists the candidates with their IDENTITY_MATCH evidence IDs;
  - SameResearcher;
  - INSTITUTION_FILTER not supported;
  - EVIDENCE_OVER_BUDGET, EVIDENCE_REFUSED, NO_GRAPH_RETRIEVAL, NO_EVIDENCE and NO_CONTEXT_FOUND.
- "No path found" is a deterministic answer: "within these bounds ... does not show that no path exists".
- A mixed query labels the operations it did not answer.
- A full abstention ends the session FAILED. An audit is written once a plan exists.

## Audit
- **Fields:**
  - planHash, researcherIds, bundle and evidence IDs (a subset of the bundle), metricVersions, graphRunId;
  - stages RESOLVE, PLAN, RETRIEVE, SYNTHESIZE, VERIFY. Only PLAN and SYNTHESIZE carry model fields;
  - totalLatencyMs, verification status and counts, answerHash, abstentionReason (ASCII codes, at most 1024 bytes), provenance.
- The audit holds no text (tested).
- **Pipeline order:**
  1. begin, plan, recordPlan;
  2. resolve, retrieve, semantic, build;
  3. `EvidenceBundles.record`;
  4. synthesize or abstain, then verify;
  5. `AnswerResponse`, then recordAnswer or recordFailure;
  6. `QueryAudits.recordAudit`.

## T1 defect fix
- Topics, venues and institutions must match the question by lookup key at word boundaries. Failures: `TOPIC_NOT_IN_QUESTION`, `VENUE_NOT_IN_QUESTION`, `INSTITUTION_NOT_IN_QUESTION`.
- Defence in depth: brace, semicolon, backtick, backslash, angle-bracket and control characters are refused (`QUERY_SYNTAX_IN_VALUE`), even when the question contains them.

## Pending decisions, isolated
- Q-R1 is in `ResearcherResolverAgent.isAcceptedLinked`.
- Q-R2 is in `EvidenceChecks.metricVersionRule`.
- Both have named tests in `PendingDecisionsSpec`.

## Public types for T2
- `pipeline.QueryPipeline(...).run(QueryRequest): PipelineResult` (Answered, Abstained, Replayed, StoreFailed);
- `AbstentionAnswer`;
- `AnswerSynthesisAgent`, `ClaimVerifier`, `VerificationReport`;
- test helpers: `AnswerFx`, `CombinedPort`, `Rig`, `ReactiveLlm`, `PromptReading`.

## Risks (reported)
- **Prompt budget:** `runtime.prompt_budget_chars` defaults to 12000, and the synthesis system prompt alone is 5973 characters. At the default, typical bundles return SYNTHESIS_OVER_BUDGET; the tests use 60000. The planner shares the key.
- Coauthor-edge evidence carries IDs, not display names, so a claim that names a coauthor fails NAME_NOT_IN_EVIDENCE.
- The name and title detectors are lexical, so they fail closed.
- The synthesis prompt has not yet met a real model (9e).
- A store failure leaves the session in its last state (`StoreFailed`).
- There is no audit before a plan exists, and the audit's TTL is tied to its session's.

## Follow-ups
- **domain-engineer:**
  - a key for a total per-query token cap;
  - a separate synthesis prompt-budget key, or a higher default;
  - optionally, the vector run ID in `QueryAudit`;
  - optionally, `runtime.semantic_max_calls`.
- **service-engineer:** the prompt directory path, and the choice of answer archive.
- **storage-engineer (optional):** a key helper for answers.
