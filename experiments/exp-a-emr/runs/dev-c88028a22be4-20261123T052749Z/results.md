# Experiment A (EMR), final run dev-c88028a22be4-20261123T052749Z: FAILED at the ER step, scale-out measured

Label: **REAL-DATA (EMR)**, partial. Status: **FAILED** (execution), **elasticity gate PARTIALLY MET**.
Measured facts and interpretation are separated. Every number cites a frozen raw file under `raw/` (paths relative to this directory; checksums in `raw/SHA256SUMS`; 45 files were frozen locally and verified with `sha256sum -c` and against the `.ops/` sources, of which 44 are committed: `plan-session/plan.tfplan` is kept only in `.ops/` (human-local) and is not committed by design, see section 7, last bullet "Verification on a fresh clone"). Times in the JSON are local time UTC-6 (offset `-06:00`) unless marked Z.

## 1. Identity

| Item | Value | Source |
|---|---|---|
| Commit | c88028a22be459522235406e45b1e470d54d7190 | `raw/dev/experiments/exp-a-emr-c88028a22be4-20261123T052728Z/run-record.env` (`commit=`) |
| Environment, region | dev, us-east-1 | run-record.env (`environment=`, `region=`) |
| Execution | dev-c88028a22be4-20261123T052749Z, state machine `scholarchain-dev-bounded-pipeline` | `raw/dev/pipeline-dev-c88028a22be4-20261123T052749Z/pipeline-evidence.env` |
| Pipeline run ID | pipeline-dev-dblp-2026-11-01-c88028a22be4-20261123T052749Z | pipeline-evidence.env |
| Dataset snapshot | dblp-2026-11-01; subset rule dblp-subset-v1 (`RAW_SUBSET_PREFIX=.../subset/dblp/snapshot_date=2026-11-01/subset_rule=dblp-subset-v1/`); size n10000 | pipeline-evidence.env (`dataset_snapshot=`, `param=RAW_SUBSET_PREFIX`, `size=`) |
| Enrichment snapshot | OpenAlex, Crossref, ORCID all 2026-11-16 | pipeline-evidence.env (`param=SNAPSHOT_*`) |
| Hadoop run ID | run:v1:8153fe37ecf99b60c14f1cc326ab1ab4 | pipeline-evidence.env (`size=`) |
| ER policy | er-policy-v2, decided-at 2026-11-18T00:00:00Z, heap 8g | pipeline-evidence.env (`param=ER_POLICY`, `ER_DECIDED_AT`, `ER_HEAP`) |
| Config version, scope | cfg-v1, bounded | pipeline-evidence.env |
| Manifest | `experiments/exp-a-emr/exp-a-emr.manifest`, sha256 284c0ad7d189a19cee2ae7dd410dd345fa3cde8424c2b243a266429850b52ea2 (equal to the approved sha256) | run-record.env (`manifest_sha256`, `approved_manifest_sha256`) |
| Approved limits | estimated cost USD 1.20, EMR instances 5, clients 0 | run-record.env (`limit_*`) |
| Approval ref | docs/agent-runs/phase-15/human-gate.md#s1-exp-a-emr | run-record.env |
| Experiment record window | 2026-11-23T05:27:28Z to 05:56:21Z | run-record.env (`start_utc`, `end_utc`); `status=FAILED`, `failed_step=1:pipeline`, `step_1_start_exit=5` |
| Execution window | started 2026-11-22T23:28:14.657-06:00, stopped 23:55:56.238-06:00 (= 05:28:14Z to 05:55:56Z, 1,661.6 s from those two stamps). Two durations, two definitions: **1661.6 s = Step Functions execution duration (startDate to stopDate, `pipeline-evidence.env`)**; **1679 s = run-experiment polling elapsed (human-stated definition, D-40 item 2; `raw/S1/timeline.txt`, the line "EMR exec FAILED after 1679s", stamped 05:58:38Z)** | `pipeline-evidence.env` (`started=`, `stopped=`); `raw/S1/timeline.txt` lines 8-10 |
| Error | `ScholarChainPipelineFailed` | pipeline-evidence.env |

