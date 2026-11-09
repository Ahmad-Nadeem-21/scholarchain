# ScholarChain

ScholarChain is a scholarly collaboration intelligence system built with Scala 3, Hadoop MapReduce, Apache Spark, AWS and Graph-RAG. It ingests the DBLP XML publication dataset and links it to open scholarly enrichment datasets. Hadoop MapReduce on EMR parses, normalizes, blocks, joins and expands coauthor pairs. Spark on EMR builds a temporal weighted coauthorship graph and computes collaboration metrics. Results load into Neptune, DynamoDB, ordinary S3 and S3 Vectors. Runtime agents answer collaboration questions with evidence-backed explanations through REST microservices on ECS Fargate. (Source: [CLAUDE.md](CLAUDE.md), "Project identity".)

The repository was built by a Claude Code agent system with one writing agent per artifact class. The ownership map is [docs/agents.md](docs/agents.md). Cross-track names, ports, environment variables and IAM actions are in [docs/integration-contract.md](docs/integration-contract.md).

This README covers reproduction only. It states no results. A measured result appears here only once it is archived and linked.

## Reproduce

Every step below uses a source-controlled script under `scripts/`. The flags, environment variable names and exit codes come from each script's own `--help` text. Each of these was replayed with `--help` on 2026-11-06 and exited 0: `check.sh`, `plan.sh`, `deploy.sh`, `package.sh`, `run-bounded-pipeline.sh`, `smoke-test.sh`, `archive-evidence.sh`, `cleanup.sh`. The steps themselves were not replayed by the author of this README, because most need a live AWS account. The step order matches revision 2 of the [Phase 14 smoke-deploy runbook](docs/agent-runs/phase-14/smoke-deploy-runbook.md). That runbook holds the concrete values, the expected output and the failure hints. Read it before the first AWS step. Terraform detail is in [infra/terraform/README.md](infra/terraform/README.md).

Approved environments are `dev` (default) and `staging`. `staging` is code only and is never applied: the scripts accept it with `--dry-run` only.

### Prerequisites

| Tool | Version | Source |
|---|---|---|
| bash | Git Bash on Windows, bash 4.4 or newer elsewhere | `scripts/check.sh --help`; the runbook says to run every step in Git Bash, not PowerShell |
| JDK | 17 | `scripts/check.sh --help` |
| sbt | 1.10.11 | [project/build.properties](project/build.properties) |
| Terraform | `>= 1.10.0, < 2.0.0` | `required_version` in `infra/terraform/**/versions.tf` |
| AWS CLI | v2.17 or newer (needed for `put-object --if-none-match`) | `scripts/run-bounded-pipeline.sh --help`; runbook S0 |
| Session Manager plugin | any current release (the smoke test opens an SSM port forward) | `scripts/smoke-test.sh --help`; runbook S0 |
| Other tools for `check.sh` | coreutils, git, shellcheck 0.9 or newer, one of jq, python3, python or node, Python 3.8+ with PyYAML | `scripts/check.sh --help` |
| Docker | needed by `package.sh` (it runs `docker tag` and `docker push`) | `scripts/package.sh --help` |

You also need an AWS account with IAM Identity Center and a Bedrock model access in us-east-1 (see runbook S0). Account IDs, profile names for your account and secret values are yours to supply and are never committed.

### Steps

Steps marked **HUMAN-ONLY** are run only by a person, in the foreground, with human-held credentials. No agent runs them in any form. Steps marked **no agent operator** are run only by the human or the orchestrator.

| # | Runbook | Step | Command (flags per the script's `--help`) |
|---|---|---|---|
| 1 | | Non-cloud validation | `bash scripts/check.sh` |
| 2 | S0-S2 | One-time bootstrap, profiles and backend | Terraform bootstrap and `~/.aws/config` profiles: not a `scripts/` step. Follow the runbook. |
| 3 | S3 | Plan 1 (infrastructure only) | `AWS_PROFILE=<plan profile> bash scripts/plan.sh --env dev --var-file .ops/dev.tfvars` |
| 4 | S4 | Apply 1. **HUMAN-ONLY** | `bash scripts/deploy.sh apply --env dev --plan-dir <DIR> --approved-checksum <plan sha> --approved-manifest-sha256 <manifest sha> --skip-image-check` with the apply-role profile |
| 5 | S5 | Set the API secrets | `aws secretsmanager` writes by the human: not a `scripts/` step. Follow the runbook. |
| 6 | S6 | Package and push the image | `bash scripts/package.sh --env dev` |
| 7 | S9 | Fixture load, before the api is scaled up | `bash scripts/run-bounded-pipeline.sh load-fixture-prepare ...` then `load-fixture-start ...` |
| 8 | S7 | Plan 2 and apply 2 (api task on). **Apply is HUMAN-ONLY** | `plan.sh` again with a second `--var-file`, then `deploy.sh apply` as in step 4 without `--skip-image-check` |
| 9 | S8 | Verify the deployment | `bash scripts/deploy.sh verify --env dev --allow-zero-tasks` |
| 10 | S10 | Smoke test | `bash scripts/smoke-test.sh --env dev` |
| 11 | S11 | Archive the evidence | `bash scripts/archive-evidence.sh --env dev` |
| 12 | S11 | Session cleanup | `cleanup.sh inventory`, `plan`, then **HUMAN-ONLY** `apply`, then `report` |

