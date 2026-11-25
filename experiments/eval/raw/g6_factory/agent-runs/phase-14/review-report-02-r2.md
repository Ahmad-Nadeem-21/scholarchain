# Review report 02: code-reviewer, 14-R2 (S4 fix-forward: tf-apply IAM, Neptune 1.4)

The orchestrator archived this from the reviewer's final report on 2026-11-09. It is condensed. The orchestrator's check of open question Q1 is added at the end.

**Verdict: APPROVE.** Critical 0, major 0, minor 2, nit 2.

**Condition for the human gate.** The reviewer could not diff, so the human's plans must confirm the scope:
- **Bootstrap:** exactly 2 in-place updates (`aws_iam_policy.apply["network-compute"]` and `["data"]`) and nothing else.
- **Dev:** exactly 1 destroy, the old `scholarchain-dev-bounded-graph-params`, created first and destroyed after.

## Focus answers
1. **Least privilege holds.**
   - **`ec2:GetSecurityGroupsForVpc`** (`bootstrap/main.tf:912-922`): resource `*` with Region binding, in the apply network-compute part only. The tf roles (`:1753/1775/1802/1829`) have no `permissions_boundary`, so no boundary change was needed.
   - **`rds:CreateDBInstance` on `pg:default.neptune*`** (`:979-984`): the instance ARN must still match `db:scholarchain-<env>-*` in `NeptuneThroughRds` (`:950-971`). This statement therefore cannot create an instance outside the environment.
   - **`rds:DeleteDBClusterParameterGroup`** (`:989-994`): reaches only `cluster-pg:scholarchain-<env>-*`. The environment is validated to dev or staging, so it cannot cross environments. In-use groups cannot be deleted, and the cleanup role already holds this action.
   - **`kms:Encrypt` and `kms:ReEncrypt*`** sit inside the tag-scoped `ManageKeysOfThisEnvironment` (`:1174-1198`). The `shared` state key is not reachable.
2. **The tests pin the additions,** with the gaps listed under m2.
3. **The Neptune change is correct.**
   - `neptune1.4` is derived from `1.4.8.1` (`modules/neptune/main.tf:33`).
   - The regex refuses `1.4`, `1.5.0.0`, null and partial versions (`variables.tf:52`, tested at `neptune_engine.tftest.hcl:114-158`).
   - The new name cannot collide with the old group.
   - `create_before_destroy` gives the order: new group, then the cluster that references it, then deletion of the old, unused group.
   - No stateful resource is touched, and no caller passes the removed variable.
4. **Possible third 403:** ELBv2, rds create, modify, tag and role association, `iam:PassRole` to rds (`:1294-1311`), the service-linked roles (`:1312-1328`) and KMS `CreateGrant` are all present. The listener is HTTP, so no ACM permission is needed.

## Findings (backlog under D-01, apart from m1's confirmation)
- **m1 (human):** `rds:DeleteDBClusterParameterGroup` on the apply role is a replacement-path delete. It goes beyond D-10's literal wording ("create path"), so **the human confirms it in the gate record**. The alternative: remove it, and the human deletes the deposed old group with the cleanup role after the dev apply.
- **m2 (infra-engineer): the tftests let some broadenings pass.**
  - On the KMS statement, the condition test (`StringEquals`) and the resources are not pinned.
  - The `rds:Delete` count uses `startswith`, so `rds:*` or `rds:D*` would pass.
  - `pg:` ARNs elsewhere would not fail.
- **n1 (infra-engineer):** confirm whether `GetSecurityGroupsForVpc` supports a resource type, and either narrow the statement or cite the reference row.
- **n2 (infra-engineer):** the Neptune comment overclaims for a future 1.3-to-1.4 change on a **live** cluster. That would need `allow_major_version_upgrade`, and `apply_immediately = false` leaves the switch pending. State that such a change needs a reviewed change.

## Open questions and the orchestrator's checks
- **Q1 (default option group): resolved, not needed.** The Neptune IAM admin-actions page (https://docs.aws.amazon.com/neptune/latest/userguide/neptune-iam-admin-actions.html, section `rds:CreateDBInstance`, read 2026-11-09) lists the resource types `db`, `pg` and `subgrp` (all required), with no `og`. `rds:CreateDBCluster` lists `cluster`, `cluster-pg` and `subgrp`.
- **Q2 (whether 1.4.8.1 can be created in us-east-1):** the human checks this read-only (runbook command 0). The fallback is 1.4.8.0.
- **Q3 (rendered policy size):** the test only estimates it (under 5500 against the 6144 limit). IAM enforces the limit at the bootstrap apply.
- **Q4 (Neptune audit log group outside the cleanup scope):** a pre-existing gap, on the backlog.
