# Repair 15: storage-engineer, S-8 (P2-M1: a reachable repair and visibility for the query reference)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE for P2-M1. Storage has 1 unrelated failure, explained below.
- **Files modified:**
  - `modules/storage/.../dynamodb/QueryRef.scala`
  - `QuerySession.scala`
  - `QuerySessionSpec.scala`
  - `modules/storage/README.md`

## Change

- **Re-ensure everywhere production goes.** The reference is re-ensured on every path production reaches: a Replay with any request ID, and the committed `recordAnswer` and `recordFailure` writes. It is get-first, then put-if-absent, so a different existing item is never replaced.
- **The outcome is returned as data.** `enum QueryRefStatus { Present, Written, NotWritten(reason, transient), NotChecked }` has a `warning: Option[String]`. It is carried as `Begun.queryRef`, on Started and Replay, and as `Transition.queryRef`, from recordAnswer and recordFailure. It sits in a second parameter list, so existing patterns and rag compile unchanged.
- **begin, new incarnation.** Integrity, scope and size failures are still Left. A transient failure gives Started with `NotWritten(transient=true)`.
- **Replay and terminal writes.** Even an integrity failure of the reference is flagged, not returned as Left, because the session change is already committed. **This is an agent choice, open for review.**
- **README and Scaladoc.** The repair claims are rewritten. The stale "job ID = query ID = session ID" line and the explain "by session ID" line are fixed (P3-m2).
- **Cost.** One GetItem per Replay or terminal write when the reference exists. A conditional put only when it is missing.

## Tests

The old test, which "repaired" the reference by reusing the request ID, is replaced. The new tests cover:
- a transient failure at begin is flagged;
- a Replay with a **new** request ID repairs it, and the explain lookup then shows Live;
- a further Replay is Present, with no write;
- recordFailure repairs it, and so does recordAnswer;
- a failed repair is flagged while the transition still succeeds;
- a different existing item is flagged as integrity and left untouched.

## Results

| Run | Result |
|---|---|
| storage/test | 1143 run: 1142 passed, **1 failed** |
| storage scalafmt checks | success |
| `crossModuleTests/testOnly adversarial.Services*` | 171 passed, 0 failed |

- **The failure** is `DynamoRunLoaderSpec:381`, "a hostile snapshot label is shown only escaped". It pins the old SnapshotLabel message that RD-4 (domain-engineer, running in parallel) is removing. It is a test-contract update for storage after RD-4, not an S-8 defect.
- 0 CR bytes.

## Follow-ups

- **rag and services:** log or count `queryRef.warning`. Without this, P2-M1 is not visible in operations.
- **storage:** update `DynamoRunLoaderSpec:381` to the no-echo contract after RD-4 lands.
