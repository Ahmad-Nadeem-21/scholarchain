# Phase 10 human gate

Ratified by Ahmad (project architect), 2026-11-02.

> Provenance: this file was adopted from the orchestrator's draft by Claude (advisor chat) at Ahmad's request. Ahmad reviewed and approved it, and the ratification below is his decision.

## Verdict

**ACCEPTED.** Phase 10 exposes the runtime through RESTful microservices for the local scope, against in-process fakes. It covers:
- the Query API (sync and async), Jobs, Evidence, Graph exploration, Explain/audit, and `/healthz`, `/readyz` and `/metrics`;
- the supporting core, storage, rag and build changes.

The parallel infra track (12a Terraform) is **not** part of this acceptance. See "Infra track" below.

## Basis for acceptance

### Foreground gate (`gate-final.md`)

The human ran `sbt -batch clean check`, and the orchestrator verified it:
- EXIT=0, with a final `[success]` after 1454 s (Nov 2, 2:11:22 AM) and 0 `[error]` lines.
- 3891 tests passed, 0 failed, exactly 1 canceled (A7).

| Module | Tests passed | Status |
|---|---|---|
| core | 466 | |
| storage | 1119 | |
| rag | 644 | |
| services | 144 | new |
| crossModuleTests | 1128 | |
| entity resolution | 153 | unchanged |
| hadoop | 149 | unchanged |
| spark | 88 | unchanged |

The marker is FRESH and comes from this run (`verify-tests-ran.sh --check` gives rc=0).

### Code review

| Report | Verdict |
|---|---|
| `review-report-01.md` | REQUEST_CHANGES (majors F1, F2: a failed session write left a job unfinished and poisoned its Idempotency-Key) |
| `review-report-02-rereview.md` | **APPROVE** (F1 and F2 closed; 0 critical, 0 major) |

### Phase 10 gate checks (course spec)

| Gate check | Evidence |
|---|---|
| Routes do not embed retrieval algorithms | Routes parse, validate, authenticate and call application services. `ServicesRouteBoundaryContractSpec` allows the rag pipeline import in `query/QueryService.scala` only. Both reviews verified this. |
| Error responses include trace IDs | Every error body is `{"error":{code,message,traceId,requestId[,queryId]}}` with fixed text. Checked in ShellSpec and T1. |
| Health checks do not expose secrets | `/healthz` returns `{"status":"alive"}`. `/readyz` returns closed codes only. Covered by the health-secret tests in services and T1. |
| Request and response examples match contract tests | 22 example files under `modules/services/src/test/resources/examples`. `ExamplesSpec` (services) and T1's `ServicesContractSpec` each derive the checks independently. |
| An end-to-end API test reaches an evidence-backed answer with bounded fixtures | services `LifecycleSpec` and T1's `ServicesLifecycleSpec`: POST, then job, then result (VERIFIED), then every cited evidence ID, then explain. |

### AWS

- No AWS resource was created, and no AWS or model call was made.
- Terraform: `fmt` and `validate` only.

## Report items from the course spec

### Route table

| Method | Path | Auth |
|---|---|---|
| GET | /healthz | public |
| GET | /readyz | public |
| GET | /metrics | `metrics` permission |
| POST | /v1/query | `query` permission; Idempotency-Key required; sync or `mode:"async"` |
| GET | /v1/jobs/{jobId} | `query` permission |
| GET | /v1/jobs/{jobId}/result | `query` permission |
| GET | /v1/evidence/{evidenceId} | `read` permission |
| GET | /v1/graph/nodes/{nodeId} | `read` permission |
| GET | /v1/graph/nodes/{nodeId}/neighbors | `read` permission; window, limit, cursor, edgeType |
| GET | /v1/explain/{queryId} | `audit` permission |

### Status-code mapping

| Status | Meaning |
|---|---|
| 200 | answered, abstained, or a successful read |
| 202 | job reference: async, sync past the wait, in progress, or an unfinished result |
| 400 | INVALID_JSON, VALIDATION_FAILED |
| 401 | UNAUTHORIZED |
| 403 | FORBIDDEN |
| 404 | NOT_FOUND; another principal's record also gets 404 |
| 405 | METHOD_NOT_ALLOWED |
| 409 | IDEMPOTENCY_CONFLICT |
| 410 | EXPIRED; owner only |
| 413 | PAYLOAD_TOO_LARGE |
| 415 | UNSUPPORTED_MEDIA_TYPE |
| 422 | UNSUPPORTED_CONSTRAINT, WINDOW_NOT_SERVED |
| 500 | INTERNAL, INTEGRITY_FAILURE |
| 503 | OVERLOADED or DOWNSTREAM_UNAVAILABLE, with `Retry-After`; job failure codes `STORE_UNAVAILABLE`, `STALE_SESSION` and `WORKER_FAILED` carry "use a new Idempotency-Key" |
| 504 | TIMEOUT; the deadline passed before the run was accepted |

