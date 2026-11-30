# ScholarChain API reference (version 1)

Author: documentation-engineer. Final version for Phase 17, 2026-11-29. The route table (method, path, permission, the `Idempotency-Key` requirement on `POST /v1/query`) was re-checked on 2026-11-29 against the route classes in `modules/services/src/main/scala/scholarchain/services/` (`val method`, `val pattern`, `val auth`, and the registration list in `ServiceComposition.scala`): 11 routes, all matching section 2. The line numbers in the "Defined at" column and in the body text were written on 2026-11-20 and were **not** re-verified, so they may have drifted (several line numbers elsewhere in the repository did). Status codes and bodies come from reading the sources, not from a running service. Section 10 states which routes were exercised on AWS and which only by FIXTURE tests.

Typed route definitions of the contract examples live under `modules/services/src/test/resources/examples` (named in `query/QueryModel.scala:107`); UNVERIFIED: the example files themselves were not read for this draft.

## 1. Conventions

| Item | Behaviour | Source |
|---|---|---|
| Base | The API is on the internal load balancer only (no public ingress). The ALB forwards `/v1/*`, `/healthz` and `/readyz`. `/metrics` is never routed by the ALB. | `infra/terraform/README.md`, "Access path" |
| Authentication | `Authorization: Bearer <api key>`: exactly one header, exactly `Bearer <token>`. Missing, malformed or unknown: 401 with `WWW-Authenticate: Bearer realm="scholarchain"`. A valid key without the route's permission: 403. If the key store cannot be read: 503 `DOWNSTREAM_UNAVAILABLE`. | `http/ApiServer.scala:234-258`, `:356`; `auth/ApiKeyAuth.scala:104-108` |
| Permissions | `query`, `read`, `audit`, `metrics`. A key lists the permissions it holds; each route names one. | `auth/ApiKeyAuth.scala:8-18` |
| Key store | A Secrets Manager secret of the form `{"keys":[{"keyId","sha256","permissions":[...]}]}`: it holds SHA-256 hashes, never a key's secret half. Between 1 and a fixed maximum of keys. | `auth/CachedApiKeyStore.scala:13-27` |
| Caller identity | Derived from the verified key ID, never from client input. | `auth/ApiKeyAuth.scala:23-27` |
| Content type | Body routes need `Content-Type: application/json` (optionally `; charset=utf-8`, no other parameter): else 415. | `http/ApiServer.scala:289-312` |
| Body size | Larger than `services.max_request_body_bytes`: 413, refused before the body is read when `Content-Length` says so, and while reading otherwise. | `http/ApiServer.scala:294-304` |
| Query string | Only the route's declared parameters, none repeated: else 400 `VALIDATION_FAILED`. | `http/ApiServer.scala:262-282` |
| Unknown path | 404 `NOT_FOUND`. Known path, wrong method: 405 with `Allow`. | `http/ApiServer.scala:185-194` |
| Request headers read | `Authorization`, `Content-Type`, `Idempotency-Key` (query route), `X-Request-Id` (used when well formed), `traceparent` (used when well formed). | `http/ApiServer.scala:130-133`; `ServiceBasics.scala:20-32` |
| Response headers | `Content-Type`, `X-Request-Id`, `X-Trace-Id`, `traceparent`, `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`; `Idempotent-Replay: true` on a stored replay; route-specific `Location`, `Retry-After`, `Allow`, `WWW-Authenticate`. | `http/ApiServer.scala:366-375` |
| Concurrency | At most `services.max_concurrent_requests` run at once, as many wait; a request that finds both full gets 503 `OVERLOADED` at once. `/healthz` is answered even then. | `http/ApiServer.scala:59-65`; `ops/OpsRoutes.scala:68-74` |
| Deadline | Each request has `services.request_timeout_ms`. | `http/ApiServer.scala:66-70` |

### Error body

Every failure has the same body (`http/ApiServer.scala:384-394`). `message` is a fixed text plus, at most, detail composed by code from field names and configured numbers. It never echoes request content, a secret, a stack trace or a downstream error.

```json
{ "error": { "code": "VALIDATION_FAILED", "message": "...", "traceId": "...", "requestId": "...", "queryId": "..." } }
```

`queryId` appears only when one exists.

### Error codes (the closed set, `http/ApiError.scala:11-67`)

