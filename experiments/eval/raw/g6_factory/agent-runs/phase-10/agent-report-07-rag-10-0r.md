# Agent report 07: rag-engineer, 10-0r (typed model mismatch, port refresh, classpath prompts)

The orchestrator archived this from the agent's final report on 2026-11-01. It is a summary, not a verbatim copy.

- **STATUS:** BLOCKED-ON. test-engineer must make mechanical `tests/**` fixes for the public type changes, and the human runs `sbt check`. Writes were confined to `modules/rag/**`, and `prompts/**` was not touched (no version bump).
- **Deliverables:**
  - **P-7 (model mismatch):**
    - `rag.embedding.ModelMismatch(expected, actual)`, with code `EMBEDDING_MODEL_MISMATCH`.
    - It is carried in `RetrievalError.mismatch`, `SemanticReport.modelMismatch` and `CallOutcome.Failed`.
    - `PinnedQueryEmbedder.of` now returns `Either[StorageError, …]`.
    - The audit code goes into the existing `QueryAudit.abstentionReason` (no core change).
    - The answer gets a code-composed limitation line, added after the answer or abstain decision; the graph claims are identical to a healthy run.
    - `rag.runtime.RuntimeHealth` and `HealthSnapshot` expose `ready` and `notReadyCodes`.
  - **P-6 (port refresh):**
    - `rag.runtime.PortRefresher` reopens the graph and vector ports and swaps each one atomically. It has no threads, and the caller drives `tick(nowMs)`.
    - A query in flight keeps its graph session and one vector snapshot.
    - A failed refresh keeps the old port and records the failure.
    - Stale hints are only `NoCurrentRun` and `WindowNotServed`, rate-limited by `minStaleGapMs`; the interval is the guarantee. Storage has no typed "pointer moved" error.
  - **C-10 (classpath prompts):** `PromptLibrary.loadFromClasspath()` shares every check with `load(Path)`. A test pins that the classpath load and the repository-directory load are identical.
  - **Phase 8 m1:** `HashingTextEmbedder` was already in test. `GraphPortProvider.fixed` was moved to the test tree as `FixedGraphPortProvider`. rag main now has no fake-like classes.
  - **P-3:** the pipeline accepts query ID = session ID. `QueryRequest.forSession(...)` delegates to `QuerySessions.sessionIdFor`. Replay is pinned by a test.
- **Public type changes:**
  - `PinnedQueryEmbedder.of` returns `Either[StorageError, _]`;
  - `GraphPortProvider.fixed` was removed;
  - `RetrievalError`, `SemanticReport` and `QueryPipeline` gained defaulted fields or parameters;
  - `SemanticRetriever` has a private primary constructor plus `over` and `snapshot`.
- **Results:**
  - `sbt -batch rag/Test/scalafmt rag/test`: EXIT 0, 593 passed, 0 failed.
  - `rag/scalafmtCheck rag/Test/scalafmtCheck services/Test/compile`: EXIT 0.
  - `crossModuleTests/Test/compile`: EXIT 1 (expected; see below).
  - LF OK.
- **BLOCKED-ON evidence (`tests/**`):**
  - `Phase9Pipeline.scala:434` calls `GraphPortProvider.fixed`;
  - `SparkVectorLoadQueryContractSpec.scala:877` calls `fail(m)`, which must become `m.message`;
  - `Phase9Vectors.scala:196` builds `IllegalStateException(m)`, which must take `m.message`;
  - the `BedrockSpike.scala` errors at lines 447-473 are cascades.
- **Open items:**
  - a config key for `minStaleGapMs`;
  - optionally, a first-class `StageAudit.code` (a core change);
  - no test yet for the limitation line on the abstained path.
