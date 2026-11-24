# Experiment A/B REAL-DATA LOCAL scaling-with-load run, n100000 (human-run, unattended)

Label: **REAL-DATA (LOCAL)**. This is scaling-with-load evidence on the human's Windows host. It is NOT cloud elasticity, NOT EMR evidence, and must never be mixed with `experiments/A/raw/S1/` or the exp-a-emr results. No AWS call, no model call. Prepared by experiment-engineer under D-39 B2 (`docs/agent-runs/phase-15/decisions.md`). **Not run in the preparing session. No result exists yet.**

## 1. What it runs (identical settings to the n10000 rehearsal except the size)

Source of the n10000 settings: `experiments/A/raw/LOCAL-REHEARSAL/commands/commands.md` (Hadoop argv, ER command), `commands/run-spark-v2.sh` (Spark launch, heap, env), `spark-v2/n10000.v2.json` (v2 settings, venue/topic/institution wired), `hadoop/hadoop-argv.txt`.

| Stage | n10000 (rehearsal) | n100000 (this run) |
|---|---|---|
| Hadoop, 6 stages in one `HadoopPipeline.runCli` call (LocalJobRunner, via `sbt hadoop/Test/runMain scholarchain.hadoop.PipelineCliRun`, forked test JVM `-Xmx4g` from `build.sbt:106`) | argv of `hadoop/hadoop-argv.txt` (64 tokens), split.maxsize 1048576, 4 reducers per stage | same 64-token argv; only the DBLP/enrichment input paths (`n100000`), run ID and output root differ |
| ER: `scholarchain.er.cli.ResolveCli`, `er-policy-v2`, deterministic, no LLM, `-Xmx8g`, decided-at `2026-11-18T00:00:00Z`, attempt 1 | same | same (code-version = HEAD at run time) |
| Spark v2: `SparkAnalytics` through `.ops/rehearsal/Launcher.java`, `-Xmx8g`, `local[4]`, shufflePartitions 24, the same 10 `SCHOLARCHAIN_*` variables, same windows 2015-2018, 2019-2023, 2015-2023 | `n10000.v2.json` | same JSON with the n100000 paths (`size=n100000`, new checkpoint dir) |

Inputs (all exist; verified by experiment-engineer 2026-11-23, DBLP subset and openalex works sha256 equal the `.sha256` files and `datasets/dataset-manifest.yaml:392`):

- `datasets/.work/subset/ds-db-net-core-2015-2023/n100000/dblp-subset.xml` (58,554,170 bytes, sha256 `fe9f970e...6875`; subset rule `dblp-subset-v1` per the dataset manifest lines 340-404; 100,000 works)
- `datasets/.work/enrichment-sized/{openalex,crossref,orcid}/size=n100000/*.jsonl.gz` (openalex-works 52,372,495 B, openalex-authors 14,646,272 B, crossref-works 11,086,489 B, orcid-records 948,025 B; source retrieved 2026-11-16T06:37:41Z per `openalex-works.jsonl.gz.provenance.json`, snapshot label E = 2026-11-16)
- `datasets/.work/dblp/dblp.dtd`
- Built jars (present, not rebuilt by the script): Hadoop `modules/hadoop/target/scala-3.3.6/scholarchain-hadoop-0.1.0.jar` (modified Nov 22 21:48, newer than the n10000 Hadoop run of Nov 21; the Hadoop stage actually runs from sbt test classes, as in the rehearsal), ER `modules/entity-resolution/target/scala-3.3.6/scholarchain-entity-resolution-0.1.0.jar` (Nov 18), Spark `scholarchain-spark-analytics-0.1.0.jar` (Nov 22 21:48).
- Rehearsal helpers that already exist locally (git-ignored): `.ops/rehearsal/Launcher.java`, `.ops/rehearsal/spark-cp.txt`. The script refuses to start if either is missing.

Differences from the n10000 rehearsal that the human should know (recorded in `evidence/environment.txt` and `jar-sha256.txt`, so the comparison can state them):

