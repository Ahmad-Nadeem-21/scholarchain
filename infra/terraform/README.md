# ScholarChain Terraform (Phase 12a, 12b, 12c-1 and Phase 13 wave 1)

Authority: integration contract `integration-contract-v4` (`docs/integration-contract.md`; the resource `Contract` tag carries this version) and the decisions in `docs/agent-runs/phase-10/decisions.md`, `docs/agent-runs/phase-11/decisions.md` (D-02, D-03), `docs/agent-runs/phase-12/decisions.md` and `docs/agent-runs/phase-13/decisions.md` (D-02, D-03). Owner: infra-engineer. Only a human approves applying anything here. No agent runs apply or destroy.

## Layout

```
bootstrap/              the four Terraform identities (contract 7.5), the permissions boundary, the state bucket and its KMS key and, in the dev bootstrap, the project budget; own state; applied once per environment by the human
environments/dev        root for dev (default environment): provider, tags, calls modules/stack
environments/staging    root for staging (persistent: protected variants, deletion protection)
modules/stack           composition of one (environment, run scope)
modules/foundation      project AWS Budget (USD 50; alerts at 15, 30, 45); called by bootstrap/, never by an environment root
modules/kms             one customer-managed key per environment
modules/access_logs     S3 server access log and ALB access log bucket (SSE-S3, disposable)
modules/network         VPC, two AZs, private subnets only, endpoints with policies, security groups
modules/data_lake       raw, curated and artifact buckets (contract C-1 option A), access logging
modules/dynamodb        five tables
modules/s3_vectors      vector bucket and the five indexes
modules/neptune         Neptune Serverless cluster, subnet and parameter groups, bulk-load role
modules/messaging       SQS work queue and dead-letter queue
modules/ecr             services repository (immutable tags, scan on push)
modules/api_auth        API auth secret CONTAINER (no value); the human sets the value
modules/smoke_token     smoke-test token secret CONTAINER (dev only, no value, no reader role); the human writes and reads it with the SSO profile
modules/observability   log groups, alarm SNS topic, DLQ alarm
modules/iam             task, loader and deployment roles
modules/alb             INTERNAL application load balancer, fixed-404 default, forwarded paths only
modules/ecs             cluster, api and worker services, three loader task definitions, autoscaling
modules/emr             EMR roles, security configuration, bootstrap script (no always-on cluster)
modules/pipeline        Step Functions bounded pipeline: transient EMR then the three loaders
modules/monitoring      dashboard and alarms (API latency and errors, ECS, SQS, Neptune, DynamoDB, pipeline, Bedrock)
modules/demo_access     SSM port-forwarding host (dev only by default)
```

## Checks that need no account

```
terraform -chdir=infra/terraform fmt -check -recursive
terraform -chdir=infra/terraform/environments/dev init -backend=false
terraform -chdir=infra/terraform/environments/dev validate
terraform -chdir=infra/terraform/environments/dev test
terraform -chdir=infra/terraform/environments/staging init -backend=false
terraform -chdir=infra/terraform/environments/staging validate
terraform -chdir=infra/terraform/environments/staging test
terraform -chdir=infra/terraform/bootstrap init -backend=false
terraform -chdir=infra/terraform/bootstrap validate
terraform -chdir=infra/terraform/bootstrap test
python -m checkov.main -d infra/terraform --framework terraform --skip-path .terraform --compact --quiet
tflint --chdir=infra/terraform --recursive --config=infra/terraform/.tflint.hcl
```

`terraform test` uses mock providers only: no credentials, no AWS call. The tests pin (a) the internal load balancer routing policy (`/metrics` is never routed, including `/metrics/`, `/metrics/x` and case variants), (b) the protected or unprotected tier of every stateful resource per environment and the ACTUAL deletion-protection attributes of Neptune, DynamoDB and the load balancer, (c) the endpoint Availability Zone count, (d) that every IAM role of the stack carries the permissions boundary and that the S3 endpoint policy deletes objects on job output prefixes only, (e) in `bootstrap/` the boundary and the scoping of the apply and cleanup roles, including the policy sizes, (f) in `bootstrap/tests/boundary.tftest.hcl` the exact-role Identity Center trust of all four Terraform identities (no wildcard, no MFA condition), (g) in `bootstrap/tests/state_backend.tftest.hcl` the exact state-key grants, the state bucket and its key policy, and the cleanup role's inability to touch them, and (h) in `environments/dev/tests/models_dlq_smoke.tftest.hcl` the Nova 2 Lite grants (and the config-only Haiku switch-back), the DLQ environment entry and the read-only DLQ grant of the worker role, and the smoke-token secret container, (i) in `environments/dev/tests/loaders.tftest.hcl` the loader entry points (java, the image's JVM flags, `-cp /app/app.jar`, the main class), the contract outputs that `scripts/run-bounded-pipeline.sh load-fixture-start` and `scripts/smoke-test.sh` read, and the adjudication switch at the environment root, and (j) in `bootstrap/tests/state_backend.tftest.hcl` the refusal of a `scholarchain-dev-` or `scholarchain-staging-` state bucket name and of an `sso_account_id` that is not the bootstrap account. A plan needs credentials and variables and is a separate, human-approved step (`scripts/plan.sh`, 12c).

## State backend (phase-13 D-02 items 13 and 14, D-03 item 6)

**What exists.** `bootstrap/state_backend.tf` creates, per environment, the state bucket (name from `state_bucket_name`, for example `scholarchain-tfstate-dev-<ACCOUNT_ID>`; versioning on, all four public-access settings on, SSE-KMS with its own key, a bucket policy denying non-TLS and TLS below 1.2, no lifecycle expiry of any kind, `prevent_destroy`) and its own customer-managed KMS key `alias/scholarchain-tfstate-<env>` (rotation on, `prevent_destroy`, tag `Environment=shared`). One bucket and key per environment, not one shared pair: the dev and staging bootstraps are separate states, and a shared key policy would need cross-state wiring (KMS also refuses a key policy that names a role that does not exist yet). The name must not start with `scholarchain-<env>-` (that is every environment cleanup grant); the variable validation refuses it.

