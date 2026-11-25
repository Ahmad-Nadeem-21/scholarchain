# Agent report 03: infra-engineer, 12b (Terraform completion and scans)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** BLOCKED-ON human for tflint only (its install was refused by the guard). Everything else was reported COMPLETE.
- **Not done:** no plan, apply or destroy; no AWS call; no credentials; no sbt; nothing staged or committed. No secret value appears in source.

## Files (all under `infra/terraform/`)

- **New:**
  - `.tflint.hcl`;
  - the `bootstrap/` root (apply and cleanup identities, with their own state);
  - modules `api_auth`, `access_logs`, `alb`, `demo_access`, `emr` (with `files/bootstrap.sh`), `pipeline` and `monitoring`;
  - `terraform test` files `alb_routing.tftest.hcl` and `stateful_tier.tftest.hcl` in both `environments/dev/tests/` and `environments/staging/tests/`.
- **Modified:**
  - `README.md`;
  - modules `stack`, `kms`, `data_lake`, `dynamodb`, `s3_vectors`, `ecr`, `network` (rewritten), `iam`, `ecs`, `observability` and `neptune`;
  - both environment roots;
  - checkov skip comments in most modules.

## Gates

| Check | Result |
|---|---|
| `fmt -check -recursive` | exit 0 |
| `init -backend=false` and `validate` (dev, staging, bootstrap) | valid |
| `terraform test`, mock providers | dev 20/0, staging 2/0 |
| checkov 3.4.3 | 880 passed, 0 failed, 116 skipped. The first run had 72 failures. |
| tflint | **NOT RUN.** The install was refused by the guard. |
| Mutation check | Changing the listener default from 404 to 200 failed the dev test. The change was then restored. |

## Main choices

- **prevent_destroy:** protected and unprotected variants of each stateful resource, selected by `protect_stateful`, with no `moved` blocks. Dev is false. Staging is true and also has deletion protection on Neptune, DynamoDB and the ALB. The human's fallback is still available on request.
- **ALB:**
  - internal only;
  - the default action is a fixed 404;
  - a priority-1 fixed 404 for `*metrics*`, `*..*` and `*%2e*`;
  - forwards only `/v1/*`, `/healthz` and `/readyz`;
  - a variable validation rejects any forward pattern that could match `/metrics`;
  - all of this is pinned by `alb_routing.tftest.hcl`.
- **api_auth:** creates the secret container with no value. Departure 1 is closed: the required ARN input is removed.
- **IAM:**
  - the vector loader gets `s3:GetObject` on curated summaries;
  - Titan is InvokeModel only;
  - new roles: the EMR service role, the EMR instance profile, the Step Functions role, the demo host (SSM core only), the bootstrap apply role, and the cleanup role (the only delete identity, MFA required).
- **Endpoints:** 10 in dev in one AZ, or 13 with demo access.

## Cost (list prices from the agent's knowledge, not checked against a live source)

| Stack | Estimated USD/h |
|---|---|
| Session stack, no EMR | about 0.37 (endpoints 0.13, Neptune 0.16, ALB 0.03, ECS 0.04, demo host and alarms about 0.01) |
| Plus EMR, default size (2 × m5.xlarge) | about 0.85 |
| Plus EMR, ceiling (5 instances) | about 1.57 |
| Idle, after full teardown | 0 |

Session teardown must also cover `alb`, `demo_access`, `pipeline` and `monitoring`, beyond the three modules D-02 names. In dev:
- the data buckets have `force_destroy = false`, so 12c cleanup must empty them in a confirmed step;
- ECR has `force_delete`;
- the secret's recovery window is 0.

## New departures 8 to 19 (for the human)

8. The EMR code prefix is `emr-code/env=<env>/scope=<scope>/` in the artifact bucket.
9. The ALB listener uses plain HTTP on port 80 inside the VPC unless an ACM certificate ARN is supplied. The bearer key crosses the last hop unencrypted.
10. The apply and cleanup roles live in a separate `bootstrap/` root.
11. Endpoint policies are limited to this account. The S3 gateway endpoint gives read access to named AWS-owned buckets. An EMR interface endpoint is added.
12. In dev: ECR `force_delete`, access-log bucket `force_destroy`, and a secret recovery window of 0.
13. Neptune backup retention is 7 days, with a unique final-snapshot name.
14. The client security group reaches the api task port directly, for the `/metrics` scrape.
15. Loader containers get the writer endpoint and the writer role ARN.
16. The Bedrock throttle alarms use a `ModelId` dimension that is not verified.
17. EMR is pinned to `emr-7.10.0`.
18. An explicit priority-1 deny rule is added in addition to the default 404.
19. An encrypted SNS alarm topic, with a KMS policy statement for CloudWatch. E-mail addresses are supplied outside source.

## Risks and items flagged by the agent

- **Not planned.** Provider-side validation is untested: the ASL `.sync` shapes, the EMR managed-policy tags, endpoint-policy effects on image pulls, and IAM denials.
- **Apply role.** It can create `scholarchain-<env>-*` roles with inline policies, and there is no permissions boundary. This is an escalation path.
- **EMR without NAT.** It may need more endpoints or S3 allow-list entries.
- **checkov install side effect.** `python -m pip install --user checkov` downgraded `packaging` to 23.2, `botocore` to 1.35.99 and `networkx` to 2.6.3 in the Anaconda user site. pip reported conflicts with `build`, `aiobotocore` and `scikit-image`.
- **`.gitignore`.** The `.terraform/` directories must be in the root `.gitignore` (build-engineer). Only the lock files are to be committed.
- **App track.** The image has no role selector, so it needs entry points for the api, the worker and the 3 loaders (build-engineer and service-engineer).

## Guard refusals (none retried as a variant)

| Command | Rule |
|---|---|
| tflint install chain (`mkdir && curl && cd && unzip`) | `unknown-cwd-target` |
| python edit whose comment named the ownership doc | `constitutional-file-write` |
| heredoc containing `each.key` | `secret-read` |
| `printf >> $e/...` loop | `opaque-redirect-target` |
| `terraform -chdir=$d` loop | `unverifiable-arguments` |

The edits were redone with the Edit and Write tools, or with literal commands.

## Human actions requested

1. Install tflint v0.65.0, then run `tflint --recursive` from `infra/terraform`.
2. Approve or amend departures 8 to 19.
3. Create the state bucket, run `bootstrap/` for each environment, and set `deploy_trusted_principal_arns`.
4. Set the secret value after the first apply.
5. The open 12a items: S3 Vectors availability, Bedrock access, and cost-allocation tags.
