# Phase 7 S4 (S3 Vectors) plus D-39 Q1: code-reviewer round (D-39 item 5)

Assembled by the orchestrator from the subagent's final report. This is model output (Opus, read-only), not a human decision.

**Verdict: APPROVE.** Critical 0, major 0, security 0, minor 3, nit 5.

The reviewer ran no commands, because it has no Bash tool. Test counts and probe results are taken from agent reports 18 to 21 and test report 13.

## Confirmed without findings

- **D-02 to D-04.**
  - The key is `summaryId` verbatim.
  - An existing key with the same model ID and version is not re-embedded, but its metadata is always rewritten.
  - A change in a key-bound field or `textHash` gives `IntegrityFailure` before any write.
  - There is no delete. The plan exists only after COMPLETE plus `_RUN_SUCCESS`.
  - The scope checks run before any read or write.
  - Tests (a) to (g) are not vacuous.
- **Shared pointer.**
  - It is read once, before the inventories, and advanced once, last, with a generation compare-and-set.
  - A failure on index k causes zero pointer writes.
  - ABA is tested.
  - Lost-ack recognition needs both the generation and this load's own token.
  - The invariant "previous run or a part of it, never a mix" is tested.
- **Stale serving.**
  - The run filter is always present and comes from the pinned pointer.
  - The defensive drop is load-bearing: probe P8b shows both layers matter.
  - `textRef` is content-addressed.
- **Read-only separation and query safety.** The reader and writer types are separate, with compile-fail checks and positive controls. The rendered query can only be built inside storage. Bounds are enforced. A refusal on open runs zero queries.
- **No runtime index creation.** It is confirmed gone.
- **Q1 core keys.**
  - Values go through ConfigText hygiene, and numbers must be ASCII digits.
  - The bounds hold and the metric set is closed.
  - Existing callers are no stricter.
  - Run identity is unchanged.
- **Boundaries.** No SDK, model or HTTP client in `vectors/`.

## Findings (none blocks under D-39 item 5)

| # | Severity | Where | Finding | Owner |
|---|---|---|---|---|
| m1 | minor | `S3VectorsRunLoader.scala:434-443, :902, :907`; `SummaryRecord.scala:90, :122` | The loader tolerates up to 1000 rejects, but the decoder keeps only the first 100 keys, and a reject with no `summaryId` has no key. The deletion plan can then list keys the run did contain. The doc claims the opposite. Fix: refuse when the reject count is over `MaxDecodeRejects` (100), or keep every rejected key, and treat a keyless reject as refusing the run or blocking that index's plan. Test with more than 100 rejects. Serving is not affected. | storage-engineer |
| m2 | minor | `VectorQueryPort.scala:181-185, :355-357` | The query filter does not include the embedding model. After a failed same-run reload with another model, vectors of that model with the pinned run ID fill top-K and are then dropped, so recall degrades silently. Fix: add `$eq` clauses for `embeddingModelId` and `embeddingModelVersion` from the pinned model, keep the drop, and add a test plus a probe. | storage-engineer |
| m3 | minor (fails safe) | `VectorQueryPort.scala:115-121, :377-419` | The pointer source's scope is not checked against the port's layout. A bounded pointer used over full-scope indexes gives empty results, with no leak. Fix: build the reader inside `open`, or carry environment and scope on `VectorRunPointer` and compare them. Add a test. | storage-engineer |
| n1 | nit | `VectorDeletionPlan.scala:108` | The doc still says "per-index pointer". | storage-engineer |
| n2 | nit | `README.md:103-105` | The reader's IAM list is missing `dynamodb:GetItem` on RunLedger. | storage-engineer |
| n3 | nit | `VectorReadOnlySeparationSpec:290-294, :297-303` | One compile-fail check does not assert the access error. Another has no positive control. | storage-engineer |
| n4 | nit | `VectorReadOnlySeparationSpec:69-98` | The anchor test does not name every type the snippets depend on, so an incremental build could keep stale results. A clean build is unaffected. | storage-engineer |
| n5 | nit | `SparkStorageLoadContractSpec:2236-2489` | No real Spark output goes through `S3VectorsRunLoader` and back through `ExecutorVectorQueryPort`, as the Neptune D-29 pin does. Add it together with the collaboration-path fixture. | test-engineer |

## Assessment of question 6, decode and metadata rejects vs. the shared pointer (for the human)

**Current behaviour.**
- Decode and metadata rejects do not hold the pointer. Only embed-time and put-time rejects do.
- This departs from the literal wording of D-39 item 3. It keeps D-33's "never a mix".

**Option A (current).**
- The new run is served without the rejected summaries.
- The gap shows only in the report and the ledger's `rejectedTotal`, so rag cannot tell "missing" from "rejected".
- m1 applies.

**Option B (hold the pointer).**
- The check goes **before the first write**, not at the end. A check at the end would already have rewritten `runId` on reused vectors.
- The previous run stays served in full, with zero writes and zero embeds.
- A rerun of the same Spark run never succeeds, because the rejects are deterministic. A first deployment stays at `NoCurrentRun`.
- m1 becomes moot.

**Middle option.** A configured maximum on rejects, default 0, checked before the first write.

## Open questions from the reviewer (for the human, not verified)

1. **Reader IAM.** `QueryVectors` with a filter or `returnMetadata` may also need `s3vectors:GetVectors`. infra-engineer verifies this in Phase 12.
2. **Windows.** The vector pointer has no window set. A window the run does not cover returns empty hits, not a typed `WindowNotServed`. Is that acceptable for semantic search?
3. **Error class.** `EmbeddingModelMismatch` is classified as server-error. After a model-change load, "reopen and retry" is the right reaction. Services (Phase 10) decide.

## Backlog notes

- **Multi-loader races** (D-35): the Phase 12 lease closes them.
- **Phase 12 adapter work:** `CredentialedVectorWritePort` and QueryVectors paging; ENHANCED or CLASSIC mode (CLASSIC post-filtering with many stale vectors can under-fill top-K); SSE-S3 or KMS; verify the service limits live.
- **D-39 item 2:** `textRef` names an object nothing writes yet. rag must not treat it as evidence until the writer lands.
