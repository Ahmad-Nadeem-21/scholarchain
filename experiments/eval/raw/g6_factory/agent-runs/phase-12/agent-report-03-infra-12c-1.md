# Agent report 03: infra-engineer, 12c-1 (plan, deploy, package, smoke-test; budget move)

Archived by the orchestrator from the agent's final report (2026-11-03). Condensed. No AWS call, no terraform plan, apply or destroy, no backend init, no sbt, and no credential read.

**STATUS:** COMPLETE for the five deliverables. shellcheck is BLOCKED-ON the human (not on PATH).

## Files
- Created: `scripts/plan.sh`, `scripts/deploy.sh`, `scripts/package.sh`, `scripts/smoke-test.sh`, `scripts/lib/common.sh`, `scripts/tests/run-fixtures.sh`, `scripts/tests/stubs/{terraform,aws,docker,sbt,git,curl,session-manager-plugin}.sh`.
- Modified: `infra/terraform/bootstrap/{main,variables,outputs}.tf`, `bootstrap/tests/boundary.tftest.hcl`, `modules/foundation/{main,outputs}.tf`, `environments/{dev,staging}/{main,variables,outputs}.tf`, the three dev `tests/*.tftest.hcl`, `infra/terraform/README.md`.
- The orchestrator confirmed with `git status` that 12c-1 changed only `infra/terraform/**` and `scripts/**`.

## Results
| Command | Result |
|---|---|
| `terraform fmt -check -recursive` | exit 0 |
| `init -backend=false` and `validate` in bootstrap, dev, staging | success |
| `terraform test` | bootstrap 9/0, dev 34/0, staging 5/0 |
| `bash -n` on every script | exit 0 |
| `bash scripts/tests/run-fixtures.sh` | passed=182 failed=0 |
| shellcheck | NOT RUN (not on PATH; the runner calls it with `-x -S style` once installed) |

The fixture suite proves:
- every `--dry-run` makes zero terraform, aws, docker, sbt or curl calls and writes no file;
- plan.sh makes no mutating call;
- every apply gate refuses (exit 3 or 4) before terraform runs;
- verify makes only read-only aws calls and no terraform call;
- the bearer token and the ECR password never reach output, argument logs or files.

## Behaviour
- **Shared exit codes:** 0 ok, 1 unexpected, 2 usage, 3 precondition refused, 4 approval gate failed, 5 verification failed, 6 timeout. Step markers and dry-run plumbing are in `scripts/lib/common.sh`.
- **Staging:** every real staging run is refused (exit 3, README R2). `--dry-run` is allowed, and there is no override.
- **plan.sh:**
  - the boundary ARN is derived from `sts get-caller-identity` and checked with `iam get-policy`;
  - `-var image_tag=<40-char HEAD SHA>`;
  - `init -lockfile=readonly`, `validate`, then `plan -detailed-exitcode -out`, printed live;
  - output goes to `target/ops/<env>/<sha12>-<UTC>/`: the plan file, sha256, log, text, action table, manifest, and a summary of add/change/destroy/replace counts and the IAM, stateful, security-sensitive and high-cost items. A `LATEST` pointer is written too.
- **deploy.sh apply (human only):**
  - it needs a terminal on stdin and stdout;
  - its gates: the plan came from a clean tree; HEAD equals the plan commit; the tree is clean; the plan's sha256 equals both the recorded value and `--approved-checksum`; the lock file is unchanged; `--accept-stateful-actions` is given if there are stateful actions; the caller is `scholarchain-<env>-tf-apply`; the commit's image exists in ECR (`--skip-image-check` for the first apply);
  - it applies the saved plan, with no `-auto-approve`.
- **deploy.sh verify (deploy-engineer):**
  - read-only, with no terraform;
  - checks that ECS is stable, desired equals running, the rollout is COMPLETED, the task-definition image equals `<repo>:<SHA>`, the running digest equals the ECR digest, and no environment alarm is in ALARM;
  - writes `reports/releases/<env>-<sha12>-<UTC>.json` (only on success) and `reports/deployments/<env>-<sha12>-<UTC>.md` (always);
  - exit 5 on a failed check.
