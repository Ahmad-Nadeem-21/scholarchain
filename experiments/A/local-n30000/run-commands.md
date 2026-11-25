**STATUS: PREPARED, NOT RUN (human decision D-43 item 2, `docs/agent-runs/phase-15/decisions.md`, 2026-11-24).**

Reason (the human's): SF-2 predicts that the ER `decisions.jsonl` write exceeds the JVM String limit (1,073,741,823 chars) at n30000, estimated at 2.4x to 2.9x the limit (ESTIMATE, not observed; source: the ER-writing-outputs bullet below and `experiments/A/local-n100000/scalability-finding-SF-1.md`, section "Related risk SF-2"). The run would therefore add only Hadoop data that 10k versus 100k already covers. No result exists, none is claimed, and no raw data was collected. The script and the commands below are retained for reproducibility after the SF-1/SF-2 fix.

---

# Experiment A/B REAL-DATA LOCAL scaling-with-load run, n30000 (human-run, unattended)

Label: **REAL-DATA (LOCAL)**. Scaling-with-load evidence on the human's Windows host. NOT cloud elasticity, NOT EMR evidence. No AWS call, no model call. Prepared by experiment-engineer under D-41 (`docs/agent-runs/phase-15/decisions.md`). **Not run in the preparing session. No result exists yet.**

The script `run-n30000.sh` is a copy of `experiments/A/local-n100000/run-n100000.sh`. Only these things differ (proved by `diff`, see the work-order report): size `n100000` -> `n30000` in every input path and name, the run ID, the run segment, the run root (`.ops/rehearsal-n30000`), the settings file name (`n30000.v2.json`), the Spark output root and checkpoint directory (both under the new run root, size `n30000`), the driver log name, and two comment lines. Heaps (Hadoop forked JVM `-Xmx4g` from `build.sbt`, ER `-Xmx8g`, Spark `-Xmx8g`, `local[4]`, `shufflePartitions` 24), argv settings and every guard are unchanged: existing-run-directory refusal, input and jar preflight, Java >= 17 check, 100 GB free-space check, post-Hadoop layout check, SKIPPED recording after the first failed stage, and the final evidence step (runs even after a failure).

## Run identity

- `RUNID` = `run:v1:` + first 32 hex characters of `sha256("scholarchain-local-n30000-2026-11-23")` = `run:v1:c45fcd36ffcc9c23ce2602adfd5ad552`. `RUNSEG` = the same with `:` replaced by `_` = `run_v1_c45fcd36ffcc9c23ce2602adfd5ad552`.
- Derivation check: the identical rule on the string `scholarchain-local-n100000-2026-11-23` (no trailing newline, `printf '%s'`) reproduces the n100000 run ID `4aa8f6e3e320cc57f0fe0df0f6db8d4a`.
- Run root `.ops/rehearsal-n30000` (does not exist now; the script refuses to start if it does). Nothing under `.ops/rehearsal/` or `.ops/rehearsal-n100000/` is touched.

## Inputs (verified by experiment-engineer 2026-11-23, read-only)

All present under `datasets/.work/`; `sha256sum -c` on each sidecar printed OK, and each sha256 equals the one in `datasets/dataset-manifest.yaml`:

| File | Bytes | sha256 | Manifest line |
|---|---|---|---|
| `subset/ds-db-net-core-2015-2023/n30000/dblp-subset.xml` | 17,573,844 | `377922f6cacbd1f14818ae02f3519cb5dceac6ff03df2fbaa642dd73d1dffa25` | 391 |
| `enrichment-sized/openalex/size=n30000/openalex-works.jsonl.gz` | 15,778,930 | `be8bcf980f5594fd2ca2173115241a4c550408e4795b2e1e303981d3e5210b4b` | 513 |
| `enrichment-sized/openalex/size=n30000/openalex-authors.jsonl.gz` | 6,827,810 | `fc75f62d758a8097e9fe240b07e406b5e6091840a4dbb1479440ec940d496514` | 513 |
| `enrichment-sized/crossref/size=n30000/crossref-works.jsonl.gz` | 3,397,710 | `c3ff9ba6f18023f7ea84348cfba914bbc030f2b904a917b945c4c79dd920066b` | 757 |
| `enrichment-sized/orcid/size=n30000/orcid-records.jsonl.gz` | 672,676 | `2b3e1b9c76c2321f57721144da329324e0c1971b80509a591be4409e4ab4d307` | 627 |

## Run it (copy-paste, Git Bash, idle machine, no other heavy work, do not let the host sleep)

> NOT EXECUTED. Retained for reproducibility after the SF-1/SF-2 fix (D-43 item 2). Do not run it against the current ER code.

```bash
cd /c/Users/konum/Documents/scholarchain
bash -n experiments/A/local-n30000/run-n30000.sh && echo SYNTAX_OK
nohup bash experiments/A/local-n30000/run-n30000.sh > .ops/n30000-driver.out 2>&1 &
```

Watch (read-only): `tail -f .ops/n30000-driver.out` and `cat .ops/rehearsal-n30000/timings.tsv`. When it prints `DONE`, the evidence is in `.ops/rehearsal-n30000/evidence/` (13 files plus `SHA256SUMS`, same names as the n100000 evidence with `n30000.v2.json`). Tell the orchestrator; experiment-engineer then freezes it byte-for-byte into `experiments/A/local-n30000/raw/`. Do not edit anything under `.ops/rehearsal-n30000/`. If a stage fails, leave the directory as it is (a failure is a result) and use a new RUNID/RUNSEG/RUNROOT for any repeat.

## Expectation (ESTIMATES, not measurements; basis in the work-order report, D-41 item 5)

- Hadoop: expected to pass (n10000 132.7 s and n100000 1,777 s CLI elapsed; interpolation puts n30000 at several minutes to about 10 minutes).
- ER, reading inputs: the largest file `ErIo.lines` reads whole is expected at about 0.26-0.36 x 10^9 characters against the 1,073,741,823 limit (about 3.4x margin). SF-1 is not expected to recur at this size.
- ER, writing outputs: **AT RISK / expected to fail.** `ErIo.writeLines` builds all of `decisions.jsonl` in one String (`mkString`). At n10000 that file is 861,557,580 bytes (80.2% of the limit), and decisions grow roughly 3.0x to 3.6x for 3x the works, so about 2.6-3.1 x 10^9 characters is expected at n30000, 2.4x to 2.9x the limit, and also about the size of the 8 GB heap. See `experiments/A/local-n100000/scalability-finding-SF-1.md`, section "Related risk SF-2". A failure there is a result and must be kept; do not change settings to make it pass.
- Spark: runs only if ER exits 0.
