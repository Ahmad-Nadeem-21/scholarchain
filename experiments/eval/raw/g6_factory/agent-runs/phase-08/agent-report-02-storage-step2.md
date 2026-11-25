# Phase 8 step 2: storage-engineer report, core port, embedding queue, ledger retries, topic IDs

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run (D-02 item 3). Separately, BLOCKED-ON test-engineer: `tests/**` no longer compiles.

## Orchestrator verification (2026-10-29)

- **Scope.** All changes are under `modules/storage/`: 5 new files and 19 modified files. `git status` shows nothing outside storage, rag, `prompts/`, the step 1 core files and this evidence folder.
- **Checksums.** The README, `SummaryTexts.scala` and every created or modified main file under `vectors/` match the report. The report lists the full sha256 of the test files too.
- **Lock.** The sbt lock directory is absent, so it was released.

## Results (summary)

1. **Core port adopted (D-03).**
   - Storage's `TextEmbedder`, `DeterministicTextEmbedder` and `EmbeddingModelIdentity` are removed. Storage uses `scholarchain.core.modelcall`.
   - Error mapping: Transient is retried; Permanent and InvalidInput reject that text.
   - `EmbeddingModels.of` and `fromSettings` keep storage's dimension ceiling. `DistanceMetric.of` is an exhaustive match.
   - Vectors are unchanged, and a test pins that.
2. **Embedding work queue.**
   - **Port:** `EmbeddingWorkQueue` has no purge or delete.
     - batches of 1 to 10, bounded depth;
     - a lease (visibility timeout) and redelivery when it expires;
     - a per-message ack; a stale receipt is `StaleState`;
     - a dead-letter side after `maxReceiveCount` receives;
     - `QueueDepth(visible, inFlight, deadLettered)`.
   - **Work items** hold only references, never text. The message bound is 8 KiB. The idempotent key is the vector key plus the model fingerprint.
   - **Fake and worker:** `InMemoryEmbeddingWorkQueue` takes an injectable clock. `EmbeddingWorker` reads each text through `ObjectStoreEmbeddingTextSource`, which is bounded and hash-checked.
   - **In the load path:** the accepted semantics are kept. A refusal before the first put enqueues nothing and calls no embedder. The pointer advances last and once. The text check stays before the advance. D-40 is unchanged. A transient fault that outlasts the retries aborts the load and is never turned into a reject.
   - **SQS limits:** cited from the AWS docs.
3. **Retry counts in the RunLedger.**
   - The ledger items are now `dynamodb-vector-load-status-v3` and `dynamodb-vector-last-attempt-v3`.
   - They gain `retries` and `queueRedeliveries`.
   - Reads are strict. v2 items are refused without a migration, because no live load has run.
4. **Topic IDs.**
   - Two new filterable keys: `topicIds`, derived from `evidenceIds`, and `topicIdsTruncated`.
   - The query filter is any-of, rendered as `$or` of `$eq` per ID; the AWS docs say `$eq` on an array matches any element.
   - The filter is allowed for researcher profiles, papers and topics. The fake executor is updated for array values.
   - The index spec is unchanged: the non-filterable keys are exactly `evidenceIds` and `textHash`.
5. **Deviations:** no `sourceDataset` key and no institution IDs. Both are recorded in the README and in `VectorMetadataSchema`.

## Tests and probes

- `storage/test`: 961 tests, 0 failed, 49 suites, no warnings.
- Whole-build `Test/compile`: **fails in `tests/**` only**, with 9 errors. Two specs reference the storage types that were removed: `SparkStorageLoadContractSpec` (lines 111, 2259-2260) and `SparkVectorLoadQueryContractSpec` (lines 50, 54, 360-361, 411, 473).
- **Probes.** M1 to M5 (queue never dead-letters; worker turns an exhausted transient into a reject; ledger drops worker retries; topic clause omitted; topic format loosened) were applied together in one run: 16 tests failed. Each failure was mapped to its mutation by test name. All files were restored, and the sha256 values match.

## Questions for the human (reported at the gate)

- **Topic ID format.** Only `openalex:T<digits>` is accepted, the one scheme the pipeline produces. Core only says topic IDs are "namespaced", which venue and work IDs are too.
- **Overflow policy.** More than 16 topics are truncated with a flag, not refused. The full list stays in `evidenceIds`.

## Risks

- The abort-path release uses up one receive from each unprocessed message in the batch. The SQS adapter should account for that.
- A message is acked when its embedding reaches the loader, not when the vector is put. The queue is per load, and a rerun decides again from the index.
- Vectors from before this change, which have no `topicIds`, get a metadata-only rewrite on the next load.
