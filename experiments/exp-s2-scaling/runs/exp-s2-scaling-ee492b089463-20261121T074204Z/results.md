# exp-s2-scaling, run exp-s2-scaling-ee492b089463-20261121T074204Z: flat, no-load ECS observation (NO scaling event)

Label: **REAL-DATA (AWS dev, ECS observation; no EMR data)**, observation only. This is NOT an elasticity result. Raw files are frozen under `raw/` (148 files, `raw/SHA256SUMS`, verified with `sha256sum -c` and against the `.ops/` sources). Paths below are relative to `raw/dev/experiments/exp-s2-scaling-ee492b089463-20261121T074204Z/`.

## What was measured

Read-only samples every 30 s of `ecs describe-services` and Application Auto Scaling `describe-scaling-activities` for the three ECS services of cluster `scholarchain-dev-bounded` (`scaling-evidence-1/meta.env`).

| Item | Value | Source |
|---|---|---|
| Commit | ee492b08946348ef66a6d22618518e3246c00bf4 | `scaling-evidence-1/meta.env` |
| Region, environment | us-east-1, dev | `manifest-copy.manifest`; `step-1-scaling-evidence.log` (`target account=529607358843 region=us-east-1`) |
| Designed samples | **467** (`duration_s=14000`, `interval_s=30`) | `meta.env`; `step-1-scaling-evidence.log` (`samples=467`) |
| Captured samples | **72**, numbered 001-072, all `OK` | `scaling-evidence-1/index.tsv` (72 data rows, status column OK, none with an error); 72 `sample-NNN-ecs-describe-services.json` and 72 `sample-NNN-scaling-activities.json` files |
| First / last sample | 2026-11-21T07:42:14Z / 08:21:51Z (about 39.6 minutes) | `index.tsv` rows 001 and 072 |
| Started | 2026-11-21T07:42:10Z | `meta.env` (`started_utc`) |

Why only 72 of 467: the session was torn down at the decision recorded in `experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/timeline.txt` ("2026-11-21T08:21:39Z S6 root cause ... Decision: teardown."), 12 s before sample 072 (08:21:51Z). The collector's own log stops at `scaling-sample-071 OK` (`step-1-scaling-evidence.log`, the last check line; sample 072 is in the index and files). The collector therefore did not run to its designed 467 samples; the remaining 395 samples were never taken. The cause of the stop of the collector itself (teardown or terminal closed) is not recorded in the raw files: UNKNOWN.

## Observed counts (all 72 samples)

Computed over the 72 `*-ecs-describe-services.json` files (`desiredCount`, `runningCount`, `pendingCount` per service):

| Service | desired / running / pending | Samples |
|---|---|---|
| scholarchain-dev-bounded-api | 1 / 1 / 0 | 72 of 72 |
| scholarchain-dev-bounded-embedding-worker | 0 / 0 / 0 | 72 of 72 |
| scholarchain-dev-bounded-embedder | 0 / 0 / 0 | 72 of 72 |

All 72 `ecs-describe-services` files are byte-identical to each other (one distinct sha256), and all 72 `scaling-activities` files are byte-identical to each other (one distinct sha256). So the observed state never changed: api 1/1, worker 0/0, embedder 0/0 throughout.

Scaling activities in every sample: three historical activities for the api service, each "Setting desired count to 1." with cause "minimum capacity was set to 1", dated 2026-11-10 22:36 -06:00, 2026-11-11 17:23 -06:00 and 2026-11-21 01:18:23-06:00 to 01:20:05-06:00 (= 07:18-07:20Z, before sampling began at 07:42Z), e.g. `scaling-evidence-1/sample-072-scaling-activities.json`. These are apply-time minimum-capacity settings, not load-driven scaling. No activity falls inside the sampling window.

## Interpretation

- No scaling event happened: no desired-count change, no scale-out, no scale-in in the window.
- No load reached the embedder (desired 0 throughout) because the 2026-11-21 pipeline failed at the Hadoop step (incident 15-INC-02; see `experiments/exp-a-emr/runs/exp-a-emr-ee492b089463-20261121T074315Z/results.md`), so there was nothing to embed and no embedding queue load. The api service was at its configured minimum (1).
- This evidence therefore shows only the idle baseline. It does not support or contradict any elasticity claim for ECS.

## Limitations

1. 72 of 467 samples (15.4 %); the window covers about 40 minutes of the planned 14,000 s.
2. No load generator ran against the services in this window (no load-test file is part of this run).
3. The sampling caller was the read-only ops role (`caller_arn` in `meta.env`); nothing was written to AWS.
4. This session's stack was torn down on 2026-11-21 (`raw/S1/timeline.txt`); the later final run (2026-11-23) did not run this collector, so there is no ECS scaling observation for it.
