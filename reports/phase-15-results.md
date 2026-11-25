# Phase 15 results summary (pipeline and elasticity experiments)

Author: documentation-engineer, Phase 15 close (work order D, task D2, decisions D-38 and D-39). Written 2026-11-23. No AWS call was made. Every number below links to the file it was read from. Measured facts and interpretation are separated, and negative results are kept. A fact that no repository file records is written UNKNOWN. Paths are relative to this file.

Labels used: **FIXTURE**, **REAL-DATA (LOCAL)** (laptop, no AWS), **REAL-DATA (EMR)** (AWS `dev`), **REAL-DATA (AWS dev, ECS observation; no EMR data)** (exp-s2-scaling only). They are never mixed or summed ([evidence classes](../docs/evidence-classes.md); [experiment index](../experiments/phase-15-results.md)).

Primary sources:

- Decisions: [`docs/agent-runs/phase-15/decisions.md`](../docs/agent-runs/phase-15/decisions.md) (D-22 line 587, D-26 line 642, D-27 line 653, D-29 line 677, D-30 line 683, D-32 line 703, D-36 line 757, D-37 line 767, D-38 line 774, D-39 line 781). Human-owned; not edited.
- Final run: [`experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md`](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md) ("final run results"). Its raw evidence is "45 files frozen locally, of which 44 are committed" (`raw/SHA256SUMS` lists 45; `plan.tfplan` is gitignored via `*.tfplan` and is not committed). Fresh-clone check, from `raw/`: `sha256sum -c --ignore-missing SHA256SUMS`, expected 44 lines `OK`, no `FAILED`. With the local `.ops/` evidence present, plain `sha256sum -c SHA256SUMS` gives 45 `OK` ([results.md section 7, verification note](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md)). The 45-line plain check was run on the human's local tree for the earlier version of this summary; the fresh-clone 44-line check was not re-run here.
- Incidents: [15-INC-01](../docs/incidents/15-INC-01.md), [15-INC-02](../docs/incidents/15-INC-02.md), [15-INC-03](../docs/incidents/15-INC-03.md).

## 1. What was and was not achieved (one table)

| Goal | Outcome | Evidence |
|---|---|---|
| Integrated real-data run on EMR (Hadoop, ER, Spark, loaders, AWS query demo) | **Partial.** Hadoop step COMPLETED on real n10000. ER step FAILED. Spark, loaders and the demo did not run. | [final run results](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md) sections 3, 5, 6 |
| Local real-data validation before AWS spend (instructor condition) | **Done.** Hadoop, ER and Spark ran on real n10000 locally; 0 invariant failures. | [LOCAL-REHEARSAL README](../experiments/A/raw/LOCAL-REHEARSAL/README.md) |
| Elasticity gate "one scale-out and one scale-in" | **PARTIALLY MET.** Scale-out measured; scale-in not measured. | section 5 below |
| ECS scaling observation (exp-s2-scaling) | Flat, no-load observation; no scaling event. | section 6 |
| Experiments B, C, D, E, F | **Not run.** | section 7 |
| n100000 local scaling run | Prepared, **not run**. No 100k result exists. | section 7 |
| Scale target about 100,000 works | **Not met on any pipeline**; integrated run reduced to 10,000 works. | section 2 |

## 2. Scale: 10k works versus the 100k target

