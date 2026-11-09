# Phase 14 smoke-deploy runbook (for the human), revision 2

The orchestrator assembled this on 2026-11-06. It supersedes `phase-13/smoke-deploy-runbook.md`, which is kept unchanged as the committed Phase 13 record. No agent has made an AWS call. The human runs every AWS command (phase-13 D-03 item 4).

**Changes from the Phase 13 revision** (phase-14 D-02, plus the read-only S9 trace on 2026-11-06):
1. **S9 now runs before S7.** The api's `/readyz` returns 503 until the graph and vector run pointers are open (`modules/services/.../ops/OpsRoutes.scala:19-52`). The ALB health check is `/readyz` (`modules/alb/variables.tf:32-35`), and the api service has a rollback circuit breaker (`modules/ecs/main.tf:157-160`). In the old order, apply 2 would start an api that cannot become ready before any data is loaded, so the deployment would trip the breaker. The loader task definitions already exist after apply 1, and plan 1 already binds `image_tag` to the commit (`scripts/plan.sh:273`). So once S6 has pushed the image, S9 can run.
2. **Prerequisites changed.** The Parquet reader (D-02 item 1), B10 (item 2) and B11 (the api scope-marker read, pending your decision) must be in the commit you deploy.
3. **Exit-code hints in S9 and S10 are updated**, and **Bedrock model access is now checked in S0**.

> **Run every command in Git Bash, not PowerShell.** Start in the repository root: `cd C:/Users/konum/Documents/scholarchain`. Every `scripts/*.sh` step needs bash. The guard and the scripts parse POSIX shell only.

`<acct>` is the account ID. `<DIR>` is a directory that a script prints. Untracked inputs go under `.ops/` (git-ignored) or `~/scholarchain/`.

## Before the session
- **Commit:** the Phase 14 prep commit (reader, B10, B11, CI SHAs, README) is committed. The tree is clean, and `sbt check` plus `check.sh --skip-sbt` were green on it. Every plan, the package and the fixture load bind to this HEAD.
- **Without the reader:** all three S9 loaders exit 8. The run loader needs the reader too, because S9 passes `--with-summary-texts` (`RunLoaderMain.scala:73`).
- **Without B10:** the run and vector loaders fail with AccessDenied (exit 5) on the fixture's Parquet tables.
- **Without B11:** S10 fails even though S9 succeeded. Each answer that carries evidence records an evidence bundle. `EvidenceBundle.record` first reads `scholarchain-target/env=dev/scope.json` in the **artifact** bucket (`EvidenceBundle.scala:461`, `KeyLayout.scala:123,215`). The api role has no grant on that key (`modules/iam/main.tf:181-198`), so the query fails as store-unavailable and smoke check `query-answered` fails.

## S0. Once: tools, identity, model access
1. Install the Session Manager plugin for Windows. Download https://s3.amazonaws.com/session-manager-downloads/plugin/latest/windows/SessionManagerPluginSetup.exe and run it. Then check it in a new Git Bash window: `session-manager-plugin --version`.
2. Check the AWS CLI. You need v2.17 or later for `put-object --if-none-match`: `aws --version`.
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
5. Check the budget name. Your console budget must NOT be named `scholarchain-project-budget`, or the bootstrap apply fails (phase-13 D-03 item 5):
   ```
   aws budgets describe-budgets --profile scholarchain --account-id <acct> --query 'Budgets[].BudgetName'
   ```
6. **New: Bedrock model access.** Titan Text Embeddings v2 (`amazon.titan-embed-text-v2:0`, confirmed in spike Part A) and Nova 2 Lite (`us.amazon.nova-2-lite-v1:0`, spike Part B) must both be enabled in us-east-1. Without Titan, the vector loader fails in S9. Without Nova, synthesis fails in S10.

## S1. Bootstrap apply (once, with your SSO profile)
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
- **Expected:** about 43 adds, 0 changes and 0 destroys. This count comes from reading the code, not from a real plan. Read `.ops/bootstrap-dev-plan.txt` before the apply.
- KMS may briefly refuse the state key policy while the new roles propagate. If it does, re-plan and re-apply. Never edit the key policy by hand.

## S1b. Move the bootstrap state into the new bucket (phase-13 D-03 item 6)
1. Write `~/scholarchain/bootstrap-dev.s3.tfbackend`:
   ```
   bucket     = "<output state_bucket_name>"
   key        = "bootstrap/dev/terraform.tfstate"
   kms_key_id = "<output state_kms_key_arn>"
   ```
