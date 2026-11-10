# Agent report 22: infra-engineer, 14-I5 (apply-3 IAM fix and audit, D-11)

The orchestrator archived this from the agent's final report on 2026-11-10. It is condensed. No AWS call was made.

**STATUS:** COMPLETE. Only `bootstrap/main.tf` and `bootstrap/tests/boundary.tftest.hcl` changed.

## Changes (tf-apply, policy part `apply_network_compute` only)
1. **New local `arn_sd_service`** = `arn:aws:servicediscovery:<region>:<acct>:service/*`.
2. **New statement `ServiceDiscoveryDeleteServiceForReplacement`:**
   - action `servicediscovery:DeleteService` only, on those service ARNs;
   - conditions `aws:RequestedRegion` = us-east-1 and `aws:ResourceTag/Environment` = dev, the same scope the cleanup role uses.
3. **`states:ValidateStateMachineDefinition`** added to `PipelineEmrConfigurationAndStateMachine`, with resource `*` and Region-bound. It is a service-level action with no resource type (Step Functions IAM guide, `concept-create-iam-advanced.html`).
4. **`logs:ListLogDeliveries`** added to `LoggingMonitoringNotification`. It is a Step Functions `logging_configuration` prerequisite the audit found missing; it was not an observed denial.

## Audit (provider aws 6.71.0, from `bootstrap/.terraform.lock.hcl`)

| Resource | Action | Covered (sid) | Added |
|---|---|---|---|
| `aws_service_discovery_service.api`, replace | `DeleteService` | **No** | **Yes** (new statement) |
| | `CreateService`, `GetService`, `GetNamespace`, `ListTagsForResource`, `TagResource` | Yes (`EcsAndAutoscalingAndDiscovery`, `DescribeInfrastructure`, `ServiceDiscoveryTag*`) | no |
| `aws_ecs_service.api`, create | `ecs:CreateService`, `ecs:TagResource`, `ecs:DescribeServices`, `elasticloadbalancing:Describe*`, `servicediscovery:GetService` | Yes | no |
| | ECS service-linked role; `iam:PassRole` (task roles go through the task definition) | Yes (`ServiceLinkedRolesOfTheStack`, `PassRolesToTheirServicesOnly`) | no |
| `aws_appautoscaling_target.api` and `policy.api_cpu` | `RegisterScalableTarget`, `PutScalingPolicy`, tags, `Describe*`, `cloudwatch:PutMetricAlarm`, service-linked role | Yes | no |
| `aws_sfn_state_machine.this`, create | `ValidateStateMachineDefinition` | **No** | **Yes** |
| | `CreateStateMachine`, `TagResource`, `DescribeStateMachine`, `ListTagsForResource`, `iam:PassRole` to `states.amazonaws.com` | Yes | no |
| | logging: `CreateLogDelivery`, `GetLogDelivery`, `UpdateLogDelivery`, `PutResourcePolicy`, `DescribeResourcePolicies`, `DescribeLogGroups` | Yes | no |
| | logging: `ListLogDeliveries` | **No** | **Yes** |
| | X-Ray | n/a (tracing disabled) | no |
| old `neptune1.3` cluster parameter group, delete | `rds:DeleteDBClusterParameterGroup` on `cluster-pg:scholarchain-dev-*` | Yes (`NeptuneClusterParameterGroupReplacement`, from 14-I4) | no |

## Gates
- `terraform fmt -check -recursive`: passes. `validate`: passes.
- `terraform test`: **bootstrap 34/0** (+1 run pinning the additions and the absences), dev 68/0.
- tflint: clean. checkov: 912 passed, 0 failed, 121 skipped.
- **Policy size:** the network-compute estimate is **5,381** characters, an over-estimate, against IAM's 6,144-character limit. No split was needed. The next addition to this part should go into a new policy document.

## Expected bootstrap plan delta
0 add, **1 change** (the `apply` network-compute managed policy), 0 destroy.

## Assumptions and risks (from the agent)
- **DeleteService relies on the old Cloud Map service carrying `Environment=dev`,** through the dev provider `default_tags`. If it does not, there is a third denial. The alternative is to drop the tag condition and keep the account and Region ARN scope.
- **If the apply-3 plan also replaces `aws_service_discovery_private_dns_namespace`,** then `DeleteNamespace` and `route53:DeleteHostedZone` are not granted, and the apply will fail with 403. **Check the plan for a namespace replace first.**
- A later destroy, or an in-place update with logging, of the state machine needs `logs:DeleteLogDelivery`, which is not granted. **Backlog:** cleanup rehearsal.
- The audit is static, from the module sources and the docs.
- The agent's step "`scripts/plan.sh` for bootstrap" is incorrect. The bootstrap is planned with `terraform -chdir=infra/terraform/bootstrap`, as in D-10 step 1.
