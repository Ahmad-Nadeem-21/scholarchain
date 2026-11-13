# Agent report 14: infra-engineer, work order infra-i2 (Phase 15, change set 1 follow-up)

The orchestrator archived this final report from the subagent hand-back (lightly condensed; every status, file, command result, open issue, price and estimate is kept).

Results label (M5): FIXTURE (stubs, mock providers, static files). All M8 prices UNVERIFIED (aws-docs MCP does not serve pricing pages). No AWS call, plan, apply or git write.

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: human (gate 1, bootstrap/stack plan). Tasks 1-5 and 7 done; task 6 (M8) partly done (prices all UNVERIFIED; S1 estimate ~USD 4.9, ~0.1 margin under the cap).

## Files
Created: scripts/spark-settings-template.json. Modified: scripts/run-bounded-pipeline.sh, pipeline-input-template.json, pipeline-input-template.md, run-experiment.sh, smoke-test.sh, cleanup.sh, lib/cleanup-lib.sh, archive-evidence.sh, tests/run-fixtures.sh, tests/stubs/aws.sh; infra/terraform/modules/ecs/variables.tf (loader memory 1024 -> 2048, CPU 512).

## Commands run (output seen by the agent)
- Fixture suite, run to completion in the background: final `fixture summary: passed=1244 failed=0`, including `PASS shellcheck clean` (~55-60 min per run). Earlier runs: 1237/7 (experiment-pipeline-* cases: run-experiment.sh forwarded no `--size`; fixed); 1243/1 (experiment-pipeline-dry-run-flag flag order; fixture fixed); two runs aborted without a summary (smoke `/dev/tcp` probe hang).
- Defects found and fixed: smoke port probe blocked ~55 s per call on Windows Git Bash for a closed port (now `timeout 2`, only an immediate connect = in use); `expand_sizes` dropped the last line of a template without `{{#SIZES}}` markers (now used as is); a Python edit left cleanup-lib.sh with CRLF (stripped; other touched files checked).
- `terraform fmt -check -recursive`: exit 0. `terraform test` environments/dev: 79 passed, 0 failed (bootstrap 37, staging 7, foundation 3 unchanged from i1). dev `terraform validate` not re-confirmed after the ecs edit (blank last line); the 79 tests load the configuration.
- `bash -n` on every touched script: pass. `shellcheck -x -S warning` on plan.sh, smoke-test.sh, er-step.sh, cleanup.sh, cleanup-lib.sh, archive-evidence.sh, run-bounded-pipeline.sh, lib/common.sh, deploy.sh: one pre-existing SC2034 (`FIXTURE_DIR_ARG`).
- New fixtures (section M + J2): size expansion through full `prepare`; raw layout rendering; ER step 9 bad-argument cases refused before any aws call; Spark settings rendering; graph-loader flag validation (7 bad values refused, reduced accepted); size handling; cleanup EMR classification (6) and running-work gate (6); compact and pretty JSON readers; source-text checks for smoke port, `curl -fsS`, reasonCode, plan packaged-commit message. Not covered as behaviour: smoke reasonCode on a real abstained answer and plan.sh refusing a HEAD mismatch (text checks only; reasonCode grep confirmed only via exit code 5); the `start` settings upload (put-object If-None-Match) only as an allowed call.

## Gate status
No unexplained destroy/replace: NOT RUN. IAM scoped: PASS in tests (no IAM change in i2; settings upload under `emr-code/env=dev/scope=bounded/settings/...`). Nothing public: PASS. Bounded capacity: PASS (cost guard USD 5.00, instances <= 5). No secrets: PASS. Script syntax: PASS. Plan sign-off and code review pending.

## Task 1: raw layout
Labels n10000, n30000, n100000 (or full); `--size n10000=run:v1:<hex>`. Hadoop input `<RAW_SUBSET_PREFIX>size=<label>/dblp-subset.xml.gz` with RAW_SUBSET_PREFIX = `s3://<raw>/subset/dblp/snapshot_date=<D>/subset_rule=dblp-subset-v1/`; DTD `<RAW_DBLP_PREFIX>dblp.dtd` with RAW_DBLP_PREFIX = `s3://<raw>/raw/dblp/snapshot_date=<D>/`; enrichment `openalex-works.jsonl.gz`, `openalex-authors.jsonl.gz`, `crossref-works.jsonl.gz`, `orcid-records.jsonl.gz` from ENRICH_OPENALEX_PREFIX / ENRICH_CROSSREF_PREFIX / ENRICH_ORCID_PREFIX; SNAPSHOT_OPENALEX/CROSSREF/ORCID params. No dataset layout change needed. Open point: the runbook calls `input.dblp-xml` "one size= prefix", but that prefix also holds keys.txt, dois.txt, orcids.txt, counts.json and sidecars; the script points at the single file instead.

