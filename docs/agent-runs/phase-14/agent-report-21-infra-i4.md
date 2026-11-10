# Agent report 21: infra-engineer, 14-I4 (S4 fix-forward: tf-apply IAM, Neptune 1.4)

The orchestrator archived this from the agent's final report on 2026-11-09. It is condensed. No AWS call, no plan and no apply were made.

**STATUS:** COMPLETE on the offline gates. Code review and the human's plan sign-off are pending (escalation rule 3).

## Neptune: family `neptune1.4` with an explicit `engine_version = "1.4.8.1"`; the family is derived from the version
- **Correction to the premise:** the module already pinned `engine_version = "1.4.5.1"`. The bug was the family default `neptune1.3`, together with a stale comment. The Neptune parameter-groups page and the real CreateDBCluster error both say `neptune1.4` for 1.4.x; the 1.4.x release notes still say `neptune1.3`.
- **Why 1.4.8.1:**
  - it is the latest 1.4.x (2026-10-06, end of life TBD);
  - it supports Serverless;
  - openCypher, Gremlin 3.7.1, IAM auth and the bulk loader are unchanged.
  
  1.3.x is the older line, and its end-of-life row could not be read. 1.5.0.0 is refused by validation, because TinkerPop 3.8 and openCypher 1.1 change step semantics.
- **Parameters:** none found that differ in 1.4. The two parameters we set (`neptune_enable_audit_log`, `neptune_query_timeout`) are the same.
- **Implementation:**
  - `engine_version` is validated by `^1\.[34]\.\d+\.\d+$`;
  - the `parameter_group_family` variable is **removed**, and the family is now derived from the version;
  - the group name carries the family (`…-params-neptune1-4`) and the group uses `create_before_destroy`;
  - new outputs: `engine_version`, `parameter_group_family`, `parameter_group_name`.
- **UNVERIFIED:** whether 1.4.8.1 can be created in us-east-1 today. The human checks this read-only before applying. The fallback is 1.4.8.0, in the same family.

## IAM additions (tf-apply role only, `bootstrap/main.tf`)
1. **`ec2:GetSecurityGroupsForVpc`:** new statement `AlbSecurityGroupDiscovery`, resource `*` with `aws:RequestedRegion`. The agent could not confirm a resource type. This fixes the observed 403.
2. **`rds:CreateDBInstance` on `pg:default.neptune*`:** new create-only statement `NeptuneDefaultInstanceParameterGroup`. The writer instance names no parameter group, so the engine default group is evaluated. This is **inferred** from `neptune-iam-admin-actions.html` as the likely third 403.
3. **`rds:DeleteDBClusterParameterGroup` on `cluster-pg:scholarchain-<env>-*`:** new statement `NeptuneClusterParameterGroupReplacement`. The family change replaces the group the failed apply created. **This is the apply role's only `rds:Delete*` action, a deliberate exception that needs the human's confirmation.** A parameter group holds no data.
4. **`kms:Encrypt` and `kms:ReEncrypt*`:** added to the existing tag-scoped `ManageKeysOfThisEnvironment` statement. These are the Neptune encryption minimum (`encrypt.html`).
- **Not changed:**
  - the boundary, which bounds only stack-created roles and never tf-apply. A test now pins that it holds no `rds:` or `elasticloadbalancing:` action;
  - the plan, ops-read and cleanup roles. Refresh is `Describe*`, the cleanup role already has `DeleteLoadBalancer`, and `GetSecurityGroupsForVpc` is create-only.
- **Audited and already present:** the ELBv2 create, modify and tag actions; `ec2:Describe*`; the rds create, modify, tag and `AddRoleToDBCluster` actions; `iam:PassRole` for the bulk-load role; `CreateServiceLinkedRole` for rds, elasticloadbalancing and ecs.

## Gates
- `terraform fmt -check`: passes.
- `validate`: passes for bootstrap, dev and staging.
- `terraform test`: **bootstrap 33/0** (+1 run pinning the additions), **dev 68/0** (+4 runs: 1.4.8.1 gives neptune1.4, 1.3.4.0 gives neptune1.3, "1.4" and 1.5.0.0 are refused), staging 7/0.
- tflint: clean. checkov: 912 passed, 0 failed, 121 skipped.
- Note: `terraform init -backend=false` exits 1 in bootstrap and dev ("No valid credential sources found"). It tries the S3 backend cached in `.terraform` since the S1b migration. validate and test are unaffected.

## Expected plan deltas (analysis, not run)
- **Bootstrap:** 0 add, **2 change** (`aws_iam_policy.apply["network-compute"]`, `aws_iam_policy.apply["data"]`), 0 destroy.
- **Dev re-plan:**
  - **1 replacement** of `aws_neptune_cluster_parameter_group.this`: the new group `…-params-neptune1-4` is created first, then the old `neptune1.3` group is destroyed;
  - **adds** for the ALB, target groups, listeners and rules, `aws_neptune_cluster.this`, `aws_neptune_cluster_instance.writer`, the ECS services waiting on the ALB, and the alarms and wiring that depend on them;
  - probably 0 changes and exactly **1 destroy** (the old parameter group).
  
  No stateful destroy is expected: no cluster exists yet.

## Partial-state issues
- **Apply the bootstrap first.** Without addition 3, the dev apply would fail at the last step, deleting the old group.
- No tainted resources are expected. If the plan shows `is tainted`, report it, and do not taint or untaint from an agent.
- **Teardown note:** Neptune audit-log export creates `/aws/neptune/<cluster>/audit` outside `/scholarchain/<env>/*`, so the cleanup role cannot delete it, and a leftover log group is expected (a pre-existing gap; backlog).
