# Review report 02: code-reviewer, 12b re-review (12b-R1)

The orchestrator archived this from the reviewer's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **Scope:** `infra/terraform/**` except `.terraform/**`, plus contract sections 3.3, 4.1, 6.2 and 7.4. It was checked against repair-08, the doc2 report and D-04. The reviewer did not re-run the tests.
- **Verdict:** **REQUEST_CHANGES**. 0 critical, 3 major (all security), 2 minor, 2 nit.

## Blocking

| # | Where | Finding | Fix suggested | Owner |
|---|---|---|---|---|
| B1 | `bootstrap/main.tf:756-766` (`kms:TagResource` on `*`, conditioned only on the RequestTag), `:504` (`ec2:CreateTags` on `*`, Region only), `:581` (servicediscovery TagResource), `:788-793` (`kms:UpdateAlias` unconditioned). These undercut the cleanup's tag-trusting deletes at `:984-1000`, `:1036-1041` and `:1201-1207`. The key policy delegates `kms:*` to root. | **Tag mutation defeats M2.** The dev apply role tags the staging KMS key (or a customer-managed state-bucket key) `Environment=dev`, and the dev cleanup role then runs `ScheduleKeyDeletion`. All staging data becomes unreadable. Retagging staging EC2 resources lets dev cleanup delete them the same way. | Tag writes only on resources already tagged with this environment, or at create time only (`ec2:CreateAction`). Drop or deny `kms:TagResource` on existing keys tagged for another environment. Scope the alias actions to this environment's keys. Add an explicit cleanup Deny on the state-bucket key ARN. | infra-engineer, plus human (rule 3) |
| B2 | Boundary `bootstrap/main.tf:314-328` (`ec2:TerminateInstances`, `*SecurityGroup*`, `*NetworkInterface`, `*LaunchTemplate*`, `RunInstances`, `CreateFleet`, `Create/DeleteTags` on `*`, with no Region or tag condition), `:245-250` (GetSecretValue on `scholarchain/<env>/*`), `:281-287` (RunJobFlow with only a tag condition) | **The boundary is too broad.** The apply role can create a boundary-carrying role trusted by itself, with an inline policy granting those actions, and then assume it. That role can terminate any instance in any Region, read the bearer key (voiding the apply role's NoSecretValueAccess Deny), and launch fleets of any size. That voids the Region bound and the 5-instance ceiling. README lines 117, 121 and 133 overclaim. | Add `aws:RequestedRegion` to the no-resource-level statement. Tag-condition the destructive and compute EC2 actions (`ec2:ResourceTag/for-use-with-amazon-emr-managed-policies`, which is what EMR's v2 policy uses, or Environment). Narrow GetSecretValue to `scholarchain/<env>/api-auth-*`. Record as a residual that trust-policy content is controlled only by plan review; the human ratifies it or adds an SCP. | infra-engineer, plus human (rule 3) |
| B3 | `modules/emr/main.tf:327-352` (`EnableInTransitEncryption = false`, CKV_AWS_351 skipped); README:92 ("Everything else is encrypted in transit"); contract 6.2 ("API path only") | **An unratified second plaintext path.** Hadoop and Spark shuffle and HDFS traffic between EMR nodes is plaintext. D-04 ratified the API path only. | The human either extends the exception to EMR intra-cluster traffic or requires in-transit encryption (a certificate bundle). Then README:92 and contract 6.2 are corrected. | human; infra-engineer; documentation-engineer |

## Non-blocking (backlog)

- **m-a:** the EMR-managed security groups have no `revoke_rules_on_delete`. After a cluster run, the cross-references EMR adds make a dev destroy fail with DependencyViolation on the groups, subnets and VPC.
- **m-b:** some tests would pass with the behaviour broken:
  - the size check is vacuous for the mocked policy parts;
  - there is no assertion on the EMR DeleteObject statement;
  - the role enumeration depends on a hand-maintained output;
  - the apply rds scoping has no direct test.
- **n-a:** the `tf-*` role protection omits TagRole, UntagRole, PassRole and AddRoleToInstanceProfile. This is harmless today.
- **n-b:** README and the ALB comment say "TLS 1.3 policy", but the policy allows TLS 1.2 and 1.3.

## Status of the original findings

| Finding | Status |
|---|---|
| M1 | Partially closed. Every role-changing action requires the boundary, the boundary is protected, and all 13 dev and 12 staging roles carry it. The gap is B2. |
| M2 | Partially closed. Name and tag scoping are done, and `default_tags` carries Environment. The Region-only exceptions are acceptable. The gap is B1. |
| M3 | Closed for the types walked. See m-a, Q-b and Q-c. |
| M4 | Closed. The EMR role, the endpoint and the boundary match contract 7.4. |
| M5 | Accurate for the API path. See B3. |
| m1, m2, m3, m5, Q1, Q2 | Closed. m1 is reopened through B2. The `/metrics` routing has no regression. |

## Unverified questions (for the destroy rehearsal, or earlier)

- **Q-a:** does `UpdateAssumeRolePolicy` carry `iam:PermissionsBoundary` in its request context? If not, the update fails closed.
- **Q-b:** Cloud Map private DNS namespaces may need `route53:CreateHostedZone`, `GetHostedZone`, `ListHostedZonesByName` and `DeleteHostedZone`, and neither role has them. **If so, both the first apply and the destroy fail.**
- **Q-c:** does `ecs:DeregisterTaskDefinition` support resource-level permissions?
- **Q-d:** does the boundary cover every action `AmazonEMRServicePolicy_v2` uses (`ModifyNetworkInterfaceAttribute`, `CreateNetworkInterfacePermission`, volume actions)?
- **Q-e:** EMRFS `_$folder$` markers outside the allowed prefixes.
- **Q-f:** are dev and staging in one account? Is the state-bucket key customer-managed and tagged? The B1 and B2 impact depends on this.
- **Q-g:** EMR AddTags at RunJobFlow against the `aws:ResourceTag` condition.
