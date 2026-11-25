# Phase 8 step 4: test-engineer report, cross-module tests (third dispatch)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON storage-engineer (defects A and B). The final report came only after a SendMessage request, because the first handback was an interim note.

## Orchestrator verification (2026-10-31)

All 4 files match the reported sha256 values. The sbt lock directory is absent, and no file outside `tests/**` changed.

| File | State | sha256 (prefix) |
|---|---|---|
| `tests/contracts/scholarchain/tests/contracts/SparkStorageLoadContractSpec.scala` | modified (migration, kept from repair-01) | `70f26055b40e` |
| `tests/contracts/scholarchain/tests/contracts/SparkVectorLoadQueryContractSpec.scala` | modified | `3413c383606b` |
| `tests/contracts/scholarchain/tests/contracts/ModelCallAndRendererBoundaryContractSpec.scala` | new | `c28bdf97442a` |
| `tests/contracts/scholarchain/tests/contracts/SparkSummaryGoldenContractSpec.scala` | new (kept from repair-01) | `4a162b26e8c4` |

## Results

- **Task 1 (migrate and compile): done.** `crossModuleTests/Test/compile` exit 0.
- **Task 2 (one renderer): green.** With k = 3, all 24 rag goldens match real Spark output byte for byte (text, textHash, summaryId). There are no extra rows, `noDocument` entries produce nothing, and every Spark text parses under `SummaryTemplate.parse`. SparkSummaryGoldenContractSpec: 28 of 28.
- **Task 3 (metrics never from similarity): green.** A real profile hit used alone is rejected by MetricGuard. With Spark metric evidence the same claim is accepted. **Finding: the guard checks that metric evidence exists, not that the values match.** A coreness claim of 8 against metric evidence of 1 was accepted.
- **Task 4 (real-Spark pin through rag): written, mostly green.**
  - `textRef` resolves (18 items, 5 document types).
  - The model fingerprint is stored and pinned.
  - `topicIds` equal the topic IDs in `evidenceIds`, and a topic filter narrows the results.
  - Ledger `retries` = 2 and `queueRedeliveries` = 7, and a failed load records `retries` = 3.
  - **D-05 on real data:** `unrecognisedTopicReferences` = 0, empty sample, `topicTruncatedRecords` = 0. One injected `openalex:Tabc` is counted and flagged, not rejected, and the pointer advances.
  - Red: defects A and B below.
- **Task 5 (architecture checks): green.** ModelCallAndRendererBoundaryContractSpec: 9 of 9, each check with a positive control. AwsSdkConfinementContractSpec is unchanged and passes.

## Test runs (under the lock)

- Targeted run of the two new suites: 37 passed, 0 failed.
- Full `crossModuleTests/test`: exit 1. 467 run, 463 passed, 4 failed, 42 suites. It started before the D-05 test was added.
- Targeted `SparkVectorLoadQueryContractSpec`: 23 run, 19 passed (including the new D-05 test), 4 failed.

## Defects

- **A (3 tests: rag pin, exact-match hit, for the collaboration-path, community and paper types).**
  - The in-memory query executor computes cosine distance as `1.0 - dot / (na * nb)` (`modules/storage/.../vectors/VectorQueryPort.scala:706`). For an exact match this gives `-2.220446049250313E-16`.
  - rag (`SemanticContext.scala:264`) then refuses the hit as "distance is not a finite non-negative number".
  - Owner: storage-engineer (the source of the distance).
- **B (1 test: "one vector key never refers to different text").**
  - The test expected `IntegrityFailure`. The loader gives `Left(TooLarge(rejected vectors after decoding (the configured tolerance),1,0))`: the changed row is rejected at decode, and the load then fails on the reject tolerance of 0.
  - What holds: the pointer does not move, no vector is written, and the S3 text object is write-once.
  - See the orchestrator routing in `decisions.md`.

## Probes

- Planted-input positive controls: a Bedrock client, an InMemory fake, a rag renderer, and Spark's real renderer. All were detected, and the near misses were ignored.
- **Not run:** the golden byte-flip probe, because the golden loader reads production resources. rag's own probe 3 (`agent-report-03`) already showed that a changed golden byte fails.
- No production file was mutated.
