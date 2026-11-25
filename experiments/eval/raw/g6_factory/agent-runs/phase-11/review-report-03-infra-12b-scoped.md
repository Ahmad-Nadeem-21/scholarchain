# Review report 03: code-reviewer, 12b scoped check (D-05 item 7)

The orchestrator archived this from the reviewer's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **Verdict:** **REQUEST_CHANGES.** 0 critical, 1 major (security, text only), 3 minor.
- **Code:** matches D-05 for B1, B2 and B3, with **no regressions**. The scanner results are taken from `repair-10`, not re-run.

| Item | Status |
|---|---|
| B1 | **Code as decided.** EC2 tags only at create time, or on resources already tagged for this environment, Region-bound. Aliases need both the old and the new target key tagged for this environment. KMS `TagResource` works only on keys with no Environment tag, so a key tagged for staging cannot be re-tagged to dev. No unconditioned tag write on `*` is left on a tag-trusted service. The remaining tag paths are all in README R3, which D-05 item 3 accepted. |
| B2 | **Closed.** The `NoResourceLevelSupport` and `EmrLaunch` statements are Region-bound, and the test pins "every Allow on `*` is Region-bound". `api-auth-??????` matches exactly the module's secret name. |
| B3 | R1 is accurate. The CKV_AWS_351 skip cites D-05, at-rest encryption is on, and the 5-instance ceiling and idle auto-termination are present. |
| Regressions | None: the S3 reach is unchanged; no Allow matches peering or transit gateway; the tflint edits are consistent; `/metrics` and M4 are unchanged; the Route 53 grants are the Cloud Map set, with no record writes. |

## Findings

- **F1 (major, security, text only).** `infra/terraform/README.md:140`, R3: "the state bucket key should carry no Environment=dev tag".
  - **Wrong direction.** The code (`bootstrap/main.tf:887-907`) lets the apply role tag any key that has no Environment tag. An untagged customer-managed state key could therefore be tagged `Environment=dev` by apply and scheduled for deletion by cleanup (`:1371-1377`). All Terraform state would be lost.
  - **Fix:** the state key, and any other customer-managed key, carries an Environment tag that is not an approved environment (for example `Environment=shared`). Optional: a state-key ARN input plus an explicit cleanup Deny. That is an IAM change and needs the human.
  - **Owner:** infra-engineer.
- **F2 (minor).** README R6 omits:
  - the `*_EMR_Auto_Scaling` alarms in any Region;
  - `ssmmessages:*` and `ec2messages:*`;
  - `scholarchain-<env>-*` names in other Regions and accounts.
- **F3 (minor).** README R9 claims a bound that R2 does not state ("the account has no other hosted zone"), and omits that the apply role's `CreateHostedZone` on `*` allows public or private zones on any VPC in the account. Those zones could be empty shadow zones; no record writes are granted.
- **F4 (minor).** Two tests would pass with the behaviour broken. The Cloud Map tag test accepts either tag variable, so it would pass with the Null condition dropped. The KMS test only checks that `key/*` is present, so it would pass with `*` added.

## Severity assessment of the pending human decisions

- **R9 (DeleteHostedZone on any zone): minor.** Route 53 deletes only empty zones, the cleanup role cannot delete records, and it needs MFA. Recommended: accept, with the F3 text fix and a hosted-zone inventory before cleanup.
- **R6 (trust-policy reach): depends on what the account holds.**
  - If the account is **dedicated** to ScholarChain: **moderate**, mainly cost (Bedrock on every model, RunInstances and CreateFleet with no IAM count bound).
  - If any **other workload** is in the account: **major**, because all EC2 in us-east-1 and all Neptune clusters are reachable.
  - Recommended: the human confirms the account is dedicated.

## Unverified (all fail closed)

- Q1: whether KMS accepts the `key/*` resource for TagResource during CreateKey.
- Q2: whether Cloud Map evaluates TagResource at create time as assumed.
- Q3: whether the caller needs `route53:ChangeResourceRecordSets`.
- Q4: a test bucket name of 64 characters, over S3's 63-character limit. This only makes the size check more conservative.

After F1 is fixed, re-reading README R3, R6 and R9 is enough. No further code re-review is needed.
