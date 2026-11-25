# Repair 11: storage-engineer, S-5 (D-C5 option A, step 2: storage adopts QueryId)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE for storage. Only `modules/storage/**` was touched.

## Changes

- **`QuerySession.scala`:**
  - `SessionRecord.queryId` is derived as `QueryId.forIncarnation(sessionId, createdAt)`, not stored. The item names, size checks and schema are unchanged.
  - `Begun.queryId` and `SessionLookup.queryId` expose it.
  - `fromItem` requires the stored plan's query ID to equal the derived one.
  - `recordPlan` refuses a plan with a different query ID.
- **`EvidenceBundle.scala`, `EvidenceIndex.scala`, `QueryAuditStore.scala`:** writes and reads refuse any query ID that is not `qi:`.
- **The audit key** stays `audit#v1#<createdAt>`.
- **`recordAnswer`:** the cross-checks still hold. A bundle from an earlier incarnation can no longer back a later incarnation's answer.
- **Tests:**
  - fixtures moved to `qi:` IDs;
  - 6 new QuerySessionSpec tests: begin, replay, a post-expiry incarnation, refused plans, two incarnations writing different bundle keys, and legacy or malformed IDs refused.

## Results

- `storage/test`: 1132 passed, 0 failed, 57 suites. scalafmt: success.
- No CR bytes, and no guard refusals.
- `crossModuleTests` was not run (as ordered). It will fail until rag and services adopt the change.

## Adoption list

- **rag:**
  - `EvidenceBuilderAgent.scala` (about :406 and :639) and its spec;
  - `QueryPipeline` and the planner stage that builds `QueryPlan.queryId`, which must use `Begun.queryId`;
  - `Abstentions`, `BundleFacts`, and the rag tests that use `qs:` or `qry-*` query IDs.
- **services:**
  - responses carry `queryId = Begun.queryId` and `jobId = sessionId`;
  - `/v1/explain/{queryId}` uses `QueryId.parse`;
  - the 9 example files need regenerating.
- **Open design point:** the `qi:` ID is one-way, so `/v1/explain/{queryId}` cannot find its session without an index or keying by job ID.