1. HEAD is now `c88028a...` (the n10000 runs used `0504839...` with uncommitted fixes). The checkpoint-size-estimate, optional-oversize-teams and template-wiring fixes are in the HEAD tree. `git status --short` is recorded.
2. New run ID `run:v1:4aa8f6e3e320cc57f0fe0df0f6db8d4a` (first 32 hex of `sha256("scholarchain-local-n100000-2026-11-23")`), directory `run_v1_4aa8f6e3e320cc57f0fe0df0f6db8d4a`. Run IDs differ per size by design.
3. The ER stage copies the Hadoop outputs into `er-in/` exactly as the rehearsal did (er-step.sh does the same on EMR).
4. Hadoop per-stage durations: the CLI prints only the total (`CLI-RESULT elapsedMs`). The script records `_SUCCESS` mtimes per stage (`hadoop-stage-success-mtimes.tsv`); stage duration = difference of consecutive ends, the first stage from the `hadoop start` timestamp (includes sbt start-up, so the first stage is overstated by the sbt launch time).

## 2. Run it (copy-paste, Git Bash, nothing else heavy running)

```bash
cd /c/Users/konum/Documents/scholarchain
bash -n experiments/A/local-n100000/run-n100000.sh && echo SYNTAX_OK
nohup bash experiments/A/local-n100000/run-n100000.sh > .ops/n100000-driver.out 2>&1 &
```

Watch (optional, read-only): `tail -f .ops/n100000-driver.out` and `cat .ops/rehearsal-n100000/timings.tsv`.

What the script does, in order (`experiments/A/local-n100000/run-n100000.sh`, single source of truth, literal paths at its top):

1. Preflight: refuses if `.ops/rehearsal-n100000/` already exists (new run directory, the n10000 outputs under `.ops/rehearsal/` are never touched), if any input/jar/helper is missing, if the `java` on PATH is older than major version 17 or its version cannot be read (major parsed like `java_major` in `infra/terraform/modules/emr/files/er-step.sh`: 1.8.0_x is 8, "17" is 17, 17.0.x is 17, 21-ea is 21; a clear REFUSE message names the cause), or if less than 100 GB is free (or the `df -Pk` free-space value cannot be parsed: it then refuses with a message, it never aborts silently). Nothing is written before it passes.
2. Writes `evidence/environment.txt` (git HEAD, `git status --short`, java, free disk, MemTotal/MemFree, nproc), `jar-sha256.txt`, `input-verify.txt` (sha256 -c of the five inputs).
3. Hadoop six stages -> `logs/hadoop-run.log`. Hadoop writes `<output-root>/run=<RUNSEG>/<stage>/` (the `run=` prefix is part of the directory name, as in the n10000 layout). Then a layout check (`hadoop-layout-check` in `exit-codes.tsv`, `logs/hadoop-layout-check.log`) confirms the directories ER and Spark read exist (`dblp-extract/works|venues`, `source-normalize/works|profiles|venues|institutions|topics`, `match-candidates/match-candidates`, `team-pairs/teams|pairs`; `team-pairs/oversize-teams` is optional); if one is missing it records a failure and ER and Spark are SKIPPED.
4. ER ResolveCli `er-policy-v2` -> `logs/er-run.log`; outputs copied to `curated/.../entity-resolution/`.
5. Spark v2 -> `logs/spark-run-v2.log`.
6. Every stage: stdout and stderr to its log file; `timings.tsv` (epoch seconds and UTC start/end per stage and `whole-run`); `exit-codes.tsv` (a stage that fails stops the chain, later stages are written `SKIPPED`; a failure is a result, keep it, do not rerun over the same directory).
7. Final step (runs even after a failure): copies logs, argv, settings, `er-summary.json`, Spark `run-stats.json`, `run-metrics.json`, `run-manifest.json`, the run pointer and `hadoop-stage-success-mtimes.tsv` into `.ops/rehearsal-n100000/evidence/`, writes `disk-usage-kib.txt`, `outputs.sha256` (sha256 of every output file under `curated/`) and `evidence/SHA256SUMS` (all evidence files).

