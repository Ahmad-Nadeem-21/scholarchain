# Experiment A/B REAL-DATA LOCAL n100000, er-policy-v3: FAILED at entity resolution (OutOfMemoryError: Java heap space, -Xmx8g)

Label: **REAL-DATA (LOCAL)**, Windows host, local runners, no AWS, no model call. **This is NOT cloud elasticity and NOT EMR evidence.** Single run, no repeat. Run by the human with `experiments/A/local-v3/run-er-v3-spark.sh n100000` (P16-CS2-X1), Hadoop not re-run (its outputs were verified against the frozen list `experiments/A/local-n100000/raw/outputs.sha256`). Evidence frozen by experiment-engineer (P16-CS3-X1) by `cp -p` from `.ops/er-v3-n100000-20261126T054455Z/evidence/` into `raw/` (14 files, plus `driver.out` copied from `.ops/er-v3-n100000-driver.out`). `raw/SHA256SUMS` covers every file; `raw/SHA256SUMS-from-run` is the run's own sums file, content unchanged (same SHA-256 as when first frozen; renamed in P16-CS4-X1 from `SHA256SUMS.from-run` so that `scripts/verify-raw-evidence.sh` discovers it, and the one matching line in `raw/SHA256SUMS` changed only in its file name, not its hash); both verify with `sha256sum -c`. The evidence contains only local paths; the only credential-pattern hit is the substring "token" in jar names inside `raw/spark-cp.txt` (`jsonwebtoken/jjwt-*`). The large `er-in` copy (6.20 GiB) is not copied; its digests are in `raw/er-input.sha256`.

## Status (measured)
| Stage | Exit | Source |
|---|---|---|
| er-inputs | 0 | `raw/exit-codes.tsv:2` |
| er | **1** | `raw/exit-codes.tsv:3` |
| spark-v3 | **SKIPPED** | `raw/exit-codes.tsv:4` |
| m1-check | **SKIPPED** | `raw/exit-codes.tsv:5` |

Error, in full (`raw/er-run.log:2`): `Exception in thread "main" java.lang.OutOfMemoryError: Java heap space`. `raw/er-run.log` has two lines (the free-space line and this one): **no stack trace**. The stage ran `java -Xmx8g ... ResolveCli` (`raw/driver.out`, plan line "ER command"). `er-out` is empty (`raw/disk-usage-kib.txt:2`: 0 KiB), no `er-summary.json`, no Spark directory (`raw/disk-usage-kib.txt:3`), `raw/outputs.sha256` holds only the digest of empty input. `raw/run-ids.txt` has no runId.

Run identity: git HEAD `0833bebe593a2695303abc71f66e0717db7da71f`, one uncommitted path at start, the untracked M1 output of the n10000 v3 run `experiments/eval/m1/v3-n10000-20261126T043241Z/` (`raw/environment.txt:2-3`; `raw/driver.out`: "uncommitted paths: 1"), not production code; policy er-policy-v3; Temurin 17.0.20.1; 14 logical CPUs; MemTotal 32,976,056 kB, MemFree 10,281,816 kB at start (`raw/environment.txt`, `raw/driver.out` warns MemFree < 10 GiB); 1,390 GB free disk. Jar currency checks passed (`raw/jar-currency.txt`).

## Timings (`raw/timings.tsv`, UTC, 2026-11-26; local time is UTC-6, so 2026-11-25 evening)
| Step | Start | End | Duration |
|---|---|---|---|
| whole run | 05:44:57Z | 05:54:03Z | 546 s |
| er-inputs (copy of 6.2 GiB, digests, byte-compare with earlier er-in) | 05:44:58Z | 05:46:57Z | 119 s |
| er | 05:46:57Z (epoch 1795672017) | 05:54:03Z (epoch 1795672443) | **426 s** |

ER ran 426 s, versus 50 s for the earlier v2 attempt that failed (`experiments/A/local-n100000/raw/timings.tsv:7-8`).

