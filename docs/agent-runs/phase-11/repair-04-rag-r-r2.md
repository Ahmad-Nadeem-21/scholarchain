# Repair 04: rag-engineer, R-R2 (D-C1, semantic outage made visible)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE for the dispatch gate. `sbt check` was not run.
- **Fix:** a new typed limitation, `SEMANTIC_CONTEXT_UNAVAILABLE`, distinct from NO_CONTEXT_FOUND and EMBEDDING_MODEL_MISMATCH.
  - It has no core, prompt or schema change. The LimitationCode enum is in rag and was not touched.
  - The answer still never abstains only because semantic context failed. The graph answer stays VERIFIED.

## Files changed

| File | Change |
|---|---|
| `modules/rag/.../pipeline/SemanticOutagePipelineSpec.scala` | **New.** 6 tests. |
| `modules/rag/.../evidence/EvidenceBuilderAgent.scala` | `SemanticFailure(operations, index, stage)`. A defaulted field, `EvidenceBuildResult.semanticFailures`, is filled from failed, non-mismatch calls. `stage` is only "embed" or "query", so no store or provider text is recorded. |
| `modules/rag/.../answer/Abstentions.scala` | `semanticOutageLimitation(build)` gives a non-abstaining limitation backed by the recorded failures. A context-only operation whose call failed abstains with UNAVAILABLE. A truly empty result stays NO_CONTEXT_FOUND. |
| `modules/rag/.../pipeline/QueryPipeline.scala` | The outage limitation is appended after the decision to answer or abstain. The audit's `degraded` filter now includes the new code. |

## Results

| Run | Result |
|---|---|
| `rag/test` and scalafmt | 658 passed, 0 failed (45 suites) |
| crossModuleTests: PortFaultInjection, SemanticStoreDegradation, Groundedness, BenchmarkPart2, EndToEndAdversarial | 266 passed, 0 failed |
| The D-C1 KNOWN DEFECT test | now passes |
| BenchmarkPart2 | complete in every category |
| Phase 9 suites | none pinned the old output |

All four touched files have 0 CR bytes.

## Risks and notes

- The failure is recorded in the rag `EvidenceBuildResult`, not in the core `EvidenceBundle`, which has no field for it.
- A partial failure (some semantic calls served) is also worded "unavailable".
- A context-only operation shows as "Not answered: Limitation: …".
- **Readiness is unchanged.** A persistent vector outage does not make the service report not-ready, because only an embedding-model mismatch does. This is open for the human and the review.
- test-engineer may turn the D-C1 KNOWN DEFECT test into a plain regression test (its own file).