- **package.sh (no agent operator):**
  - refuses a dirty tree;
  - runs `sbt -batch packageJobs` and `dockerLocal`;
  - image tag `<repo>:<SHA>`, and it never pushes over an existing tag;
  - the ECR password goes through `--password-stdin` only;
  - jars go to `<emr_code_prefix_uri>jars/<SHA>/`, refused if the key exists with other content;
  - it gates on `verify-tests-ran.sh --check` (`--skip-check-gate` bypasses that).
- **smoke-test.sh:**
  - manages the SSM port forward;
  - checks: healthz, readyz, 401 without auth, `/metrics` 404 through the ALB, the query answered (ABSTAINED fails), claim evidence, idempotent replay, idempotency conflict 409, missing key 400;
  - the key is read into a shell variable and passed to curl through `--config -` on stdin;
  - tracing is refused, and response bodies live in a mode-700 temp directory removed on exit;
  - the evidence file holds status codes and query IDs only.
- **Environment variables (names):**
  - `AWS_PROFILE`;
  - `SCHOLARCHAIN_OPS_DIR` (default `target/ops`);
  - `SCHOLARCHAIN_ALLOWED_ACCOUNT_ID`, `SCHOLARCHAIN_BOUNDARY_ARN`;
  - `SCHOLARCHAIN_SMOKE_KEY_SECRET_ID`, `SCHOLARCHAIN_SMOKE_QUESTION`;
  - timeouts `SCHOLARCHAIN_{TF,AWS,DOCKER,SBT,WAIT,HTTP}_TIMEOUT_S`;
  - test-only `SHELLCHECK_BIN`.

## Budget move (D-02 item 4) and IAM changes (escalation rule 3)
- `module "foundation"` is now called from `bootstrap/`. It creates `scholarchain-project-budget` (USD 50; alerts at 15, 30 and 45) in the dev bootstrap only.
- New bootstrap variables: `create_budget` and `budget_alert_emails` (at least one address required). The dev and staging roots lose the module, the variables and the `budget_name` output. New and renamed tests pin this.
- **IAM, removals only:**
  1. Apply role, `network-compute`: the `ProjectBudget` statement (`budgets:ModifyBudget`, `budgets:TagResource`) is removed.
  2. Cleanup role, `delete-stores`: `ProjectBudgetOfTheDevRoot` (`budgets:ModifyBudget`, `budgets:ViewBudget`) is removed.
  3. The shared `refresh-read` part: `budgets:ViewBudget` and `budgets:ListTagsForResource` are removed.
  4. The `arn_budget` and `manages_budget` locals are removed.
  5. The boundary and the trust policies are unchanged.
  6. The human's bootstrap identity creates the budget.
- Expected plan impact for bootstrap: add 1, change 3 or 4 role policies in place. The dev stack has never been applied, so nothing is removed from it.

## Open items raised by the agent
1. No read-only identity for verify and smoke-test exists in Terraform. The app-deploy role lacks `ecs:ListTasks`, `ecs:DescribeTasks` and `cloudwatch:DescribeAlarms`. Not widened (escalation rule 3).
2. The API auth secret stores SHA-256 hashes only (`ApiKeyAuth.scala:60-82`). smoke-test therefore needs the plain token in a separate secret set by the human (`SCHOLARCHAIN_SMOKE_KEY_SECRET_ID`).
3. deploy-engineer's grant covers `scripts/deploy.sh` as a whole. `apply` stays human-only through the terminal and checksum gates. factory-engineer could narrow the grant to `verify`.
4. `target/ops/` is ignored, but `sbt clean` would delete a pending plan. An ignored `.ops/` would be safer (build-engineer, `.gitignore`).
5. `*.hcl` has no LF rule in `.gitattributes` (build-engineer).
6. Real terraform on Windows was not exercised. The scripts use repo-relative paths to avoid MSYS path conversion.
7. The lock file's `h1:` hashes are single-platform. Whether `-lockfile=readonly` works on Linux is unconfirmed.
8. The local `.terraform` directories were refreshed by `init -backend=false` (ignored, generated).
