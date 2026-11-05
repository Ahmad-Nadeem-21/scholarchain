# Review report 01: code-reviewer, app track A0 to A3 (read-only)

Archived by the orchestrator from the reviewer's final report (2026-11-04). Condensed.

**Verdict: APPROVE.** 0 critical, 0 major, 4 minor, 1 nit. No finding is security-class. Under D-01 the minors and the nit go to the backlog.

## Verified against file and line (no finding)
- **DynamoDB expressions** contain only fixed tokens and `#c<n>`/`:c<n>`, `#s<i>`/`:s<i>` and `#pk`/`#sk` placeholders (`DynamoTranslation.scala:122-144, 183-185, 210-214`). An empty values map is omitted (:160).
- **ALL_OLD** is set on the put (:159), the update (:195) and the transaction Puts (:252). Every update carries `attribute_exists(pk)` (:179-180).
- **Transactions:** the cancellation mapping is at `DynamoErrors.scala:140-154`, and the token is deterministic (`DynamoTranslation.scala:232-234`).
- **EntityLinkCache fallback** (`:213-223`): the two conditional puts run only after `Right(false)`, so no half pair is written. Conflict, unchanged and repair are classified as before.
- **S3 settle** (`SdkObjectStore.scala:91-110`): a refused write is never reported as Created. A GET verifies the hash (:155-158).
- **Vector queries:** paging is bounded and fails closed (`SdkVectorStore.scala:206-225`). The filter comes only from the typed `RenderedVectorQuery`, whose constructor is `private[storage]` (`VectorQueryPort.scala:96`).
- **No-echo:** no SDK exception message is used anywhere. The wires have no delete, scan, batch, create, tag, copy or bucket call. Nothing is hardcoded. SDK imports are confined to storage.
- **Retries:** every client uses `doNotRetry()` (`SdkDynamoStore.scala:220`, `AwsFailures.scala:32`), with one port-level retry layer each.
- **A1 gating and isolation:** a missing capability registers a named `ignore` (`ContractSuite.scala:86-91`). The default capability set is "all", so a live spec that forgets to declare one fails loudly. Every case uses its own prefix (`DynamoStoreContract.scala:47-65`; live prefix `DynamoStoreLiveSpec.scala:114-146`).

## Findings (backlog, storage-engineer)
1. **minor:** the transaction token depends only on content. An identical `record` repeated within DynamoDB's 10-minute idempotency window is replayed as success, and `record` reports Created/Created instead of Unchanged (counters only; no wrong data). Fix: a per-call nonce that the retry layer reuses, or document and test the window.
2. **minor:** HEAD prefers `sc-content-hash` metadata over the service-verified checksum without comparing them (`S3Translation.scala:134-144`). Lying metadata from another writer could give a false Unchanged in settle. Fix: prefer the checksum, and return `IntegrityFailure` when the two differ.
3. **minor:** `DynamoStoreContract` never runs over `SdkDynamoStore` without AWS (A3 has model-wire contract specs; A2 does not). Fix: a model `DynamoWire` plus an `SdkDynamoStoreContractSpec`.
4. **minor:** a failed `ListTagsForResource` is labelled `GetIndex` (`SdkVectorStore.scala:250-252`), which misnames the missing permission (the known IAM gap).
5. **nit:** the oversize error reports an invented `maxItemBytes + 1` size (`DynamoErrors.scala:102-108`).

## Unverified questions
- **Q1:** no moved A1 test lost an assertion. The reviewer could not read HEAD. **Orchestrator check (read-only, 2026-11-04):** every test name in the eight changed storage specs at `b2c5714` (236 names) still exists in the working tree. The one exception is "the in-memory index applies the service rules", which moved to `contract/VectorWritePortContract.scala:108` as "the vector index applies the service rules" (a rename that A1 reported). This covers test names, not assertion bodies.
- **Q2:** `whenCapable` secondary checks show only as `info` lines in a live run.
- **Q3:** whether a HEAD on a missing bucket can be told apart from a missing key (A3 live item 1).
- **Q4:** whether `apiCallTimeout` covers reading the GetObject body stream.
- **Q5:** the token semantics for a resubmitted cancelled transaction (safe either way).
- **Q6:** the bound on cross-layer retries depends on A6 wrapping once. This goes on the A6 review focus list.
