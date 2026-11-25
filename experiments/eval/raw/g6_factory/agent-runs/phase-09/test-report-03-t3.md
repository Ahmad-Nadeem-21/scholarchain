# Test report 03: test-engineer, T3 (D-03 expectations, groundedness rule 4, Bedrock spike harness)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed; counts as reported.

**STATUS:** BLOCKED-ON rag-engineer (defects D1 and D2; their 12 tests stay failing, named). The spike harness made no AWS call.

## Files (tests/** only, 0 CR)
- **Created:**
  - `tests/integration/scholarchain/tests/support/BedrockSpike.scala` 04223f5b2b104e3485622f4a3b8bb4454e62c93fb6fb9ee07a53b212e7364ff9;
  - `tests/integration/.../integration/BedrockSpikeHarnessSpec.scala` 3f43f30fb2334ac09669dc5d6995eeb2654b966488ffe9ab959d5e23315eebef (40 untagged tests);
  - `tests/integration/.../integration/BedrockSpikeLiveSpec.scala` 10d442a6aa57d99c0c5ca3da8d17791f8376c03310ad5a6b184092aa6bba8cb3 (one test tagged `scholarchain.RequiresAws`).
- **Modified:**
  - `ExecutorBackedResolverSpec` 171b69a1…
  - `BenchmarkPart1Spec` 7638da83…
  - `BenchmarkPart2Spec` 6028a1cc…
  - `GroundednessSpec` df6257a7…
  - `EndToEndAdversarialSpec` f0d10fd2…
  - `Phase9Benchmark` 1394faf0…
  - `Phase9Pipeline` b067ac0b…
  - `benchmark-part1.json` e9f11317…
  - `benchmark-part2.json` a9e87546…
- **What changed:**
  - the D-03 tests are flipped and renamed to "decided";
  - the eight questions that now answer get per-window evidence derived by descriptor from the fixture, plus the window and low-confidence sentences;
  - groundedness rule 4 checks the composed IDENTITY and LIMITATION sentences, with five non-vacuity controls;
  - new adversarial sections F (Q-R1), G (certainty overclaim, 8 phrasings), H (9 forged ZERO items) and I (windowless cap and evidence bounds).

## Results
- **Whole crossModuleTests** under the 4 GB heap cap, run twice with identical results: 791 run, 779 passed, 12 failed, 51 suites, 0 aborted (1325 s, 1386 s). `crossModuleTests/Test/scalafmtCheck` reports `[success]`.

  | Suite | Tests | Failed |
  |---|---|---|
  | BedrockSpikeHarnessSpec | 40 | 0 |
  | AwsSdkConfinementContractSpec (the re-run) | 5 | 0 |
  | BenchmarkPart1Spec | 39 | 3 |
  | BenchmarkPart2Spec | 51 | 4 |
  | ExecutorBackedResolverSpec | 26 | 2 |
  | GroundednessSpec | 43 | 1 |
  | EndToEndAdversarialSpec | 81 | 2 |

- **Peak memory:**
  - the forked test JVM reached a 4737 MB working set under `-Xmx4g` (heap plus non-heap);
  - the sbt JVM reached 1335 MB;
  - all java.exe processes together peaked at 8011 MB.

## Defects (owner rag-engineer)
- **D1, 11 tests.** Q-R1 never resolves a REJECTED_ONLY author on real Spark output.
  - `isLowConfidenceSingleMention` / `impliedOutcome` (`ResearcherResolver.scala` ~620-640) require outcome REJECTED. Spark writes `matchOutcome = UNRESOLVED` for every unlinked mention, including REJECTED_ONLY (`modules/spark/.../pipeline/Identity.scala`).
  - Rex Rook (statuses [REJECTED_ONLY], outcomes [UNRESOLVED]) is therefore IdentityUncertain.
  - The exact-ID path resolves the same researcher with Low, so the two paths are inconsistent.
- **D2, 1 test.** `MetricGuard.isZeroPublications` (~95-100) accepts any non-blank `window`, while `EvidenceChecks.zeroPublicationsProblems` requires a year-range key.
  - With `window = "recently"` the guard returns Deterministic; Unfit was expected.
  - This is defence in depth: the verifier still does not mark the claim VERIFIED.

## Benchmark scores (with D1 present; every miss is X04)

| Score | Part 1 | Part 2 |
|---|---|---|
| Planning | 28/28 | 40/40 |
| Resolution | 27/28 | 36/37 |
| Graph retrieval | n/a | 39/40 |
| Semantic retrieval (scored separately) | n/a | 40/40 |
| Verification | n/a | 28/28 |
| Abstention / answer kind | n/a | 39/40 |
| Audit read back | n/a | 39/40 |

After the D1 repair, every row is expected to be complete. Part 2 would then answer 29 questions and abstain on 11.

## Environment issue (owner build-engineer)
crossModuleTests' cached `update` did not include `bedrockruntime`, although storage's compile classpath does. The compile failed with "Cannot resolve reference to type software.amazon.awssdk.services.bedrockruntime...". A one-time `sbt crossModuleTests/update` fixed it. The human's gate could hit the same stale cache.

## Observations
- A model ID that contains `:` fails rag's version-token check when used as the model version. The harness passes `SCHOLARCHAIN_SPIKE_MODEL_VERSION` (default `spike-v1`). The `synthesis_model_version` key is already in the backlog.
- The windowless P01 picks a different valid 2-hop path than the windowed E03. Both are accepted.

## Spike harness
- **Gating:** it cancels without `SCHOLARCHAIN_BEDROCK_SPIKE=1`, before any client is built. It fails, naming the variable, if a rate, the model ID or the Region is missing, or if a cap exceeds its maximum. The tag keeps it out of `sbt check`.
- **Limits:** at most 30 calls and USD 5, both overridable only downwards. The worst case of each call is charged before the call.
- **Command (variable names only):**

  ```
  AWS_PROFILE=... SCHOLARCHAIN_AWS_REGION=... SCHOLARCHAIN_SYNTHESIS_MODEL_ID=...
  SCHOLARCHAIN_SPIKE_INPUT_USD_PER_MTOK=... SCHOLARCHAIN_SPIKE_OUTPUT_USD_PER_MTOK=...
  SCHOLARCHAIN_BEDROCK_SPIKE=1
  sbt "crossModuleTests/testOnly *BedrockSpikeLiveSpec -- -n scholarchain.RequiresAws"
  ```

  Run it under the sbt lock. Optional variables: `SCHOLARCHAIN_SPIKE_MAX_COST_USD`, `SCHOLARCHAIN_SPIKE_MAX_CALLS`, `SCHOLARCHAIN_SPIKE_MODEL_VERSION`, `SCHOLARCHAIN_SPIKE_THINKING_FALLBACK=1`.
- **Report:** `tests/target/bedrock-spike/spike-<time>.json`, which is gitignored and holds answer text. Its schema is `bedrock-spike-report-v1`: calls, questions, totals, verification, tokenConversion, thinkingField. Stdout carries counts and IDs only.
- **Never executed:** the live wiring in `buildLive` has not run yet.
