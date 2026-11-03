# Repair 07: storage-engineer, S-4 (D-C5 option (d), generation-scoped audit key)

The orchestrator archived this from the agent's two final reports (the first pass, and the resumed finish) on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** BLOCKED-ON. The storage fix works, but one D-C5 test still fails for a reason outside the audit store.

## Change

| File | Change |
|---|---|
| `modules/storage/.../dynamodb/QueryAuditStore.scala` | The audit sort key is `audit#v1#<session createdAt>`, with strict decoding (canonical digits, at most 18). `recordAudit` writes under the session's `createdAt`. `getAudit` reads the live session first, and returns nothing for an Expired or NotFound session. Old bare `audit#v1` items are ignored and expire by TTL. The scaladoc is rewritten. No Terraform change: `sk` is type S. |
| `modules/storage/.../QueryAuditStoreSpec.scala` | Existing tests adapted, and 7 new tests: two incarnations; idempotent re-record; same-incarnation conflict; lost acknowledgement; live generation; expired; legacy item ignored; malformed sort key refused. |

Caller signatures are unchanged.

## Results

| Run | Result |
|---|---|
| storage/test with scalafmt checks, after reformatting 1 file | 1126 passed, 0 failed, 57 suites |
| crossModuleTests: ServicesFaultPathsSpec, ServicesIdempotencySpec, ServicesLifecycleSpec (run twice, same result) | 34 run, 33 passed, 1 failed |
| D-C5 test at `:397` (same body, at the expiry second) | **PASS** |
| D-C5 test at `:374` (different body after expiry) | **FAIL**: 409, with planner calls 2 and synthesis calls 1 |
| D-C2 test | passes, since no other test failed |

Grep finds 0 CR bytes. A shell loop for that check was refused by the guard (`opaque-redirect-target`) and not retried.

## Remaining cause (suspected, not confirmed)

- The `:374` run fails before synthesis, so the audit is no longer the cause.
- The suspected step is `EvidenceBundles.record` (`QueryPipeline.scala:489`):
  - `BundleId.of(queryId, evidenceIds)` uses the query ID, which equals the session ID and is the same across incarnations.
  - If the variant question retrieves the same evidence IDs with different content (for example a different score), the bundle ID matches but the content differs. The write then gives `ConflictingContent`, which the service maps to 409.
  - `EvidenceBundle.scala:270-272` already documents that a bundle shared by two sessions with the same query ID can conflict.
- **To confirm:** find the failing `StoreFailed` stage name for that request.

## Fix options, all outside storage

1. **domain-engineer:** a content-derived `BundleId`. This is a wire-contract change.
2. **rag-engineer:** a query ID per incarnation. This touches P-3.
3. **Human decision:** after expiry, a changed body under the same key is refused, so a new key is needed. This narrows the contract.