## Task 2: Spark settings per size
`prepare` renders `<prepared dir>/spark-settings/<label>.json` from scripts/spark-settings-template.json, validates JSON, binds into the bundle (`spark_settings=<label> <sha256>`). `start` re-hashes and uploads with `put-object --if-none-match '*'` to `<emr_code_prefix_uri>settings/<pipeline run id>/<label>.json` before StartExecution (a second kind of AWS write; stated in the header and .md). erDecisions per size `.../run=<run id>/entity-resolution/decisions.jsonl`; checkpointDir per size. K1 fields as `--param`s with spark-engineer's defaults (SPARK_CAP_PAPER 4000, SPARK_CAP_RESEARCHER_PROFILE 3500, SPARK_CAP_COMMUNITY 1500, SPARK_CAP_TOPIC 1000, SPARK_CAP_COLLABORATION_PATH 1000, SPARK_KNOWN_NEIGHBOURS 10, SPARK_EXPORT_MAX_RECORDS 50000, SPARK_PART_TARGET_BYTES 16777216, SPARK_PART_HARD_BYTES 67108864; emitRunStats fixed true). Jar must be rebuilt (allowUnknownKeys(false)). No script-side schema validator (JSON validity, numeric params, leftover placeholders only). PROPOSED template literals for spark-engineer/human review: shufflePartitions 24, metricVersion metrics-v1, checkpointInterval 5, iteration limits 50/50/20/50, pathSampleSources 64, seed 7, depth 6, summaryTopK 5, representativeWorkLimit 5, pathQueries empty, venues/institutions/topics empty. Run collection: after `start`, run-stats.json and known-neighbours.json copied per run into `<prepared dir>/run-files/run=<id>/`; archive-evidence.sh collects them plus the uploaded settings; missing files are warnings; deploy-role S3 read on the curated bucket not checked.

## Task 3: graph loader flags
Verified against `GraphLoadKeys.Flags` (GraphLoadTuning.scala): `--output-root`, `--records-per-job`, `--rows-per-file`, `--loader-parallelism`, `--inventory`, `--verify-batches`, `--load-scope`, `--reduced-window`, each once, value <= 64 chars; enums match. Correction: script now enforces records-per-job 1000-1000000 (was 1-9 digits). `--verify-batches` true/false parsing and `--reduced-window` beyond YYYY-YYYY not checked.

## Task 4: backlog
8a-8e done. 8c: `reasonCode=<ENUM>` printed on ABSTAINED (enum shape enforced). 8d: tagged EMR cluster ARNs checked with describe-cluster; TERMINATED / TERMINATED_WITH_ERRORS expected, anything else or unread UNEXPECTED; `emr list-clusters --active` kept. 8e: `gate_no_running_work` (session mode) in do_plan and do_apply refuses (exit 3) on an active scholarchain-<env> cluster, a RUNNING execution, a failed cluster listing, or a failed execution listing while the state machine exists; prints the stop command. Not run against a real account.

## Task 7 (M10)
Already single-AZ: environments/dev/main.tf `endpoint_az_count = 1`, VPC 2-AZ (matches the measured ~13.5 endpoint-AZs). New EMR service endpoint adds ~0.01 USD/h (UNVERIFIED). Two AZs would add ~0.14/h. Risk: an AZ-a outage cuts AZ-b tasks off the endpoints; cross-AZ data ~0.01 USD/GB each way (UNVERIFIED). Acceptable for short dev sessions; no change.

