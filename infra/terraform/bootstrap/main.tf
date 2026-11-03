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
#   scholarchain-<env>-tf-cleanup  the only identity with delete actions. Every delete is scoped to
#                                  this environment: by the aws:ResourceTag/Environment tag where
#                                  the service evaluates it, else by scholarchain-<env>-* name ARNs
#                                  (table in the 12b-R1 report). Assumed with MFA, by principals the
#                                  human lists. scripts/cleanup.sh uses it only after the resource
#                                  inventory and the human's explicit confirmation.
#
# Both roles may read and write this environment's Terraform state objects (a key prefix of the
# human-created state bucket). The policies are customer-managed policies split by concern to stay
# below the 6144-character policy limit; tests/boundary.tftest.hcl measures the boundary.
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
    Contract    = "integration-contract-v1"
  }
}

provider "aws" {
  region = var.region

  allowed_account_ids = var.allowed_account_id == null ? null : [var.allowed_account_id]

  default_tags {
    tags = local.required_tags
  }
}

data "aws_caller_identity" "current" {}
data "aws_partition" "current" {}

locals {
  account_id = data.aws_caller_identity.current.account_id
  partition  = data.aws_partition.current.partition
  env        = var.environment
  prefix     = "scholarchain-${var.environment}"

  # The project budget (account level, one for the whole project) is created by the dev root.
  manages_budget = var.manages_project_budget == null ? var.environment == "dev" : var.manages_project_budget

  # ARN builders.
  arn_s3_buckets = "arn:${local.partition}:s3:::${local.prefix}-*"
  arn_role       = "arn:${local.partition}:iam::${local.account_id}:role/${local.prefix}-*"
  arn_profile    = "arn:${local.partition}:iam::${local.account_id}:instance-profile/${local.prefix}-*"
  arn_boundary   = "arn:${local.partition}:iam::${local.account_id}:policy/${local.prefix}-stack-boundary"
  arn_tf_roles = [
    "arn:${local.partition}:iam::${local.account_id}:role/${local.prefix}-tf-apply",
    "arn:${local.partition}:iam::${local.account_id}:role/${local.prefix}-tf-cleanup",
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
  arn_route53_zones = "arn:${local.partition}:route53:::hostedzone/*"
  arn_vector        = "arn:${local.partition}:s3vectors:${var.region}:${local.account_id}:bucket/${local.prefix}-*"
  arn_key           = "arn:${local.partition}:kms:${var.region}:${local.account_id}:key/*"
  arn_alias         = "arn:${local.partition}:kms:${var.region}:${local.account_id}:alias/scholarchain-${local.env}"
  arn_state_bucket  = "arn:${local.partition}:s3:::${var.state_bucket_name}"
  arn_state         = "arn:${local.partition}:s3:::${var.state_bucket_name}/${local.env}/*"
  arn_budget        = "arn:${local.partition}:budgets::${local.account_id}:budget/scholarchain-project-budget"
  arn_ami           = "arn:${local.partition}:ssm:${var.region}::parameter/aws/service/ami-amazon-linux-latest/*"

  # Name-scoped ARNs for services whose actions cannot be scoped by tag (or whose tag support is
  # not documented). Every stack resource name starts with scholarchain-<env>-.
  arn_rds_cluster     = "arn:${local.partition}:rds:${var.region}:${local.account_id}:cluster:${local.prefix}-*"
  arn_rds_db          = "arn:${local.partition}:rds:${var.region}:${local.account_id}:db:${local.prefix}-*"
  arn_rds_subgrp      = "arn:${local.partition}:rds:${var.region}:${local.account_id}:subgrp:${local.prefix}-*"
  arn_rds_cluster_pg  = "arn:${local.partition}:rds:${var.region}:${local.account_id}:cluster-pg:${local.prefix}-*"
  arn_rds_cluster_snp = "arn:${local.partition}:rds:${var.region}:${local.account_id}:cluster-snapshot:${local.prefix}-*"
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
  arn_alarms        = ["arn:${local.partition}:cloudwatch:${var.region}:${local.account_id}:alarm:${local.prefix}-*", "arn:${local.partition}:cloudwatch:${var.region}:${local.account_id}:alarm:TargetTracking-service/${local.prefix}-*"]
  arn_dashboards    = "arn:${local.partition}:cloudwatch::${local.account_id}:dashboard/${local.prefix}-*"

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
# Trust policies.
# ---------------------------------------------------------------------------------------------

data "aws_iam_policy_document" "apply_assume" {
  statement {
    sid     = "TrustedApplyPrincipals"
    effect  = "Allow"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "AWS"
      identifiers = var.apply_trusted_principal_arns
    }
  }
}

data "aws_iam_policy_document" "cleanup_assume" {
  statement {
    sid     = "TrustedCleanupPrincipalsWithMfa"
    effect  = "Allow"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "AWS"
      identifiers = var.cleanup_trusted_principal_arns
    }
    condition {
      test     = "Bool"
      variable = "aws:MultiFactorAuthPresent"
      values   = ["true"]
    }
  }
}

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
      Action   = ["s3vectors:GetIndex", "s3vectors:QueryVectors", "s3vectors:GetVectors", "s3vectors:PutVectors", "s3vectors:ListVectors"]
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
      Sid       = "EmrLaunch"
      Effect    = "Allow"
      Action    = ["elasticmapreduce:RunJobFlow"]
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
      Resource = [local.arn_state_bucket, "${local.arn_state_bucket}/*"]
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
      "budgets:ViewBudget",
      "budgets:ListTagsForResource",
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

  statement {
    sid       = "ReadAmiParameter"
    effect    = "Allow"
    actions   = ["ssm:GetParameter"]
    resources = [local.arn_ami]
  }

  statement {
    sid       = "ReadWriteThisEnvironmentState"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:PutObject"]
    resources = [local.arn_state]
  }

  statement {
    sid       = "StateLockfile"
    effect    = "Allow"
    actions   = ["s3:DeleteObject"]
    resources = ["${local.arn_state}.tflock"]
  }

  statement {
    sid       = "ListStateBucket"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [local.arn_state_bucket]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["${local.env}/*"]
    }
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

  statement {
    sid    = "PipelineEmrConfigurationAndStateMachine"
    effect = "Allow"
    actions = [
      "elasticmapreduce:CreateSecurityConfiguration",
      "states:CreateStateMachine",
      "states:UpdateStateMachine",
      "states:TagResource",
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

  dynamic "statement" {
    for_each = local.manages_budget ? [1] : []
    content {
      sid       = "ProjectBudget"
      effect    = "Allow"
      actions   = ["budgets:ModifyBudget", "budgets:TagResource"]
      resources = [local.arn_budget]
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

  # The state bucket is human-created and may share the name prefix: its bucket-level settings are
  # never changeable through this role.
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
  # have no Environment tag at all (for example a customer-managed state bucket key) remain
  # taggable: accepted residual (D-05 item 3, "staging is never applied in this account").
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
        "ecs:DeregisterTaskDefinition",
        "ecs:DeleteTaskDefinitions",
      ]
      Resource = [local.arn_ecs_cluster, local.arn_ecs_service, local.arn_ecs_task, local.arn_ecs_taskdef]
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
    {
      Sid      = "LogGroupsOfThisEnvironment"
      Effect   = "Allow"
      Action   = ["logs:DeleteLogGroup", "logs:DeleteLogStream", "logs:DeleteRetentionPolicy", "logs:DisassociateKmsKey"]
      Resource = concat(local.arn_log_groups, local.arn_log_group_all)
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
    # The state bucket is human-created and may share the name prefix: its bucket-level settings are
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

  # The project budget is deleted with the dev root (M3). ModifyBudget is the action that covers
  # create, update and delete of a budget.
  cleanup_budget_statements = local.manages_budget ? [
    {
      Sid      = "ProjectBudgetOfTheDevRoot"
      Effect   = "Allow"
      Action   = ["budgets:ModifyBudget", "budgets:ViewBudget"]
      Resource = [local.arn_budget]
    },
  ] : []

  cleanup_stores_all = concat(local.cleanup_stores_statements, local.cleanup_budget_statements)
}

# ---------------------------------------------------------------------------------------------
# Policies, roles, attachments.
# ---------------------------------------------------------------------------------------------

locals {
  apply_policies = {
    refresh-read    = data.aws_iam_policy_document.refresh_read.json
    network-compute = data.aws_iam_policy_document.apply_network_compute.json
    data            = data.aws_iam_policy_document.apply_data.json
    iam-scoped      = local.apply_iam_policy
  }
  cleanup_policies = {
    refresh-read   = data.aws_iam_policy_document.refresh_read.json
    delete-network = jsonencode({ Version = "2012-10-17", Statement = local.cleanup_network_statements })
    delete-service = jsonencode({ Version = "2012-10-17", Statement = local.cleanup_services_statements })
    delete-stores  = jsonencode({ Version = "2012-10-17", Statement = local.cleanup_stores_all })
    delete-iam     = jsonencode({ Version = "2012-10-17", Statement = local.cleanup_iam_statements })
  }
}

resource "aws_iam_policy" "boundary" {
  name        = "${local.prefix}-stack-boundary"
  description = "Permissions boundary of every IAM role of the ${var.environment} stack (phase-11 D-04 M1). Only the human changes it."
  policy      = local.boundary_policy
}

resource "aws_iam_role" "apply" {
  name                 = "${local.prefix}-tf-apply"
  description          = "Terraform apply for ${var.environment}: create and update only, no deletes, no secret values (contract 7.5)"
  assume_role_policy   = data.aws_iam_policy_document.apply_assume.json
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
  description          = "Terraform cleanup for ${var.environment}: the only delete identity; MFA required (contract 7.5)"
  assume_role_policy   = data.aws_iam_policy_document.cleanup_assume.json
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
