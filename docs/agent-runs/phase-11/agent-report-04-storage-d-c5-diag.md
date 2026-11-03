# Agent report 04: storage-engineer, D-C5 diagnosis (read-only)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE (diagnosis only). No file was changed and no sbt was run. The cause comes from reading the code and has not yet been confirmed by a run.

## Root cause

**The audit write conflicts. Nothing else does.**

| Write | Behaviour after expiry |
|---|---|
| Session begin | It replaces the expired session item with a conditional put (`QuerySession.scala:843-872`; the D-21 M1 contract), and the result is `Started`. That is why the planner runs again. |
| Evidence bundle | The same body gives the same bundle ID and an identical item, so the result is `Unchanged`. A different body gives a new bundle ID (`EvidenceBundle.scala:458-482`). |
| Evidence index | Keyed by (evidenceId, bundleId), with no clock field. Either `Unchanged` or new. |
| Answer object | Content-addressed (`answers/<answerHash>.json`), so there is no conflict. The orchestrator's earlier hypothesis was wrong here. |
| `recordAnswer` | Succeeds, and the session reaches ANSWERED. |
| **Audit** | **Conflicts.** |

Why the audit conflicts:
- The audit item `(sessionId, "audit#v1")` is written with `putIfAbsent` (`QueryAuditStore.scala:268-279`).
- It stores `session.expiresAt` as its TTL attribute, so a second incarnation's audit is never equal to the first one's.
- The old audit item is still there, because `begin` replaced only the session item.
- The result is `ConflictingContent`.
  - `QueryErrors.fromStorage` maps it to 409 IDEMPOTENCY_CONFLICT (`QueryService.scala:188-189`).
  - The abstention path does the same (`QueryPipeline.scala:732-739`).

**Effect.** The answer and the bundle are stored, yet the client is told 409. A same-key retry then replays 200.

**In production.** Real DynamoDB TTL lag widens this into a window of days, which ends only when TTL deletes the old audit. In the in-memory rig the condition is permanent. The same failure happens exactly at the expiry second.

## Options

| Option | Summary | Verdict |
|---|---|---|
| (a) | A generation in the derived session ID | Reopens P-3. Large change across core, storage, rag and services. Not recommended. |
| (b) | Overwrite an expired audit with a conditional replace | Storage only. Needs the human to accept that an expired, disposable audit is overwritten. This is the fallback. |
| (c) | The key stays unusable until artifacts expire | Reverses D-21 M1 and depends on TTL lag. Not recommended. |
| **(d)** | **A generation-scoped audit sort key, `audit#v1#<session createdAt>`** | **Storage only.** Each incarnation gets its own write-once audit. Nothing is overwritten. P-3 and D-21 M1 stay intact. Old `audit#v1` items expire naturally, and no key-schema change is needed. `getAudit` reads the live session to pick the key. **Recommended.** |

Not considered further: ignoring `expiresAt` when comparing audits, because it would hide a real difference between two audits of one session.

## Follow-ups (not part of the D-C5 fix)

1. **Audit-step `ConflictingContent` mapped to 409.** A `ConflictingContent` at the audit step, after the answer is stored, should not reach the client as IDEMPOTENCY_CONFLICT. It is an integrity or internal failure (rag `QueryPipeline` and services `QueryErrors`).
2. **Stale scaladoc.** The `QueryAuditStore` scaladoc (`:146-152`) has to state the real contract.

## Risks

- **Unconfirmed cause.** Confirm it with a test that calls `recordAudit` twice across `expiresAt` before editing.
- **`getAudit` needs `createdAt`.** Check every caller.
- **A possible second conflict.** A collision in the evidence index for a variant body is judged unlikely and is untested.
