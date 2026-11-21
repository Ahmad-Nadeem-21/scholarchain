# Terraform apply and cleanup identities (integration contract 7.5; phase-11 D-02, D-04; 12b scope).
#
# This is a SEPARATE root with its own state, applied once per environment by the human before the
# first stack apply, and never destroyed by a stack cleanup (the identity that performs a cleanup
# must outlive it). It creates, per environment:
#
#   scholarchain-<env>-stack-boundary  customer-managed PERMISSIONS BOUNDARY policy. Every IAM role
#                                  the stack creates carries it (var.permissions_boundary_arn in
#                                  the environment roots). It allows what the stack roles
#                                  legitimately need and nothing that would void the apply role's
#                                  Denies (no iam writes, no public networking, no secret value
#                                  access except the api role's GetSecretValue on the api auth
#                                  secret, no state bucket, no store deletion).
#   scholarchain-<env>-tf-apply    create and update the stack. NO delete action on any stateful
#                                  store (bucket, table, vector bucket or index, Neptune, ECR, KMS
#                                  key, secret). NO secret value read or write. IAM writes only on
#                                  roles and instance profiles named scholarchain-<env>-*, and a
#                                  role can be created or changed ONLY with the boundary above
#                                  (iam:PermissionsBoundary condition); the boundary cannot be
#                                  removed, replaced or edited through this role. Attachable
#                                  managed policies are pinned by an allow-list and the two tf-*
#                                  roles themselves are protected by an explicit Deny. An explicit
#                                  Deny blocks internet gateways, NAT gateways and Elastic IPs.
#                                  Trust (phase-13 D-02 item 4): only the human's exact IAM Identity
#                                  Center administrator role (account principal plus an ArnEquals
#                                  aws:PrincipalArn condition on var.sso_role_name; no wildcard),
#                                  no MFA condition.
#   scholarchain-<env>-tf-plan     read plus plan permissions only (D-03 item 5); same trust.
#   scholarchain-<env>-ops-read    describe, get and list only, for deploy.sh verify and cleanup.sh
#                                  inventory (D-03 item 5); same trust.
#   scholarchain-<env>-tf-cleanup  the only identity with delete actions. Every delete is scoped to
#                                  this environment: by the aws:ResourceTag/Environment tag where
#                                  the service evaluates it, else by scholarchain-<env>-* name ARNs
#                                  (table in the 12b-R1 report). Same SSO-only trust as the other
#                                  roles (phase-13 D-02 item 3: no MFA condition, no listed
#                                  principals). scripts/cleanup.sh uses it only after the resource
#                                  inventory and the human's explicit confirmation.
#
# The roles reach only the EXACT state object of this environment (<env>/terraform.tfstate) and, where
# they write the lock, its <key>.tflock object (phase-13 D-02 item 13; review-4 m3). The state
# bucket and its customer-managed KMS key are created by this bootstrap (state_backend.tf) and can
# never be destroyed by the stack cleanup role. The policies are customer-managed policies split by
# concern to stay below the 6144-character policy limit; tests/boundary.tftest.hcl measures the
# boundary.
#
# The two tf-* roles themselves do not carry the boundary: they are created by the human, outside
# the stack, and the boundary is what constrains the roles THEY create.

locals {
  required_tags = {
    Project     = "scholarchain"
    Environment = var.environment
    RunScope    = "bounded"
    Owner       = var.owner
    ManagedBy   = "terraform"
    Contract    = "integration-contract-v4"
  }
}

provider "aws" {
  region = var.region

  allowed_account_ids = var.allowed_account_id == null ? null : [var.allowed_account_id]

  default_tags {
    tags = local.required_tags
  }
}

data "aws_caller_identity" "current" {
  # Review-1 m4: the SSO trust names the account root of sso_account_id. It must be the account this
  # bootstrap runs in, or the roles would trust a principal of a foreign account.
  lifecycle {
    postcondition {
      condition     = var.sso_account_id == self.account_id
      error_message = "sso_account_id must equal the account this bootstrap runs in: the four Terraform identities trust the SSO role of the bootstrap account only."
    }
  }
}
data "aws_partition" "current" {}

locals {
  account_id = data.aws_caller_identity.current.account_id
  partition  = data.aws_partition.current.partition
  env        = var.environment
  prefix     = "scholarchain-${var.environment}"

  # The project budget (account level, one for the whole project) is created HERE, by the dev
  # bootstrap (phase-12 D-02 item 4), so that a full dev stack cleanup never removes it. The
  # human applies bootstrap with their own administrator identity, so neither the apply nor the
  # cleanup role holds any budgets: action.
  creates_budget = var.create_budget == null ? var.environment == "dev" : var.create_budget

  # ARN builders.
  arn_s3_buckets = "arn:${local.partition}:s3:::${local.prefix}-*"
  arn_role       = "arn:${local.partition}:iam::${local.account_id}:role/${local.prefix}-*"
  arn_profile    = "arn:${local.partition}:iam::${local.account_id}:instance-profile/${local.prefix}-*"
  arn_boundary   = "arn:${local.partition}:iam::${local.account_id}:policy/${local.prefix}-stack-boundary"
  # The Terraform identities: tf-apply, tf-cleanup and (phase-12 D-03 item 5) tf-plan. One
  # pattern so that a later identity of the same family is protected too. The read-only
  # operations role is ops-read (not matched; it is protected by the same deny, see below).
  arn_tf_roles = [
    "arn:${local.partition}:iam::${local.account_id}:role/${local.prefix}-tf-*",
    "arn:${local.partition}:iam::${local.account_id}:role/${local.prefix}-ops-read",
  ]
  arn_table  = "arn:${local.partition}:dynamodb:${var.region}:${local.account_id}:table/${local.prefix}-*"
  arn_queue  = "arn:${local.partition}:sqs:${var.region}:${local.account_id}:${local.prefix}-*"
  arn_repo   = "arn:${local.partition}:ecr:${var.region}:${local.account_id}:repository/${local.prefix}-*"
  arn_topic  = "arn:${local.partition}:sns:${var.region}:${local.account_id}:${local.prefix}-*"
  arn_sm     = "arn:${local.partition}:states:${var.region}:${local.account_id}:stateMachine:${local.prefix}-*"
  arn_secret = "arn:${local.partition}:secretsmanager:${var.region}:${local.account_id}:secret:scholarchain/${local.env}/*"
  # The api auth secret is named scholarchain/<env>/api-auth (modules/api_auth); Secrets Manager
  # appends "-" and six random characters to the name in the ARN (phase-11 D-05 B2).
  arn_secret_api = "arn:${local.partition}:secretsmanager:${var.region}:${local.account_id}:secret:scholarchain/${local.env}/api-auth-??????"
  # EC2 and Cloud Map resource ARNs carry IDs, not names: they are scoped by account and Region
  # here and by the Environment tag in the conditions (phase-11 D-05 B1).
  arn_ec2_any       = "arn:${local.partition}:ec2:${var.region}:${local.account_id}:*/*"
  arn_sd_any        = "arn:${local.partition}:servicediscovery:${var.region}:${local.account_id}:*/*"
  arn_sd_service    = "arn:${local.partition}:servicediscovery:${var.region}:${local.account_id}:service/*"
  arn_route53_zones = "arn:${local.partition}:route53:::hostedzone/*"
  arn_vector        = "arn:${local.partition}:s3vectors:${var.region}:${local.account_id}:bucket/${local.prefix}-*"
  arn_key           = "arn:${local.partition}:kms:${var.region}:${local.account_id}:key/*"
  arn_alias         = "arn:${local.partition}:kms:${var.region}:${local.account_id}:alias/scholarchain-${local.env}"
  arn_state_bucket  = "arn:${local.partition}:s3:::${var.state_bucket_name}"
  # The EXACT state object of this environment and its native S3 lock object (phase-13 D-02 item
  # 13, review-4 m3): no prefix wildcard. The S3 backend writes <key>.tflock when use_lockfile is on.
  state_key      = "${local.env}/terraform.tfstate"
  arn_state_key  = "arn:${local.partition}:s3:::${var.state_bucket_name}/${local.state_key}"
  arn_state_lock = "arn:${local.partition}:s3:::${var.state_bucket_name}/${local.state_key}.tflock"
  arn_state_boot = "arn:${local.partition}:s3:::${var.state_bucket_name}/bootstrap/*"
  # Terraform's S3 backend lists workspaces under env:/ on init; the list never reaches an object.
  state_list_prefix = ["env:/*", "${local.env}/*"]
  arn_ami           = "arn:${local.partition}:ssm:${var.region}::parameter/aws/service/ami-amazon-linux-latest/*"

  # Name-scoped ARNs for services whose actions cannot be scoped by tag (or whose tag support is
  # not documented). Every stack resource name starts with scholarchain-<env>-.
  arn_rds_cluster     = "arn:${local.partition}:rds:${var.region}:${local.account_id}:cluster:${local.prefix}-*"
  arn_rds_db          = "arn:${local.partition}:rds:${var.region}:${local.account_id}:db:${local.prefix}-*"
  arn_rds_subgrp      = "arn:${local.partition}:rds:${var.region}:${local.account_id}:subgrp:${local.prefix}-*"
  arn_rds_cluster_pg  = "arn:${local.partition}:rds:${var.region}:${local.account_id}:cluster-pg:${local.prefix}-*"
  arn_rds_cluster_snp = "arn:${local.partition}:rds:${var.region}:${local.account_id}:cluster-snapshot:${local.prefix}-*"
  arn_rds_default_pg  = "arn:${local.partition}:rds:${var.region}:${local.account_id}:pg:default.neptune*"
  arn_elb = [
    "arn:${local.partition}:elasticloadbalancing:${var.region}:${local.account_id}:loadbalancer/app/${local.prefix}-*/*",
    "arn:${local.partition}:elasticloadbalancing:${var.region}:${local.account_id}:targetgroup/${local.prefix}-*/*",
    "arn:${local.partition}:elasticloadbalancing:${var.region}:${local.account_id}:listener/app/${local.prefix}-*/*/*",
    "arn:${local.partition}:elasticloadbalancing:${var.region}:${local.account_id}:listener-rule/app/${local.prefix}-*/*/*/*",
  ]
  arn_ecs_cluster   = "arn:${local.partition}:ecs:${var.region}:${local.account_id}:cluster/${local.prefix}-*"
  arn_ecs_service   = "arn:${local.partition}:ecs:${var.region}:${local.account_id}:service/${local.prefix}-*/*"
  arn_ecs_task      = "arn:${local.partition}:ecs:${var.region}:${local.account_id}:task/${local.prefix}-*/*"
  arn_ecs_taskdef   = "arn:${local.partition}:ecs:${var.region}:${local.account_id}:task-definition/${local.prefix}-*:*"
  arn_emr_clusters  = "arn:${local.partition}:elasticmapreduce:${var.region}:${local.account_id}:cluster/*"
  arn_log_groups    = ["arn:${local.partition}:logs:${var.region}:${local.account_id}:log-group:/scholarchain/${local.env}/*", "arn:${local.partition}:logs:${var.region}:${local.account_id}:log-group:/aws/vendedlogs/states/${local.prefix}-*"]
  arn_log_group_all = [for a in local.arn_log_groups : "${a}:*"]
  # ECS Container Insights performance log group of this environment's clusters (Phase 15 D-03).
  arn_insights_log_groups = [
    "arn:${local.partition}:logs:${var.region}:${local.account_id}:log-group:/aws/ecs/containerinsights/${local.prefix}-*",
    "arn:${local.partition}:logs:${var.region}:${local.account_id}:log-group:/aws/ecs/containerinsights/${local.prefix}-*:*",
  ]
  arn_alarms     = ["arn:${local.partition}:cloudwatch:${var.region}:${local.account_id}:alarm:${local.prefix}-*", "arn:${local.partition}:cloudwatch:${var.region}:${local.account_id}:alarm:TargetTracking-service/${local.prefix}-*"]
  arn_dashboards = "arn:${local.partition}:cloudwatch::${local.account_id}:dashboard/${local.prefix}-*"

  # Job output prefixes (phase-11 D-04 M4): the only places the stack roles may delete objects.
  job_output_object_arns = [
    "arn:${local.partition}:s3:::${local.prefix}-*/curated/env=${local.env}/*",
    "arn:${local.partition}:s3:::${local.prefix}-*/graph/env=${local.env}/scope=*/*",
    "arn:${local.partition}:s3:::${local.prefix}-*/logs/env=${local.env}/scope=*/*",
  ]

  cond_region = { StringEquals = { "aws:RequestedRegion" = var.region } }
  cond_region_and_tag = {
    StringEquals = {
      "aws:RequestedRegion"         = var.region
      "aws:ResourceTag/Environment" = local.env
    }
  }
  cond_tag = { StringEquals = { "aws:ResourceTag/Environment" = local.env } }

  region_condition = {
    test     = "StringEquals"
    variable = "aws:RequestedRegion"
    values   = [var.region]
  }
}

