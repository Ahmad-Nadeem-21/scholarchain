# Agent report 12: service-engineer, 10b (async, Jobs, Evidence, Graph, Explain, resilience, refresh)

The orchestrator archived this from the agent's final report on 2026-11-01. It is a summary, not a verbatim copy.

- **STATUS:** BLOCKED-ON human, only for the full `sbt check`. The agent wrote only under `modules/services/**`, added no dependency and made no AWS calls. Fakes live only in the test tree.
- **Files created (main):**
  - `resilience/{Resilience, GuardedPorts, PortRefreshScheduler}`
  - `query/Jobs`
  - `read/StoreReads`
  - `evidence/EvidenceRoute`
  - `graph/GraphRoutes`
  - `explain/ExplainRoute`
- **Files created (test):** Jobs, Evidence, Graph, Explain, Resilience, Refresh and Lifecycle specs, plus `SpecSupport` and 13 example JSON files.
- **Files modified (main):** composition, basics, `ApiError`, `ApiServer`, observability, ops routes, and the query service, model and route.
- **Files modified (test):** TestKit, Examples, Query, Unit and Shell specs.

## Results

- `sbt -batch services/test services/scalafmtCheck services/Test/scalafmtCheck "crossModuleTests/testOnly *ServicesFakeReferenceContractSpec *StoragePackageBoundaryContractSpec *AwsSdkConfinementContractSpec"` exited 0.
  - services: **130 passed, 0 failed**. By spec: Shell 19, Query 13, Unit 13, Examples 22, Jobs 12, Evidence 7, Graph 12, Explain 7, Resilience 16, Refresh 6, Lifecycle 3.
  - The three contract specs: 23 passed, 0 failed.
- LF endings OK.
- 14 intermediate failures were fixed without weakening any assertion. Two were real bugs:
  - ujson wrote a Long as a string;
  - explain could not show RUNNING.

## Routes

| Method | Path | Auth |
|---|---|---|
| GET | /healthz | public |
| GET | /readyz | public |
| GET | /metrics | metrics |
| POST | /v1/query | query, with Idempotency-Key |
| GET | /v1/jobs/{jobId} | query |
| GET | /v1/jobs/{jobId}/result | query |
| GET | /v1/evidence/{evidenceId} | read |
| GET | /v1/graph/nodes/{nodeId} | read, `?window` |
| GET | /v1/graph/nodes/{nodeId}/neighbors | read, `window` required, with `limit`, `cursor` and `edgeType` |
| GET | /v1/explain/{queryId} | audit |

## Status codes

New or changed in 10b:
- **202:** an async request, a sync request past `sync_wait_ms`, a repeat while the job runs, or an unfinished result (with `Retry-After: 1`).
- **410 EXPIRED:** only for the owner of the record. Every other caller gets 404.
- **422 WINDOW_NOT_SERVED.**
- **500 INTEGRITY_FAILURE.**
- **503:** now carries `Retry-After`.
- **504:** now only when the deadline passes before the request is accepted.

Missing records and another principal's records both get 404.

## Timeouts and resilience

- **Per-call timeout:** min(`runtime.stage_timeout_ms`, `request_timeout_ms`), on a bounded call pool.
- **Retries:** only idempotent reads that fail transiently, at most `retry_max_attempts`, with exponential backoff and a cap. Writes and model calls get one attempt.
- **Breakers:** five, for graph, vector, dynamo, objects and model. Each opens after the configured number of consecutive transient failures and lets one half-open trial through. An open breaker returns 503 with `Retry-After`.
- **Readiness:** `/readyz` reports not-ready (`GRAPH_BREAKER_OPEN`) while the graph breaker is open. Liveness is unaffected.
- **Metrics:** breaker state and counters for retries, timeouts and rejections.
- **Port refresh:** `PortRefreshScheduler` drives the refresh tick and can be stopped. Every graph or vector error is fed to `noteError`. `minStaleGapMs` comes from `services.stale_refresh_min_gap_ms`.

## Seams adopted

- The 10-1d keys drive `ServiceLimits`. The INTERIM 24 h constant is deleted.
- `ServicePorts.keys` is removed. Composition builds the keys with `RuntimeKeys.from(...)` and refuses to start on `Left`.

## Lifecycle test (`LifecycleSpec`, HTTP only)

1. Async POST.
2. Poll until COMPLETED.
3. Read the result: VERIFIED, with cited evidence.
4. Read every cited evidence ID through `/v1/evidence` and compare each with the stored bundle.
5. Call explain.
6. Read the graph nodes and the edge page.
7. Check that the stores agree.
8. Check that each model ran once.

## Risks and open items

- **The pipeline never calls `QuerySessions.recordStage`.** So `stage` is null, and RUNNING comes from the in-process JobBoard only. A job on another instance, or after a restart, reads as QUEUED until PLANNED. This needs rag-engineer.
- **Graph retries multiply.** The real Neptune port already retries, so attempts can reach 3×3. The adapter step must settle this.
- **Calls that time out may keep running** in the SDK. The breaker bounds the effect.
- **A tampered bundle gives 500 to every principal** that reads it. This is deliberate (fail closed).
- **Optional:** a `services.downstream_call_timeout_ms` key (domain-engineer).

## Orchestrator probe after 10b

On 2026-11-01, live tree, under the lock, with no agent running: `sbt -batch Test/compile services/test` exited 0. services: 130 passed, 0 failed. The whole-build test compile passed.