## Task 6 (M8): prices (all UNVERIFIED, from memory; confirm at the URLs)
| Item (us-east-1) | Unit price used | Source URL |
|---|---|---|
| EC2 m5.xlarge on-demand | 0.192 /h | https://aws.amazon.com/ec2/pricing/on-demand/ |
| EMR surcharge m5.xlarge | 0.048 /h | https://aws.amazon.com/emr/pricing/ |
| EBS gp3 | 0.08 /GB-month | https://aws.amazon.com/ebs/pricing/ |
| Neptune Serverless | 0.16 /NCU-h | https://aws.amazon.com/neptune/pricing/ |
| Neptune I/O | 0.20 /million requests | https://aws.amazon.com/neptune/pricing/ |
| Interface endpoint | 0.01 /AZ-h; 0.01 /GB | https://aws.amazon.com/privatelink/pricing/ |
| ALB | 0.0225 /h + LCU 0.008 | https://aws.amazon.com/elasticloadbalancing/pricing/ |
| Fargate | 0.04048 /vCPU-h; 0.004445 /GB-h | https://aws.amazon.com/fargate/pricing/ |
| Titan Text Embeddings v2 | 0.00002 /1k input tokens | https://aws.amazon.com/bedrock/pricing/ |
| Nova 2 Lite | not known; Nova Lite 0.00006 in / 0.00024 out per 1k used as placeholder | https://aws.amazon.com/bedrock/pricing/ |
| Nova Pro | 0.0008 in / 0.0032 out per 1k | https://aws.amazon.com/bedrock/pricing/ |
| S3 Vectors | PUT ~0.005 /1k; storage ~0.06 /GB-month; query ~2.50 /million | https://aws.amazon.com/s3/pricing/ |
| S3 Standard | 0.023 /GB-month; PUT 0.005 /1k | https://aws.amazon.com/s3/pricing/ |
| SQS | 0.40 /million requests | https://aws.amazon.com/sqs/pricing/ |
| DynamoDB on-demand | ~0.625 /million writes; ~0.125 /million reads | https://aws.amazon.com/dynamodb/pricing/on-demand/ |
| CloudWatch | metrics 0.30 /month; alarm 0.10 /month; dashboard 3.00 /month; logs 0.50 /GB | https://aws.amazon.com/cloudwatch/pricing/ |
| Route 53 hosted zone | 0.50 /month (D-01 measured per zone created) | https://aws.amazon.com/route53/pricing/ |
| AWS Budgets | first 2 free, ~0.02 /day after | https://aws.amazon.com/aws-cost-management/aws-budgets/pricing/ |
Note (orchestrator): the repo's earlier record (phase-14 decisions.md:59) gives Nova 2 Lite as USD 0.33 / 2.75 per 1M tokens (human-reported); the placeholder above differs.

## S1 estimate (UNVERIFIED run times)
Plan ~5.1 h if the 10k run doubles as the canary: deploy 0.5; EMR create + 10k/30k/100k 0.2 + 0.4 + 0.6 + 1.5 = 2.7; graph load 1.0; vectors 0.3; smoke 0.3; teardown 0.3. A separate canary adds ~0.5 h / ~0.5 USD (S1 ~5.4, over the cap). Cost at 5.1 h: baseline 0.36 x 5.1 = 1.84; EMR 0.72/h x 2.7 = 1.94; fixed 1.1 (Route 53 zone 0.50, graph-load Neptune uplift ~0.26, Titan ~0.07, Fargate loaders ~0.06, EBS/logs/S3/vectors/smoke ~0.2); total ~4.88. Timeline from T0: deploy done 0:30; EMR 0:30-3:20; loaders and vectors 3:20-4:40; smoke to 4:55; latest teardown start T0+4:50; teardown done 5:10; mandatory stop 5:30. Stop conditions: at end of EMR (~T0+3:20) actual spend <= 3.0 else skip the 100k graph load (reduced scope) and tear down; any cluster running at T0+3:30 terminated; any size overrunning twice its estimate cut. Margin ~0.1.

## Merged S2 estimate (C + F + D + E, limit 5 h)
Baseline 1.80; Neptune uplift ~0.2; Route 53 0.50; Fargate (api <= 4, embedder 0-4) ~0.3; C Titan ~0.03; D 600 calls + E 270 calls (~870 calls at ~2k in / 0.5k out); CloudWatch/logs ~0.1. LLM at the Nova-Lite-like placeholder ~0.21 -> total ~3.1; at Nova Pro (~0.0032/call) ~2.8 -> total ~5.7 (over the cap). Timeline: deploy 0:30; C 0:30-1:30; F to 2:15; D to 3:15; E to 3:45; demo capture to 4:15; latest teardown start T0+4:15; done 4:35. Stop: abort at actual spend 4.0; with Nova Pro cut D to 1/5/10 and E to 10 questions, cap LLM cost ~1.0.

## Other open items
- ops-read s3:GetObject on logs/ needs a tag-scoped kms:Decrypt for SSE-KMS objects (security decision, human).
- UNVERIFIED: aws CLI and java on the emr-spark-8 primary; Applications=[Spark] with a Hadoop custom-JAR step; primary memory/disk at ~100k works with -Xmx6g. ER wrapper and Spark settings never run on EMR.
- run-experiment.sh still caps a step at USD 10 (`bounds-within-escalation-rule-6`), not the USD 5 run guard (decision).
- experiment-engineer: manifests must carry `--size LABEL=RUN_ID` (repeatable 1-5) and optional `--loader-size`.
- Next stack plan changes the three loader task definitions (memory 2048).

## Human actions
Review (code-reviewer); answer the single-file vs prefix layout point; confirm prices and decide on S1 at ~4.9; gate 1; terraform fmt/test; bootstrap plan with budget_alert_emails, sso_account_id, sso_role_name, state_bucket_name from untracked inputs, apply with the admin identity; package.sh (no commit between package and plan); `bash scripts/plan.sh --env dev`; S1 `prepare` with `--size n10000=<id> --size n30000=<id> --size n100000=<id>`, raw/enrichment prefixes, ER_DECIDED_AT, ER_POLICY, GRAPH_OUTPUT_ROOT and loader params.
