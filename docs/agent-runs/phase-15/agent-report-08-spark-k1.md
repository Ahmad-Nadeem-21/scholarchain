# Agent report 08: spark-engineer, work order spark-k1 (Phase 15, change set 1)

The orchestrator archived this final report from the subagent hand-back (lightly condensed; every status, file, command result, decision and routing item is kept). The storage-engineer part-file-size item was added mid-run.

Results label (M5): all FIXTURE; no REAL-DATA run.

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: human (gate 1, human-run). Nothing else blocks.

## Summary
Five items in modules/spark/**: per-type semantic cap (applied in `Summaries.run` before `semantic/summaries` is written; deterministic connected ranking; capped-out counts reported); run stats file `run/run-stats.json`; known-neighbour ground-truth file `run/known-neighbours.json`; part-file size knob `exportMaxRecordsPerFile` plus measured byte checks. New settings are optional additions to `spark-job-settings-v2`; absent, outputs, run IDs and smoke-fixture bytes are unchanged (SmokeFixtureSpec passes). run-metrics.json and load manifests unchanged; loaders ignore the new files.

## Files created (modules/spark/)
src/main/scala/scholarchain/spark/pipeline/SemanticCap.scala; RunStats.scala; KnownNeighbours.scala; src/test/scala/scholarchain/spark/pipeline/SemanticCapSpec.scala; ExportPartsSpec.scala; src/test/scala/scholarchain/spark/SemanticCapSettingsSpec.scala; SemanticCapPipelineSpec.scala

## Files modified (modules/spark/)
src/main/scala/scholarchain/spark/config/SparkJobSettings.scala (6 optional fields, validation, digest/operational-JSON handling); pipeline/Summaries.scala (cap steps, `recordCapCounts`); pipeline/Export.scala (`maxRecordsPerFile`, `measureParts`, `PartStat`, `ExportParts.check`); pipeline/RunContext.scala (`StageRow.durationMs`, `durationJson`, `startedAtMillis`); SparkAnalytics.scala (wiring); README.md ("Phase 15 additions").

## Contract decisions
1. The settings contract lives in modules/spark, not core (no domain-engineer routing).
2. Six fields have defaults and are omitted at default; `spark-job-settings-v2` NOT bumped (a v3 with required fields would break every template and committed v2 file). Human decision: keep, or order v3.
3. `@allowUnknownKeys(false)` remains: a jar built before this change refuses settings with the new keys (exit 2). Rebuild the jar before templates use them.

| Field | Type | Default | Validation | Run identity |
|---|---|---|---|---|
| maxSummariesPerType | Map[String, Int] | {} | keys in {researcher-profile, community, collaboration-path, paper, topic}; values 1..1000000 | yes, when non-empty |
| knownNeighbourCount | Int | 0 | 0..200; 0 = no file | no |
| emitRunStats | Boolean | false | - | no |
| exportMaxRecordsPerFile | Int | 0 | 0..1000000000; 0 = Spark default | no |
| exportPartTargetBytes | Long | 0 | 0..2^40; 0 = unchecked | no |
| exportPartHardBytes | Long | 0 | 0..2^40; 0 = unchecked; target <= hard when both set | no |

## Task 1: semantic cap
Distributed top-N per capped type, order (score1 desc, score2 desc, entityId, window key, sub key); kept keys never collected to the driver. Connected scoring: profiles (whole researchers by weighted degree W summed over windows, then P) -> communities (most kept members) -> papers (most kept authors) -> topics (most kept papers, then works) -> paths (kept endpoints, then length). Cap counts profile rows (researcher x window). No randomness, no seed; independent of partitioning, snapshot label and run ID. Limitation: nested inputs give the same selection only while extra data does not change scores/order of kept entities (a hub's W grows with its neighbourhood); favours the high-degree core (README). Proposed allocation (total 11,000; same caps at 10k/30k/100k): paper 4000; researcher-profile 3500 (~1200 researchers x 3 windows); community 1500; topic 1000; collaboration-path 1000 (>= maxPathQueries x windows). Smaller inputs have fewer candidates (totals below 11,000). Counters `summaries.before_cap.<type>`, `after_cap`, `capped_out` only with a cap; invariants `summary_cap_exceeded`, `summary_cap_selection_mismatch`; s3vectors rowCount = kept count; kept documents and summaryIds identical to the uncapped run (tested).

## Task 2: run stats (M1, M9)
`<outputRoot>/run=<runId>/run/run-stats.json` (`spark-run-stats-v1`, when emitRunStats): coauthoredWith (total COAUTHORED_WITH edge rows, distinct pairs, per inclusive window edge rows, joint-publication sum, active researchers); nodeCounts and edgeCounts by label; summaries.perType (before/after/capped-out/cap, totals, rule, version); exportParts; stageDurations (sum, longest); elapsedMsAtWrite. Shuffle bytes stay in run-metrics.json (stageMetrics). `collectorMustAdd`: EMR step times, cluster provisioning time, instance-hours and cost, S3 request counts.

## Task 3: known neighbours (M3)
`run/known-neighbours.json` (`spark-known-neighbours-v1`, when knownNeighbourCount > 0): first N researchers in researcher order (each has a profile document in the embedded set); per researcher x window: P, C, W, component, community and size, coreness, profileSummaryId, top summaryTopK coauthors with joint counts and truncated flag, top summaryTopK topics; provenance `derived-from-spark-output` with run ID, snapshot, scope, versions; valid only for that run ID.

## Extra: part-file size
`exportMaxRecordsPerFile` sets Spark `maxRecordsPerFile` on every exported table. Byte limits are a measured check (Spark has no size-based writer limit): over target -> counter `export.parts_over_target`; over hard -> invariant `export_part_over_hard_ceiling` (run not loadable). Recommended start: 50000 rows, 16777216 target, 67108864 hard. NOT a measured guarantee (16 MiB at 50000 rows holds only while a compressed row < ~330 bytes); the 10k-work run's exportParts confirms. Measuring lists part-file metadata on the driver only.

## Commands run (output seen by the agent)
- Metals compile-module sparkAnalytics: "Compilation successful." Metals test SemanticCapSpec: 7 failed with `getSubject is supported only if a security manager is allowed` (Metals JVM environment; passes under sbt).
- `sbt -batch "sparkAnalytics/testOnly ...SemanticCapSpec ...SemanticCapSettingsSpec ...SemanticCapPipelineSpec"`: 19 passed, 1 failed (`restrict` reordered columns); fixed in SemanticCap.restrict.
- ServerAlreadyBootingException retries (another agent's sbt held the lock).
- `sbt -batch "sparkAnalytics/testOnly ...SemanticCapSpec"`: 7 passed.
- `sbt -batch "sparkAnalytics/test"` (before the part-size knob): "Total number of tests run: 126", "Suites: completed 16, aborted 0", "Tests: succeeded 126, failed 0", "All tests passed."
- After the part-size change: testOnly ExportPartsSpec, SemanticCapSettingsSpec, SemanticCapPipelineSpec, SmokeFixtureSpec: 25 run, 25 succeeded.
- Full `sparkAnalytics/test` NOT rerun after the part-size change (PipelineSpec, ContractSpec and other older specs last ran before it). No sbt check / clean.

## Test results (FIXTURE, hand-derived)
SemanticCapSpec 7, SemanticCapSettingsSpec 6, SemanticCapPipelineSpec 9, ExportPartsSpec 3. Hand-key order C, B/w1, B/w2, D, A, E, F as derived; same selection from reversed, re-partitioned, shuffled input; lower-ranked extras leave the selection unchanged, a top-ranked extra displaces D. Capped fixture run kept 1 profile, 2 papers, 1 community, 1 topic, 1 path; counters before/after 13/1 profile, 8/2 paper, N/1 community, 1/1 topic, 1/1 path; rerun with another snapshot label and partition count gave the same 6 documents and summaryIds. COAUTHORED_WITH 8 total, 8 distinct pairs; Early 5 edges, joint sum 6, 5 active; Late 3 edges, joint sum 3, 8 active. Nodes: Researcher 14, Work 8, AuthorMention 24, Topic 1. Known neighbours top-2 match the hand table; Bob's coauthors Alice (2), Carol and Dave (1 each); topic Graph Mining with 2 works. With exportMaxRecordsPerFile = 2, edges/coauthor >= 5 files and nodes/author_mentions >= 12, each <= 2 rows, row counts unchanged. Ceiling checks unit-tested.

## Validation
Compile OK; defaults leave canonical JSON, digests and operationalSettings unchanged (SmokeFixtureSpec drift test passes); gate 1 NOT RUN; no driver collection of graph data (bounded aggregates only).

## Assumptions
11,000 total is within "about 10-12k"; caps may need raising at the 10k-work size if >= 10k is required there. Researcher order (W, then P) as the top-degree proxy. Optional-without-bump acceptable.

## Risks
Part-size recommendation unmeasured; low-degree researchers represented only via shared papers/communities; a paper cap below the kept researchers' papers leaves some of their papers out (reported as capped-out); two extra Spark passes (checkpoint of key frames per capped type) when a cap is set; fixture tests slow (~2 min per full pipeline run).

## Routing
- infra-engineer: settings templates and run-bounded-pipeline.sh: `maxSummariesPerType` = {"paper":4000,"researcher-profile":3500,"community":1500,"topic":1000,"collaboration-path":1000}; `knownNeighbourCount` 10; `emitRunStats` true; `exportMaxRecordsPerFile` 50000; `exportPartTargetBytes` 16777216; `exportPartHardBytes` 67108864; any script validator must tolerate the new keys; rebuild the jar first; collection/archive includes run/run-stats.json and run/known-neighbours.json.
- experiment-engineer: collect both files per size; add EMR step times, cost, S3 request counts.
- test-engineer: optionally pin the new keys and file versions in contract tests (constructors need no change).
- storage-engineer: none. domain-engineer: none.

## Manual action required
Gate 1; decide optional fields on v2 (as done) vs a v3.
