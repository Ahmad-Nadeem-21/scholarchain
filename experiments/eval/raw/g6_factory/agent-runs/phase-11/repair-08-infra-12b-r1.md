# Repair 08: infra-engineer, 12b-R1 (12b review repairs under D-04)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE. Authoring checks only: no plan, apply or destroy; no AWS call; no sbt; nothing staged.
- **Approval:** this is a security change (escalation rule 3). It needs code review and explicit human approval before any apply.

## Gates

| Command | Result |
|---|---|
| `fmt -check -recursive` | exit 0 |
| `init -backend=false` and `validate` for bootstrap, dev and staging | valid |
| `terraform test`, bootstrap | 5 passed, 0 failed (new) |
| `terraform test`, dev | 34 passed, 0 failed (was 20) |
| `terraform test`, staging | 5 passed, 0 failed (was 2) |
| checkov | 866 passed, **0 failed**, 116 skipped, no new skips |
| tflint | not run (not installed) |
| Mutation checks | Removing the boundary from `demo_access`, or hardcoding Neptune `deletion_protection = false` in staging, made the tests fail. Both were then restored. |

- **checkov counts.** The pass count fell from 880 to 866 because checkov does not evaluate the policies converted to `jsonencode`.
- **Boundary size.** The boundary policy is 5947 of 6144 characters in dev. The staging worst case is asserted below the limit.
- **Guard refusals, not retried:** `opaque-redirect-target` and `unknown-cwd-target`. The edits were redone with the Edit and Write tools.

## Findings repaired

| Finding | Change | Pinned by |
|---|---|---|
| M1 | Boundary policy `scholarchain-<env>-stack-boundary`. The apply role's CreateRole, UpdateAssumeRolePolicy, PutRolePolicy, PutRolePermissionsBoundary and AttachRolePolicy require this boundary. Boundary changes and new policy versions are denied. `permissions_boundary` is set on every stack role (13 in dev, 12 in staging), and the ARN is validated per environment. | `bootstrap/tests/boundary.tftest.hcl`; `every_*_role_carries_the_boundary`; another environment's boundary or a missing one is refused |
| M2 | Cleanup deletes have no wildcard action left. They are tag-scoped or name-scoped, and `ScheduleKeyDeletion` needs the Environment tag. The apply role's `rds:Create*` and `Modify*` became explicit name-scoped actions. | `cleanup_role_deletes_are_scoped_to_the_environment`. The apply rds scoping has only indirect coverage. |
| M3 | Walked every resource type in the dev root. Added budget ModifyBudget (dev only), the read actions for the bootstrap S3 object, bucket sub-resource Put/Delete, the vector bucket policy read, ECR ListImages, SQS SetQueueAttributes, ECS PutClusterCapacityProviders, EMR TerminateJobFlows (tag-scoped), and IAM ListInstanceProfileTags. | boundary test runs |
| M4 | `s3:DeleteObject` on the three job output prefixes, for the EMR instance profile and the S3 endpoint policy. | `s3_endpoint_deletes_job_output_prefixes_only`. The EMR role statement has no direct test. |
| M5 | Exception text added to the README. The HTTP and TLS checkov skips cite D-04. | documentation |
| m1 | `UpdateSecret` removed from the apply role's Allow and added to its Deny. CreateSecret with a value cannot be denied, because IAM has no condition key for it. This is documented. | none (data document) |
| m2 | Forwarded patterns are checked case-insensitively against `/metrics`, `/metrics/` and `/metrics/x`. The blocked list must keep `*metrics*`. | 10 new runs in `alb_routing` |
| m3 | Outputs report the real attributes for Neptune, the 5 tables and the ALB. | both `stateful_tier` tests, plus the mutation check |
| m5 | Dev uses `skip_final_snapshot = true` and staging keeps the final snapshot. The README no longer claims zero idle cost for staging. | `dev_has_no_prevent_destroy…`, `staging_keeps…` |
| **Q1** | **A real apply failure, now fixed.** `AmazonEMRServicePolicy_v2` allows PassRole only for `EMR_EC2_DefaultRole`. Inline PassRole was added on the custom instance role. | none |
| **Q2** | **A real apply failure, now fixed.** `%` is not allowed in ALB path patterns, and a rule allows at most 5 wildcards. The blocked list is now `["*..*", "*metrics*"]`. The ALB normalises the URI before matching. | 3 validation runs |
| Q3, Q4 | Not verified. Added defensively: `rds:CreateDBClusterSnapshot` for the cleanup role, and `PutAutoTerminationPolicy` for Step Functions. | none |

## For the human (rule 3 and before any apply)

- **Region-only actions.** `ec2:DeleteFlowLogs` and `ec2:DisassociateRouteTable` have only a Region condition, because tag support was not confirmed. In the worst case, a dev cleanup could remove another environment's flow log or route-table association, which an apply can recover. Application-autoscaling and `elasticmapreduce:DeleteSecurityConfiguration` have no resource-level permissions.
- **A broad boundary.** It includes `ec2:*SecurityGroup*`, `*LaunchTemplate*`, `*NetworkInterface`, `ssm:GetParameter*` and `logs:PutResourcePolicy`, for the EMR, SSM and Step Functions needs. Its allow list is closed, with 3 explicit Denies. A new role must be added to the module's boundary output and the test list.
- **Policy size.** The data-document policy parts are not measured with mock providers. They are estimated below 6144 characters but not proven.
- **Apply order.** Bootstrap runs first. `scripts/plan.sh` (12c) must pass `-var permissions_boundary_arn=...`, which has no default.
- **Destroy rehearsal.** After the first apply, rehearse a destroy under the cleanup role before Phase 14. It confirms Q3 and Q4 and the EC2 tag exceptions.
- **Backlog, unchanged:** the rest of m4, m6 to m10, n1, Q5.
