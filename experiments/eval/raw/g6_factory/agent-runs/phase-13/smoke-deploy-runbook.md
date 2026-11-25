# Phase 14 smoke-deploy runbook (for the human)

Assembled by the orchestrator, 2026-11-06, from the Phase 13 scripts, `infra/terraform/README.md` and the archived reports. No agent has made an AWS call. Every AWS command here is run by the human (D-03 item 4).

> **Run every command in Git Bash, not PowerShell.** Start in the repository root: `cd C:/Users/konum/Documents/scholarchain`. Every `scripts/*.sh` step needs bash. The guard and the scripts parse POSIX shell only.

`<acct>` is the account ID. `<DIR>` is a directory a script prints. Untracked inputs go under `.ops/` (git-ignored) or `~/scholarchain/`.

## Before the session (decisions that change what the session can reach)
- **Parquet reader** (report 04, blocker 1). Without it the fixture load stops at the graph loader (exit 8), and the smoke query has no graph or vectors to answer from.
- **B10 IAM read grant** (report 06). Without it the run loader fails with AccessDenied.
- Phase 13 committed, with a clean tree.

## S0. Once: tools and identity
1. Install the Session Manager plugin for Windows. Download https://s3.amazonaws.com/session-manager-downloads/plugin/latest/windows/SessionManagerPluginSetup.exe and run it. Then check it in a new Git Bash window: `session-manager-plugin --version`.
2. AWS CLI v2.17 or later (needed for `put-object --if-none-match`): `aws --version`.
3. Log in and confirm the identity:
   ```
   aws sso login --profile scholarchain
   aws sts get-caller-identity --profile scholarchain
   ```
   The ARN must contain `AWSReservedSSO_AdministratorAccess_2bba6f730bc64584`.
4. Check the role path (review 1). It must be `/aws-reserved/sso.amazonaws.com/` with no Region segment, or the trust fails closed:
   ```
   aws iam get-role --profile scholarchain --role-name AWSReservedSSO_AdministratorAccess_2bba6f730bc64584 --query Role.Path
   ```
5. Budget name check. Your console budget must NOT be named `scholarchain-project-budget`, or the bootstrap apply fails (D-03 item 5):
   ```
   aws budgets describe-budgets --profile scholarchain --account-id <acct> --query 'Budgets[].BudgetName'
   ```

## S1. Bootstrap apply (once; your SSO profile)
Write `.ops/bootstrap-dev.tfvars`:
```
environment         = "dev"
sso_account_id      = "<acct>"
sso_role_name       = "AWSReservedSSO_AdministratorAccess_2bba6f730bc64584"
allowed_account_id  = "<acct>"
state_bucket_name   = "scholarchain-tfstate-dev-<acct>"
budget_alert_emails = ["<you@example>"]
```
Then:
```
export AWS_PROFILE=scholarchain
terraform -chdir=infra/terraform/bootstrap init -reconfigure
terraform -chdir=infra/terraform/bootstrap plan -var-file=../../../.ops/bootstrap-dev.tfvars -out=../../../.ops/bootstrap-dev.tfplan
terraform -chdir=infra/terraform/bootstrap show -no-color ../../../.ops/bootstrap-dev.tfplan > .ops/bootstrap-dev-plan.txt
sha256sum .ops/bootstrap-dev.tfplan
terraform -chdir=infra/terraform/bootstrap apply ../../../.ops/bootstrap-dev.tfplan
terraform -chdir=infra/terraform/bootstrap output
```
- **Expected:** about 43 adds, 0 changes, 0 destroys (counted from the code, not measured). Read `.ops/bootstrap-dev-plan.txt` before the apply.
- KMS may briefly refuse the state key policy while the new roles propagate. If so, re-plan and re-apply; never edit the key policy by hand.

