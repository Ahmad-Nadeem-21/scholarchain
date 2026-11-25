# Experiment A/B REAL-DATA LOCAL scaling-with-load evidence, 10k vs 100k (explicitly NOT cloud elasticity)

Status: **100k run FAILED at entity resolution (D-41). Hadoop cells are filled from frozen evidence; every ER and Spark cell is NOT AVAILABLE because ER failed (scalability finding SF-1, `scalability-finding-SF-1.md`).** Label: REAL-DATA (LOCAL), Windows host, local runners (LocalJobRunner, Spark local[4]), no AWS. It shows how the same pipeline code and settings behave when the work count grows 10x on one machine, up to the stage that failed. It says nothing about EMR scale-out or scale-in; the cloud elasticity evidence is in `experiments/phase-15-results.md` and `experiments/A/raw/S1/`. Run narrative: `results.md`.

Sources. 10k column: `LR` = `experiments/A/raw/LOCAL-REHEARSAL/` (committed raw copy; run IDs hadoop `run:v1:8153fe37ecf99b60c14f1cc326ab1ab4`, ER `run:v1:03aa19cf03437758a0da587d01b59ee5`, Spark v2 `run:v1:640666acad851b6bff49e24cb06fa7b7`). 100k column: `EV` = `experiments/A/local-n100000/raw/` (frozen copy of `.ops/rehearsal-n100000/evidence/`, run ID `run:v1:4aa8f6e3e320cc57f0fe0df0f6db8d4a`, script `run-n100000.sh`). Run settings are identical except size, run ID, output root and checkpoint dir (`run-commands.md` section 1). Code version differs (100k: HEAD `1240cea0`, clean tree, `EV/environment.txt:1-2`; 10k: `0504839` plus uncommitted fixes) and must be stated next to the results.

## 1. Inputs

| Quantity | 10k | 100k | 100k read from |
|---|---|---|---|
| DBLP subset works | 10,000 (`LR/hadoop/hadoop-run.log:30`) | 100,000 | `EV/hadoop-run.log:28` dblp-extract INPUT_RECORDS |
| DBLP subset bytes | 5,859,408 (`LR/README.md:28`) | 58,554,170 (manifest `datasets/dataset-manifest.yaml:395`; checksum verified OK, `EV/input-verify.txt:1`; the byte count itself is not in the evidence files) | `EV/input-verify.txt`, manifest |
| source-normalize input records (enrichment) | 58,524 (`LR/hadoop/hadoop-run.log:50`) | 356,102 | `EV/hadoop-run.log:48` |
| Hadoop reducers per stage / input splits | 4 / not recorded | 4 (`EV/hadoop-argv.txt:32-42`) / not recorded (splits are in no log) | `EV/hadoop-argv.txt` |

## 2. Hadoop (six stages, one invocation)

| Quantity | 10k | 100k | 100k read from |
|---|---|---|---|
| dblp-extract mentions written | 42,032 (`LR:31`) | 420,569 | `EV/hadoop-run.log:29` |
| source-normalize mentions / profiles written | 81,284 / 39,170 (`:51`, `:55`) | 811,587 / 163,015 | `EV/hadoop-run.log:49,53` |
| identifier-keys input records | 29,354 (`:73`) | 293,087 | `EV/hadoop-run.log:71` |
| blocking input / blocks written | 29,354 / 37,393 (`:93`, `:87`) | 293,087 / 233,864 | `EV/hadoop-run.log:93,85` |
| match-candidates input / written | 37,393 / 413,699 (`:111`, `:113`) | 233,864 / 5,995,333 | `EV/hadoop-run.log:111,113` |
| team-pairs input / teams / pairs written | 29,354 / 29,344 / 262,699 (`:130`, `:140`, `:135`) | 293,087 / 293,005 / 2,574,388 | `EV/hadoop-run.log:130,141,136` |
| Hadoop total, CLI elapsed (ms) | 132,682 (`LR:144`); sbt total 141 s (`:145`) | 1,777,025; sbt total 1780 s | `EV/hadoop-run.log:145,146`; `EV/timings.tsv:3-4` (wall 1,794 s incl. sbt start-up) |
| Hadoop per-stage durations (derived, approximate) | dblp-extract about 10 s, source-normalize 17.5 s, identifier-keys 12.2 s, blocking 17.9 s, match-candidates 48.8 s, team-pairs 25.6 s (derived 2026-11-23 from `_SUCCESS` mtimes of the local `.ops/rehearsal/` run, not in committed evidence) | 98.1 s (includes sbt start-up), 157.1 s, 145.2 s, 229.5 s, 839.7 s, 323.3 s | `EV/hadoop-stage-success-mtimes.tsv` consecutive differences, first stage from `EV/timings.tsv:3` |
| Hadoop shuffle bytes / partitions | not recorded | not recorded | not in the log |
| Output size on disk | about 0.86 GB (local `du`, not in committed evidence) | 9,978,968 KiB = 9.52 GiB (six stage dirs plus `_RUN_INPUTS.json`) | `EV/disk-usage-kib.txt:1-7` |

Growth 100k/10k (computed): CLI elapsed 13.39x; dblp-extract mentions 10.01x; match candidates **14.49x**; blocks 6.25x; teams 9.99x; pairs 9.80x.

## 3. Entity resolution (ResolveCli, er-policy-v2, deterministic)

100k: **NOT AVAILABLE, ER failed (scalability finding SF-1).** Exit 1 after 50 s (`EV/exit-codes.tsv:4`, `EV/timings.tsv:7-8`), `java.lang.OutOfMemoryError: UTF16 String size is 1294024187, should be less than 1073741823` at `ErIo.scala:44` (`EV/er-run.log:1,5`). The ER input `er-in` copy is 6,502,340 KiB (`EV/disk-usage-kib.txt:8`); no decision output exists (`er-out` 0 KiB, `:9`).