Timestamp synchronisation: the CloudWatch, EMR and Step Functions stamps carry an explicit `-06:00` offset, the script and controller logs are UTC (Z); both map onto the same instants (e.g. Hadoop step start 23:33:20.912-06:00 in `raw/S1/emr-H-steps.json` equals 05:33:20.9Z in the controller log `raw/S1/hadoop-step-log/controller.gz`).

## 2. Cluster H configuration (`raw/S1/emr-H-describe.json`, `raw/S1/sm-final.json`)

- Cluster `j-07803871UKTSN4Y3H192`, name scholarchain-dev-bounded-pipeline-h, release emr-7.14.0, Hadoop 3.4.2 (only application listed), AZ us-east-1a, bootstrap action scholarchain-bootstrap.
- Primary: 1 x m5.xlarge on-demand. Core: `RequestedInstanceCount` 2 (initial), m5.xlarge on-demand, two 32 GB gp2 EBS volumes each (`InstanceGroups`).
- Managed scaling policy: `MinimumCapacityUnits` 2, `MaximumCapacityUnits` 4, `MaximumCoreCapacityUnits` 4, `MaximumOnDemandCapacityUnits` 4, `UnitType` Instances (`raw/S1/sm-final.json`, key `ManagedScalingPolicy.ComputeLimits`; the describe-cluster JSON does not carry the policy). Scale-down behaviour TERMINATE_AT_TASK_COMPLETION; `AutoTerminate` false; `StepConcurrencyLevel` 1.
- Timeline: created 2026-11-22T23:28:14.818-06:00, ready 23:32:34.027, ended 23:55:13.924 (state TERMINATED, reason USER_REQUEST); `NormalizedInstanceHours` 40.

## 3. Hadoop step: COMPLETED on real data

- Step `hadoop-n10000` (`s-060880614X7XDU3WO4O4`): COMPLETED; start 23:33:20.912-06:00, end 23:48:49.147-06:00 (`raw/S1/emr-H-steps.json`). The controller reports "Step succeeded with exitCode 0 and took 928 seconds" (`raw/S1/hadoop-step-log/controller.gz`, decompressed to a scratch location for reading; the frozen copy is unchanged).
- Six MapReduce jobs, each "completed successfully" (`hadoop-step-log/syslog.gz`; Running job / completed at 05:33:29-05:34:20, 05:34:22-05:35:09, 05:35:10-05:39:38, 05:39:39-05:42:36, 05:42:38-05:45:43, 05:45:44-05:48:47 Z). Job order is the order of the stage list in stdout (the job-to-stage mapping is by order, an inference).
- Counters (non-zero ones, `hadoop-step-log/stdout.gz`, JSON array of six stages, all `skipped: false`):

| Stage | Counters |
|---|---|
| dblp-extract | INPUT_RECORDS 10,000; ACCEPTED_RECORDS 10,000; MENTIONS_WRITTEN 42,032; CONFLICT_RECORDS 68; FLAGGED_RECORDS 68; DERIVED_ENTITIES_WRITTEN 76; DERIVED_ENTITY_DUPLICATES_MERGED 9,924 |
| source-normalize | INPUT_RECORDS 58,524; ACCEPTED_RECORDS 58,524; MENTIONS_WRITTEN 81,284; PROFILES_WRITTEN 39,170; DERIVED_ENTITIES_WRITTEN 8,152; DERIVED_ENTITY_DUPLICATES_MERGED 123,451 |
| identifier-keys | INPUT_RECORDS 29,354; IDENTIFIER_GROUPS_WRITTEN 22,711; IDENTIFIER_KEYS_EMITTED 106,405; IDENTIFIER_SINGLETONS 30,869; OVERSIZE_BLOCKS 1; CONFLICT_RECORDS 20; FLAGGED_RECORDS 20 |
| blocking | INPUT_RECORDS 29,354; BLOCKS_WRITTEN 37,393; BLOCK_KEYS_EMITTED 152,319; BLOCK_SINGLETONS 2,651; OVERSIZE_BLOCKS 30; OVERSIZE_BLOCK_MEMBERS_NOT_EMITTED 2,034 |
| match-candidates | INPUT_RECORDS 37,393; MATCH_CANDIDATES_GENERATED 413,699; MATCH_CANDIDATES_WRITTEN 413,699; ACCEPTED_RECORDS 413,699 |
| team-pairs | INPUT_RECORDS 29,354; TEAMS_WRITTEN 29,344; TEAMS_SINGLE_AUTHOR 951; TEAMS_NO_AUTHOR 10; PAIRS_WRITTEN 262,699; EMITTED_PAIRS 262,699; PAIRS_SAME_SOURCE_AUTHOR 9 |

