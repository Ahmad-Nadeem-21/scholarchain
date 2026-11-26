# Experiment A/B REAL-DATA LOCAL n100000, er-policy-v3, HEAP-SENSITIVITY: 12g FAILED at ER (OutOfMemoryError); two 20g attempts STOPPED BY HUMAN

Label: **REAL-DATA (LOCAL)**, Windows host, local runners, no AWS, no model call. **HEAP-SENSITIVITY: these runs are NOT the 8g baseline and must never be reported as the 8g result** (the 8g baseline is `../local-v3-n100000/results.md`). Not cloud elasticity, not EMR evidence. Each run was started by the human with `experiments/A/local-v3/run-er-v3-spark.sh n100000 --er-heap <SIZE> --spark-heap <SIZE>` (script version before P16-CS4-X1: sha256 `d196061c...98d7f0`; the run scripts in this change set only add a usage line and a 1g minimum). Evidence frozen by experiment-engineer (P16-CS4-X1) with `cp -pn` (byte-identical, nothing moved or overwritten) from `.ops/` into `raw/`. The large `er-in` copies (6,502,340 KiB each) are not copied; their digests are in each run's `er-input.sha256` (complete only for the 12g run and attempt 2).

Frozen layout (each subdirectory has its own `SHA256SUMS`, verified with `sha256sum -c`):
| Directory | Source | Contents |
|---|---|---|
| `raw/heap12g/` | `.ops/er-v3-n100000-20261126T065650Z-heap12g/evidence/` + `.ops/er-v3-n100000-heap12g-driver.out` (as `driver.out`) | the run's 14 evidence files; the run's own `SHA256SUMS` is kept byte-identical as `SHA256SUMS-from-run` (the new `SHA256SUMS` lists it) |
| `raw/heap20g-attempt1/` | `.ops/er-v3-n100000-20261126T064215Z-heap20g/` (`evidence/*`, `exit-codes.tsv`, `timings.tsv`, `logs/er-inputs.log`) + `.ops/er-v3-n100000-heap20g-driver.out` | STOPPED BY HUMAN |
| `raw/heap20g-attempt2/` | `.ops/er-v3-n100000-20261126T064355Z-heap20g/` (same set plus `logs/er-run.log`) + `.ops/er-v3-n100000-heap20g-driver-2.out` | STOPPED BY HUMAN |
| `raw/human-timeline/` | `.ops/S1/raw/timeline.txt`, verbatim | a human record; its own correction lines are kept; cited below as the human's note |

For the 12g run the top-level `exit-codes.tsv`, `timings.tsv`, `n100000.v3.json` and `logs/*.log` of the run directory are `cmp`-identical to the files under its `evidence/`, so nothing was lost by freezing `evidence/`. The 20g run directories have no `evidence/exit-codes.tsv`, so the top-level `exit-codes.tsv`, `timings.tsv` and `logs/` were copied for them.

## Run 1 (frozen): -Xmx12g, FAILED at ER (measured)
| Stage | Exit | Source |
|---|---|---|
| er-inputs | 0 | `raw/heap12g/exit-codes.tsv:2` |
| er | **1** | `raw/heap12g/exit-codes.tsv:3` |
| spark-v3 | **SKIPPED** | `raw/heap12g/exit-codes.tsv:4` |
| m1-check | **SKIPPED** | `raw/heap12g/exit-codes.tsv:5` |

- Error (`raw/heap12g/er-run.log:2`): `java.lang.OutOfMemoryError: Java heap space`, with a stack trace in `java.util.Arrays.copyOf` <- `HashMap.growTable` <- `IterableOps.groupBy` <- `Resolver$.consolidate(Resolver.scala:908)` <- `ResolveCli$.run(ErCli.scala:188)` (`er-run.log:3-10`, `:22-24`). The ER command had `-Xmx12g` (`raw/heap12g/driver.out`, plan line "ER command"); configuration `HEAP-SENSITIVITY (ER -Xmx12g, Spark -Xmx12g)` (`raw/heap12g/environment.txt:18-20`, `driver.out`).
- `er-out` is empty (`raw/heap12g/disk-usage-kib.txt:2`: 0 KiB); no Spark directory (`disk-usage-kib.txt:3`); `run-ids.txt` has no runId.
- Identity: git HEAD `56e0bc270c38126e55de7b4d82dcb3ed4fe67978`, `git status --short` empty (`environment.txt:1-3`), policy er-policy-v3, Temurin 17.0.20.1, 14 logical CPUs, MemTotal 32,976,056 kB, 1,388 GB free disk; jar digests equal to the 8g run's (`jar-sha256.txt`); `er-in` byte-identical to the earlier er-in (`er-inputs.log:5`).
- Memory at start (measured): `environment.txt` records **MemFree 15,517,308 kB** (about 14.8 GiB, 15.5 GB decimal); the driver's plan line records MemFree 15,546,540 kB a few seconds earlier (`driver.out`). The human timeline says "~15.7 GB available" for this run; that figure is **not in the frozen evidence**: the evidence has MemFree (not "available") and it is about 0.2 GB lower. The two are consistent in size (Windows "available" includes cache that MemFree does not), but 15.7 comes from the human's own reading, not from a file.

### Timings and reconciliation with the human timeline (measured, then explained)
`raw/heap12g/timings.tsv` (UTC, 2026-11-26):
| Step | Start | End | Duration |
|---|---|---|---|
| whole run | 06:56:52Z | 07:12:53Z | 961 s |
| er-inputs (copy of 6.2 GiB, digests, byte-compare) | 06:56:55Z | 07:00:28Z | 214 s (epoch) |
| **er** | **07:00:28Z** (epoch 1795676428) | **07:12:52Z** (epoch 1795677172) | **744 s** |

