# Review report 01: code-reviewer, 12b infra/terraform

The orchestrator archived this from the reviewer's final report on 2026-11-02. It is a summary, not a verbatim copy.

## Scope and verdict

- **Scope:** all of `infra/terraform/**` except `.terraform/**`. It was checked against course-spec Phase 12, the CLAUDE.md invariants, contract sections 6.1, 7, 8 and 10, phase-11 D-02 and D-03, and the 12a and 12b reports.
- **Verdict:** **REQUEST_CHANGES**. 0 critical, 5 major (M1, M2 and M5 are security), 10 minor, 1 nit.
- **Missing evidence:** the tflint output; a real plan; a destroy rehearsal under the cleanup role (before Phase 14).

## Blocking findings

| # | Sev | Where | Finding | Owner |
|---|---|---|---|---|
| M1 | major, security | `bootstrap/main.tf:560-576`, `:594-611` | The apply role can CreateRole, UpdateAssumeRolePolicy and PutRolePolicy on `role/scholarchain-<env>-*` with no condition. It can therefore create an admin role trusted by itself, which voids every Deny. Fix: a permissions boundary required by condition on those actions; deny changes to the boundary; set `permissions_boundary` on every stack role. | infra-engineer, plus human approval (rule 3) |
| M2 | major, security | `bootstrap/main.tf:671-705`, `:742-747` | The cleanup role's `ec2`, `rds`, `logs`, `ecs`, `elbv2`, `states`, `cloudwatch` and `sns` deletes, and `kms:ScheduleKeyDeletion`, apply to `*` with only a Region condition. So the dev cleanup role can delete staging Neptune (after `ModifyDBCluster`) or schedule deletion of staging's KMS key. Fix: an `aws:ResourceTag/Environment` condition or name-scoped ARNs; the same for the apply role's `rds:Modify*` (`:353-366`). | infra-engineer, plus human approval |
| M3 | major | `bootstrap/main.tf:788-791`, `:124-248`, `:669-775` | The cleanup role cannot finish dev teardown. It lacks `s3:GetObject` on `emr-code/*` (the refresh of `aws_s3_object.bootstrap`) and `budgets:ModifyBudget` (the budget in the dev root). Destroy fails with 403, and Neptune, the endpoints and ECS keep billing. | infra-engineer |
| M4 | major | `modules/emr/main.tf:145-221`, `modules/network/main.tf:569-578`; contract 7.4 | The EMR instance profile and the S3 endpoint policy have no `s3:DeleteObject`. The FileOutputCommitter or EMRFS commit (copy and delete, `_temporary/`) then fails, so curated and graph output is never committed. Fix: DeleteObject on job output prefixes only (`curated/env/*`, `graph/env/scope/*`, `logs/env/scope/*`). | infra-engineer; documentation-engineer for 7.4 after approval |
| M5 | major, security | `modules/alb/main.tf:75-82`, `:53-59`; `modules/network/main.tf:441-457` | Departure 9: plain HTTP carries the bearer key, and the hop from the ALB to the target is HTTP even with a certificate. This breaks the CLAUDE.md rule "data is encrypted in transit". It needs a ratified human exception, or TLS end to end (which also needs a service-engineer change). | human decision; then infra-engineer, and service-engineer if TLS |

**Orchestrator note on M4.** A read-only grep of `modules/**` for an S3 committer setting (`committer`, `fs.s3a.committer`, `outputcommitter`) found no match, so the Hadoop and Spark jobs use the defaults. M4 is therefore reachable unless the EMR defaults avoid deletes, which is to be confirmed.

## Non-blocking (backlog)

- **m1 (security):** the apply role's `secretsmanager:UpdateSecret` and `CreateSecret` accept `SecretString`, and the Deny omits them.
- **m2:** the `/metrics` validation tests only the literal path. It accepts `/metrics/*` and `/Metrics`, and `blocked_path_patterns` can be overridden. The defaults are safe.
- **m3 (vacuous test):** the stack outputs report the deletion-protection input value, not the resource attributes.
- **m4:** EMR `VisibleToAllUsers=false`; no TerminateJobFlows for the cleanup role; a missing `hadoop.args` leaves the cluster idle for 1800 s.
- **m5:** a unique final Neptune snapshot is taken every session and never deleted, so idle cost is not USD 0.
- **m6:** the budget lives in the dev root, so dev teardown deletes it.
- **m7:** the endpoint policies lack `aws:ResourceAccount`.
- **m8:** the deploy role's RunTask has no cluster condition, and RegisterTaskDefinition is on `*`. Together with PassRole, this gives loader authority.
- **m9:** grants beyond the contract: `ListBucket` on the api and worker roles, and the run loader's `reports/` Put.
- **m10:** no account-level S3 Block Public Access.
- **n1:** the `pipeline_long_running` alarm cannot fire while a run hangs.

## Verified with no finding

- No IGW, NAT, public subnet or public IP.
- The ALB is internal, with a fixed 404 default and a priority-1 deny. `/METRICS`, `//metrics`, `/v1/../metrics` and `%2e` all end in a 404. The routing test is not vacuous.
- Graph access is read-only. No runtime or loader role holds a data Delete. Titan is InvokeModel only. PassRole is scoped by `PassedToService`.
- No secret version. Only the secret's ARN and name are outputs.
- All buckets have the public-access block, SSE-KMS, a TLS-only policy and BucketOwnerEnforced.
- Capacity ceilings: EMR at most 5, ECS at most 4, Neptune at most 16 NCU.
- Flipping staging protection fails the plan. Nothing is destroyed silently.
- The data_lake and CKV2_AWS_5 checkov skips hold.
- The ASL shapes are plausible.

## Unverified questions (AWS behaviour)

- **Q1:** AmazonEMRServicePolicy_v2 may allow PassRole only for `EMR_EC2_DefaultRole`. Then the custom instance-profile role needs its own PassRole grant.
- **Q2:** `%` may not be allowed in ALB path patterns. Does the ALB match on the raw or the decoded path?
- **Q3:** does a final snapshot need `rds:CreateDBClusterSnapshot`?
- **Q4:** does the Step Functions role need `PutAutoTerminationPolicy` or AddTags?
- **Q5:** is there an `s3vectors` interface endpoint? Is the `ModelId` dimension right? Does EMR 7.10 work without NAT?

The reviewer also confirmed that `.gitignore` already lists `.terraform/`, `*.tfstate` and `*.tfstate.*` (lines 31-33), so no build-engineer action is needed.
