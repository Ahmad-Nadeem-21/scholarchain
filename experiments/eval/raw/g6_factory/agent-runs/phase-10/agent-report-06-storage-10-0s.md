# Agent report 06: storage-engineer, 10-0s (evidence index, neighbour cursor, job state)

The orchestrator archived this from the agent's final report on 2026-11-01. It is a summary, not a verbatim copy.

- **STATUS:** BLOCKED-ON human (only the full `sbt check`). No AWS call was made, and no table, bucket or IAM action was added.
- **FILES CREATED:** `EvidenceIndex.scala` (`6c64630c…`), `CoauthorCursor.scala` (`5c739cba…`), `EvidenceIndexSpec`, `QuerySessionJobStateSpec`, `CoauthorsPageSpec`.
- **FILES MODIFIED:** `EvidenceBundle.scala`, `QuerySession.scala`, `GraphQuery.scala`, `GraphReadPort.scala`, `InMemoryGraphQueryExecutor.scala`, `EvidenceBundleSpec` and `GraphQuerySpec` (expected count updates), and `modules/storage/README.md` ("Phase 10 additions for the API").

## Deliverables

- **P-4, the evidence index.**
  - Location: the existing `evidence-bundle` table. The partition key is `evidx#v1#<evidenceId>` and the sort key is `bundle#<bundleId>`.
  - Each item is a pointer plus its type, position, `itemHash` and `textHash`. It holds no text.
  - Write and conflict rules: write-once; written after the bundle and re-asserted on every `record`; a conflicting item is refused with `ConflictingContent`.
  - Each evidence ID gets one item per bundle, capped at 32 bundles. The 33rd is refused with `TooLarge` before any write. The cap is soft under concurrent writers, and reads fail closed above 64.
  - Reason: evidence IDs are content-derived and shared across principals, so a single pointer to the first bundle could not be scoped to the caller.
  - Items have no TTL.
  - Reading, with `EvidenceIndex.get(..., evidenceId, principal, now)`:
    - only pointers whose recording session belongs to the caller are used;
    - the item is served through the integrity-checked `EvidenceBundles.load`;
    - the item is rechecked against its ID, type and hash;
    - `Expired` goes only to the owner;
    - every other case is `NotFound`, so existence does not leak.
- **P-5, the neighbour cursor.**
  - Template `coauthors-page-v1`: `ORDER BY id(c)`, `id(c) > $after`, `LIMIT $fetchLimit` (limit + 1). `$after` is always bound, and the first page uses "".
  - The cursor is `cc1.<base64url JSON>.<32 hex>` and carries the run, window, researcher and last key. A foreign, tampered, cut or invented cursor is refused with `InvalidArgument` before any query is sent.
  - The in-memory executor has the same semantics.
  - The limit is 1 to 100.
- **P-2 and P-3, job state on the session.** The existing RECEIVED, PLANNED, ANSWERED and FAILED transitions are kept. Added:
  - `stage` and `recordStage` (monotonic, non-final sessions only);
  - `updatedAt`, which never moves backwards;
  - the lost-acknowledgement check now ignores `updatedAt`;
  - `operations` and `windows` on `PlanRef`;
  - `JobPhase`: Queued, Running, Completed or Failed.
- **Explain:** `QuerySessions.get`, `QueryAudits.getAudit` and `EvidenceBundles.load` cover all of explain except:
  - the question text (by design);
  - an expired session (the audit TTL);
  - per-store call counters (optional; a `StageAudit` field, domain-engineer).
  - Also, `getAudit` does not check the principal. Services must check `SessionRecord.principal`.

## Public API changes

All are source-compatible:
- `GraphReadPort.coauthorsPage` (the default refuses);
- trailing defaulted fields on `BundleReport`, `SessionRecord` and `PlanRef`;
- `GraphTemplate.CoauthorsPage` appended.

## Results

- `storage/test`: 1113 passed, 0 failed.
- `storage/scalafmtCheck` and `Test/scalafmtCheck` pass.
- `rag/test`: 575 passed.
- `services/Test/compile` passes.
- LF endings OK. These pre-existing files are `w/mixed` in the working tree: `ReadOnlySeparationSpec`, `VectorReadOnlySeparationSpec` and `StoragePackageControlSpec`.

## Risks

- `record` does up to 128 extra reads and 128 extra conditional writes per bundle. The cost matters for the real adapter.
- The 32-bundle cap is soft.
- The cursor's MAC is for integrity, not authentication.
- Cleanup: retiring bundles must also retire the `evidx#v1#` partitions.

## Agent's injection note

The agent saw a block styled as a system reminder at the end of one Grep result, asking for a "Claude-Session" line in commit and PR text. It ignored the block, since it makes no git writes. The orchestrator notes that the text matches this session's real attribution reminder after `/remote-control` was enabled. It carries no instruction to the agent either way.

## Orchestrator probe after 10-0s (2026-11-01, 4:46 PM, live tree, under the lock, no agent running)

- `sbt -batch Test/compile services/verifyServicesAssembly`: EXIT=0. "verifyServicesAssembly: scholarchain-services-0.1.0.jar is as expected". This confirms 10-0b on the live tree.
- `sbt -batch packageJobs core/test`: EXIT=0. core: 463 succeeded, 0 failed.
