# Evidence classes by phase (Phase 4, 6 and 8 gate criteria)

Author: documentation-engineer, Phase 15 close (work order D, task D1, decisions D-38 and `docs/agent-runs/phase-15/decisions.md` M5). No AWS call was made. Every statement is read from the cited file; nothing was re-run except the checksum verification named in `reports/phase-15-results.md`.

## Classes

| Label | Meaning |
|---|---|
| **FIXTURE** | In-repository sample data, scripted model replies, fakes or in-process stores. Proves behaviour on small known inputs. This includes a run on real inputs that uses a test embedder or in-memory stores (the local loader and vector rehearsal): real inputs do not make it REAL-DATA, and `experiments/E/tools/offline_e.py` likewise refuses a deterministic test embedder for REAL-DATA. |
| **AWS-FIXTURE** | Fixture data (the committed synthetic smoke fixture, never the real `n10000` data) running on real AWS services (Neptune, DynamoDB, ECS, ALB, S3, S3 Vectors) in the Phase 14 `dev` deployment. Proves that the deployed stack, the loaders and the API behave on known inputs. It is not evidence about real data. Evidence: [`reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md`](../reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md) and [`docs/agent-runs/phase-14/`](agent-runs/phase-14/). |
| **REAL-DATA LOCAL** | The real `n10000` DBLP subset and enrichment inputs, run on the human's laptop with local runners. The Hadoop, entity-resolution and Spark stages made no AWS call. The Phase 16 v2 vector load and Experiment E retrieval are also classed REAL-DATA LOCAL: a human-run laptop JVM that called real AWS services (Bedrock Titan embeddings, S3 Vectors) over real-data summaries, with no EMR (see [`evaluation.md`](evaluation.md) section 1.2 and 4.0). Evidence: [`experiments/A/raw/LOCAL-REHEARSAL/README.md`](../experiments/A/raw/LOCAL-REHEARSAL/README.md). |
| **REAL-DATA EMR** | The same real inputs run on AWS EMR. Evidence: [`experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md`](../experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md). Only the Hadoop stage ran there. |
| **REAL-DATA (AWS dev, ECS observation; no EMR data)** | A sub-class of real-data evidence: an observation of the deployed ECS services in AWS `dev`, with no EMR or pipeline data behind it. Observation only, not an elasticity result. Used for exp-s2-scaling only. Evidence: [`experiments/exp-s2-scaling/runs/exp-s2-scaling-ee492b089463-20261121T074204Z/results.md`](../experiments/exp-s2-scaling/runs/exp-s2-scaling-ee492b089463-20261121T074204Z/results.md) line 3; [`experiments/phase-15-results.md`](../experiments/phase-15-results.md) line 15. |

Local and EMR results are never summed or compared as equal (same rule as [`experiments/phase-15-results.md`](../experiments/phase-15-results.md)).

## Factory and process evidence

Evidence about the agent system (agent reports, review reports, hook probes, `sbt check` counts, factory metrics in group 6 and reproducibility records in group 7) is not data-run evidence. It is classed **PROCESS** in [`evaluation.md`](evaluation.md) section 1.2 and is kept outside the four data labels. Where a process record is a test run (for example the g7-v3 `sbt check`), the tests that ran are FIXTURE class, because they need no AWS. A process record never counts toward a result about real data.

## Where the Phase 4, 6 and 8 addenda are

The "Phase 4/6/8 gate addenda" were ordered in decision M5 (`docs/agent-runs/phase-15/decisions.md:58`, schedule lines 68 and 157). A search of `docs/**`, `README.md`, `reports/**` and `docs/agent-runs/phase-04`, `-06`, `-08` found **no addendum file for these phases** (`docs/agent-runs/phase-05/gold-eval-addendum.md` is the Phase 5 evaluation addendum, a different document). The Phase 4, 6 and 8 gate records are `docs/agent-runs/phase-04/human-gate.md`, `phase-06/human-gate.md` and `phase-08/human-gate.md`. Those live under `docs/agent-runs/**`, which is human-owned, so **no file there was edited**. The mapping below lives in this file (owned), and the text the human could paste is in the section "Text for the human-owned addenda".

Status of that sub-item: the mapping is DONE here. Writing it into the human-owned addenda is **BLOCKED-ON human**.

## Phase 4 (Hadoop), criteria from `docs/agent-runs/phase-04/human-gate.md` "Basis for acceptance"

