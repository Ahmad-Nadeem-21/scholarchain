# Experiment A/B REAL-DATA LOCAL scaling-with-load evidence, 10k vs 100k (explicitly NOT cloud elasticity)

Status: **TEMPLATE. The 100k column is PENDING (human run); no 100k number exists. Do not fill it from estimates.** Label: REAL-DATA (LOCAL), Windows host, local runners (LocalJobRunner, Spark local[4]), no AWS. It shows how the same pipeline code and settings behave when the work count grows 10x on one machine. It says nothing about EMR scale-out or scale-in; the cloud elasticity evidence is in `experiments/phase-15-results.md` and `experiments/A/raw/S1/`.

Sources. 10k column: `LR` = `experiments/A/raw/LOCAL-REHEARSAL/` (committed raw copy; run IDs hadoop `run:v1:8153fe37ecf99b60c14f1cc326ab1ab4`, ER `run:v1:03aa19cf03437758a0da587d01b59ee5`, Spark v2 `run:v1:640666acad851b6bff49e24cb06fa7b7`). 100k column: `EV` = `experiments/A/local-n100000/raw/` (copy of `.ops/rehearsal-n100000/evidence/`, written after the human run; command sequence in `run-commands.md`, script `run-n100000.sh`). Run settings are identical except size, run ID, output root and checkpoint dir (`run-commands.md` section 1). Differences in code version (HEAD c88028a vs 0504839 plus uncommitted fixes) are recorded in `EV/environment.txt` and must be stated next to the results.

"Read from" names the file and field/line the 100k number will be taken from. Line numbers refer to the n10000 files; the 100k files have the same structure.

## 1. Inputs

| Quantity | 10k | 100k | 100k read from |
|---|---|---|---|
| DBLP subset works | 10,000 (`LR/hadoop/hadoop-run.log:30` dblp-extract INPUT_RECORDS) | PENDING | `EV/hadoop-run.log` job dblp-extract INPUT_RECORDS (expected 100,000 per `datasets/dataset-manifest.yaml:404`, to be confirmed) |
| DBLP subset bytes | 5,859,408 (`LR/README.md:28`) | PENDING (58,554,170 per `datasets/dataset-manifest.yaml:395`) | `EV/input-verify.txt`, `EV/environment.txt` |
| source-normalize input records (enrichment) | 58,524 (`LR/hadoop/hadoop-run.log:50`) | PENDING | `EV/hadoop-run.log` job source-normalize INPUT_RECORDS |
| Hadoop reducers per stage / input splits | 4 / not recorded (derived from bytes: 6 at 1 MiB split, not measured) | PENDING (4 / derived 56, not measured) | `EV/hadoop-argv.txt`; splits not recorded in any log |

## 2. Hadoop (six stages, one invocation)

| Quantity | 10k | 100k | 100k read from |
|---|---|---|---|
| dblp-extract mentions written | 42,032 (`LR/hadoop/hadoop-run.log:31`) | PENDING | `EV/hadoop-run.log` dblp-extract MENTIONS_WRITTEN |
| source-normalize mentions / profiles written | 81,284 / 39,170 (`:51`, `:55`) | PENDING | same file, job source-normalize MENTIONS_WRITTEN, PROFILES_WRITTEN |
| identifier-keys input records | 29,354 (`:73`) | PENDING | job identifier-keys INPUT_RECORDS |
| blocking input / blocks written | 29,354 / 37,393 (`:93`, `:87`) | PENDING | job blocking INPUT_RECORDS, BLOCKS_WRITTEN |
| match-candidates input / written | 37,393 / 413,699 (`:111`, `:113`) | PENDING | job match-candidates INPUT_RECORDS, MATCH_CANDIDATES_WRITTEN |
| team-pairs input / teams / pairs written | 29,354 / 29,344 / 262,699 (`:130`, `:140`, `:135`) | PENDING | job team-pairs INPUT_RECORDS, TEAMS_WRITTEN, PAIRS_WRITTEN |
| Hadoop total, CLI elapsed (ms) | 132,682 (`LR/hadoop/hadoop-run.log:144`); sbt total 141 s (`:145`) | PENDING | `EV/hadoop-run.log` line `CLI-RESULT exit=... elapsedMs=...`; sbt `Total time` line; cross-check `EV/timings.tsv` rows `hadoop` |
| Hadoop per-stage durations | dblp-extract about 10 s, source-normalize 17.5 s, identifier-keys 12.2 s, blocking 17.9 s, match-candidates 48.8 s, team-pairs 25.6 s. DERIVED by experiment-engineer 2026-11-23 from `_SUCCESS` file mtimes of the local `.ops/rehearsal/` run (not in the committed evidence; start taken as the last `_SUCCESS` minus CLI elapsed). Approximate. | PENDING | `EV/hadoop-stage-success-mtimes.tsv` (differences of consecutive ends; first stage from `EV/timings.tsv` `hadoop start`, includes sbt start-up) |
| Hadoop shuffle bytes / partitions | not recorded (reducers 4 per stage by argv) | PENDING (expected not recorded) | not available in the log; state "not recorded" if absent |
| Output size on disk | about 0.86 GB (local `du`, not in committed evidence) | PENDING | `EV/disk-usage-kib.txt` |

