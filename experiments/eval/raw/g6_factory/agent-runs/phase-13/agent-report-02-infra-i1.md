# Agent report 02: infra-engineer, 13-I1 (Terraform for D-02 and D-03)

Archived by the orchestrator from the agent's final report (2026-11-05). Condensed. No AWS call, no plan, no apply, no sbt; only `infra/terraform/**` changed (orchestrator `git status` check).

**STATUS:** COMPLETE on the authoring and mock-provider gates. Code review (IAM, escalation rule 3) and the human's plan sign-off are pending.

## Results
| Check | Result |
|---|---|
| `terraform fmt -check -recursive` | exit 0 |
| validate (bootstrap, dev, staging) | valid |
| `terraform test` | bootstrap 28/0, dev 58/0, staging 5/0 |
| tflint (absolute `--config` path; the relative one fails after `--chdir`) | exit 0 |
| checkov | 909 passed, **0 failed**, 121 skipped (new skips: the KMS key-policy `Resource *` trio and state-bucket CKV_AWS_18, CKV2_AWS_62, CKV_AWS_144, each with a reason) |
| `terraform plan` | not run (forbidden) |

## Changes by item
- **Models (1, 2):**
  - Synthesis is on `us.amazon.nova-2-lite-v1:0`, routing to us-east-1, us-east-2 and us-west-2.
  - Foundation-model grants on `amazon.nova-2-lite-v1:0` in those three Regions, conditioned on `bedrock:InferenceProfileArn`.
  - The model card URL was verified 2026-11-05.
  - `stack.synthesis_model_id` now feeds both the environment variable and the IAM grant.
  - EMR adjudication is swapped the same way (still behind `allow_adjudication_bedrock`).
  - Haiku switch-back is variables only.
- **Trust (3, 4):**
  - All four roles (tf-apply, tf-plan, ops-read, tf-cleanup) trust the account root with `ArnEquals aws:PrincipalArn` = `.../aws-reserved/sso.amazonaws.com/<sso_role_name>`. No wildcard and no MFA condition.
  - New required variable `sso_role_name` (validated). Removed: `cleanup_trusted_principal_arns` and `sso_permission_set_name`. Closes review-4 m2.
- **DLQ (5):**
  - Worker environment gets `SCHOLARCHAIN_EMBEDDING_DLQ_URL`.
  - Worker role gets `sqs:GetQueueAttributes` on the DLQ ARN only (pinned).
- **Budget (6):** no import. Note: a pre-existing budget with the same name would make the bootstrap apply fail.
- **State keys (7):**
  - Exact-key grants on `<env>/terraform.tfstate` and `.tflock`; ops-read gets Get on the state only.
  - `ListBucket` is limited to prefixes `env:/*` and `<env>/*`. The `env:/*` prefix is for workspace listing at init and is unverified live.
  - Closes review-4 m3.
- **State backend (8):**
  - Per environment (a deviation from one shared pair; reason: separate bootstrap states, and KMS refuses a policy naming a role that does not exist yet): bucket plus own KMS key and alias, 9 resources.
  - The bucket has `prevent_destroy`, versioning, all four public-access blocks, SSE-KMS, a deny on non-TLS and TLS below 1.2, and no expiry rule.
  - The key has rotation, `prevent_destroy` and `Environment=shared`. Its grants: Decrypt and GenerateDataKey for tf-apply, tf-cleanup and tf-plan through S3 only; Decrypt for ops-read; DescribeKey for all four.
  - New cleanup Denies on the bootstrap state prefix and on shared-tagged keys and their alias.
  - The bucket name may not start with `scholarchain-<env>-`.
  - Bootstrap state migration template: `bootstrap/backend.tf.after-first-apply`, key `bootstrap/<env>/terraform.tfstate`.
  - The dev and staging backends are now live partial `backend "s3" {}` blocks, filled through `TF_CLI_ARGS_init="-backend-config=..."`. The scripts need no change.
- **EMR (9):** defaults are 5 instances and 20 vCPUs; the cap of 5 and 64 is unchanged; the 4/16 fallback is pinned.
- **Smoke token (10):**
  - `modules/smoke_token` creates `scholarchain/dev/smoke-token`: dev only, no value, recovery window 0, ARN and name outputs.
  - No role reads it. Session teardown keeps it; full cleanup deletes it.
- **README (11):** updated.

## Expected bootstrap plan (counted from code, not measured)
dev 43 add, 0 change, 0 destroy (boundary 1, apply 9, cleanup 11, plan 7, ops-read 5, budget 1, state backend 9). The dev stack plan is not measured.

## Hand-offs
- **13-I2:**
  - optional `SCHOLARCHAIN_BACKEND_CONFIG` (keep the fixture-grepped init string);
  - the MFA wording in `cleanup.sh` (26, 30, 98, 235, 248, 524) and `cleanup-inventory.md`;
  - the smoke-token outputs in the smoke test;
  - the pipeline script and fixtures still assume 4 instances and 16 vCPUs;
  - check that nothing assumes the removed variables.
- **Contract v3:** the Nova text, the DLQ env var and IAM, `tf:smoke_token_secret_arn`, the cleanup trust, the state backend, the EMR defaults. The `Contract = integration-contract-v1` tag is still in Terraform.
