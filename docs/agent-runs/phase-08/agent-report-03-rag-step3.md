# Phase 8 step 3: rag-engineer report, templates, goldens, smoke tests, semantic context, metric guard

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run (D-02 item 3).

## Orchestrator verification (2026-10-29)

- **Scope.** 45 new files, all under `modules/rag/src/**` and `prompts/**`: 27 template resources, 17 Scala files and 1 JSON schema. rag modified nothing outside its tree. The other working-tree changes at verification time belong to storage-engineer's parallel step 2.
- **Checksums.** I recomputed the 17 Scala files and `prompts/schemas/semantic-context-v1.schema.json`, and all match the report. The report lists the full sha256 of each.
- **Storage types.** No `scholarchain.storage.vectors` type is referenced in rag, as the work order required for the parallel run.

## Results (summary)

- **Template spec** (`templates/SummaryTemplate.scala` and the resource README):
  - It covers all five Spark document types, sentence by sentence.
  - It is a grammar used only to validate. rag renders nothing.
  - **Change rule.** A text change is a spark-engineer change that bumps `Summaries.FormatVersion`, which re-keys every summary. rag then updates the spec and goldens in the same phase.
- **Goldens:**
  - Location: `modules/rag/src/main/resources/scholarchain/rag/templates/spark-summary-format-v1/`.
  - Contents: `inputs.json`, `manifest.json`, 24 texts, and 3 "no document" entries.
  - Loader: `SummaryGoldens.load()`.
  - **They were derived by hand from `Summaries.scala` and have not been compared with real Spark output.** That comparison is step 4.
- **Chunking policy** (`chunking/Chunker.scala`): versioned, deterministic and bounded, with a licence gate. It is unit-tested but not used, because the corpus has no abstracts.
- **Embedding versioning** (`embedding/EmbeddingVersioning.scala`):
  - `EmbedNew`, `Reuse` or `Reembed` by fingerprint;
  - `PinnedQueryEmbedder` refuses an embedder whose model is not the run's model.
- **Similarity-preserving fake** (`embedding/HashingTextEmbedder.scala`): feature hashing over unigrams and bigrams, implementing core `TextEmbedder`.
- **Retrieval smoke tests** (`RetrievalSmokeSpec`):
  - the corpus has 13 documents;
  - exact orders are asserted for Q1 to Q4;
  - Q5 and Q6 are negative controls;
  - an assertion built into the suite checks that the SHA-256 fake fails.
- **Semantic context** (`semantic/SemanticContext.scala` and `prompts/schemas/semantic-context-v1.schema.json`):
  - every item and the context are marked `CONTEXT_ONLY`;
  - the text is verified against `textHash`;
  - output is bounded and deterministic, with uPickle and strict decoding;
  - the prompt rendering is delimited.
- **Metric guard** (`verify/MetricGuard.scala`):
  - A metric claim is accepted only with deterministic graph or metric evidence of a fitting type.
  - Vector hits never support one, even when their text holds the same number, and the guard never reads evidence text.
  - `enforce` downgrades a rejected claim to UNSUPPORTED.

## Tests and probes

`sbt -batch rag/test`: 78 tests, 0 failed, 6 suites. Every sbt command ran under the lock.

| Probe | Result |
|---|---|
| 1. Smoke tests run with the core SHA-256 fake | 4 of 7 fail |
| 2a. Metric guard, semantic check off | 2 of 14 fail |
| 2b. Metric guard fully disabled | 9 of 14 fail, including the "same number in the vector text" test |
| 3. A golden number altered (0.490 to 0.489) | fails |
| 4. Text hash check skipped | fails |

All files were restored, and the sha256 values are identical. One compound command was blocked by the guard (`unknown-cwd-target`) before it ran. `rag/scalafmtCheck` was not run, because another agent held the lock.

## Open items

- **Config keys requested (domain-engineer). They need the human, because they are a contract change.** rag takes these as validated constructor arguments with no defaults:
  - `rag.semantic_context.max_items`, `max_item_chars`, `max_total_chars`, `max_source_chars`;
  - `rag.chunking.policy_version`, `max_chars`, `overlap_chars`, `max_chunks`, `max_input_chars`, `permitted_licenses`.
- **`metricVersion` attribute.** METRIC evidence must carry it. Either the Phase 9 evidence builder sets it, or it is promoted to a core field.
- **`MetricClaimDetector`** is a conservative text heuristic. Synthesis must therefore declare its metrics.
- **VectorHit adapter follow-up, after step 2:**
  - map storage's `VectorHit` to `RetrievedHit`, taking dimension and metric from the pinned model;
  - refuse a model mismatch;
  - keep the dropped counts.

  The `SemanticTextSource` implementation that reads ordinary S3 is storage's, behind a port.