| Quantity | 10k | 100k |
|---|---|---|
| Candidates / distinct pairs / decisions | 413,699 / 413,699 / 413,699 (`LR/er/summary.json`) | NOT AVAILABLE, ER failed (scalability finding SF-1). Hadoop wrote 5,995,333 candidates (`EV/hadoop-run.log:113`); ER never counted them. |
| Errors / input errors | 0 / 0 | NOT AVAILABLE, ER failed (scalability finding SF-1) |
| Unresolved rate ALL / conflict rate ALL | 0.3743 / 0.0360 | NOT AVAILABLE, ER failed (scalability finding SF-1) |
| componentViolations / componentDowngradedEdges | 5,394 / 13,596 | NOT AVAILABLE, ER failed (scalability finding SF-1) |
| `decisions.jsonl` bytes | 861,557,580 (`LR/README.md:56`) | NOT AVAILABLE, ER failed (scalability finding SF-1) |
| Duration | NOT RECORDED at n10000 | failed run: 50 s to the failure (`EV/timings.tsv:7-8`); not a completed-ER duration |
| Heap | `-Xmx8g` | `-Xmx8g` (script); not the cause, the String limit is |

## 4. Spark v2 (SparkAnalytics, local[4], shufflePartitions 24)

100k: **SKIPPED** (`EV/exit-codes.tsv:5`), because ER failed. Every 100k cell below is NOT AVAILABLE, ER failed (scalability finding SF-1).

| Quantity | 10k | 100k |
|---|---|---|
| Input records works / teams / pairs / er-decisions | 29,354 / 29,344 / 262,699 / 413,699 (`LR/spark-v2/run/run-metrics.json:64-104`) | NOT AVAILABLE, ER failed (scalability finding SF-1) |
| Nodes Researcher / Work / AuthorMention | 39,655 / 10,104 / 123,316 | NOT AVAILABLE, ER failed (scalability finding SF-1) |
| Nodes Venue / Topic / Institution | 254 / 862 / 7,112 | NOT AVAILABLE, ER failed (scalability finding SF-1) |
| COAUTHORED_WITH edge rows / distinct researcher pairs | 175,807 / 87,373 | NOT AVAILABLE, ER failed (scalability finding SF-1) |
| Edges per window (rows) 2015-2018 / 2019-2023 / 2015-2023 | 29,389 / 59,045 / 87,373 | NOT AVAILABLE, ER failed (scalability finding SF-1) |
| Other edges AUTHORED / RESOLVES_TO / PUBLISHED_IN / HAS_TOPIC / AFFILIATED_WITH | 50,815 / 123,316 / 10,010 / 29,070 / 36,608 | NOT AVAILABLE, ER failed (scalability finding SF-1) |
| Summaries total after cap | 9,862 | NOT AVAILABLE, ER failed (scalability finding SF-1) |
| Invariant failures / status | 0 / COMPLETE | NOT AVAILABLE, ER failed (scalability finding SF-1) |
| Partitions (coauthor-edges / researcher-metrics / community-members / path-results) | 24 / 24 / 4 / 0 | NOT AVAILABLE, ER failed (scalability finding SF-1) |
| shufflePartitions setting | 24 | 24 (settings file, `EV/n100000.v2.json:25`; stage did not run) |
| Shuffle read / write bytes; records; stages / tasks | 4,553,560,364 / 4,532,782,470; 66,709,161 / 66,295,965; 1,553 / 8,595 | NOT AVAILABLE, ER failed (scalability finding SF-1) |
| Wall time (s) | 527 | NOT AVAILABLE, ER failed (scalability finding SF-1) |
| Elapsed at stats write (ms); sum of stage durations (ms) | 505,327; 921,785 | NOT AVAILABLE, ER failed (scalability finding SF-1) |
| Graph output size on disk | about 0.19 GB | NOT AVAILABLE, ER failed (scalability finding SF-1); the graph directory does not exist (`EV/disk-usage-kib.txt`, `du` error line) |
| Heap / cores | `-Xmx8g`, local[4] | same (script); stage did not run |

## 5. Whole run

| Quantity | 10k | 100k |
|---|---|---|
| Stage exit codes | hadoop 0, ER 0 errors, Spark 0 | hadoop 0, hadoop-layout-check 0, **er 1**, spark-v2 SKIPPED (`EV/exit-codes.tsv`) |
| Sum of recorded stage wall times | Hadoop 132.7 s + Spark 527 s; ER not recorded | Hadoop 1,794 s (timing stamps) + ER 50 s (failed); whole run 1,846 s (`EV/timings.tsv:2,9`); Spark not run |
| Growth factor 100k / 10k | n/a | only for the Hadoop quantities, in section 2 |

## 6. Rules for this table
1. A failed or killed stage is a result with its exit code and log lines; a SKIPPED stage stays SKIPPED. Nothing is estimated into this table; estimates belong only in `run-commands.md` (and, for the ER string-length risk, in `scalability-finding-SF-1.md` and `experiments/A/local-n30000/run-commands.md`, labelled ESTIMATE).
2. Threats: single run per size, a noisy laptop (the n10000 Spark wall times varied 380-527 s across three runs, `LR/README.md:24-25`), different HEAD from the rehearsal, caches, possible Defender or sleep interference.
3. Heading for published text: "REAL-DATA LOCAL scaling-with-load evidence (not cloud elasticity)". It must not be summed with, or described as, EMR evidence.