2. Copy the template: `cp infra/terraform/bootstrap/backend.tf.after-first-apply infra/terraform/bootstrap/backend.tf`
3. Migrate, then confirm:
   ```
   terraform -chdir=infra/terraform/bootstrap init -migrate-state -backend-config=$HOME/scholarchain/bootstrap-dev.s3.tfbackend
   terraform -chdir=infra/terraform/bootstrap state list
   ```
   Answer yes to the copy. `state list` must show the same addresses as before.
4. Delete the local `infra/terraform/bootstrap/terraform.tfstate*`. Then commit `bootstrap/backend.tf`, and disclose that manual action in `human-gate.md`.
   - **Commit `backend.tf` before S3.** `plan.sh`, `package.sh` and `load-fixture-start` all need a clean tree and bind to HEAD. Every later step then uses this new HEAD.

## S2. Profiles and the dev backend (once)
1. Add four profiles to `~/.aws/config`: `scholarchain-dev-tf-plan`, `-tf-apply`, `-ops-read` and `-tf-cleanup`. Each one gets `role_arn = <bootstrap output>`, `source_profile = scholarchain` and `region = us-east-1`.
2. Write `~/scholarchain/dev.s3.tfbackend`, with `bucket` and `kms_key_id` as in S1b. The key itself is in source.
3. Run these in every Git Bash session that runs the scripts:
   ```
   export SCHOLARCHAIN_BACKEND_CONFIG=$HOME/scholarchain/dev.s3.tfbackend
   export SCHOLARCHAIN_ALLOWED_ACCOUNT_ID=<acct>
   ```
4. The first `terraform init` against the bucket exercises the `env:/*` list permission, which has not been verified live.

## S3. Plan 1 (infrastructure only)
Write `.ops/dev.tfvars`. The values come from the fixture README (`modules/spark/src/test/resources/smoke-fixture/README.md`):
```
snapshot_label = "smoke-fixture-1"
alarm_emails   = ["<you@example>"]
extra_environment = {
  SCHOLARCHAIN_GRAPH_WINDOWS           = "2020-2021,2022-2023"
  SCHOLARCHAIN_GRAPH_POLICY_VERSION    = "graph-policy-smoke-v1"
  SCHOLARCHAIN_IDENTITY_POLICY_VERSION = "identity-policy-smoke-v1"
}
```
`extra_environment` reaches both the api and the three loaders (`modules/stack/main.tf:33-48,78-89`).

Run the plan:
```
AWS_PROFILE=scholarchain-dev-tf-plan bash scripts/plan.sh --env dev --var-file .ops/dev.tfvars
```
Read `<DIR>/plan.txt` and `plan-summary.txt`. Check that there are 0 destroys, then record the two checksums the script prints.

## S4. Apply 1 (billing starts here)
```
AWS_PROFILE=scholarchain-dev-tf-apply bash scripts/deploy.sh apply --env dev --plan-dir <DIR> --approved-checksum <plan sha> --approved-manifest-sha256 <manifest sha> --skip-image-check
```

## S5. Secrets (you set the values)
The format is contract v3, section 8. The stored hash is the SHA-256 of the secret half only.
```
S=$(openssl rand -hex 32); H=$(printf '%s' "$S" | sha256sum | cut -d' ' -f1)
aws secretsmanager put-secret-value --profile scholarchain --secret-id <api_auth_secret_arn> --secret-string "{\"keys\":[{\"keyId\":\"smoke\",\"sha256\":\"$H\",\"permissions\":[\"query\",\"read\"]}]}"
aws secretsmanager put-secret-value --profile scholarchain --secret-id <smoke_token_secret_arn> --secret-string "smoke~$S"; unset S H
```

## S6. Package (pushes the image tagged with the plan-1 commit)
```
AWS_PROFILE=scholarchain bash scripts/package.sh --env dev
```
**Footprint note (D-04 item 3, accepted).** The services fat jar grew from 43.7 MiB to 103.7 MiB (+62.9 MB) with the Parquet reader. Of that, 50 MB is the Hadoop client api and runtime (`agent-report-09-build-p1b.md`). Record these two times in the deployment notes:
- **ECR push duration:** `time` the package step.
- **Task startup:** in S7, the time from the api task's `PROVISIONING` to `RUNNING` and the first healthy `/readyz`. Also the S9 loader task start-up, from the `fixture-load-evidence.env` start and stop times.
Optional check that the infrastructure is up (the api is still at 0 tasks):
```
AWS_PROFILE=scholarchain-dev-ops-read bash scripts/deploy.sh verify --env dev --allow-zero-tasks
```