## 3. Entity resolution (ResolveCli, er-policy-v2, deterministic)

| Quantity | 10k | 100k | 100k read from |
|---|---|---|---|
| Candidates / distinct pairs / decisions | 413,699 / 413,699 / 413,699 (`LR/er/summary.json`: candidates, distinctPairs, decisions) | PENDING | `EV/er-summary.json` same fields |
| Errors / input errors | 0 / 0 (`LR/er/summary.json`) | PENDING | same |
| Unresolved rate ALL / conflict rate ALL | 0.3743 / 0.0360 (`LR/er/summary.json`: unresolvedRate.ALL, conflictRate.ALL) | PENDING | same |
| componentViolations / componentDowngradedEdges | 5,394 / 13,596 (same file) | PENDING | same |
| `decisions.jsonl` bytes | 861,557,580 (`LR/README.md:56`) | PENDING | `EV/disk-usage-kib.txt`, `EV/outputs.sha256` listing |
| Duration | NOT RECORDED at n10000 (`LR/README.md:22`; no start time captured) | PENDING | `EV/timings.tsv` rows `er` start and end; exit code in `EV/exit-codes.tsv` |
| Heap | `-Xmx8g` (`LR/README.md:22`) | `-Xmx8g` (script) | `EV/er-run.log`, script |

## 4. Spark v2 (SparkAnalytics, local[4], shufflePartitions 24)

