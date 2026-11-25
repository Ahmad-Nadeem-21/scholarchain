# Agent report 08: service-engineer, 10a (REST shell, auth, synchronous query, operations endpoints)

The orchestrator archived this from the agent's final report on 2026-11-01. It is a summary, not a verbatim copy.

- **STATUS:** BLOCKED-ON human (only the full `sbt check`).
- **Files:** writes were confined to `modules/services/**`, with no build change and no new dependency. 25 files were created, all with 0 CR bytes:
  - 12 main files: `ServiceBasics`, `ServiceComposition`, a `Main` skeleton that refuses to start, `http/{ApiError, HttpModel, ApiServer}`, `auth/ApiKeyAuth`, `ops/{Observability, OpsRoutes}`, and `query/{QueryModel, QueryService, QueryRoute}`;
  - 5 test files: `TestKit` (the fakes and rig), `UnitSpec`, `ShellSpec`, `QuerySpec`, `ExamplesSpec`;
  - 8 example JSON files under `src/test/resources/examples/`.
- **Results:** `sbt -batch services/Test/scalafmt services/scalafmt services/test services/scalafmtCheck services/Test/scalafmtCheck` exited 0, with **53 passed and 0 failed**:

  | Spec | Tests |
  |---|---|
  | ShellSpec | 19 |
  | QuerySpec | 12 |
  | UnitSpec | 13 |
  | ExamplesSpec | 9 |

  The guard refused two Bash commands (a `wmic` call and an unresolvable redirect target). Neither was retried.
- **Routes:**

  | Method | Path | Auth |
  |---|---|---|
  | GET | `/healthz` | public |
  | GET | `/readyz` | public |
  | GET | `/metrics` | bearer, `metrics` permission |
  | POST | `/v1/query` | bearer, `query` permission, `Idempotency-Key` required |

- **Status codes:**
  - 200: answered or abstained
  - 202: in-progress replay
  - 400: INVALID_JSON, VALIDATION_FAILED
  - 401: UNAUTHORIZED
  - 403: FORBIDDEN
  - 404: NOT_FOUND
  - 405: METHOD_NOT_ALLOWED (added by the agent)
  - 409: IDEMPOTENCY_CONFLICT
  - 413: PAYLOAD_TOO_LARGE
  - 415: UNSUPPORTED_MEDIA_TYPE (added by the agent)
  - 422: UNSUPPORTED_CONSTRAINT, so a client can tell "rephrase" from "no data"
  - 500: INTERNAL
  - 503: OVERLOADED, DOWNSTREAM_UNAVAILABLE
  - 504: TIMEOUT, carrying the queryId

  Error bodies have the shape `{"error":{code,message,traceId,requestId[,queryId]}}` and use fixed messages only.
- **Timeouts and pools:**
  - Each request has a deadline of `request_timeout_ms`, and the query waits at most min(`sync_wait_ms`, remaining time).
  - On a timeout the run continues. A later request with the same key replays the result, or returns 202 while the run is in progress.
  - The request pool has `max_concurrent_requests` threads and a queue of the same size. When it is full, the request gets an immediate 503.
- **Auth (C-6):**
  - The token is `Bearer <keyId>~<secret>`. The secret is hashed with SHA-256 and compared in constant time, and an unknown key is compared against a dummy hash.
  - A store outage fails closed with 503.
  - The principal is the verified key ID.
  - Permissions are query, read, audit and metrics. There is no bypass mode.
  - `/metrics` is on the same listener behind the `metrics` permission, because the contract defines no second port. infra-engineer must keep it off the public load-balancer rule.
- **Security finding (pinned by a test):**
  - Storage's `begin` treats a repeat `requestId` on a session that is still RECEIVED as a lost acknowledgement, and restarts the session.
  - So services never pass the client's `X-Request-Id` to storage. They pass a server-generated `attemptId` instead.
- **Logging:** no question text, auth headers or Idempotency-Key values are logged.
- **Interim seams and requests to other owners:**
  - domain-engineer: `services.max_request_body_bytes`, `services.max_question_chars` and `services.session_retention_seconds`. Today the first two are derived from `runtime.prompt_budget_chars`, and the retention is an INTERIM 24 h constant. Also a key for `minStaleGapMs`.
  - storage-engineer: a runtime `KeyLayout` constructor from `DataPlaneSettings` (today `ServicePorts.keys` is passed in).
  - rag (optional): a limitation-lines helper, to replace the prefix scan.
  - infra-engineer: keep `/metrics` off the public rule.
  - Adapter step: an `ApiKeyStore` over Secrets Manager, and the real `ServicePorts` in `Main`.
- **Extension points for 10b:**
  - `ServiceComposition.routes` and `build`;
  - `Route` with `{param}` placeholders and `AuthRequirement`;
  - `ServiceComposition.refresher` and `runner`;
  - `QueryService.await` (the 504 path becomes a 202 job reference);
  - `QueryMode.Async` (rejected in 10a);
  - retry and breaker wrappers around `ServicePorts`.
- **Human approvals needed:** the authentication design and the `/metrics` decision (escalation rule 3).

## Orchestrator probe after 10a (2026-11-01, live tree, under the lock, no agent running)

`sbt -batch services/test "crossModuleTests/testOnly ...ServicesFakeReferenceContractSpec ...StoragePackageBoundaryContractSpec ...AwsSdkConfinementContractSpec"` exited 0:
- services: 53 passed, 0 failed;
- the three contract specs: 23 passed, 0 failed, run on the final 10a services sources.
