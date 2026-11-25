# Repair 12: storage-engineer, S-6 (lookup from query ID to session)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE for storage.
- **Files:**
  - new `modules/storage/.../dynamodb/QueryRef.scala`, holding `QueryRef`, `QueryLookup` and `QueryRefs.ensure/lookup`;
  - modified `QuerySession.scala`, `QuerySessionSpec.scala` and `modules/storage/README.md`.
- **Results:**
  - `storage/test`: 1140 passed, 0 failed (57 suites). The first run failed 1 of the agent's own new tests, which exposed a lagging-clock case; the code was fixed.
  - scalafmt: success. 0 CR bytes. No guard refusals.

## Design

- **Item.**
  - The item lives in the query-session table, keyed pk = the `qi:v1:` ID, sk = `query-ref#v1`.
  - It holds `targetSessionId`, `createdAt`, the scope, the environment, and the session's TTL value.
  - It holds no question, principal or digest.
  - There is no key-schema or Terraform change.
- **Write.**
  - The write is put-if-absent, made only when `begin` returns Started; a replay writes nothing.
  - An identical item gives Unchanged. A different item gives ConflictingContent and is never replaced.
- **Order.**
  - The session is written first, then the reference.
  - A crash between the two leaves the query working by job ID, while explain reports NotFound.
  - A retry with the same request ID, or `QueryRefs.ensure`, repairs it.
  - A transient failure on the reference write is swallowed by `begin`, after the store's bounded retries. Integrity, scope and size failures are returned.
- **Read: `QuerySessions.lookupByQueryId(store, layout, queryId, now)`.**
  - It parses the ID; a malformed, legacy `qs:` or null ID gives NotFound with no store call.
  - It reads the reference strictly, and the stored ID must equal `forIncarnation(targetSessionId, createdAt)`.
  - Then it checks the scope, and an expired reference gives Expired.
  - Then it reads the session, verifies the derived ID and the TTL, and returns `Live(record, audit)`, `Expired` or `NotFound`.
  - A session that a later incarnation replaced gives Expired, not an integrity error. Other mismatches give IntegrityFailure.
- **Cost.**
  - A new incarnation makes 2 conditional puts instead of 1.
  - Explain makes 2 GetItem calls plus 1 for the audit.
  - The TTL expires the reference together with its session.
- **New tests (7):**
  - the write and its TTL;
  - a replay writes nothing;
  - a crash is repaired;
  - a conflicting item is refused;
  - two incarnations each resolve to their own session;
  - forged, legacy and malformed IDs;
  - integrity, scope and type refusals.

## For services

- Run `QueryId.parse` first if a 400 is wanted for malformed input.
- Map Expired and NotFound to 404.
- Check `record.principal`.
- The job ID stays the session ID.

## For the phase review

The reference write's transient failure is swallowed in `begin`. Explain then reports NotFound for that incarnation until a retry repairs the reference.