### Timeout policy

- **Request deadline:** `services.request_timeout_ms`.
- **Sync wait:** min(`sync_wait_ms`, remaining time).
- **Per-call timeout:** min(`runtime.stage_timeout_ms`, request timeout), on a bounded call pool.
- **Retries:** only for idempotent reads that fail transiently, with exponential backoff and a cap. Writes and model calls get one attempt.
- **Circuit breakers:** five (graph, vector, dynamo, objects, model), each with a single half-open trial. While the graph breaker is open, readiness reports not ready.
- **Stale-job bound:** derived from config (780 s with the reference values) and capped by retention.

### Dependency graph

services depends on {core, storage, rag}. No new inter-module edge and no new dependency. The HTTP server is the JDK `com.sun.net.httpserver` with uPickle. The AWS SDK appears only in storage, and services main references no fakes (`ServicesFakeReferenceContractSpec`).

### Authentication method

- **Token:** `Authorization: Bearer <keyId>~<secret>`.
- **Verification:** the SHA-256 of the secret is compared in constant time, and an unknown key is compared against a dummy hash. If the key store is unavailable, verification fails closed with 503.
- **Principal:** the verified key ID.
- **Permissions:** query, read, audit, metrics.
- **No bypass mode.**
- **Adapter step:** the real key store over Secrets Manager comes in that step.

### Test counts

These are the gate counts above. Within crossModuleTests, the Services specs account for 140 tests.

## Decisions made during this phase

D-01 to D-03, in `decisions.md`:
- **D-01:** the operating rules carry over. Phase 9 is committed as `f0b43d5`. Two parallel tracks. Terraform is limited to `fmt` and `validate`.
- **D-02:** the integration contract is approved, with:
  - C-8: Titan v2, 1024 dimensions, cosine, and Haiku for entity resolution;
  - C-9: narrower config views;
  - C-11: a USD 50 budget, alerts at 15, 30 and 45, and teardown after every session;
  - Phase 10 design P-1 to P-8. P-3 (query ID = session ID) narrows Phase 9 D-02 Q7 for the API.
- **D-03:** the gate passed, and Phase 10 is accepted.

## Scope deviations

1. **One `api` ECS service** instead of one service per API (contract C-4, justification in contract section 4.5.1).
2. **`Main` refuses to start.** The real adapters and the Secrets Manager key store are wired in the Nov 12-14 adapter step.
3. **The stage view never shows RESOLVE.** The pipeline plans first, and storage refuses a stage that goes backwards. RESOLVE is folded into RETRIEVE, while the audit still lists RESOLVE.
4. **Graph neighbours are paged one level deep**, and the only edge type is COAUTHORED_WITH. A limit above the cap is capped, not refused.
5. **`/metrics` shares the API listener**, behind the `metrics` permission. infra must keep it off the public load-balancer rule.

## Repairs and process incidents (disclosed, escalation rule 8)

- **No manual source edits** were made by the human or the orchestrator.
- **T1 found four production defects** (D-1 to D-4), fixed in R-1 (rag) and S-1 (services):
  - a graph outage became an abstention that leaked error text;
  - that abstention was stored and replayed;
  - `/healthz` returned 503 under overload;
  - a JSON number was written as a string.
- **Review 01's majors F1 and F2** were fixed in R-2 and S-2, with T2 regression tests. F3, a test that never injected a write fault, was replaced.
- **Guard refusals, logged and not retried:**
  - a heredoc that mentioned the Terraform apply step;
  - `opaque-command-head`;
  - `unknown-cwd-target`;
  - a `secret-read` false positive on a Python heredoc;
  - `sed -i $f` and loop-variable targets;
  - `wmic`.
- **Permission denial:** writing `infra/terraform/modules/secrets/` was denied by a Read deny rule. infra-engineer made the secret ARN an input instead and did not retry under another name.
- **Possible flaky tests:**
  - services `ResilienceSpec:59` was caused by wall-clock time and is fixed (F4);
  - services `QuerySpec` "504 TIMEOUT" is timing-based and always passed (backlog).