| Quantity | 10k | 100k | 100k read from |
|---|---|---|---|
| Input records works / teams / pairs / er-decisions | 29,354 / 29,344 / 262,699 / 413,699 (`LR/spark-v2/run/run-metrics.json:64-104`: `input.works.records`, `input.teams.records`, `input.pairs.records`, `input.er-decisions.records`) | PENDING | `EV/spark-run-metrics.json` `counters.*` same keys |
| Nodes Researcher / Work / AuthorMention | 39,655 / 10,104 / 123,316 (`LR/README.md:40`; `LR/spark-v2/run/run-stats.json` `nodeCounts`) | PENDING | `EV/spark-run-stats.json` `nodeCounts` |
| Nodes Venue / Topic / Institution | 254 / 862 / 7,112 (same) | PENDING | same |
| COAUTHORED_WITH edge rows / distinct researcher pairs | 175,807 / 87,373 (`run-stats.json` `edgeCounts`, `coauthoredWith`) | PENDING | `EV/spark-run-stats.json` `edgeCounts.COAUTHORED_WITH`, `coauthoredWith.distinctResearcherPairs` |
| Edges per window (rows) 2015-2018 / 2019-2023 / 2015-2023 | 29,389 / 59,045 / 87,373 (`run-stats.json` `coauthoredWith.perWindow`) | PENDING | same path |
| Other edges AUTHORED / RESOLVES_TO / PUBLISHED_IN / HAS_TOPIC / AFFILIATED_WITH | 50,815 / 123,316 / 10,010 / 29,070 / 36,608 (`edgeCounts`) | PENDING | same path |
| Summaries total after cap | 9,862 (`run-stats.json` `summaries.totalAfterCap`) | PENDING | same path |
| Invariant failures / status | 0 / COMPLETE (`LR/README.md:25`; `run-metrics.json` `runStatus`) | PENDING | `EV/spark-run-metrics.json` `runStatus`; log tail `invariantFailures` |
| Partitions (coauthor-edges / researcher-metrics / community-members / path-results) | 24 / 24 / 4 / 0 (`run-metrics.json:304-309`) | PENDING | `EV/spark-run-metrics.json` `partitions` |
| shufflePartitions setting | 24 (`run-metrics.json:310`) | 24 (settings) | `EV/spark-run-metrics.json` `shufflePartitionsSetting` |
| Shuffle read / write bytes | 4,553,560,364 / 4,532,782,470 (`run-metrics.json:314-315`) | PENDING | `EV/spark-run-metrics.json` `stageMetrics.shuffleReadBytes`, `shuffleWriteBytes` |
| Shuffle records read / written | 66,709,161 / 66,295,965 (`run-metrics.json:316-317`) | PENDING | same, `shuffleRecordsRead`, `shuffleRecordsWritten` |
| Stages / tasks | 1,553 / 8,595 (`run-metrics.json:312-313`; `run-stats.json:327` lists 1,517 stages in `stageDurations`) | PENDING | same fields |
| Wall time (s), start/end files | 527 (`LR/spark-v2/spark-v2-start.txt` 1795380179, `spark-v2-end.txt` 1795380706) | PENDING | `EV/timings.tsv` rows `spark-v2` start and end |
| Elapsed at stats write (ms) | 505,327 (`run-stats.json:1134` `elapsedMsAtWrite`) | PENDING | `EV/spark-run-stats.json` `elapsedMsAtWrite` |
| Sum of stage durations (ms; stages overlap, not wall time) | 921,785 (`run-stats.json:328` `sumStageDurationMs`) | PENDING | `EV/spark-run-stats.json` `stageDurations.sumStageDurationMs` |
| Graph output size on disk | about 0.19 GB (local `du`, not in committed evidence) | PENDING | `EV/disk-usage-kib.txt` |
| Heap / cores | `-Xmx8g`, local[4] (`LR/commands/run-spark-v2.sh`) | same (script) | script |

## 5. Whole run

| Quantity | 10k | 100k | 100k read from |
|---|---|---|---|
| Stage exit codes | hadoop 0 (`LR/hadoop/hadoop-run.log:144`), ER 0 errors (`LR/er/summary.json`), Spark 0 (`LR/spark-v2/spark-run-v2.log` tail `exit=0`) | PENDING | `EV/exit-codes.tsv` |
| Sum of recorded stage wall times | Hadoop 132.7 s + Spark 527 s; ER not recorded | PENDING | `EV/timings.tsv` |
| Growth factor 100k / 10k per quantity | n/a | PENDING (compute only after the human run; report the factor next to the raw numbers, no interpretation of cause without evidence) | this table |

## 6. Rules for filling this table (after the human run)

1. Copy the human's evidence unedited to `experiments/A/local-n100000/raw/` (`cp -p`), verify `SHA256SUMS`, then fill the PENDING cells with the number and the file it came from. A failed or killed stage is reported as a result with its exit code and last log lines; a SKIPPED stage stays marked SKIPPED.
2. If a value is not in any file, write "not recorded". No value is estimated into this table. The estimates of `run-commands.md` section 3 belong only there.
3. State the threats: single run per size, a noisy laptop (the n10000 Spark wall times varied 380-527 s across three runs, `LR/README.md:24-25`), different HEAD from the rehearsal, caches, and possible Windows Defender or sleep interference.
4. Heading for the published text: "REAL-DATA LOCAL scaling-with-load evidence (not cloud elasticity)". It must not be summed with, or described as, EMR evidence.