Human timeline (`raw/human-timeline/timeline.txt`): "06:56:48Z ... 12g start ... (~15.7 GB available)" and "09:59:17Z ... 12g: ER OOM (Java heap space) after 744 s".
- The start line agrees with the evidence (06:56:48Z against whole-run start 06:56:52Z, 4 s apart).
- The "744 s" agrees with the evidence exactly (er 07:00:28Z to 07:12:52Z).
- The **stamp 09:59:17Z does not agree**: the evidence puts the ER exit at 07:12:52Z and the driver's `DONE` at 07:12:53Z; the file times of the driver output and `er-run.log` are 01:12 local (UTC-6, so 07:12Z; `ls -l`, not frozen bytes). The stamp is 2 h 46 min 25 s after the ER exit.
- **The gap is not explained by any stage.** Stages are contiguous: the er-inputs stage (214 s, copy, digest and byte-compare) ends exactly where ER starts, and ER ends one second before the whole run ends. Nothing in the evidence runs between 07:12:53Z and 09:59:17Z. The er-inputs stage explains only the 3 min 36 s between the whole-run start and the ER start (and the "744 s" excludes it), not the gap to 09:59:17Z.
- Interpretation (unverified): the 09:59:17Z stamp most likely records when the human wrote the line, or a mistyped or wrong-clock time; the line's other facts (744 s, OOM, Java heap space) match the evidence. **The authoritative times are those in `timings.tsv`.** Experiment-engineer did not ask the human.

## Runs 2 and 3 (frozen): -Xmx20g, STOPPED BY HUMAN (host memory), not failures of the code
Both were configured `HEAP-SENSITIVITY (ER -Xmx20g, Spark -Xmx20g)` (`environment.txt:18-20` in each directory) and recorded MemFree of about 10 GB at start, below the 20g heap, with the driver warning "MemFree ... is below the largest heap (20g/20g)" (`driver.out`). The human stopped each for memory reasons (`raw/human-timeline/timeline.txt`, 06:43:23Z and 06:47:34Z; the 06:44:11Z line corrects an earlier line: **no reboot happened** between the two attempts). They produced no ER result and say nothing about whether 20g would suffice.

| Attempt | Directory | Whole-run start | How far it got (measured) | Stopped (human timeline) |
|---|---|---|---|---|
| 1 | `raw/heap20g-attempt1/` | 06:42:16Z | Only the er-inputs stage was started (06:42:18Z, `timings.tsv:3`); it never wrote an end event. `exit-codes.tsv` holds only its header; `er-inputs.log` reached "frozen list verified"; `er-input.sha256` has 1 line (153 bytes) of the 28 expected; MemFree at start 10,143,268 kB (`environment.txt`). The `er-in` copy on disk is 6,502,340 KiB, the same size as the complete copies (`du`, not frozen); the digest and byte-compare step was what was running. ER never started. | 06:43:23Z, about 67 s after the whole-run start (the human wrote "~2 min") |
| 2 | `raw/heap20g-attempt2/` | 06:43:57Z | er-inputs completed, exit 0 (06:43:58Z to 06:46:13Z, `timings.tsv`, `exit-codes.tsv:2`); `er-input.sha256` complete (28 files, `er-inputs.log`); **ER started at 06:46:13Z** and wrote only the free-space line to `er-run.log`; no end event, no exit code, `er-out` is an empty directory (0 KiB, `du`, not frozen); MemFree at start 10,047,388 kB. | 06:47:34Z, so ER ran about 81 s and the whole run about 217 s (the human wrote "~3 min") |

The stop times are from the human timeline only; the evidence has no end event for either attempt. The earlier mistake in the timeline (a "reboot" for attempt 2) is corrected by the human at 06:44:11Z and is not repeated here.

## SF-1 and SF-2 (what the human timeline says versus the evidence)
The timeline (05:56:25Z) says "SF-1/SF-2 passed (inputs read)". This is the **human's note**, cited, not repeated as fact. The evidence supports SF-1 (whole-file String read) only by inference (the failure type changed to heap exhaustion and the 12g trace is in `consolidate`, after the load returned) and gives **no evidence for SF-2** (streaming write): `er-out` is empty in every run. See `../local-v3-n100000/scalability-finding-SF-3.md`.

## Conclusion
- **Measured:** single-JVM `ResolveCli` failed with `OutOfMemoryError: Java heap space` at -Xmx8g (426 s) and at -Xmx12g (744 s) on 5,995,333 candidates. No 20g result exists.
- **Human decision (recorded as such, work order P16-CS4-X1):** single-JVM `ResolveCli` needs more than 12 GB at n100000; the fix is distributed or partitioned ER and is out of scope for this project; the integrated real-data run stays at n10000.
- **Interpretation:** the two data points show that a larger heap delays but does not remove the failure; they do not give the heap that would suffice.

## Threats to validity and limitations
- One run per configuration, no repeat; laptop, other software possibly running; MemFree figures, not exact "available" memory; Windows file cache and Defender not recorded.
- The 12g run is the only complete HEAP-SENSITIVITY observation; the 20g attempts are incomplete by the human's choice and carry no information on the code.
- Timeline timestamps are the human's hand-written record, with one stamp (09:59:17Z) that disagrees with the machine-written `timings.tsv`; `timings.tsv` is used here.
- No GC log or heap dump; the phase is known only for the 12g run (stack trace).
- Says nothing about EMR.