# ---------------------------------------------------------------------------------------------
# The project budget (phase-12 D-02 item 4; Phase 15 D-01 M6). USD 23.70 per month on gross usage,
# ACTUAL alerts at 50, 80 and 100 percent and a FORECASTED alert at 100 percent. It lives
# in the bootstrap state, which a stack cleanup never touches, so a full dev teardown cannot
# remove it. Only the dev bootstrap creates it (var.create_budget null means dev only), so there
# is exactly one in the account. The apply and cleanup roles have no budgets: action; the human
# applies bootstrap with their own administrator identity, which holds budgets:* itself, so no role
# of this file needs a budgets action for the budget to be created or changed.
# ---------------------------------------------------------------------------------------------

module "foundation" {
  source = "../modules/foundation"

  create_budget       = local.creates_budget
  budget_alert_emails = var.budget_alert_emails
}

# ---------------------------------------------------------------------------------------------
# Trust policies.
# ---------------------------------------------------------------------------------------------

# The apply, plan, ops-read AND cleanup roles trust ONLY the human's exact IAM Identity Center
# administrator role (local.sso_trust_policy, phase-13 D-02 items 3 and 4). No MFA condition:
# Identity Center sessions may not carry aws:MultiFactorAuthPresent and would lock the human out.
# There is no separate list of cleanup principals any more.

# ---------------------------------------------------------------------------------------------
# The permissions boundary of every role of the stack (phase-11 D-04 M1).
#
# A boundary only ever REMOVES permissions: a stack role can do what its own policy allows AND this
# policy allows. It is written as jsonencode (not a policy-document data source) so that
# tests/boundary.tftest.hcl can inspect and size the real document with mock providers.
# Every Allow below is the union of what the stack roles legitimately need (modules/iam, emr,
# pipeline, network flow logs, neptune bulk load, demo_access, and AmazonEMRServicePolicy_v2 /
# AmazonSSMManagedInstanceCore, the two AWS managed policies the apply role may attach).
# ---------------------------------------------------------------------------------------------

locals {
  boundary_statements = [
    {
      Sid    = "S3EnvBuckets"
      Effect = "Allow"
      Action = ["s3:GetObject", "s3:GetObjectTagging", "s3:PutObject", "s3:AbortMultipartUpload", "s3:ListBucket", "s3:GetBucketLocation", "s3:ListBucketMultipartUploads", "s3:ListMultipartUploadParts"]
      # scholarchain-<env>-* also matches the object ARNs (IAM "*" crosses "/"), so one resource
      # covers the buckets and their objects (keeps the boundary below the size limit).
      Resource = [local.arn_s3_buckets]
    },
    {
      Sid      = "S3DelOut"
      Effect   = "Allow"
      Action   = ["s3:DeleteObject"]
      Resource = local.job_output_object_arns
    },
    {
      Sid      = "S3Emr"
      Effect   = "Allow"
      Action   = ["s3:GetObject"]
      Resource = ["arn:${local.partition}:s3:::${var.region}.elasticmapreduce/*", "arn:${local.partition}:s3:::elasticmapreduce/*"]
    },
    {
      Sid      = "Dynamo"
      Effect   = "Allow"
      Action   = ["dynamodb:GetItem", "dynamodb:Query", "dynamodb:PutItem", "dynamodb:UpdateItem"]
      Resource = ["arn:${local.partition}:dynamodb:*:*:table/${local.prefix}-*"]
    },
    {
      Sid      = "Sqs"
      Effect   = "Allow"
      Action   = ["sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:ChangeMessageVisibility", "sqs:GetQueueAttributes", "sqs:SendMessage"]
      Resource = ["arn:${local.partition}:sqs:*:*:${local.prefix}-*"]
    },
    {
      Sid      = "Vectors"
      Effect   = "Allow"
      Action   = ["s3vectors:GetIndex", "s3vectors:QueryVectors", "s3vectors:GetVectors", "s3vectors:PutVectors", "s3vectors:ListVectors", "s3vectors:ListTagsForResource"]
      Resource = ["arn:${local.partition}:s3vectors:*:*:bucket/${local.prefix}-*/index/*"]
    },
    {
      Sid      = "Graph"
      Effect   = "Allow"
      Action   = ["neptune-db:ReadDataViaQuery", "neptune-db:WriteDataViaQuery", "neptune-db:*LoaderJob*"]
      Resource = ["arn:${local.partition}:neptune-db:${var.region}:${local.account_id}:*/*"]
    },
    {
      Sid      = "Models"
      Effect   = "Allow"
      Action   = ["bedrock:InvokeModel"]
      Resource = ["arn:${local.partition}:bedrock:*::foundation-model/*", "arn:${local.partition}:bedrock:${var.region}:${local.account_id}:inference-profile/*"]
    },
    {
      Sid       = "EnvKeys"
      Effect    = "Allow"
      Action    = ["kms:Decrypt", "kms:GenerateDataKey*", "kms:DescribeKey", "kms:ReEncrypt*", "kms:CreateGrant"]
      Resource  = [local.arn_key]
      Condition = local.cond_tag
    },
    {
      Sid      = "ApiAuth"
      Effect   = "Allow"
      Action   = ["secretsmanager:GetSecretValue"]
      Resource = [local.arn_secret_api]
    },
    {
      Sid      = "Ecr"
      Effect   = "Allow"
      Action   = ["ecr:*Layer*", "ecr:BatchGetImage", "ecr:PutImage", "ecr:DescribeImages"]
      Resource = ["arn:${local.partition}:ecr:*:*:repository/${local.prefix}-*"]
    },
    {
      Sid      = "Logs"
      Effect   = "Allow"
      Action   = ["logs:CreateLogStream", "logs:PutLogEvents", "logs:DescribeLogStreams", "logs:GetLogEvents", "logs:FilterLogEvents"]
      Resource = local.arn_log_group_all
    },
    {
      Sid      = "Ecs"
      Effect   = "Allow"
      Action   = ["ecs:RunTask", "ecs:StopTask", "ecs:DescribeTasks", "ecs:UpdateService", "ecs:DescribeServices", "ecs:DescribeClusters"]
      Resource = ["arn:${local.partition}:ecs:*:*:*/${local.prefix}-*"]
    },
    {
      Sid      = "States"
      Effect   = "Allow"
      Action   = ["states:StartExecution", "states:DescribeExecution", "states:StopExecution"]
      Resource = ["arn:${local.partition}:states:*:*:*:${local.prefix}-*"]
    },
    {
      Sid      = "SfnRules"
      Effect   = "Allow"
      Action   = ["events:PutTargets", "events:PutRule", "events:DescribeRule"]
      Resource = ["arn:${local.partition}:events:*:*:rule/StepFunctionsGetEvents*"]
    },
    {
      # RunJobFlow, and the tag-on-create calls it makes (AddTags, Put*Policy) while the cluster does not
      # carry its Environment tag yet: same request-tag and Region condition (Phase 15 D-01 item 12).
      # Merged here, not a sibling statement, to keep the boundary under 6144 characters.
      Sid       = "EmrLaunch"
      Effect    = "Allow"
      Action    = ["elasticmapreduce:RunJobFlow", "elasticmapreduce:AddTags", "elasticmapreduce:Put*Policy"]
      Resource  = ["*"]
      Condition = { StringEquals = { "aws:RequestTag/Environment" = local.env, "aws:RequestedRegion" = var.region } }
    },
    {
      Sid       = "EmrCluster"
      Effect    = "Allow"
      Action    = ["elasticmapreduce:Describe*", "elasticmapreduce:List*", "elasticmapreduce:AddJobFlowSteps", "elasticmapreduce:CancelSteps", "elasticmapreduce:TerminateJobFlows", "elasticmapreduce:AddTags", "elasticmapreduce:Put*Policy"]
      Resource  = [local.arn_emr_clusters]
      Condition = local.cond_tag
    },
    {
      Sid      = "EmrAlm"
      Effect   = "Allow"
      Action   = ["cloudwatch:PutMetricAlarm", "cloudwatch:DeleteAlarms", "cloudwatch:DescribeAlarms"]
      Resource = ["arn:${local.partition}:cloudwatch:*:*:alarm:*_EMR_Auto_Scaling"]
    },
    {
      Sid      = "Pass"
      Effect   = "Allow"
      Action   = ["iam:PassRole"]
      Resource = [local.arn_role]
      Condition = {
        StringEquals = { "iam:PassedToService" = ["ecs-tasks.amazonaws.com", "elasticmapreduce.amazonaws.com", "ec2.amazonaws.com"] }
      }
    },
    # Actions without resource-level permissions: the Step Functions log delivery, ECS task
    # definition registration, the ECR token, the EMR service role's EC2 and Application Auto
    # Scaling calls (AmazonEMRServicePolicy_v2) and the Session Manager host
    # (AmazonSSMManagedInstanceCore).
    {
      Sid    = "NoResourceLevelSupport"
      Effect = "Allow"
      Action = [
        "ecr:GetAuthorizationToken",
        "ecs:RegisterTaskDefinition", "ecs:DescribeTaskDefinition",
        "logs:*LogDelivery", "logs:ListLogDeliveries", "logs:PutResourcePolicy", "logs:DescribeResourcePolicies", "logs:DescribeLogGroups",
        "ec2:Describe*", "ec2:RunInstances", "ec2:CreateFleet", "ec2:*LaunchTemplate*", "ec2:*NetworkInterface", "ec2:*SecurityGroup*", "ec2:ModifyInstanceAttribute", "ec2:TerminateInstances", "ec2:CreateTags", "ec2:DeleteTags",
        "application-autoscaling:Describe*", "application-autoscaling:*ScalingPolicy", "application-autoscaling:*ScalableTarget",
        "resource-groups:ListGroupResources",
        "ssm:DescribeAssociation", "ssm:DescribeDocument", "ssm:GetDocument", "ssm:GetManifest", "ssm:GetParameter*", "ssm:GetDeployablePatchSnapshotForInstance", "ssm:List*Associations", "ssm:PutInventory", "ssm:PutComplianceItems", "ssm:PutConfigurePackageResult", "ssm:Update*Status", "ssm:UpdateInstanceInformation",
        "ssmmessages:*", "ec2messages:*",
      ]
      Resource = ["*"]
      # Region bound on every action here, the EC2 destructive and compute actions included
      # (phase-11 D-05 B2). All services above are regional endpoints.
      Condition = local.cond_region
    },
    {
      Sid    = "DenyPublicNetworking"
      Effect = "Deny"
      # Defence in depth only: none of these is in the Allow list above. Peering and transit
      # gateway creation are left to that allow-list (keeps the boundary below the size limit).
      Action   = ["ec2:CreateInternetGateway", "ec2:AttachInternetGateway", "ec2:CreateEgressOnlyInternetGateway", "ec2:CreateNatGateway", "ec2:AllocateAddress", "ec2:AssociateAddress"]
      Resource = ["*"]
    },
    {
      Sid      = "DenyStateBucket"
      Effect   = "Deny"
      Action   = ["s3:*"]
      Resource = ["${local.arn_state_bucket}*"] # the bucket and its objects (one ARN: keeps the boundary small)
    },
    {
      Sid      = "DenyTerraformIdentities"
      Effect   = "Deny"
      Action   = ["sts:AssumeRole", "iam:PassRole"]
      Resource = local.arn_tf_roles
    },
  ]

  boundary_policy = jsonencode({
    Version   = "2012-10-17"
    Statement = local.boundary_statements
  })
}

