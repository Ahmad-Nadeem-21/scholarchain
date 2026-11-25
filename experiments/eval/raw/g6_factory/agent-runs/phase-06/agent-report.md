# Phase 6 agent report: spark-engineer, dispatch #1

Assembled by the orchestrator from the subagent's final report in the Phase 6 orchestrator session (`b9837523-ae17-46fd-81fd-58f8c84e1ae7`, subagent `a20d3ee0ce741d6d9`). The report was delivered at 2026-10-12T22:40:38Z. It is agent-generated and is not a human decision.

Run history: this was one dispatch, but it ran twice. The first run failed at 2026-10-12 with `Agent stalled: no progress for 600 s` while it was writing the end-to-end spec. The orchestrator resumed the same agent, with its context intact, instead of starting a new one. The report below is that dispatch's single final report.

Orchestrator verification after the report (session transcript): `bash .claude/hooks/verify-tests-ran.sh --check` gave `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.` and rc=0, and `git status` showed only `?? modules/spark/`.

The text below is verbatim. The harness indented every line of the report by two spaces, and that indentation has been removed. Nothing else is changed.

---

STATUS: COMPLETE
OWNER: spark-engineer
WORK ORDER: Phase 6, coauthorship graph and Spark analytics (orchestrator → spark-engineer), resumed after the 600 s stream stall.

## 1. Summary
The Spark collaboration-analysis pipeline is built in `modules/spark/**`. It uses Spark SQL and DataFrames only (no GraphX or GraphFrames) and calls the core ID, ordering and validation rules. It covers every job in the work order: identity and authorship, the temporal weighted coauthor graph, P/C/T/A/M/W, components, label-propagation communities, the participation-coefficient bridge measure, k-core, bidirectional-BFS paths with sampled path length, temporal comparison, semantic summaries, and Parquet export with load manifests. `sbt check` exited 0 after my last source change, the marker is FRESH, and the end-to-end local Spark integration test passes. The bounded EMR run has not been done; it is pending a human gate.

## 2. Artifacts changed (all created, all under modules/spark/**)
FILES CREATED:
- `modules/spark/README.md`
- main, under `modules/spark/src/main/scala/scholarchain/spark/`:
  - `SparkAnalytics.scala` (entry point and `run`)
  - `common/Udfs.scala` (core-delegating column functions and Spark-local ID schemes)
  - `config/SparkJobSettings.scala`
  - `graph/Algorithms.scala` (Components, Communities, KCore, BidirectionalBfs, PathLengthSample, Bridges, Checkpointer)
  - `io/Decoders.scala`, `io/Inputs.scala`, `io/Schemas.scala`
  - `pipeline/Analytics.scala`, `CoauthorGraph.scala`, `Export.scala`, `Identity.scala`, `InputDigests.scala`, `PathStage.scala`, `RunContext.scala`, `RunReport.scala`, `Summaries.scala`, `Temporal.scala`
- test, under `modules/spark/src/test/`:
  - `resources/log4j2.properties`
  - `scala/scholarchain/spark/ContractSpec.scala`, `PipelineSpec.scala`, `graph/KnownGraphSpec.scala`
  - `scala/scholarchain/spark/testkit/Fixture.scala`, `Frames.scala`, `LocalSpark.scala`

FILES MODIFIED: none outside `modules/spark/**` (`git status` shows only `?? modules/spark/`).

FILES DELETED: `modules/spark/src/test/scala/scholarchain/spark/SpikeSpec.scala` (throwaway feasibility spike; created and deleted this run).

Total: 5,568 lines of Scala.

## 3. Tests/commands run
COMMANDS RUN (final runs):
- `sbt -batch "sparkAnalytics/testOnly scholarchain.spark.graph.KnownGraphSpec"` → `Tests: succeeded 10, failed 0`.
- `sbt -batch "sparkAnalytics/testOnly scholarchain.spark.PipelineSpec"` → `Tests: succeeded 15, failed 0`. One local pipeline run takes about 80 s.
- `sbt -batch "sparkAnalytics/scalafmtAll"` → reformatted only spark files; exit 0.
- `sbt -batch check` → exit=0. Output lines:
  - `verifyBuildPins: 11 dependencies pinned from the ledger`
  - `verifySourceCoverage: all 153 Scala/Java sources are checked`
  - per-project `Tests:` lines: 229 / 145 (1 canceled, not mine) / 30 (sparkAnalytics: 3 suites, 30 succeeded) / 135 / 245, all with 0 failed
  - `markTestRun: all checks passed; wrote ...\.claude\.last-test-run`
- `bash .claude/hooks/verify-tests-ran.sh --check` → `FRESH: ...`, exit 0 (checked again after packaging).
- `sbt -batch "sparkAnalytics/assembly"` → `Built: ...\modules\spark\target\scala-3.3.6\scholarchain-spark-analytics-0.1.0.jar`, success. I ran the Spark project's assembly only, not the full `packageJobs` alias.

