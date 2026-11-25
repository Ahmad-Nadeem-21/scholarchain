# Agent report 24: infra-engineer, 14-I7 (dashboard widget-7 body; Cloud Map perpetual diff, D-13)

The orchestrator archived this from the agent's final report on 2026-11-10. It is condensed. No AWS call was made.

**STATUS:** COMPLETE (code and tests).

## Changes
- **`modules/monitoring/main.tf`:** the widget-7 (Bedrock) builder uses `concat([for id in sort(tolist(local.bedrock_ids)) : [[...],[...],[...]]]...)` instead of `flatten(...)`.
  - **Root cause:** Terraform's `flatten` is **recursive**, so every row collapsed into bare strings. 8 models × 3 rows gave 24 items, each reported twice: 48 errors.
  - Example rows: `["AWS/Bedrock","Invocations","ModelId","<id>"]`, `[".","InvocationThrottles",".","."]`, `[".","InvocationClientErrors",".","."]`. Each model's first row repeats the namespace.
  - **All 8 widgets were checked.** Widgets 0-6 were already valid: widget 1 has the options object last, and there are no expression rows.
- **`modules/ecs/main.tf`:** `health_check_custom_config { failure_threshold = 1 }`.
  - Provider 6.71.0 and the AWS docs say `failure_threshold` is deprecated and "always set to 1". The empty block (config null, state 1) forced a replacement on every plan.
  - Keeping the block keeps ECS custom health status for the api registration.
  - Side effect: a harmless deprecation warning.
  - **Fallback:** if the next plan still replaces `aws_service_discovery_service.api`, **do not apply**. Switch to `lifecycle { ignore_changes = [health_check_custom_config] }`.
- **New `environments/dev/tests/dashboard_cloudmap.tftest.hcl`** (2 runs):
  - **Dashboard:** decodes `dashboard_body` and asserts 8 metric widgets, integer grid values (width 1-24, `x+width <= 24`), region present, every row a non-empty list, strings before at most one trailing object, the expression-row form, and widget 7 having 6 rows of 4 for 2 models.
  - **Cloud Map:** asserts `failure_threshold == 1`, A records and MULTIVALUE routing.
  - **Not done:** the test was not run against the old code to prove it fails.

## Gates
- `terraform fmt -check`: passes after formatting the monitoring module.
- `validate`: passes, with deprecation warnings.
- `terraform test`: **dev 70/0**, staging 7/0, bootstrap 35/0.
- tflint: clean. checkov: 912 passed, 0 failed, 121 skipped.

## Expected dev plan delta (estimate)
- 1 create: `module.stack.module.monitoring.aws_cloudwatch_dashboard.this`.
- Cloud Map: **no change**.
- The deposed `neptune1.3` parameter group delete.
- Anything else still pending from apply 4.
- No IAM or bootstrap change.
