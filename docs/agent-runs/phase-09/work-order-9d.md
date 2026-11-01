# Work order 9d (rag-engineer): AnswerSynthesis, ClaimVerification, Audit, retry policy, token budgets

Issued by the orchestrator, 2026-10-31.

You own modules/rag/** and prompts/**. A test-engineer may be running in parallel on tests/** (T1); do not touch tests/**, storage or core.

Read first: docs/agent-runs/phase-09/prompt.md (spec Phase 9 verbatim: AnswerSynthesisAgent, ClaimVerificationAgent, Audit stage, required controls), decisions.md (D-01, D-02, the Q-R1 note), agent-report-01 (core `QueryAudit`, `StageAudit`, `QueryStage`, `RuntimeBounds`), agent-report-03 (storage `QueryAudits.recordAudit/getAudit` and its rules), agent-report-04 (9a), agent-report-05 (9b, the evidence-ID scheme, `evidenceKind`, `pathFound`), agent-report-06 (9c, `EvidenceBuildResult`, `OperationStatus`), Phase 8 `decisions.md` backlog (m2, n2, Q1, the value-comparison item), existing `verify/MetricGuard.scala`, storage `dynamodb/QuerySession.scala` and `EvidenceBundle.scala`.

**First step:** run `rag/scalafmtCheck` and `rag/Test/scalafmtCheck` on the tree as you find it, and report the result. This is the 9c re-check that a stale lock blocked (repair-02). If it fails on a 9c file, fix the formatting only and say so.

Deliver:
1. **AnswerSynthesisAgent** over `LlmPort`.
   - Versioned prompt `prompts/runtime/answer-synthesis-v1.*` and closed output schema `prompts/schemas/answer-synthesis-output-v1.schema.json`, both added to the prompt manifest. Use 9a's prompt library, escaping (U+2028/U+2029, Phase 8 Q1) and strict JSON/schema checks.
   - The bundle is rendered into the prompt as delimited, escaped data with the untrusted-data frame. Retrieved text (titles, summaries, semantic context) is data, never instructions. The rendering is deterministic and fits `runtime.prompt_budget_chars`; over budget is a typed refusal or deterministic trimming of semantic context first, never of the graph evidence an answered operation needs.
   - The output is typed claims. Every claim has `claimType` (e.g. METRIC, RANKING, PATH, NO_PATH_WITHIN_BOUNDS, COMMUNITY, BRIDGE, KCORE, COMPONENT, IDENTITY, TEAM_SIZE, TEMPORAL, CONTEXT, LIMITATION), `text`, and `evidenceIds` (at least 1 for every material claim).
   - Mandatory structured declarations (Phase 8 m2): a numeric claim declares `metric`, `value`, `window` and `researcherIds`; a path claim declares its hop list; a community, bridge or k-core claim declares the researcher and the value.
   - No reasoning or chain-of-thought field anywhere. Any extra key is refused.
   - Explains breadth (C) vs intensity (W/T) vs team size (A/M) vs connectivity vs bridge importance when relevant, and states uncertainty and missing evidence.
   - Bounded by `runtime.synthesis_max_output_tokens`, temperature 0, `runtime.structured_output_max_attempts` total attempts with typed failures (as in 9a). The retry prompt never includes model text.
2. **Deterministic abstaining answers** (no LLM) when identity or evidence is insufficient, built from `OperationStatus` and resolver readiness:
   - NeedsClarification: lists the candidates with their IDENTITY_MATCH evidence IDs and asks the user to pick an ID.
   - INSTITUTION_FILTER: not supported (D-02 Q5).
   - EvidenceOverBudget, EvidenceRefused, NoEvidence.
   - Path not found: "no path within these bounds" citing the PATH_SEARCH_BOUNDS evidence; "no path exists" only for `NoPathExists`.
   - A mixed answer handles answerable operations normally and labels the abstaining ones.
3. **ClaimVerificationAgent**, deterministic, no LLM. For each claim:
   - cited evidence exists in the bundle;
   - evidence-type fit: numeric metric claims only from METRIC evidence of the declared metric; semantic or context-only evidence never supports a metric, edge or path claim (Phase 8 D-04 Q2); COMMUNITY evidence never supports k-core or bridge claims (Phase 8 n2); PATH claims only from GRAPH_PATH with `pathFound=true`, NO_PATH claims only from PATH_SEARCH_BOUNDS;
   - **value comparison** (Phase 8 backlog): the declared value equals the evidence value exactly for integers; for doubles use a documented rule (e.g. equal after the rounding shown in the text); metric version and window match;
   - **text-number detector** (m2): numbers and ordinal phrasings in claim text ("12 collaborators", "the 3-core", "co-wrote 5 papers", spelled-out numbers if cheap) must each match a declared value or a value in the cited evidence. An unmatched number makes the claim UNSUPPORTED or CONFLICTING;
   - researcher IDs, names, windows, publication titles or work IDs mentioned are present in the cited evidence; path hops match the GRAPH_PATH hop list in order;
   - result VERIFIED, PARTIALLY_SUPPORTED, UNSUPPORTED or CONFLICTING, with rules written down. Unsupported claims are removed, weakened or explicitly labelled in the final answer (choose and document). The overall status is computed deterministically.
   - Fold MetricGuard into this, or keep it as a component, but the gap "evidence exists but the value differs" must be closed and tested.
4. **Audit and pipeline.** An end-to-end `QueryPipeline` (rag) over the storage ports and in-process fakes:
   - `QuerySessions.begin` → plan → `recordPlan` → resolve → graph retrieval → semantic → evidence builder → `EvidenceBundles.record` → synthesis (or abstention) → verification → core `AnswerResponse` (`provenance.promptVersion` and `modelVersion` set) → `recordAnswer` (or `recordFailure` for a full abstention) → `QueryAudits.recordAudit`.
   - The `QueryAudit` has plan hash, researcher IDs, bundle ID, evidence IDs (only bundle IDs, per storage's subset rule), metric versions, graph run ID, per-stage `StageAudit` (latency, retries, tokens, model, prompt and schema versions), total latency, verification status and counts, answer hash, and an abstention reason of at most 1024 bytes.
   - Retrieved text never enters the audit.
   - The queryId is caller-supplied and distinct per query (D-02 Q7). The graph port comes from `GraphPortProvider` once per query.
5. **Bounded retry policy and token budgets.**
   - One shared bounded retry policy for structured outputs and transient model errors (planner and synthesis), from config.
   - Per-stage token bounds from config, recorded in the audit.
   - If a total per-query token cap is needed and no key exists, report it as a domain-engineer follow-up and do not hardcode one.
6. **Pending human decisions, isolated:** each current strict rule lives in one named place with a named test, so a decision flips it in one edit:
   - **Q-R1:** a sole NO_CANDIDATE or REJECTED_ONLY candidate is IdentityUncertain;
   - **Q-R2:** the zero-publications METRIC item without `metricVersion` is refused, and that operation abstains.
7. **Feature tests** in modules/rag/src/test/** with `DeterministicLlm`, scripted and versioned fixtures (pinned to the prompt hash, as in 9a). They cover:
   - a correct answer for each operation;
   - abstention paths;
   - a wrong value with valid evidence (CONFLICTING);
   - an undeclared number in text;
   - "the 3-core" backed by COMMUNITY evidence (refused);
   - a metric backed only by a vector hit (refused);
   - a fabricated evidence ID;
   - a fabricated researcher or title;
   - a path hop out of order;
   - "no path exists" claimed when only within bounds;
   - the hidden-reasoning key refused;
   - injection text inside retrieved summaries that tries to add claims or change values;
   - bounded retries and exhaustion;
   - token budget;
   - the full pipeline with audit persisted and read back (`getAudit`) on the in-memory store, plus an abstention pipeline;
   - the audit holds no text.

Rules:
- No new dependencies, no AWS, no real model calls. Bounds only from config.
- **sbt lock: run sbt only in the foreground, never from a background loop or background task** (repair-02: a finished agent's background loop held the lock). Form: `mkdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock && { sbt ...; rc=$?; rmdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock; }`. Never rmdir the lock unless your own mkdir just succeeded in that chain. If mkdir fails, use Metals tools and retry later in the foreground. If the lock has been held for more than 20 minutes with no sbt JVM running, report it in your final report and do not remove it.
- Final checks: `rag/test`, `rag/scalafmtCheck`, `rag/Test/scalafmtCheck`, LF endings (`git ls-files --eol`; new files 0 CR bytes, including prompts). The full `sbt check` is the human's gate: report BLOCKED-ON human for it if everything else passes.
- If you change a public type test-engineer may use (9a, 9b, 9c types), say so explicitly.
- Return the standard structured report (STATUS, OWNER, WORK ORDER, FILES CREATED/MODIFIED with sha256, COMMANDS RUN with exit codes, TEST RESULTS with counts, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE), plus:
  - prompt versions and hashes, and schema files;
  - the verification rules table;
  - the abstention behaviours;
  - the audit field mapping;
  - the public types for T2 (pipeline entry point, result types);
  - the known failure modes.
