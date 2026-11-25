# Phase 8 step 3b: rag-engineer report, the VectorHit adapter and the retrieval entry point

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's.

## Orchestrator verification (2026-10-29)

All 5 files match the reported sha256 values, and the sbt lock directory is absent.

| File | Action | sha256 (prefix) |
|---|---|---|
| `modules/rag/src/main/scala/scholarchain/rag/retrieval/SemanticRetrieval.scala` | created | `d143dcc41590` |
| `modules/rag/src/test/scala/scholarchain/rag/retrieval/StorageDeployment.scala` | created (test fixture) | `77a22f48dbbe` |
| `modules/rag/src/test/scala/scholarchain/rag/retrieval/SemanticRetrievalSpec.scala` | created (15 tests) | `338f4214db13` |
| `modules/rag/src/test/scala/scholarchain/rag/chunking/ChunkerSpec.scala` | scalafmt only | `b2770596780a` |
| `modules/rag/src/test/scala/scholarchain/rag/retrieval/SmokeCorpus.scala` | scalafmt only | `d7f75007106e` |

## Results (summary)

- **Adapter.** `VectorHitAdapter.adapt(result, pinned)` maps storage results to `RetrievedHit`.
  - It refuses a hit whose stored model ID or version differs from the pinned model.
  - It carries the dropped counts over, and never turns a dropped hit into an item.
- **Text source.** `StorageSemanticTextSource` sits over storage's `EmbeddingTextSource`. It reads only the `textRef`s that this retrieval returned.
- **Entry point.** `SemanticRetriever.retrieve`: `PinnedQueryEmbedder`, then `VectorQueryPort.query` (with topK and optional `topicIds`), then the adapter, then `SemanticContextBuilder`. No LLM call.
- **Ports only.** rag main references no storage fakes.

## Tests and probes

- `rag/scalafmtCheck`, `rag/Test/scalafmtCheck` and `rag/test`: 93 tests, 0 failed. Two step 3 test files needed formatting.
- **What the end-to-end tests cover** (the real storage loader, `InMemoryVectorQueryExecutor` and `HashingTextEmbedder`):
  - the known-neighbour orders Q1 to Q4 hold through storage, and the negative control holds;
  - `textRef` resolves and the text hash verifies;
  - a tampered text object is refused, including one carrying an injection;
  - a model-mismatched hit is refused;
  - the dropped counts surface;
  - the `topicIds` filter is any-of.
- **Probes** (applied together): A, model-mismatch refusal off; B, dropped counts zeroed; C, `topicIds` not passed; D, refusals not merged. 5 tests failed. All files were restored, and the sha256 values match.

## Open items

- **Optional, storage-engineer:** a get-only `ObjectReader` port. Today the read path holds an `ObjectStore`, which also has `putIfAbsent`.
- **Optional, build-engineer:** a `test->test` edge from rag to storage. The rag fixture duplicates storage's manifest rule texts.
- **Still open for the human:** the rag config keys, and the `metricVersion` attribute on METRIC evidence.
