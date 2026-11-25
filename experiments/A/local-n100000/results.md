# Experiment A/B REAL-DATA LOCAL run n100000: FAILED at entity resolution

Label: **REAL-DATA (LOCAL)**, Windows host, local runners (Hadoop LocalJobRunner, ER java CLI), no AWS. **This is NOT cloud elasticity and NOT EMR evidence.** Single run, no repeat. Human run reported in D-41 (`docs/agent-runs/phase-15/decisions.md:793-795`); raw evidence frozen byte-for-byte from `.ops/rehearsal-n100000/evidence/` into `raw/` (14 files, `diff -r` identical, `raw/SHA256SUMS` verified with `sha256sum -c`: 13 of 13 OK). No file contained a credential (scan for AKIA/ASIA, secret, token, password, session and private-key patterns found nothing), so nothing was excluded. All evidence files are small (largest `raw/outputs.sha256`, 28,091 bytes), so nothing was left uncopied. The large curated outputs under `.ops/rehearsal-n100000/curated/` and `er-in/` are not part of the evidence and were not copied.

## Status
| Stage | Exit | Source |
|---|---|---|
| hadoop (six stages) | 0 | `raw/exit-codes.tsv:2` |
| hadoop-layout-check | 0 | `raw/exit-codes.tsv:3` |
| er | **1** | `raw/exit-codes.tsv:4` |
| spark-v2 | **SKIPPED** | `raw/exit-codes.tsv:5` |

Run ID `run:v1:4aa8f6e3e320cc57f0fe0df0f6db8d4a` (`raw/environment.txt:10`). Code: git HEAD `1240cea0ab3685a8e4e11aaa4c5974088807c0bd`, `git status --short` empty (`raw/environment.txt:1-2`). Java Temurin 17.0.20.1, 14 logical CPUs, MemTotal 32,976,056 kB, 1417 GB free at start (`raw/environment.txt:3-9`). The five inputs verified OK against their sidecar checksums before the run (`raw/input-verify.txt`). Jar hashes: `raw/jar-sha256.txt`.

What ran: Hadoop, six stages, one invocation, exit 0; layout check OK; ER started and failed in its input-loading phase after 50 s. What did not run: ER decisions and outputs (no `er-summary.json`, `er-out/` is empty, `raw/disk-usage-kib.txt` shows `er-out` 0 KiB); Spark v2 (SKIPPED; the Spark graph directory does not exist, `raw/disk-usage-kib.txt` last `du` error).

## Timings (from `raw/timings.tsv`; times are UTC, run started 2026-11-24T04:09:50Z, 2026-11-23 22:09 local at UTC-6)
| Step | Start | End | Duration |
|---|---|---|---|
| whole run | 04:09:50Z (`:2`) | 04:40:36Z (`:9`) | 1,846 s |
| hadoop | 04:09:52Z (`:3`) | 04:39:46Z (`:4`) | 1,794 s wall (includes sbt start-up); CLI-reported 1,777,025 ms (`raw/hadoop-run.log:145`); sbt "Total time: 1780 s (0:29:40.0)" (`:146`) |
| hadoop-layout-check | 04:39:46Z | 04:39:46Z | 0 s (`:5-6`) |
| er | 04:39:46Z (`:7`) | 04:40:36Z (`:8`) | 50 s (1795495236 - 1795495186) |
| spark-v2 | not run | not run | SKIPPED |

Hadoop per-stage durations, derived by experiment-engineer as differences of consecutive `_SUCCESS` mtimes (`raw/hadoop-stage-success-mtimes.tsv`) starting from the `hadoop start` epoch 1795493392 (first stage includes sbt start-up). Approximate: dblp-extract 98.1 s, source-normalize 157.1 s, identifier-keys 145.2 s, blocking 229.5 s, match-candidates 839.7 s, team-pairs 323.3 s. The last `_SUCCESS` is 1.1 s before the hadoop end stamp.

## Hadoop counters at 100k (`raw/hadoop-run.log`, lines per job)
dblp-extract (`:17-35`): INPUT_RECORDS 100,000; ACCEPTED 100,000; MENTIONS_WRITTEN 420,569; CONFLICT_RECORDS 279. source-normalize (`:38-56`): INPUT_RECORDS 356,102; MENTIONS_WRITTEN 811,587; PROFILES_WRITTEN 163,015. identifier-keys (`:59-77`): INPUT_RECORDS 293,087; OVERSIZE_BLOCKS 312. blocking (`:80-100`): INPUT 293,087; BLOCKS_WRITTEN 233,864; OVERSIZE_BLOCKS 3,279. match-candidates (`:103-119`): INPUT 233,864; MATCH_CANDIDATES_WRITTEN 5,995,333. team-pairs (`:122-142`): INPUT 293,087; TEAMS_WRITTEN 293,005; PAIRS_WRITTEN 2,574,388; OVERSIZE_AUTHOR_TEAMS 13. Every job `skipped: false`; REJECTED_RECORDS and SCHEMA_FAILURE_RECORDS are 0 in all six. Hadoop outputs on disk 9,978,968 KiB (9.52 GiB, sum of the six stage lines and `_RUN_INPUTS.json` in `raw/disk-usage-kib.txt`); `er-in` copy 6,502,340 KiB (6.20 GiB) (`:8`).

## 10k vs 100k, Hadoop only (what the evidence supports)
10k values are from `experiments/A/raw/LOCAL-REHEARSAL/hadoop/hadoop-run.log` (committed raw copy). Growth factor = 100k / 10k, computed from those two files. Single runs on a laptop; cause of any non-linearity is not established by this evidence.

