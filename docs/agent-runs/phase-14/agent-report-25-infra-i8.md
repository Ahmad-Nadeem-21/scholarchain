# Agent report 25: infra-engineer, 14-I8 (Cloud Map `ignore_changes` fallback, D-14)

The orchestrator archived this from the agent's final report on 2026-11-10. It is condensed. No AWS call was made.

**STATUS:** COMPLETE.

## Changes
- **`modules/ecs/main.tf`**, in `aws_service_discovery_service.api`:
  - `health_check_custom_config {}`, with the deprecated `failure_threshold = 1` removed;
  - `lifecycle { ignore_changes = [health_check_custom_config] }`;
  - a comment explaining it: provider 6.x does not read the block back; the block is kept for create-time behaviour; never remove `ignore_changes` while the api is registered (`ResourceInUse`).
  
  The orchestrator's `git diff` against the human's apply-5 commit shows only this block and its comment changed.
- **`environments/dev/tests/dashboard_cloudmap.tftest.hcl`:**
  - the Cloud Map run asserts that the block is present (`length == 1`), and keeps the A record and MULTIVALUE assertions;
  - a comment notes that tftest cannot assert lifecycle meta-arguments;
  - the dashboard run is unchanged.

## Gates
- `terraform fmt -check`: passes.
- `validate`: passes for dev and staging, and **the `failure_threshold` deprecation warning is gone**.
- `terraform test`: dev 70/0, staging 7/0, bootstrap 35/0.
- tflint: clean. checkov: 912 passed, 0 failed, 121 skipped.
- The guard refused one combined command (`unknown-cwd-target`) before it executed. It was split into separate commands, with no workaround.

## Expected dev plan delta
**0 lines for `module.stack.module.ecs.aws_service_discovery_service.api`.** Only a real plan can confirm this.
