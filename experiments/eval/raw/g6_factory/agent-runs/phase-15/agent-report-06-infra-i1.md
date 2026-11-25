# Agent report 06: infra-engineer, work order infra-i1 (Phase 15, change set 1)

The orchestrator archived this final report from the subagent hand-back (lightly condensed; every status, file, command result, open issue and decision request is kept). The agent was interrupted once by a network outage and resumed. Two late items routed from storage-engineer (loader memory, graph-loader flags) were added mid-run.

Results label (M5): all FIXTURE (static or mock-provider). No AWS call, no plan/apply, nothing committed.

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: human. BLOCKED-ON EVIDENCE: gate 1 + bootstrap/stack plan pending (human-run). Change set 1 infra is PARTIAL: tasks 1-7, the two late items and backlog 8a/8b/8c(part) done; backlog 8c reasonCode print, 8d, 8e, new script fixtures, the full M8 price table and session estimates, and M10 NOT done (follow-up infra-i2).

## Summary
EMR release is one validated variable (emr-7.x.y or emr-spark-8.x.y; dev = emr-spark-8.0.0). The state machine runs Hadoop -> ER -> Spark per dataset size on one cluster (Map state). Network and IAM deltas, Neptune 2.5 NCU with the new alarm, the USD 23.70 budget, loader memory and graph-loader flags, and script changes are in place.

## Files created
infra/terraform/modules/emr/files/er-step.sh; infra/terraform/modules/foundation/tests/budget.tftest.hcl; infra/terraform/environments/dev/tests/emr8_pipeline.tftest.hcl

## Files modified
Modules: emr/{main,variables,outputs}.tf, network/{main,variables}.tf, pipeline/{main,variables}.tf, stack/{main,variables}.tf, monitoring/main.tf, foundation/{main,variables,outputs}.tf, ecs/variables.tf. Roots: environments/dev/{main.tf,variables.tf,terraform.tfvars}; bootstrap/{main,variables,outputs}.tf; bootstrap/tests/boundary.tftest.hcl. Scripts: scripts/lib/common.sh, deploy.sh, plan.sh, smoke-test.sh, run-bounded-pipeline.sh, pipeline-input-template.json, pipeline-input-template.md.

## Commands run (output seen by the agent)
- `terraform fmt -check -recursive`: exit 3 once (bootstrap/tests/boundary.tftest.hcl); after `terraform fmt` on it, re-check exit 0.
- `terraform init -backend=false` (bootstrap, dev, staging, foundation): module step succeeds; bootstrap and dev then print "No valid credential sources found" for the S3 backend and exit non-zero. `terraform validate`: "Success! The configuration is valid." for bootstrap, dev and staging.
- `terraform test` (mock providers): bootstrap 37 passed / 0 failed (incl. new `phase15_iam_deltas_are_scoped`); dev 79 / 0 (70 existing + 9 new emr8_pipeline); staging 7 / 0; foundation 3 / 0.
- `bash -n` on run-bounded-pipeline.sh, lib/common.sh, deploy.sh, plan.sh, smoke-test.sh, er-step.sh: pass.
- `shellcheck -x` on run-bounded-pipeline.sh, lib/common.sh, deploy.sh: info-level only (SC2153, SC2016, SC2015, SC2034, SC1091), apparently pre-existing. plan.sh, smoke-test.sh, er-step.sh NOT shellchecked.
- Isolated `expand_sizes` test of the `{{#SIZES}}` block: two sizes -> two entries, commas correct, no leftover tokens (not run through a full `prepare`).
- `scripts/tests/run-fixtures.sh`: hit the agent's 560 s timeout (exit 124) with 229 PASS and no FAIL printed; NOT run to completion and not rerun after the later edits.

## Policy sizes (characters, no whitespace; limit 6,144)
| Policy part | Dev | Staging |
|---|---|---|
| boundary | 5,959 | 6,085 |
| apply-iam-scoped | 3,083 | 3,127 |
| apply-lifecycle (new) | 978 | 990 |
| cleanup-delete-service | 3,414 | 3,486 |
| cleanup-delete-network | 2,883 | 2,923 |
| cleanup-delete-stores | 2,717 | 2,799 |
| cleanup-delete-iam | 1,505 | 1,567 |
| cleanup-inventory | 1,683 | 1,779 |
| ops-read-observe (new) | 1,786 | 1,814 |
| ops-read-inventory | 1,311 | 1,403 |
| ops-read-verify | 1,001 | 1,017 |
| plan-state-plan | 587 | 713 |
| plan-plan-extra | 637 | 649 |
The three data-source policies (apply network-compute, apply data, refresh-read) are not measured by these tests (127 under the mock); untouched; existing estimate tests keep them under 5,500. Staging boundary is 59 characters under the limit.

