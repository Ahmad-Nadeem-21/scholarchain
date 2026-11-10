# Agent report 23: infra-engineer, 14-I6 (SFN read set, refresh audit, cleanup log delivery, D-12)

The orchestrator archived this from the agent's final report on 2026-11-10. It is condensed. No AWS call was made.

**STATUS:** COMPLETE. Only `bootstrap/main.tf` and `bootstrap/tests/boundary.tftest.hcl` changed. The agent could not run checkov (`command not found`), so **the orchestrator ran `python -m checkov.main -d infra/terraform --framework terraform`: 912 passed, 0 failed, 121 skipped.**

## Changes
1. **`refresh_read`** (shared by the apply, plan and cleanup roles): new `ReadStateMachineVersionsOfThisEnvironment`, with `states:ListStateMachineVersions` and `states:ListStateMachineAliases` on `stateMachine:scholarchain-<env>-*`.
   - `states:Describe*` and `states:ListTagsForResource` were already in `DescribeInfrastructure`.
   - ops-read is unchanged: no script reads Step Functions.
2. **Cleanup delete-service part:** new `StateMachineLogDeliveryNoResourceLevelSupport`, with `logs:DeleteLogDelivery`, `GetLogDelivery` and `ListLogDeliveries` on `*`, Region-bound.
   - `states:DeleteStateMachine` was already present, scoped to `arn_sm`.
3. **tftest:** new run `state_machine_read_and_delete_permissions_are_pinned`. The new Sid was added to two existing cleanup allow-lists, and nothing was weakened.

## Read set and refresh audit
- **The provider's `aws_sfn_state_machine` read** (6.71.0): `DescribeStateMachine`, `ListTagsForResource`, `ListStateMachineVersions`.
  - `ListStateMachineAliases` is **not confirmed**. It was added as a cheap read-only guard.
  - The provider source could not be read; only the observed denial and the authorization reference were checked.
- **The other apply-3 resources** are all already covered by `DescribeInfrastructure` (shared refresh-read):
  - ECS services: `Describe*`, `List*`;
  - Cloud Map: `Get*`, `List*`;
  - Application Auto Scaling: `Describe*`, `ListTagsForResource`;
  - `cloudwatch:GetDashboard`;
  - ELBv2: `Describe*`;
  - Neptune: `rds:Describe*`, `ListTagsForResource`.
  
  The apply role already read them successfully in apply 3.
- **Cleanup for S11:**
  - `DeleteStateMachine` is present, and `Describe*` covers the polling while the delete completes;
  - the log-delivery actions were missing and are now added;
  - the module does not set `publish`, so no versions or aliases exist, and the provider deletes only the state machine.

## Size
- network-compute is unchanged at 5,381.
- refresh-read grows by about 250. The test asserts it stays below 5,500.
- No new policy document was needed.

## Gates
- `terraform fmt -check`: passes after formatting the test.
- `validate`: passes.
- `terraform test`: **bootstrap 35/0**, dev 68/0.
- tflint: clean.

## Expected bootstrap plan delta
0 add, 0 destroy. In-place changes to:
- `…-tf-apply-refresh-read`;
- `…-tf-cleanup-refresh-read`;
- `…-tf-plan-refresh-read`;
- `…-tf-cleanup-delete-service`.

That is **4 changes** in total.

## Taint recommendation
- The state machine is almost certainly tainted, because the create returned an error after setting the ID.
- **Recommended:** the human runs `terraform untaint` on it after the bootstrap apply. That avoids a delete and recreate, and keeps `states:DeleteStateMachine` off the apply role.
- The alternative, a replacement, needs a new work order to add a delete to the apply role.