**Key policy.** The account administration statement (`kms:*`, the standard form, so the human's administrator and break-glass recovery work through IAM) plus exactly: `tf-apply`, `tf-cleanup` and `tf-plan` get `Decrypt` and `GenerateDataKey` through S3 only (`kms:ViaService`, `kms:CallerAccount`); `ops-read` gets `Decrypt` only; all four get `DescribeKey`. Nobody else is named, and the key tag `Environment=shared` matches no `Environment=<env>` grant of the stack roles, so the apply role's `TagNewKeyForThisEnvironment` (it needs no `Environment` tag on the key) and the cleanup role's `ScheduleKeyDeletion` cannot reach it. This closes the human action of residual R3. If a Terraform identity role is ever recreated, apply the bootstrap again so the key policy picks up the new role.

**Never destroyable by the stack cleanup role.** The bucket name is outside the environment prefix; the key carries the shared tag; the cleanup role also has explicit Denies on the key (`ScheduleKeyDeletion`, `DisableKey`, `PutKeyPolicy`, tags), on its alias, on the bucket (the existing `ProtectStateBucket`) and on every object under `bootstrap/`.

**Exact state key (closes review-4 m3).** The roles reach one object each, no prefix wildcard:

| Role | `<env>/terraform.tfstate` | `<env>/terraform.tfstate.tflock` |
|---|---|---|
| `tf-apply`, `tf-cleanup` | Get, Put | Get, Put, Delete |
| `tf-plan` | Get | Get, Put, Delete (it takes and releases the lock; it never writes the state) |
| `ops-read` | Get | none |

`s3:ListBucket` on the bucket is limited to the prefixes `env:/*` (the workspace listing that `terraform init` makes; no object lives there) and `<env>/*`. This is UNVERIFIED against a live bucket: the first real `init` under `tf-plan` is where a missing list permission would show.

**First apply and moving the bootstrap's own state into the bucket.** The bootstrap starts with local state (the bucket does not exist yet). After the first successful bootstrap apply (Git Bash, human, the SSO administrator profile):

1. Note the outputs `state_bucket_name` and `state_kms_key_arn`.
2. Write an untracked file, for example `~/scholarchain/bootstrap-dev.s3.tfbackend`:
   ```
   bucket     = "<state_bucket_name>"
   key        = "bootstrap/<env>/terraform.tfstate"
   kms_key_id = "<state_kms_key_arn>"
   ```
3. Copy `bootstrap/backend.tf.after-first-apply` to `bootstrap/backend.tf`. It holds no key: the key comes from the untracked file above, so no environment name is hard-coded in source.
4. `terraform -chdir=infra/terraform/bootstrap init -migrate-state -backend-config=/abs/path/bootstrap-dev.s3.tfbackend`, answer yes to copy the local state.
5. `terraform -chdir=infra/terraform/bootstrap state list` shows the same addresses; then delete the local `terraform.tfstate` and commit `backend.tf`.

The `bootstrap/` key prefix is outside every role's reach (the roles reach only `<env>/terraform.tfstate`). Staging does the same with its own bucket and key.

**Enabling the environment roots.** `environments/dev/backend.tf` and `environments/staging/backend.tf` hold a PARTIAL `backend "s3" {}` (key, region, encrypt and `use_lockfile`; no account ID). The bucket and the key ARN come from an untracked backend config file, passed to every script's plain `terraform init` through `TF_CLI_ARGS_init` (Terraform reads it for `init` only, and the scripts do not scrub the environment):

```
export TF_CLI_ARGS_init="-backend-config=/abs/path/dev.s3.tfbackend"
terraform -chdir=infra/terraform/environments/dev init -reconfigure
```

`scripts/plan.sh` and the other scripts then work unchanged (they run `terraform init -input=false -no-color -lockfile=readonly`). The variable must be exported in the shell that runs them. A cleaner option for the scripts, listed for 13-I2, is a documented `SCHOLARCHAIN_BACKEND_CONFIG` file that the scripts add as `-backend-config=`. `terraform init -backend=false` (the checks above) works without any file.

State files can hold sensitive attributes: they are never committed and never read by agents. Outputs never contain secret values.

## Protected and unprotected variants (phase-11 D-02 item 4)

`lifecycle { prevent_destroy }` must be a literal, so it cannot come from a variable. Dev must have none and staging must keep it. Each stateful resource therefore exists as two mutually exclusive resources chosen by `protect_stateful`:

| Module | Protected (staging) | Unprotected (dev) |
|---|---|---|
| kms | `aws_kms_key.protected` | `aws_kms_key.unprotected` |
| data_lake | `aws_s3_bucket.protected` (3) | `aws_s3_bucket.unprotected` (3) |
| dynamodb | `aws_dynamodb_table.durable_protected` (4) | `aws_dynamodb_table.durable_unprotected` (4) |
| s3_vectors | `aws_s3vectors_vector_bucket.protected`, `aws_s3vectors_index.protected` (5) | `...unprotected` |
| ecr | `aws_ecr_repository.protected` | `aws_ecr_repository.unprotected` (`force_delete = true`) |

Rules for this mechanism:

- The tier of an environment is fixed (dev false, staging true). Flipping it moves a resource to another address, which a plan shows as destroy plus create. In staging the destroy of a protected resource is refused by `prevent_destroy`; in dev there is nothing to protect. Never flip the tier of an environment that holds data.
- There are no `moved` blocks: a `moved` block cannot be conditional, and a move into a `count = 0` address would destroy the data.
- `environments/*/tests/stateful_tier.tftest.hcl` asserts which variant is built, so a tier change is a visible test change.
- Neptune, DynamoDB and the load balancer use their service deletion protection (`var.deletion_protection`): true in staging, false in dev.
- The query-session table is disposable in both tiers.

## Access path (phase-11 D-03 item 1)

- No internet gateway, NAT gateway, public subnet or public IP exists anywhere. The load balancer is INTERNAL, in the private application subnets.
- Listener default action: a fixed 404. Priority 1: a fixed 404 for path-normalisation tricks and anything containing `metrics`. Priority 10 and up forward exactly `/v1/*`, `/healthz` and `/readyz`. `/metrics` is never routed; it is reachable only inside the VPC, directly on the task port, and is protected by its own bearer key.
- Security groups are chained by role: `client` -> `alb` -> `api`. The `client` group is used by the demo-access host and by the Phase 15 load-generator ECS tasks (they run inside the VPC with `sg_client_id`).
- Without `alb_certificate_arn` the listener is HTTP on 80 inside the private network. Supplying an ACM certificate switches it to HTTPS on 443 (a TLS 1.2 and 1.3 policy); the ALB-to-task hop stays HTTP either way.
- The listener rules use only legal ALB path-pattern characters (the ALB rejects `%`), and the ALB normalises the URI before it evaluates rules, so no percent-encoded block pattern exists. Pattern matching is case-sensitive; `/Metrics` is not blocked at priority 1 but no forwarding rule matches it, so it ends in the default 404. An ALB rule allows at most 5 wildcard characters; the default block rule uses 4 (`*..*`, `*metrics*`).

### Transport encryption: human-ratified exception (phase-11 D-04 item 4)

The CLAUDE.md rule "data is encrypted in transit" has one ratified exception, decided by the human in phase-11 D-04 (no TLS work is done for it):

- The load balancer is INTERNAL only (D-03): no internet gateway, NAT gateway, public subnet or public IP exists anywhere.
- Access from an operator's machine is through SSM port forwarding, which is an encrypted tunnel from the operator to the VPC.
- The only plaintext hops are client to ALB to task (HTTP on 80 and then HTTP on the service port) and the `/metrics` scrape directly on the task port. All of them are inside the VPC, on security-group-chained paths (`client` -> `alb` -> `api`).
- There is no end-to-end TLS. The bearer API key therefore crosses those in-VPC hops unencrypted.
- The exception is extended by phase-11 D-05 item 5 to **EMR intra-cluster traffic** (Hadoop and Spark shuffle, HDFS, YARN, Spark RPC between the nodes of one cluster; the security configuration sets `EnableInTransitEncryption = false`). It is accepted on four conditions that the code enforces: the cluster is in private subnets only (no public IP, no internet route), it is short-lived (created per run, idle auto-termination), it is single-tenant (one run scope per cluster, one security group chain) and it is bounded (at most 5 instances in total). EMR at-rest encryption stays on (`EnableAtRestEncryption = true`). The cluster's calls to S3, KMS and other AWS APIs use TLS.
- There are therefore exactly two plaintext paths: (1) the API path above and (2) EMR intra-cluster traffic. Everything else is encrypted in transit: the endpoints, S3 (bucket policy denies non-TLS), SQS, DynamoDB, Neptune IAM-authenticated TLS, Bedrock and KMS calls.
- The checkov skips `CKV_AWS_2`, `CKV_AWS_103` and `CKV_AWS_378` in `modules/alb` cite D-04, and the skip `CKV_AWS_351` in `modules/emr` cites D-05. Supplying `alb_certificate_arn` changes the client hop only; it does not remove the exception.

Demo access with SSM port forwarding (dev has the host; `enable_demo_access`):

```
aws ssm start-session --target <demo_access_instance_id> \
  --document-name AWS-StartPortForwardingSessionToRemoteHost \
  --parameters '{"host":["<alb_dns_name>"],"portNumber":["80"],"localPortNumber":["8080"]}'
curl -H "Authorization: Bearer <key>" http://localhost:8080/readyz
```

The host needs three more interface endpoints (`ssm`, `ssmmessages`, `ec2messages`): about USD 0.03 per hour in one Availability Zone, plus a t3.nano instance (about USD 0.006 per hour). Session Manager itself is free. The operator needs the `ssm:StartSession` permission on that instance.

## Project budget (phase-12 D-02 item 4)

The project AWS Budget (USD 50 a month, alerts at USD 15, 30 and 45) is created by `bootstrap/` through `modules/foundation`, in the DEV bootstrap only (`create_budget` is null, which means true for dev and false for staging, so the account has exactly one). It is outside every stack state, so a full dev cleanup cannot remove it. Alert addresses come from `budget_alert_emails` (a required variable of the dev bootstrap, validated to hold at least one address), supplied by the human outside source control. The environment roots no longer have `create_budget`, `budget_alert_emails` or a `budget_name` output. Neither the apply role nor the cleanup role holds any `budgets:` action (including the read actions the stack no longer needs). `bootstrap/tests/boundary.tftest.hcl` pins the budget (name, limit, thresholds), the missing-recipient refusal and the absence of `budgets:` actions.

Phase-13 D-03 item 5 (amending phase-12 D-02 item 10): there is NO `import` block. If the human already created a budget by hand in the console, the bootstrap still creates its own `scholarchain-project-budget` and the manual one stays as an extra safety net; the first two budgets of an account are free. If a budget with the same name already exists, the bootstrap apply fails on the name and the human renames or removes the manual one first.

## Served snapshot label (phase-12 D-05 item 1)

`environments/dev` and `environments/staging` take a required variable `snapshot_label` (no default). It becomes `SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL` (core key `services.snapshot_label`) on the **api** task definition only; the worker and loader tasks do not get it (pinned by `environments/dev/tests/permissions_boundary.tftest.hcl`). The old interim name `SCHOLARCHAIN_SNAPSHOT_LABEL` is set nowhere.

The human supplies the value at plan time, never an agent: either `-var snapshot_label=2026-09-01` or an untracked variable file, for example `printf 'snapshot_label = "2026-09-01"\n' > snapshot.tfvars` kept outside Git and passed with `bash scripts/plan.sh --env dev --var-file snapshot.tfvars` (`scripts/plan.sh` and `scripts/cleanup.sh plan` pass `--var-file` through as `-var-file=`). The value is the dataset snapshot that was loaded (for example the manifest `SNAPSHOT_DATE`). Format (core `SnapshotLabel`): ASCII letters, digits, `.`, `_`, `-`, starting with a letter or digit, 1 to 64 characters; a snapshot-set joins up to 8 such labels with `+` (the service also checks member order). The value is not a secret.

## Operational scripts (phase-12 12c-1; `scripts/`)

Every script has `--help` (its header block is the documentation), `--dry-run` (prints each command, runs none), bash strict mode, no prompt, `::step::` markers and documented exit codes (shared helpers in `scripts/lib/common.sh`). `bash scripts/tests/run-fixtures.sh` replays them against stub `terraform`, `aws`, `docker`, `sbt`, `git` and `curl` executables: no account, credential or network is used.

| Script | Who runs it | What it does | Approval point |
|---|---|---|---|
| `scripts/plan.sh` | infra-engineer, human, with the PLANNING role `scholarchain-<env>-tf-plan` (bootstrap; read plus plan permissions, separate from the apply role) | `terraform plan -out` for dev; boundary ARN and image tag (Git SHA) passed as variables; plan file, sha256, manifest, add, change and destroy counts, IAM, stateful and security-sensitive summaries. Prints the plan checksum and the manifest checksum. Never applies. Staging: `--dry-run` only (R2). | The human reads `plan.txt` and records both checksums. |
| `scripts/deploy.sh apply` | intended for the human only, holding the apply-role credentials | Copies the plan, its checksum file, the manifest and the lock file ONCE into a private mode-700 directory (symbolic links refused), then gates on the copy and applies only the copy: manifest equals the approved manifest checksum, clean tree, same commit, plan checksum, lock file unchanged, stateful actions accepted explicitly, caller is the apply role, image exists in ECR. | `--approved-checksum` and `--approved-manifest-sha256`. |
| `scripts/deploy.sh verify` | deploy-engineer | Read-only: ECS stable, task-definition image equals `<repository>:<Git SHA>`, running containers run the ECR digest, no alarm in ALARM. Writes `reports/releases/` and `reports/deployments/` records. | none |
| `scripts/package.sh` | human or orchestrator (no agent operator) | `sbt packageJobs` and `sbt dockerLocal`, image tagged by Git SHA and pushed (never over an existing tag), job jars uploaded under `emr-code/.../jars/<Git SHA>/`, checksums recorded. | running it |
| `scripts/smoke-test.sh` | the human, with the human's own SSO profile (phase-13 D-03 item 4; the secret ID defaults to the output `smoke_token_secret_arn`) | Through the SSM port forward to the internal load balancer: health, readiness, one bounded researcher query, claim evidence, idempotent replay, conflict, missing key, no key, `/metrics` unrouted. | none |

Phase 12 12c-2 adds three more scripts and a shared library (`scripts/lib/cleanup-lib.sh`). Same rules: `--help`, `--dry-run`, no prompt, `::step::` markers, exit codes 0 to 6, staging refused for a real run (R2).

| Script | Who runs it | What it does | Approval point |
|---|---|---|---|
| `scripts/rollback.sh list` / `plan` | deploy-engineer during an active deployment, incident-responder otherwise | Picks the last known-good release from the newest valid `reports/releases/<env>-*.json` (written by `deploy.sh verify`; a tag already rolled back from is skipped), checks that the image is still in ECR with the recorded digest, then runs `plan.sh --image-tag <old tag>` (plan from the clean HEAD tree, manifest `purpose=rollback`). No `ecs update-service`, no apply, no AWS write. | The human approves the rollback plan checksum EACH time. |
| rollback apply and verify | the human (`deploy.sh apply`); then deploy-engineer or incident-responder (`deploy.sh verify --plan-dir <rollback plan>`) | The apply is the ordinary checksum-gated apply (rollback prints both checksums and takes the plan directory from plan.sh's own output). Verify adds `rollback-digest-matches`; the new release record carries `rolled_back_from_tag`. | `--approved-checksum` and `--approved-manifest-sha256`. |
| `scripts/run-bounded-pipeline.sh prepare` / `start` | deploy-engineer (`/run-pipeline`) | `prepare` builds the Step Functions input from a template (the committed `scripts/pipeline-input-template.json`; every argument is traced to its source line in `scripts/pipeline-input-template.md`; the values the stage owners decide are given with `--param NAME=VALUE` and recorded in the approved bundle) and the SHA-versioned jars of `package.sh` (sha256 checked in S3), refuses more than 5 instances or more than USD 10.00, scope other than `bounded`, a credential-like template; writes an approval bundle. `start` copies the bundle and input once into a private directory and hashes the bundle copy before reading any value from it (every provenance field is inside the approved bundle), then makes ONE write (`states:StartExecution`, sending only the private input copy), polls with a timeout and records dataset snapshot, scope, config version, execution ARN, status, error and cause, jar locations and the `run=` directories. A timeout never stops the execution. | The human approves scale, cost and the bundle checksum (a change-control gate: whoever runs `prepare` and `start` can print their own checksum, so the work order must carry the human's approval). |
| `scripts/cleanup.sh inventory` / `plan` / `report` | deploy-engineer or human | Read-only inventory (state, tagged resources, hosted zones R9, KMS keys, log groups, ECR, bucket sizes, Neptune, snapshots, EMR clusters, secrets); a destroy PLAN (`plan -destroy`, session mode with `-target=` of the hourly modules, or full) with checksum, manifest checksum (the manifest records the hashes of the inventory, sections, plan text and plan actions) and the list of resources; after-inventory and the REMOVED / REMAINS / UNEXPECTED / UNVERIFIED diff (exit 5 on an unexpected leftover or on ANY unreadable after-section; an item whose section could not be read is UNVERIFIED, never REMOVED). | The human reads the plan. |
| `scripts/cleanup.sh empty-buckets` / `apply` | intended for the human only: cleanup role credentials (Identity Center-only trust, no MFA condition), approved plan and manifest checksums, typed token `DESTROY-<MODE>-<env>-<account>` / `EMPTY-BUCKETS-<env>-<account>` | Both take one private snapshot of the approval artifacts first. Full mode empties the three versioned data-lake buckets (after the evidence-archive acknowledgement; each bucket must be named by an `aws_s3_bucket` the approved full plan destroys and belong to the plan's account; the before inventory must match the hash in the plan and be fresh), then applies the saved destroy plan, then the diff. Never touches `bootstrap/`. | Both checksums, token, role. |

**What protects the human-only steps.** The terminal check in `deploy.sh apply`, `cleanup.sh apply` and `cleanup.sh empty-buckets` (stdin and stdout must be terminals) is a speed bump against a pipe or an unattended run. It does NOT prove that a human is present; a pseudo-terminal wrapper satisfies it, and the typed token and the printed checksums can be derived by any agent-runnable step. The real controls are (1) the apply and cleanup role credentials, which only the human holds (all four Terraform identities trust only the human's exact Identity Center role; since phase-13 D-02 item 3 the cleanup role has no MFA condition either, so the control is the human-held SSO session), and (2) the agent permission rules and the `guard-dangerous.sh` rule that deny these subcommands (amendment A-2, ratified).

Teardown order: session teardown after every AWS session: `cleanup.sh inventory`, `cleanup.sh plan --mode session`, human reads, human `cleanup.sh apply --mode session`. Final cleanup: `inventory`, `plan --mode full`, archive the evidence (marker `$SCHOLARCHAIN_OPS_DIR/<env>/evidence-archived.env` with `archive_location=` or `--evidence-archived`), human `empty-buckets`, human `apply --mode full`. A session plan that would destroy a data-tier resource (bucket, table, key, vectors, ECR, secret, queue) is refused; any hosted zone not associated with the environment's VPC (R9) blocks the plan until the human names it with `--acknowledge-zone`. The inventory identity needs read actions the cleanup role does not hold (`tag:GetResources`, `route53:ListHostedZones`, `GetHostedZone`, `ec2:DescribeVpcs`, `s3:ListBucket`, `rds:DescribeDBClusterSnapshots`, `secretsmanager:ListSecrets`, ...): a denied section is recorded UNKNOWN and blocks the plan; the human decides that identity (IAM is not widened here).

First-deployment order: (1) human applies `bootstrap/` (dev, with the untracked tfvars: `sso_account_id`, `sso_role_name`, `state_bucket_name`, `budget_alert_emails`), then moves the bootstrap state and writes the dev backend config file (State backend), (2) `plan.sh`, (3) human approves, (4) `deploy.sh apply --skip-image-check` (creates the repository; services stay at 0 tasks), (5) `package.sh`, (6) `plan.sh` with the services' task counts raised through a reviewed variable file, (7) human approves, `deploy.sh apply`, (8) `deploy.sh verify`, (9) `smoke-test.sh`. Plans and outputs are in `$SCHOLARCHAIN_OPS_DIR` (default `.ops/`, git-ignored, outside target/ so `sbt clean` does not remove a pending plan).

Identities by script (phase-12 D-03 item 5; profiles are configured by the human from the bootstrap outputs): `plan.sh` and `rollback.sh plan` run as `scholarchain-<env>-tf-plan`; `deploy.sh verify`, `cleanup.sh inventory` / `report` and `rollback.sh list` run as `scholarchain-<env>-ops-read`; `deploy.sh apply` runs as `scholarchain-<env>-tf-apply`; `cleanup.sh apply` and `empty-buckets` run as `scholarchain-<env>-tf-cleanup`. All four trust only the human's exact IAM Identity Center administrator role (see Identities). `package.sh`, `run-bounded-pipeline.sh` and `smoke-test.sh` use the human-approved identities named in their headers (the application deploy role for the pipeline).

**Smoke-test identity (phase-13 D-02 item 12, D-03 item 3).** The human runs the smoke test with the human's own SSO profile; no new role exists. `smoke-test.sh` reads the smoke bearer secret (`secretsmanager:GetSecretValue`) and starts an SSM port-forward session (`ssm:StartSession` on the demo-access instance); `ops-read` deliberately holds neither, and no role of this Terraform can read the smoke secret. The secret CONTAINER is now defined by `modules/smoke_token` (dev only; see Secrets); the human writes the plain smoke-test bearer token `<keyId>~<secret>` into it (the API auth secret stores only key hashes).

## Safeguards, cost and teardown

- Provider pinned exactly (`6.71.0`) with a committed lock file per environment and for `bootstrap`.
- Interface endpoints: one Availability Zone in dev, two in staging (`endpoint_az_count`).
- Bounded capacity: ECS service maxima 2 (ceiling 4), Neptune 4 NCU (ceiling 16), EMR at most 5 instances (phase-13 D-02 item 15: the On-Demand Standard vCPU quota is 64, verified, so the designed cluster is allowed: 1 primary + 4 core of 4-vCPU `m5.xlarge` = 20 vCPUs; defaults `emr_max_total_instances` 5 and `emr_max_vcpus` 20, both validated in `modules/emr`; the instance ceiling stays 5 and `emr_max_vcpus` is refused above 64; raising either is a human decision. The 16 vCPU fallback for a smaller quota stays reachable by variable: `emr_max_total_instances = 4` with `emr_max_vcpus = 16`) and `run-bounded-pipeline.sh` requires `--approved-instances` to equal the deployed maximum, every pipeline task has a timeout, the EMR cluster has an idle-timeout auto-termination policy and is created per run, on-demand only. Cost at the 5-instance ceiling: about USD 1.2 per cluster hour (m5.xlarge On-Demand plus the EMR surcharge, about USD 0.24 per instance hour in us-east-1; an ESTIMATE from public list prices that this change did not re-verify against the pricing page), against the USD 10 per run bound of escalation rule 6.
- Session teardown (after every AWS session) removes what bills by the hour: `module.stack.module.demo_access`, `module.stack.module.ecs`, `module.stack.module.alb`, `module.stack.module.pipeline`, `module.stack.module.monitoring`, `module.stack.module.neptune` and `module.stack.module.network` (interface endpoints). Terraform also destroys their dependents (the roles). Dev takes NO final Neptune snapshot (`skip_final_snapshot = true`, phase-11 D-04 m5), so a dev teardown leaves no database snapshot behind (S3 data stays until the buckets are emptied in the confirmed cleanup step, and the KMS key sits in its 30-day deletion window). Staging keeps a final snapshot with a unique name per creation; a snapshot is never deleted by teardown and bills snapshot storage, so "idle cost after teardown is zero" is NOT true for staging (it holds the persistent tier by design). `scripts/cleanup.sh` (12c) lists them before any deletion and needs human confirmation.
- Dev full cleanup destroys everything after confirmation. S3 buckets have `force_destroy = false`, so the cleanup script must empty them in an explicit, confirmed step after the evidence is archived; the access-log bucket and the ECR repository are removed without that step in dev. The environment KMS key goes into its 30-day deletion window.
- Staging keeps `prevent_destroy` on the KMS key, the three buckets, the four durable tables, the vector bucket and indexes and ECR, and deletion protection on Neptune, DynamoDB and the load balancer.

## Identities (contract 7.5)

`bootstrap/` creates, per environment, the permissions boundary `scholarchain-<env>-stack-boundary`, `scholarchain-<env>-tf-apply` (create and update only; no delete of any stateful store; no secret value access; IAM writes only on `scholarchain-<env>-*` roles and instance profiles and only with the boundary; cannot create an internet gateway, NAT gateway or Elastic IP; cannot modify itself or the cleanup role) and `scholarchain-<env>-tf-cleanup` (the only delete identity; every delete scoped to the environment). Phase-12 D-03 items 3 and 5 add `scholarchain-<env>-tf-plan` (refresh read, a read of this environment's exact state object, get/put/delete of its `.tflock` object only) and `scholarchain-<env>-ops-read` (describe, get and list only, plus a read of the exact state object).

**Trust (phase-13 D-02 items 3 and 4; closes review-4 m2).** All four identities (`tf-apply`, `tf-plan`, `ops-read` and `tf-cleanup`) have the SAME trust policy: the account root of `sso_account_id` as principal (IAM does not allow a wildcard in a Principal) and an `ArnEquals` condition on `aws:PrincipalArn` limited to the one role `arn:aws:iam::<account>:role/aws-reserved/sso.amazonaws.com/<sso_role_name>`. `sso_role_name` is a REQUIRED bootstrap variable with no default, validated against `^AWSReservedSSO_[A-Za-z0-9+=,.@_-]+$` (so `*`, `?` and `/` are refused); the human supplies it, with `sso_account_id`, in the untracked tfvars file (the role in use is `AWSReservedSSO_AdministratorAccess_2bba6f730bc64584`; the suffix is not in source). There is no MFA condition anywhere, because Identity Center sessions may lack `aws:MultiFactorAuthPresent`; the variable `cleanup_trusted_principal_arns` and the cleanup role's MFA condition were removed (breaking: the bootstrap needs `sso_role_name` instead of `sso_permission_set_name`, and a cleanup profile now assumes the cleanup role with the Identity Center role as source, like the other three). The bootstrap has its own state and is never destroyed by a stack cleanup.

```
# untracked bootstrap tfvars (the human writes it; never committed)
sso_account_id      = "<12-digit account>"
sso_role_name       = "AWSReservedSSO_AdministratorAccess_<suffix>"
state_bucket_name   = "scholarchain-tfstate-dev-<12-digit account>"
budget_alert_emails = ["<address>"]
```

### Permissions boundary (phase-11 D-04, review M1)

- The apply role can `iam:CreateRole`, `UpdateAssumeRolePolicy`, `PutRolePolicy`, `AttachRolePolicy` and `PutRolePermissionsBoundary` on `role/scholarchain-<env>-*` only when `iam:PermissionsBoundary` equals the boundary ARN. It is explicitly denied `DeleteRolePermissionsBoundary`, any other boundary on `CreateRole` or `PutRolePermissionsBoundary`, and `CreatePolicyVersion`, `SetDefaultPolicyVersion`, `DeletePolicy` and `DeletePolicyVersion` on the boundary policy. So it cannot mint a role more powerful than the boundary, and the boundary cannot be loosened through it.
- The boundary allows what the stack roles legitimately need (S3 on `scholarchain-<env>-*` buckets with `DeleteObject` on job output prefixes only, DynamoDB, SQS, S3 Vectors, Neptune data access, Bedrock InvokeModel, KMS on keys tagged with the environment, `GetSecretValue` on the api auth secret only (`scholarchain/<env>/api-auth-` plus the six-character suffix Secrets Manager appends), the actions that have no resource-level support (EC2 including `RunInstances`, `TerminateInstances` and `CreateFleet`, bound to the approved Region with `aws:RequestedRegion`), `RunJobFlow` (Environment request tag and the approved Region), ECR, logs, ECS, Step Functions, EMR, the actions of `AmazonEMRServicePolicy_v2` and `AmazonSSMManagedInstanceCore`, and `iam:PassRole`). It allows no other `iam:` action, no public networking (explicit Deny), no secret value write, no store deletion and nothing on the state bucket (explicit Deny).
- Every IAM role of the stack carries it: environment roots take `permissions_boundary_arn` (the bootstrap output), `modules/stack` validates that it is `scholarchain-<env>-stack-boundary`, and every module with an `aws_iam_role` sets `permissions_boundary`. `scripts/plan.sh` (12c) must pass the bootstrap output as `-var permissions_boundary_arn=...`.
- The two `tf-*` roles do not carry it (the human creates them outside the stack).
- Apply order: `bootstrap/` first (creates the boundary), then the environment root.

### Cleanup role scoping (phase-11 D-04, review M2 and M3)

Every cleanup delete is scoped to this environment, by `aws:ResourceTag/Environment` where the service evaluates it (every stack resource carries `Environment` through the provider `default_tags`; EMR clusters through the cluster tags), else by `scholarchain-<env>-*` name ARNs. No wildcard action remains (`rds:Delete*`, `rds:Modify*`, `ec2:Delete*` were replaced by explicit lists). Exceptions, each in its own named statement and pinned by `bootstrap/tests/boundary.tftest.hcl`: `ec2:DeleteFlowLogs` and `ec2:DisassociateRouteTable` (tag support not confirmed from the documentation available; Region condition only; to be tightened or confirmed by the destroy rehearsal), `application-autoscaling:DeleteScalingPolicy` and `DeregisterScalableTarget` (no resource-level permissions), and `elasticmapreduce:DeleteSecurityConfiguration` (no resource type). `kms:DeleteAlias` is split into the environment's alias and keys tagged for the environment. Deleting a Cloud Map private DNS namespace deletes its Route 53 private hosted zone with the caller's credentials, so the cleanup role has `route53:GetHostedZone`, `DeleteHostedZone` (hosted zone ARNs) and `ListHostedZonesByName`; the apply role has `CreateHostedZone`, `GetHostedZone` and `ListHostedZonesByName` for the create (source: https://docs.aws.amazon.com/cloud-map/latest/dg/security_iam_id-based-policy-examples.html, phase-11 D-05 Q-b). Route 53 is global and a hosted zone has no name or tag the policy can use: see residual R9 below. The apply role's `rds:Create*` and `rds:Modify*` are name-scoped the same way. Neither role holds any `budgets:` action: the project budget lives in the dev bootstrap state (phase-12 D-02 item 4), which the human applies with their own identity, so a full dev cleanup can never remove it.

## Security: accepted residuals (phase-11 D-04, D-05)

Each entry is a risk the code does NOT remove, with the human decision that accepts it. A reviewer or operator who finds one of them changed in the code must stop and ask the human.

| # | Residual | Decision | What bounds it |
|---|---|---|---|
| R1 | Two plaintext paths: (a) client to ALB to task and the `/metrics` scrape (HTTP inside the VPC, the bearer key crosses them); (b) EMR intra-cluster traffic (`EnableInTransitEncryption = false`, M5 and B3). | D-04 item 4 (a); D-05 item 5 (b) | Private subnets only, no internet gateway, NAT or public IP; clusters are transient, single-tenant (one run scope) and at most 5 instances; operator access through SSM port forwarding. |
| R2 | **Staging is never applied in this account.** There is one AWS account; `environments/staging` and the staging bootstrap are code, validated and tested, and never applied here. This is also an operating rule for every operator and script. | D-05 item 2 | It is what makes R3 to R6 acceptable: there is no staging resource in the account for a dev identity to reach. If staging is ever applied here, R3 to R6 must be re-reviewed and re-decided first. |
| R3 | Tag mutation. The cleanup role trusts the `Environment` tag. Remaining ways to make a resource deletable by tagging: `kms:TagResource` on a key that has NO `Environment` tag yet (for example a customer-managed state bucket key with no such tag); `servicediscovery:TagResource` on an untagged Cloud Map resource; and, through R5/R6, `ec2:CreateTags` and `ec2:DeleteTags` on any EC2 resource in the Region by a boundary-carrying role. Closed by D-05: the apply role cannot re-tag a key, an EC2 resource or a Cloud Map resource that carries another environment's tag; `ec2:CreateTags` only at create time (`ec2:CreateAction`) or on resources tagged for this environment; all of it bound to the approved Region. No explicit cleanup Deny exists on the state bucket key (its ARN is not known to the code). | D-05 item 3 | R2 (no other environment to capture); human action: the state-bucket key, and any other customer-managed KMS key in the account, must carry an `Environment` tag whose value is NOT an approved environment (for example `Environment=shared`), set by the human. Then neither `TagNewKeyForThisEnvironment` (its `Null` check on `aws:ResourceTag/Environment` fails, statement `TagNewKeyForThisEnvironment` in `bootstrap/main.tf`) nor `ManageKeysOfThisEnvironment` (same file) matches the key, and the cleanup role cannot schedule its deletion. A key with NO `Environment` tag is the dangerous case (the apply role can tag it `dev`, after which the cleanup role can schedule its deletion through the key-management statement of the cleanup policy), and an `Environment=dev` tag is also dangerous. An AWS-managed key (`aws/s3`) for the state bucket is not affected. **Phase-13 update (D-02 item 14): the human action is replaced by code.** The bootstrap now creates the state key itself, tags it `Environment=shared`, and gives the cleanup role an explicit Deny on it (tag-based, plus its alias); see State backend. Any OTHER customer-managed key in the account still needs a non-environment `Environment` tag set by the human. |
| R4 | Apply role and boundary. The apply role can create a role under the boundary, give it any inline policy and trust itself (IAM cannot constrain trust-policy content or inline policy content, only the boundary caps it), then assume it. IAM does not bound the number of instances: the 5-instance EMR ceiling is a Terraform validation and the agent guard, not an IAM limit. | D-05 item 4 | The apply role is operated only by the human, in the foreground; the plan is reviewed before every apply. |
| R5 | Region-only EC2 actions. The boundary's no-resource-level statement (`RunInstances`, `CreateFleet`, `TerminateInstances`, launch template, network interface and security group actions, `CreateTags`, `DeleteTags`) and the apply role's `ec2:Create*`, `Modify*`, `Authorize*` actions have no tag or ID scope; they carry only `aws:RequestedRegion` = us-east-1. | D-05 item 4 | Region bound; R4 (human in the foreground); R2. |
| R6 | Trust-policy content (see R4). Reach of a boundary-carrying role beyond `scholarchain-<env>-*` names: every EC2 instance, security group, network interface and launch template in us-east-1; Neptune data access (`neptune-db`) on every cluster of the account in us-east-1; `bedrock:InvokeModel` on every foundation model and inference profile; Application Auto Scaling policies and targets of any resource; `logs:PutResourcePolicy` and log deliveries; `ssm:GetParameter*` and `ssm:PutInventory`; `ecs:RegisterTaskDefinition`; the `StepFunctionsGetEvents*` EventBridge rules; CloudWatch alarms named `*_EMR_Auto_Scaling` in any Region (the alarm ARN has `*` for Region and account, bootstrap/main.tf:305); `ssmmessages:*` and `ec2messages:*` (:331, Resource `*`); `scholarchain-<env>-*` names in other Regions and accounts, because several boundary ARNs carry `*` for the Region and account parts (DynamoDB :218, SQS :224, S3 Vectors :230, ECR :261, ECS :273, Step Functions :279, and the `StepFunctionsGetEvents*` EventBridge rules :285); KMS keys tagged for the environment. | D-05 item 6 | R2 (no other environment's data in the account); R4. |
| R7 | `secretsmanager:CreateSecret` can carry a secret value. IAM has no condition key for it. | D-04 (m1) | The source has no secret version resource; the plan is human-reviewed; the apply role cannot read a value back (explicit Deny); `UpdateSecret` is not granted. |
| R8 | Unmeasured policy sizes. The boundary is measured (dev 5918, worst case staging with a 63-character state bucket 6084, of 6144). The apply `network-compute` and `data` parts are policy-document data sources whose json is not available under the mock provider; they are ESTIMATED below 5500 by `bootstrap/tests/boundary.tftest.hcl`. The IAM service rejects an over-limit policy at apply time. | D-05 item 7 | The boundary test fails above 6144; the estimate test fails above 5500. |
| R9 | Route 53 hosted zones. Cloud Map creates and deletes its private hosted zone with the caller's credentials, and Route 53 is global with no name or tag condition possible. The apply role has `CreateHostedZone`, `GetHostedZone`, `ListHostedZonesByName`; the cleanup role has `GetHostedZone`, `DeleteHostedZone` (any hosted zone ARN) and `ListHostedZonesByName`. | D-05 Q-b (reported; pending human decision, not an accepted residual yet) | Route 53 deletes only empty hosted zones; neither role can write records; cleanup is gated by the human-held Identity Center session (the cleanup role has no MFA condition, phase-13 D-02 item 3) and human-confirmed; `scripts/cleanup.sh` (12c) should inventory hosted zones before deleting any. Apply-side reach: `CreateHostedZone` on `*` allows a public zone, or a private zone associated with any VPC in the account. The zone is empty, but a private zone can shadow names in the VPCs it is associated with. This entry does NOT rely on the account having no other hosted zone (R2 does not bound it). |

## Secrets

No secret value is in source, variables, state outputs or plans. `modules/api_auth` creates the Secrets Manager secret container with no `aws_secretsmanager_secret_version`; the human sets the value with the console or `aws secretsmanager put-secret-value`. Terraform exports only the ARN. The apply role is explicitly denied `GetSecretValue` and `PutSecretValue`.

**Smoke-test token container (phase-13 D-03 item 3).** `modules/smoke_token` creates `scholarchain/dev/smoke-token` (dev only: the module refuses any other environment, and `environments/staging` does not enable it), encrypted with the environment KMS key, with NO secret version, recovery window 0 (dev is ephemeral). The stack outputs `smoke_token_secret_arn` and `smoke_token_secret_name` (dev `contract_outputs`); never a value. No role of this Terraform can read it: the only `GetSecretValue` grant of any stack role is the api role's, on the api auth secret ARN (pinned by `environments/dev/tests/models_dlq_smoke.tftest.hcl`); the apply role's explicit Deny on secret values stays; the human writes and reads it with the SSO profile. The apply role creates it through its existing `secretsmanager:CreateSecret` and `TagResource` on `secret:scholarchain/<env>/*`. It is data tier: a SESSION teardown (which targets the seven hourly modules, `scripts/lib/cleanup-lib.sh`) does not touch it, and the session plan refuses any `aws_secretsmanager_secret` destroy; a FULL cleanup destroys it through the cleanup role's existing `secretsmanager:DeleteSecret` on `secret:scholarchain/<env>/*`.

## Models (phase-13 D-02 items 1 and 2)

Synthesis and the EMR entity-resolution adjudication use Amazon Nova 2 Lite through the US geographic inference profile `us.amazon.nova-2-lite-v1:0` (foundation model `amazon.nova-2-lite-v1:0`). From `us-east-1` the profile routes to `us-east-1`, `us-east-2` and `us-west-2` (source: https://docs.aws.amazon.com/bedrock/latest/userguide/model-card-amazon-nova-2-lite.html, Geo US inference details, read 2026-11-05). The grants keep the documented two-statement shape: `bedrock:InvokeModel` on the account-scoped profile ARN `arn:aws:bedrock:us-east-1:<account>:inference-profile/us.amazon.nova-2-lite-v1:0`, and on the three foundation-model ARNs `arn:aws:bedrock:<region>::foundation-model/amazon.nova-2-lite-v1:0` only through that profile (`bedrock:InferenceProfileArn`). A single stack variable `synthesis_model_id` feeds `SCHOLARCHAIN_SYNTHESIS_MODEL_ID` AND the IAM grant, so the two cannot diverge. The EMR grant (`modules/emr`) stays off unless `allow_adjudication_bedrock` is set.

Config-only switch-back to Haiku: set `synthesis_model_id = "us.anthropic.claude-haiku-5-5"` and `synthesis_foundation_model_id = "anthropic.claude-haiku-5-5"` (stack), and `adjudication_inference_profile_id` / `adjudication_foundation_model_id` likewise (and `adjudication_destination_regions`, `allow_adjudication_bedrock`); the four adjudication variables are exposed by `modules/stack` and both environment roots (review-1 m2), so the switch is config only, with no code changes (pinned by `models_dlq_smoke.tftest.hcl`). The embedding model (Titan Text Embeddings V2, in-Region) is unchanged. The permissions boundary already allows `bedrock:InvokeModel` on all foundation models and inference profiles, so it needs no change.

## Loader entry points (phase-13, 13-S1 and 13-I2)

Each of the three loader task definitions (`graph`, `run`, `vector`) overrides the image entry point, because the services image runs `java ... -jar /app/app.jar`. The entry point is `["java", <JVM flags>, "-cp", "/app/app.jar", "<main class>"]` with the main classes `scholarchain.storage.cli.GraphLoaderMain`, `RunLoaderMain` and `VectorLoaderMain`. The JVM flags are the image's own (`-XX:InitialRAMPercentage=50.0 -XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError`; variable `loader_jvm_flags`). The command is NOT in the task definition: it is supplied per run-task override as `["--output-root", "s3://<curated>/graph/env=<env>/scope=<scope>/run=<run dir>"]` (`scripts/run-bounded-pipeline.sh load-fixture-start` does this). The output `loader_entry_points` shows the entry points; `environments/dev/tests/loaders.tftest.hcl` pins them.

Not in this change (escalation rule 3, waiting for the human): the IAM read gap of `run_loader` and `vector_loader` on `graph/env=<env>/scope=<scope>/*` (13-S1 blocker 3). The exact addition is listed in the 13-I2 report.

## Embedding dead-letter queue (phase-13 D-02 item 8, D-03 item 2)

The embedding-worker task receives `SCHOLARCHAIN_EMBEDDING_DLQ_URL` (core key `stores.embedding_dlq_url`) from `module.messaging.dlq_url`; the api and loader tasks do not. The worker task role gets `sqs:GetQueueAttributes` on the DLQ ARN and nothing else on it (no receive, send or delete).