## Remaining risks (carried forward, not resolved)

- **No real adapters yet.** Real HTTP behaviour against Neptune, DynamoDB, S3, S3 Vectors and Bedrock is unverified.
- **3×3 graph retry multiplication** once the real Neptune port's own retry is added (adapter step).
- **DynamoDB write cost:**
  - up to 128 extra index reads and 128 extra index writes per evidence bundle;
  - up to 4 stage writes per query.
- **Neighbour cursor:** the checksum is unkeyed, but the cursor grants nothing beyond a page position.
- **Accepted characters:** C1, bidi and zero-width characters are accepted in questions as data.
- **Audit expiry:** the audit expires with its session, so explain stops at expiry.

## Backlog

- **rag-engineer:**
  - m1: `storeFailed` should check `startedBy` and `createdAt`;
  - F7: an audit failure after ANSWERED returns 503;
  - Q1: the RETRIEVE window against the stale bound;
  - optional: a limitation-lines helper.
- **service-engineer:**
  - m2: the board's failure memory has no session generation;
  - m3: async and sync replay are inconsistent on terminal sessions;
  - n1: new-key text on every 5xx;
  - F5: async race on the same key with a different body;
  - F6: log `attemptId`;
  - F8: reserve call-pool room for refresh;
  - N1: `Idempotent-Replay` header on replayed failures;
  - the QuerySpec 504 flake.
- **domain-engineer (optional):**
  - `services.downstream_call_timeout_ms`;
  - `StageAudit.code`;
  - a RESOLVE-before-PLAN stage order.
- **storage-engineer:** N2, record only.
- **test-engineer:** n2, a comment and a direct session read.
- **documentation-engineer:** align contract section 5 with the final key names, with "Req" meaning "required per profile".
- **factory-engineer:**
  - restate the escalation-rule-6 thresholds against the USD 50 budget;
  - the guard false positives from this phase;
  - a decision on the secrets-module path deny rule (security, human approval).
- **Adapter step (Nov 12-14):**
  - wire the real `ServicePorts` and the `ApiKeyStore`;
  - InvokeModel for Titan;
  - settle the retry multiplication;
  - run the 9e spike first.

## Infra track (not accepted here)

`infra/terraform/**` (12a: 13 modules, `fmt` and `validate` pass in dev and staging) is built but has had no code review and no human decision. Open human items, from `agent-report-05-infra-12a.md`:
- whether S3 Vectors is available in us-east-1;
- the secrets-module path;
- teardown versus `prevent_destroy`;
- seven contract departures;
- installing the scanners;
- reconnecting the terraform MCP.

## Human items still open (not gate blockers)

1. Approve the authentication design and `/metrics` on the API listener (escalation rule 3).
2. Confirm or change the question limit, 4000 characters (10-1d default).
3. The 12a infra decisions above.

## Evidence reviewed

- **Session records:** `prompt.md`, `decisions.md` (D-01 to D-03).
- **Agent reports:** agent-report-01 to -14.
- **Test reports:** test-report-01 to -03.
- **Repairs:** repair-01 to -04.
- **Reviews:** review-report-01 and review-report-02-rereview.
- **Gate:** `gate-final.md`.

## Artifact classification

- **Agent-generated:**
  - `modules/core/**` (domain-engineer);
  - `modules/storage/**` (storage-engineer);
  - `modules/rag/**` (rag-engineer);
  - `modules/services/**` (service-engineer);
  - `build.sbt` and `project/BuildPolicy.scala` (build-engineer);
  - `tests/**` (test-engineer);
  - `docs/integration-contract.md` (documentation-engineer);
  - `infra/terraform/**` (infra-engineer; not accepted in this phase).
- **Orchestrator-assembled evidence:** `docs/agent-runs/phase-10/*.md`, except the human constraints in `prompt.md` and the human decisions recorded in `decisions.md`.
- **Human-authored:** the `prompt.md` constraints, the decisions recorded in `decisions.md`, `human-gate.md` and `commit.txt` (still to be written).

## Ratification

I, Ahmad, ratify Phase 10 of ScholarChain as complete for the local scope (in-process fakes). Approved with it: the auth design, with /metrics reachable only inside the VPC and never routed by the load balancer, and the 4000-character question limit. The infra track (infra/terraform) is excluded from this commit and reviewed separately. The scope deviations are deliberate decisions made to meet the Nov 25 deadline, and the remaining risks above are accepted as known, not resolved.

Accepted commit hash: recorded in `commit.txt`.