| Quantity | 10k | 100k | Factor |
|---|---|---|---|
| Hadoop CLI elapsed (ms) | 132,682 (`LR:144`) | 1,777,025 (`raw/hadoop-run.log:145`) | 13.39 |
| sbt total time | 141 s (`LR:145`) | 1780 s (`raw:146`) | 12.62 |
| dblp-extract INPUT_RECORDS | 10,000 | 100,000 | 10.00 |
| dblp-extract MENTIONS_WRITTEN | 42,032 | 420,569 | 10.01 |
| source-normalize INPUT_RECORDS | 58,524 | 356,102 | 6.08 |
| source-normalize MENTIONS / PROFILES | 81,284 / 39,170 | 811,587 / 163,015 | 9.98 / 4.16 |
| identifier-keys INPUT_RECORDS | 29,354 | 293,087 | 9.98 |
| blocks written | 37,393 | 233,864 | 6.25 |
| MATCH_CANDIDATES_WRITTEN | 413,699 | 5,995,333 | **14.49** |
| teams / pairs written | 29,344 / 262,699 | 293,005 / 2,574,388 | 9.99 / 9.80 |

Observation (fact): the match candidates grew 14.49x for 10x the works, the largest ER input files grew 14.8-14.9x per file (SF-1), and Hadoop elapsed time grew 13.4x. The match-candidates stage took 839.7 s of the 1,794 s (derived, approximate). No ER or Spark number exists at 100k and none is given.

## Discrepancies between the D-41 report and the files
1. D-41 gives the Hadoop window as 04:09:52Z-04:39:46Z. The files agree on the times but show the UTC date as **2026-11-24** (`raw/timings.tsv:3-4`); the local date is 2026-11-23 (`raw/hadoop-stage-success-mtimes.tsv`, local time UTC-6, and the sbt line `completed Nov 23, 2026, 10:39:45 PM`, `raw/hadoop-run.log:146`). Not a numeric conflict.
2. D-41 gives "1777025 ms CLI elapsed". Confirmed (`raw/hadoop-run.log:145`). The wall time between the timing stamps is 1,794 s; the extra 17 s is sbt start-up and shutdown. Both are stated above.
3. "er exit 1 after 50 s": confirmed (`raw/exit-codes.tsv:4`, `raw/timings.tsv:7-8`). The OutOfMemoryError text and `ErIo.scala:44` are confirmed verbatim (`raw/er-run.log:1,5`).
No other discrepancy.

## Scalability finding SF-1 (defect for entity-resolution-engineer; not fixed)
Full write-up: `scalability-finding-SF-1.md`. Summary: `ErIo.lines` (`modules/entity-resolution/src/main/scala/scholarchain/er/io/ErIo.scala:42-46`) reads each input file whole with `Files.readAllBytes`, decodes it into one `java.lang.String`, then splits lines. The JVM allows a String of at most 1,073,741,823 chars; this is a String-length limit, not heap (`-Xmx8g` was not exhausted). The file that triggered it was `er-in/candidates/candidateType=MENTION_MENTION/family=mention-normalized-name/part-r-00000`, 1,294,024,187 bytes (equals the figure in the error; sizes from a read-only listing of the local run directory, not in the frozen evidence). Its three siblings are 1.2956-1.2963 GB and would fail the same way. Impact: ER cannot complete at n100000 with this code at any heap size, so no ER or Spark result exists at that size. Direction: stream lines. Routed to entity-resolution-engineer for Phase 16/17.

## Threats to validity and limitations
- One run per size, no repeat; a laptop with other software possibly running, Defender, sleep (not recorded). The n10000 Spark wall times varied 380-527 s across three runs (`LR/README.md:24-25`).
- Code version differs from the n10000 rehearsal (HEAD 1240cea here; the rehearsal used 0504839 with uncommitted fixes), so factors mix size and code differences.
- Hadoop per-stage durations are derived from file mtimes, not logged by the job; the first includes sbt start-up.
- The failing file's size is read from the local run directory, which is not in the frozen evidence; it is consistent with the logged error text.
- ER and Spark have no 100k result. This run says nothing about EMR scale-out or scale-in.

## Correction (D-42, 2026-11-24)
The orchestrator's D-41 report gave as BLOCKED-ON evidence that `.claude/.last-test-run` was older than 9 hadoop/spark Scala files. That was false at the time of this B2 result. The human ran the full `sbt check` at 20:44 CST on 2026-11-23 (3279 tests, 0 failed; the human's figure, not re-measured here). `bash .claude/hooks/verify-tests-ran.sh --check` returns FRESH, exit 0 (re-run read-only by experiment-engineer on 2026-11-24; marker completed-utc 2026-11-24T02:44:05Z, per the D-42 order).

Timing relation: this run started 2026-11-24T04:09:50Z (whole-run) / 04:09:52Z (hadoop) (`raw/timings.tsv:2-3`), after the full gate passed (02:44:05Z). `raw/environment.txt` records git HEAD 1240cea0ab3685a8e4e11aaa4c5974088807c0bd and an empty `git status --short`, which does not contradict the run having used code that passed the full gate. This note does not change any result, and the ER failure and SF-1 finding stand as reported. No pending full `sbt check` applies to this result. The other B2 files and `experiments/phase-15-results.md` do not state the marker status, so they are unchanged.