Earlier failing iterations, all fixed before the final runs:
- The first PipelineSpec run hit OOM while Spark built plan strings. Fix: a reliable checkpoint at every stage boundary (`RunContext.cut`) and `spark.sql.maxPlanStringLength`.
- The next run failed reading back empty partitioned tables. Fix: count before writing, and write an empty table unpartitioned with a schema file.

Guard events, disclosed:
- Four commands were refused before running: a second `cd`, a `$F` argument to `sed`, `wmic`, and sbt combined with the hook path in one command. I redid the edits with the Edit tool, read the file with the Read tool, and split the hook check into its own command; I did not use `wmic`.
- A stale sbt process and its forked test JVM, left by my own interrupted background command, held the sbt lock. I stopped them with `kill` (the sbt process exited after `kill`; the forked JVM, which `kill` could not reach, had ended by the time I rechecked).

## 4. Gate status
- Real distributed transformations: PASS. Joins, aggregations and iterative jobs run in local[2]. The last local run recorded 964 stages, 1,392 tasks, and about 334 KB shuffle read / 328 KB shuffle write.
- No driver collection of the graph: PASS. The driver receives only counts, per-window aggregates, histograms, per-file input digests, and bounded benchmark path rows. All-pairs shortest paths are never computed.
- Known-graph tests (KnownGraphSpec 10 tests, plus PipelineSpec): PASS.
  - Distinct coauthors and pair weights: hand-derived C/W/P/T/A/M and edge weights, years and representative works in PipelineSpec.
  - Components: chain, pair and isolated vertices, two graphs at once, iteration cap.
  - Communities: two triangles joined by a bridge, a single edge with no oscillation, a heavy-edge pull.
  - Paths: a diamond with a deterministic tie-break, chains of even and odd length, the depth cap, a disconnected pair, and source equal to target.
  - Path-length histogram: exact values, with and without truncation.
  - k-core: K4 plus a 2-core vertex, a pendant and an isolated vertex; 3 seeded random graphs checked against sequential peeling.
  - Bridge: a hand-computed participation coefficient of 0.625.
- Documented bridge measure: PASS. `participation-coefficient-v1` (Guimerà-Amaral) plus cross-community degree and weight and the number of other communities connected. It is exact, uses no sampling, and is NULL for researchers with no edges. Documented in the README and the code docs.
- Explicit windows: PASS. Windows come from core `graph.windows`, use the inclusive rule, and are recorded in run-metrics. Every temporal comparison row carries a `limitations` value (unequal-length, overlapping, gap, community-labels).
- `sbt check`: PASS (exit 0, marker FRESH).
- Bounded EMR run: NOT RUN (out of my authority). Code review: pending.

## 5. BLOCKED-ON
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none. No core changes were required.

## 6. Open issues (all figures are from the local fixture run unless marked EMR)
**Stage DAG.** The recorded physical plans (`run/plans/*.txt`) show only `Scan ExistingRDD`, because I record them after the lineage-cutting checkpoints. The stage list with shuffle read/write per stage is in `run/run-metrics.json` under `stageMetrics.stageList`. Recording pre-checkpoint plans is a follow-up.

**Partitions.** `shufflePartitions` = 4. Edges and metrics have 4 partitions; community members and path results have 1 (AQE coalesced them).

**Graph counts:**
- 14 researchers, 24 mentions, 9 source works, 8 canonical works.
- 2020-2021: 5 vertices, 5 edges.
- 2022-2023: 8 vertices, 3 edges.

**Components:**
- 2020-2021: 1 component, largest fraction 1.0, 0 singletons.
- 2022-2023: 5 components, largest fraction 0.375, 3 singletons.

**Communities:**
- 2020-2021: 1 community of size 5. LPA merged the triangle and its tail, so there are no cross-community edges and every bridge score is 0.
- 2022-2023: 5 communities (3 of size 1, 2 of size ≥ 2).

**Metric distributions:**

| Window | P min/p50/max, mean | C | T | A | M | W |
|---|---|---|---|---|---|---|
| 2020-2021 | 1/2/3, 1.8 | 1/2/3 | 1/3/4 | 1/1.33/1.5 | 1/2/2 | 1/3/4 |
| 2022-2023 | 1/1/2, 1.125 | 0/1/2 | 1/2/4 | 1/2/3 | 1/2/3 | 0/1/2 |

**Paths (4 queries × 2 windows):**
- alice-hank, 2020-2021: FOUND, length 2, Alice → Carol → Hank, each hop backed by an edge ID.
- hank-dave, 2020-2021: DEPTH_EXCEEDED (true length 3, cap `query.max_path_depth` = 2).
- dave-grace, 2022-2023: NOT_CONNECTED.
- 3 rows NOT_IN_WINDOW and 2 rows UNKNOWN_ENDPOINT.
- The BFS iteration stats show `converged: false` here. That only means the depth cap ended the search with one query still unmet.