# ---------------------------------------------------------------------------------------------
# Shared: Terraform refresh reads and this environment's state objects.
# ---------------------------------------------------------------------------------------------

data "aws_iam_policy_document" "refresh_read" {
  #checkov:skip=CKV_AWS_356: Describe, Get and List actions used by terraform refresh do not support resource-level permissions for these services; they are read-only and limited to the approved Region
  statement {
    sid    = "DescribeInfrastructure"
    effect = "Allow"
    actions = [
      "ec2:Describe*",
      "elasticloadbalancing:Describe*",
      "ecs:Describe*",
      "ecs:List*",
      "application-autoscaling:Describe*",
      "application-autoscaling:ListTagsForResource",
      "servicediscovery:Get*",
      "servicediscovery:List*",
      "states:Describe*",
      "states:ListTagsForResource",
      "rds:Describe*",
      "rds:ListTagsForResource",
      "logs:Describe*",
      "logs:ListTagsForResource",
      "logs:ListTagsLogGroup",
      "cloudwatch:Describe*",
      "cloudwatch:GetDashboard",
      "cloudwatch:ListTagsForResource",
      "sns:GetTopicAttributes",
      "sns:GetSubscriptionAttributes",
      "sns:ListSubscriptionsByTopic",
      "sns:ListTagsForResource",
      "dynamodb:Describe*",
      "dynamodb:ListTagsOfResource",
      "sqs:GetQueueAttributes",
      "sqs:GetQueueUrl",
      "sqs:ListQueueTags",
      "ecr:Describe*",
      "ecr:GetLifecyclePolicy",
      "ecr:GetRepositoryPolicy",
      "ecr:ListImages",
      "ecr:ListTagsForResource",
      "elasticmapreduce:DescribeSecurityConfiguration",
      "elasticmapreduce:ListSecurityConfigurations",
      "elasticmapreduce:ListClusters",
      "s3vectors:GetVectorBucket",
      "s3vectors:GetVectorBucketPolicy",
      "s3vectors:GetIndex",
      "s3vectors:ListVectorBuckets",
      "s3vectors:ListIndexes",
      "s3vectors:ListTagsForResource",
    ]
    resources = ["*"]
    condition {
      test     = local.region_condition.test
      variable = local.region_condition.variable
      values   = local.region_condition.values
    }
  }

  statement {
    sid    = "ReadKeysAndSecretMetadata"
    effect = "Allow"
    actions = [
      "kms:DescribeKey",
      "kms:GetKeyPolicy",
      "kms:GetKeyRotationStatus",
      "kms:ListResourceTags",
      "kms:ListAliases",
      "secretsmanager:DescribeSecret",
      "secretsmanager:GetResourcePolicy",
      "secretsmanager:ListSecrets",
    ]
    resources = ["*"]
  }

  statement {
    sid    = "ReadBucketConfiguration"
    effect = "Allow"
    actions = [
      "s3:GetBucket*",
      "s3:GetAccelerateConfiguration",
      "s3:GetLifecycleConfiguration",
      "s3:GetEncryptionConfiguration",
      "s3:GetReplicationConfiguration",
      "s3:GetObjectLockConfiguration",
      "s3:ListBucket",
    ]
    resources = [local.arn_s3_buckets]
  }

  statement {
    sid       = "ReadIamOfThisEnvironment"
    effect    = "Allow"
    actions   = ["iam:GetRole", "iam:GetRolePolicy", "iam:ListRolePolicies", "iam:ListAttachedRolePolicies", "iam:ListInstanceProfilesForRole", "iam:GetInstanceProfile", "iam:ListInstanceProfileTags", "iam:ListRoleTags"]
    resources = [local.arn_role, local.arn_profile]
  }

  # The provider's aws_sfn_state_machine read (6.x) lists the versions (and aliases) of the machine
  # after DescribeStateMachine; both are evaluated on the stateMachine resource (phase-14 D-12: the
  # post-create read was denied states:ListStateMachineVersions). Describe* and ListTagsForResource
  # stay in DescribeInfrastructure. Read only, this environment's machines only.
  # https://docs.aws.amazon.com/service-authorization/latest/reference/list_awsstepfunctions.html
  statement {
    sid       = "ReadStateMachineVersionsOfThisEnvironment"
    effect    = "Allow"
    actions   = ["states:ListStateMachineVersions", "states:ListStateMachineAliases"]
    resources = [local.arn_sm]
  }

  statement {
    sid       = "ReadAmiParameter"
    effect    = "Allow"
    actions   = ["ssm:GetParameter"]
    resources = [local.arn_ami]
  }
}

# This environment's Terraform state object, read and write, for the apply and cleanup roles
# (these statements were part of refresh_read until phase-12 D-03 item 5 split them out so that the
# plan role can take the read part without the write part). Phase-13 D-02 item 13: the EXACT state
# key <env>/terraform.tfstate and its lock object <key>.tflock, no prefix wildcard (review-4 m3).
data "aws_iam_policy_document" "state_readwrite" {
  statement {
    sid       = "ReadWriteThisEnvironmentState"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:PutObject"]
    resources = [local.arn_state_key]
  }

  # The native S3 lock object: written and deleted by every apply (use_lockfile).
  statement {
    sid       = "StateLockfile"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"]
    resources = [local.arn_state_lock]
  }

  statement {
    sid       = "ListStateBucket"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [local.arn_state_bucket]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = local.state_list_prefix
    }
  }
}

# The refresh read plus the state read and write: the "refresh-read" policy part of the apply and
# cleanup roles, content-identical to the pre-split document.
data "aws_iam_policy_document" "refresh_read_with_state" {
  source_policy_documents = [
    data.aws_iam_policy_document.refresh_read.json,
    data.aws_iam_policy_document.state_readwrite.json,
  ]
}

# ---------------------------------------------------------------------------------------------
# Plan role (phase-12 D-03 item 5): scholarchain-<env>-tf-plan. Read plus plan permissions only.
#   - policy "refresh-read": the same document as the apply role's refresh read (without state);
#   - policy "state-plan": GET on this environment's exact state object, and GET/PUT/DELETE only on
#     its native S3 lock object (<key>.tflock) that `terraform plan` takes; NO write to the state
#     itself (a plan never persists state);
#   - policy "plan-extra": the three reads a refresh of existing stack objects needs beyond the
#     refresh read (the emr-code object, kms:Decrypt for its SSE-KMS read, and the boundary policy
#     that scripts/plan.sh checks). No create, change or delete of any resource.
# ---------------------------------------------------------------------------------------------

locals {
  plan_state_statements = [
    {
      Sid      = "ReadThisEnvironmentState"
      Effect   = "Allow"
      Action   = ["s3:GetObject"]
      Resource = [local.arn_state_key]
    },
    # The only writes: the lock object. `terraform plan` takes and releases the lock; there is no
    # PutObject on the state object itself (the resource ends in .tflock).
    {
      Sid      = "TakeAndReleaseTheStateLock"
      Effect   = "Allow"
      Action   = ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"]
      Resource = [local.arn_state_lock]
    },
    {
      Sid       = "ListThisEnvironmentStatePrefix"
      Effect    = "Allow"
      Action    = ["s3:ListBucket"]
      Resource  = [local.arn_state_bucket]
      Condition = { StringLike = { "s3:prefix" = local.state_list_prefix } }
    },
  ]

  plan_extra_statements = [
    # Refresh of aws_s3_object.bootstrap (emr-code/ only: the bootstrap script and the job jars).
    {
      Sid      = "ReadEmrCodeObjects"
      Effect   = "Allow"
      Action   = ["s3:GetObject", "s3:GetObjectTagging", "s3:GetObjectLegalHold", "s3:GetObjectRetention"]
      Resource = ["${local.arn_s3_buckets}/emr-code/*"]
    },
    # The object is SSE-KMS: reading it needs Decrypt on this environment's tagged keys.
    {
      Sid       = "DecryptWithEnvironmentKeys"
      Effect    = "Allow"
      Action    = ["kms:Decrypt", "kms:DescribeKey"]
      Resource  = [local.arn_key]
      Condition = local.cond_tag
    },
    # scripts/plan.sh checks that the boundary policy exists (iam get-policy).
    {
      Sid      = "ReadTheBoundaryPolicy"
      Effect   = "Allow"
      Action   = ["iam:GetPolicy", "iam:GetPolicyVersion"]
      Resource = [local.arn_boundary]
    },
    # infra-a12 (S1 incident, security change, rule 3): the AWS provider calls states:ValidateStateMachineDefinition
    # on EVERY plan of an aws_sfn_state_machine, plan -destroy included (the first cleanup plan under this role failed
    # with AccessDenied), and scripts/plan.sh calls the same API (aws stepfunctions validate-state-machine-definition)
    # before a plan is approved. It is a read-only syntax check: it creates, changes and reads nothing. The API has no
    # resource type (Step Functions IAM guide, "Service-Level Permissions"; the apply role holds it the same way), so
    # the Resource is "*", bound to the Region.
    # https://docs.aws.amazon.com/step-functions/latest/dg/concept-create-iam-advanced.html
    {
      Sid       = "ValidateStateMachineDefinitionNoResourceLevelSupport"
      Effect    = "Allow"
      Action    = ["states:ValidateStateMachineDefinition"]
      Resource  = ["*"]
      Condition = local.cond_region
    },
  ]
}

# ---------------------------------------------------------------------------------------------
# Read-only operations role (phase-12 D-03 item 5): scholarchain-<env>-ops-read. Used by
# scripts/deploy.sh verify, scripts/cleanup.sh inventory/report and scripts/rollback.sh list.
# Describe, Get and List only, scoped to this environment where IAM allows. NO state write, no
# lock write, no secret value, no object read. States and objects: see the statements.
# ---------------------------------------------------------------------------------------------