## S9. Fixture load (moved here, before S7)
1. Make the retargeted copy. The target must be exact. sbt runs here, so the sbt lock must be free:
   ```
   SMOKE_FIXTURE_S3_ROOT=s3://<curated bucket>/graph/env=dev/scope=bounded SMOKE_FIXTURE_OUT_DIR=$HOME/scholarchain/fixture-dev sbt "sparkAnalytics/testOnly scholarchain.spark.smoke.SmokeFixtureSpec"
   ```
2. Prepare, then read the bundle it prints:
   ```
   AWS_PROFILE=scholarchain bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --fixture-dir $HOME/scholarchain/fixture-dev --approval-ref phase-14-smoke
   ```
3. Start it with the bundle checksum you approved:
   ```
   AWS_PROFILE=scholarchain bash scripts/run-bounded-pipeline.sh load-fixture-start --env dev --prepared-dir <PDIR> --approved-bundle-sha256 <bundle sha>
   ```
   The loaders run in order: run (with summary texts), then graph, then vector. If one fails:
   - **Exit 5 with AccessDenied:** B10 is not in the applied plan.
   - **Exit 8:** the deployed image has no Parquet reader. Check that the image tag equals the prep commit.
   - **Exit 9:** an unexpected class on the reader path. A Hadoop class or a snappy native-library load failure on the read-only root (only `/tmp` is writable, `modules/ecs/main.tf:366-374`) is the likeliest cause. Take the CloudWatch log of that loader task to incident-responder.
   - **Vector loader refuses to advance its pointer:** `storage.vector_max_rejects` defaults to 0 (`modules/core/src/main/resources/reference-v1.yaml:33`). One Titan or put reject stops it. Rerunning is safe.
   - **Run loader scope mismatch:** dev was previously claimed by a different scope. That only happens if this environment was used before.

## S7. Plan 2 and apply 2 (api task on; the worker stays at 0, Phase 12 residual 5)
This runs only after S9 exits 0, so `/readyz` can pass on the first rollout. Write `.ops/dev-tasks.tfvars` containing `api_min_tasks = 1`, then:
```
AWS_PROFILE=scholarchain-dev-tf-plan bash scripts/plan.sh --env dev --var-file .ops/dev.tfvars --var-file .ops/dev-tasks.tfvars
AWS_PROFILE=scholarchain-dev-tf-apply bash scripts/deploy.sh apply --env dev --plan-dir <DIR2> --approved-checksum <sha> --approved-manifest-sha256 <sha>
```
Plan 2 must show only the api service change (desired count) and no other replacement.

## S8. Verify
```
AWS_PROFILE=scholarchain-dev-ops-read bash scripts/deploy.sh verify --env dev --allow-zero-tasks
```
`services-stable` needs `rollout=COMPLETED` (`scripts/deploy.sh:449-470`). If the rollout fails with `/readyz` 503 codes `GRAPH_PORT_NOT_OPEN` or `VECTOR_PORT_NOT_OPEN`, S9 did not complete.

## S10. Smoke test (your SSO profile). Known issue (D-07): LLM planning and synthesis on Nova

**What to expect under D-07.** Spike attempt 6 got no question past the Nova planner and synthesis (`decisions.md` D-07). The smoke question goes through `POST /v1/query`, so `query-answered` is **expected to FAIL** with "ABSTAINED". The checks that depend on its answer will then fail or be skipped too: `claim-evidence` and probably `idempotent-replay`. Record this as the known issue in the deployment report and in `human-gate.md`; it is not a deployment failure.

The checks that must still PASS: `healthz`, `readyz` (this proves the graph and vector pointers are open, so S9 loaded the data), `auth-required`, `metrics-not-routed`, `idempotency-conflict` and `missing-idempotency-key`.