Order matters in one place. The fixture load (step 7) runs before the api task count is raised (step 8). The api `/readyz` returns 503 until the graph and vector run pointers are open, and the api service has a rollback circuit breaker, so an api started on an empty environment would trip it (runbook, "Changes from the Phase 13 revision", item 1).

### Step 1: `scripts/check.sh` (no AWS needed)

`check.sh` is the non-cloud gate. It runs every gate in order, even after a failure: agent files, guard selftest, JSON parse, `bash -n`, shellcheck, dataset syntax and validation, `terraform fmt -check`, `terraform validate`, and the sbt gate (`sbt -batch check`).

```
bash scripts/check.sh [--skip-sbt] [--with-terraform-test] [--with-fixtures] [--help]
```

- `--skip-sbt` skips the sbt gate, for example while another sbt holds the build lock. The summary says SKIPPED and the last line is `::result:: PARTIAL`. **Exit code 7** means every selected gate passed but sbt was skipped. This is PARTIAL: it is not the definition of done and is never reported as OK.
- `--with-terraform-test` also runs `terraform test` in the three roots (slow: minutes). `--with-fixtures` also runs `scripts/tests/run-fixtures.sh` (slow: many minutes).
- Exit codes: 0 every gate passed, sbt included; 2 usage error; 5 at least one gate failed; 7 as above.
- The guard selftest replays for about 16 minutes on Windows Git Bash. Its timeout is `SCHOLARCHAIN_SELFTEST_TIMEOUT_S` (default 2400). Other variables: `SCHOLARCHAIN_TF_TIMEOUT_S`, `SCHOLARCHAIN_SBT_TIMEOUT_S`, `SCHOLARCHAIN_GATE_TIMEOUT_S`.
- The repository definition of done is `sbt check` ([CLAUDE.md](CLAUDE.md), "Definition of done"). `check.sh` includes it as its last gate. It has no agent operator. Only the human or the orchestrator runs it.

### Step 3: `scripts/plan.sh`

```
bash scripts/plan.sh [--env dev|staging] [--dry-run] [--var-file FILE]... [--allow-dirty]
```

- It runs `terraform plan` only. It needs a clean tree. It writes the plan, `plan.sha256` and `plan-manifest.env` under `$SCHOLARCHAIN_OPS_DIR/<env>/<sha12>-<UTC>/` (`SCHOLARCHAIN_OPS_DIR` defaults to `.ops`, which is git-ignored).
- Environment variables: `AWS_PROFILE` (the planning role), `SCHOLARCHAIN_ALLOWED_ACCOUNT_ID`, `SCHOLARCHAIN_BACKEND_CONFIG`, `SCHOLARCHAIN_BOUNDARY_ARN`, `SCHOLARCHAIN_TF_TIMEOUT_S`, `SCHOLARCHAIN_AWS_TIMEOUT_S`.
- The human reads `plan.txt` and `plan-summary.txt`, then records two checksums: the plan sha256 and the sha256 of `plan-manifest.env`. The script prints both.
- Exit codes: 0 plan produced; 2 usage error; 3 precondition refused (staging without `--dry-run`, tool, identity, boundary); 6 a cloud call timed out; 1 unexpected failure.

### Step 4: apply (HUMAN-ONLY)

**This step is run only by a human, in the foreground, with the apply-role profile. No agent runs it, in any form.** The script's own header says its terminal check is a speed bump and not proof of a human. The real controls are the apply-role credentials and the approved checksums.

```
bash scripts/deploy.sh apply --env dev --plan-dir DIR --approved-checksum SHA256 --approved-manifest-sha256 SHA256 [--accept-stateful-actions] [--skip-image-check] [--dry-run]
```