locals {
  ops_verify_statements = [
    # deploy.sh verify: ecs wait services-stable / describe-services / describe-task-definition /
    # list-tasks / describe-tasks, ecr describe-images, cloudwatch describe-alarms.
    {
      Sid      = "EcsServicesOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["ecs:DescribeServices"]
      Resource = [local.arn_ecs_service]
    },
    {
      Sid      = "EcsTasksOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["ecs:DescribeTasks"]
      Resource = [local.arn_ecs_task]
    },
    # ListTasks is bound to the environment's clusters by the ecs:cluster condition key.
    {
      Sid       = "EcsListTasksOfThisEnvironmentClusters"
      Effect    = "Allow"
      Action    = ["ecs:ListTasks"]
      Resource  = ["*"]
      Condition = { ArnLike = { "ecs:cluster" = [local.arn_ecs_cluster] } }
    },
    # No resource-level permissions for these two (documented in the service authorization
    # reference): Region-bound, read only.
    {
      Sid       = "ReadWithoutResourceLevelSupport"
      Effect    = "Allow"
      Action    = ["ecs:DescribeTaskDefinition", "cloudwatch:DescribeAlarms", "ecr:DescribeRepositories"]
      Resource  = ["*"]
      Condition = local.cond_region
    },
    {
      Sid      = "EcrImagesOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["ecr:DescribeImages", "ecr:ListImages"]
      Resource = [local.arn_repo]
    },
  ]

  # Phase 15 D-01 item 12: what deploy-engineer and the experiment operators watch while a bounded
  # pipeline or an experiment runs. Describe, Get and List only; tag- or name-scoped wherever the
  # service evaluates it. logs:DescribeLogGroups is already in ops_inventory_statements below
  # (InventoryListingsWithoutResourceLevelSupport), so it is not repeated here.
  ops_observe_statements = [
    {
      Sid    = "EmrClustersOfThisEnvironment"
      Effect = "Allow"
      Action = [
        "elasticmapreduce:DescribeCluster",
        "elasticmapreduce:ListInstanceGroups",
        "elasticmapreduce:ListInstances",
        "elasticmapreduce:ListSteps",
        "elasticmapreduce:DescribeStep",
        "elasticmapreduce:ListBootstrapActions",
        "elasticmapreduce:GetManagedScalingPolicy",
        "elasticmapreduce:GetAutoTerminationPolicy",
      ]
      Resource  = [local.arn_emr_clusters]
      Condition = local.cond_tag
    },
    {
      Sid      = "StateMachineExecutionsOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["states:ListExecutions"]
      Resource = [local.arn_sm]
    },
    {
      Sid      = "ExecutionDetailsOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["states:DescribeExecution", "states:GetExecutionHistory"]
      Resource = ["arn:${local.partition}:states:${var.region}:${local.account_id}:execution:${local.prefix}-*:*"]
    },
    # CloudWatch metric reads and the Application Auto Scaling reads have no resource-level support.
    {
      Sid       = "ObserveWithoutResourceLevelSupport"
      Effect    = "Allow"
      Action    = ["cloudwatch:GetMetricData", "cloudwatch:GetMetricStatistics", "cloudwatch:ListMetrics", "application-autoscaling:DescribeScalingActivities", "application-autoscaling:DescribeScalableTargets", "application-autoscaling:DescribeScalingPolicies"]
      Resource  = ["*"]
      Condition = local.cond_region
    },
    {
      Sid      = "DashboardsOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["cloudwatch:GetDashboard"]
      Resource = [local.arn_dashboards]
    },
    {
      Sid      = "QueueDepthOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["sqs:GetQueueAttributes"]
      Resource = [local.arn_queue]
    },
    # EMR cluster, step and container logs only (approved, D-01 item 12): EMR writes
    # <LogUri><cluster id>/..., and the log URI is logs/env=<env>/scope=<scope>/emr/. The prefix
    # j-* (cluster ids) keeps the Spark checkpoints (.../emr/checkpoints/) and every other object of
    # logs/ out of reach (review 01 minor 7).
    {
      Sid      = "ReadEmrLogs"
      Effect   = "Allow"
      Action   = ["s3:GetObject"]
      Resource = ["arn:${local.partition}:s3:::${local.prefix}-*/logs/env=${local.env}/scope=*/emr/j-*"]
    },
    # The log objects are SSE-KMS with the environment key, so reading them also needs kms:Decrypt
    # (approved, Phase 15 D-03 decision 1d). Decrypt only through S3 in this Region (the key cannot be
    # used for a direct kms:Decrypt call, nor for SQS, DynamoDB or any other service) and only on
    # keys tagged with this environment (the tag-scoped key pattern of the other roles).
    {
      Sid       = "DecryptEmrLogsViaS3"
      Effect    = "Allow"
      Action    = ["kms:Decrypt"]
      Resource  = [local.arn_key]
      Condition = { StringEquals = { "aws:ResourceTag/Environment" = local.env, "kms:ViaService" = "s3.${var.region}.amazonaws.com" } }
    },
  ]

  ops_inventory_statements = [
    # cleanup.sh inventory/report. tag:GetResources and the other listings have no resource-level
    # permissions; the script filters by the Project and Environment tags or name prefixes.
    {
      Sid       = "InventoryListingsWithoutResourceLevelSupport"
      Effect    = "Allow"
      Action    = ["tag:GetResources", "ec2:DescribeVpcs", "logs:DescribeLogGroups", "rds:DescribeDBClusters", "rds:DescribeDBClusterSnapshots", "elasticmapreduce:ListClusters", "secretsmanager:ListSecrets"]
      Resource  = ["*"]
      Condition = local.cond_region
    },
    # Route 53 is global: no Region condition is possible. Cloud Map hosted zones carry no name.
    {
      Sid      = "InventoryHostedZones"
      Effect   = "Allow"
      Action   = ["route53:ListHostedZones"]
      Resource = ["*"]
    },
    {
      Sid      = "InventoryHostedZoneVpcs"
      Effect   = "Allow"
      Action   = ["route53:GetHostedZone"]
      Resource = [local.arn_route53_zones]
    },
    # Bucket statistics (aws s3 ls --recursive --summarize): ListBucket only, no GetObject.
    {
      Sid      = "ListBucketsOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["s3:ListBucket"]
      Resource = [local.arn_s3_buckets]
    },
    {
      Sid       = "DescribeKeysOfThisEnvironment"
      Effect    = "Allow"
      Action    = ["kms:DescribeKey"]
      Resource  = [local.arn_key]
      Condition = local.cond_tag
    },
    # `terraform init` and `terraform state list` read the state object: the inventory lists the
    # state addresses. Read only: the EXACT state key (phase-13 D-02 item 13); no lock object, no
    # write, no other object of the bucket.
    {
      Sid      = "ReadThisEnvironmentState"
      Effect   = "Allow"
      Action   = ["s3:GetObject"]
      Resource = [local.arn_state_key]
    },
    {
      Sid       = "ListThisEnvironmentStatePrefix"
      Effect    = "Allow"
      Action    = ["s3:ListBucket"]
      Resource  = [local.arn_state_bucket]
      Condition = { StringLike = { "s3:prefix" = local.state_list_prefix } }
    },
  ]

  # The human's exact IAM Identity Center administrator role (phase-13 D-02 item 4; closes review-4
  # m2). IAM does not allow a wildcard in a trust Principal, so the principal is the account and
  # the role is an aws:PrincipalArn condition on the FULL role ARN. var.sso_role_name is validated
  # to hold no wildcard character, so ArnEquals matches exactly one role.
  sso_role_arn = "arn:${local.partition}:iam::${var.sso_account_id}:role/aws-reserved/sso.amazonaws.com/${var.sso_role_name}"

  sso_trust_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "TrustOnlyTheHumanIdentityCenterRole"
      Effect    = "Allow"
      Action    = "sts:AssumeRole"
      Principal = { AWS = "arn:${local.partition}:iam::${var.sso_account_id}:root" }
      Condition = { ArnEquals = { "aws:PrincipalArn" = local.sso_role_arn } }
    }]
  })

  plan_policies = {
    refresh-read = data.aws_iam_policy_document.refresh_read.json
    state-plan   = jsonencode({ Version = "2012-10-17", Statement = local.plan_state_statements })
    plan-extra   = jsonencode({ Version = "2012-10-17", Statement = local.plan_extra_statements })
  }

  ops_policies = {
    verify    = jsonencode({ Version = "2012-10-17", Statement = local.ops_verify_statements })
    inventory = jsonencode({ Version = "2012-10-17", Statement = local.ops_inventory_statements })
    observe   = jsonencode({ Version = "2012-10-17", Statement = local.ops_observe_statements })
  }
}

# ---------------------------------------------------------------------------------------------
# Apply role, policy 1: networking and compute.
# ---------------------------------------------------------------------------------------------

