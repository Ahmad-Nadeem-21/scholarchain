# Repair 10: infra-engineer, 12b-R2 (B1, B2, B3, Q-b, residuals, scanners; D-05)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE. No plan, apply or AWS call; nothing staged.
- **Approval:** this is a security change under rule 3. The scoped check (D-05 item 7) and human approval are pending.

## Gates

| Check | Result |
|---|---|
| `fmt -check -recursive` | exit 0 |
| `validate`: bootstrap, dev, staging | valid |
| `terraform test` | bootstrap 7, dev 34, staging 5; all pass |
| tflint 0.65.0 (ruleset.terraform 0.15.0) | 44 findings on the first run, 0 on the final run |
| checkov 3.4.3 | 866 passed, 0 failed, 116 skipped (unchanged) |

**tflint fixes:**
- `required_version` and the exact provider pin `6.71.0` added in 20 modules;
- unused `data.aws_partition` removed in data_lake, messaging and neptune;
- unused `local.arn_sm_execution` removed in bootstrap.

**Guard refusal (not retried):** `sed -i '/^data "aws_partition" .../d'` was refused as `opaque-write-argument`. The agent used the Edit tool instead.

## Changes

| Item | Change | Test |
|---|---|---|
| B1, EC2 tags | `ec2:CreateTags` is out of the general statement. Tagging is allowed only at create time (`ec2:CreateAction`), or on resources already tagged with this environment, and only in us-east-1. | `apply_role_tagging_and_alias_actions_are_scoped` |
| B1, Cloud Map tags | At create, with the request tag and no existing tag; or on resources already tagged with this environment. Region-bound. | same |
| B1, KMS tags | `CreateKey` requires the request tag and the Region. `TagResource` is allowed only on keys with no Environment tag yet, so a key already tagged for another environment cannot be re-tagged. | same |
| B1, aliases | Create and UpdateAlias require the target key to carry this environment's tag. Cleanup is split the same way. | same |
| B2 | A Region condition on the whole NoResourceLevelSupport statement and on RunJobFlow. The boundary's GetSecretValue is limited to `scholarchain/<env>/api-auth-??????`. | `boundary_is_bound_to_the_region_and_to_the_api_auth_secret` |
| B3 | The README transport section now names exactly two plaintext paths, the API path (D-04) and EMR intra-cluster traffic (D-05). The CKV_AWS_351 skip cites D-05. | text only |
| n-b | "TLS 1.2 and 1.3 policy" | none |
| **Q-b** | **This was an apply and destroy blocker**, per https://docs.aws.amazon.com/cloud-map/latest/dg/security_iam_id-based-policy-examples.html. Added: for apply, `route53:CreateHostedZone` and `ListHostedZonesByName` on `*`, and `GetHostedZone` on hosted zones; for cleanup, `GetHostedZone` and `DeleteHostedZone` on hosted zones, and `ListHostedZonesByName` on `*`. | the B1 run |

**Boundary size:** cut from 6230 to 5918 characters for dev and 6084 for the staging worst case, against a 6144 limit. Only 60 characters of margin are left.
- Sids were shortened.
- A redundant S3 `/*` resource was removed.
- The `DenyPublicNetworking` entries for VPC peering and transit gateways were removed; neither action is in the Allow list.

## For the human

- **R9, Route 53 (not yet decided).** The cleanup role's `DeleteHostedZone` cannot be scoped by name, tag or Region, so it reaches every hosted zone in the account.
- **R6, trust-policy reach.** D-05 item 6 says to report it if it goes beyond `scholarchain-dev-*`, and it does. A role minted by the apply role, carrying the boundary, can reach:
  1. **EC2:** Terminate, the security group, network interface and launch template actions, and Create/DeleteTags on every instance or resource in us-east-1. RunInstances and CreateFleet have no IAM count bound.
  2. **Neptune data:** `neptune-db` Read, Write and Loader on every cluster in the account in us-east-1. This is not name-scoped.
  3. **Bedrock:** InvokeModel on every foundation model and inference profile, so this is a cost reach.
  4. application-autoscaling policies and targets on any resource in the Region.
  5. `logs:PutResourcePolicy`, `logs:*LogDelivery` and DescribeLogGroups in the Region.
  6. `ssm:GetParameter*` on any parameter. SecureString values still need KMS on a dev-tagged key.
  7. EventBridge `StepFunctionsGetEvents*` rules, account-wide.
  8. Alarms named `*_EMR_Auto_Scaling`, in any Region.
  9. `scholarchain-dev-*` names in other Regions, because of `*` in the Region and account parts of some ARNs.
  10. Any KMS key tagged `Environment=dev`.
  11. RunJobFlow on clusters tagged for dev.

  It **cannot** reach IAM, the state bucket, the tf-* roles, public networking, secret values other than dev api-auth, or resources with staging names. The agent suggests narrowing items 1 to 3 (Neptune by cluster ID or tag, Bedrock by model list), and did not change them.
- **README security section, R1 to R9:**
  - R1: the two plaintext paths.
  - R2: staging is never applied (the operating rule).
  - R3: tag mutation.
  - R4: the apply role is operated only by the human, in the foreground; there is no IAM count bound.
  - R5: the Region-only EC2 actions.
  - R6: trust-policy reach.
  - R7: CreateSecret with a value.
  - R8: the policy sizes (the boundary was measured; two parts are only estimated).
  - R9: Route 53.

## Open (verify at the first apply or the destroy rehearsal; all fail closed)

- Whether `ec2:CreateAction` and `aws:RequestTag` are evaluated as assumed.
- Whether the KMS alias actions honour `aws:ResourceTag` on the key.
- Whether Cloud Map create-time tagging works this way.
- Whether `route53:ChangeResourceRecordSets` is needed. It was not added.
- Still open from the backlog: Q-a, Q-c, Q-d, Q-e, Q-g, and m-a, m-b, n-a.
- No cleanup Deny on the state-bucket key, because its ARN is unknown to the code.
- The tf-* roles carry no boundary.
- `scripts/plan.sh` must measure the real policy sizes before any apply.