All REJECTED_RECORDS, SCHEMA_FAILURE_RECORDS, MISSING_KEY_RECORDS, OVERSIZE_AUTHOR_TEAMS are 0 in every stage. These counters equal the local real-data rehearsal Hadoop counters in `experiments/A/raw/LOCAL-REHEARSAL/README.md` (same inputs); the equality is an observation, not a claim of an independent check.

## 4. Capacity time series (`raw/S1/cw-emr-H-{CoreNodesRunning,CoreNodesRequested,ContainerPending,ContainerAllocated}.json`)

Each file holds 21 datapoints, statistic Maximum, one per minute from 23:33 to 23:53 (-06:00). The datapoints in the files are not in time order; they were sorted by timestamp by `tools/plot_capacity.py` (full table: `capacity-series.tsv`; figure: `capacity-over-time.png` / `.svg`).

| Time (-06:00) | CoreNodesRunning | CoreNodesRequested | ContainerPending | ContainerAllocated |
|---|---|---|---|---|
| 23:33 | 2 | 2 | 0 | 0 |
| 23:34 | 2 | 2 | 6 | 7 |
| 23:35 | 2 | 2 | 8 | 5 |
| 23:36 | 2 | 2 | **208** | 7 |
| 23:37 | 2 | **4** | 154 | 7 |
| 23:38 | 2 | 4 | 110 | 6 |
| 23:39 | 2 | 4 | 60 | 10 |
| 23:40 | **3** | 4 | 186 | 15 |
| 23:41 | **4** | 4 | 155 | 15 |
| 23:42 | 4 | 4 | 86 | 12 |
| 23:43 | 4 | 4 | 172 | 15 |
| 23:44 | 4 | 4 | 141 | 15 |
| 23:45 | 4 | 4 | 76 | 12 |
| 23:46 | 4 | 4 | 186 | 15 |
| 23:47 | 4 | 4 | 155 | 15 |
| 23:48 | 4 | 4 | 94 | 12 |
| 23:49 | 4 | 4 | 22 | 12 |
| 23:50 | 4 | **2** | **0** | 0 |
| 23:51 | 4 | 2 | 0 | 0 |
| 23:52 | 4 | 2 | 0 | 0 |
| 23:53 | 4 | 2 | 0 | 0 |

Measured facts, checked against the JSON:

- ContainerPending first rose above 0 at 23:34 (6) and 8 at 23:35, and reached 208 at 23:36 (0 at 23:33). The human's "0 to 208 at 23:36" is confirmed as the peak and first big jump; the small 6 and 8 at 23:34-23:35 precede it.
- CoreNodesRunning went 2 to 3 at 23:40 and to 4 at 23:41. Confirmed.
- CoreNodesRequested went 2 to 4 at 23:37 (three minutes before Running reached 3). Not mentioned in the human's summary; it is in the JSON.
- ContainerPending is 0 from 23:50 and stays 0 through 23:53. Confirmed. ContainerAllocated is also 0 from 23:50.
- CoreNodesRunning stays 4 from 23:41 through 23:53, the last datapoint (no datapoint after 23:53 exists in the export). CoreNodesRequested falls back to 2 at 23:50 (a scale-in request), but CoreNodesRunning never fell below 4 in the exported window.
- **Discrepancy on the termination time.** The human states termination at 23:53. The raw files give: the Step Functions state `TerminateClusterHAfterFailure` entered at 23:52:56.570-06:00 (`raw/S1/exec-history-final.json`, event id 34); the core instance group `EndDateTime` 23:54:11.103-06:00 and the cluster `EndDateTime` 23:55:13.924-06:00 (`raw/S1/emr-H-describe.json`). 23:53 is the last CloudWatch datapoint and the minute in which termination was initiated, not the recorded end time. The conclusion (no scale-in of Running before termination) is unchanged.

