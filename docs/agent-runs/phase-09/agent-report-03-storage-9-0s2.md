# Agent report 03: storage-engineer, step 9-0s2 (QueryAudit persistence)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed; facts, hashes, counts and signatures are as reported.

**STATUS:** BLOCKED-ON human for the foreground `sbt check` gate only.

## Files (sha256)

- Created `modules/storage/src/main/scala/scholarchain/storage/dynamodb/QueryAuditStore.scala` d3289a4af3dc46d125b971b8b8a0bb30ad4998575a2efe1fd750cd270b1c2a86 (`AuditRecord`, `QueryAudits`)
- Created `modules/storage/src/test/scala/scholarchain/storage/QueryAuditStoreSpec.scala` 11b2fdf4212367a5b9b2f31b95ab0fa79523e47d7ed2218fdc15d711d3aae00a (32 tests)
- Modified `modules/storage/src/test/scala/scholarchain/storage/EvidenceFixtures.scala` 4ad7a33ea5ea1cf513d0686f435f686f826a5e65bd2199b6f2ef4e608244bad0 (`planVersion = SchemaVersions.QueryPlanVersion`)

## Key layout

Same table and partition as the session (`layout.querySessionTable`, partition `sessionId`), sort key `audit#v1`. Attributes: `sessionId`, `sk`, `recordVersion = "dynamodb-query-audit-v1"`, `runScope`, `environment`, `queryId`, `planHash`, `auditHash`, `auditJson` (exactly `WireCodec.encode(audit)`), `expiresAt` (copied from the session). One `GetItem`, one conditional `PutItem`; no new table, index or permission.

## Signatures

- `QueryAudits.recordAudit(store, layout, sessionId, audit, now): Either[StorageError, DynamoLoadOutcome]` (`Created`, or `Unchanged` for an identical replay; re-reads the session itself).
- `QueryAudits.getAudit(store, layout, sessionId, now): Either[StorageError, Option[QueryAudit]]` (expired reads as absent).
- `QueryAudits.Bounds`: MaxResearchers 64, MaxEvidenceIds 128, MaxMetricVersions 16, MaxReasonBytes 1024.

## Design decisions by the agent (flagged for confirmation)

1. Written only after the session is terminal (ANSWERED or FAILED); RECEIVED or PLANNED refused.
2. A session without a plan reference is refused.
3. ANSWERED: `answerHash`, `evidenceBundleId` and `verificationStatus` must equal the `AnswerRef`; every `audit.evidenceIds` entry must be in the recorded bundle (subset check).
4. FAILED: `answerHash` absent, `abstentionReason` required.
5. Extra bounds, refused as `Invalid` (never truncated); then over-size is `TooLarge` (400 KB).
6. Strict read: unknown or missing attribute, wrong version, hash mismatch, non-canonical JSON, key/content disagreement, scope mismatch are all errors.
7. **TTL coupling:** the audit expires with its session, because the session ID is derived from (principal, Idempotency-Key) and a write-once audit outliving its session would block the next incarnation. The audit is therefore not a durable archive; the durable evidence is the bundle table (no TTL) plus the S3 answer object. Longer retention is a human decision (infra and storage change).

## Results

- `storage/test`: 1046 succeeded, 0 failed (1014 + 32 new); `storage/scalafmtCheck` and `storage/Test/scalafmtCheck` `[success]`; run twice, identical.
- EOL: tracked files `i/lf w/lf`; new files 0 CR bytes after normalization.
- One guard refusal (`unknown-cwd-target`) on a compound `cd` + `sed -i` + loop + sbt command; not retried as is, split instead.
- No new dependencies, AWS calls or Terraform.

## Risks

- TTL coupling (above).
- rag must list only bundle evidence IDs in the audit and keep `abstentionReason` at or under 1024 bytes.
