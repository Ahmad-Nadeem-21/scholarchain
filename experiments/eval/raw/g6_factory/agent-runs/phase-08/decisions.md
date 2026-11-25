# Phase 8 decisions log

Assembled by the orchestrator. Each entry quotes the human's own message in the Phase 8 orchestrator session or restates it closely. This file records decisions. It is not a ratification statement and does not replace `human-gate.md`, which only the human writes.

## D-01 (2026-10-29): post-Phase-7 factory-engineer pass ratified

**Decision (human, verbatim in substance):** the human ratified the post-Phase-7 factory-engineer pass (Phase 7 D-43 item 3):
- `.claude/skills/**` is owned by factory-engineer (`docs/agents.md`, `factory-engineer.md`);
- the warm-sbt block is removed from `session-start.sh`.

**Commit:** `36485a6`, the HEAD at the start of this session (`git rev-parse --short HEAD`). Its message is "Factory: own .claude/skills/**, remove warm-sbt block (Phase 7 D-43 item 3)", which is the factory-engineer pass. The working tree was clean at session start.

## D-02 (2026-10-29): schedule reset for Phases 8-17 (due Nov 25, 11 PM CST)

**Decision (human, verbatim in substance):**

1. One code-reviewer pass per phase step. Only critical, major and security findings block. Minors and nits go to the backlog. Re-review only after a major fix.
2. Each review work order carries a focus list of 3 to 5 items.
3. A targeted `testOnly` plus a probe after every dispatch. One foreground `sbt -batch clean check` per phase.
4. Two parallel tracks are allowed for disjoint owners (an infra track for Phases 12-13 from Nov 4). At most one sbt/JVM at a time.
5. `docs/integration-contract.md` is the shared cross-track contract. Changes need the human's approval.
6. Real AWS adapters get their own app-track step, Nov 12-14.
7. AWS: smoke deploy Nov 14. The full bounded session is Nov 17-19, and it also covers the Phase 7 and Phase 8 bounded AWS suites.
8. The Phase 7 D-31 standing policies carry over. Stop only for reserved decisions, usage limits (no auto-continue), or the gate.

**Orchestrator note on item 1.** This narrows Phase 7 D-31 item 3a, under which minors and nits were fixed in the next dispatch for the same owner. From Phase 8 they go to the backlog instead.

**Orchestrator note on item 5.** `docs/integration-contract.md` does not exist yet (read-only check, 2026-10-29). Under the ownership map, `docs/**` is documentation-engineer's, so documentation-engineer writes it when the human orders it.

## D-03 (2026-10-29): Q-b, model-call port

**Decision (human, verbatim in substance):** embedding and LLM calls go through a dedicated model-call port (in core or rag, not storage), with an in-process fake.
- No AWS SDK model client outside storage. `AwsSdkConfinementContractSpec` stays as it is.
- The real Bedrock adapter is built in the Nov 12-14 adapter step.

This closes the Phase 7 backlog item "Q-b, before Phase 8 (D-15, from review-report-05)".

**Orchestrator note (read-only, for the inventory).** Today the embedder port is `scholarchain.storage.vectors.TextEmbedder` (`VectorStore.scala:64`) with the fake `DeterministicTextEmbedder` (`:77`), and `EmbeddingModelIdentity` is in `VectorLayout.scala:121`, all in storage. Under D-03 the port leaves storage. Because the vector loader in storage calls the embedder, and rag already depends on storage (a storage-to-rag edge would be a cycle, CLAUDE.md boundary rule 7; shared types go to core, rule 6), the port has to be in core. Read together with "no AWS SDK model client outside storage", the real Bedrock adapter (Nov 12-14) would then be a storage adapter implementing the core port.

## D-04 (2026-10-29): inventory questions Q1 to Q4; go

**Context.** The orchestrator's read-only inventory, reported in-session on 2026-10-29: S4 coverage, gaps, the single renderer, and the index names.

**Decision (human, verbatim in substance):**

1. **Q1, approved.**
   - rag owns the template spec and the golden texts, and adopts `spark-summary-format-v1`.
   - Spark stays the only renderer.
   - A contract test pins Spark's output to the goldens.
2. **Q2, option (a).**
   - The semantic-context format marks vector text as context only.
   - Claim verification rejects any metric claim whose only evidence is a vector hit.
   - Add the test proving that metrics come only from graph or metric evidence.