**Deterministic path: graph evidence for Alma's coauthors (14-I3, approved under D-08).** Run `smoke-test.sh` once per window:
```
AWS_PROFILE=scholarchain SCHOLARCHAIN_SMOKE_QUESTION="Who are the coauthors of Alma Testfixture and which joint publications support that?" SCHOLARCHAIN_SMOKE_NODE_ID=scr:v2:b6536582f8c652cbe9010d0c377fbdc6 SCHOLARCHAIN_SMOKE_WINDOW=2020-2021 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh --env dev
AWS_PROFILE=scholarchain SCHOLARCHAIN_SMOKE_QUESTION="Who are the coauthors of Alma Testfixture and which joint publications support that?" SCHOLARCHAIN_SMOKE_NODE_ID=scr:v2:b6536582f8c652cbe9010d0c377fbdc6 SCHOLARCHAIN_SMOKE_WINDOW=2022-2023 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh --env dev
```
- **Expect `::check:: graph-node PASS` and `::check:: graph-neighbors PASS`** in both runs.
  - 2020-2021 has 3 neighbours: Boris `scr:v2:1be54885…`, Cleo `scr:v2:93b499e2…` and Dario `scr:v2:7aed47d2…`.
  - 2022-2023 has 3 neighbours: D. Testfixture `scr:v2:64cb3a4f…`, Elin `scr:v2:ce5a3438…` and Farid `scr:v2:5c2725f2…`.
  - The evidence file records the neighbour IDs.
- **Both runs exit 5,** because `query-answered` fails (the known issue). That is expected; read the individual `::check::` lines.
- **Add `--dry-run`** to print the calls without any AWS or network use.
- **Gap against the D-07 wording:** these routes take the researcher ID directly, so name resolution (the resolver) is not exercised. It runs only inside the LLM pipeline.
```
AWS_PROFILE=scholarchain SCHOLARCHAIN_SMOKE_QUESTION="Who are the coauthors of Alma Testfixture and which joint publications support that?" bash scripts/smoke-test.sh --env dev
```
- The secret ID defaults to the `smoke_token_secret_arn` output.
- **Expected answer** (fixture README):
  - Window 2020-2021: Boris (s1, s2), Cleo (s1) and Dario (s3).
  - Window 2022-2023: Elin (s4, s5), Farid (s5), and the unresolved "D. Testfixture" (s4).
- **If `query-answered` fails with store-unavailable:** B11 is missing.

## S10b. Deployment report (Phase 14 gate)
Paste the outputs of S8 and S10 and the evidence directory path into the orchestrator session. deploy-engineer writes the deployment report under `reports/deployments/` from that evidence. It holds no AWS profile (proposal; decision pending).

## S11. Evidence, then session cleanup (same day)
```
bash scripts/archive-evidence.sh --env dev
AWS_PROFILE=scholarchain-dev-ops-read bash scripts/cleanup.sh inventory --env dev
AWS_PROFILE=scholarchain-dev-tf-plan  bash scripts/cleanup.sh plan --env dev --mode session --session-dir <SDIR> --var-file .ops/dev.tfvars
AWS_PROFILE=scholarchain-dev-tf-cleanup bash scripts/cleanup.sh apply --env dev --mode session --session-dir <SDIR> --approved-checksum <sha> --approved-manifest-sha256 <sha> --confirm DESTROY-SESSION-dev-<acct>
AWS_PROFILE=scholarchain-dev-ops-read bash scripts/cleanup.sh report --env dev --mode session --session-dir <SDIR>
```
- What stays: S3, DynamoDB, vectors, ECR, KMS, the secrets and the queues.
- Neptune is destroyed with no snapshot, so every session reloads the graph. In the next session, rerun S9 before raising the api task count.

## Expected cost (estimates from list prices, not verified)
| While the session stack is up | USD per hour |
|---|---|
| 13 interface endpoints, one AZ | ≈0.13 |
| Neptune Serverless, 1 NCU minimum (4 NCU maximum ≈0.64) | ≈0.16 |
| Internal ALB | ≈0.03 |
| Fargate api task (0.5 vCPU, 1 GB) | ≈0.025 |
| t3.nano demo host | ≈0.005 |
| KMS, secrets, dashboard and alarms (prorated) | ≈0.01 |
| **Total** | **≈0.36 idle, ≈0.85 at the Neptune maximum** |

- A 3-hour session costs about USD 1.1-2.6.
- The loaders (three short Fargate tasks) and the Titan and Nova calls cost cents.
- No EMR runs in scope (b).
- After teardown, about USD 0.01 per hour or less.
