# Phase 8 D-05 item 3: rag-engineer report, documented rag constants

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design.

## Orchestrator verification (2026-10-30)

All 4 files match the reported sha256 values.

| File | Action | sha256 (prefix) |
|---|---|---|
| `modules/rag/src/main/scala/scholarchain/rag/semantic/SemanticContext.scala` | modified | `6ebee45bdaa9` |
| `modules/rag/src/main/scala/scholarchain/rag/chunking/Chunker.scala` | modified | `8aeceb20dbae` |
| `modules/rag/src/main/scala/scholarchain/rag/verify/MetricGuard.scala` | doc only (D-05 item 4) | `5814698b60e1` |
| `modules/rag/src/test/scala/scholarchain/rag/RagDefaultsSpec.scala` | created (4 tests) | `dc72141eaa81` |

## Results

Each constant is documented with its unit, the reason for the value, and "to be promoted to core config (backlog D-05 item 3)".

| Constant | Value |
|---|---|
| `SemanticContextBounds.DefaultMaxItems` | 8 |
| `SemanticContextBounds.DefaultMaxItemChars` | 1200 |
| `SemanticContextBounds.DefaultMaxTotalChars` | 6000 |
| `SemanticContextBounds.DefaultMaxSourceChars` | 16384 |
| `ChunkingPolicy.DefaultV1Version` | `rag-chunking-v1` |
| `ChunkingPolicy.DefaultV1MaxChars` | 1500 |
| `ChunkingPolicy.DefaultV1OverlapChars` | 200 |
| `ChunkingPolicy.DefaultV1MaxChunks` | 32 |
| `ChunkingPolicy.DefaultV1MaxInputChars` | 48000 |

- **How the defaults are built.**
  - `SemanticContextBounds.Default` is built through `of(...)`.
  - `ChunkingPolicy.defaultV1(limits)` also goes through `of(...)`. It is refused if `limits.maxEmbeddingChars` is below 1500.
- **Permitted licences.** They stay a required argument, and an empty set refuses every text.
- **Judgement call.** `maxTotalChars` 6000 is half of a 12000-character prompt budget, a figure taken from the entity-resolution policy. It is not derived from a core limit.
- **`metricVersion`.** The MetricGuard doc records that the Phase 9 evidence builder sets it (D-05 item 4).

## Tests

`rag/scalafmtCheck`, `rag/Test/scalafmtCheck` and `rag/test`: `[success]`. 97 tests, 0 failed. The exit code was hidden by a pipe to `tail`; the `[success]` line covers all three commands. This change has no probe, because it is constants plus validation tests only.
