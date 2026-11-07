# Agent report 06: infra-engineer, 13-I2 (scripts, loader entry points, review-1 fixes)

Archived by the orchestrator from the agent's final report (2026-11-06). Condensed. No AWS call, no plan, no apply, no sbt.

**STATUS:** COMPLETE on its own gates. Code review is pending. B10 (the IAM read gap) is deliberately not added.

## Results
| Check | Result |
|---|---|
| `bash -n`; `shellcheck -x -S warning -P scripts` (scripts, lib, fixtures, stubs) | exit 0, no findings |
| terraform fmt / validate (3 roots) | pass |
| `terraform test` | bootstrap 32/0, dev 62/0, staging 5/0 |
| tflint (absolute paths) | no findings |
| checkov | 912 passed, **0 failed**, 121 skipped |
| `bash scripts/tests/run-fixtures.sh` | `passed=918 failed=0` |
| `bash scripts/check.sh --skip-sbt` | every gate PASS, sbt SKIPPED, `::result:: OK` |

## Delivered
- **A1 `check.sh [--skip-sbt] [--with-terraform-test] [--with-fixtures]`:**
  - Gates: agent files, guard selftest, JSON, bash syntax, shellcheck, terraform fmt and validate (test optional), sbt check.
  - Every gate runs even after a failure, and the script exits 5 if any failed.
  - CI `check.yml` runs it with `--with-terraform-test` (terraform 1.15.8). The fixtures are not in CI.
- **A2 `run-experiment.sh`:**
  - Takes a tracked manifest under `experiments/<id>/` (schema `scholarchain-experiment-manifest/v1`) plus `--approved-manifest-sha256`.
  - Bounds: USD 10, 5 EMR instances, 100 clients.
  - Step kinds are limited to pipeline, smoke and verify; the runner never runs a command taken from the manifest.
  - Evidence goes to `$OPS/<env>/experiments/...`.
  - **Decision for the human:** a pipeline step is approved by the manifest checksum alone, with no separate sign-off of the bundle checksum.
- **A3 `archive-evidence.sh`:**
  - Writes a versioned directory under `$OPS/evidence/` with SHA256SUMS. It excludes state, plans, `.env*`, tfvars and keys, and refuses the whole run on a credential pattern.
  - Upload is optional (`--if-none-match`) and refuses the dev and staging data buckets.
  - The marker is written only with `--write-marker`.
- **A4 smoke-test:** runs with the human's SSO profile. The secret ID defaults to the `smoke_token_secret_arn` output.
- **A5 `run-bounded-pipeline.sh load-fixture-prepare` / `load-fixture-start`:**
  - Prepare verifies the retargeted fixture: the file set and hashes equal the committed SHA256SUMS after reverse substitution, and every `outputRoot` is exact.
  - Start uploads conditionally, then runs the loaders run, graph and vector in order, one at a time, with bounded polling; a non-zero loader exit stops the sequence.
  - Evidence: `fixture-load-evidence.env`.
  - Needs AWS CLI v2.17 or later.
- **A6:**
  - The MFA wording is removed; `require_cleanup_role` still checks the assumed tf-cleanup role.
  - Optional `SCHOLARCHAIN_BACKEND_CONFIG`.
  - Fixtures moved to 5 instances and 20 vCPUs.
- **B7:**
  - Each loader task definition gets an `entryPoint`: `java <flags> -cp /app/app.jar <class>`, with the classes `RunLoaderMain`, `GraphLoaderMain` and `VectorLoaderMain`.
  - New `loaders.tftest.hcl`.
  - New outputs `loader_entry_points`, `loader_subnet_ids` and `loader_security_group_id`.
- **B8:** review-1 m1-m4 and n1-n4 are fixed. The state bucket name refuses `^scholarchain-(dev|staging)-`; the EMR adjudication variables are exposed with the Nova defaults; `sso_account_id` is checked by a postcondition and a validation.
- **B9:** the `Contract` tag is now `integration-contract-v3`.

## B10 (proposed, not added; escalation rule 3)
For `run_loader` and `vector_loader`:
- `s3:GetObject` on `<curated>/graph/env=<env>/scope=<scope>/*`;
- `s3:ListBucket` on the curated bucket, with `s3:prefix` `graph/env=<env>/scope=<scope>/*`;
- plus a boundary test.

## Process notes (disclosed by the agent)
- Mechanical edits were made through Bash with python (Terraform outputs) and `sed -i` (`run-fixtures.sh`, the terraform stub) instead of Edit.
- The guard blocked three commands (a heredoc, a variable redirect target, a `cd` with a relative path); none ran.

## Expected plan deltas (counted from the code)
0 destroys; a new task-definition revision for each of the three loaders; in-place tag updates (about 20 in the bootstrap).
