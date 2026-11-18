# Review report 04: code-reviewer, Phase 15 change set 2 narrow re-check after repairs

The orchestrator archived this review from the subagent hand-back (lightly condensed). The reviewer ran no commands; test counts are taken from reports 46-51.

Verdict: **APPROVE**. Critical 0, major 0, minor 1 (new), nit 6 (new).

## Per-finding status
| ID | Status | Evidence |
|---|---|---|
| M1 | CLOSED | run-experiment.sh:392-393 requires --phase; :378 allows emr or all; :398 sets EMR_PHASE_SEEN and :330-331 refuse a later smoke step; fixtures run-fixtures.sh:1965-1968; exp-a-emr.manifest:50 `--phase emr`, no smoke; exp-a-smoke.manifest:22 smoke only; emr routes to EmrPhaseDone (pipeline/main.tf:425-448); start-loaders requires a phase=emr bundle (run-bounded-pipeline.sh:1211), SUCCEEDED evidence for the same bundle (:1225-1227), clean tree and HEAD = bundle commit (:1234-1235), refuses full scope above 3.00 (:1184-1186); runner order prepare then start only (run-experiment.sh:506, 543); design record A/manifest.yaml:162-174 |
| M1 cost figure | Defined; choice open | emr_phase_cost.py:62-69 prints emr_clusters_only and session_cumulative, recommends neither (:70), exclusive create (:73), no AWS call; open decision in commands-s1.txt:9-19 and A/manifest.yaml:171-174; human records it in human-gate.md before approving exp-a-emr |
| m1 | CLOSED | run-bounded-pipeline.sh:815-816; RoutePhase (pipeline/main.tf:334-366) and AfterEmrPhase (:425-444) explicit branches, Default FailBadPhase; tftest emr8_pipeline:353-365 |
| m2 | CLOSED | run-bounded-pipeline.sh:1177-1178 (before any write) |
| m3 | CLOSED | EmbedderMain.scala:254 vs iam/main.tf:403; EmbedderMainSpec.scala:117 |
| m4 | CLOSED | Retry on four terminate tasks (pipeline/main.tf:392, 420, 556, 567; tftest :428); header :19-28 accurate |
| m5 | CLOSED | exp-a-emr.manifest:50, TBD list :19-21 |
| m6 | CLOSED | VectorDecision.ofMetadata (VectorDecision.scala:40-56); `of` delegates (:78); S3VectorsRunLoader.classify (:815); wrong-dimension Rewrite in resolve (:941-954); parity spec per report 46 |
| m7 | OPEN, accepted with recorded reason (human decision) | emr/main.tf:394-405; unsupported condition key would fail the Spark write; metadata-only listing on two buckets; AbortMultipartUpload prefix-scoped (:385-391) |
| m8 | CLOSED | collect-scaling-evidence.sh:148, 164, 174 (`error` column, non-printables replaced) |
| n1 | CLOSED | iam/main.tf:404 |
| n2 | CLOSED | stack/main.tf:58, 299 -> outputs.tf:139; graph_windows.tftest.hcl:112, 125 |
| Q1 manifest hashes | CLOSED | manifest.json matches report 47; PromptLibrarySpec.scala:31, 80, 103, 119 |
| Q2 RetrievalFlow | CLOSED on current code (old side per report 47; no git tool) | RetrievalFlow.scala:66-88 |
| Q3 hasOpenStartCue | CLOSED | PlannerOutput.scala:302-321 |
| NotServed wording | Verified | EvidenceBuilderAgent.scala:534-544 from typed outcomes (LimitationBacking.unserved :72-84); window first for the 80-char cut |
| Hadoop defaults | Verified | run-bounded-pipeline.sh:480-522; bundle `param=` lines (:881); selected types in record elements (:512-514); prologue >= 13134 (:518); reducers 1-16, group 2-10000, record bytes 1024-64 MiB |
| EMR step-log copy | Verified (one minor) | run-bounded-pipeline.sh:1082-1099; S3 reads to a new local dir, SUCCEEDED only, failure warns, strict LogUri regex, cluster IDs by regex; reruns cannot overwrite |
| run_e.py, emr_phase_cost.py, stub | Verified | no AWS writes; exclusive create (run_e.py:69, 116; emr_phase_cost.py:73); run_e.py refuses a non-empty output dir (:63-65); token/URL from env, never recorded; stub binds 127.0.0.1 (stub_server.py:91) |

## Findings (non-blocking)
1. Minor, security hygiene (infra): scripts/archive-evidence.sh:283 (new emr-logs class) with :331 (`cred_hit` greps the staged file): EMR step logs are .gz, so the credential scan sees compressed bytes and cannot find anything; header :33-38 ("the COPY is scanned") is false for this class. Scenario: a step log with a key or Bearer token passes and, with --upload-s3, leaves the machine. Not blocking (no credential source found in step inputs: validate_params refuses credential-like values, run-bounded-pipeline.sh:622; er-step.sh no xtrace; instance-profile roles). Fix: scan *.gz via gzip -dc / zgrep; refuse undecompressible files.
2. Nit (experiment): exp-a-emr.manifest:24-26, 50 still says the seven HADOOP_* params have "no default" and passes TBD-hadoop-engineer (fails closed); fill the h2 values or drop the params; update comment and open_placeholders.
3. Nit (experiment): commands-s1.txt:44-47 `> $RAW/emr/...json` can overwrite raw exports on re-run; use `set -o noclobber` or timestamped names.
4. Nit (experiment): emr_phase_cost.py:47-61 a repeated `--cluster H=...` silently replaces (undercount); negative --hours-since-deploy accepted.
5. Nit (experiment): run_e.py:96-101 token leak check covers the results line but not the responses line; question count unbounded (3 x questions calls).
6. Nit (infra): run-bounded-pipeline.sh:1320 loaders evidence records emr_phase_cost_usd but not its cost definition.
7. Nit (experiment): A/manifest.yaml:174 stray closing `"` in a folded scalar.

## Unverified questions
1. Step Functions And/IsPresent short-circuit in RoutePhase/AfterEmrPhase and StringToJson catchability (UNVERIFIED until the S1 canary; scripts always set phase). 2. Who may run start-loaders: described as a human step, but docs/agents.md does not list it among human-only steps and deploy-engineer may run run-bounded-pipeline.sh — human to confirm it stays human-run. 3. EMR step logs may push an archive over SCHOLARCHAIN_ARCHIVE_MAX_MB (200 MB), refusing the whole archive (operational). 4. RetrievalFlow pre-refactor parity relied on rag-r7's diff reading.

## Evidence still needed at the human gate
`sbt check` and a fresh marker (gate 2); a full crossModule run observed as one run (test-t10 is by composition); a dev `terraform test` rerun after infra-a2's last Terraform edit.

## Security changes the human must still approve (escalation rule 3)
1. Embedder task role `<prefix>-embedder-task` (5 statements; KMS without ViaService) and its PassRole entry. 2. EMR Spark role and instance profile with multipart grants; PassRole entries; Step Functions PassEmrRoles. 3. Step Functions run-pointer read. 4. ops-read kms:Decrypt (tag + ViaService s3). 5. tf-cleanup logs:Delete* on containerinsights log groups. 6. POST /v1/evaluation/retrieval (off by default, api only). 7. Enqueue task under the vector-loader role (SendMessage). 8. NEW: accept m7 (s3:ListBucketMultipartUploads on curated and artifact buckets without a prefix condition, emr/main.tf:394-405) or verify condition-key support and add it.