When it prints `DONE`, paste back to the orchestrator: the whole of `.ops/n100000-driver.out`, `timings.tsv` and `exit-codes.tsv` (or just say the run is done; the evidence directory is plain text and small, except the logs). experiment-engineer then copies `evidence/` into `experiments/A/local-n100000/raw/` with `cp -p` (no edits) and fills `comparison.md`. Do not edit anything under `.ops/rehearsal-n100000/`.

If a stage is killed or the machine sleeps: leave the directory as it is, tell the orchestrator, and use a new `RUNROOT`, `RUNID` and `RUNSEG` for a repeat (new run, old one kept as a failed run). Do not change heap, partitions or any other setting to make it fit; an out-of-memory at 8g is a result.

## 3. Expected disk and memory (ESTIMATES, not measurements)

Basis (measured, n10000, `du -sh` of the human's `.ops/rehearsal/` run on 2026-11-23; these sizes are not in the committed evidence, they were read from the local directory by experiment-engineer): Hadoop stage outputs 859 MB (blocking 98, dblp-extract 61, identifier-keys 23, match-candidates 358, source-normalize 151, team-pairs 168 MB), ER outputs 822 MB (`decisions.jsonl` 861,557,580 B per `LOCAL-REHEARSAL/README.md:56`), `er-in` 489 MB, Spark v2 graph output 190 MB. Spark shuffle at n10000: 4,553,560,364 bytes read and 4,532,782,470 bytes written over 1,553 stages (`spark-v2/run/run-metrics.json:311-316`). Heaps: Hadoop forked JVM `-Xmx4g` (`build.sbt:106`), ER `-Xmx8g` and Spark `-Xmx8g` (`LOCAL-REHEARSAL/README.md:22-23`, `commands/run-spark-v2.sh`). ER in-memory note: `infra/terraform/modules/emr/files/er-step.sh:27` (about 4-5 GB typical at the 100k size, `-Xmx` allowed 4g to 10g).

Scaling assumption: the 100k inputs are 10x the works (100,000 vs 10,000 DBLP records; 58,554,170 vs 5,859,408 bytes = 9.99x). Sizes and shuffle volumes are assumed roughly linear in works (x10) for the lower bound. Blocking, candidate generation and the graph algorithms may grow faster than linearly (candidate pairs, components, iterations), so a 2x to 5x margin on the upper bound is assumed; this is an assumption, not a measurement.

| Item | n10000 measured | n100000 lower (x10) | n100000 planning upper |
|---|---|---|---|
| Hadoop outputs | 0.86 GB | ~8.6 GB | ~25 GB |
| `er-in` copy | 0.49 GB | ~4.9 GB | ~15 GB |
| ER output (x2: `er-out` and the copy under `curated/`) | 0.82 GB x2 | ~16 GB | ~40 GB |
| Spark graph output | 0.19 GB | ~1.9 GB | ~6 GB |
| Spark shuffle scratch (java temp dir on `C:`, mostly freed per stage; cumulative write, not peak) | 4.5 GB cumulative | ~45 GB cumulative | ~150 GB cumulative |
| Persistent total | ~2.4 GB | ~32 GB | ~90 GB |

The script requires 100 GB free at start (the drive had about 1.4 TB free on 2026-11-23). Memory: the host reports MemTotal 32,976,056 kB (about 31.4 GiB, 14 logical CPUs; `/proc/meminfo`, `nproc`, experiment-engineer 2026-11-23). The stages run one after another: Hadoop sbt (forked 4g + sbt client JVM), ER 8g max (4-5 GB expected), Spark 8g max plus off-heap and Spark local-mode overhead; peak at most about 10-12 GiB of the 31.4 GiB, so no stage should hit physical memory limits if nothing else heavy runs. The Spark heap of 8g is kept identical to n10000 on purpose; whether 8g suffices at 100k is unknown (10x data, driver-resident graph algorithms) and a failure is a legitimate result. Expected wall time (ESTIMATE, linear x10 from measured 132.7 s Hadoop CLI and 527 s Spark, `README.md:21,25`; ER not timed at n10000): Hadoop about 25-60 min, ER about 10-60 min (unknown), Spark about 1.5-5 h; allow 2-7 h in total. The human runs it unattended with no other heavy work on the machine; do not let the host sleep.
