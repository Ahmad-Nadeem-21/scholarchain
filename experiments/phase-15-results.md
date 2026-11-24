# Phase 15 experiment index (experiment-engineer, work order B part 1, decision D-38)

Measured facts only; each entry points to a run directory whose `results.md` cites raw files. Raw files are frozen copies of the human-local `.ops/` evidence with `raw/SHA256SUMS`. Failed runs and negative results are kept. Labels: **FIXTURE**, **REAL-DATA (LOCAL)** (laptop, no AWS), **REAL-DATA (EMR)** (AWS dev), **REAL-DATA (AWS dev, ECS observation; no EMR data)**. Class definitions: [docs/evidence-classes.md](../docs/evidence-classes.md). Local and EMR results are never mixed or compared as equal.

## Elasticity gate "one scale-out and one scale-in": PARTIALLY MET

One scale-out measured on EMR (CoreNodesRunning 2 to 3 at 23:40 and 4 at 23:41, -06:00; CoreNodesRequested 2 to 4 at 23:37; ContainerPending peak 208 at 23:36). Scale-in not measured: CoreNodesRunning stayed at 4 until termination (only the requested count fell to 2 at 23:50). Details, discrepancies and limitations: [Experiment A final run](exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md).

## Runs

| Experiment | Label | Status | Run directory |
|---|---|---|---|
| A, EMR final run (execution dev-c88028a22be4-20261123T052749Z, commit c88028a22be4, us-east-1, n10000) | REAL-DATA (EMR) | FAILED after the Hadoop step (execution duration 1661.6 s = Step Functions startDate to stopDate, `pipeline-evidence.env`; 1679 s = run-experiment polling elapsed, human-stated definition D-40 item 2, `raw/S1/timeline.txt`): `hadoop-n10000` COMPLETED (928 s, six stages); `er-n10000` FAILED (UnsupportedClassVersionError, Java 8 vs class file 61, incident 15-INC-03, "fixed, not re-validated on EMR"); Spark, loaders, AWS query demo did not run. Teardown 158 destroyed. | [exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/](exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md), plot [capacity-over-time.png](exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/capacity-over-time.png) |
| A, EMR earlier attempt (commit ee492b089463, 2026-11-21) | REAL-DATA (EMR) | FAILED at the Hadoop step (15-INC-02, MainClass as first argv) | [exp-a-emr/runs/exp-a-emr-ee492b089463-20261121T074315Z/](exp-a-emr/runs/exp-a-emr-ee492b089463-20261121T074315Z/results.md) |
| exp-s2-scaling (ECS observation, 2026-11-21) | REAL-DATA (AWS dev, ECS observation; no EMR data) | Flat, no-load observation, NO scaling event: 72 of 467 designed samples captured; api 1/1, worker 0/0, embedder 0/0 in all 72. No load reached the embedder because the 2026-11-21 pipeline failed at Hadoop (15-INC-02). | [exp-s2-scaling/runs/exp-s2-scaling-ee492b089463-20261121T074204Z/](exp-s2-scaling/runs/exp-s2-scaling-ee492b089463-20261121T074204Z/results.md) |
| A, REAL-DATA LOCAL rehearsal (n10000) - **NOT EMR** | REAL-DATA (LOCAL) | COMPLETE locally (see below) | [experiments/A/raw/LOCAL-REHEARSAL/](A/raw/LOCAL-REHEARSAL/README.md) |

## Experiment A, REAL-DATA LOCAL rehearsal (not EMR)

Source: `experiments/A/raw/LOCAL-REHEARSAL/` (README.md; checksums in its `SHA256SUMS`). Ran on the human's Windows laptop with local runners and no AWS call, before the EMR run.

- Hadoop: six stages with the exact EMR argv, exit 0, run `run:v1:8153fe37ecf99b60c14f1cc326ab1ab4` (`hadoop/hadoop-run.log`, `hadoop/hadoop-argv.txt`). The same run id appears in the EMR run (`pipeline-evidence.env`), as expected for identical inputs.
- Entity resolution: `scholarchain.er.cli.ResolveCli`, policy `er-policy-v2`, no LLM; 413,699 decisions, 0 errors (`er/summary.json`, README table).
- Spark v2: run `run:v1:640666acad851b6bff49e24cb06fa7b7`, verified in `spark-v2/run/run-stats.json` line 3 (`"runId"`), `"invariantFailures": 0` at line 52. The README records it COMPLETE, exit 0, wall time 527 s (start/end epoch 1795380179 to 1795380706 in `spark-v2/spark-v2-start.txt` and `spark-v2-end.txt`).
- Three defects found and fixed locally before AWS spend, and the failing runs retained as described in the README.
- This is not cloud elasticity and the ER step that failed on EMR (Java version on PATH) is not exercised by this environment; local success says nothing about the EMR ER step.

## Experiments B, C, D, E, F: NOT RUN

| Experiment | Status | Reason |
|---|---|---|
| B | NOT RUN | The AWS budget was limited under the instructor exception (decisions D-27 and D-30), and the final EMR execution stopped at the ER step (15-INC-03) before the Neptune and vector loaders, so no loaded stack existed for B. |
| C | NOT RUN | Same: budget limit (D-27, D-30); no loaded stack because the pipeline stopped at ER (15-INC-03). |
| D | NOT RUN | Same: budget limit (D-27, D-30); no loaded stack (15-INC-03). |
| E | NOT RUN | Same: budget limit (D-27, D-30); no loaded stack (15-INC-03). Deferred to Phase 16 (D-40 item 5): laptop vector load plus new versioned relevance labels; the offline retrieval entry point goes to rag-engineer then. Harness work is a separate work order (B3). |
| F | NOT RUN | Same: budget limit (D-27, D-30); no loaded stack (15-INC-03). |

Manifests exist in `experiments/{A,C,D,E,F}/manifest.yaml` (no `experiments/B/` directory exists) but are not results; none was executed against the final stack. No result file for B-F exists or is claimed. (The per-experiment reasons beyond the shared D-27/D-30 budget limit and 15-INC-03 are as given in the work order; I did not re-derive them from the decision file text.)

## Benchmark target (D-40 item 4)

The 30-question benchmark target was NOT MET in Phase 15 and is deferred to Phase 16.

## Open for part 2 (not done here)

B2 (local n100000 scaling run) is prepared in `experiments/A/local-n100000/` (`run-n100000.sh`, `run-commands.md`, `comparison.md`): PREPARED, NOT RUN (the 100k column of `comparison.md` stays PENDING; B2 results will be committed as a labelled follow-up commit, D-40 item 7). B3 (Experiment E offline harness) is in `experiments/E/tools/offline_e.py` with tests in `experiments/E/tests/`: HARNESS ONLY, BLOCKED (no Experiment E result exists or is claimed).
