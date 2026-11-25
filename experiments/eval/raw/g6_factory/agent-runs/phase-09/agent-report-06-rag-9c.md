# Agent report 06: rag-engineer, step 9c (semantic context, evidence builder)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed; facts and counts as reported (sha256 prefixes, 16 hex, under `modules/rag/src`).

**STATUS:** BLOCKED-ON human: the final `rag/scalafmtCheck` / `rag/Test/scalafmtCheck` re-run after a formatting-only edit to `Chunker.scala` could not start because of a stale sbt lock (repair-02). Full `sbt check` is the human's gate.

## Files
- Created main: `semantic/SemanticIndexSelection.scala` ec8c9b6e891a3d0f, `semantic/SemanticContextAgent.scala` a019b2dee95cddb2, `evidence/EvidenceBuilderAgent.scala` 29d4eebec89ca39e.
- Created test: `embedding/HashingTextEmbedder.scala` e0285748c7f3511b (moved from main), `embedding/HashingEmbedderFenceSpec.scala` 38b4a77bff208021, `evidence/EvidenceFx.scala` 2ee2d2eda1d8f5cf, `evidence/EvidenceBuilderAgentSpec.scala` b5270085f78ad910, `semantic/SemanticContextAgentSpec.scala` 1758c378c52ea0d8, `semantic/SemanticIndexSelectionSpec.scala` d1449c2bf2609461, `semantic/SemanticContextStrictReadSpec.scala` 0515fc3d6b0ac43e.
- Modified: `semantic/SemanticContext.scala` 2ea022d7bccd5f48 (constants removed, `fromRag`, strict `fromJson`), `chunking/Chunker.scala` e3e8ae89f260bd05 (`fromRag`; `rag-chunking-v1` kept), `retrieval/SemanticRetrieval.scala` 59668020be20352b (embed once per question), `graph/GraphEvidence.scala` 1348fa7e02821f2e (see changes to 9b), test `RagDefaultsSpec.scala` a0c9983d9049973b.
- Deleted: main `embedding/HashingTextEmbedder.scala` (Phase 8 m1).

## Results
- sbt `rag/test` (13:38): 383 passed, 0 failed (302 + 81). `rag/scalafmtCheck` then failed on `Chunker.scala`; fixed by a formatting-only edit; re-check pending (repair-02). Metals per-class tests after the final code all pass; Metals compile of rag and rag-test successful.
- LF: all modified tracked and untracked rag files `w/lf`.

## Design
- **Index selection (closed, code-fixed, never from text):** SEMANTIC_EXPLANATION gives topics, profiles per resolved researcher, communities named by 9b, papers, found paths; TOPIC_FILTER gives topics then topic-filtered profiles and papers (`topicIds`); SHORTEST_PATH gives path summaries for a found path only; COMMUNITY_COMPARISON gives communities 9b named; all other operations make no vector query or embedding. topK = min(`runtime.vector_top_k`, plan vectorLimit); query count bounded by `runtime.max_semantic_evidence_items` (no dedicated key yet); stage timeout applies.
- Semantic items: PROFILE or TEXT_CHUNK, `usage = CONTEXT_ONLY`, `evidenceKind = SEMANTIC_CONTEXT`, `score` = vector distance (`scoreKind = vector-distance`), provenance run = vector run; text and `textHash` consistent (cut text hashed, `fullTextHash` kept).
- **Upstream check:** `BundleRuns(graphRunId, vectorRunId, upstream)`. SameRun, SameSnapshot, Mismatch (snapshots differ: all semantic context withheld), MixedVectorRuns (withheld), NotComparable.
- **Evidence builder:** operations in plan order, each operation's evidence added whole or not at all; over `min(runtime.max_graph_evidence_items, 128)` gives `EvidenceOverBudget` (abstains, never partial). Semantic context cut nearest-first, each cut recorded (CountBound, TotalCharsBound, BundleCeiling, OperationNotAnswered, ItemInvalid). A METRIC item without `metricVersion`, an invalid, misplaced, other-run or unstorable item makes its operation `EvidenceRefused`. Dedupe by ID; same ID with different content fails the build. `bundleId = BundleId.of(queryId, evidence IDs)`; scores out of the ID; core validation and `EvidenceBundles.check` pass. Statuses: Evidenced, ContextOnly, NotReady, NotSupported, EvidenceOverBudget, EvidenceRefused, NoGraphRetrieval, NoEvidence.

## Changes to accepted 9a/9b work
1. `GraphEvidence.foundPath` and `searchBounds` cut to at most 16 attributes (storage bundle limit; a real path bundle was unstorable). Removed attributes stay in the item text: `searchCallLimit`, `stageTimeoutMs`, `verificationCalls`, `depthFromSource`, `depthFromTarget`, `visitedFromSource`, `visitedFromTarget`, `elapsedMs`.
2. `GraphEvidence.ranking`: `subjectIds` capped at 32 (stored limit); all rows stay in text.
3. Rag constants removed (config replaces them); `tests/contracts` uses `SemanticContextBounds.of`, unchanged.
4. `HashingTextEmbedder` gone from rag main; a fence spec checks the main classes.
5. Strict `SemanticContext.fromJson`.

## Decision points and risks (reported)
- **Zero-publications evidence:** the 9b "P = 0" METRIC item has no `metricVersion` (no stored row), so the builder refuses it and its operation abstains. A test named "DECISION POINT" pins this. Either 9b obtains a version or the rule gets an explicit exemption.
- Path summaries are best effort (derived PathId).
- Attribute values over 512 bytes (e.g. long `maximumTeamWorkIds`) make the operation `EvidenceRefused`.
- `QueryAudit` has only `graphRunId`; the vector run is in evidence items and `BundleRuns` (possible domain follow-up).
- Proposed config key `runtime.semantic_max_calls` (domain follow-up).
