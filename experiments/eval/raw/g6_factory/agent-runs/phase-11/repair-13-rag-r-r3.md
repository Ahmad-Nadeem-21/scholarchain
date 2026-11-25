# Repair 13: rag-engineer, R-R3 (D-C5 option A, step 3: the pipeline adopts the incarnation query ID)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE for rag.
- **Results:**
  - rag/test: 660 passed, 0 failed (45 suites).
  - scalafmt main and test: success.
  - Earlier runs had 109 failures, from fixtures with legacy IDs.
  - The final run printed two "unused import" warnings, not traced.
  - The CR check was not repeated.
  - No guard refusals.

## Change

`QueryPipeline` now takes the query ID only from `begin`'s session record (`rec.queryId`, the `qi:v1:` form). The plan, bundle, answer, audit, provenance and abstention all carry it. Session-keyed calls keep the session ID: recordStage, recordAnswer, recordAudit, get and recordFailure.

**API break, which services must adopt:**
- `QueryRequest.queryId` is renamed to `sessionId`, derived by `forSession`.
- `PipelineResult` has `sessionId`, and no longer has `queryId`.
- `Replayed(record)`.
- `StoreFailed(sessionId, queryId: Option[String], stage, error)`.

There is no prompt or schema change.

## Tests

- **Fixtures** moved to `qi:` IDs (7 specs). Pattern matches were updated for the new result shapes.
- **The P-3 probe** is now a D-05 probe: queryId != sessionId, the ID is a valid `qi:`, and a replay keeps the same ID.
- **New tests:**
  - two incarnations of one key (past the 3600 s retention): the same session ID, different query and bundle IDs, the same evidence IDs, and both answer;
  - the session ID is never used as a query ID;
  - another key gives different IDs;
  - EvidenceBuilder gives a different bundle for another `createdAt`;
  - StoreFailed carries both IDs.
- **Not moved:** stage-level fixtures that never reach a bundle keep `q-*` IDs.

## Services call sites to change (S-7)

- **`QueryService.scala`:**
  - `request.queryId` becomes `request.sessionId`, at `:251-336` and `:370-371`. Jobs and the board stay keyed by session ID. The `queryId` in 202 responses and errors comes from `SessionLookup.queryId`.
  - `:95`: compare `a.queryId == record.queryId`.
  - `:351-354`: StoreFailed has 4 fields now, and the board key is the session ID.
  - `:396-398`: the abstention failure and newKey receive the `qi:` ID.
  - `:405` and `:407`: the new StoreFailed and Replayed shapes.
- **`ExplainRoute.scala:67`:** emit `r.queryId`, not `r.sessionId`. Use `QuerySessions.lookupByQueryId` (S-6).
- **`EvidenceRoute.scala:42` and `QueryModel.scala:125`:** these pass the stored `qi:` ID through, which is correct. Their examples and tests are stale.
- **Services tests:**
  - `queryIdOf(principal, key)` (SpecSupport:17, QuerySpec:27);
  - JobsSpec, QuerySpec, ExplainSpec, JobFailureSpec and ResilienceSpec equate queryId with the session ID. They need a jobId/queryId split.