## Exit time and the later "abort" (measured)
ER exited, and the whole run ended, at **05:54:03Z = 23:54:03 local on 2026-11-25** (`raw/timings.tsv`: `er end` and `whole-run end` both epoch 1795672443). `raw/er-run.log` was last written at 23:54:02.2 local and the driver output `raw/driver.out` at 23:54:04.6 local (file mtimes from a read-only `ls --time-style=full-iso` of `.ops/`; mtimes are not part of the frozen bytes). The driver printed `DONE. exit codes:` with er 1, spark-v3 SKIPPED, m1-check SKIPPED (`raw/driver.out`). So the process was already finished at 23:54:04.6 local; any later "abort" by the human could only have been a no-op. The evidence holds no record of when the abort was issued, so the abort time itself is not established here; only that it must have come after 23:54:04.6 local to be a no-op.

## What the evidence shows about SF-1 and SF-2 (measured, then inference)
Measured:
- The failure type changed. The v2 attempt died with `OutOfMemoryError: UTF16 String size is 1294024187, should be less than 1073741823` after 50 s, from `ErIo.lines` (SF-1). The v3 attempt died with `OutOfMemoryError: Java heap space` after 426 s (above; `raw/er-run.log:2`).
- The four MENTION_MENTION candidate files are each over the 1,073,741,823-char String limit (1,294,024,187 / 1,295,632,839 / 1,295,988,839 / 1,296,337,157 bytes; read-only `find -printf '%s'` of `.ops/er-v3-n100000-20261126T054455Z/er-in`, not part of the frozen bytes; digests of the same files are in `raw/er-input.sha256`, verified identical to the earlier er-in by `raw/er-inputs.log:5`). The current `ErIo` (read in this session, `modules/entity-resolution/src/main/scala/scholarchain/er/io/ErIo.scala`, doc comment lines 30-34 and `foreachLine`) streams lines through a `BufferedReader`.
- `er-out` is empty (0 KiB): no `decisions.jsonl` file exists, not even a partial one.

Inference (not directly shown): the failed read of those files no longer occurs, because a process that had to materialise any of those files as one String would fail with the String-size error again, and ER instead ran about 8.5 times longer (426 s vs 50 s) and failed on heap. That is consistent with SF-1 being fixed, but the evidence does not show which phase ran out of heap: with no stack trace we cannot say whether loading the candidates, `Resolver.consolidate`, or `resolveAll` was running. **SF-2 (streaming write) was not exercised**: no output file was created, so the run gives no evidence either way about the write path. The statement "SF-1/SF-2 passed" is therefore only partly supported: SF-1 is supported by inference; SF-2 is untested.

## Scale facts relevant to the failure (measured)
- MATCH_CANDIDATES_WRITTEN **5,995,333** (`experiments/A/local-n100000/raw/hadoop-run.log:112-113`, the Hadoop stage whose output is the ER input). On disk: the Hadoop `match-candidates` directory is 5,328,529 KiB (`experiments/A/local-n100000/raw/disk-usage-kib.txt:5`) and the whole `er-in` copy is 6,502,340 KiB (`raw/disk-usage-kib.txt:1`); about 910 bytes of JSON per candidate (derived: 5,328,529 KiB x 1024 / 5,995,333). The ER summary of a successful run would state the loaded candidate count; there is none for this size.
- At n10000 the same ER code loaded and resolved 413,699 candidates within -Xmx8g (`../local-v3-n10000/raw/er-summary.json`). 100k has 14.49x the candidates (`experiments/A/local-n100000/results.md`).

See `scalability-finding-SF-3.md` for the single-JVM design finding and its data points, and `../local-v3-n100000-heap/results.md` for the HEAP-SENSITIVITY follow-up (12g: OOM after 744 s; 20g: two attempts stopped by the human). The abort in the section above is also noted in SF-3 (measured item 8).

## Threats to validity and limitations
- One run, no repeat; MemFree about 10 GiB at start with other software possibly running; Windows file cache and Defender not recorded.
- No heap dump or GC log; the OOM has no stack trace, so the phase and heap usage at failure are unknown.
- Candidate-file sizes and file mtimes come from a read-only look at the local run directory, not from frozen bytes.
- This run says nothing about EMR, and nothing about v3 policy quality at 100k (no decisions exist).
