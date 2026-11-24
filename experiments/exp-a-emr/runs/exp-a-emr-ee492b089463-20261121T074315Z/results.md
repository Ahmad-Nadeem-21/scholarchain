# Experiment A (EMR), earlier attempt exp-a-emr-ee492b089463-20261121T074315Z: FAILED (incident 15-INC-02)

Label: **REAL-DATA (EMR) attempt, FAILED, retained as a negative result.** It is never discarded and never merged with the final run (`../dev-c88028a22be4-20261123T052749Z/results.md`). Raw files are frozen under `raw/` (6 files, `raw/SHA256SUMS`, verified with `sha256sum -c` and against the `.ops/` sources).

## Facts (each from a frozen file)

| Item | Value | Source |
|---|---|---|
| Commit | ee492b08946348ef66a6d22618518e3246c00bf4 | `raw/dev/experiments/exp-a-emr-ee492b089463-20261121T074315Z/run-record.env` |
| Region | us-east-1 | run-record.env |
| Manifest sha256 (equal to approved) | 23a90fbb98144ef664ebf0debc4d5a44cb2070cbcd008dd6a803aa27c8e3d7ef | run-record.env (`manifest_sha256`, `approved_manifest_sha256`) |
| Start / end | 2026-11-21T07:43:15Z / 07:52:09Z | run-record.env (`start_utc`, `end_utc`) |
| Result | `status=FAILED`, `failed_step=1:pipeline`, `step_1_start_exit=5` | run-record.env |
| Pipeline execution | ended FAILED with `error=ScholarChainPipelineFailed`, "elapsed=479s" at the last poll | `raw/dev/experiments/exp-a-emr-ee492b089463-20261121T074315Z/step-1-pipeline.log` (tail) |
| Deployment verify | status FAIL (verified 2026-11-21T07:40:36Z) | `raw/S1/dev-ee492b089463-20261121T074035Z.md`, `raw/S1/deploy-verify.log` |
| Root cause recorded by the human/agents | "hadoop step got MainClass as first arg (jar manifest Main-Class + step MainClass) -> 'unknown stages'. Decision: teardown." (2026-11-21T08:21:39Z) | final run's `raw/S1/timeline.txt` lines 3-6 (`experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/timeline.txt`); also "S6 EMR execution FAILED after 479 s" |
| State machine check | `raw/S1/state-machine-check.txt` (64 bytes, as collected; holds a fragment of the check output; the timeline records "state machine check 4/4 OK") | file and timeline line 3 |

Cause (15-INC-02): the Hadoop jar manifest has `Main-Class`, and the EMR step additionally passed a MainClass, so the class name became the first argument and the Hadoop pipeline rejected the stages as unknown. The root-cause statement is taken from the timeline; the Hadoop step's own EMR logs were not copied for this attempt (`step-1-pipeline.log`: "EMR step logs were not copied (status FAILED ...)"). The fix (template without `mainClass`) was proven locally and used in the final run (`experiments/A/raw/LOCAL-REHEARSAL/README.md`, "Fix proven locally"); the final run's Hadoop step then COMPLETED.

## What did not run / not frozen

Hadoop produced no output, so ER, Spark, loaders and the query demo did not run. The pipeline evidence directory of this attempt (`.ops/dev/pipeline-dev-ee492b089463-20261121T074337Z/`) and the Step Functions history were not in the frozen set requested by the work order and are not copied; no capacity time series or cost figure is frozen for this attempt. Elasticity: no scale-out or scale-in is claimed or measured here.
