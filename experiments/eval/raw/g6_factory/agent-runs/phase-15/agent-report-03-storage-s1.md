# Agent report 03: storage-engineer, work order storage-s1 (Phase 15, change set 1)

The orchestrator archived this final report from the subagent hand-back (lightly condensed; every status, file, command result, open issue and routing item is kept). The agent was interrupted once by a network outage and resumed; on resume `git status` on modules/storage showed all edits whole.

Results label (M5): all results FIXTURE (in-memory fakes and synthetic rows). No REAL-DATA result; no AWS call.

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: human (gate 1, human-run `sbt -batch check`). Secondary: domain-engineer (11 config keys, below).

## Summary
All six tasks implemented in modules/storage/**: tunable Neptune bulk loading (100k records per job by default); streamed reading for runs above `inMemoryRowLimit` (two passes over Parquet part files, compact ID indexes, nothing written until pass 1 passes); flag-selectable reduced load scope (config keys wait on domain-engineer); structured load metrics; Nova `topK` 1.

## Files created (main, modules/storage/src/main/scala/scholarchain/storage/)
neptune/GraphLoadTuning.scala; neptune/LoadMetrics.scala; neptune/LoadScopeFilter.scala; neptune/StreamingGraphRun.scala

## Files modified (main)
neptune/NeptuneRunLoader.scala; neptune/GraphRowSource.scala (`foreachChunk`); neptune/GraphRunDecoder.scala (row decoders `private[neptune]`, `decodeAll` offset); neptune/BulkLoadPlan.scala (parallelism); aws/SdkGraphTarget.scala (tuning, observer, scaled timeout, per-job stats, optional verify skip); tables/ParquetGraphRowSource.scala (streaming read, `ParquetBounds.Streaming`); cli/AwsLoaderAdapters.scala, cli/LoaderCommon.scala, cli/GraphLoaderMain.scala; modelcall/BedrockLlmPort.scala (Nova topK 1)

## Tests
Created: neptune/GraphLoadTuningSpec, neptune/BatchSinkSpec, neptune/StreamedLoadSpec, aws/SdkGraphTargetTuningSpec. Modified: cli/GraphLoaderMainSpec (+2), modelcall/BedrockThinkingFamilySpec (+2), modelcall/BedrockStructuredOutputSpec (the old assertion `additionalModelRequestFields == null` for Nova replaced, +2 tests).

## Commands run (output seen by the agent)
- Metals `compile-module storage`: unusable (no AWS/Parquet classpath; "Not found: software" across untouched files).
- `sbt -batch "storage/compile"`: success (after boot-socket lock retries, then `-Dsbt.server.forcestart=true`).
- `sbt -batch -Dsbt.server.forcestart=true "storage/test"` first run: 1567 succeeded, 4 failed (all in new StreamedLoadSpec: divide-by-zero on invalid tuning, window-set mismatch in streamed report, undersized test). Fixed.
- Second full `storage/test`: succeeded 1579, failed 0, canceled 0, ignored 0, pending 0. One unused-import warning, then removed.
- `storage/testOnly scholarchain.storage.neptune.StreamedLoadSpec` after that edit: succeeded 24, failed 0. Full suite NOT rerun after the import removal.
- No `sbt check`, `clean`, git add or commit.

## Gate status
Neptune IDs match Spark IDs: PASS. Traceable coauthor edges: PASS (missing evidence work refused). Idempotent loaders: PASS (streamed rerun no-op; rerun after failure at upsert call 4 completes the graph with each ID once). AWS tests bounded: PASS (no new RequiresAws specs). sbt check: NOT RUN (gate 1). Code review pending.

## BLOCKED-ON domain-engineer: 11 core config keys
Env var: `SCHOLARCHAIN_` + key upper-cased, dots to underscores. Read via `ConfigValues.get`; absent keys fall back to defaults; `GraphLoaderSettings.tuningValues` already carries ConfigValues.

| Key | Type | Default | Validation |
|---|---|---|---|
| storage.graph_load_records_per_job | int | 100000 | 1000..1000000 |
| storage.graph_load_rows_per_file | int | 100000 | 1000..1000000 |
| storage.graph_load_parallelism | word | MEDIUM | LOW, MEDIUM, HIGH |
| storage.graph_load_job_timeout_base_seconds | int | 600 | 60..7200 |
| storage.graph_load_job_timeout_seconds_per_thousand_records | int | 6 | 0..600 |
| storage.graph_load_poll_interval_millis | int | 5000 | 1000..60000 |
| storage.graph_load_inventory | word | auto | auto, full, lazy |
| storage.graph_load_verify_batches | bool | true | true, false |
| storage.graph_load_scope | word | full | full, reduced |
| storage.graph_load_reduced_window | optional text | absent (= latest window) | YYYY-YYYY; only with scope=reduced |
| storage.graph_load_inmemory_row_limit | long | 200000 | 0..100000000 |

Works now without core: GraphLoaderMain flags `--records-per-job`, `--rows-per-file`, `--loader-parallelism`, `--inventory`, `--verify-batches`, `--load-scope full|reduced`, `--reduced-window` (same validation). Timeout, poll interval and in-memory row limit stay at defaults until the keys exist.

## Open issues
- Batching: default 100000 records/job; Neptune documents no record/file-size limit (64 queued jobs, last 1,024 tracked; limits.html, load-api-reference-load.html); ceiling 1,000,000 is ScholarChain's own; plans needing > 1,024 jobs refused; MEDIUM parallelism (HIGH can deadlock on openCypher); timeout 600 s + 6 s per 1,000 records. 4.5M records -> 45 jobs (vs ~900). UNVERIFIED duration at 2.5 NCU: ~0.5-1.5 h at 1k-3k records/s; S1 canary decides.
- I/O-cost risk (biggest unmeasured): with `verifyBatches=true`, ~45k-100k openCypher lookup queries at 4.5M records, ~40-80 min at ~50 ms each. Canary options: `--verify-batches false` on a first load into an empty graph, or smaller `--records-per-job`. Staging memory ~2x CSV text, ~100-200 MB per 100k job.
- Streamed path: inventory never read; no deletion plan computed (`deletionPlanComputed=false`); stale-property detection lost on streamed loads. Streamed validation re-implements cross-table checks over compact structures (64-bit SHA-256-prefix ID indexes); equivalence tested on the fixture graph and 6 corruptions, not exhaustive; three messages differ from the in-memory path. Accepted risk: 64-bit collision false duplicate ~1e-6 at 5M IDs; missing-endpoint false accept ~1e-13 per edge.
- Memory at 100k works (arithmetic, NOT measured on the JVM): ~100-150 MB indexes + ~200-400 MB batch with staging + one Parquet part decoded whole. Current loader task 512 CPU / 1024 MiB (768 MiB heap) is too tight.
- Run ledger (DynamoDB) does not carry the load scope (item schema change avoided); the reduction is visible in the log line, report fields and an S3 report object.
- Reduced scope: one window (`--reduced-window` or latest); no non-dblp AuthorMention nodes or their RESOLVES_TO edges; other windows' COAUTHORED_WITH and `m_<w>_*` properties dropped; whole run still read and validated; later full load completes without duplicates (tested); researcher mentionCount/mentionIds still describe the full run. Evidence: report fields `loadScope`, `mode`; stdout `loadScope=reduced(window=...)`; JSON metrics `scopeReduced: true` with skipped counts; S3 object `graph/env=.../scope=.../staging/load-reports/<runId>/<UTC>.json`.
- Metrics: per label/type records in run / sent / skipped; table row counts; per job records, polls, duration, outcome; job count, failed jobs, min/max/total ms; upsert calls, retries, validate/write/total ms; emitted on failure too; no secret/role/bucket in the line (tested). Streamed Researcher sent counts exceed in-run count (per-window partial records).
- Nova: `additionalModelRequestFields = {"inferenceConfig":{"topK":1}}` for `amazon.nova-*`, `<geo>.amazon.nova-*` and inference-profile ARNs only; Anthropic `thinking` gating unchanged. Source https://docs.aws.amazon.com/nova/latest/userguide/using-converse-api.html (Nova 1 page); UNVERIFIED for nova-2-lite; the spike confirms.
- New knobs/flags not documented in docs/ (documentation-engineer later).

## Routing / handoff
1. Human: gate 1.
2. domain-engineer: the 11 config keys.
3. infra-engineer: raise graph loader task memory to 2048 MiB, or accept `--records-per-job 25000` at 1 GiB; S1 task command passes `--load-scope`, `--records-per-job`, `--verify-batches` as decided at the canary.
4. spark-engineer: cap exported Parquet part files at <= 16 MB compressed (a part file is decoded whole).
5. code-reviewer focus: StreamingGraphRun.scala duplicated checks and unchanged-rerun semantics in `loadStreamed`.
6. Human decision at the S1 canary: `verifyBatches` on/off and final `recordsPerJob`.
