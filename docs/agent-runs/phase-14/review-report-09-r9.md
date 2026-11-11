# Review report 09: code-reviewer, 14-R9 (14-I9 cleanup task-definition deregister and inventory reads)

The orchestrator archived this from the reviewer's final report on 2026-11-11. It is condensed.

**Verdict: APPROVE.** Critical 0, major 0, minor 2, nit 2.

## Focus answers
1. **`DeregisterTaskDefinition`** (`bootstrap/main.tf:1513-1519`) is a single action on `*`, with `aws:RequestedRegion` (`:166`).
   - `EcsOfThisEnvironment` (`:1493-1505`) keeps only its ARN-scoped actions, and nothing else was widened.
   - **Accepted residual:** the cleanup role can mark task-definition revisions in any family in the Region INACTIVE. That is not destructive.
2. **The cleanup `inventory` part** (`:1774-1788`, `:1834`) is the ops-read inventory plus the ECR describe and list actions.
   - It holds no `GetSecretValue`, no `kms:Decrypt`, and `s3:GetObject` only on the state key.
   - **The identity is confirmed.** `do_apply` requires the `tf-cleanup` role (`cleanup.sh:254,631`), then runs `do_report_core` in the same process (`:671`, `:678`).
   - Every `cl_inventory` call is now covered (`cleanup-lib.sh:90-164`), and ops-read is unchanged.
3. **What remains from S11 is covered.**
   - The Neptune cluster, subnet group and parameter group names match the rds ARNs (`neptune/main.tf:27,37,49`; `main.tf:137-141`; `NeptuneThroughRdsOfThisEnvironment` `:1569-1592`).
   - The EC2 deletes need Region plus `aws:ResourceTag/Environment`, which the provider `default_tags` supply (`environments/dev/main.tf:6-24`).
   - The flow-log group matches, and the bulk-load role is covered.
   - **No missing action was found that would stop the next session cleanup.**
4. **The tftest pins the new statement exactly,** plus the six-policy count and the read-only inventory. The size is checked by the existing runs.

## Findings (backlog, infra-engineer)
- **minor:** `boundary.tftest.hcl:1098-1105` claims that only the cleanup role may deregister task definitions. But the **apply** role holds `ecs:DeregisterTaskDefinition` (`main.tf:967`, pre-existing, needed for replacements). The check is vacuous, because the `aws_iam_policy_document` mock replaces the JSON. Limit it to the jsonencode parts, or reword it.
- **minor:** the cleanup role header (`main.tf:1437-1451`) still says "five" policy parts, and its not-scopable list omits the new statement.
- **nits:** stale counts in the test comments (`:215-216,231`), and the `cleanup.sh:100-119` header doesn't say the after-inventory runs as tf-cleanup.

## Unverified
- The service-authorization reference row for `DeregisterTaskDefinition`. The S11 AccessDenied is consistent with no resource type.
- **The Neptune audit log group** `/aws/neptune/scholarchain-<env>-…` would be listed as UNEXPECTED, because no cleanup Allow covers it. It needs `--accept-remaining` or a human deletion. It does not block the Terraform destroy.
- The reviewer could not run `terraform test`. Report 29 gives bootstrap 36/0.
