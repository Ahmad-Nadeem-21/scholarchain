# Agent report 39: service-engineer, work order services-v3 (Phase 15, change set 2: retrieval-evaluation route)

The orchestrator archived this final report from the subagent hand-back (lightly condensed; the wire additions are kept in full).

Results label (M5): FIXTURE. STATUS: BLOCKED-ON. BLOCKED-ON OWNER: domain-engineer (config key `services.evaluation_enabled`), then a one-line service-engineer follow-up.

## Summary
`POST /v1/evaluation/retrieval` exposes rag's RetrievalEvaluator as an authenticated, read-only route, disabled by default: `ServiceComposition.build(..., evaluationEnabled = false)` registers it only when true; when off the path is the ordinary 404 NOT_FOUND (no 403 anywhere reveals routes). Main passes `evaluationEnabled = false` (PENDING); WiringSpec forbids services main from reading the environment, so enabling needs the core key.

## Files (modules/services/)
Created: src/main/scala/scholarchain/services/evaluation/EvaluationRoute.scala; src/test/scala/scholarchain/services/EvaluationSpec.scala (13 tests); src/test/resources/examples/evaluation-disabled.json, evaluation-retrieval-invalid-k.json, evaluation-retrieval-fused.json.
Modified: ServiceComposition.scala (evaluationEnabled, evaluation bounds, shared builder val, conditional route); Main.scala (evaluationEnabled = false, PENDING comment); http/ApiError.scala (new `UpstreamFailed`, 502); query/QueryModel.scala (`decode`, `checkQuestion` private -> private[services]); test TestKit.scala (`plan` public; Rig evaluation, vectorHits, plannerReplyFn; HitVectorPort, HitTexts); ExamplesSpec.scala (scenario `evaluation`; 3 new required examples); examples explain-completed.json, job-result-completed.json, query-answered.json re-pinned for drift from rag's in-progress working-tree prompt changes (answer-synthesis-v5 -> v6, query-planner-v4 -> v5, explain planHash/answerHash) — live responses were the reference; /v1/query wire format unchanged.

## Commands (output seen by the agent)
EvaluationSpec: first 11/14, then 14/14. Combined format + test run left one example mismatch (fixed). Final `sbt -batch -Dsbt.server.forcestart=true "services/test" "services/scalafmtCheckAll" "services/Test/scalafmtCheck"`: exit 0; Total 202; Suites 14, aborted 0; succeeded 202, failed 0; three [success]. An earlier full run had one failure in an existing test ("a tampered bundle is 500 INTEGRITY_FAILURE, a down store is 503, a hanging store times out": 202 instead of 200 under the 100 ms sync-wait) that passed on immediate rerun — apparent pre-existing timing flake, not investigated.

## Gate status
Thin routes PASS; trace IDs on errors PASS (assertTypedError); no secrets in responses PASS (no key secret, ARN, Neptune host, Bearer text, downstream error text); examples match contract tests PASS; end-to-end fixture retrieval path PASS (planner and scripted-plan paths, three modes in one call); sbt check NOT RUN.

## Domain key requested
`services.evaluation_enabled`, boolean, default false in reference-v1.yaml (add to ReferenceValueAllowed; appended after the Phase 15 keys), env `SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED`, exactly lowercase true/false (ConfigError names key and variable, never the value), typed `ServicesSettings.evaluationEnabled: Boolean`, not required, services profile only. Follow-up: Main uses `cfg.services.evaluationEnabled` + config-to-composition test.

## Wire additions
`POST /v1/evaluation/retrieval`, permission `query`, same bearer-key auth as /v1/query. Body strict UTF-8 JSON with fields question (the /v1/query rules and bound), modes (non-empty, non-repeating GRAPH_ONLY/VECTOR_ONLY/FUSED), k (required whole number, <= query.max_graph_limit), plan (optional planner-output-v2 object, passed as compact JSON); 413/415 from the shell; no Idempotency-Key (read-only; tests assert no Dynamo put/update, no object putIfAbsent, zero synthesis calls). 200: `{"schemaVersion":"retrieval-evaluation-response-v1","results":[...]}` one entry per mode in request order with mode, k, queryId, planOrigin, planHash, operations[{operation,status}], graphRunId, vectorRunId, snapshot, resolvedResearcherIds, abstentionReason, evidenceTotal, evidence[{rank,evidenceId,evidenceType,evidenceKind,side,role,score,scoreKind}], researchers/works/summaries {kind,total,truncated,items[{rank,id,kind,side,score,scoreKind,evidenceIds}]}, metricVersions, semantic{upstream,servedCalls,failedCalls,skippedCalls,withheldItems,droppedItems,modelMismatch}. Question text never echoed.
| Failure | Status | Code |
|---|---|---|
| EVAL_INVALID_REQUEST, EVAL_PLAN_REJECTED, parse/validation | 400 | VALIDATION_FAILED, or INVALID_JSON |
| PLANNER_* | 502 | new UPSTREAM_FAILED |
| EVIDENCE_BUILD_FAILED | 502 | UPSTREAM_FAILED (fixed message) |
| GRAPH_UNAVAILABLE | 503 | DOWNSTREAM_UNAVAILABLE, Retry-After |
| EVAL_TIMED_OUT | 504 | TIMEOUT |
Auth failures 401/403 as other routes. UPSTREAM_FAILED (502) is new to the error model (only this route). Deadline `min(runtime.stage_timeout_ms * 4 * 3, services.request_timeout_ms)`; 504 if the request deadline is used up before evaluation. Dependencies: EvaluationRoute -> EvaluationService -> RetrievalEvaluator(planner, PortRefresher, SemanticContextAgent, EvidenceBuilderAgent, RuntimeLimits, snapshot, bounds, clock.nanoTime) — the pipeline's own instances; no synthesis agent, no Dynamo/object stores. No IAM change (api task already holds planner/embedding model calls, graph read, vector read). Enable (`SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED=true`) only in experiment sessions, after the domain key and Main follow-up.
Routing: test-engineer D-10 contract additions (path, response shape, UPSTREAM_FAILED, three examples); documentation-engineer (route, key/env var, status table).