| Criterion as accepted in Phase 4 | Class at acceptance | Real-data status now |
|---|---|---|
| Final `sbt check` exit 0: core 229, hadoop 135, cross-module 245 | FIXTURE | Unchanged. Not re-run for this file. |
| Six MapReduce jobs (dblp-extract, source-normalize, identifier-keys, blocking, match-candidates, team-pairs) ran locally on the sample datasets, no AWS | FIXTURE | Six stages ran on real `n10000`: REAL-DATA LOCAL, exit 0, run `run:v1:8153fe37ecf99b60c14f1cc326ab1ab4` (`LOCAL-REHEARSAL/README.md` table row 1). REAL-DATA EMR: step `hadoop-n10000` COMPLETED, 928 s, six jobs "completed successfully" (`results.md` section 3). |
| 251 match candidates; largest team 3; largest pair expansion 3; largest blocking group 11 | FIXTURE | Real `n10000`: 413,699 match candidates generated and written; 10 teams with no author, 951 single-author teams, 0 oversize author teams; 30 oversize blocks with 2,034 members not emitted (`results.md` section 3 table; same counters in `LOCAL-REHEARSAL/README.md` "Counts per stage"). The EMR counters equal the local counters (an observation, not an independent check). |
| Deterministic output and counters | FIXTURE | Same Hadoop run ID and the same counters from two environments on the same inputs (REAL-DATA LOCAL and REAL-DATA EMR). A byte-level output comparison was not made (UNKNOWN). |
| Remaining risk 6 (each split re-reads DBLP from byte 0) | not measured | Not assessed on real data. EMR used a 1 MiB split (`LOCAL-REHEARSAL/README.md` row 1 for local; the EMR split setting was not re-read for this file). |
| Defect found on real data, not by fixtures | n/a | The Hadoop `MainClass` as `argv[0]` defect appeared only on EMR (15-INC-02, session 2) and its fix was proven locally on the exact EMR argv (`LOCAL-REHEARSAL/README.md` "Fix proven locally"). Final-run step COMPLETED. |

## Phase 6 (Spark), criteria from `docs/agent-runs/phase-06/human-gate.md` "Basis for acceptance"

| Criterion as accepted in Phase 6 | Class at acceptance | Real-data status now |
|---|---|---|
| Final `sbt check`: core 264, entityResolution 145 (1 canceled), hadoop 135, sparkAnalytics 62, crossModuleTests 328 | FIXTURE | Unchanged here. The Spark suite was later changed; see the D-36 deviation in `reports/phase-15-results.md` section 10. |
| Spark evidence "from local-mode fixture runs"; bounded EMR Spark run NOT performed | FIXTURE | Local real-data: three Spark runs on `n10000`, REAL-DATA LOCAL, all COMPLETE, `invariantFailures` 0, exit 0; v2 run `run:v1:640666acad851b6bff49e24cb06fa7b7` (`LOCAL-REHEARSAL/README.md` table rows 3-5; `spark-v2/run/run-stats.json`). **EMR: still NOT performed.** Spark never ran on AWS (final run stopped at the ER step, 15-INC-03). |
| Known-graph tests, output invariants | FIXTURE | Invariants (0 failures) now also hold on the real local graph: 39,655 researchers, 87,373 distinct COAUTHORED_WITH pairs (175,807 rows), v2 adds Venue 254, Topic 862, Institution 7,112 (`LOCAL-REHEARSAL/README.md` "Counts per stage"). |
| Remaining risk "no bounded EMR run; real-scale DAGs, partitions, shuffle, runtime unknown" | open | Still open for the cluster. Local wall times exist (479 s, 380 s, 527 s, local[4], `-Xmx8g`) and are not cluster runtimes. The planned n100000 local run is prepared and **not run** (`experiments/A/local-n100000/run-commands.md`). |
| Defects found on real data, not by fixtures | n/a | Three, found locally before any AWS spend: checkpoint size-estimate overflow, oversize-teams path missing, venue/topic/institution inputs not wired (`LOCAL-REHEARSAL/README.md` "Defects found locally"). |

## Phase 8 (embeddings and S3 Vectors), criteria from `docs/agent-runs/phase-08/human-gate.md` gate-check table

