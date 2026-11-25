# Group 5: performance and elasticity (COMPLETE)

## EMR scale-out (REAL-DATA EMR, failed execution)

| measure | value |
|---|---|
| pending first > 0 / peak | 23:34 (6.0) / 208.0 at 23:36 |
| requested 4 at | 23:37 |
| running 3 at / 4 at | 23:40 / 23:41 |
| request-to-running lag (s) | 240.0000 |
| scale-out | MEASURED (Running 2 -> 3 -> 4 driven by ContainerPending, Requested 2 -> 4 -> 2; values computed from the CloudWatch series, driver attribution is an interpretation) |
| scale-in | NOT MEASURED: CoreNodesRunning never decreased in the exported window |
| requested decreased at | 23:50 |
| Hadoop step seconds | 928.2350 |
| execution seconds (stamps) / polling (as recorded) | 1661.581 / 1679 |
| gate | PARTIALLY MET: one scale-out measured, no scale-in of running nodes measured |


## Local 10k vs 100k (REAL-DATA LOCAL)

| stage | counter | n10000 | n100000 | ratio |
|---|---|---|---|---|
| dblp-extract | INPUT_RECORDS | 10000 | 100000 | 10.0000 |
| dblp-extract | MENTIONS_WRITTEN | 42032 | 420569 | 10.0059 |
| source-normalize | INPUT_RECORDS | 58524 | 356102 | 6.0847 |
| source-normalize | MENTIONS_WRITTEN | 81284 | 811587 | 9.9846 |
| source-normalize | PROFILES_WRITTEN | 39170 | 163015 | 4.1617 |
| identifier-keys | INPUT_RECORDS | 29354 | 293087 | 9.9846 |
| blocking | BLOCKS_WRITTEN | 37393 | 233864 | 6.2542 |
| blocking | OVERSIZE_BLOCKS | 30 | 3279 | 109.3000 |
| match-candidates | MATCH_CANDIDATES_WRITTEN | 413699 | 5995333 | 14.4920 |
| team-pairs | TEAMS_WRITTEN | 29344 | 293005 | 9.9852 |
| team-pairs | PAIRS_WRITTEN | 262699 | 2574388 | 9.7998 |
| team-pairs | OVERSIZE_AUTHOR_TEAMS | 0 | 13 | n/a |


Hadoop CLI elapsed ms: {'n10000': 132682, 'n100000': 1777025, 'ratio': 13.39311285630304, 'exit': {'n10000': 0, 'n100000': 0}}. ER at n100000: FAILED (java.lang.OutOfMemoryError: UTF16 String size is 1294024187, should be less than 1073741823). Spark: SKIPPED because ER failed (exit-codes.tsv).


## Rehearsal stage times (local)
| run | wall s | stage-duration sum ms |
|---|---|---|
| spark-v1 | 479 | 772584 |
| spark-template-rerun | 380 | 618801 |
| spark-v2 | 527 | 921785 |


## Cost (as recorded)

2026-11-23T21:27:37Z cost check: Nov23 usage 1.0038 = credit; session ~1.00 (cap 2.00); gross ~28.2 (ceiling 30.06); out-of-pocket 0

Query load: NOT EVALUATED: no query-load test was run (no concurrent-client latency, throughput or API scaling numbers exist). exp-s2-scaling is a flat no-load observation (api 1/1, embedding-worker 0/0, embedder 0/0 desired/running; 467 designed samples, 72 captured; as recorded in experiments/exp-s2-scaling/runs/exp-s2-scaling-ee492b089463-20261121T074204Z/results.md).
