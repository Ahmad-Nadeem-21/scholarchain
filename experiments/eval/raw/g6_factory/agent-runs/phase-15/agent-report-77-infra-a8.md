# Agent report 77: infra-engineer, work order infra-a8 (Phase 15: snapshot tag grant, plan commands, upload-key cross-check, D-11)

The orchestrator archived this final report from the subagent hand-back (condensed). No sbt, no AWS, no apply, no git writes.

1. infra/terraform/bootstrap/main.tf: the neptune-restore part (`apply_restore_statements`) gains statement `TagSourceSnapshotOfThisEnvironment`: Action rds:AddTagsToResource only; Resource `local.arn_rds_cluster_snp` = arn:aws:rds:us-east-1:<acct>:cluster-snapshot:scholarchain-dev-*; no other wildcard, no condition. bootstrap/tests/boundary.tftest.hcl: the part holds exactly 2 statements; the new one pinned by Sid, Effect, single action, single resource, no condition; the no create/copy/share/delete guard still passes. terraform fmt -check exit 0; validate valid; terraform test (bootstrap) 38 passed, 0 failed (incl. the 6144-character limit and 5500 estimate). Expected bootstrap delta vs last applied state: +2 (aws_iam_policy.apply["neptune-restore"], aws_iam_role_policy_attachment.apply["neptune-restore"]), 0 change, 0 destroy (the real plan may also show earlier uncommitted change-set-1 bootstrap work; any destroy/replace is unexpected).

2. Commands (Git Bash, repo root). Bootstrap (state in S3; admin SSO profile `scholarchain`; next plan file -6):
```
cd /c/Users/konum/Documents/scholarchain
aws sso login --profile scholarchain
export AWS_PROFILE=scholarchain
terraform -chdir=infra/terraform/bootstrap init -reconfigure -backend-config=$HOME/scholarchain/bootstrap-dev.s3.tfbackend
terraform -chdir=infra/terraform/bootstrap plan -var-file=../../../.ops/bootstrap-dev.tfvars -out=../../../.ops/bootstrap-dev-6.tfplan
terraform -chdir=infra/terraform/bootstrap show -no-color ../../../.ops/bootstrap-dev-6.tfplan > .ops/bootstrap-dev-6-plan.txt
sha256sum .ops/bootstrap-dev-6.tfplan
```
Paste back: the sha256 line; `grep -E '^Plan:' .ops/bootstrap-dev-6-plan.txt` (expected `Plan: 2 to add, 0 to change, 0 to destroy`); `grep -nE '^  # ' .ops/bootstrap-dev-6-plan.txt`; `grep -nE 'rds:|cluster-snapshot|cluster:scholarchain|subgrp:|cluster-pg:' .ops/bootstrap-dev-6-plan.txt` (3 restore/describe actions on 4 ARNs plus AddTagsToResource on cluster-snapshot:scholarchain-dev-*). After review, the human alone: `terraform -chdir=infra/terraform/bootstrap apply ../../../.ops/bootstrap-dev-6.tfplan` then `terraform -chdir=infra/terraform/bootstrap output`. If Terraform cannot read the SSO cache, use the export-credentials pattern and unset afterwards.
Dev S1 plan prerequisites: commit, then package.sh for that HEAD (no commit between package.sh and plan.sh; plan.sh refuses a dirty tree or unpackaged HEAD); check .ops/dev.tfvars (real snapshot_label for this run, not smoke-fixture-1; alarm_emails; no leftover smoke-fixture extra_environment); graph_windows, embedding_max_receive_count 5 and embedder_max_requests_per_minute 13 come from terraform.tfvars; do not use .ops/dev-tasks.tfvars here.
```
export AWS_PROFILE=scholarchain-dev-tf-plan
export TF_CLI_ARGS_init="-backend-config=$HOME/scholarchain/dev.s3.tfbackend"
bash scripts/plan.sh --env dev --var-file .ops/dev.tfvars --set-var keep_final_snapshot=true
```
Output in .ops/dev/<sha12>-<UTC>/ (plan.tfplan, plan.sha256, plan.txt, plan-summary.txt, plan-manifest.env with tfvar_keep_final_snapshot=true, plan.log), pointer .ops/dev/LATEST; record the printed plan and manifest sha256. Expected: destroy 0 and no "must be replaced"; no data-tier create/change/destroy/replace except the SQS work queue in-place redrive 3 -> 5 if it exists; aws_neptune_cluster.this "will be created" with skip_final_snapshot = false and final_snapshot_identifier scholarchain-dev-bounded-graph-final-<time> (known after apply); if the cluster already exists, stop (tear the session stack down first); adds = session stack as in Phase 14 plus the three infra-a7 resources.

3. Upload keys: template/prepare read `{{RAW_SUBSET_PREFIX}}size={{SIZE}}/dblp-subset.xml`, `{{RAW_DBLP_PREFIX}}dblp.dtd` (s3:// ending .dtd), `{{ENRICH_<SRC>_PREFIX}}size={{SIZE}}/{openalex-works,openalex-authors,crossref-works,orcid-records}.jsonl.gz`. RUNBOOK 8.3 (datasets/RUNBOOK-phase15.md:165-203) matches exactly (DTD raw/dblp/snapshot_date=$D/dblp.dtd; subset/dblp/snapshot_date=$D/subset_rule=dblp-subset-v1/size=$S/dblp-subset.xml for n10000/n30000/n100000; enrichment subset/<src>/snapshot_date=$E/subset_rule=<src>-subset-v1/size=<label>/<file>.jsonl.gz; bucket scholarchain-dev-raw-<acct>, modules/data_lake/main.tf:29). Human parameters: prefixes end with `/`; size labels n10000 etc.; D=2026-11-01. Stale RUNBOOK text (dataset-engineer): line 100 ("one size= prefix") vs the template's single file; lines 206 and 208 say the template still uses .xml.gz (now .xml); sections 6 and 6b (lines 59-100) superseded by 8.3 for DBLP, and the --recursive upload at 68-72 contradicts 8.3. No defect on infra's side.
Open: bootstrap apply needs code review and human approval of the IAM change; provider restore behaviour UNVERIFIED until the first S2 apply.