| Gate check as accepted in Phase 8 | Class at acceptance | Real-data status now |
|---|---|---|
| Same vector key cannot silently refer to different text | FIXTURE (in-process fakes; "real Spark rows" there means executor output on the fixture) | Update (Phase 16 v2): real-data vectors now exist. 9,862 vectors were embedded and put into S3 Vectors from the laptop (REAL-DATA LOCAL), 0 rejected ([`experiments/E/raw/VECTOR-LOAD-v2/summary.json`](../experiments/E/raw/VECTOR-LOAD-v2/summary.json)). Not an AWS-fixture or EMR result. |
| Embedding model version stored in vector metadata and pointer | FIXTURE | Not validated on real data. |
| Text fetched through the ordinary S3 pointer (`textRef`) | FIXTURE | Not validated on real data on AWS. |
| Retrieval smoke tests (known neighbours, negative controls) | FIXTURE | Not validated on real data. The real-data smoke on AWS did not run (`results.md` section 6). |
| Metrics never from vector similarity (MetricGuard) | FIXTURE | Not validated on real data. |
| Cost and object counts | **Deferred** in Phase 8 | Still not measured on AWS: the loaders (Neptune, DynamoDB, S3 Vectors) did not run in the final run (`results.md` section 6). The only loader evidence is FIXTURE (real inputs, test embedder, in-memory stores; not REAL-DATA): in-memory fakes and a dimension-8 deterministic embedder on the v1 Spark run: 9,000 S3 Vectors rows, 0 rejects; Neptune 173,075 nodes and 349,938 edges created in-memory; 100 priority keys enqueued (`LOCAL-REHEARSAL/README.md` "Storage rehearsal on the v1 run"). It was not repeated on the v2 run. That is not an S3 Vectors or Neptune measurement. The course-spec target of at least 10,000 vectors in S3 Vectors was not reached (no vector load on AWS in the final run; whether any earlier session loaded vectors is UNKNOWN in this file). Update (Phase 16 v2): a later laptop load (REAL-DATA LOCAL) put 9,862 vectors into S3 Vectors, still below 10,000 ([`summary.json`](../experiments/E/raw/VECTOR-LOAD-v2/summary.json)). |

## Text for the human-owned addenda (BLOCKED-ON human: paste, do not let an agent edit `docs/agent-runs/**`)

Paste under a heading "Evidence-class addendum (Phase 15 close, D-38)" at the end of each file.

**For `docs/agent-runs/phase-04/human-gate.md`:**

> Evidence classes. At acceptance every Phase 4 gate item was FIXTURE (sample datasets, no AWS). Since then: REAL-DATA LOCAL, six stages on real n10000 (run:v1:8153fe37ecf99b60c14f1cc326ab1ab4, exit 0, 413,699 match candidates; experiments/A/raw/LOCAL-REHEARSAL/README.md). REAL-DATA EMR, step hadoop-n10000 COMPLETED in 928 s with the same counters (experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md section 3). Not validated on real data: remaining risk 6 (split re-read), byte-level output equality. Details: docs/evidence-classes.md.

**For `docs/agent-runs/phase-06/human-gate.md`:**

> Evidence classes. At acceptance all Spark evidence was FIXTURE (local-mode fixture runs). Since then: REAL-DATA LOCAL, three Spark runs on real n10000, all COMPLETE with 0 invariant failures; v2 run:v1:640666acad851b6bff49e24cb06fa7b7 (experiments/A/raw/LOCAL-REHEARSAL/README.md). REAL-DATA EMR: NOT performed. Spark never ran on AWS, because the final run failed at the ER step (15-INC-03). The "no bounded EMR run" risk stays open. Details: docs/evidence-classes.md.

**For `docs/agent-runs/phase-08/human-gate.md`:**

> Evidence classes. At acceptance every Phase 8 gate check was FIXTURE (in-process fakes). No Phase 8 criterion has REAL-DATA evidence of any class: the loaders and the vector load did not run in the final run (15-INC-03). The local rehearsal is FIXTURE (real inputs, test embedder, in-memory stores), not REAL-DATA: loader entry points ran over in-memory fakes with a dimension-8 deterministic embedder on the v1 Spark run (9,000 vector rows, 0 rejects; experiments/A/raw/LOCAL-REHEARSAL/README.md "Storage rehearsal"). Not a measurement of S3 Vectors. The deferred cost and object counts remain unmeasured, and the 10,000-vector target was not reached on AWS. Details: docs/evidence-classes.md.

## Not verified

- Whether any earlier AWS session (15-INC-01, 2026-11-18) loaded vectors: UNKNOWN here (that session's apply failed; this file did not read its evidence).
- The EMR split size for the Hadoop step: not re-read for this file.
