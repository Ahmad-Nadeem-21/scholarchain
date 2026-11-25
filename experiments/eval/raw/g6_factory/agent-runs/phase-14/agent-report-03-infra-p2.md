# Agent report 03: infra-engineer, 14-P2 (B10, B11, CI action SHAs)

The orchestrator archived this from the agent's final report on 2026-11-07. It is condensed.

**STATUS:** COMPLETE on its own gates. Code review is pending. There was no AWS plan or call.

## Changes
- **B10** (`modules/iam/main.tf`, the `run_loader` and `vector_loader` policies):
  - new `ReadCuratedGraphPrefix`: `s3:GetObject` on `<curated>/graph/env=<env>/scope=<scope>/*`;
  - new `ListCuratedGraphPrefix`: `s3:ListBucket` on the curated bucket only, with `s3:prefix` StringLike `graph/env=<env>/scope=<scope>/*`.
  - These are separate statements. Widening `ListLoaderPrefixes` would also have granted the prefix on the artifact bucket, because that statement's conditions are shared.
  - No PutObject is granted on the prefix.
- **B11** (api policy): new `ReadTargetScopeMarker`, `s3:GetObject` on exactly `<artifact>/scholarchain-target/env=<env>/scope.json` (local `artifact_scope_marker`). There is no wildcard, no ListBucket, no PutObject and no condition.
- **CI** (`.github/workflows/check.yml`): the TODO is removed. The majors and the steps are unchanged.

  | Action | SHA | Tag |
  |---|---|---|
  | actions/checkout | `11d5960a326750d5838078e36cf38b85af677262` | v4.4.0 (lightweight; equals `v4`) |
  | actions/setup-java | `cf277c60eb25467037889841efdb72551f06f6c3` | v4.9.1 (lightweight; equals `v4`) |
  | sbt/setup-sbt | `67d461eba2c4753196c230e02da850757ba4775e` | v1.5.14 (peeled `^{}` commit) |
  | hashicorp/setup-terraform | `b9cd54a3c349d3f38e8881555d616ced269862dd` | v3.1.2 (lightweight; equals `v3`) |

  The SHAs come from `git ls-remote --tags`. "Lightweight" is inferred from the absence of a peeled line. The guard refused a confirming command with `^{}` patterns before it executed.

## Tests
- New `environments/{dev,staging}/tests/iam_s3_grants.tftest.hcl` (module-level, mock providers, literal ARNs):
  - b10 pins the exact actions, resources and conditions for both loaders, and checks there is no PutObject, Delete* or `s3:*`. It also checks that the graph loader is unchanged.
  - b11 pins the exact object ARN and checks that no other api statement names `scholarchain-target`. The only api PutObject left is the evidence-bundles prefix.
- `terraform fmt -check -recursive`: passes. `validate`: passes for bootstrap, dev and staging.
- `terraform test`: bootstrap 32/0, dev 64/0, staging 7/0.
  - A mutation check (PutObject added to B11) failed 2 assertions as intended, and was reverted.
- tflint: clean. checkov 3.4.3 (`python -m checkov.main`): 912 passed, 0 failed, 121 skipped. tfsec is not installed.
- `scripts/tests/run-fixtures.sh`: it timed out in the foreground and was moved to the background, with no result. No script was changed. Count it as NOT RUN.

## Expected plan delta (analysis, not a plan)
- Three in-place changes: `aws_iam_role_policy.api`, `.run_loader` and `.vector_loader`.
- 0 adds, 0 destroys, 0 replacements, and no cost.

**Orchestrator check:** `git status` shows `check.yml`, `modules/iam/main.tf` and the two new test files. An output chain the agent added earlier was reverted, and no `outputs.tf` file is modified any more. The contract rows from 14-P3 must match these statements, which code review checks.