3. **Q3.**
   - **Topic IDs:** storage derives them from `evidenceIds` into a metadata filter key. No Spark change.
   - **`sourceDataset`:** not added, because a constant carries no information. Recorded as a justified deviation.
   - **Institution IDs:** a deviation, because Spark writes no institution summaries.
4. **Q4.** The core model-call port covers embedding and LLM text calls now. The LLM shape is minimal (request, response, model identity). Each has an in-process fake.
5. **Retry counts go into the RunLedger.**
6. **Sequence.**
   - Step 1: domain-engineer.
   - Then step 2 (storage-engineer) and step 3 (rag-engineer) in parallel, under D-02 item 4: disjoint owners, at most one sbt/JVM at a time.
   - Then step 4 (test-engineer).
   - Then step 5: one code-reviewer pass. Focus: one renderer; metrics never from similarity; port boundaries; `textRef` resolution; smoke-test non-vacuity.
   - Then report to the human for the gate.
   - Stop on usage limits.

**Scope deviations recorded by this decision:** no `sourceDataset` metadata key (constant `scholarchain`); no institution IDs (Spark writes no institution summaries).

**D-04 progress.**
- **Step 1:** done (`agent-report-01-domain-model-call.md`).
- **Steps 2 and 3, run in parallel:** done (`agent-report-02-storage-step2.md`, `agent-report-03-rag-step3.md`).
- **Step 3b**, the VectorHit adapter (an orchestrator-added follow-up): done (`agent-report-04-rag-step3b.md`).
- **Step 4:** interrupted by a usage limit (`repair-01-test-step4-interrupted.md`).

**Orchestrator note on item 6 (one JVM).** The two parallel agents each run sbt. To keep at most one sbt JVM, both work orders require an atomic `mkdir` lock directory before any sbt command, and its removal afterwards. The Metals MCP server is one shared, already-running server, so Metals tool calls do not take the lock.

## D-05 (2026-10-30): step 2 and 3 open questions; step 4 re-dispatch

**Context.** `agent-report-02-storage-step2.md` (the topic ID format, the overflow policy), `agent-report-03-rag-step3.md` (the config keys, `metricVersion`), and `repair-01-test-step4-interrupted.md`.

**Decision (human, verbatim in substance):**

1. **Topic IDs.** Only `openalex:T<digits>` is recognised. Any other format is counted and flagged in the load report, never silently dropped.
2. **More than 16 topics.** Truncate to 16 and flag. The full list stays in `evidenceIds`.
3. **rag size and chunking settings.** Code constants in rag for now (the Phase 7 n3 precedent), documented. Backlog: promote them to core config.
4. **`metricVersion` on METRIC evidence.** Set by the Phase 9 evidence builder. No core change now.
5. **Go.**
   - Remove the stale sbt lock.
   - Re-dispatch step 4 fresh with the repair-01 inventory: review the partial files first, keep what is correct, never weaken an assertion, finish, compile, and run targeted tests with probes.
   - Then step 5 (one code-reviewer pass), then report to the human for the gate.
   - Stop on usage limits.

**Orchestrator routing.** Items 1 and 3 change production code that belongs to two owners.
- **Item 1** needs a storage change: today a non-matching topic-like ID stays in `evidenceIds` uncounted.
- **Item 3** needs a rag change: today the bounds are constructor arguments with no defaults.

Each is a small dispatch: storage-engineer for item 1, rag-engineer for item 3. They have disjoint owners, so they run in parallel under the lock (D-02 item 4), before step 4, so that test-engineer tests against the final production code.

**Orchestrator action.** The stale lock directory was removed (2026-10-30).

**D-05 progress.**
- **D-05 dispatches:** rag constants done (`agent-report-05`); storage topic flags done (`agent-report-06`).
- **Step 4:**
  - interrupted again by the weekly limit (`repair-02`);
  - the human wrote "continue";
  - the third dispatch is done (`test-report-01-step4.md`), with 2 defects.

**Orchestrator routing of `test-report-01` (2026-10-31). These are not human decisions.**
- **Defect A.**
  - **What:** the in-memory executor returns a cosine distance of about -2e-16 for an exact match, and rag refuses it.
  - **Route:** storage-engineer.
    - Clamp the fake's cosine distance to at least 0.
    - The port normalizes float noise: a distance in (-1e-9, 0) becomes 0. Anything more negative stays a malformed drop. This way the real adapter cannot produce the same refusal.
    - rag stays strict.
