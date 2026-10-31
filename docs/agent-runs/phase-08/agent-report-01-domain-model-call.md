# Phase 8 step 1: domain-engineer report, the core model-call port

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run (D-02 item 3).

## Orchestrator verification (2026-10-29)

- **Scope.** `git status --porcelain` shows only the 3 new files below, plus `docs/agent-runs/phase-08/`. No file was modified.
- **Checksums.** All 3 match the report:

| File | sha256 |
|---|---|
| `modules/core/src/main/scala/scholarchain/core/modelcall/ModelCall.scala` | `d9fb2baf7d6130d3e89b620125c1d21dd6eca3e40b3dc968bc8a14ef0b99363e` |
| `modules/core/src/main/scala/scholarchain/core/modelcall/ModelCallFakes.scala` | `cf558ad28937f090eeac01fa5fc318343dd18d36e035245aa008671c2c8741be` |
| `modules/core/src/test/scala/scholarchain/core/ModelCallSpec.scala` (new, 27 tests) | `01f9e90852d72e9fd3940823112cda4ba29d951fc60d3e6730a0a0ab675ca31a` |

- **Lock.** The sbt lock directory is absent, so it was released.

## Results (summary)

- **Package `scholarchain.core.modelcall`:**
  - `ModelCallError`: `Transient` (the only retryable case), `Permanent`, `InvalidInput`.
  - `ModelCallLimits.of` has no default. `ForTests` is a labelled fixture.
  - `EmbeddingModelIdentity`: `of` and `fromSettings`, with the same fingerprint format as storage.
  - `LlmModelIdentity`, `TextEmbedder` (`embed` and the final `embedChecked`).
  - `LlmRequest.of` (bounded), `LlmResponse`, `TokenUsage`, `LlmPort`.
- **Fakes:**
  - `DeterministicTextEmbedder` uses the same SHA-256 algorithm as storage's, so vectors are identical.
  - `DeterministicLlm` gives scripted or hashed answers, with fault hooks and truncation to `maxOutputTokens`.
- **No config keys, no dependencies.** Run IDs are unaffected.

## Tests and probe

- `core/testOnly` ModelCallSpec plus 2 guard specs: 32 tests, 0 failed.
- `core/test`: 380 tests, 0 failed. Whole-build `Test/compile`: success.
- **Probe.** `embedChecked` with its size check disabled: 2 tests failed. The file was restored and the sha256 matches.
- **Guard.** One combined command was blocked (`unknown-cwd-target`) before it ran. The agent split it.

## Risks for storage-engineer (step 2)

- The core fake rejects empty or oversize text with `InvalidInput`. The storage fake accepted any text.
- The hooks take `ModelCallError`, not `StorageError`. Identity constructors return `Either[Vector[String], _]`. Storage maps both: Transient goes to `StorageError.Transient`, everything else to a non-retryable error.
- There is no batch embed. There is no LLM version config key; rag obtains the LLM identity itself.