## Gate status
No unexplained stateful destroy/replace: NOT RUN (no plan); expected replacement: EMR security configuration. IAM scoped: PASS in tests. Nothing public: PASS. Bounded capacity: PASS (dev 1 primary + 2 core m5.xlarge on demand, ceiling 5 instances / 20 vCPU, idle timeout and Spot exclusion unchanged; size loop 5 h timeout). No secrets in source: PASS (budget email is a variable). Scripts syntax: PASS. Human plan sign-off and code review: pending.

## Expected plan changes (not measured)
Stack add: EMR service interface endpoint (EMR8-SPECIFIC) with 1 ingress + 2 egress SG rules; aws_s3_object for er-step.sh. Change: state machine, S3 gateway endpoint policy, EMR security configuration (replace), EC2 role policy, Neptune max 4 -> 2.5, capacity alarm, loader task definitions (memory 2048), EMR SGs (`revoke_rules_on_delete`, state only). Destroy: only the security configuration replacement. Bootstrap: budget update in place (50 -> 23.70, new alerts, cost_types); new policy parts apply-lifecycle and ops-read-observe; boundary and cleanup policy changes.

## EMR8-SPECIFIC changes (all switch off with `emr_release_label = "emr-7.10.0"`)
modules/emr/main.tf: `is_emr8`; security configuration omits EMRFS S3EncryptionConfiguration (local-disk and EBS encryption stay); EC2 role s3:AbortMultipartUpload (output prefixes) and s3:ListBucketMultipartUploads (curated + artifact). modules/network: endpoint `aws.api.<region>.emr-service-cell01` (verified in AWS docs), 443 ingress on the service SG from the VPC CIDR, 443 egress from primary and core SGs, instance-data-0/1 buckets in the S3 gateway endpoint policy. modules/stack/main.tf: `emr8_service_endpoint = startswith(label, "emr-spark-8.")`. modules/pipeline/main.tf: Applications = [Spark] on 8.x (UNVERIFIED that a Hadoop custom-JAR step runs without the Hadoop application). The Hadoop custom-JAR step is valid on 7.x too. Not EMR8-specific (both): repo.us-east-1.emr.amazonaws.com read, aws157-logs-prod PutObject-only, `revoke_rules_on_delete`.

## Two-cluster fallback
Documented only (> 1 h): second CreateCluster/Terminate pair in modules/pipeline; split the Map iterator so Hadoop and ER run on a 7.10 cluster and Spark on the 8.x cluster; second emr module instance; shared SGs and 8.x endpoint.

## New state machine input
`prepare`: `--size LABEL=RUN_ID` (1-5, ordered, unique) and `--loader-size` (default the last); loaders run for that ONE size (recorded as `loader_size=` in the bundle). Hadoop stage list includes `source-normalize`. Cost cap 5.00; `--approved-instances` <= 5 unchanged. Other new params in pipeline-input-template.md.

## ER step
Step runs `bash -c 'aws s3 cp "$1" /tmp/er-step.sh && exec bash /tmp/er-step.sh "${@:2}"' _ <uri> <9 args>`; fixed script, every argument regex-validated and quoted; copies works, profiles and candidates from the Hadoop run prefix, runs ResolveCli (`-Xmx6g`, policy er-policy-v2, no model client), writes `entity-resolution/{decisions.jsonl,errors.jsonl,summary.json}`, fails on non-zero CLI exit. No ER code change needed (ResolveCli takes directories recursively). UNVERIFIED: `aws` CLI and `java` on the emr-spark-8 primary; primary disk/memory at ~100k works. entity-resolution-engineer's candidate-count/memory report still owed before S1.

## Graph loader
ECS loader task 2048 MiB at 512 CPU (75% heap = 1,536 MiB); variables `loader_memory` / `loader_cpu` in modules/ecs. Command `["--output-root", GRAPH_OUTPUT_ROOT, ...flags]`; flags from `--param`, validated: GRAPH_RECORDS_PER_JOB (default 100000), GRAPH_VERIFY_BATCHES (default true), GRAPH_LOAD_SCOPE (default full; reduced requires GRAPH_REDUCED_WINDOW=YYYY-YYYY); optional GRAPH_ROWS_PER_FILE, GRAPH_LOADER_PARALLELISM (LOW|MEDIUM|HIGH), GRAPH_INVENTORY (auto|full|lazy). Flag names taken from storage-engineer's statement, NOT checked against the loader's CLI parser.

