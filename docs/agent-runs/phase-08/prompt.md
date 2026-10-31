# Phase 8 work order

Source: `docs/course-spec.md`, "Phase 8: create embeddings and populate S3 Vectors" (lines 1434-1482), copied verbatim, followed by the human's Phase 8 constraints from the session start (2026-10-29). Decisions D-01 to D-03 are in `decisions.md`.

## Course-spec work order (verbatim)

Purpose:

Build durable semantic retrieval indexes that explain researcher interests, collaboration communities, representative publications, and graph paths while leaving exact graph metrics in deterministic stores.

Why:

Graph traversal answers structural questions exactly. Vector retrieval supplies semantic context about what researchers and communities work on. The final application needs both, but the LLM must never recompute or guess deterministic collaboration metrics from text.

Use this work order:

```text
Use the storage-engineer and rag-engineer in separate delegated work orders to build the embedding and S3 Vectors ingestion path.

Storage-engineer work:
- Implement a bounded embedding work queue using SQS or a manifest-driven batch design.
- Implement vector write batches through the S3 Vectors API.
- Store authoritative source text and generated profile documents in ordinary S3.
- Store vector key, researcher or community ID, relevant time window, topic or institution IDs, document type, source dataset, model version, text hash, and run ID as compact metadata.
- Detect and skip unchanged text by content hash and embedding model version.
- Record failures and retry counts in RunLedger.

Rag-engineer work:
- Define deterministic rendering templates for researcher profiles, community profiles, collaboration paths, and representative-paper summaries.
- Define chunking policies for permitted abstracts or longer text when used.
- Define embedding model versioning.
- Create retrieval smoke tests with known expected researcher, topic, or community neighbors.
- Create a compact semantic-context format for the synthesis agent.

Required indexes:
- researcher-profile-v1
- collaboration-community-v1
- paper-abstract-v1
- collaboration-path-v1
- topic-institution-summary-v1

Run the local contract tests and a bounded AWS ingestion of at least 10,000 vectors or an instructor-approved smaller corpus when the selected dataset subset does not produce 10,000 meaningful units.
Report throughput, rejected records, duplicate handling, query latency samples, index counts, metadata schema, and embedding model version.
```

Gate:

- The same vector key cannot silently refer to different text.
- The embedding model version is stored.
- Source text or generated profile content can be fetched from the vector result through its ordinary S3 pointer.
- Retrieval smoke tests pass.
- Exact counts, shortest paths, components, and bridge metrics come from graph or metric stores, not vector similarity.
- Cost and object counts are reported.

## Phase 8 constraints (human, 2026-10-29)

1. **Local scope only this phase.** The bounded AWS ingestion (at least 10,000 vectors, or an instructor-approved smaller corpus) runs in the Nov 17-19 session (D-02 item 7). This is recorded as a **scope deviation**. It also defers the AWS parts of the report (throughput, query latency samples, cost and object counts) to that session.
2. **Inventory first** (read-only, reported before any dispatch):
   - which Phase 8 storage items S4 already delivered: batch writes, compact metadata, skip-unchanged by text hash plus model version, RunLedger failures, S3 text;
   - what is missing;
   - whether Spark's `Summaries` already renders the profile texts.
   - **There must be ONE renderer.** If Spark already renders the texts, rag-engineer defines and versions the templates Spark uses, rather than adding a second renderer.
   - Confirm that the five index names match the course-spec `-v1` names.
3. **Embedding work queue:** a queue port with an in-process fake. The SQS adapter comes in the adapter step (Nov 12-14, D-02 item 6). Phase 15 measures queue backlog.
4. **Model calls:** through the model-call port with an in-process fake (D-03).
5. **Gate checks to prove:**
   - one vector key can never silently refer to different text;
   - the model version is stored;
   - `textRef` resolves to S3 text;
   - retrieval smoke tests pass with known neighbours;
   - exact metrics never come from vector similarity.
6. **Process:** the D-02 schedule reset applies (one review pass per step, targeted `testOnly` plus a probe per dispatch, one foreground `sbt -batch clean check` for the phase).
7. **Target:** Phase 8 gate by Nov 3.
8. Report the inventory, then wait for the human's go.
