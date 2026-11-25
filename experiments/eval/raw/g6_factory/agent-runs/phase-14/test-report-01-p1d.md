# Test report 01: test-engineer, 14-P1d (smoke-fixture Parquet load proof; prompt-version pins)

The orchestrator archived this from the agent's final report on 2026-11-07. It is condensed.

**STATUS:** COMPLETE. Every `crossModuleTests` test passes. No production defect was found, and no production file changed.

## Part A: `SmokeFixtureParquetLoadSpec` (new, 8 tests)
- The committed Spark 4.0.0 fixture is served byte for byte from an `InMemoryObjectStore` at its placeholder root.
- `ParquetGraphRowSource` reads **every table of all four manifests** with no refusal:
  - every row count equals the manifest `rowCount`;
  - `windowKey` is restored on every row of the partitioned tables, with values exactly {2020-2021, 2022-2023};
  - `GraphColumnContract.gate` reports no problems on the 13 contract tables;
  - `provenance` is an object.
- Real Spark output had none of the risky cases: no int64 above 2^53, no INT96, decimal or timestamp, no non-snappy codec, and no unexpected object.
- **The three loaders, run in order** (run with `--with-summary-texts`, then graph, then vector), use the production reader against fakes. All three exit 0.
  - Graph: 31 nodes and 50 edges, equal to the node-role and edge-role `rowCount` sums in the manifest.
  - Embedder: 19 calls, one per `semantic/summaries` row, and vectors were written.
  - A rerun of all three exits 0 with no writes and no embedder call.
- **Alma Testfixture:** exactly one researcher, with these COAUTHORED_WITH edges:
  - 2020-2021: Boris, Cleo and Dario;
  - 2022-2023: Elin, Farid and "D. Testfixture", which is its own researcher row.
  - All 6 edges are in the graph writes in canonical order, with both endpoint nodes present.

## Part B: prompt pins and the forced tool
- The pins now point to `query-planner-v2` (`sha256:8d627e7a...cf9c0b`) and `answer-synthesis-v4` (`sha256:35465fcc...c6b13`). Files: `BedrockSpikeHarnessSpec.scala:686`, `support/Phase9Benchmark.scala:518`, `BenchmarkPart1Spec.scala:239`, `BenchmarkPart2Spec.scala:50`, and `tests/resources/phase9/benchmark-part{1,2}.json`.
- **New `ForcedToolPipelineSpec`** (2 tests):
  - the manifest and `PromptLibrary` agree on the new versions and hashes;
  - in the composed Phase 9 benchmark pipeline, every planner request carries `submit_query_plan` and every synthesis request carries `submit_answer_synthesis`, each with schema text equal to the schema file.
- **`PromptInjectionPlannerSpec.scala:545-546`:** the expected code for an empty reply changed from `Truncated` to `NotJson`. This follows D-03 item 1 and the rag behaviour (`QueryPlannerAgent.scala:281`). The 2 failures it caused in the first adversarial run are fixed, and no other assertion changed. **For review:** confirm that this retargets the test to the specified behaviour and does not weaken it.

## Results
- New suites: 10 passed, 0 failed.
- Spike harness, benchmarks, groundedness and the fixture spec together: 196 passed, 0 failed.
- Contracts: 226 passed, 0 failed.
- Adversarial, first run: 1114 passed, 2 failed (the case above).
- **Full `crossModuleTests/test` after the fix: 1647 passed, 0 failed** (87 suites, 984 s, not killed for memory). `crossModuleTests/Test/scalafmtCheck` passes.

## Risks (from the agent)
- Part A runs against an in-memory store, not S3. It does not cover S3 pagination, live-write side files or real key escaping.
- The Alma check depends on unique fixture display names.

**Orchestrator check:** `git status` under `tests/` shows exactly these 9 files, and the sbt lock is released.
