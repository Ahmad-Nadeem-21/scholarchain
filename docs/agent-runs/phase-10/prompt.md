# Phase 10 work order

Source: `docs/course-spec.md`, "Phase 10: expose the runtime through RESTful microservices" (lines 1576-1659), copied verbatim, followed by the human's Phase 10 constraints from the session start (2026-11-01). Decision D-01 is in `decisions.md`.

## Course-spec work order (verbatim)

Purpose:

Create independently scalable services for queries, evidence, graph exploration, jobs, health, and audit access.

Why:

The runtime has fast and slow paths. A simple evidence lookup should not wait behind a large graph expansion or embedding operation. Separate services make resource policies, timeouts, queues, and scaling rules explicit.

Use this work order:

```text
Use the service-engineer agent to implement ScholarChain RESTful microservices in Scala 3.

Required services:

1. Query API
- POST /v1/query
- Validate request.
- Create query ID and idempotency record.
- Start synchronous or asynchronous Graph-RAG workflow.
- Return answer or job reference.

2. Jobs API
- GET /v1/jobs/{jobId}
- GET /v1/jobs/{jobId}/result
- Report state, timestamps, stage, errors, and result link.

3. Evidence API
- GET /v1/evidence/{evidenceId}
- Return provenance, source record, source URI, graph path or text pointer, and compact supporting content.

4. Graph exploration API
- GET /v1/graph/nodes/{nodeId}
- GET /v1/graph/nodes/{nodeId}/neighbors
- Bound depth, edge types, result count, and timeout.

5. Explain and audit API
- GET /v1/explain/{queryId}
- Return QueryPlan, stages executed, prompt versions, model versions, evidence IDs, score components, counters, and verification status.
- Do not return hidden chain-of-thought.

6. Operations endpoints
- GET /healthz
- GET /readyz
- GET /metrics when the deployment model permits it

Required HTTP behavior:
- JSON request and response contracts.
- Path-based API versioning.
- Request IDs and trace IDs.
- Idempotency-Key support for POST operations.
- Pagination or cursoring for graph neighborhoods.
- Timeouts, bounded retries, and circuit breakers.
- Typed error model.
- Authentication and authorization appropriate to the course deployment.
- No secrets or raw credentials in responses or logs.
- Thin routes; application logic belongs in services and ports.

Required tests:
- Successful synchronous query.
- Asynchronous query path.
- Invalid JSON.
- Unsupported query constraint.
- Missing evidence.
- Idempotent repeated request.
- Timeout and downstream failure.
- Unauthorized request.
- Health and readiness distinction.
- Full query-to-evidence lifecycle with fakes.

Run sbt check.
Report route table, status-code mapping, timeout policy, dependency graph, authentication method, and exact test counts.
```

Gate:

- Routes do not embed retrieval algorithms.
- Error responses include trace IDs.
- Health checks do not expose secrets.
- Request and response examples match contract tests.
- At least one end-to-end API test reaches an evidence-backed answer using bounded fixtures.

## Human constraints (session start, 2026-11-01)

- **All against in-process fakes.** Real adapters come in the adapter step (Nov 12-14).
- **Fold in these backlog items:**
  - services reopen the read ports after each load (a port is pinned to the run it opened on; Phase 7 D-33 item 4, Phase 9 backlog "GraphPortProvider refresh");
  - an `EmbeddingModelMismatch` error class (deferred to Phase 10 by Phase 7 D-40 item 4);
  - an architecture test that services never reference the in-memory fakes (Phase 7 D-23 2(c));
  - Q-c: `assembly` and `packageJobs` with the AWS SDK bundled: META-INF merge, and `apache-client` in the fat jar (Phase 7 D-15).
- **Parallel infra track** (D-01): documentation-engineer drafts `docs/integration-contract.md` first, as a proposal for the human's approval. After approval, infra-engineer starts Phase 12 Terraform against it, first confirming from current AWS documentation that S3 Vectors, Neptune and Bedrock (with the chosen model) are available in the proposed Region.
- **Targets:** contract approved by Nov 3; Phase 10 gate by Nov 6.
