# Review report 03: code-reviewer, 14-R3 (apply-3 IAM fix, D-11)

The orchestrator archived this from the reviewer's final report on 2026-11-10. It is condensed.

**Verdict: APPROVE.** Critical 0, major 0, minor 0, nit 1.

## Focus answers
1. **`DeleteService` will very likely be allowed.**
   - The statement is at `bootstrap/main.tf:857-872`. Its resource (`local.arn_sd_service`, `:119`) matches `service/srv-5jrna4sfkcmsb6ni`.
   - The dev provider `default_tags` set `Environment = "dev"` (`environments/dev/main.tf:6-24`), and `aws_service_discovery_service.api` takes tags (`modules/ecs/main.tf:71-85`). The service was created under the RequestTag-gated `ServiceDiscoveryTagOnCreate` statement.
   - The same `aws:ResourceTag` pattern is already used by the cleanup role (`:1496-1498`) and by `ServiceDiscoveryTagResourcesOfThisEnvironment` (`:834-849`).
   - The ECS api service does not exist yet, so no instances are registered and the delete can succeed.
2. **Least privilege holds.**
   - Only one Cloud Map destructive action was added. The tftest refuses `DeleteNamespace`, `DeregisterInstance` and any other `Delete*` (`boundary.tftest.hcl:608-615`).
   - `ValidateStateMachineDefinition` with resource `*` is justified: it has no resource type. It is pinned to its statement only (`:617-634`).
   - `ListLogDeliveries` is a harmless read.
   - The boundary and the other roles are unchanged.
3. **Apply-3 coverage:** report 22's audit matches the policy text, and **no action is missing**. The namespace (`modules/ecs/main.tf:65-69`) depends only on `name` and `vpc`, so it should not be replaced. The plan must confirm this.
4. **Policy size:** the estimate is 5,381 against the 6,144 limit, and it is asserted in the tftest. The next addition goes into a new policy document.

## Findings
- **nit (infra-engineer, backlog):** the comment at `bootstrap/main.tf:851-855` should say that Cloud Map refuses `DeleteService` while instances are registered (`ResourceInUse`). That is a dependency error, not an IAM denial. No policy change.

## Checks for the human before apply 3
- **Q1 (optional, read-only):** check that the old service carries `Environment=dev` with `aws servicediscovery list-tags-for-resource --resource-arn <srv-5jrna4sfkcmsb6ni ARN>`.
- **Q2 (required):** the apply-3 dev plan must show `aws_service_discovery_private_dns_namespace.this` with no change, not a replace.
- **Q3 (backlog):** `logs:DeleteLogDelivery` for a later destroy or update of the state machine.
