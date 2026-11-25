# Agent report 29: infra-engineer, 14-I9 (S11 cleanup follow-up: task-definition deregister, cleanup inventory reads)

The orchestrator archived this from the agent's final report on 2026-11-11. It is condensed. No AWS call was made. Escalation rule 3 was approved by the human in the session. The `decisions.md` entry (D-18) follows once the human's `stash@{0}` is popped.

**STATUS:** COMPLETE. Only `bootstrap/main.tf` and `bootstrap/tests/boundary.tftest.hcl` changed.

## Root cause and changes
- **A. The task-definition denial:**
  - `ecs:DeregisterTaskDefinition` was in `EcsOfThisEnvironment` with a task-definition ARN as its resource;
  - the ECS service authorization reference lists **no resource type** for that action, so the ARN-scoped grant **never matched**;
  - the action moves to a new `EcsDeregisterTaskDefinitionNoResourceLevelSupport`, with resource `*` and the Region bound;
  - `ecs:DeleteTaskDefinitions` stays ARN-scoped. It is only called with `delete_on_destroy`, which no module sets.
- **C. The UNKNOWN report sections:**
  - `cleanup.sh apply` runs the report in the **tf-cleanup** session when Terraform fails (`cleanup.sh` ~669-678), not as ops-read. ops-read already has the reads;
  - a new cleanup policy document `inventory` holds the ops-read inventory statements plus ECR describe and list. It is read-only: no secret value, no Decrypt, and no object read other than the state key;
  - the cleanup role goes from 5 to 6 policies.
  - **The human should confirm which profile the failed report ran under.** If it ran as ops-read, the live policy has drifted from the source.
- **B. Audit of the `--mode session` destroy path** (targets at `scripts/lib/cleanup-lib.sh:19`, from source and docs): nothing else is missing. The audit covered:
  - ECS services, cluster and capacity providers; application autoscaling; Cloud Map plus its Route 53 zone;
  - the ALB; the state machine and its log delivery; the IAM roles and the instance profile;
  - the demo instance; the alarms and dashboard; the Neptune cluster, parameter group and subnet group;
  - the security groups and their rules; subnets and route tables; the VPC; the endpoints;
  - the flow log and its log group.
  
  **Residual risk:** revoking the default security group's rules relies on it carrying the Environment tag. A real destroy is the only full proof.

## Gates
- `terraform fmt -check`: passes. `validate`: passes.
- `terraform test`: **bootstrap 36/0** (new run `cleanup_ecs_task_definition_and_inventory_permissions_are_pinned`), dev 70/0.
- tflint: clean. checkov: 912 passed, 0 failed, 121 skipped.
- **Sizes:**
  - every part is asserted under 6,144;
  - delete-network grows by about 160;
  - the new inventory document is about 2.4k;
  - network-compute is unchanged at about 5,381.
- The guard refused two commands before they executed: a heredoc mentioning a Terraform destroy, and a second `cd`. Both were rerun with `-chdir`.

## Expected bootstrap plan delta (dev)
**2 add** (`aws_iam_policy.cleanup["inventory"]` and its attachment), **1 change** (`aws_iam_policy.cleanup["delete-network"]`, a new policy version), 0 destroy.

## Next
Code review (14-R9). Then the human applies the bootstrap, and either re-runs the session cleanup or plans and applies the full stack.