| Code | HTTP | Meaning |
|---|---|---|
| `INVALID_JSON` | 400 | body is not valid (strict) JSON or not strict UTF-8 |
| `VALIDATION_FAILED` | 400 | the request failed validation (also: missing `Idempotency-Key`, bad ID, bad window, bad query parameter) |
| `UNAUTHORIZED` | 401 | a valid bearer API key is required (`WWW-Authenticate: Bearer`) |
| `FORBIDDEN` | 403 | the key lacks the route's permission |
| `NOT_FOUND` | 404 | no such resource (also: another principal's resource, and an unregistered evaluation route) |
| `METHOD_NOT_ALLOWED` | 405 | wrong method for the path (`Allow` header) |
| `IDEMPOTENCY_CONFLICT` | 409 | the `Idempotency-Key` was used with a different request |
| `EXPIRED` | 410 | the caller's own resource passed its retention |
| `PAYLOAD_TOO_LARGE` | 413 | body too large |
| `UNSUPPORTED_MEDIA_TYPE` | 415 | not `application/json` |
| `UNSUPPORTED_CONSTRAINT` | 422 | the question uses a constraint this release never answers (for example an institution filter) |
| `WINDOW_NOT_SERVED` | 422 | the served graph run does not cover the requested window |
| `INTEGRITY_FAILURE` | 500 | stored data failed its integrity check and was not served |
| `INTERNAL` | 500 | the service failed to handle the request |
| `UPSTREAM_FAILED` | 502 | a model or evidence-building step failed (retrieval evaluation only) |
| `OVERLOADED` | 503 | at capacity; `Retry-After` set (1 second unless the failure says otherwise) |
| `DOWNSTREAM_UNAVAILABLE` | 503 | a dependency is unavailable or its breaker is open; `Retry-After` set |
| `TIMEOUT` | 504 | the request's own deadline ran out |

`Retry-After` on a 503: the failure's own value, else one breaker-open period (`http/ApiServer.scala:333-340`).

## 2. Route table

| Method | Path | Permission | Async | Defined at |
|---|---|---|---|---|
| GET | `/healthz` | none | no | `ops/OpsRoutes.scala:63-76` |
| GET | `/readyz` | none | no | `ops/OpsRoutes.scala:82-100` |
| GET | `/metrics` | `metrics` | no | `ops/OpsRoutes.scala:106-113` |
| POST | `/v1/query` | `query` | sync, or job (202) | `query/QueryRoute.scala:32-59` |
| GET | `/v1/jobs/{jobId}` | `query` | job state | `query/Jobs.scala:265-274` |
| GET | `/v1/jobs/{jobId}/result` | `query` | job result | `query/Jobs.scala:289-310` |
| GET | `/v1/evidence/{evidenceId}` | `read` | no | `evidence/EvidenceRoute.scala:84-107` |
| GET | `/v1/graph/nodes/{nodeId}` | `read` | no | `graph/GraphRoutes.scala:188-210` |
| GET | `/v1/graph/nodes/{nodeId}/neighbors` | `read` | no | `graph/GraphRoutes.scala:227-250` |
| GET | `/v1/explain/{queryId}` | `audit` | no | `explain/ExplainRoute.scala:185-194` |
| POST | `/v1/evaluation/retrieval` | `query` | no | `evaluation/EvaluationRoute.scala:202-214`; registered only when `services.evaluation_enabled` is true (env `SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED`, default false), else 404 |

## 3. Operations routes

### `GET /healthz`

Liveness. 200 `{"status":"alive"}`. Touches no port, store or model, so a dependency outage never restarts a healthy task. Served even when the worker pool is full (`servedWhenOverloaded`). No credentials.

### `GET /readyz`

Readiness. 200 `{"status":"ready"}`, or 503 `{"status":"not_ready","notReadyCodes":[...],"traceId":"...","requestId":"..."}`. The body holds nothing else about the deployment (no run ID, model name, endpoint or version). The readiness checks include an open graph breaker and unloaded runtime prompts (`ops/OpsRoutes.scala:50-57`); the full set of codes: UNVERIFIED. No credentials. Per the Phase 14 runbook the api `/readyz` returns 503 until the graph and vector run pointers are open (README, "Order matters in one place").

### `GET /metrics`

Prometheus text (`text/plain; version=0.0.4; charset=utf-8`). Needs a key with `metrics`. Not routed by the ALB; reachable only inside the VPC directly on the task port.

## 4. `POST /v1/query`

Request headers: `Authorization`, `Content-Type: application/json`, **`Idempotency-Key`** (required; missing gives 400 `VALIDATION_FAILED` "The Idempotency-Key header is required.", `query/QueryRoute.scala:42-44`). A key that storage does not accept: 400 "Idempotency-Key is not acceptable." (`query/QueryService.scala:262`).

Request body (`query/QueryModel.scala:22-62`). Strict UTF-8 and strict JSON (no duplicate key, no trailing text, bounded depth), an object with only these fields:

| Field | Type | Required | Rule |
|---|---|---|---|
| `question` | string | yes | 1 to `services.max_question_chars` characters; no control character other than tab and line feed |
| `mode` | string | no | `"sync"` (default) or `"async"` |

`{"question":"x"}` and `{"question":"x","mode":"sync"}` are the same request for idempotency (`QueryModel.scala:24-28`).

Semantics (`query/QueryRoute.scala:13-31`):

| Status | Body | When |
|---|---|---|
| 200 | answer (`status: "ANSWERED"`) | an evidence-backed answer |
| 200 | `status: "ABSTAINED"` | the system cannot answer from its evidence (ambiguous name, no evidence, no path): a result about the data, not a fault of the request |
| 202 | job reference; `Location: /v1/jobs/{jobId}` | `mode: "async"`, or a sync run that outlasts `services.sync_wait_ms`, or a repeat of a key whose run is still going |
| 400, 401, 403, 409, 413, 415 | error body | see the error table |
| 422 `UNSUPPORTED_CONSTRAINT` | error body | the question uses a constraint never answered by this release |
| 503, 504 | error body | downstream unavailable or overloaded; `TIMEOUT` only when the request's own deadline was used before the run was accepted |

A repeat of the same key **and** the same body returns the stored result with header `Idempotent-Replay: true` and runs nothing. The same key with a different body is 409 `IDEMPOTENCY_CONFLICT`. A failed query answers `DOWNSTREAM_UNAVAILABLE` with the text "The query failed; use a new Idempotency-Key to try again." (`query/QueryService.scala:149`).

Answer shape (`query/QueryModel.scala:125-150`):

```json
{
  "queryId": "...",
  "status": "ANSWERED",
  "verificationStatus": "...",
  "summary": "...",
  "claims": [
    { "claimId": "...", "text": "...", "evidenceIds": ["..."],
      "verificationStatus": "...", "uncertainty": null }
  ],
  "evidenceIds": ["..."],
  "evidenceBundleId": "...",
  "limitations": ["..."],
  "provenance": { "runId": "...", "snapshot": "...", "promptVersion": null, "modelVersion": null }
}
```

`limitations` is computed from summary lines that start with a fixed label (`Limitation:`, `Not answered:`, `Uncertainty:`, `Missing evidence:`, `Withheld, not stated as fact:`) (`QueryModel.scala:114-123`). The value sets of `verificationStatus` and `uncertainty`: UNVERIFIED.

Abstention shape (`QueryModel.scala:156-168`):

```json
{ "queryId": "..." , "status": "ABSTAINED",
  "abstention": { "reasonCode": "...", "summary": null, "evidenceBundleId": null } }
```

`summary` is null on a replay (storage keeps the reason code, not the text). A reason code that is documented in this repository: `PLANNER_OUTPUT_REJECTED` for mixed-researcher questions ([limitations](limitations.md)); the full list of reason codes: UNVERIFIED.

Job reference (202) shape (`QueryModel.scala:170-181`): `{"queryId": ..., "jobId": "...", "status": "<phase>", "links": {"job": "/v1/jobs/{jobId}", "result": "/v1/jobs/{jobId}/result"}}`. `queryId` is null until the session exists.

## 5. Jobs

`jobId` is the session ID, derived from (principal, `Idempotency-Key`) by storage. Another principal's job is 404, the same answer as a missing one.

### `GET /v1/jobs/{jobId}` (permission `query`)

200 with (`query/Jobs.scala:198-215`):

```json
{ "jobId": "...", "queryId": null, "status": "QUEUED|RUNNING|COMPLETED|FAILED",
  "stage": null, "createdAt": "<ISO-8601>", "updatedAt": "<ISO-8601>",
  "links": { "job": "...", "result": "..." },
  "expiresAt": "<ISO-8601, when present>", "error": { "code": "...", "reasonCode": "..." } }
```

`error` appears only when the job failed. Status codes: 400 malformed ID, 401, 403, 404, 410 for the caller's own job past its retention (`Jobs.scala:259-264`). Phase wire values: `QUEUED`, `RUNNING`, `COMPLETED`, `FAILED` (`modules/storage/.../dynamodb/QuerySession.scala:56-60`).

### `GET /v1/jobs/{jobId}/result` (permission `query`)

| Job state | Response |
|---|---|
| COMPLETED | 200 with the answer, as `POST /v1/query` returns it (read back from the stored answer and checked against its recorded hash) |
| QUEUED or RUNNING | **202** with the job view and `Retry-After: 1`. 202 rather than 409 because nothing is wrong with the request: one client rule (retry on 202) covers the query and the poll. |
| FAILED | the typed failure (422 `UNSUPPORTED_CONSTRAINT`, 503 `DOWNSTREAM_UNAVAILABLE`) when the stored reason is an error, or 200 `ABSTAINED` when the system could not answer from the evidence |
| other | the errors of the status route |

(`query/Jobs.scala:276-310`.)

## 6. `GET /v1/evidence/{evidenceId}` (permission `read`)

Reads the evidence through the caller's own recorded sessions, so a caller sees evidence only through a bundle one of its own sessions created (`evidence/EvidenceRoute.scala:64-69`).

- 200: the item with its provenance (source dataset, source record ID, snapshot, run ID, schema and policy versions, content hash, as present), the source URI, the graph path or the text pointer, and the supporting text cut at `rag.semantic_max_item_chars`. The exact field names: `evidence/EvidenceRoute.scala:30-62` (UNVERIFIED: not transcribed here).
- 400: the ID is not an evidence ID (checked before any port call).
- 404: no such evidence, or evidence only another principal holds.
- 410 `EXPIRED`: the caller's own evidence whose session passed its retention. Storage removes expired items later, so the same URL answers 404 afterwards; a client treats both as gone.
- 500 `INTEGRITY_FAILURE`: the stored bundle failed a hash or consistency check.
- 503 `DOWNSTREAM_UNAVAILABLE` with `Retry-After`.

## 7. Graph routes (permission `read`)

Both routes serve a window that the loaded graph run covers; otherwise 422 `WINDOW_NOT_SERVED`. Parameter rules (`graph/GraphRoutes.scala:41-87`):

| Parameter | Rule |
|---|---|
| `nodeId` (path) | a researcher ID (anchored scheme); else 400 "The ID is not a researcher ID." |
| `window` | `YYYY-YYYY` with the start year first; else 400 |
| `limit` | whole number from 1; absent gives `services.graph_page_default`; above `services.graph_page_max` is capped at the maximum; zero, negative and non-numeric are 400 |
| `edgeType` | only `COAUTHORED_WITH` (also the default) |
| `cursor` | opaque, 1 to 1024 printable ASCII characters, passed to the port unchanged; a cursor that is not this node's, window's or run's, or that was altered, is refused (400) |

### `GET /v1/graph/nodes/{nodeId}[?window=YYYY-YYYY]`

One researcher with identity facts and the metrics of the served windows, or of the one window named. 200 body: `GraphJson.node` (`graph/GraphRoutes.scala:97-150`; includes `metrics` and `links.neighbors`). 404 when the graph holds no such researcher. Accepted query parameter: `window` only.

### `GET /v1/graph/nodes/{nodeId}/neighbors?window=&limit=&cursor=&edgeType=`

One page of the coauthors of a researcher in one window. `window` is **required**. Depth is fixed at 1 (there is no depth parameter; an unknown parameter is 400). 200 body (`graph/GraphRoutes.scala:165-182`):

```json
{ "nodeId": "...", "edgeType": "COAUTHORED_WITH", "window": "YYYY-YYYY", "depth": 1,
  "limit": 0, "runId": "...", "neighbors": [ ], "next": "<cursor, present only when another page exists>" }
```

The element shape of `neighbors` (`GraphJson.neighbor`): UNVERIFIED: not transcribed.

## 8. `GET /v1/explain/{queryId}` (permission `audit`)

`queryId` is the incarnation query ID (`qi:` prefix) from the query response, not the job ID. Returns how the answer was made, from stored records only: the plan reference (plan version and hash, operations, windows, graph, vector and path-depth limits, run ID, snapshot), the stages that ran (latency, retry count, input and output tokens, model ID and version, prompt version, output schema version), the evidence IDs with retrieval scores, claim counts and verification status. It never returns the question, a prompt, a model's raw output or any reasoning. While a query still runs, `audit` is null (`explain/ExplainRoute.scala:30-100`, `:169-184`).

Errors: 400 malformed ID; 404 for another principal's query, an unknown ID, a legacy `qs:` ID and an expired query (410 cannot be given without revealing that it existed); 500 `INTEGRITY_FAILURE`; 503.

## 9. `POST /v1/evaluation/retrieval` (permission `query`; off by default)

A read-only experiment endpoint. For each retrieval mode it returns the ranked researcher, work and summary IDs the tier retrieves for a question, with ranks, scores, operation notes and provenance (plan hash, run IDs, snapshot). It writes nothing, calls no synthesis model, needs **no** `Idempotency-Key`, and does not repeat the question in the response (`evaluation/EvaluationRoute.scala:188-201`). When `services.evaluation_enabled` is false the route is not registered, so the path answers the same 404 as any unknown path.

Request body (`EvaluationRoute.scala:29-80`), strict JSON, only these fields:

| Field | Type | Required | Rule |
|---|---|---|---|
| `question` | string | yes | same rules as `/v1/query` |
| `modes` | array of strings | yes | non-empty, no repeats, from the retrieval modes (`GRAPH_ONLY`, `VECTOR_ONLY`, `FUSED`, per the route comment) |
| `k` | whole number | yes | at least 1; the evaluator applies its configured maximum |
| `plan` | object | no | a scripted planner-output document (planner-output-v2) used instead of the planner |

Response: schema version `retrieval-evaluation-response-v1` (`EvaluationRoute.scala:85-86`). Errors map as follows (`EvaluationRoute.scala:170-177`): invalid request or rejected plan 400; planner or builder failure 502 `UPSTREAM_FAILED`; graph unavailable 503; timeout 504.

## 10. Reproducing a call

The smoke test script exercises these routes with the checks `healthz`, `readyz`, `auth-required`, `metrics-not-routed`, `query-answered`, `claim-evidence`, `idempotent-replay`, `idempotency-conflict` and `missing-idempotency-key`, plus `graph-node` and `graph-neighbors` when `SCHOLARCHAIN_SMOKE_NODE_ID` is set (`scripts/smoke-test.sh` lines 43-44 and 75-76) (README, "Step 10"; `scripts/smoke-test.sh --help`). Examples with placeholders are in the [README](../README.md#api-query-examples). The only live results are the Phase 14 AWS-FIXTURE smoke runs, summarised below.

### Which routes were exercised on AWS

Source: [`reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md`](../reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md), the smoke-test section, lines 98-121 (two valid smoke runs, windows 2020-2021 and 2022-2023, on the committed synthetic fixture: AWS-FIXTURE). No route was exercised with real data on AWS. The stack was torn down afterwards, and no deployment is running now.

| Route | Exercised on AWS (AWS-FIXTURE, Phase 14)? | Result as recorded |
|---|---|---|
| `GET /healthz` | yes (`healthz`) | PASS 200, both windows |
| `GET /readyz` | yes (`readyz`) | PASS 200, both windows |
| `GET /metrics` | only that the ALB does not route it (`metrics-not-routed`) | PASS 404. The authenticated `/metrics` was never called on AWS |
| 401 without a key | yes (`auth-required`) | PASS 401 |
| `POST /v1/query` | yes (`query-answered`, `claim-evidence`, `idempotent-replay`, `idempotency-conflict`, `missing-idempotency-key`) | `query-answered` FAIL (ABSTAINED) and `claim-evidence` FAIL ("no usable evidence id on claims"), a known issue recorded as D-07. `idempotent-replay` PASS (200 with `Idempotent-Replay: true`), `idempotency-conflict` PASS (409), `missing-idempotency-key` PASS (400). So no evidence-backed answer was ever returned on AWS |
| `GET /v1/graph/nodes/{nodeId}` | yes (`graph-node`) | PASS 200, both windows |
| `GET /v1/graph/nodes/{nodeId}/neighbors` | yes (`graph-neighbors`) | PASS 200, 3 neighbors in each window, matching the fixture expectation |
| `GET /v1/jobs/{jobId}`, `GET /v1/jobs/{jobId}/result` | **no** (async mode was not part of the smoke checks) | none on AWS; FIXTURE tests only |
| `GET /v1/evidence/{evidenceId}` | **no** (the `claim-evidence` check failed before any evidence ID was available) | none on AWS; FIXTURE tests only |
| `GET /v1/explain/{queryId}` | **no, never exercised on AWS** | none on AWS; FIXTURE tests only |
| `POST /v1/evaluation/retrieval` | **no** (off by default) | none on AWS; the experiment E harness uses an offline path instead ([evaluation.md](evaluation.md) section 4.0) |

Provenance of the figures: the deployment report cites human-collected evidence files under `.ops/`, which are local and not committed. This table copies the report, and I did not re-read those files.