## S1b. Move the bootstrap state into the new bucket (D-03 item 6)
1. Write `~/scholarchain/bootstrap-dev.s3.tfbackend`:
   ```
   bucket     = "<output state_bucket_name>"
   key        = "bootstrap/dev/terraform.tfstate"
   kms_key_id = "<output state_kms_key_arn>"
   ```
2. Copy the template: `cp infra/terraform/bootstrap/backend.tf.after-first-apply infra/terraform/bootstrap/backend.tf`
3. Migrate and confirm:
   ```
   terraform -chdir=infra/terraform/bootstrap init -migrate-state -backend-config=$HOME/scholarchain/bootstrap-dev.s3.tfbackend
   terraform -chdir=infra/terraform/bootstrap state list
   ```
   Answer yes to the copy. `state list` must show the same addresses.
4. Delete the local `infra/terraform/bootstrap/terraform.tfstate*`, then commit `bootstrap/backend.tf` (a manual action to disclose in `human-gate.md`).

## S2. Profiles and the dev backend (once)
1. Add four profiles to `~/.aws/config`: `scholarchain-dev-tf-plan`, `-tf-apply`, `-ops-read` and `-tf-cleanup`. Each gets `role_arn = <bootstrap output>`, `source_profile = scholarchain` and `region = us-east-1`.
2. Write `~/scholarchain/dev.s3.tfbackend` (`bucket` and `kms_key_id` as above; the key is in source).
3. In every Git Bash session that runs the scripts:
   ```
   export SCHOLARCHAIN_BACKEND_CONFIG=$HOME/scholarchain/dev.s3.tfbackend
   export SCHOLARCHAIN_ALLOWED_ACCOUNT_ID=<acct>
   ```
4. The first `terraform init` against the bucket checks the `env:/*` list permission (unverified live).

## S3. Plan 1 (infrastructure only)
Write `.ops/dev.tfvars`. The values come from the fixture README (report 05):
```
snapshot_label = "smoke-fixture-1"
alarm_emails   = ["<you@example>"]
extra_environment = {
  SCHOLARCHAIN_GRAPH_WINDOWS           = "2020-2021,2022-2023"
  SCHOLARCHAIN_GRAPH_POLICY_VERSION    = "graph-policy-smoke-v1"
  SCHOLARCHAIN_IDENTITY_POLICY_VERSION = "identity-policy-smoke-v1"
}
```
- `extra_environment` is a `map(string)` and `alarm_emails` is a `list(string)` (`environments/dev/variables.tf:61-65,127-131`), checked 2026-11-06.

Run the plan:
```
AWS_PROFILE=scholarchain-dev-tf-plan bash scripts/plan.sh --env dev --var-file .ops/dev.tfvars
```
Read `<DIR>/plan.txt` and `plan-summary.txt`. Check for 0 destroys, then record the two checksums it prints.

## S4. Apply 1 (billing starts here)
```
AWS_PROFILE=scholarchain-dev-tf-apply bash scripts/deploy.sh apply --env dev --plan-dir <DIR> --approved-checksum <plan sha> --approved-manifest-sha256 <manifest sha> --skip-image-check
```

## S5. Secrets (values set by you)
The format is contract v3, section 8. The stored hash is the SHA-256 of the secret half only.
```
S=$(openssl rand -hex 32); H=$(printf '%s' "$S" | sha256sum | cut -d' ' -f1)
aws secretsmanager put-secret-value --profile scholarchain --secret-id <api_auth_secret_arn> --secret-string "{\"keys\":[{\"keyId\":\"smoke\",\"sha256\":\"$H\",\"permissions\":[\"query\",\"read\"]}]}"
aws secretsmanager put-secret-value --profile scholarchain --secret-id <smoke_token_secret_arn> --secret-string "smoke~$S"; unset S H
```

## S6. Package
```
AWS_PROFILE=scholarchain bash scripts/package.sh --env dev
```