data "aws_iam_policy_document" "apply_network_compute" {
  statement {
    sid    = "NetworkAndInstance"
    effect = "Allow"
    actions = [
      "ec2:CreateVpc",
      "ec2:CreateSubnet",
      "ec2:CreateRouteTable",
      "ec2:CreateSecurityGroup",
      "ec2:CreateVpcEndpoint",
      "ec2:CreateFlowLogs",
      "ec2:AssociateRouteTable",
      "ec2:ModifyVpcAttribute",
      "ec2:ModifySubnetAttribute",
      "ec2:ModifyVpcEndpoint",
      "ec2:AuthorizeSecurityGroupIngress",
      "ec2:AuthorizeSecurityGroupEgress",
      "ec2:RevokeSecurityGroupIngress",
      "ec2:RevokeSecurityGroupEgress",
      "ec2:ModifySecurityGroupRules",
      "ec2:UpdateSecurityGroupRuleDescriptionsIngress",
      "ec2:UpdateSecurityGroupRuleDescriptionsEgress",
      "ec2:RunInstances",
      "ec2:StartInstances",
      "ec2:ModifyInstanceAttribute",
      "ec2:ModifyInstanceMetadataOptions",
      "ec2:AssociateIamInstanceProfile",
    ]
    resources = ["*"]
    condition {
      test     = local.region_condition.test
      variable = local.region_condition.variable
      values   = local.region_condition.values
    }
  }

  # Tagging (phase-11 D-05 B1): the cleanup role trusts the Environment tag, so this identity may
  # tag only (a) a resource in the very call that creates it (ec2:CreateAction is present only
  # then) or (b) a resource that already carries this environment's tag. It cannot tag another
  # environment's resources, nor an untagged resource after the fact.
  statement {
    sid       = "Ec2TagOnCreateOnly"
    effect    = "Allow"
    actions   = ["ec2:CreateTags"]
    resources = [local.arn_ec2_any]
    condition {
      test     = local.region_condition.test
      variable = local.region_condition.variable
      values   = local.region_condition.values
    }
    condition {
      test     = "Null"
      variable = "ec2:CreateAction"
      values   = ["false"]
    }
  }

  statement {
    sid       = "Ec2TagResourcesOfThisEnvironment"
    effect    = "Allow"
    actions   = ["ec2:CreateTags"]
    resources = [local.arn_ec2_any]
    condition {
      test     = local.region_condition.test
      variable = local.region_condition.variable
      values   = local.region_condition.values
    }
    condition {
      test     = "StringEquals"
      variable = "ec2:ResourceTag/Environment"
      values   = [local.env]
    }
  }

  # Cloud Map: tags on create (no tag on the resource yet, Environment in the request) or on
  # resources already tagged for this environment.
  statement {
    sid       = "ServiceDiscoveryTagOnCreate"
    effect    = "Allow"
    actions   = ["servicediscovery:TagResource"]
    resources = [local.arn_sd_any]
    condition {
      test     = local.region_condition.test
      variable = local.region_condition.variable
      values   = local.region_condition.values
    }
    condition {
      test     = "StringEquals"
      variable = "aws:RequestTag/Environment"
      values   = [local.env]
    }
    condition {
      test     = "Null"
      variable = "aws:ResourceTag/Environment"
      values   = ["true"]
    }
  }

  statement {
    sid       = "ServiceDiscoveryTagResourcesOfThisEnvironment"
    effect    = "Allow"
    actions   = ["servicediscovery:TagResource"]
    resources = [local.arn_sd_any]
    condition {
      test     = local.region_condition.test
      variable = local.region_condition.variable
      values   = local.region_condition.values
    }
    condition {
      test     = "StringEquals"
      variable = "aws:ResourceTag/Environment"
      values   = [local.env]
    }
  }

  # A change to a Cloud Map service that cannot be updated in place (phase-14 D-11) replaces it:
  # Terraform deletes the old service first. One action, service ARNs of this account and Region
  # only, tagged for this environment (the same tag scope the cleanup role uses). DeleteService
  # fails while instances are registered, so it cannot remove a live registration. DeleteNamespace
  # and DeregisterInstance stay cleanup-only.
  # https://docs.aws.amazon.com/cloud-map/latest/api/API_DeleteService.html
  statement {
    sid       = "ServiceDiscoveryDeleteServiceForReplacement"
    effect    = "Allow"
    actions   = ["servicediscovery:DeleteService"]
    resources = [local.arn_sd_service]
    condition {
      test     = local.region_condition.test
      variable = local.region_condition.variable
      values   = local.region_condition.values
    }
    condition {
      test     = "StringEquals"
      variable = "aws:ResourceTag/Environment"
      values   = [local.env]
    }
  }

  # A Cloud Map private DNS namespace creates its Route 53 private hosted zone with the CALLER's
  # credentials (https://docs.aws.amazon.com/cloud-map/latest/dg/security_iam_id-based-policy-examples.html,
  # phase-11 D-05 Q-b). Route 53 is a global service: aws:RequestedRegion would be us-east-1, so no
  # Region condition is possible. CreateHostedZone and ListHostedZonesByName have no resource-level
  # support; GetHostedZone is limited to hosted zone ARNs.
  statement {
    sid       = "Route53ZonesForCloudMapNoResourceLevelSupport"
    effect    = "Allow"
    actions   = ["route53:CreateHostedZone", "route53:ListHostedZonesByName"]
    resources = ["*"]
  }

  statement {
    sid       = "Route53ReadZonesForCloudMap"
    effect    = "Allow"
    actions   = ["route53:GetHostedZone"]
    resources = [local.arn_route53_zones]
  }

  # No public network path can be created by this identity.
  statement {
    sid    = "NoPublicNetworking"
    effect = "Deny"
    actions = [
      "ec2:CreateInternetGateway",
      "ec2:AttachInternetGateway",
      "ec2:CreateEgressOnlyInternetGateway",
      "ec2:CreateNatGateway",
      "ec2:AllocateAddress",
      "ec2:AssociateAddress",
      "ec2:CreateVpcPeeringConnection",
      "ec2:CreateTransitGateway",
      "ec2:CreateCarrierGateway",
    ]
    resources = ["*"]
  }

  statement {
    sid    = "LoadBalancer"
    effect = "Allow"
    actions = [
      "elasticloadbalancing:Create*",
      "elasticloadbalancing:Modify*",
      "elasticloadbalancing:Set*",
      "elasticloadbalancing:AddTags",
      "elasticloadbalancing:RegisterTargets",
    ]
    resources = ["*"]
    condition {
      test     = local.region_condition.test
      variable = local.region_condition.variable
      values   = local.region_condition.values
    }
  }

  # ELBv2 CreateLoadBalancer with security groups calls ec2:GetSecurityGroupsForVpc with the
  # CALLER's credentials (phase-14 D-10: the first smoke apply returned 403 without it). The
  # Describe* actions in refresh-read do not match it. It is a list (read) action that takes a
  # VpcId and carries no resource ARN, so the resource is * with the Region bound; it exists only
  # on the create path (refresh uses Describe*, destroy uses DeleteLoadBalancer), so the plan,
  # ops-read and cleanup roles and the boundary do not get it.
  # https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_GetSecurityGroupsForVpc.html
  statement {
    sid       = "AlbSecurityGroupDiscovery"
    effect    = "Allow"
    actions   = ["ec2:GetSecurityGroupsForVpc"]
    resources = ["*"]
    condition {
      test     = local.region_condition.test
      variable = local.region_condition.variable
      values   = local.region_condition.values
    }
  }

  statement {
    sid    = "EcsAndAutoscalingAndDiscovery"
    effect = "Allow"
    actions = [
      "ecs:Create*",
      "ecs:Update*",
      "ecs:Register*",
      "ecs:DeregisterTaskDefinition",
      "ecs:Put*",
      "ecs:TagResource",
      "application-autoscaling:Register*",
      "application-autoscaling:Put*",
      "application-autoscaling:TagResource",
      "servicediscovery:Create*",
      "servicediscovery:Update*",
    ]
    resources = ["*"]
    condition {
      test     = local.region_condition.test
      variable = local.region_condition.variable
      values   = local.region_condition.values
    }
  }

  # Neptune is managed through the rds API. Create and Modify are limited to this environment's
  # resource NAMES (phase-11 D-04 M2): the apply role cannot modify another environment's cluster.
  statement {
    sid    = "NeptuneThroughRds"
    effect = "Allow"
    actions = [
      "rds:CreateDBCluster",
      "rds:CreateDBInstance",
      "rds:CreateDBSubnetGroup",
      "rds:CreateDBClusterParameterGroup",
      "rds:ModifyDBCluster",
      "rds:ModifyDBInstance",
      "rds:ModifyDBSubnetGroup",
      "rds:ModifyDBClusterParameterGroup",
      "rds:AddTagsToResource",
      "rds:AddRoleToDBCluster",
    ]
    resources = [
      local.arn_rds_cluster,
      local.arn_rds_db,
      local.arn_rds_subgrp,
      local.arn_rds_cluster_pg,
    ]
  }

  # rds:CreateDBInstance is authorized against the db, the subnet group AND the instance parameter
  # group (resource types db, pg and subgrp, all required; the cluster is the fourth ARN above).
  # The Neptune instance names no parameter group, so the engine's default group
  # (default.neptune1.4) is evaluated: without this ARN the instance create would be a third 403.
  # Only the create action, only default groups (no stack-created pg exists).
  # https://docs.aws.amazon.com/neptune/latest/userguide/neptune-iam-admin-actions.html
  statement {
    sid       = "NeptuneDefaultInstanceParameterGroup"
    effect    = "Allow"
    actions   = ["rds:CreateDBInstance"]
    resources = [local.arn_rds_default_pg]
  }

  # A change of the Neptune parameter group family replaces the cluster parameter group
  # (phase-14 D-10), and Terraform deletes the old one. Name-scoped to this environment, one
  # action; a parameter group holds no data. This is the only rds:Delete* action of the apply role.
  statement {
    sid       = "NeptuneClusterParameterGroupReplacement"
    effect    = "Allow"
    actions   = ["rds:DeleteDBClusterParameterGroup"]
    resources = [local.arn_rds_cluster_pg]
  }

  statement {
    sid    = "PipelineEmrConfigurationAndStateMachine"
    effect = "Allow"
    actions = [
      "elasticmapreduce:CreateSecurityConfiguration",
      "states:CreateStateMachine",
      "states:UpdateStateMachine",
      "states:TagResource",
      # The AWS provider validates the definition before CreateStateMachine (phase-14 D-11). A
      # service-level action with no resource type (the denial evaluated stateMachine:*), so "*"
      # with the Region bound, like its siblings in this statement.
      # https://docs.aws.amazon.com/step-functions/latest/dg/concept-create-iam-advanced.html
      "states:ValidateStateMachineDefinition",
    ]
    resources = ["*"]
    condition {
      test     = local.region_condition.test
      variable = local.region_condition.variable
      values   = local.region_condition.values
    }
  }

  statement {
    sid    = "LoggingMonitoringNotification"
    effect = "Allow"
    actions = [
      "logs:Create*",
      "logs:Put*",
      "logs:AssociateKmsKey",
      "logs:GetLogDelivery",
      "logs:UpdateLogDelivery",
      # Step Functions logging_configuration: the caller needs ListLogDeliveries on create
      # (https://docs.aws.amazon.com/step-functions/latest/dg/cw-logs.html); the other log delivery
      # and resource policy actions are covered by Create*, Put*, Get/UpdateLogDelivery and the
      # refresh-read Describe*.
      "logs:ListLogDeliveries",
      "logs:TagResource",
      "logs:TagLogGroup",
      "cloudwatch:PutMetricAlarm",
      "cloudwatch:PutDashboard",
      "cloudwatch:TagResource",
      "sns:CreateTopic",
      "sns:SetTopicAttributes",
      "sns:Subscribe",
      "sns:SetSubscriptionAttributes",
      "sns:TagResource",
    ]
    resources = ["*"]
    condition {
      test     = local.region_condition.test
      variable = local.region_condition.variable
      values   = local.region_condition.values
    }
  }
}

# ---------------------------------------------------------------------------------------------
# Apply role, policy 2: data stores, keys and the secret container (no delete, no secret value).
# ---------------------------------------------------------------------------------------------

data "aws_iam_policy_document" "apply_data" {
  statement {
    sid    = "BucketsOfThisEnvironment"
    effect = "Allow"
    actions = [
      "s3:CreateBucket",
      "s3:PutBucket*",
      "s3:PutLifecycleConfiguration",
      "s3:PutEncryptionConfiguration",
      "s3:PutAccelerateConfiguration",
    ]
    resources = [local.arn_s3_buckets]
  }

  # Defence in depth (review-1 n1): the state bucket is created by this bootstrap and its name may
  # not start with scholarchain-dev- or scholarchain-staging-, so the name prefix above never
  # matches it; its bucket-level settings are still never changeable through this role.
  statement {
    sid       = "ProtectStateBucket"
    effect    = "Deny"
    actions   = ["s3:PutBucket*", "s3:DeleteBucket*", "s3:PutLifecycleConfiguration", "s3:PutEncryptionConfiguration", "s3:PutAccelerateConfiguration"]
    resources = [local.arn_state_bucket]
  }

  # The bootstrap script and job jars (emr-code/) are the only objects Terraform writes.
  statement {
    sid       = "EmrCodeObjects"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:GetObjectTagging", "s3:GetObjectLegalHold", "s3:GetObjectRetention", "s3:PutObject", "s3:PutObjectTagging"]
    resources = ["${local.arn_s3_buckets}/emr-code/*"]
  }

  statement {
    sid    = "TablesOfThisEnvironment"
    effect = "Allow"
    actions = [
      "dynamodb:CreateTable",
      "dynamodb:UpdateTable",
      "dynamodb:UpdateContinuousBackups",
      "dynamodb:UpdateTimeToLive",
      "dynamodb:TagResource",
    ]
    resources = [local.arn_table]
  }

  statement {
    sid    = "VectorBucketAndIndexes"
    effect = "Allow"
    actions = [
      "s3vectors:CreateVectorBucket",
      "s3vectors:CreateIndex",
      "s3vectors:PutVectorBucketPolicy",
      "s3vectors:TagResource",
    ]
    resources = [local.arn_vector, "${local.arn_vector}/index/*"]
  }

  statement {
    sid    = "RepositoryOfThisEnvironment"
    effect = "Allow"
    actions = [
      "ecr:CreateRepository",
      "ecr:PutImageTagMutability",
      "ecr:PutImageScanningConfiguration",
      "ecr:PutLifecyclePolicy",
      "ecr:TagResource",
    ]
    resources = [local.arn_repo]
  }

  statement {
    sid    = "QueuesOfThisEnvironment"
    effect = "Allow"
    actions = [
      "sqs:CreateQueue",
      "sqs:SetQueueAttributes",
      "sqs:TagQueue",
    ]
    resources = [local.arn_queue]
  }

  statement {
    sid       = "CreateKeyForThisEnvironment"
    effect    = "Allow"
    actions   = ["kms:CreateKey"]
    resources = ["*"]
    condition {
      test     = "StringEquals"
      variable = "aws:RequestTag/Environment"
      values   = [local.env]
    }
    condition {
      test     = local.region_condition.test
      variable = local.region_condition.variable
      values   = local.region_condition.values
    }
  }

  # Tags given in CreateKey need kms:TagResource from an IAM policy that is not restricted to one
  # key (https://docs.aws.amazon.com/kms/latest/developerguide/tag-permissions.html), so the
  # resource is every key of this account and Region. It is limited to keys that carry NO
  # Environment tag yet, and the request must set this environment's tag (phase-11 D-05 B1). An
  # existing key tagged for another environment can no longer be re-tagged to this one. Keys that
  # have no Environment tag at all (for example a key created outside Terraform) remain taggable:
  # accepted residual (D-05 item 3, "staging is never applied in this account"). The state key
  # of this bootstrap is tagged Environment=shared (state_backend.tf), so it is not such a key.
  statement {
    sid       = "TagNewKeyForThisEnvironment"
    effect    = "Allow"
    actions   = ["kms:TagResource"]
    resources = [local.arn_key]
    condition {
      test     = "StringEquals"
      variable = "aws:RequestTag/Environment"
      values   = [local.env]
    }
    condition {
      test     = "Null"
      variable = "aws:ResourceTag/Environment"
      values   = ["true"]
    }
    condition {
      test     = local.region_condition.test
      variable = local.region_condition.variable
      values   = local.region_condition.values
    }
  }

  statement {
    sid    = "ManageKeysOfThisEnvironment"
    effect = "Allow"
    actions = [
      "kms:PutKeyPolicy",
      "kms:EnableKeyRotation",
      "kms:UpdateKeyDescription",
      "kms:TagResource",
      "kms:CreateGrant",
      "kms:GenerateDataKey*",
      "kms:Decrypt",
      # Neptune storage encryption (phase-14 D-10): the creating principal needs Encrypt,
      # Decrypt, GenerateDataKey*, ReEncryptTo/From, CreateGrant and DescribeKey on the key
      # (DescribeKey is in refresh-read). Tag-scoped like the rest of this statement.
      # https://docs.aws.amazon.com/neptune/latest/userguide/encrypt.html
      "kms:Encrypt",
      "kms:ReEncrypt*",
    ]
    resources = [local.arn_key]
    condition {
      test     = "StringEquals"
      variable = "aws:ResourceTag/Environment"
      values   = [local.env]
    }
  }

  # Alias actions need permission on the alias AND on the key it points to (the old and the new
  # target for UpdateAlias): the alias is this environment's, every key must carry its tag.
  statement {
    sid       = "AliasOfThisEnvironment"
    effect    = "Allow"
    actions   = ["kms:CreateAlias", "kms:UpdateAlias"]
    resources = [local.arn_alias]
  }

  statement {
    sid       = "AliasTargetKeysOfThisEnvironment"
    effect    = "Allow"
    actions   = ["kms:CreateAlias", "kms:UpdateAlias"]
    resources = [local.arn_key]
    condition {
      test     = "StringEquals"
      variable = "aws:ResourceTag/Environment"
      values   = [local.env]
    }
  }

  # Secret CONTAINERS only. UpdateSecret is NOT granted (phase-11 D-04 m1): it, like CreateSecret,
  # accepts SecretString/SecretBinary. IAM has no condition key for the secret value, so a
  # CreateSecret that carries a value cannot be denied here; mitigation: the source has no secret
  # version resource (modules/api_auth), the plan is human-reviewed, and the apply role cannot read
  # a value back (explicit Deny below).
  statement {
    sid       = "ApiAuthSecretContainer"
    effect    = "Allow"
    actions   = ["secretsmanager:CreateSecret", "secretsmanager:TagResource"]
    resources = [local.arn_secret]
  }

  # The value of any ScholarChain secret is set by the human, never by Terraform.
  statement {
    sid    = "NoSecretValueAccess"
    effect = "Deny"
    actions = [
      "secretsmanager:GetSecretValue",
      "secretsmanager:PutSecretValue",
      "secretsmanager:RestoreSecret",
      "secretsmanager:UpdateSecret",
    ]
    resources = ["*"]
  }
}

