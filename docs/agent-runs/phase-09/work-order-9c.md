# Work order 9c (rag-engineer): SemanticContextAgent, EvidenceBuilderAgent

Issued by the orchestrator, 2026-10-31.

You own modules/rag/** and prompts/**. A test-engineer may run in parallel on tests/** (T1); do not touch tests/**, storage or core.

Read first: docs/agent-runs/phase-09/prompt.md, decisions.md (D-01, D-02 esp. Q5, Q7), agent-report-01-domain-9-0.md (core `RagBounds`, `RuntimeBounds`), agent-report-04-rag-9a.md, agent-report-05-rag-9b.md (RetrievalReport, evidence-ID scheme, `evidenceKind`), the Phase 8 rag code (`semantic/SemanticContext.scala`, `retrieval/SemanticRetrieval.scala`, `verify/MetricGuard.scala`, `embedding/*`), Phase 8 `decisions.md` D-04 Q2 (vector text is context only), its backlog, and storage `vectors/VectorQueryPort.scala` and `dynamodb/EvidenceBundle.scala` (`EvidenceBundles.check`, `BundleId`).

Deliver:
1. **SemanticContextAgent** over `VectorQueryPort` only (via the existing `SemanticRetriever` where it fits):
   - Selects which index(es) to query from the plan, by a fixed closed mapping, never from text: researcher profiles, community summaries, representative-paper summaries, topic descriptions, path summaries (only for paths 9b found), for SEMANTIC_EXPLANATION and TOPIC_FILTER, and as optional descriptive context for other operations if you justify it.
   - TOPIC_FILTER through the `topicIds` filter key, as context only (D-02 Q5): it never filters or changes deterministic graph results.
   - Query embedding through the core `TextEmbedder` port. The question is data. topK from `runtime.vector_top_k`.
   - Returns semantic context items (PROFILE / TEXT_CHUNK) with the vector score, source pointer (`textRef`, key), model identity, the vector run ID, and the hash-checked text. The vector run and the graph run of one query are recorded separately; if both stores record a common upstream run or snapshot, check it and make a mismatch a typed, visible outcome (decide and document).
   - Never treats similarity as proof of an edge or a metric. Every item keeps the context-only marker (Phase 8 D-04 Q2).
2. **Strict context read (Phase 8 backlog n1):** a strict `SemanticContext.fromJson` (or equivalent) that refuses input without the context-only marker or with unknown keys.
3. **Rag constants to config (Phase 8 D-05 item 3):** switch the semantic-context and chunking bounds to `Settings.ragBounds` / `RagBounds` (the defaults equal the former constants). Keep the `rag-chunking-v1` version token in code.
4. **`HashingTextEmbedder` out of rag main (Phase 8 backlog m1):** move it to rag test scope, or fence it so production wiring cannot construct it (and say how a fake detector could find it). Do this before Phase 10.
5. **EvidenceBuilderAgent:** assembles one bounded core `EvidenceBundle` per query:
   - `researcherIds` = resolved IDs; `graphEvidence` = IDENTITY_MATCH + 9b graph evidence; `semanticContext` = 9c items only. Deterministic and semantic evidence are never mixed: an item's `evidenceType.isSemantic` decides its list, and a misplaced item is refused.
   - `bundleId = BundleId.of(queryId, evidence IDs)`, with a distinct caller-supplied queryId per query (Phase 7 backlog D-22). Scores stay in the bundle content and out of the bundle ID (D-02 Q7). Prove determinism: the same inputs give a byte-identical bundle; a different queryId gives a different bundle ID.
   - Every METRIC item has a `metricVersion` attribute (Phase 8 D-05 item 4); one without it is refused, not defaulted.
   - Bounds `runtime.max_graph_evidence_items` and `runtime.max_semantic_evidence_items`, plus the `rag.semantic_*` character bounds. Over budget: semantic context is dropped first, in a deterministic order, and recorded. Graph evidence an operation needs is never silently dropped: if it does not fit, that operation is marked "evidence over budget" for the answer stage (an abstention), never answered from partial evidence.
   - Dedupe by evidence ID (identical content only; the same ID with different content is refused). Every text has a matching `textHash`.
   - The bundle passes storage's `EvidenceBundles.check` (call it in tests) and core validation.
   - Also returns, for 9d: per-operation evidence-ID lists, resolver readiness and abstentions, unsupported operations (INSTITUTION_FILTER), context-only operations, and the bounds used.
6. **Feature tests** in modules/rag/src/test/** for each behaviour, including:
   - index selection by operation;
   - topic filter does not change graph results;
   - a vector hit never appears in `graphEvidence`;
   - a metric-looking number in vector text is still only context;
   - the strict-read refusals;
   - bounds and drop order;
   - an over-budget operation abstains;
   - METRIC without `metricVersion` refused;
   - dedupe and conflict;
   - bundle determinism and the queryId distinction;
   - `EvidenceBundles.check` passes;
   - a test through the real `ExecutorVectorQueryPort` with the in-memory executor if it is reachable from rag test scope (Phase 8 `StorageDeployment` helper).

Rules:
- No LLM in these stages. No new dependencies, no AWS, no model calls. Bounds only from config.
- sbt lock: run sbt only as `mkdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock && { sbt ...; rc=$?; rmdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock; }`. Never rmdir the lock unless your own mkdir just succeeded in that chain; if it fails, another agent holds it: use Metals tools and retry later.
- Final checks: `rag/test`, `rag/scalafmtCheck`, `rag/Test/scalafmtCheck`, LF endings (`git ls-files --eol`; new files 0 CR bytes). Full `sbt check` is the human's gate: BLOCKED-ON human for it if all else passes.
- If you change a public type that test-engineer's in-progress T1 tests use (9a types), say so explicitly in the report.
- Return the standard structured report (STATUS, OWNER, WORK ORDER, FILES CREATED/MODIFIED with sha256, COMMANDS RUN with exit codes, TEST RESULTS with counts, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE), plus the public types for 9d and test-engineer, the index-selection table, and the drop policy.