Conclusions:

- Scale-out: **MEASURED** (Running 2 to 3 to 4, Requested 2 to 4, driven by pending containers, within the managed scaling limits min 2 / max 4).
- Scale-in: **NOT measured**. Only the request fell (Requested 4 to 2 at 23:50, interpretation: managed scaling's scale-in decision after pending reached 0); no decrease of CoreNodesRunning is in the data, and the cluster was terminated (initiated 23:52:56) before the instances were removed (interpretation: termination fell inside the scale-in delay).

## 5. ER step failure (incident 15-INC-03)

- Step `er-n10000` (`s-02166851CDLPU0FPKIRP`): FAILED, "Unknown Error." in the step record; start 23:51:57.984-06:00, end 23:52:06.134-06:00, i.e. 8.2 s (`raw/S1/emr-H-steps.json`). It started 3 min 8 s after the Hadoop step ended (23:48:49), when pending containers were already 0 (from 23:50 in the CloudWatch series).
- `raw/S1/er-step-log/stderr` (uncompressed copy; a `.gz` copy is also frozen): `Exception in thread "main" java.lang.UnsupportedClassVersionError: scholarchain/er/cli/ResolveCli has been compiled by a more recent version of the Java Runtime (class file version 61.0), this version of the Java Runtime only recognizes class file versions up to 52.0`, then `ER-STEP FAIL: ResolveCli exited 1 (1 usage or input error, 3 written with record errors)` and `Command exiting with ret '1'`.
- Interpretation (the human's D-38 diagnosis, consistent with the log): ResolveCli is class file 61 (Java 17) and was run by the default `java` on PATH, which is Java 8 (class file 52). The Hadoop step ran under the EMR step runner (`JAVA_HOME=/etc/alternatives/jre` in `hadoop-step-log/controller.gz`) and was unaffected. The Step Functions state `ErStep` failed (event 29 TaskFailed 23:52:56.554) and the pipeline went to `TerminateClusterHAfterFailure` then `FailPipeline` (`raw/S1/exec-history-final.json`).
- Fix status per D-38: "fixed, not re-validated on EMR" (`infra/terraform/modules/emr/files/er-step.sh`, outside this experiment). No rerun is part of this evidence.

## 6. What did not run

Spark analytics (cluster S), the loaders (Neptune, DynamoDB, S3 Vectors) and the AWS query demo did not run: the execution ended at `FailPipeline` after the ER failure (`raw/S1/exec-history-final.json`, event 40 FailStateEntered FailPipeline, event 41 ExecutionFailed). The state-machine definition is `raw/S1/sm-final.json`. No ER output and no Spark output exists for this execution. The cleanup record names a second EMR cluster `j-02513402H4V0FTJO20OC` (`raw/dev/cleanup-20261123T055909Z/cleanup-report.txt`, line 6); its role is not documented in the frozen run evidence (UNKNOWN here).

## 7. Teardown (`raw/dev/cleanup-20261123T055909Z/`)

- Session teardown plan: `destroy=158` (`plan-session/plan-manifest.env`); apply: "Apply complete! Resources: 0 added, 0 changed, 158 destroyed." (`plan-session/apply.log`, line 621), `terraform_exit=0`, applied 2026-11-23T06:18:29Z (`plan-session/apply-record.env`). The session timeline records "teardown done: 158 destroyed; direct checks run" at 06:47:21Z (`raw/S1/timeline.txt`). Data tier retained by design (four S3 buckets, ECR, KMS key, two secrets; `cleanup-report.txt` REMAINS lines).
- `cleanup-report.txt` contains 168 `UNEXPECTED` lines: 2 `emrcluster` lines ("EMR cluster is not terminated (state=)", with an empty state) and 166 `tagged` lines. Per D-38 these are stale entries of the resource-tagging index for resources that are already deleted, and the human's direct checks found no Neptune, VPC, endpoints, ALB, instances, volumes or ENIs, EMR clusters j-07803871UKTSN4Y3H192 and j-02513402H4V0FTJO20OC TERMINATED, ECS cluster INACTIVE. **The direct-check outputs themselves are not among the frozen raw files** (the timeline records only that they were run); the only frozen independent evidence is `raw/S1/emr-H-describe.json` (cluster H State TERMINATED, EndDateTime 23:55:13.924-06:00). The 168 are therefore not counted as leftovers on the human's authority, and this is stated as a limitation.
- `plan-session/plan.tfplan` (a binary Terraform plan holding a state copy) was scanned for credential patterns and none were found; account ID, ARNs and cluster IDs appear and are permitted. It is kept only in `.ops/` (human-local) and is not committed by design (`.gitignore` excludes `*.tfplan` because the file embeds a state copy). Its hash is nonetheless listed in `raw/SHA256SUMS` (line 36) and in `plan-session/plan.sha256`, so the local copy can be verified against them.
- Verification on a fresh clone: from `raw/`, run `sha256sum -c --ignore-missing SHA256SUMS`. Expected: 44 lines `OK`, no `FAILED`, and no line for `plan.tfplan` (skipped because the file is absent). On the human's machine with `.ops/` evidence present, the plain `sha256sum -c SHA256SUMS` gives 45 `OK`.

## 8. Cost (as recorded; not computed here)

`raw/S1/timeline.txt` line 14 (2026-11-23T21:27:37Z): "Nov23 usage 1.0038 = credit; session ~1.00 (cap 2.00); gross ~28.2 (ceiling 30.06); out-of-pocket 0". Approved experiment bound was USD 1.20 (run-record.env). The figure is a human-entered note, not a billing export; no billing file is frozen.

## 9. Elasticity gate and limitations

**Gate "one scale-out and one scale-in": PARTIALLY MET.** One scale-out is measured (Section 4). The scale-in is not: CoreNodesRunning stayed at 4 until termination, so no scale-in of running nodes was observed.

Limitations and threats to validity:

1. Scale-in not measured (above). Only the requested-count drop at 23:50 is observed.
2. The scale-out was triggered by the Hadoop MapReduce step (ContainerPending up to 208), not by a Spark workload, and happened on a failed execution; the ER, Spark and loader stages never ran.
3. CloudWatch resolution is 60 s, statistic Maximum; sub-minute dynamics are not visible. The export ends at 23:53, before the recorded termination end (23:54:11 and 23:55:13).
4. Single run, n10000 only, no repetition; no comparison to a fixed-size cluster, so no speed-up claim is made. The Hadoop counters match the local rehearsal, but the Hadoop duration (928 s) is not compared to the local one here.
5. EMR direct-check evidence for teardown is not frozen (Section 7).
6. The ER failure is a defect in the step launcher, not a property of the system's scaling; it is retained as a negative result and was not retried or tuned within this experiment.
7. Cost figures are a human note, not an exported bill.

## 10. Reproduce the figure

```
python experiments/exp-a-emr/tools/plot_capacity.py \
  --raw-dir experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1 \
  --out-dir experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z
```

Reads only the four `cw-emr-H-*.json` files; writes `capacity-over-time.png`, `capacity-over-time.svg`, `capacity-series.tsv`. Libraries: Python 3.13.5, matplotlib 3.10.6 (Agg backend). Self-test: `python experiments/exp-a-emr/tests/test_plot_capacity.py`.
