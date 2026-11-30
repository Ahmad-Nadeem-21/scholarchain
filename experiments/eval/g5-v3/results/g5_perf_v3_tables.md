# Group 5: performance additions for er-policy-v3 (local, REAL-DATA, no AWS)

Label: laptop runs, single, no repeat, not EMR, not cloud elasticity. Source index: `raw/source-index.tsv`. `results/g5_perf/` (EMR scale-out, v2 local scaling, cost) is unchanged and still applies.

## n10000, er-policy-v3 (COMPLETE, all exits 0)

| stage | seconds | start UTC | end UTC | exit | source |
|---|---|---|---|---|---|
| whole-run | 711 | 2026-11-26T04:32:42Z | 2026-11-26T04:44:33Z | (whole run: no exit row) | experiments/A/local-v3-n10000/raw/timings.tsv, exit-codes.tsv |
| er-inputs | 5 | 2026-11-26T04:32:43Z | 2026-11-26T04:32:48Z | 0 | experiments/A/local-v3-n10000/raw/timings.tsv, exit-codes.tsv |
| er | 169 | 2026-11-26T04:32:48Z | 2026-11-26T04:35:37Z | 0 | experiments/A/local-v3-n10000/raw/timings.tsv, exit-codes.tsv |
| spark-v3 | 522 | 2026-11-26T04:35:37Z | 2026-11-26T04:44:19Z | 0 | experiments/A/local-v3-n10000/raw/timings.tsv, exit-codes.tsv |
| m1-check | 14 | 2026-11-26T04:44:19Z | 2026-11-26T04:44:33Z | 0 | experiments/A/local-v3-n10000/raw/timings.tsv, exit-codes.tsv |

ER decisions: 413,699 (candidates 413,699), errors 0, inputErrors 0, policy er-policy-v3. Spark v3 took 522 s; the frozen v2 rehearsal Spark wall time was 527 s (`results/g5_perf`); n10000 Spark times varied 380 to 527 s across earlier runs, so the two are not different. v2 ER time was not recorded.

## n100000, er-policy-v3: ER heap runs (ER fails; Spark and the M1 check were SKIPPED)

| run | configuration | ER heap | MemFree kB at start | ER seconds | ER exit | outcome | stack trace | source |
|---|---|---|---|---|---|---|---|---|
| n100000 baseline (8g) | baseline (8g default; the environment file has no configuration line) | 8g | 10,281,816 | 426 | 1 | FAILED: java.lang.OutOfMemoryError: Java heap space | False | experiments/A/local-v3-n100000/raw |
| n100000 HEAP-SENSITIVITY 12g | HEAP-SENSITIVITY | 12g | 15,517,308 | 744 | 1 | FAILED: java.lang.OutOfMemoryError: Java heap space | True | experiments/A/local-v3-n100000-heap/raw/heap12g |
| n100000 HEAP-SENSITIVITY 20g attempt 1 | HEAP-SENSITIVITY | 20g | 10,143,268 | n/a (no end event) | (none recorded) | STOPPED BY HUMAN (host memory); no ER result | n/a | experiments/A/local-v3-n100000-heap/raw/heap20g-attempt1 |
| n100000 HEAP-SENSITIVITY 20g attempt 2 | HEAP-SENSITIVITY | 20g | 10,047,388 | n/a (no end event) | (none recorded) | STOPPED BY HUMAN (host memory); no ER result | False | experiments/A/local-v3-n100000-heap/raw/heap20g-attempt2 |

Input scale: 5,995,333 match candidates at n100000 against 413,699 at n10000 (14.49x); the same ER code and the 8g heap resolved the n10000 candidates in 169 s.

## Scalability findings

| id | what | status | basis | source |
|---|---|---|---|---|
| SF-1 | whole-file String read of ER input (String-size limit) | SUPPORTED BY INFERENCE | The v2 attempt failed with 'UTF16 String size is 1294024187' after 50 s; v3 failed with 'Java heap space' after 426 s, and the 12g stack trace is in Resolver.consolidate, after the load returned. Not directly shown (no end-to-end read log). | experiments/A/local-v3-n100000/scalability-finding-SF-3.md (Interpretation), experiments/A/local-v3-n100000-heap/raw/heap12g/er-run.log |
| SF-2 | streaming write of ER output | UNTESTED | er-out is empty in every n100000 v3 run, so the write path never ran. | experiments/A/local-v3-n100000/raw (disk-usage-kib.txt), experiments/A/local-v3-n100000/scalability-finding-SF-3.md |
| SF-3 | single-JVM ResolveCli holds all candidates in memory | CONFIRMED BEYOND 12 GB (measured OOM at 8g and 12g; the heap that would suffice is unknown). HUMAN DECISION: distributed or partitioned ER is OUT OF SCOPE for this project; the integrated real-data run stays at n10000. | 5,995,333 match candidates at n100000 against 413,699 at n10000 (14.49x). Human note in the timeline: 'SF-3 confirmed beyond 12 GB; heap experiments closed'. | experiments/A/local-v3-n100000/scalability-finding-SF-3.md (Human decision), the human timeline |

## Notes

- The 12g and 20g runs are HEAP-SENSITIVITY runs and are never the 8g baseline.
- The two 20g attempts were stopped by the human for host memory (MemFree about 10 GB, below the 20g heap). They are not failures of the code and give no 20g data point.
- The 12g stack trace has the heap running out in scala HashMap.growTable called from IterableOps.groupBy in Resolver$.consolidate(Resolver.scala:908), invoked from a lambda inside ResolveCli.run (ErCli.scala:188; run itself is at :183). The 8g log has no stack trace, so the phase is unknown for 8g.
- The timeline stamp 09:59:17Z for the 12g exit does not agree with timings.tsv (ER end 07:12:52Z); timings.tsv is used. The human's '~15.7 GB available' is not in the frozen evidence (MemFree 15,517,308 kB is).
- No GC log or heap dump exists; no CPU or I/O measurement was taken. Nothing here supports calling the stage memory-bound as opposed to CPU- or I/O-bound.
- Scale-in is still NOT MEASURED and query load is still NOT EVALUATED (results/g5_perf).
