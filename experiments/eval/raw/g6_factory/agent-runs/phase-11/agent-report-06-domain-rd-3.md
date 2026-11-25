# Agent report 06: domain-engineer, RD-3 (D-C5 option A, step 1: core QueryId)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE for core.
- **Files:**
  - `modules/core/.../ids/StableIds.scala`: new `object QueryId`, after `BundleId`. `BundleId` is unchanged.
  - New test file: `modules/core/.../QueryIdSpec.scala`.
- **Results:**
  - `core/test`: 484 passed, 0 failed, 25 suites.
  - scalafmt, main and test: success.
- **Guard refusal (not retried):** a `sed -i ... $F` was refused as `opaque-write-argument`. The agent used the Edit tool instead.

## The rule

`QueryId.forIncarnation(sessionId, createdAt)` gives `"qi:v1:" + Digest.fields("scholarchain/query-incarnation/v1", Seq(sessionId, createdAt.toString))`.
- `sessionId` must match `qs:v1:<32 hex>`, and `createdAt` must be at least 0.
- The ID is 38 characters, from `[a-z0-9:]`, so it is URL-safe.
- It is one-way, so storage keeps `sessionId` and `createdAt` as fields.
- **Helpers:** `isValid` (strict), `parse` (strict, for path parameters and keys), and `isLegacy` (true for `qs:v1:` IDs).

**Roles.** The job ID stays the session ID (P-2). The query ID is the `qi:` incarnation ID, which narrows P-3 under D-05.

**Frozen vectors.** There are three known-answer vectors. They were taken from the implementation's own output, because python3 was not available to compute them independently. The formula follows the same `Digest.fields` convention as the other IDs.

**Tests also cover:**
- determinism;
- that the ID changes when either input changes;
- validator and parser cases;
- that `BundleId.of` gives different bundle IDs for two incarnations with the same evidence IDs.

## Adoption list (from the agent)

- **storage:**
  - `QuerySession.scala`: derive and store or return the `qi:` ID where the session is created.
  - `EvidenceBundle.scala` (~:252): the bundle key then becomes scoped to the incarnation; use `QueryId.parse` to validate.
  - Update the tests `RuntimeKeysSpec:28`, `EvidenceFixtures:116` and `QuerySessionSpec:87`.
  - The audit key stays `audit#v1#<createdAt>`.
- **rag:**
  - `EvidenceBuilderAgent.scala` :406 and :639 (`BundleId.of(plan.queryId, …)`): callers pass the `qi:` ID.
  - `EvidenceBuilderAgentSpec:172`.
- **services:**
  - `/v1/explain/{queryId}` uses `QueryId.parse`, with a policy for legacy IDs.
  - In responses, `queryId` becomes the `qi:` ID, while `jobId` stays the session ID.
  - Regenerate the examples that carry `qs:v1:` as a queryId: query-answered, query-accepted-async, explain-completed, explain-not-found, evidence-found, job-status-*, job-result-completed, query-unsupported-constraint and error-idempotency-conflict.
- **tests:** a cross-module test that two incarnations with the same evidence give distinct bundle S3 keys.
- **domain (optional follow-up):** tighten `Validation.scala`'s `queryId` checks (:823, :936, :1079, :1166) from `nonBlank` to `QueryId.isValid`. That is a wire-acceptance change and would need schema and example bumps.
