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
| A, REAL-DATA LOCAL scaling run (n100000, 2026-11-23, run `run:v1:4aa8f6e3e320cc57f0fe0df0f6db8d4a`) - **NOT EMR** | REAL-DATA (LOCAL) | FAILED at ER (SF-1): hadoop exit 0 (1,777,025 ms), layout check 0, er exit 1 after 50 s (`OutOfMemoryError: UTF16 String size is 1294024187`, `ErIo.scala:44`), spark-v2 SKIPPED. Hadoop counters only; no ER or Spark 100k numbers. | [experiments/A/local-n100000/](A/local-n100000/results.md) |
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

B2 (local n100000 scaling run, D-41): RUN BY THE HUMAN, **FAILED at ER** (Hadoop exit 0, 1,777,025 ms CLI; ER exit 1 after 50 s; Spark v2 SKIPPED). See the run row above and [experiments/A/local-n100000/results.md](A/local-n100000/results.md); evidence frozen in `experiments/A/local-n100000/raw/` (`SHA256SUMS` verified). Scalability finding SF-1 (ER reads each input file as one java String, limit 1,073,741,823 chars, input file 1,294,024,187 bytes) is routed to entity-resolution-engineer for Phase 16/17 and is not fixed: [scalability-finding-SF-1.md](A/local-n100000/scalability-finding-SF-1.md). The 100k ER and Spark cells of `comparison.md` are NOT AVAILABLE. The n30000 run is prepared (`experiments/A/local-n30000/run-n30000.sh`, `run-commands.md`): PREPARED, NOT RUN, by human decision D-43 item 2 (`docs/agent-runs/phase-15/decisions.md`). Reason: SF-2 (ESTIMATE, not observed; `scalability-finding-SF-1.md`, section "Related risk SF-2") predicts the ER decisions write exceeds the JVM String limit at n30000 (2.4x to 2.9x), so the run would add only Hadoop data already covered by 10k versus 100k. Retained for reproducibility after the SF-1/SF-2 fix; no n30000 result exists. B3 (Experiment E offline harness) is in `experiments/E/tools/offline_e.py` with tests in `experiments/E/tests/`: HARNESS ONLY, BLOCKED (no Experiment E result exists or is claimed).
