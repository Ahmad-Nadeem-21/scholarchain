# Phase 7 S4c (S3 Vectors): storage-engineer report, shared pointer, no runtime create, config adoption, query side

Assembled by the orchestrator from the subagent's final report (D-38, D-39). This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run.

## Orchestrator verification (2026-10-28)

**Scope.** `find .` for files newer than `agent-report-20-domain-embedding-config.md`, with the usual paths pruned. It lists exactly the 19 files the agent named, all under `modules/storage/`, plus the orchestrator's own `decisions.md`.

**Checksums.** All 19 `sha256sum` values match the agent's final values. The S4a files it did not modify are unchanged from `agent-report-18`:
- `S3VectorsManifest` `978fb618…`
- `SummaryRecord` `249a8190…`
- `VectorMetadata` `a46d3be4…`
- `S3VectorsManifestSpec`, `S3VectorsRunReaderSpec`, `SummaryDecoderSpec` and `VectorMetadataSpec`

**Other checks.**
- `grep` finds no `software.amazon` import and no `def delete|remove|drop|truncate|create` in `vectors/`.
- `tasklist` shows only the two pre-existing `java.exe` processes, PIDs 39564 and 47656.

## Results (summary)

**Tests.**
- The final run was `storage/testOnly scholarchain.storage.* scholarchain.consumer.*`. It exited 0 with 877 succeeded and 0 failed, up from 817.
- `storage/scalafmtCheck storage/Test/scalafmtCheck` exited 0.
- `Test/compile` across the build exited 0.
- (a) to (g) still pass.

| Suite | Tests | Note |
|---|---|---|
| `VectorQuerySpec` | 27 | new |
| `NoRuntimeCreateSpec` | 4 | new |
| `VectorReadOnlySeparationSpec` | 13 | new, compile-fail |
| `S3VectorsRunLoaderSpec` | 45 | reworked |
| `VectorIndexGuardSpec` | 12 | reworked |

**Shared pointer (D-39 item 1).**
- There is one item per (environment, runScope), `vector-pointer#current-run` (`s3v-run-pointer-v2`). It records `currentRunId`, `generation`, `loadToken`, and the embedding model ID, version, dimension and metric.
- Loader order:
  1. verify the 5 indexes, read-only;
  2. read the pointer once;
  3. read the inventories;
  4. write all 5 indexes;
  5. advance once, last, with a generation compare-and-set.
- A failure on any index k leaves the pointer untouched, and readers keep serving the previous run. Both the loader and the reader test this for every k.
- Ledger record versions moved to `dynamodb-vector-load-status-v2` and `dynamodb-vector-last-attempt-v2`, with `pointerBefore` and `pointerAfter`.

**No runtime create (D-39 item 4).**
- `createIfAbsent`, `mayCreate` and `verifyOrCreate` are removed. `VectorIndexAdmin` can only describe.
- A missing index gives `StorageError.IndexMissing`.
- Three guards: reflection over 20 types, a source scan, and compile-fail checks.
- The README and `VectorIndexSpec` hold the Terraform index spec:
  - name `<type>-<env>-<scope>`, float32;
  - dimension and metric from config;
  - non-filterable keys `[evidenceIds, textHash]`;
  - the four claim tags;
  - the runtime IAM split: the reader gets `GetIndex`, `QueryVectors` and the ledger's `GetItem`; the loader also gets `PutVectors`, `GetVectors` and `ListVectors`.

**Config.** `EmbeddingModelIdentity.fromSettings(core EmbeddingModelSettings)`.

**Query side.**
- **Opening.** `ExecutorVectorQueryPort.open` reads the pointer once and verifies all 5 indexes against the pointer's model. `NoCurrentRun`, `IndexMissing`, `TargetNotClaimed`, `ScopeMismatch` and `Invalid` each refuse with zero vector queries.
- **Pinning.** The port stays pinned to the run it opened on. Services reopen it after each completed load.
- **Queries.** `VectorQuery(documentType, queryVector, model, topK, entityId?, window?)`. The filter is `$and` of `$eq` clauses only: `runId` (always the pinned run, never a caller field), `documentType`, `entityId?` and `windowKey?`. No free-form filters are accepted.
- **Defensive drops**, each counted: hits from another run or another model, hits outside the request, and malformed hits. Duplicate keys, or more hits than topK, refuse the whole result.
- **Model.** A different query model is refused with `EmbeddingModelMismatch`.
- **topK.** Bounded by the configured `query.max_vector_limit`, and never above the service's 10,000. Filter constraints are capped at 100.
- **Credentials.** The reader's credential and connection types cannot reach the loader, and the read port has no `put`, `list`, `get`, `create` or `delete`. Compile-fail checks with positive controls cover this.
- **Hits.** `VectorHit(summaryId, distance, metadata, textRef = KeyLayout.summaryText(summaryId))`. Nothing writes the text object yet (D-39 item 2).

**New `StorageError` cases.** `IndexMissing`, `NoCurrentRun` and `EmbeddingModelMismatch`. `WindowNotServedConsumerSpec` classifies them.

**Probes.** P1 to P12, P14 and P8b. Each one failed its targeted tests and was restored by sha256.
- **P8b** removed both the run filter and the defensive drop. The old-run key was served, which shows that each of the two layers is load-bearing.
- **P5 needed a second run.** In the first run the compile-fail snippet was not recompiled. The agent fixed this by naming the types in a real-code test. A clean build re-evaluates the snippets, which is why the human's gate is `clean check`.

## Open questions from the agent (for the human)

1. **Does a decode or metadata reject hold the pointer?**
   - What the code does: the pointer is held for vectors rejected at embed or put time. A record the decoder or the metadata limits refused never becomes a vector, so it does **not** hold the pointer.
   - The conflict: D-39 item 3 says "a rejected vector blocks the pointer". The S4b report said "zero rejected vectors".
   - Should decode and metadata rejects also hold the pointer? That would be a one-line change.
2. **Phase 12 (infra-engineer):** index mode (ENHANCED or CLASSIC), and SSE-S3 or KMS encryption for the vector bucket.
3. **topK bound.** Is `query.max_vector_limit` the right topK bound, or should vector queries have their own key?