- `--skip-image-check` only on the first apply, when the ECR repository does not exist yet.
- It refuses a dirty tree, a changed commit, a changed lock file and a checksum mismatch. A plan that destroys or replaces a stateful resource needs `--accept-stateful-actions`.
- It writes `apply.log`, `apply-record.env` and `contract-outputs.json` in the plan directory, and `$SCHOLARCHAIN_OPS_DIR/<env>/outputs.json`, which `package.sh`, `smoke-test.sh` and `verify` read.
- Exit codes: 0 success; 2 usage error; 3 precondition refused; 4 approval gate failed; 6 a cloud call timed out; 1 unexpected failure.

### Step 6: `scripts/package.sh` (no agent operator)

```
bash scripts/package.sh [--env dev|staging] [--only all|jars|image] [--outputs-file FILE] [--skip-check-gate] [--dry-run]
```

- It builds with `sbt -batch packageJobs` and `sbt -batch dockerLocal`, tags the image with the full Git SHA of HEAD (ECR tags are immutable), pushes it, and publishes the job jars to the artifact bucket under a SHA-versioned key. It never runs Terraform.
- It refuses a dirty tree and, unless `--skip-check-gate` is given, a stale `sbt check` marker. It needs the outputs file from the first apply.
- Output: `$SCHOLARCHAIN_OPS_DIR/<env>/package-<sha12>/package-manifest.env` and `SHA256SUMS`.
- Exit codes: 0 success; 2 usage error; 3 precondition refused; 6 a command timed out; 1 unexpected failure.

### Step 7: fixture load (`scripts/run-bounded-pipeline.sh`)

This is the loader-only smoke load of the committed synthetic fixture. No EMR runs. The script's `--help` text documents it as human-run. The pipeline subcommands `prepare` and `start` (EMR plus Step Functions) are not part of the smoke deploy and are not described here.

1. Make the retargeted fixture copy. The script does not run sbt, and sbt needs the build lock to be free:
   ```
   SMOKE_FIXTURE_S3_ROOT=s3://<curated bucket>/graph/env=dev/scope=bounded SMOKE_FIXTURE_OUT_DIR=<new empty dir> sbt "sparkAnalytics/testOnly scholarchain.spark.smoke.SmokeFixtureSpec"
   ```
   The curated bucket name is the outputs key `curated_bucket_name`. The fixture is described in [its README](modules/spark/src/test/resources/smoke-fixture/README.md).
2. Prepare. It uploads and starts nothing. The human approves the bundle checksum it prints:
   ```
   bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --fixture-dir DIR --approval-ref REF [--scope bounded] [--outputs-file FILE] [--loader-timeout-s N] [--dry-run]
   ```
3. Start, with the approved bundle checksum. It uploads missing fixture files with a conditional put (never an overwrite), then runs the three loader tasks in the order run, graph, vector:
   ```
   bash scripts/run-bounded-pipeline.sh load-fixture-start --env dev --prepared-dir DIR --approved-bundle-sha256 SHA256 [--outputs-file FILE] [--dry-run]
   ```

- It needs the human's own SSO administrator profile (`AWS_PROFILE`), AWS CLI v2.17 or newer, and the optional `SCHOLARCHAIN_LOADER_TIMEOUT_S` (default 1800).
- Exit codes of the script: 0 success; 2 usage error; 3 precondition refused; 4 approval gate failed; 5 a loader or execution failed; 6 timeout; 1 unexpected failure. When a loader fails, the script prints its own exit code with the meaning from the storage README table (0 ok, 2 config, 3 usage, 4 adapters, 5 refused, 6 transient, 7 stale, 8 no Parquet reader, 9 unexpected, 10 ledger not written).
- Nothing is deleted by this script. Removing loaded data is a cleanup matter.

### Step 9: `scripts/deploy.sh verify`

```
bash scripts/deploy.sh verify --env dev [--plan-dir DIR] [--outputs-file FILE] [--allow-zero-tasks] [--allow-alarms] [--reports-dir DIR] [--dry-run]
```

- Read-only. Use the `ops-read` role profile. Each check prints `::check:: NAME PASS|FAIL`, and any FAIL exits 5.
- `--allow-zero-tasks` accepts a service scaled to 0 (an infrastructure-only apply). `--allow-alarms` accepts alarms in ALARM.
- When every check passes it writes a release record under `reports/releases/` and always writes a deployment report under `reports/deployments/`. Neither file holds an account ID.
- Exit codes: 0 success; 2 usage error; 3 precondition refused; 5 verification failed; 6 a cloud call timed out.

### Step 10: `scripts/smoke-test.sh`