# ---------------------------------------------------------------------------------------------
# Apply role, policy 3: IAM, scoped to this environment's names and to the stack boundary.
# Written as jsonencode so that tests/boundary.tftest.hcl can assert the real conditions.
# ---------------------------------------------------------------------------------------------

locals {
  apply_iam_statements = [
    {
      Sid    = "RolesAndProfilesOfThisEnvironment"
      Effect = "Allow"
      Action = [
        "iam:UpdateRole",
        "iam:TagRole",
        "iam:UntagRole",
        "iam:CreateInstanceProfile",
        "iam:AddRoleToInstanceProfile",
        "iam:TagInstanceProfile",
      ]
      Resource = [local.arn_role, local.arn_profile]
    },
    # A role can be created, re-trusted or given an inline policy ONLY with the stack boundary
    # (CreateRole: the boundary in the request; the others: the boundary already on the role).
    {
      Sid      = "RolesWithTheStackBoundaryOnly"
      Effect   = "Allow"
      Action   = ["iam:CreateRole", "iam:UpdateAssumeRolePolicy", "iam:PutRolePolicy", "iam:PutRolePermissionsBoundary"]
      Resource = [local.arn_role]
      Condition = {
        StringEquals = { "iam:PermissionsBoundary" = local.arn_boundary }
      }
    },
    # Only these AWS-managed policies may be attached, and only to roles that carry the boundary.
    {
      Sid      = "AttachApprovedManagedPoliciesOnly"
      Effect   = "Allow"
      Action   = ["iam:AttachRolePolicy"]
      Resource = [local.arn_role]
      Condition = {
        ArnEquals = {
          "iam:PolicyARN" = [
            "arn:${local.partition}:iam::aws:policy/service-role/AmazonEMRServicePolicy_v2",
            "arn:${local.partition}:iam::aws:policy/AmazonSSMManagedInstanceCore",
          ]
        }
        StringEquals = { "iam:PermissionsBoundary" = local.arn_boundary }
      }
    },
    {
      Sid      = "PassRolesToTheirServicesOnly"
      Effect   = "Allow"
      Action   = ["iam:PassRole"]
      Resource = [local.arn_role]
      Condition = {
        StringEquals = {
          "iam:PassedToService" = [
            "ecs-tasks.amazonaws.com",
            "elasticmapreduce.amazonaws.com",
            "ec2.amazonaws.com",
            "states.amazonaws.com",
            "vpc-flow-logs.amazonaws.com",
            "rds.amazonaws.com",
          ]
        }
      }
    },
    {
      Sid      = "ServiceLinkedRolesOfTheStack"
      Effect   = "Allow"
      Action   = ["iam:CreateServiceLinkedRole"]
      Resource = ["*"]
      Condition = {
        StringEquals = {
          "iam:AWSServiceName" = [
            "ecs.amazonaws.com",
            "elasticloadbalancing.amazonaws.com",
            "rds.amazonaws.com",
            "ecs.application-autoscaling.amazonaws.com",
            "elasticmapreduce.amazonaws.com",
          ]
        }
      }
    },
    # The boundary cannot be removed, replaced by another policy or edited through this role.
    {
      Sid      = "DenyBoundaryRemoval"
      Effect   = "Deny"
      Action   = ["iam:DeleteRolePermissionsBoundary"]
      Resource = ["*"]
    },
    {
      Sid      = "DenyAnyOtherBoundary"
      Effect   = "Deny"
      Action   = ["iam:CreateRole", "iam:PutRolePermissionsBoundary"]
      Resource = ["*"]
      Condition = {
        StringNotEquals = { "iam:PermissionsBoundary" = local.arn_boundary }
      }
    },
    {
      Sid      = "DenyBoundaryPolicyTampering"
      Effect   = "Deny"
      Action   = ["iam:CreatePolicyVersion", "iam:SetDefaultPolicyVersion", "iam:DeletePolicy", "iam:DeletePolicyVersion"]
      Resource = [local.arn_boundary]
    },
    # The two Terraform identities cannot be modified through this role (no self-escalation).
    {
      Sid    = "ProtectTerraformIdentities"
      Effect = "Deny"
      Action = [
        "iam:PutRolePolicy",
        "iam:AttachRolePolicy",
        "iam:DetachRolePolicy",
        "iam:DeleteRolePolicy",
        "iam:UpdateAssumeRolePolicy",
        "iam:UpdateRole",
        "iam:DeleteRole",
        "iam:PutRolePermissionsBoundary",
        "iam:DeleteRolePermissionsBoundary",
      ]
      Resource = local.arn_tf_roles
    },
    # No IAM user, access key, login profile or policy version can be created at all.
    {
      Sid    = "NoIamUsersOrKeys"
      Effect = "Deny"
      Action = [
        "iam:CreateUser",
        "iam:CreateAccessKey",
        "iam:CreateLoginProfile",
        "iam:CreatePolicyVersion",
        "iam:SetDefaultPolicyVersion",
        "iam:UpdateAccountPasswordPolicy",
      ]
      Resource = ["*"]
    },
  ]

  apply_iam_policy = jsonencode({
    Version   = "2012-10-17"
    Statement = local.apply_iam_statements
  })

  # Apply role, policy 4 (Phase 15 D-01 item 12): the side calls and replacement deletes that an
  # apply of a CHANGED resource makes. Phase 14 hit four such gaps (a Cloud Map service replacement,
  # the Neptune parameter group replacement, ELB, state machine validation); these are the ones the
  # Phase 15 change set needs, found by walking every resource it changes:
  #   - aws_emr_security_configuration: its document is ForceNew (the 8.x label drops the EMRFS
  #     block), so Terraform deletes the old configuration (no resource type: Region bound);
  #   - aws_appautoscaling_*: a changed api/worker scaling target or policy (the embedder change set)
  #     is deregistered and re-registered (no resource-level permissions: Region bound);
  #   - aws_cloudwatch_metric_alarm: the neptune-capacity alarm is updated with PutMetricAlarm
  #     (granted), a renamed or removed alarm is deleted - name-scoped to this environment;
  #   - aws_sfn_state_machine: tags are updated with TagResource (granted) and removed with
  #     UntagResource (resource: this environment's machines).
  # The interface endpoint, security group rules and S3 object of this change set are created and
  # updated with actions the apply role already holds (CreateVpcEndpoint, ModifyVpcEndpoint,
  # Authorize/Revoke/ModifySecurityGroupRules, CreateTags, PutObject on emr-code/ with the tagged
  # environment key). Replacing an interface endpoint needs ec2:DeleteVpcEndpoints, which stays
  # cleanup-only: change such an endpoint by destroy through the cleanup path, not by replacement.
  # Phase 15 D-08 item 1 (human-approved, escalation rule 3): S2 restores the graph from the snapshot that
  # S1's session teardown kept (modules/neptune snapshot_identifier -> RestoreDBClusterFromSnapshot). Its own
  # managed policy part, because the network-compute part is at its size estimate limit. Restore is
  # authorized against the new cluster, the source cluster snapshot, the subnet group and the cluster
  # parameter group, all name-scoped to this environment (scholarchain-<env>-*); the two describe actions
  # read the snapshot and its attributes, which the provider checks first. The KMS actions for the
  # encrypted snapshot are already in ManageKeysOfThisEnvironment (tag-scoped to this environment's key).
  # No snapshot is ever created, copied, shared or deleted by this role (CreateDBClusterSnapshot and
  # DeleteDBClusterSnapshot stay with the cleanup role).
  # https://docs.aws.amazon.com/neptune/latest/userguide/backup-restore-restore-snapshot.html
  apply_restore_statements = [
    {
      Sid    = "NeptuneRestoreFromSnapshotOfThisEnvironment"
      Effect = "Allow"
      Action = [
        "rds:RestoreDBClusterFromSnapshot",
        "rds:DescribeDBClusterSnapshots",
        "rds:DescribeDBClusterSnapshotAttributes",
      ]
      Resource = [
        local.arn_rds_cluster,
        local.arn_rds_cluster_snp,
        local.arn_rds_subgrp,
        local.arn_rds_cluster_pg,
      ]
    },
    # D-11 decision 1 (security approval, rule 3): RestoreDBClusterFromSnapshot with tags is authorized for
    # rds:AddTagsToResource on the SOURCE cluster snapshot as well as on the new cluster (the new cluster is already
    # covered by NeptuneThroughRds). Only this one action, only this environment's cluster snapshots.
    {
      Sid      = "TagSourceSnapshotOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["rds:AddTagsToResource"]
      Resource = [local.arn_rds_cluster_snp]
    },
  ]

  apply_lifecycle_statements = [
    {
      Sid       = "EmrSecurityConfigurationReplacementNoResourceLevelSupport"
      Effect    = "Allow"
      Action    = ["elasticmapreduce:DeleteSecurityConfiguration"]
      Resource  = ["*"]
      Condition = local.cond_region
    },
    {
      # Scoped to scalable targets of this account and Region (review 01 minor 8). Scalable-target
      # ARNs carry an opaque id, so a name or tag scope is not possible; account + Region is the
      # narrowest form the Application Auto Scaling IAM guide documents
      # (https://docs.aws.amazon.com/autoscaling/application/userguide/security_iam_service-with-iam.html,
      # "Resources": scalable-target/*). UNVERIFIED: that these two actions are authorised against that
      # resource type; if an apply AccessDenies a scaling-target replacement, widen to "*" with the
      # Region condition (the cleanup role keeps that proven form).
      Sid       = "AutoscalingReplacementOfThisAccountAndRegion"
      Effect    = "Allow"
      Action    = ["application-autoscaling:DeleteScalingPolicy", "application-autoscaling:DeregisterScalableTarget"]
      Resource  = ["arn:${local.partition}:application-autoscaling:${var.region}:${local.account_id}:scalable-target/*"]
      Condition = local.cond_region
    },
    {
      Sid      = "AlarmReplacementOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["cloudwatch:DeleteAlarms"]
      Resource = local.arn_alarms
    },
    {
      Sid      = "StateMachineUntagOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["states:UntagResource"]
      Resource = [local.arn_sm]
    },
  ]
}

