# Agent report 07: infra-engineer, 12c-2 (rollback, run-bounded-pipeline, cleanup)

Archived by the orchestrator from the agent's final report (2026-11-04; resumed once after a stall). Condensed. No AWS call; no terraform plan, apply or destroy; no backend init; no credential read; no sbt.

**STATUS:** COMPLETE.

## Files
- **Created:** `scripts/rollback.sh`, `scripts/run-bounded-pipeline.sh`, `scripts/cleanup.sh`, `scripts/lib/cleanup-lib.sh`.
- **Modified:**
  - `scripts/plan.sh`: adds `--image-tag TAG`, and `--manifest-note KEY=VALUE` with allowlisted keys. A real run with an explicit tag checks the ECR image exists, read-only.
  - `scripts/deploy.sh`: verify adds `rollback-digest-matches` for rollback plans, and the release record gains `rolled_back_from_tag`.
  - `scripts/lib/common.sh`: one SC2034 disable.
  - `scripts/tests/run-fixtures.sh`: sections I, J and K.
  - the `aws` and `terraform` stubs.
  - `scripts/cleanup-inventory.md` and `infra/terraform/README.md`.
- No `.tf` file changed.

## Results
- `bash -n` on every script, lib, runner and stub: exit 0.
- `bash scripts/tests/run-fixtures.sh`: passed=471 failed=0, rc=0. This adds 289 cases to the 182 of 12c-1. It takes about 20 minutes on Windows git-bash.
- shellcheck (installed by the human): `shellcheck -x -S warning -P scripts` over everything, exit 0.
- **Gate change by the agent:** the runner's shellcheck level went from `-S style` (which had never run) to `-S warning`. `-S style` still reports SC2015, SC2012, SC2016, SC2020 and SC1091-style findings, mostly in 12c-1 files.
- **12c-1 fixture defect fixed:** the CR check was missing a space (`$'\r'"$SCRIPTS"/*.sh`), so it never tested anything. It now tests, and no CR was found.

## rollback.sh
- **Subcommands:** `list` and `plan`. There is no apply: the apply is `deploy.sh apply` (human, terminal), followed by `deploy.sh verify --plan-dir <rollback plan>`.
- **Target selection:** the newest valid `reports/releases/<env>-*.json`, then the first older record with a different tag. Tags already rolled back from are skipped. `--to-release` and `--from-tag` override this.
- **Preconditions:** a clean tree, and the target image still in ECR with the recorded digest. Then `plan.sh --image-tag <old> --manifest-note purpose=rollback ...`. The plan is made at HEAD, so Terraform changes since the target release are included; the script prints how many files differ.
- **No direct ECS write:** there is no `ecs update-service`. The fixtures assert that only sts, iam get-policy and ecr describe-images are called.
- **Operators:** deploy-engineer during an active deployment, incident-responder otherwise, for list, plan and verify. The apply is human-only.

## run-bounded-pipeline.sh (agent design: `prepare`, then `start`, joined by an approval-bundle checksum)
- **prepare:**
  - takes `--approved-instances` (1 to 5, and not above `SCHOLARCHAIN_EMR_MAX_INSTANCES` if set), `--approved-cost-usd` (at most 10.00) and `--approval-ref`;
  - builds the input from `--input-template`, with a bounded placeholder set; any other `{{...}}` is refused, and credential-like content is refused;
  - uses the SHA-versioned jars from the package manifest, with their sha256 checked in S3 read-only.
- **start:**
  - requires `--approved-bundle-sha256`, and checks the bundle, commit, clean tree and account;
  - makes **one AWS write, `states:StartExecution`**, with a deterministic name (idempotent for STANDARD workflows);
  - polls, then records the snapshot, scope, config version, execution ARN, status, error and cause, jars, and output prefixes with their `run=` directories.
- **Exits:** FAILED, TIMED_OUT or ABORTED gives exit 5 with the error and cause. A polling timeout gives exit 6 and does not stop the execution.
- **Hard refusals:** more than 5 instances, more than USD 10, or a scope other than `bounded` (placeholder thresholds from docs/agents.md escalation rule 6; no override).
- **Missing: the pipeline input template.** The Hadoop, Spark and loader command lines belong to the stage owners. The expected shape is in the script header.

## cleanup.sh (orchestrator design confirmed, with additions)
- **Subcommands:** `inventory`, `plan --mode session|full`, `empty-buckets` (human only, terminal), `apply` (human only, terminal), and `report`.
- **Emptying buckets** requires the approved full-plan checksum and the token `EMPTY-BUCKETS-<env>-<account>`. Apply requires `DESTROY-<MODE>-<env>-<account>`.
- **Inventory:** the session inventory is tied to the plan by sha256, and is refused if older than `SCHOLARCHAIN_INVENTORY_MAX_AGE_S` (default 86400).
- **Evidence archive:** the marker `<ops>/<env>/evidence-archived.env` with `archive_location=`, or `--evidence-archived LOCATION`.
- **Hosted zones (R9):** a zone not associated with the environment's VPC blocks `plan`, unless it is acknowledged with `--acknowledge-zone ID`. An inventory section that could not be read (UNKNOWN) also blocks.
- **Refusals:**
  - a session plan that would remove a bucket, table, key, vector store, ECR, secret or queue;
  - a teardown plan that creates or replaces anything;
  - any address outside `module.stack`;
  - any reference to `bootstrap/` (a fixture asserts this).
- **Report:** REMOVED, REMAINS (with a reason: bootstrap roles, boundary and budget; KMS keys pending deletion, with the date; secrets scheduled for deletion; the data tier in session mode; acknowledged zones), and UNEXPECTED (exit 5).
  - `--accept-remaining ID` accepts one reviewed leftover (agent addition).
  - Service-created `/aws/neptune/...` log groups will probably appear as UNEXPECTED until accepted.
- **Not run live:** the JMESPath queries, the eventual consistency of the tag index, and a full rehearsal in dev.

## Items for the human or IAM (nothing widened)
1. A read-only identity for `cleanup.sh inventory`/`report` (and for `deploy.sh verify` and `smoke-test.sh`, per 12c-1). It needs:
   - `tag:GetResources`;
   - `route53:ListHostedZones` and `GetHostedZone`;
   - `ec2:DescribeVpcs`;
   - `s3:ListBucket` on the environment buckets;
   - `rds:DescribeDBClusters` and `DescribeDBClusterSnapshots`;
   - `elasticmapreduce:ListClusters`;
   - `secretsmanager:ListSecrets`;
   - logs, ecr and kms describe actions.
   The pipeline needs `states:StartExecution` and `states:DescribeExecution` (the app-deploy role).
2. The teardown plan runs under the tf-apply profile or the cleanup role. The apply and empty-buckets steps need the MFA cleanup role.
3. Placeholder thresholds: 5 instances and USD 10 per run.
4. The pipeline input template has no owner yet.
5. When an agent runs `cleanup.sh plan`, it runs a teardown *plan*. That is non-destructive, and meant for deploy-engineer.
- Carried over from 12c-1, still open: the deploy-engineer grant, single-platform lock file hashes, no `*.hcl` LF rule, `target/ops` versus `.ops/`.