**Path-length estimates:**
- 2020-2021: average path length 1.6, effective diameter (90th percentile) 2, 20 reachable pairs, not truncated.
- 2022-2023: average path length 1.25, effective diameter 2.

**Temporal windows:** 2020-2021 and 2022-2023 (both inclusive). Comparison limitation: `community-labels` only.

**Integrity violations, by reason:**
- Rejected: input decode_failed 2 (a work line without provenance, an `er-decision-v1` line); er_decision_unknown_mention 1; pair_unknown_work 1. All 18 invariant checks were 0.
- Dropped pairs (by rule, in `graph/dropped_pairs`): non_primary_work 3, self_pair_identity_resolution 1, same_source_author_undecided 1, no_year 1.

**Output paths:** `<outputRoot>/run=<runId>/`, containing:
- `nodes/*`, `edges/*`, `metrics/*`, `components/*`, `communities/*`, `paths/*`, `temporal/*`, `windows/summary`, `semantic/summaries`, `rejects`
- `run/run-manifest.json` (core RunManifest; run ID = `RunId.of` it), `run/run-metrics.json`, `run/plans/*.txt`
- `load-manifests/{neptune,dynamodb,s3vectors,s3}.json`
- `_RUN_SUCCESS`

Example local run: `modules/spark/target/spark-test-runs/pipeline9353154177805529566/out/run=run_v1_18f2414a5a000bde3200b1f91d402bf7/`.

**Pending EMR:** real-scale DAGs, partition counts, shuffle metrics, graph, component and community statistics, iteration counts, and runtime.

**Other open issues:**
- **Per-action overhead.** 964 stages for a tiny fixture: every stage boundary does a reliable checkpoint, and there are many count actions. This needs profiling on the EMR sample. Set `spark.cleaner.referenceTracking.cleanCheckpoints=true` at submit time, or the checkpoint directory will grow.
- **Identity policy implemented in Spark** (documented in the README; needs human or ER review):
  - Researcher ID is computed over all mention IDs in the cluster, so it changes as a cluster grows.
  - External IDs are kept as evidence and are not promoted to `orcid:` researcher IDs.
  - The canonical work is the smallest member work ID.
  - VERSION_OF works are kept distinct, so a preprint and its version of record both count as joint publications.
- **Spark-local schemas and IDs.** The `cmp:`, `cmty:` and `pth:` ID schemes and the `spark-*` table schemas live only in this module. If storage or rag need to derive them, they belong in core (domain-engineer, non-blocking).
- **Unused core settings.** `bridge.sample_size` and `bridge.random_seed` are read and recorded but not used, because the measure is exact.
- **Community quality.** LPA is a heuristic and may not converge (convergence is recorded per run). On the fixture it merged a 5-vertex window into one community.
- **Declined requests:** none.

## 7. Handoff to orchestrator
NEXT GATE:
1. test-engineer: adversarial and cross-module known-graph cases.
2. code-reviewer.
3. Human: phase acceptance and review of the identity-policy choices listed in section 6.

MANUAL ACTION REQUIRED: the bounded EMR Spark run. It needs human approval of scale and cost, then deploy-engineer running `scripts/run-bounded-pipeline.sh`. That script does not exist yet (`scripts/` is empty), so infra-engineer must author it first.

Inputs for that run:
- job jar: `modules/spark/target/scala-3.3.6/scholarchain-spark-analytics-0.1.0.jar`
- entry point: `--class scholarchain.spark.SparkAnalytics --settings <spark-job-settings-v1 uri>`
- core configuration through the `SCHOLARCHAIN_*` environment variables

ASSUMPTIONS:
- The ER `decisions.jsonl` (`er-decision-v2`) is the authoritative identity input, and its component post-pass holds. Spark re-checks this and treats a violation as an invariant failure.
- The Hadoop output layout is as documented in the Phase 4 report.

RISKS:
- Plan and action overhead at scale.
- Researcher IDs are not stable across runs as clusters grow.
- LPA heuristics.
- The local Windows test harness uses a permission-less local FileSystem (test only, copied from the Hadoop module's approach).

TEST RESULTS: sparkAnalytics 30/30 (KnownGraphSpec 10, ContractSpec 5, PipelineSpec 15). Whole-repo `sbt check` exit 0.

VALIDATION RESULTS: core validators passed on every derived researcher, authorship, publication-team, coauthor-edge and metrics row (0 rejects). The run manifest decodes, and `RunId.of(manifest)` equals the run ID. A second run into another output root gives identical logical tables, and a rerun of the same configuration reports ALREADY_COMPLETE and rewrites nothing.