# ---------------------------------------------------------------------------------------------
# Cleanup role: the only identity with delete actions, scoped to this environment (phase-11 D-04
# M2, M3). Five policy parts. Written as jsonencode so that tests/boundary.tftest.hcl can assert
# the scoping.
#
# Scoping rule per service (the Environment tag is on every stack resource through the provider
# default_tags block, and on EMR clusters through the cluster tags):
#   aws:ResourceTag/Environment   ec2 (see below), servicediscovery, kms, elasticmapreduce
#   name ARNs scholarchain-<env>  elasticloadbalancing, ecs, rds, states, logs, cloudwatch, sns,
#                                 s3, dynamodb, sqs, ecr, s3vectors, secretsmanager, iam
#   not scopable                  application-autoscaling (no resource-level permissions),
#                                 elasticmapreduce:DeleteSecurityConfiguration (no resource type),
#                                 ec2:DeleteFlowLogs and ec2:DisassociateRouteTable (tag support
#                                 for these two is not documented in the sources available to
#                                 12b-R1; kept in their own statement, Region-condition only, to
#                                 be tightened or confirmed by the destroy rehearsal)
# ---------------------------------------------------------------------------------------------

locals {
  cleanup_network_statements = [
    {
      Sid    = "Ec2DeleteTaggedResources"
      Effect = "Allow"
      Action = [
        "ec2:DeleteVpc",
        "ec2:DeleteSubnet",
        "ec2:DeleteRouteTable",
        "ec2:DeleteSecurityGroup",
        "ec2:DeleteVpcEndpoints",
        # Phase 15 D-01 item 12: leftover network interfaces of a finished EMR cluster or task block
        # DeleteSubnet/DeleteSecurityGroup; tag-scoped like the rest of this statement.
        "ec2:DeleteNetworkInterface",
        "ec2:TerminateInstances",
        "ec2:ModifyInstanceAttribute",
        "ec2:RevokeSecurityGroupIngress",
        "ec2:RevokeSecurityGroupEgress",
      ]
      Resource  = ["*"]
      Condition = local.cond_region_and_tag
    },
    {
      Sid       = "Ec2UnverifiedTagSupportRegionOnly"
      Effect    = "Allow"
      Action    = ["ec2:DeleteFlowLogs", "ec2:DisassociateRouteTable"]
      Resource  = ["*"]
      Condition = local.cond_region
    },
    {
      Sid    = "LoadBalancerOfThisEnvironment"
      Effect = "Allow"
      Action = [
        "elasticloadbalancing:DeleteLoadBalancer",
        "elasticloadbalancing:DeleteTargetGroup",
        "elasticloadbalancing:DeleteListener",
        "elasticloadbalancing:DeleteRule",
        "elasticloadbalancing:DeregisterTargets",
        "elasticloadbalancing:ModifyLoadBalancerAttributes",
      ]
      Resource = local.arn_elb
    },
    {
      Sid    = "EcsOfThisEnvironment"
      Effect = "Allow"
      Action = [
        "ecs:DeleteCluster",
        "ecs:DeleteService",
        "ecs:UpdateService",
        "ecs:StopTask",
        "ecs:PutClusterCapacityProviders",
        "ecs:DeleteTaskDefinitions",
      ]
      Resource = [local.arn_ecs_cluster, local.arn_ecs_service, local.arn_ecs_task, local.arn_ecs_taskdef]
    },
    # Phase-14 14-I9 (S11 session cleanup): terraform destroy of aws_ecs_task_definition calls
    # ecs:DeregisterTaskDefinition (the provider calls ecs:DeleteTaskDefinitions only with
    # delete_on_destroy, which no module sets). The service authorization reference lists
    # DeregisterTaskDefinition with NO resource type and no condition key (DeleteTaskDefinitions
    # does list task-definition*), so a task-definition ARN in Resource never matched and the
    # destroy stopped with AccessDenied. Region bound; the action only marks a revision INACTIVE.
    # https://docs.aws.amazon.com/service-authorization/latest/reference/list_ecs.html
    {
      Sid       = "EcsDeregisterTaskDefinitionNoResourceLevelSupport"
      Effect    = "Allow"
      Action    = ["ecs:DeregisterTaskDefinition"]
      Resource  = ["*"]
      Condition = local.cond_region
    },
    {
      Sid       = "ServiceDiscoveryTaggedResources"
      Effect    = "Allow"
      Action    = ["servicediscovery:DeleteService", "servicediscovery:DeleteNamespace", "servicediscovery:DeregisterInstance"]
      Resource  = ["*"]
      Condition = local.cond_region_and_tag
    },
    # Deleting a Cloud Map private DNS namespace deletes its Route 53 hosted zone with the caller's
    # credentials (phase-11 D-05 Q-b). Route 53 is global (no Region condition) and the zone has no
    # name or tag the policy can use: accepted residual, see the README security section.
    {
      Sid      = "Route53ZonesForCloudMap"
      Effect   = "Allow"
      Action   = ["route53:GetHostedZone", "route53:DeleteHostedZone"]
      Resource = [local.arn_route53_zones]
    },
    {
      Sid      = "Route53ListZonesNoResourceLevelSupport"
      Effect   = "Allow"
      Action   = ["route53:ListHostedZonesByName"]
      Resource = ["*"]
    },
    {
      Sid       = "AutoscalingNoResourceLevelSupport"
      Effect    = "Allow"
      Action    = ["application-autoscaling:DeleteScalingPolicy", "application-autoscaling:DeregisterScalableTarget"]
      Resource  = ["*"]
      Condition = local.cond_region
    },
  ]

  cleanup_services_statements = [
    {
      Sid      = "StateMachineOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["states:DeleteStateMachine"]
      Resource = [local.arn_sm]
    },
    # Deleting a state machine with a logging_configuration removes its log delivery with the
    # caller's credentials (phase-14 D-12, 14-I5). No resource-level support; Region bound; reads
    # and the one delete only. The provider deletes no versions or aliases first (none exist).
    {
      Sid       = "StateMachineLogDeliveryNoResourceLevelSupport"
      Effect    = "Allow"
      Action    = ["logs:DeleteLogDelivery", "logs:GetLogDelivery", "logs:ListLogDeliveries"]
      Resource  = ["*"]
      Condition = local.cond_region
    },
    {
      Sid    = "NeptuneThroughRdsOfThisEnvironment"
      Effect = "Allow"
      Action = [
        "rds:DeleteDBCluster",
        "rds:DeleteDBInstance",
        "rds:DeleteDBSubnetGroup",
        "rds:DeleteDBClusterParameterGroup",
        "rds:ModifyDBCluster",
        "rds:ModifyDBInstance",
        "rds:ModifyDBSubnetGroup",
        "rds:ModifyDBClusterParameterGroup",
        "rds:RemoveRoleFromDBCluster",
        "rds:CreateDBClusterSnapshot",
        "rds:DeleteDBClusterSnapshot",
        "rds:AddTagsToResource",
      ]
      Resource = [
        local.arn_rds_cluster,
        local.arn_rds_db,
        local.arn_rds_subgrp,
        local.arn_rds_cluster_pg,
        local.arn_rds_cluster_snp,
      ]
    },
    # Phase 15 D-03: the stack owns the ECS Container Insights performance log group of its cluster
    # (/aws/ecs/containerinsights/<cluster>/performance, modules/ecs) when Container Insights is
    # enabled for an experiment session; it is deleted with the stack, and only this environment's
    # cluster names match.
    {
      Sid      = "LogGroupsOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["logs:DeleteLogGroup", "logs:DeleteLogStream", "logs:DeleteRetentionPolicy", "logs:DisassociateKmsKey"]
      Resource = concat(local.arn_log_groups, local.arn_log_group_all, local.arn_insights_log_groups)
    },
    {
      Sid      = "AlarmsOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["cloudwatch:DeleteAlarms"]
      Resource = local.arn_alarms
    },
    {
      Sid      = "DashboardsOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["cloudwatch:DeleteDashboards"]
      Resource = [local.arn_dashboards]
    },
    {
      Sid      = "TopicsOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["sns:DeleteTopic", "sns:Unsubscribe"]
      Resource = [local.arn_topic]
    },
    # Transient EMR clusters: terminate only clusters tagged for this environment.
    {
      Sid       = "TerminateTaggedEmrClusters"
      Effect    = "Allow"
      Action    = ["elasticmapreduce:TerminateJobFlows", "elasticmapreduce:DescribeCluster", "elasticmapreduce:ListInstanceGroups", "elasticmapreduce:ListInstances", "elasticmapreduce:ListSteps"]
      Resource  = [local.arn_emr_clusters]
      Condition = local.cond_tag
    },
    # Phase 15 D-01 item 12: cleanup.sh stops a RUNNING pipeline execution (named by the human) and
    # lists executions to prove none is running; a protected cluster must be unprotected before it
    # can be terminated. Execution ARNs carry the state machine name, so the name scope holds.
    {
      Sid    = "PipelineExecutionsOfThisEnvironment"
      Effect = "Allow"
      Action = ["states:StopExecution", "states:ListExecutions"]
      Resource = [
        local.arn_sm,
        "arn:${local.partition}:states:${var.region}:${local.account_id}:execution:${local.prefix}-*:*",
      ]
    },
    {
      Sid       = "UnprotectTaggedEmrClusters"
      Effect    = "Allow"
      Action    = ["elasticmapreduce:SetTerminationProtection"]
      Resource  = [local.arn_emr_clusters]
      Condition = local.cond_tag
    },
    {
      Sid       = "EmrSecurityConfigurationNoResourceLevelSupport"
      Effect    = "Allow"
      Action    = ["elasticmapreduce:DeleteSecurityConfiguration"]
      Resource  = ["*"]
      Condition = local.cond_region
    },
  ]

  cleanup_stores_statements = [
    # Buckets: delete, empty (versions and multipart uploads) and the Put* actions the AWS provider
    # uses to DELETE bucket sub-resources (public access block, ownership controls, encryption,
    # lifecycle, logging and versioning are removed through their s3:Put* actions).
    {
      Sid    = "BucketsOfThisEnvironment"
      Effect = "Allow"
      Action = [
        "s3:DeleteBucket",
        "s3:DeleteBucketPolicy",
        "s3:PutBucketPolicy",
        "s3:PutBucketVersioning",
        "s3:PutBucketPublicAccessBlock",
        "s3:PutBucketOwnershipControls",
        "s3:PutBucketLogging",
        "s3:PutLifecycleConfiguration",
        "s3:PutEncryptionConfiguration",
        "s3:ListBucketVersions",
        "s3:ListBucketMultipartUploads",
      ]
      Resource = [local.arn_s3_buckets]
    },
    {
      Sid    = "ObjectsOfThisEnvironment"
      Effect = "Allow"
      Action = [
        "s3:GetObject",
        "s3:GetObjectTagging",
        "s3:GetObjectLegalHold",
        "s3:GetObjectRetention",
        "s3:DeleteObject",
        "s3:DeleteObjectVersion",
        "s3:AbortMultipartUpload",
      ]
      Resource = ["${local.arn_s3_buckets}/*"]
    },
    # Defence in depth (review-1 n1): the state bucket is created by this bootstrap and its name may
    # not start with scholarchain-dev- or scholarchain-staging-; its bucket-level settings are
    # never changeable here (objects of this environment's key prefix stay readable and writable
    # through refresh-read).
    {
      Sid      = "ProtectStateBucket"
      Effect   = "Deny"
      Action   = ["s3:DeleteBucket", "s3:DeleteBucketPolicy", "s3:PutBucketPolicy", "s3:PutBucketVersioning", "s3:PutBucketPublicAccessBlock", "s3:PutBucketOwnershipControls", "s3:PutBucketLogging", "s3:PutLifecycleConfiguration", "s3:PutEncryptionConfiguration"]
      Resource = [local.arn_state_bucket]
    },
    {
      Sid      = "TablesOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["dynamodb:DeleteTable", "dynamodb:UpdateTable"]
      Resource = [local.arn_table]
    },
    {
      Sid      = "QueuesOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["sqs:DeleteQueue", "sqs:SetQueueAttributes"]
      Resource = [local.arn_queue]
    },
    {
      Sid      = "RepositoryOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["ecr:DeleteRepository", "ecr:BatchDeleteImage", "ecr:DeleteLifecyclePolicy"]
      Resource = [local.arn_repo]
    },
    {
      Sid      = "VectorsOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["s3vectors:DeleteVectorBucket", "s3vectors:DeleteIndex"]
      Resource = [local.arn_vector, "${local.arn_vector}/index/*"]
    },
    {
      Sid      = "SecretsOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["secretsmanager:DeleteSecret"]
      Resource = [local.arn_secret]
    },
    # Keys: scheduling deletion needs the Environment tag on the key. Decrypt is for the refresh of
    # SSE-KMS objects (the emr-code bootstrap object); it is tag-scoped as well.
    {
      Sid       = "ScheduleDeletionOfTaggedKeys"
      Effect    = "Allow"
      Action    = ["kms:ScheduleKeyDeletion", "kms:Decrypt", "kms:DescribeKey"]
      Resource  = [local.arn_key]
      Condition = local.cond_tag
    },
    {
      Sid      = "DeleteAliasOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["kms:DeleteAlias"]
      Resource = [local.arn_alias]
    },
    {
      Sid       = "DeleteAliasTargetKeysOfThisEnvironment"
      Effect    = "Allow"
      Action    = ["kms:DeleteAlias"]
      Resource  = [local.arn_key]
      Condition = local.cond_tag
    },
  ]

  cleanup_iam_statements = [
    {
      Sid    = "DeleteRolesAndProfilesOfThisEnvironment"
      Effect = "Allow"
      Action = [
        "iam:DeleteRole",
        "iam:DeleteRolePolicy",
        "iam:DetachRolePolicy",
        "iam:RemoveRoleFromInstanceProfile",
        "iam:DeleteInstanceProfile",
      ]
      Resource = [local.arn_role, local.arn_profile]
    },
    # Even the cleanup role cannot delete or alter the two Terraform identities (re-bootstrap is a
    # human step) or the boundary.
    {
      Sid    = "ProtectTerraformIdentities"
      Effect = "Deny"
      Action = [
        "iam:DeleteRole",
        "iam:DeleteRolePolicy",
        "iam:DetachRolePolicy",
        "iam:PutRolePolicy",
        "iam:UpdateAssumeRolePolicy",
      ]
      Resource = local.arn_tf_roles
    },
    {
      Sid      = "ProtectTheBoundary"
      Effect   = "Deny"
      Action   = ["iam:CreatePolicyVersion", "iam:SetDefaultPolicyVersion", "iam:DeletePolicy", "iam:DeletePolicyVersion"]
      Resource = [local.arn_boundary]
    },
  ]

  # Phase-14 14-I9: scripts/cleanup.sh apply runs its after-inventory (do_report_core) in the SAME
  # session, i.e. as tf-cleanup, also when terraform fails. Without these reads the tagged-
  # resources, hosted-zones and log-groups sections were UNKNOWN (ops-read already holds them; the
  # standalone `report` step runs as ops-read). Read-only: the ops-read inventory statements plus
  # the two ECR reads of the ecr-repository section. No write, no delete, no object read.
  cleanup_inventory_statements = concat(local.ops_inventory_statements, [
    {
      Sid       = "InventoryEcrDescribeRepositories"
      Effect    = "Allow"
      Action    = ["ecr:DescribeRepositories"]
      Resource  = ["*"]
      Condition = local.cond_region
    },
    {
      Sid      = "InventoryEcrImagesOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["ecr:DescribeImages", "ecr:ListImages"]
      Resource = [local.arn_repo]
    },
  ])

  # The state backend (phase-13 D-02 item 14, D-03 item 6) must outlive every stack cleanup. These
  # explicit Denies are defence in depth on top of the Allow scoping: the state bucket name cannot
  # match scholarchain-<env>-* (variable validation), the state key carries Environment=shared so
  # no tag-scoped Allow reaches it, and the bootstrap state objects live under bootstrap/.
  cleanup_protect_state_statements = [
    {
      Sid      = "ProtectBootstrapStateObjects"
      Effect   = "Deny"
      Action   = ["s3:*"]
      Resource = [local.arn_state_boot]
    },
    {
      Sid       = "ProtectStateKey"
      Effect    = "Deny"
      Action    = ["kms:ScheduleKeyDeletion", "kms:DisableKey", "kms:PutKeyPolicy", "kms:TagResource", "kms:UntagResource"]
      Resource  = [local.arn_key]
      Condition = { StringEquals = { "aws:ResourceTag/Environment" = local.state_key_tag } }
    },
    {
      Sid      = "ProtectStateKeyAlias"
      Effect   = "Deny"
      Action   = ["kms:DeleteAlias", "kms:UpdateAlias"]
      Resource = [local.arn_state_alias]
    },
  ]
}