- Original target: a bounded DBLP subset "targeting 100k works". The instructor's reply of 2026-11-11, as recorded by the human, accepted that target and said "further cuts only if justified by measured cost or execution constraints" ([decisions.md lines 15-22](../docs/agent-runs/phase-15/decisions.md), "INSTRUCTOR RESPONSE", item 3).
- Reduction to `n10000`: D-22 decision 1 ([decisions.md:587-598](../docs/agent-runs/phase-15/decisions.md)) records the size plan and the human's statement that "the instructor allowed further reductions on that basis" (actual AWS cost after 15-INC-01). The only instructor text in the repository is the reply at decisions.md:15-22 and [`instructor-approval-2026-11-21.md`](../docs/agent-runs/phase-15/instructor-approval-2026-11-21.md); neither names the 10k reduction. The 10k reduction rests on the human's statement in D-22 and is not independently verified here. See [limitations section 9](../docs/limitations.md#9-integrated-real-data-run-reduced-to-10k-works-phase-15-d-22-decision-1).
- Measured sizes at n10000: 10,000 DBLP works in, six Hadoop stages ([final run results](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md) section 3, dblp-extract `INPUT_RECORDS` 10,000; 413,699 match candidates).
- No run at 30k or 100k exists on any platform. The local n100000 sequence is prepared only ([`run-commands.md`](../experiments/A/local-n100000/run-commands.md); the 100k column of [`comparison.md`](../experiments/A/local-n100000/comparison.md) is PENDING). No 100k result is reported here.

## 3. The final EMR run (REAL-DATA (EMR), FAILED)

Identity: commit `c88028a22be459522235406e45b1e470d54d7190`, `dev`, us-east-1, execution `dev-c88028a22be4-20261123T052749Z`, cluster `j-07803871UKTSN4Y3H192` (emr-7.14.0, managed scaling min 2, max 4) ([results.md section 1-2](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md)).

| Stage | Result | Source |
|---|---|---|
| Hadoop `hadoop-n10000` (`s-060880614X7XDU3WO4O4`) | COMPLETED, 928 s, six jobs succeeded, REJECTED_RECORDS 0 in every stage | [results.md section 3](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md); `raw/S1/emr-H-steps.json`; `raw/S1/hadoop-step-log/controller.gz` |
| ER `er-n10000` (`s-02166851CDLPU0FPKIRP`) | FAILED after 8.2 s: `UnsupportedClassVersionError`, `ResolveCli` is class file 61 (Java 17), default `java` on PATH accepts up to 52 (Java 8, per the human's diagnosis) | [results.md section 5](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md); `raw/S1/er-step-log/stderr`; [15-INC-03](../docs/incidents/15-INC-03.md) |
| Spark, loaders (Neptune, DynamoDB, S3 Vectors), AWS query demo | **Did not run** (execution went to `FailPipeline`) | [results.md section 6](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md); `raw/S1/exec-history-final.json` events 40-41 |
| Teardown | 158 destroyed, `terraform_exit=0`; data tier retained by design | [results.md section 7](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md); `raw/dev/cleanup-20261123T055909Z/plan-session/apply.log` |

Teardown evidence limits (negative result, kept): `cleanup-report.txt` has 168 `UNEXPECTED` lines (166 `tagged`, 2 `emrcluster` with empty state). D-38 calls them stale tagging-index entries and cites the human's direct checks. **The direct-check outputs are not among the frozen raw files**; the only frozen independent evidence is cluster H `TERMINATED` in `raw/S1/emr-H-describe.json` ([results.md section 7](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md)).

The Hadoop counters equal the local rehearsal counters on the same inputs (an observation, not an independent check; [results.md section 3](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md)).

The fix for the ER step (explicit Java 17 or newer, fail fast) is in the working tree and **"fixed, not re-validated on EMR"** ([15-INC-03](../docs/incidents/15-INC-03.md) status and follow-up F3; diff of `infra/terraform/modules/emr/files/er-step.sh` is uncommitted per `git status` at the start of this work). Test evidence for the fix, as reported by the orchestrator and infra-engineer (no output file for these runs was found here; [15-INC-03](../docs/incidents/15-INC-03.md) "Fix validation"): the full `scripts/tests/run-fixtures.sh` suite has **never completed end to end**. The head (1401 cases) gave 1401 PASS / 0 FAIL in two runs that stopped after `archive-upload-key-prefix` (line 2300; time limit and memory-pressure reaping; the next case was shown not to hang). A trimmed tail copy (lines 2301 to the end, including the whole er-step section after the n4 repair) gave `passed=431 failed=0`, exit 0, with 38 er-step cases. The `run-fixtures.sh` diff is additions only, from line 2401. Coverage is partitioned across runs, not one run; the full end-to-end run (15-INC-03 F2) stays OPEN. F5 (`variables.tf:74` description) is DONE in the working tree (15-INC-03).

## 4. REAL-DATA (LOCAL) rehearsal (not EMR)

All figures from [`experiments/A/raw/LOCAL-REHEARSAL/README.md`](../experiments/A/raw/LOCAL-REHEARSAL/README.md) ("What ran, in order", "Counts per stage"); raw files have `SHA256SUMS` in that directory.

| Stage | Result |
|---|---|
| Hadoop six stages, exact EMR argv, run `run:v1:8153fe37ecf99b60c14f1cc326ab1ab4` | exit 0, 132,682 ms in the CLI |
| ER `ResolveCli`, `er-policy-v2`, no LLM | 413,699 decisions, 0 errors; wall time not recorded |
| Spark v2, run `run:v1:640666acad851b6bff49e24cb06fa7b7` | COMPLETE, `invariantFailures` 0, exit 0, 527 s; Researcher 39,655; COAUTHORED_WITH 175,807 rows / 87,373 distinct pairs; Venue 254, Topic 862, Institution 7,112; summaries 9,862 |
| Loader readers over in-memory fakes (v1 run only) | FIXTURE (real inputs, deterministic dimension-8 test embedder, in-memory stores), not REAL-DATA; all exit 0; not a Neptune or S3 Vectors measurement; not repeated on v2 |

Three defects found locally before any AWS spend (README "Defects found locally"): checkpoint size-estimate overflow, oversize-teams path missing, venue/topic/institution inputs not wired. A fourth class of defect, the Hadoop `MainClass` argv problem, was found on AWS in session 2 (15-INC-02) and only its fix was proven locally. The ER Java-version defect (15-INC-03) was **not** found locally: the laptop's default `java` is 17 ([15-INC-03](../docs/incidents/15-INC-03.md) contributing factor 2).

## 5. Elasticity gate "one scale-out and one scale-in": PARTIALLY MET

Source for every number: [results.md section 4](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md), from `raw/S1/cw-emr-H-{CoreNodesRunning,CoreNodesRequested,ContainerPending,ContainerAllocated}.json` (60 s period, statistic Maximum, 21 datapoints each, times UTC-6). The sorted table is [`capacity-series.tsv`](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/capacity-series.tsv); the plot script is [`experiments/exp-a-emr/tools/plot_capacity.py`](../experiments/exp-a-emr/tools/plot_capacity.py).

![EMR capacity over time, cluster H, final run](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/capacity-over-time.png)

Vector version: [capacity-over-time.svg](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/capacity-over-time.svg).

Measured:

| Quantity | Value |
|---|---|
| ContainerPending | 0 at 23:33; 6 at 23:34 and 8 at 23:35 (both before the jump); 208 at 23:36 (peak); 0 from 23:50 |
| CoreNodesRequested | 2 to 4 at 23:37; back to 2 at 23:50 |
| CoreNodesRunning | 2 to 3 at 23:40; 4 at 23:41; stayed 4 through the last datapoint at 23:53 |

Gate reading:

- **Scale-out: MEASURED** (Running 2 to 3 to 4 within the managed-scaling limits min 2 / max 4).
- **Scale-in: NOT measured.** `CoreNodesRunning` never fell below 4 in the export. Only the requested count fell (23:50). Interpretation (results.md, not measured): termination fell inside the scale-in delay.
- The scale-out was triggered by the Hadoop MapReduce step on a failed execution, not by a Spark workload ([results.md section 9](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md), limitation 2). One run, n10000 only, no fixed-size comparison, so no speed-up claim is made.

Discrepancies recorded in the evidence (item 2 resolved by definition in D-40 item 2):

1. **Termination time.** D-38 says 23:53. The raw files give: termination initiated when `TerminateClusterHAfterFailure` was entered at 23:52:56.570 (`raw/S1/exec-history-final.json`, event 34); instance groups ended 23:54:11.103; cluster `EndDateTime` 23:55:13.924 -06:00 (`raw/S1/emr-H-describe.json`). 23:53 is the last CloudWatch datapoint ([results.md section 4](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md)).
2. **Execution duration (both values, D-40 item 2).** 1661.6 s = Step Functions execution duration (startDate to stopDate, `pipeline-evidence.env`). 1679 s = run-experiment polling elapsed (human-stated definition, D-40 item 2; `timeline.txt`). They measure different things ([results.md section 1](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md); [15-INC-03](../docs/incidents/15-INC-03.md) discrepancy 1; [D-40](../docs/agent-runs/phase-15/decisions.md)).
3. **Early pending values.** ContainerPending was 6 and 8 at 23:34 and 23:35, before the 208 at 23:36 that D-38 quotes ([results.md section 4](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md)).

Other limits: CloudWatch resolution 60 s, the export ends at 23:53, before the recorded end. The second cluster `j-02513402H4V0FTJO20OC` seen in the cleanup record is session 2's cluster ([15-INC-03](../docs/incidents/15-INC-03.md) data-integrity section; results.md calls its role UNKNOWN in that run's frozen evidence).

## 6. exp-s2-scaling: no scaling event

Source: [`experiments/exp-s2-scaling/runs/exp-s2-scaling-ee492b089463-20261121T074204Z/results.md`](../experiments/exp-s2-scaling/runs/exp-s2-scaling-ee492b089463-20261121T074204Z/results.md) (2026-11-21 session, not the final run). Label: **REAL-DATA (AWS dev, ECS observation; no EMR data)**, observation only, not an elasticity result (results.md line 3).

- Designed 467 samples at 30 s (`meta.env`, `step-1-scaling-evidence.log`), captured 72, all OK (`scaling-evidence-1/index.tsv`), about 39.6 minutes.
- api 1/1, embedding-worker 0/0, embedder 0/0 in all 72 samples; all 72 describe-services files are byte-identical, and so are all 72 scaling-activity files. No scaling activity falls inside the sampling window.
- Interpretation (results.md): no load reached the embedder because that day's pipeline failed at Hadoop (15-INC-02). It is an idle baseline and supports no elasticity claim for ECS. The reason the collector stopped at 72 samples is partly recorded (teardown decision at 08:21:39Z, 12 s before sample 072); the exact cause of the stop is UNKNOWN in the raw files.
- The earlier EMR attempt of that session also failed and is retained: [`exp-a-emr-ee492b089463-20261121T074315Z/results.md`](../experiments/exp-a-emr/runs/exp-a-emr-ee492b089463-20261121T074315Z/results.md) (FAILED after 479 s, `MainClass` as first argv, 15-INC-02).
- The final run did not run the ECS collector, so there is no ECS scaling observation for it.

## 7. Experiments not run, prepared work, harness only

| Item | Status | Reason and source |
|---|---|---|
| Experiments B, C, D, E, F | NOT RUN | Budget limit under the instructor exception ([D-27](../docs/agent-runs/phase-15/decisions.md), [D-30](../docs/agent-runs/phase-15/decisions.md)) and the pipeline stopped at ER (15-INC-03) before the loaders, so no loaded stack existed ([experiments/phase-15-results.md](../experiments/phase-15-results.md) "Experiments B, C, D, E, F"). Manifests exist for A, C, D, E, F; no directory for B under `experiments`. A manifest is not a result. |
| n100000 local scaling run (D-39 B2) | PREPARED, NOT RUN. Per D-40 item 7 its results will be committed as a labelled follow-up commit; the 100k column stays PENDING until then. | [`run-commands.md`](../experiments/A/local-n100000/run-commands.md) and [`comparison.md`](../experiments/A/local-n100000/comparison.md) ("Status: TEMPLATE. The 100k column is PENDING"). No 100k figure is reported. Disk and memory figures in `run-commands.md` section 3 are estimates, not measurements. |
| Experiment E offline variant (D-39 B3) | HARNESS ONLY, NOT RUN. **Deferred to Phase 16** (D-40 item 5): laptop vector load plus new versioned relevance labels; the offline retrieval entry point goes to rag-engineer then. | `offline.blocked` in [`experiments/E/manifest.yaml`](../experiments/E/manifest.yaml) (lines 153-155): no local vector source, no qrels, and no offline rag driver (rag-engineer). Harness: [`experiments/E/tools/offline_e.py`](../experiments/E/tools/offline_e.py), self-test (FIXTURE) [`test_offline_e.py`](../experiments/E/tests/test_offline_e.py). |

## 8. Gold set and benchmark counts (verified in the repository)

- **Gold set: 168 pairs, target 200.** `cat modules/entity-resolution/gold/labels/*.jsonl | wc -l` printed 168 across 17 files (`er-gold-labels-ahmad-01..17.jsonl`). The Phase 5 record agrees ([`gold-eval-addendum.md:63`](../docs/agent-runs/phase-05/gold-eval-addendum.md): 168 labels, 88 in the hold-out; [`commands.md:100`](../docs/agent-runs/phase-05/commands.md)). The instructor accepted 168 instead of 200 on 2026-11-11 ([decisions.md:15-17](../docs/agent-runs/phase-15/decisions.md)), conditional on explaining selection and discussing reliability. Class balance MATCH 125 / NON_MATCH 41 / AMBIGUOUS 2 is recorded in decisions M4 ([decisions.md:57, item M4](../docs/agent-runs/phase-15/decisions.md)); not recounted here.
- **Benchmark questions: 28 in part 1, target 30.** [`tests/resources/phase9/benchmark-part1.json`](../tests/resources/phase9/benchmark-part1.json) key `questions` holds 28 entries (counted with a JSON parser). The course spec asks for at least 30 benchmark questions ([`docs/course-spec.md:465`](../docs/course-spec.md)). **Open point for the human:** [`benchmark-part2.json`](../tests/resources/phase9/benchmark-part2.json) key `entries` holds 48 entries (its description says part-1 questions plus T2-only questions E01 to E20; the 20 `E` ids were counted), while the Phase 9 gate recorded part 2 as 43 questions ([`phase-09/human-gate.md:58`](../docs/agent-runs/phase-09/human-gate.md)). Why 43 became 48 is UNKNOWN. Whether the combined benchmark counts as 28, 43 or 48 is not decided here. **The 30-question target is NOT MET in Phase 15 and is deferred to Phase 16** (D-40 item 4, [decisions.md](../docs/agent-runs/phase-15/decisions.md)). Both parts are FIXTURE (scripted replies, fake ports), not real-data.

## 9. Cost and the instructor exception

All figures are the human's, recorded in decisions or the human's timeline note. None was queried from Cost Explorer here, and the final-run cost is a **human timeline note, not a billing export**.

| Item | Figure | Source |
|---|---|---|
| Project limit | USD 25 gross (amendment A-3) | `docs/agents.md` |
| Usage Nov 1-21 | 25.4119 usage, -25.4119 credit; with Sep+Oct 1.28, gross about 26.7, net 0 | [D-26](../docs/agent-runs/phase-15/decisions.md) |
| Instructor exception | one final AWS run, up to USD 3 additional, one-time exception to the USD 25 limit; conditions: validate locally first, end-to-end demo priority, monitor costs, terminate after, document the overrun | [`instructor-approval-2026-11-21.md`](../docs/agent-runs/phase-15/instructor-approval-2026-11-21.md); [D-27](../docs/agent-runs/phase-15/decisions.md) |
| Baseline | 27.06 gross at 2026-11-22 00:42 CST (Nov 1-21 usage 25.7803); ceiling 30.06 through Nov 30 including idle | [D-29](../docs/agent-runs/phase-15/decisions.md) |
| Session cap | USD 2.00 | [D-30](../docs/agent-runs/phase-15/decisions.md) item 1 |
| Reading before T0 | current gross 27.15 (Sep 0.64, Oct 0.64, Nov 25.87); the human's reading of the exception as ceiling 30.06, emailed to the instructor, no objection is recorded | [D-32 continued](../docs/agent-runs/phase-15/decisions.md); whether the instructor replied is UNKNOWN |
| P3 reading at apply | 27.185 gross, allowance about 1.98 | [`raw/S1/timeline.txt`](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/timeline.txt) line 7 |
| Final run, human note | "Nov23 usage 1.0038 = credit; session ~1.00 (cap 2.00); gross ~28.2 (ceiling 30.06); out-of-pocket 0" | timeline.txt line 14 (2026-11-23T21:27:37Z) |
| Approved experiment bound | USD 1.20 | `raw/dev/experiments/exp-a-emr-c88028a22be4-20261123T052728Z/run-record.env` (`limit_*`) |

Facts and interpretation: the USD 25 limit was exceeded before the final run (gross about 26.7 at D-26) because billing lags and in-session estimates were low ([15-INC-02](../docs/incidents/15-INC-02.md) Part B). The final run is recorded as about USD 1.00, below the USD 2.00 cap and the USD 3 exception. Billing lag means the figure may rise ([15-INC-03](../docs/incidents/15-INC-03.md) "Cost"). Idle data-tier cost to Nov 30 is an estimate (about 0.12 USD per day, D-30 item 1), not a measurement. The final exact figure belongs to the human.

Process deviations related to cost (recorded, not hidden): the session 2 apply was started before the agreed T0 ([D-24](../docs/agent-runs/phase-15/decisions.md) orchestrator note). The final-run apply started at 23:08:41 CST, after the run sheet's latest same-day T0 of 21:14, and teardown finished after midnight (00:47 CST). The human decided to proceed in [D-37](../docs/agent-runs/phase-15/decisions.md); a separate prior approval record for ending after midnight is UNKNOWN ([15-INC-03](../docs/incidents/15-INC-03.md) discrepancy 3).

## 10. Deviations from the normal gate

1. **D-36 targeted gate.** The commit `c88028a` was made on a targeted gate, `scalafmtCheckAll` plus `sparkAnalytics/test`, after full gate run 3 was green in every other suite ([D-36](../docs/agent-runs/phase-15/decisions.md); [`human-gate.md` line 15](../docs/agent-runs/phase-15/human-gate.md); commit message of `c88028a`). Gate run 3 had one failure, `SmokeFixtureSpec` ([D-35 orchestrator note, D-36](../docs/agent-runs/phase-15/decisions.md)). The output file of the targeted run is not among the files read here (UNKNOWN location; the human ran it).
2. **Full `sbt check` rerun: PASSED, D-36 deviation closed.** The full `sbt check` passed at 20:44 local (CST) on 2026-11-23, 3279 tests with 0 failed, per the human's record ([D-42](../docs/agent-runs/phase-15/decisions.md)). `bash .claude/hooks/verify-tests-ran.sh --check` returned `FRESH`, exit 0 (marker `completed-utc` 2026-11-24T02:44:05Z; orchestrator re-check recorded in D-42, and re-run read-only for this edit with the same result). The test count is the human's figure; the marker does not record counts. The D-36 targeted-gate deviation is therefore closed. This supersedes the earlier status of this item.
3. **`--skip-check-gate` on `scripts/package.sh`.** Disclosed in [`human-gate.md` line 15](../docs/agent-runs/phase-15/human-gate.md) and by the D-36 orchestrator note (b). The flag is defined at [`scripts/package.sh`](../scripts/package.sh) line 22 (usage comment), parsed at lines 90-91, and the check-gate step at lines 117-126 warns "the sbt check marker gate is skipped (--skip-check-gate)" at line 119; without the flag the step refuses with exit 3 when the marker is stale (line 125 message). That `plan.sh`, `deploy.sh` and `run-experiment.sh` do not read the marker is the orchestrator's grep in D-36, not re-checked here.
4. **Manual actions by the human** ([`human-gate.md`, section final-run-2026-11-22, lines 14-15](../docs/agent-runs/phase-15/human-gate.md)): (a) `sbt sparkAnalytics/scalafmt` on `Inputs.scala` and `InputDigests.scala`, formatting only; (b) renamed the rehearsal helper scripts to `*.scala.txt` (the rehearsal README line 62 says this was so the build's source-coverage check does not treat evidence as code, after a gate failure at 2026-11-22 16:25; names of the files: `storage/Rehearse.scala.txt`, `storage/Rehearse2.scala.txt`); (c) regenerated the Spark smoke fixture with `SMOKE_FIXTURE_WRITE=1`, where per [D-36](../docs/agent-runs/phase-15/decisions.md) the only logical change is the new counter `input.oversize-teams.paths_missing`: 0, and per [D-37](../docs/agent-runs/phase-15/decisions.md) only `smoke-fixture/` changed (README.md, SHA256SUMS, `run/run-metrics.json`, Parquet part files with differences of 0 to 20 bytes that are not byte-stable, and `run/plans/*.txt`). A list of every renamed file beyond the two named above is UNKNOWN.
5. **ER launcher fix not run on EMR** (section 3).

## 11. Incidents

| ID | Title | Status (from the incident record, 2026-11-23) | Source |
|---|---|---|---|
| 15-INC-01 | S1 apply failed and the partial dev stack ran unattended for about 21 h | RESOLVED for running resources. Open items: stale tagging-API listings (recurred in the final run), P2 live proof, A-3 follow-up | [15-INC-01](../docs/incidents/15-INC-01.md) |
| 15-INC-02 | Session 2 EMR step failed on its argv; project budget limit exceeded | Part A RESOLVED by evidence (final-run `hadoop-n10000` COMPLETED). **Part B: OPEN** (D-40 item 6). The only named preventive control, P3 (pre-session billed-usage check with lag allowance), exists only as a human procedure in [`experiments/S1/run-sheet.md:110-113`](../experiments/S1/run-sheet.md), with no implementation and no test. The run cost guard (`scripts/run-bounded-pipeline.sh:105`, `:416`; tested at `scripts/tests/run-fixtures.sh:850-858`) and AWS Budgets (`infra/terraform/modules/foundation/main.tf:27-49`; `budget.tftest.hcl`) exist and are tested but are not the named control ([Part B close check](../docs/incidents/2026-11-21-session2-emr-step-argv-and-budget.md)) | [15-INC-02](../docs/incidents/15-INC-02.md) |
| 15-INC-03 | Final-run ER step launched a Java 17 class with the Java 8 PATH default `java` | FIXED, NOT RE-VALIDATED ON EMR (no EMR re-check approved, D-40 item 3). F5 DONE. Follow-ups F2 (full end-to-end fixture run), F3 (EMR re-validation, not approved), F4, F6, F7, F8 open | [15-INC-03](../docs/incidents/15-INC-03.md) |

## 12. Not verified in this summary

- Whether any earlier AWS session loaded vectors, and any S3 Vectors cost or object counts: UNKNOWN.
- Whether the instructor replied to the 2026-11-22 15:40 CST confirmation email: UNKNOWN.
- The location and output of the targeted D-36 gate run: UNKNOWN. The later full `sbt check` is recorded as passed in D-42 (human's record, 3279 tests, 0 failed); its raw output file is not among the files read here.
- The teardown direct-check outputs (D-38): not frozen.
- Final cost beyond the human note: UNKNOWN.