## S7. Plan 2 and apply 2 (api task on; the worker stays at 0 under Phase 12 residual 5)
Write `.ops/dev-tasks.tfvars` containing `api_min_tasks = 1`. Then:
```
AWS_PROFILE=scholarchain-dev-tf-plan bash scripts/plan.sh --env dev --var-file .ops/dev.tfvars --var-file .ops/dev-tasks.tfvars
AWS_PROFILE=scholarchain-dev-tf-apply bash scripts/deploy.sh apply --env dev --plan-dir <DIR2> --approved-checksum <sha> --approved-manifest-sha256 <sha>
```

## S8. Verify
```
AWS_PROFILE=scholarchain-dev-ops-read bash scripts/deploy.sh verify --env dev --allow-zero-tasks
```

## S9. Fixture load
1. Make the retargeted copy (the target must be exact):
   ```
   SMOKE_FIXTURE_S3_ROOT=s3://<curated bucket>/graph/env=dev/scope=bounded SMOKE_FIXTURE_OUT_DIR=$HOME/scholarchain/fixture-dev sbt "sparkAnalytics/testOnly scholarchain.spark.smoke.SmokeFixtureSpec"
   ```
2. Prepare, then read the printed bundle:
   ```
   AWS_PROFILE=scholarchain bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --fixture-dir $HOME/scholarchain/fixture-dev --approval-ref phase-14-smoke
   ```
3. Start with the bundle checksum you approved:
   ```
   AWS_PROFILE=scholarchain bash scripts/run-bounded-pipeline.sh load-fixture-start --env dev --prepared-dir <PDIR> --approved-bundle-sha256 <bundle sha>
   ```
   The loaders run in order: run (with summary texts), then graph, then vector.
   - Exit 8 means no Parquet reader is linked.
   - Exit 5 with AccessDenied means B10 is missing.

## S10. Smoke test (your SSO profile)
```
AWS_PROFILE=scholarchain SCHOLARCHAIN_SMOKE_QUESTION="Who are the coauthors of Alma Testfixture and which joint publications support that?" bash scripts/smoke-test.sh --env dev
```
The secret ID defaults to the `smoke_token_secret_arn` output.

## S11. Evidence, then session cleanup (the same day)
```
bash scripts/archive-evidence.sh --env dev
AWS_PROFILE=scholarchain-dev-ops-read bash scripts/cleanup.sh inventory --env dev
AWS_PROFILE=scholarchain-dev-tf-plan  bash scripts/cleanup.sh plan --env dev --mode session --session-dir <SDIR> --var-file .ops/dev.tfvars
AWS_PROFILE=scholarchain-dev-tf-cleanup bash scripts/cleanup.sh apply --env dev --mode session --session-dir <SDIR> --approved-checksum <sha> --approved-manifest-sha256 <sha> --confirm DESTROY-SESSION-dev-<acct>
AWS_PROFILE=scholarchain-dev-ops-read bash scripts/cleanup.sh report --env dev --mode session --session-dir <SDIR>
```
- What stays: S3, DynamoDB, vectors, ECR, KMS, the secrets and the queues.
- Neptune is destroyed with no snapshot, so each session reloads the graph (rerun S9).

## Expected cost (estimates from list prices, not verified this session)
| While the session stack is up | USD per hour |
|---|---|
| 13 interface endpoints, one AZ | ≈0.13 |
| Neptune Serverless, 1 NCU minimum (4 NCU maximum ≈0.64) | ≈0.16 |
| Internal ALB | ≈0.03 |
| Fargate api task (0.5 vCPU, 1 GB) | ≈0.025 |
| t3.nano demo host | ≈0.005 |
| KMS, secrets, dashboard and alarms (prorated) | ≈0.01 |
| **Total** | **≈0.36 idle, ≈0.85 at the Neptune maximum** |

- A 3-hour session is about USD 1.1-2.6.
- The loaders (three short Fargate tasks), Titan and Nova calls are cents.
- No EMR runs in scope (b).
- After teardown, about USD 0.01 per hour or less.