- **Defect B.**
  - **What:** a changed text under an existing key gives `TooLarge`, a decode reject with tolerance 0, instead of `IntegrityFailure`.
  - **Assessment:** the gate property ("the same vector key cannot silently refer to different text") holds. The load is refused, nothing is written and the pointer does not move. `IntegrityFailure` was the orchestrator's wording in the step 4 work order, not a human decision. Under the accepted D-03 design, `IntegrityFailure` is the index-side check (a stored vector under the key with another `textHash`). A changed row in the run's own data is a decode reject.
  - **Route:** test-engineer corrects the expectation of the run-side variant to "refused, with the decode reject naming the key/hash mismatch, zero writes, pointer unchanged". It also adds the index-side variant, a seeded stored vector with another `textHash`, which must give `IntegrityFailure`. No existing assertion is dropped: the pointer, no-write and write-once checks stay.
- **Finding for the gate report.** MetricGuard checks that evidence exists, not that values match. Comparing stated values with evidence values belongs to the Phase 9 claim verifier. It goes to the backlog and is not fixed here.

## D-06 (2026-10-31): gate attempt 01 not counted; Phase 8 accepted

**Attempt 01 (human, verbatim in substance).** "Gate attempt failed at formatting, before any tests ran ... Record this as an attempt that doesn't count."
- **Cause** (`gate-attempt-01-fmt.md`): CRLF line endings in the working tree for 16 storage files, plus one real formatting difference in `S3VectorsRunLoader.scala`. No agent had run storage's scalafmtCheck.
- **Repair:** formatting only, by storage-engineer (`agent-report-08-storage-fmt.md`), verified whitespace and layout only. A factory-engineer backlog item was added.

**Gate (attempt 02).** The human ran `sbt -batch clean check` in the foreground. The orchestrator verified the result (`gate-final.md`):
- EXIT=0, with a final `[success]` after 2198 s at 10:50:56 AM, and 0 `[error]` lines;
- 2302 succeeded, 0 failed, exactly 1 canceled (A7);
- core 380, storage 967, rag 97, crossModuleTests 468; entity resolution 153, hadoop 149 and spark 88 are unchanged;
- the marker is FRESH at 10:50:55 and comes from this run.

**Decision (human, verbatim in substance).** "If green: Phase 8 accepted; record it, including the failed first attempt (formatting) and its cause. Prepare human-gate-draft.md (include the AWS-ingestion and cost/object-count deferral to Nov 17-19, the sourceDataset and institution-ID deviations, and the unrun golden-byte probe) and the git add list. I commit."

The gate was green, so **Phase 8 is accepted.** The orchestrator prepares `human-gate-draft.md` and the add list. The human writes `human-gate.md` and commits.

## Backlog (Phase 8)

- **From `gate-attempt-01-fmt.md` (human, 2026-10-31), for factory-engineer:** every agent's final check runs the same scalafmtCheck tasks as `sbt check` (at least `<module>/scalafmtCheck` and `<module>/Test/scalafmtCheck` for each module it touched). Agents also verify LF endings with `git ls-files --eol`. Until then, the orchestrator adds both to every work order.
- **From `review-report-01` (APPROVE; minors and nits to the backlog per D-02 item 1):**
  - **m1:** move `HashingTextEmbedder` out of rag main, or fence it and add it to the fake detector (rag-engineer, test-engineer). Do this before Phase 10 wiring.
  - **m2:** add the missing phrasings to the metric detector, and make metric declaration mandatory in the synthesis schema (rag-engineer, Phase 9).
  - **n1:** a strict `SemanticContext.fromJson` (rag-engineer).
  - **n2:** tighter evidence-type fit for KCore and Bridge (rag-engineer, Phase 9).
  - **Q1:** check that U+2028 and U+2029 are escaped in prompt rendering (rag-engineer, Phase 9).
- **From `test-report-01`:** the Phase 9 claim verifier compares a claim's stated metric value with the deterministic evidence value. Today MetricGuard checks only that the evidence exists and is of the right type (rag-engineer, Phase 9).

- **D-05 item 3:** promote rag's semantic-context and chunking constants to core config (domain-engineer, then rag-engineer).
- **D-05 item 4:** the Phase 9 evidence builder sets `metricVersion` on METRIC evidence (rag-engineer).
- **From `agent-report-04`:** a get-only object read port (storage-engineer, optional); a rag-to-storage `test->test` edge (build-engineer, optional).
- **From `agent-report-02`:** the SQS adapter accounts for the abort-path release, which uses up one receive from each message in the batch (storage-engineer, adapter step).