## Neptune and budget
Dev Neptune max 2.5 / min 1; capacity alarm Average, period 900, 4 of 4, threshold 2.25; tests updated. Budget is `module.foundation.aws_budgets_budget.project` in the bootstrap tier already (NO state move or import); limit "23.70", MONTHLY, include_credit = false, ACTUAL 50/80/100 % and FORECASTED 100 %. Possible cosmetic diff "23.70" vs "23.7" (UNVERIFIED). Email from existing variable `budget_alert_emails`, supplied via an untracked tfvars (e.g. bootstrap/local.auto.tfvars) or `TF_VAR_budget_alert_emails='["you@example.com"]'`. No budgets actions added (bootstrap applied by the human admin identity). Console budget not modelled.

## IAM deltas
- tf-apply (new part lifecycle): elasticmapreduce:DeleteSecurityConfiguration; application-autoscaling:DeleteScalingPolicy, DeregisterScalableTarget; cloudwatch:DeleteAlarms on alarm:scholarchain-dev-*; states:UntagResource.
- ops-read (new part observe): EMR describe/list/get (tag-scoped); states ListExecutions, DescribeExecution, GetExecutionHistory (name-scoped); cloudwatch GetMetricData/GetMetricStatistics/ListMetrics (Region only), GetDashboard; application-autoscaling reads; sqs:GetQueueAttributes; s3:GetObject on `scholarchain-dev-*/logs/env=dev/*`. logs:DescribeLogGroups already present (InventoryListings statement).
- tf-cleanup: states:StopExecution, ListExecutions (name-scoped); elasticmapreduce:SetTerminationProtection (tag-scoped); ec2:DeleteNetworkInterface added to the tag-scoped statement.
- Boundary: tag-on-create actions (AddTags, Put*Policy on aws:RequestTag/Environment) merged into the EmrLaunch statement to stay under 6,144; Step Functions role has a separate sibling statement; DenyStateBucket ARNs collapsed to one `<bucket>*` (a Deny, harmless widening).
- Walked every created/changed resource for apply-time gaps: none further found. Replacing an interface endpoint would need ec2:DeleteVpcEndpoints (cleanup-only), so change such an endpoint by destroy.

## Decisions needed (human)
1. ops-read s3:GetObject on logs/ returns AccessDenied for SSE-KMS objects unless kms:Decrypt is granted. NOT added (needs explicit security approval; an existing test forbids it).
2. ENIs left by Fargate tasks may be untagged, so tag-scoped ec2:DeleteNetworkInterface may not cover them.

## Backlog
8a done (`sc_json_get` accepts pretty or compact; deploy.sh writes pretty outputs.json via `sc_json_pretty`). 8b done (plan.sh exit 3 when HEAD has no package manifest while others exist; prepare already checks the packaged commit). 8c partly (default port 18080, refuses an in-use port, `curl -fsS`); NOT done: printing abstention.reasonCode; 8d; 8e; new fixtures; M10.

## M8: NOT DONE
No unit price read from AWS pricing pages this run. Baseline from D-01 only: ~USD 0.36/h (S1 <= 6 h: ~2.2 USD baseline before EMR/Bedrock/loader; S2 <= 5 h: ~1.8 USD). Headroom under USD 5 not computed.

## Cross-owner items (nothing edited)
- dataset-engineer: confirm the raw subset layout assumed by RAW_SUBSET_PREFIX: `<prefix><label>/dblp-subset.xml.gz` and `<label>/dblp.dtd`.
- spark-engineer or human: one spark-job-settings-v2 file per size at `<SPARK_SETTINGS_PREFIX><label>.json`, with `inputs.erDecisions` set to the ER output path.

## Human actions (in order, after code review, on a committed clean tree)
1. Check emr-spark-8.0.0; create AWSServiceRoleForEMRCleanup via CLI if missing. If the label check fails, `emr_release_label = "emr-7.10.0"` switches the 8.x pieces off, but 7.10 cannot run the Spark 4 jar (two-cluster fallback only).
2. Decide kms:Decrypt for ops-read.
3. `bash scripts/tests/run-fixtures.sh` to completion; gate 1; `terraform fmt -check -recursive` and `terraform test` in bootstrap, environments/dev, environments/staging, modules/foundation.
4. Bootstrap plan with sso_account_id, sso_role_name, state_bucket_name, budget_alert_emails from untracked inputs; review; human applies with the admin identity.
5. `bash scripts/package.sh` (never commit between package.sh and plan.sh).
6. `bash scripts/plan.sh --env dev`; review counts, security configuration replacement, EMR endpoint, IAM changes, cost.
7. Human-only apply/teardown steps stay with the human.
