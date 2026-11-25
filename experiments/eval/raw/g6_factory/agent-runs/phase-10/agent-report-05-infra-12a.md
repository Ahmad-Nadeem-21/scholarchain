# Agent report 05: infra-engineer, Phase 12a (availability check and Terraform, fmt and validate only)

The orchestrator archived this from the agent's final report on 2026-11-01. It is a summary, not a verbatim copy.

- **STATUS:** the agent reported COMPLETE for the dispatch gate, with a BLOCKED-ON human item (the secrets module write was denied). Nothing was planned or applied, and nothing touched an AWS account.

## Step 1: availability in us-east-1

| Item | Result |
|---|---|
| S3 Vectors offered in us-east-1 | **UNVERIFIED.** The Region table was truncated by the doc tool. Nothing found says it is unavailable. The human confirms it on https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-regions-quotas.html |
| S3 Vectors limits | Dimension 1-4096, cosine supported, SSE-KMS supported. The key policy must allow `indexing.s3vectors.amazonaws.com`. A filter or `returnMetadata` needs `GetVectors` (otherwise 403). A PrivateLink endpoint exists. |
| Neptune Serverless | Available. Engine 1.2.0.1 or later; NCU min 1.0, max 2.5-128. IAM auth works, `ReadDataViaQuery` and the loader actions exist, and the openCypher bulk loader exists. Whether engine 1.4.5.1 can be created in us-east-1 is UNVERIFIED. |
| `amazon.titan-embed-text-v2:0` | In-Region in us-east-1, at 1024 dimensions (the default). **Invoke API only, not Converse.** No geo profile. |
| `us.anthropic.claude-haiku-5-5` | Exists. In us-east-1 it is reachable through Geo or Global profiles only, and it routes to us-east-1, us-east-2 and us-west-2. A Marketplace subscription is required. A note about a "Bedrock default project" requirement is UNVERIFIED; the Phase 9 spike tests it. |
| Provider | `terraform init` installed hashicorp/aws **6.71.0**. Its schema has `aws_s3vectors_vector_bucket`, `aws_s3vectors_index`, `aws_neptune_cluster` with `serverless_v2_scaling_configuration`, and `aws_budgets_budget`. The minimum version that has the S3 Vectors resources is UNVERIFIED, because the terraform MCP was not connected. 6.71.0 has no argument for the index mode. |

## Step 2: Terraform

- **Layout:** `infra/terraform/` holds `README.md`, `environments/{dev,staging}` (`versions`, a commented backend, `main`, `variables`, `outputs`, `tfvars`, `.terraform.lock.hcl`) and 13 modules: stack, foundation, kms, network, data_lake, dynamodb, s3_vectors, neptune, messaging, ecr, observability, iam and ecs.
- **Commands:** terraform v1.15.8.
  - `fmt -check -recursive`: EXIT 0.
  - `init -backend=false` and `validate` in dev and staging: "Success! The configuration is valid."
  - tflint, checkov and tfsec are not installed, so no scanner ran.
  - One loop was refused by the guard (`opaque-command-head`) and was not retried.
- **Choices:**
  - us-east-1 only and the `bounded` scope only.
  - No IGW, NAT, public subnet, load balancer or public ingress (deferred to 12b, behind a security gate). All traffic goes through VPC endpoints: 2 gateway endpoints and 9 interface endpoints, each in 2 AZs.
  - Task desired counts start at 0. Neptune max is 4 NCU (ceiling 16); task maxima are 2 (ceiling 4).
  - `SCHOLARCHAIN_EMBEDDING_MODEL_VERSION` defaults to "v2", which is the agent's choice.
- **IAM:** implemented per contract section 7. The `api` role has read-only `neptune-db:ReadDataViaQuery`, the S3 Vectors read actions including `GetVectors`, Bedrock calls on the Haiku profile plus the three routed foundation-model ARNs (with the profile condition) and on Titan, and prefix-scoped S3 access. No role has a Delete action. The deploy role is optional and has no IAM writes.

## Departures from the contract (each needs the human's approval)

1. The API auth secret container is not created by Terraform. Its ARN is a required input, because the write to `modules/secrets/` was denied by a Read deny rule.
2. `SCHOLARCHAIN_NEPTUNE_READER_ROLE_ARN` is the api task role, and the writer role ARN is the graph-loader role.
3. Scope-marker access is on `scholarchain-target/env=<env>/*`. The graph loader has it on the artifact bucket only.
4. The EMR roles (7.4) and the Terraform apply identity (7.5) are deferred to 12b or to the human.
5. Dev has `deletion_protection=false` and staging has `true`. `prevent_destroy` is set on the KMS key, the 3 buckets, the 4 durable tables, the vector bucket, the 5 indexes and ECR. So a destroy of the whole environment is refused by design, and session teardown has to target `module.ecs`, `module.neptune` and `module.network`.
6. The budget is account-level and MONTHLY (USD 50), created by the dev root only. No cost-allocation tag filter is set, because tag activation is a human step.
7. Titan is In-Region only, with no profile.

## Risks and open items

- The standing cost of the interface endpoints (9 × 2 AZs) and Neptune's minimum 1 NCU.
- The single image has no role selector yet (`api_command` and `worker_command` are null). The app track must add one.
- The vector loader may need `s3:GetObject` on curated objects for hash checks, which is a gap in the contract.
- Titan supports Invoke only. Check that the storage embedding client uses InvokeModel.
- No security scan has run.

## Deferred to 12b

EMR, Step Functions, EventBridge, OpenSearch (off), loader task definitions, ALB or API Gateway with auth, dashboards, alarms and SNS, S3 access logging, endpoint policies, Glue, `scripts/*`, and the apply role.