# ---------------------------------------------------------------------------------------------
# Policies, roles, attachments.
# ---------------------------------------------------------------------------------------------

locals {
  apply_policies = {
    refresh-read    = data.aws_iam_policy_document.refresh_read_with_state.json
    network-compute = data.aws_iam_policy_document.apply_network_compute.json
    data            = data.aws_iam_policy_document.apply_data.json
    iam-scoped      = local.apply_iam_policy
    lifecycle       = jsonencode({ Version = "2012-10-17", Statement = local.apply_lifecycle_statements })
    neptune-restore = jsonencode({ Version = "2012-10-17", Statement = local.apply_restore_statements })
  }
  cleanup_policies = {
    refresh-read   = data.aws_iam_policy_document.refresh_read_with_state.json
    delete-network = jsonencode({ Version = "2012-10-17", Statement = local.cleanup_network_statements })
    delete-service = jsonencode({ Version = "2012-10-17", Statement = local.cleanup_services_statements })
    delete-stores  = jsonencode({ Version = "2012-10-17", Statement = local.cleanup_stores_statements })
    delete-iam     = jsonencode({ Version = "2012-10-17", Statement = concat(local.cleanup_iam_statements, local.cleanup_protect_state_statements) })
    inventory      = jsonencode({ Version = "2012-10-17", Statement = local.cleanup_inventory_statements })
  }
}

resource "aws_iam_policy" "boundary" {
  name        = "${local.prefix}-stack-boundary"
  description = "Permissions boundary of every IAM role of the ${var.environment} stack (phase-11 D-04 M1). Only the human changes it."
  policy      = local.boundary_policy
}

resource "aws_iam_role" "apply" {
  name                 = "${local.prefix}-tf-apply"
  description          = "Terraform apply for ${var.environment}: create and update, plus only the replacement deletes of the lifecycle policy part (security configuration, scaling target/policy, alarms) and no store delete, no secret values (contract 7.5)"
  assume_role_policy   = local.sso_trust_policy
  max_session_duration = var.session_seconds
}

resource "aws_iam_policy" "apply" {
  for_each = local.apply_policies

  name        = "${local.prefix}-tf-apply-${each.key}"
  description = "Terraform apply role policy part: ${each.key}"
  policy      = each.value
}

resource "aws_iam_role_policy_attachment" "apply" {
  for_each = aws_iam_policy.apply

  role       = aws_iam_role.apply.name
  policy_arn = each.value.arn
}

resource "aws_iam_role" "cleanup" {
  name                 = "${local.prefix}-tf-cleanup"
  description          = "Terraform cleanup for ${var.environment}: the only delete identity; same Identity Center-only trust as the other roles (contract 7.5, phase-13 D-02 item 3)"
  assume_role_policy   = local.sso_trust_policy
  max_session_duration = var.session_seconds
}

resource "aws_iam_policy" "cleanup" {
  for_each = local.cleanup_policies

  name        = "${local.prefix}-tf-cleanup-${each.key}"
  description = "Terraform cleanup role policy part: ${each.key}"
  policy      = each.value
}

resource "aws_iam_role_policy_attachment" "cleanup" {
  for_each = aws_iam_policy.cleanup

  role       = aws_iam_role.cleanup.name
  policy_arn = each.value.arn
}

# ---------------------------------------------------------------------------------------------
# Plan role (phase-12 D-03 item 5): read plus plan permissions only. Trusts only the human's
# Identity Center role. scripts/plan.sh and scripts/rollback.sh run under it.
# ---------------------------------------------------------------------------------------------

resource "aws_iam_role" "plan" {
  name                 = "${local.prefix}-tf-plan"
  description          = "Terraform plan for ${var.environment}: read and plan only, no resource writes (phase-12 D-03 item 5)"
  assume_role_policy   = local.sso_trust_policy
  max_session_duration = var.session_seconds
}

resource "aws_iam_policy" "plan" {
  for_each = local.plan_policies

  name        = "${local.prefix}-tf-plan-${each.key}"
  description = "Terraform plan role policy part: ${each.key}"
  policy      = each.value
}

resource "aws_iam_role_policy_attachment" "plan" {
  for_each = aws_iam_policy.plan

  role       = aws_iam_role.plan.name
  policy_arn = each.value.arn
}

# ---------------------------------------------------------------------------------------------
# Read-only operations role (phase-12 D-03 item 5): scripts/deploy.sh verify, scripts/cleanup.sh
# inventory and report, scripts/rollback.sh list. Trusts only the human's Identity Center role.
# ---------------------------------------------------------------------------------------------

resource "aws_iam_role" "ops_read" {
  name                 = "${local.prefix}-ops-read"
  description          = "Read-only verify and inventory for ${var.environment} (phase-12 D-03 item 5): describe, get and list only"
  assume_role_policy   = local.sso_trust_policy
  max_session_duration = var.session_seconds
}

resource "aws_iam_policy" "ops_read" {
  for_each = local.ops_policies

  name        = "${local.prefix}-ops-read-${each.key}"
  description = "Read-only operations role policy part: ${each.key}"
  policy      = each.value
}

resource "aws_iam_role_policy_attachment" "ops_read" {
  for_each = aws_iam_policy.ops_read

  role       = aws_iam_role.ops_read.name
  policy_arn = each.value.arn
}