```
bash scripts/smoke-test.sh [--env dev|staging] [--outputs-file FILE] [--local-port N] [--base-url URL] [--poll-attempts N] [--dry-run]
```

- The human runs it with the human's own SSO profile, after `verify`. It talks to the internal load balancer through an SSM port forward, so it needs the Session Manager plugin.
- `SCHOLARCHAIN_SMOKE_QUESTION` is required for a real run: 1 to 300 characters from `[A-Za-z0-9 .,?:;'()_-]`, naming a researcher in the loaded data. `SCHOLARCHAIN_SMOKE_KEY_SECRET_ID` is optional when the outputs file holds `smoke_token_secret_arn`. The bearer token is never printed or written to disk.
- Checks (each prints `::check:: NAME PASS|FAIL`): `healthz`, `readyz`, `auth-required`, `metrics-not-routed`, `query-answered`, `claim-evidence`, `idempotent-replay`, `idempotency-conflict`, `missing-idempotency-key`.
- Output: `$SCHOLARCHAIN_OPS_DIR/<env>/smoke-<sha12>-<UTC>.txt`.
- Exit codes: 0 all checks passed; 2 usage error; 3 precondition refused; 5 a check failed; 6 a command or the tunnel timed out; 1 unexpected failure.

### Step 11: `scripts/archive-evidence.sh` (no agent operator)

```
bash scripts/archive-evidence.sh [--env dev] [--test-reports DIR]... [--experiment-dir DIR]... [--cloudwatch-queries FILE --cloudwatch-hours N] [--upload-s3 s3://BUCKET/PREFIX/ --approval-ref REF] [--write-marker] [--dry-run]
```

- By default it only copies local files and makes no cloud call. It refuses the whole run if a copied file matches a credential pattern, and it never includes Terraform state, plan files, `.env*`, `*.tfvars` or key files.
- Output: `$SCHOLARCHAIN_OPS_DIR/evidence/<sha12>-<UTC>/` with `ARCHIVE.env` and `SHA256SUMS`. Check it with `sha256sum -c SHA256SUMS`.
- `--write-marker` and `--upload-s3` are off unless given. The marker is what `cleanup.sh` reads before it empties buckets. Writing it says that the evidence is safe, so the human decides.
- Exit codes: 0 done; 2 usage error; 3 precondition refused; 5 the `SHA256SUMS` check failed; 6 a cloud call timed out; 1 unexpected failure.

### Step 12: `scripts/cleanup.sh`

```
bash scripts/cleanup.sh inventory --env dev [--session-dir DIR] [--label before|after]
bash scripts/cleanup.sh plan      --env dev --mode session|full --session-dir DIR [--var-file FILE]... [--acknowledge-zone ID]...
bash scripts/cleanup.sh report    --env dev --mode session|full --session-dir DIR [--acknowledge-zone ID]... [--accept-remaining ID]...
```

- `inventory` and `report` are read-only (use the `ops-read` profile). `plan` saves a destroy plan and changes nothing (use the plan profile). Session mode destroys only the hourly modules and refuses a plan that would destroy a data-tier resource.
- **HUMAN-ONLY: `cleanup.sh apply` and `cleanup.sh empty-buckets`.** They apply the saved destroy plan and empty the buckets (full mode only, after the evidence is archived). A person runs them in the foreground, with the cleanup role, the approved plan and manifest checksums and a typed confirmation token. The script's usage text lists their exact arguments. They are not reproduced here, and no agent runs them.
- After a session cleanup the S3 buckets, DynamoDB tables, vectors, ECR, KMS, secrets and queues remain, and Neptune is destroyed with no snapshot, so every new session reloads the graph (runbook S11). Run `inventory` before and `report` after.
- Exit codes: 0 success; 2 usage error; 3 precondition refused; 4 approval gate failed; 5 the diff found an unexpected leftover or an unreadable section; 6 a cloud call timed out; 1 unexpected failure.

## Status of this reproduction guide

- The `--help` text of all eight scripts was replayed locally on 2026-11-06 with no AWS access (exit 0 each). Nothing else was replayed for this README.
- `check.sh` was not replayed in full for this README (its guard selftest takes about 16 minutes and the sbt lock was held by another agent). Its use and exit codes here come from its usage text.
- No live deployment result is stated here. There is no archived deployment report for Phase 14 at the time of writing, so this README links none. Deployment reports and release records belong in `reports/deployments/` and `reports/releases/`.
- The Terraform changes behind integration-contract rows B10 and B11 are implemented by a separate order and are not claimed here as applied or verified live. See the Changelog in [docs/integration-contract.md](docs/integration-contract.md).
