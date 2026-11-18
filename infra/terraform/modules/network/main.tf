# Network: one VPC in two Availability Zones with private application and private data subnets.
#
# Design: there is NO internet gateway, NO NAT gateway and NO public subnet. The only ingress
# component is an INTERNAL Application Load Balancer in the private application subnets
# (phase-11 D-03 item 1). All AWS API traffic from tasks and EMR goes through VPC endpoints:
# gateway endpoints for S3 and DynamoDB, interface endpoints for the services listed in
# var.interface_endpoint_services (plus the SSM trio when demo access is enabled). Interface
# endpoints are the main hourly cost of this module; var.endpoint_az_count places them in one
# Availability Zone (dev) or two (staging).
# Security groups are chained by role: a rule names another security group, never a broad CIDR.
# Every endpoint carries a policy that limits it to principals of this account (and, for S3 and
# DynamoDB, to this environment's resources).

terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.71.0"
    }
  }
}

data "aws_availability_zones" "available" {
  #checkov:skip=CKV_AWS_394: only the first two sorted zones are used and zone names are append-only in us-east-1, so a new zone cannot change the used set; the used zones are visible in every plan
  state = "available"

  filter {
    name   = "opt-in-status"
    values = ["opt-in-not-required"]
  }
}

data "aws_caller_identity" "current" {}
data "aws_partition" "current" {}

locals {
  azs        = slice(sort(data.aws_availability_zones.available.names), 0, 2)
  account_id = data.aws_caller_identity.current.account_id
  partition  = data.aws_partition.current.partition

  app_subnet_cidrs  = [for i in range(2) : cidrsubnet(var.vpc_cidr, 8, i)]
  data_subnet_cidrs = [for i in range(2) : cidrsubnet(var.vpc_cidr, 8, 10 + i)]

  # Tag required by the AmazonEMRServicePolicy_v2 managed policy on the subnets and security
  # groups an EMR cluster uses (EMR management guide, "Tagging resources to use managed policies").
  emr_tag = { "for-use-with-amazon-emr-managed-policies" = "true" }

  # Job output prefixes (curated/, graph/ in the curated bucket; logs/ in the artifact bucket) of
  # this environment and run scope. Bucket names are scholarchain-<env>-*, as in the other
  # statements of the S3 endpoint policy.
  job_output_object_arns = [
    "arn:${local.partition}:s3:::scholarchain-${var.environment}-*/curated/env=${var.environment}/*",
    "arn:${local.partition}:s3:::scholarchain-${var.environment}-*/graph/env=${var.environment}/scope=${var.run_scope}/*",
    "arn:${local.partition}:s3:::scholarchain-${var.environment}-*/logs/env=${var.environment}/scope=${var.run_scope}/*",
  ]

  interface_services = toset(concat(
    var.interface_endpoint_services,
    var.enable_demo_access ? ["ssm", "ssmmessages", "ec2messages"] : [],
  ))
}

resource "aws_vpc" "this" {
  cidr_block           = var.vpc_cidr
  enable_dns_support   = true
  enable_dns_hostnames = true

  tags = {
    Name = "${var.name_prefix}-vpc"
  }
}

# The default security group is emptied so that nothing can use it by accident.
resource "aws_default_security_group" "this" {
  vpc_id = aws_vpc.this.id

  tags = {
    Name = "${var.name_prefix}-default-deny"
  }
}

resource "aws_subnet" "app" {
  count = 2

  vpc_id                  = aws_vpc.this.id
  availability_zone       = local.azs[count.index]
  cidr_block              = local.app_subnet_cidrs[count.index]
  map_public_ip_on_launch = false

  tags = merge(local.emr_tag, {
    Name = "${var.name_prefix}-app-${local.azs[count.index]}"
    Tier = "private-app"
  })
}

resource "aws_subnet" "data" {
  count = 2

  vpc_id                  = aws_vpc.this.id
  availability_zone       = local.azs[count.index]
  cidr_block              = local.data_subnet_cidrs[count.index]
  map_public_ip_on_launch = false

  tags = {
    Name = "${var.name_prefix}-data-${local.azs[count.index]}"
    Tier = "private-data"
  }
}

resource "aws_route_table" "app" {
  vpc_id = aws_vpc.this.id

  tags = {
    Name = "${var.name_prefix}-app"
  }
}

resource "aws_route_table" "data" {
  vpc_id = aws_vpc.this.id

  tags = {
    Name = "${var.name_prefix}-data"
  }
}

resource "aws_route_table_association" "app" {
  count = 2

  subnet_id      = aws_subnet.app[count.index].id
  route_table_id = aws_route_table.app.id
}

resource "aws_route_table_association" "data" {
  count = 2

  subnet_id      = aws_subnet.data[count.index].id
  route_table_id = aws_route_table.data.id
}

# ---------------------------------------------------------------------------------------------
# VPC flow logs (rejected and accepted traffic metadata) to an encrypted log group.
# ---------------------------------------------------------------------------------------------

resource "aws_cloudwatch_log_group" "flow" {
  #checkov:skip=CKV_AWS_338: flow-log retention is var.log_retention_days (30 by default) for cost in a course environment; raise it by variable for a longer-lived environment
  name              = "/scholarchain/${var.environment}/vpc-flow"
  retention_in_days = var.log_retention_days
  kms_key_id        = var.kms_key_arn
}

data "aws_iam_policy_document" "flow_assume" {
  statement {
    sid     = "FlowLogsAssume"
    effect  = "Allow"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["vpc-flow-logs.amazonaws.com"]
    }
  }
}

data "aws_iam_policy_document" "flow_write" {
  statement {
    sid    = "WriteFlowLogs"
    effect = "Allow"
    actions = [
      "logs:CreateLogStream",
      "logs:PutLogEvents",
      "logs:DescribeLogStreams",
    ]
    resources = ["${aws_cloudwatch_log_group.flow.arn}:*"]
  }
}

resource "aws_iam_role" "flow" {
  name                 = "${var.name_prefix}-vpc-flow-logs"
  assume_role_policy   = data.aws_iam_policy_document.flow_assume.json
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy" "flow" {
  name   = "write-flow-logs"
  role   = aws_iam_role.flow.id
  policy = data.aws_iam_policy_document.flow_write.json
}

resource "aws_flow_log" "this" {
  vpc_id               = aws_vpc.this.id
  traffic_type         = "ALL"
  log_destination_type = "cloud-watch-logs"
  log_destination      = aws_cloudwatch_log_group.flow.arn
  iam_role_arn         = aws_iam_role.flow.arn
}

# ---------------------------------------------------------------------------------------------
# Security groups chained by role.
# ---------------------------------------------------------------------------------------------

resource "aws_security_group" "api" {
  #checkov:skip=CKV2_AWS_5: attached to ECS services, tasks, Neptune, the ALB or EMR in other modules (the group ID crosses a module boundary that the checkov graph does not follow)
  name        = "${var.name_prefix}-api"
  description = "ECS api service tasks"
  vpc_id      = aws_vpc.this.id

  tags = {
    Name = "${var.name_prefix}-api"
  }
}

resource "aws_security_group" "worker" {
  #checkov:skip=CKV2_AWS_5: attached to ECS services, tasks, Neptune, the ALB or EMR in other modules (the group ID crosses a module boundary that the checkov graph does not follow)
  name        = "${var.name_prefix}-worker"
  description = "ECS embedding-worker service tasks"
  vpc_id      = aws_vpc.this.id

  tags = {
    Name = "${var.name_prefix}-worker"
  }
}

resource "aws_security_group" "loader" {
  #checkov:skip=CKV2_AWS_5: attached to ECS services, tasks, Neptune, the ALB or EMR in other modules (the group ID crosses a module boundary that the checkov graph does not follow)
  name        = "${var.name_prefix}-loader"
  description = "Loader one-off ECS tasks (graph, run and vector loaders)"
  vpc_id      = aws_vpc.this.id

  tags = {
    Name = "${var.name_prefix}-loader"
  }
}

resource "aws_security_group" "neptune" {
  #checkov:skip=CKV2_AWS_5: attached to ECS services, tasks, Neptune, the ALB or EMR in other modules (the group ID crosses a module boundary that the checkov graph does not follow)
  name        = "${var.name_prefix}-neptune"
  description = "Neptune cluster; reachable only from the api and loader security groups"
  vpc_id      = aws_vpc.this.id

  tags = {
    Name = "${var.name_prefix}-neptune"
  }
}

resource "aws_security_group" "endpoints" {
  #checkov:skip=CKV2_AWS_5: attached to ECS services, tasks, Neptune, the ALB or EMR in other modules (the group ID crosses a module boundary that the checkov graph does not follow)
  name        = "${var.name_prefix}-endpoints"
  description = "Interface VPC endpoints; reachable only from the task, client and EMR security groups"
  vpc_id      = aws_vpc.this.id

  tags = {
    Name = "${var.name_prefix}-endpoints"
  }
}

resource "aws_security_group" "alb" {
  #checkov:skip=CKV2_AWS_5: attached to ECS services, tasks, Neptune, the ALB or EMR in other modules (the group ID crosses a module boundary that the checkov graph does not follow)
  name        = "${var.name_prefix}-alb"
  description = "Internal application load balancer; reachable only from the client security group"
  vpc_id      = aws_vpc.this.id

  tags = {
    Name = "${var.name_prefix}-alb"
  }
}

resource "aws_security_group" "client" {
  #checkov:skip=CKV2_AWS_5: attached to ECS services, tasks, Neptune, the ALB or EMR in other modules (the group ID crosses a module boundary that the checkov graph does not follow)
  name        = "${var.name_prefix}-client"
  description = "In-VPC API clients: the SSM demo-access host and the Phase 15 load-generator tasks"
  vpc_id      = aws_vpc.this.id

  tags = {
    Name = "${var.name_prefix}-client"
  }
}

resource "aws_security_group" "emr_service" {
  #checkov:skip=CKV2_AWS_5: attached to ECS services, tasks, Neptune, the ALB or EMR in other modules (the group ID crosses a module boundary that the checkov graph does not follow)
  name        = "${var.name_prefix}-emr-service"
  description = "EMR service access (private subnet clusters)"
  vpc_id      = aws_vpc.this.id

  # EMR adds its own rules to the managed groups at launch; revoke them on delete so the group can
  # be destroyed after a cluster ran (a dependent rule otherwise blocks DeleteSecurityGroup).
  revoke_rules_on_delete = true

  tags = merge(local.emr_tag, {
    Name = "${var.name_prefix}-emr-service"
  })
}

resource "aws_security_group" "emr_master" {
  #checkov:skip=CKV2_AWS_5: attached to ECS services, tasks, Neptune, the ALB or EMR in other modules (the group ID crosses a module boundary that the checkov graph does not follow)
  name        = "${var.name_prefix}-emr-master"
  description = "EMR primary node"
  vpc_id      = aws_vpc.this.id

  revoke_rules_on_delete = true

  tags = merge(local.emr_tag, {
    Name = "${var.name_prefix}-emr-master"
  })
}

resource "aws_security_group" "emr_core" {
  #checkov:skip=CKV2_AWS_5: attached to ECS services, tasks, Neptune, the ALB or EMR in other modules (the group ID crosses a module boundary that the checkov graph does not follow)
  name        = "${var.name_prefix}-emr-core"
  description = "EMR core and task nodes"
  vpc_id      = aws_vpc.this.id

  revoke_rules_on_delete = true

  tags = merge(local.emr_tag, {
    Name = "${var.name_prefix}-emr-core"
  })
}

locals {
  task_sgs = {
    api    = aws_security_group.api.id
    worker = aws_security_group.worker.id
    loader = aws_security_group.loader.id
  }
  neptune_clients = {
    api    = aws_security_group.api.id
    loader = aws_security_group.loader.id
  }
  # Everything that calls AWS APIs through the interface endpoints.
  endpoint_clients = merge(local.task_sgs, {
    client     = aws_security_group.client.id
    emr_master = aws_security_group.emr_master.id
    emr_core   = aws_security_group.emr_core.id
  })
  # Everything that reaches S3 and DynamoDB through the gateway endpoints.
  gateway_clients = merge(local.task_sgs, {
    emr_master = aws_security_group.emr_master.id
    emr_core   = aws_security_group.emr_core.id
  })
}

# Clients -> interface endpoints (HTTPS).
resource "aws_vpc_security_group_ingress_rule" "endpoints_from_clients" {
  for_each = local.endpoint_clients

  security_group_id            = aws_security_group.endpoints.id
  referenced_security_group_id = each.value
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
  description                  = "HTTPS from ${each.key}"
}

resource "aws_vpc_security_group_egress_rule" "clients_to_endpoints" {
  for_each = local.endpoint_clients

  security_group_id            = each.value
  referenced_security_group_id = aws_security_group.endpoints.id
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
  description                  = "HTTPS to interface endpoints"
}

# Clients -> S3 and DynamoDB gateway endpoints (prefix lists).
resource "aws_vpc_security_group_egress_rule" "clients_to_s3" {
  for_each = local.gateway_clients

  security_group_id = each.value
  prefix_list_id    = aws_vpc_endpoint.s3.prefix_list_id
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  description       = "HTTPS to S3 gateway endpoint"
}

resource "aws_vpc_security_group_egress_rule" "clients_to_dynamodb" {
  for_each = local.gateway_clients

  security_group_id = each.value
  prefix_list_id    = aws_vpc_endpoint.dynamodb.prefix_list_id
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  description       = "HTTPS to DynamoDB gateway endpoint"
}

# api and loader tasks -> Neptune (8182), and the matching ingress on the Neptune group.
resource "aws_vpc_security_group_egress_rule" "clients_to_neptune" {
  for_each = local.neptune_clients

  security_group_id            = each.value
  referenced_security_group_id = aws_security_group.neptune.id
  ip_protocol                  = "tcp"
  from_port                    = var.neptune_port
  to_port                      = var.neptune_port
  description                  = "Neptune from ${each.key} tasks"
}

resource "aws_vpc_security_group_ingress_rule" "neptune_from_clients" {
  for_each = local.neptune_clients

  security_group_id            = aws_security_group.neptune.id
  referenced_security_group_id = each.value
  ip_protocol                  = "tcp"
  from_port                    = var.neptune_port
  to_port                      = var.neptune_port
  description                  = "Neptune from ${each.key} tasks"
}

# Neptune -> S3 (bulk loader reads the staging prefix through the gateway endpoint).
resource "aws_vpc_security_group_egress_rule" "neptune_to_s3" {
  security_group_id = aws_security_group.neptune.id
  prefix_list_id    = aws_vpc_endpoint.s3.prefix_list_id
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  description       = "Neptune bulk loader to S3 gateway endpoint"
}

# ---- Ingress path: client -> internal ALB -> api tasks (each hop names the next security group).

resource "aws_vpc_security_group_ingress_rule" "alb_from_client" {
  security_group_id            = aws_security_group.alb.id
  referenced_security_group_id = aws_security_group.client.id
  ip_protocol                  = "tcp"
  from_port                    = var.alb_listener_port
  to_port                      = var.alb_listener_port
  description                  = "API listener from in-VPC clients"
}

resource "aws_vpc_security_group_egress_rule" "client_to_alb" {
  security_group_id            = aws_security_group.client.id
  referenced_security_group_id = aws_security_group.alb.id
  ip_protocol                  = "tcp"
  from_port                    = var.alb_listener_port
  to_port                      = var.alb_listener_port
  description                  = "API listener on the internal load balancer"
}

resource "aws_vpc_security_group_egress_rule" "alb_to_api" {
  security_group_id            = aws_security_group.alb.id
  referenced_security_group_id = aws_security_group.api.id
  ip_protocol                  = "tcp"
  from_port                    = var.api_port
  to_port                      = var.api_port
  description                  = "Forward to api tasks"
}

resource "aws_vpc_security_group_ingress_rule" "api_from_alb" {
  security_group_id            = aws_security_group.api.id
  referenced_security_group_id = aws_security_group.alb.id
  ip_protocol                  = "tcp"
  from_port                    = var.api_port
  to_port                      = var.api_port
  description                  = "Traffic from the internal load balancer"
}

# /metrics is scraped inside the VPC directly on the task (never through the ALB): the client
# group may reach the api tasks on the service port.
resource "aws_vpc_security_group_ingress_rule" "api_from_client" {
  security_group_id            = aws_security_group.api.id
  referenced_security_group_id = aws_security_group.client.id
  ip_protocol                  = "tcp"
  from_port                    = var.api_port
  to_port                      = var.api_port
  description                  = "Direct in-VPC access to the task port (metrics scrape, diagnostics)"
}

resource "aws_vpc_security_group_egress_rule" "client_to_api" {
  security_group_id            = aws_security_group.client.id
  referenced_security_group_id = aws_security_group.api.id
  ip_protocol                  = "tcp"
  from_port                    = var.api_port
  to_port                      = var.api_port
  description                  = "Direct in-VPC access to the api task port"
}

# ---- EMR security groups (private-subnet cluster layout from the EMR management guide).

locals {
  emr_pairs = {
    master_from_core = { sg = aws_security_group.emr_master.id, peer = aws_security_group.emr_core.id }
    master_from_self = { sg = aws_security_group.emr_master.id, peer = aws_security_group.emr_master.id }
    core_from_master = { sg = aws_security_group.emr_core.id, peer = aws_security_group.emr_master.id }
    core_from_self   = { sg = aws_security_group.emr_core.id, peer = aws_security_group.emr_core.id }
  }
}

# Cluster-internal traffic: all protocols between primary and core/task nodes.
resource "aws_vpc_security_group_ingress_rule" "emr_internal" {
  for_each = local.emr_pairs

  security_group_id            = each.value.sg
  referenced_security_group_id = each.value.peer
  ip_protocol                  = "-1"
  description                  = "EMR cluster-internal traffic (${each.key})"
}

resource "aws_vpc_security_group_egress_rule" "emr_internal" {
  for_each = local.emr_pairs

  security_group_id            = each.value.sg
  referenced_security_group_id = each.value.peer
  ip_protocol                  = "-1"
  description                  = "EMR cluster-internal traffic (${each.key})"
}

# Service access: the EMR service reaches the cluster on 8443 and the primary node calls back on 9443.
resource "aws_vpc_security_group_ingress_rule" "emr_nodes_from_service" {
  for_each = {
    master = aws_security_group.emr_master.id
    core   = aws_security_group.emr_core.id
  }

  security_group_id            = each.value
  referenced_security_group_id = aws_security_group.emr_service.id
  ip_protocol                  = "tcp"
  from_port                    = 8443
  to_port                      = 8443
  description                  = "EMR service access to ${each.key} nodes"
}

resource "aws_vpc_security_group_egress_rule" "emr_service_to_nodes" {
  for_each = {
    master = aws_security_group.emr_master.id
    core   = aws_security_group.emr_core.id
  }

  security_group_id            = aws_security_group.emr_service.id
  referenced_security_group_id = each.value
  ip_protocol                  = "tcp"
  from_port                    = 8443
  to_port                      = 8443
  description                  = "EMR service access to ${each.key} nodes"
}

resource "aws_vpc_security_group_ingress_rule" "emr_service_from_master" {
  security_group_id            = aws_security_group.emr_service.id
  referenced_security_group_id = aws_security_group.emr_master.id
  ip_protocol                  = "tcp"
  from_port                    = 9443
  to_port                      = 9443
  description                  = "EMR primary node to the service"
}

resource "aws_vpc_security_group_egress_rule" "emr_master_to_service" {
  security_group_id            = aws_security_group.emr_master.id
  referenced_security_group_id = aws_security_group.emr_service.id
  ip_protocol                  = "tcp"
  from_port                    = 9443
  to_port                      = 9443
  description                  = "EMR primary node to the service"
}

# ---------------------------------------------------------------------------------------------
# VPC endpoints.
# ---------------------------------------------------------------------------------------------

# Interface endpoints: any principal of THIS account may use them (an endpoint policy cannot name
# the roles of a stack that does not exist yet); principals of other accounts are denied by omission.
data "aws_iam_policy_document" "interface_endpoint" {
  #checkov:skip=CKV2_AWS_40: VPC endpoint policy, not an identity policy: it can only narrow what the callers IAM roles already allow, and it is limited to principals of this account by the aws:PrincipalAccount condition
  #checkov:skip=CKV_AWS_1: VPC endpoint policy limited to this account by condition; the roles carry the least-privilege actions
  #checkov:skip=CKV_AWS_49: VPC endpoint policy limited to this account by condition; per-service action lists would be a second source of truth beside the IAM roles
  statement {
    sid       = "ThisAccountOnly"
    effect    = "Allow"
    actions   = ["*"]
    resources = ["*"]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:PrincipalAccount"
      values   = [local.account_id]
    }
  }
}

# S3 gateway endpoint: this environment's buckets for principals of this account, plus read-only
# access to the AWS-owned buckets that Fargate image pulls and EMR package installs use.
data "aws_iam_policy_document" "s3_endpoint" {
  statement {
    sid    = "EnvironmentBuckets"
    effect = "Allow"
    actions = [
      "s3:GetObject",
      "s3:GetObjectVersion",
      "s3:PutObject",
      "s3:AbortMultipartUpload",
      "s3:ListMultipartUploadParts",
      "s3:ListBucket",
      "s3:ListBucketMultipartUploads",
      "s3:GetBucketLocation",
    ]
    resources = [
      "arn:${local.partition}:s3:::scholarchain-${var.environment}-*",
      "arn:${local.partition}:s3:::scholarchain-${var.environment}-*/*",
    ]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:PrincipalAccount"
      values   = [local.account_id]
    }
  }

  # Job output commit (copy then delete, _temporary/): DeleteObject on the job output prefixes
  # ONLY, the same prefixes as the EMR instance profile (12b review M4). Never raw, runs/,
  # semantic-context summaries, emr-code or any other prefix.
  statement {
    sid       = "DeleteJobOutputPrefixesOnly"
    effect    = "Allow"
    actions   = ["s3:DeleteObject"]
    resources = local.job_output_object_arns
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:PrincipalAccount"
      values   = [local.account_id]
    }
  }

  # ECR layer storage, Amazon Linux repositories and the EMR regional buckets (read only).
  statement {
    sid       = "AwsOwnedReadOnlyBuckets"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = concat(var.s3_aws_read_arns, var.emr8_service_endpoint ? var.s3_emr8_read_arns : []) # EMR8-SPECIFIC: the instance-data buckets
    principals {
      type        = "*"
      identifiers = ["*"]
    }
  }

  # EMR cluster logging writes to the AWS system-logs bucket (put only, no read or delete).
  statement {
    sid       = "AwsOwnedEmrSystemLogsPut"
    effect    = "Allow"
    actions   = ["s3:PutObject"]
    resources = var.s3_aws_write_arns
    principals {
      type        = "*"
      identifiers = ["*"]
    }
  }
}

data "aws_iam_policy_document" "dynamodb_endpoint" {
  statement {
    sid    = "EnvironmentTables"
    effect = "Allow"
    actions = [
      "dynamodb:GetItem",
      "dynamodb:Query",
      "dynamodb:PutItem",
      "dynamodb:UpdateItem",
      "dynamodb:TransactWriteItems",
      "dynamodb:TransactGetItems",
      "dynamodb:BatchGetItem",
      "dynamodb:DescribeTable",
    ]
    resources = ["arn:${local.partition}:dynamodb:${var.region}:${local.account_id}:table/scholarchain-${var.environment}-*"]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:PrincipalAccount"
      values   = [local.account_id]
    }
  }
}

resource "aws_vpc_endpoint" "s3" {
  vpc_id            = aws_vpc.this.id
  service_name      = "com.amazonaws.${var.region}.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.app.id, aws_route_table.data.id]
  policy            = data.aws_iam_policy_document.s3_endpoint.json

  tags = {
    Name = "${var.name_prefix}-s3"
  }
}

resource "aws_vpc_endpoint" "dynamodb" {
  vpc_id            = aws_vpc.this.id
  service_name      = "com.amazonaws.${var.region}.dynamodb"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.app.id, aws_route_table.data.id]
  policy            = data.aws_iam_policy_document.dynamodb_endpoint.json

  tags = {
    Name = "${var.name_prefix}-dynamodb"
  }
}

# Interface endpoints sit in the first var.endpoint_az_count application subnets (one AZ in dev,
# two in staging). Tasks in the other AZ reach them across the AZ boundary through private DNS.
resource "aws_vpc_endpoint" "interface" {
  for_each = local.interface_services

  vpc_id              = aws_vpc.this.id
  service_name        = "com.amazonaws.${var.region}.${each.value}"
  vpc_endpoint_type   = "Interface"
  subnet_ids          = slice(aws_subnet.app[*].id, 0, var.endpoint_az_count)
  security_group_ids  = [aws_security_group.endpoints.id]
  private_dns_enabled = true
  policy              = data.aws_iam_policy_document.interface_endpoint.json

  tags = {
    Name = "${var.name_prefix}-${each.value}"
  }
}

# ---------------------------------------------------------------------------------------------
# EMR8-SPECIFIC: EMR service endpoint for EMR 8.0.0+ / emr-spark-8.0.0+ private-subnet clusters.
# The service access security group is attached to this endpoint and must allow HTTPS (443) from the
# cluster instances (EMR management guide, "Amazon EMR-managed security group for service access
# (private subnets)" and "Amazon VPC options when you launch a cluster"). The 7.x 8443/9443 rules
# above stay (harmless on 8.x). The service name is aws.api.<region>.emr-service-cell01.
# Needed by cluster S (emr-spark-8.x) only. The endpoint, the 443 rules and the S3 gateway policy
# entries are VPC-level: cluster H (emr-7.x) runs in the same security groups and simply never uses
# them (Phase 15 D-03: per-cluster security groups would double the group and rule set for no gain,
# the clusters never run together). Deviation from "8.x pieces on S only", flagged for plan review.
# ---------------------------------------------------------------------------------------------

resource "aws_vpc_endpoint" "emr_service" {
  count = var.emr8_service_endpoint ? 1 : 0

  vpc_id              = aws_vpc.this.id
  service_name        = "aws.api.${var.region}.emr-service-cell01"
  vpc_endpoint_type   = "Interface"
  subnet_ids          = slice(aws_subnet.app[*].id, 0, var.endpoint_az_count)
  security_group_ids  = [aws_security_group.emr_service.id]
  private_dns_enabled = true
  policy              = data.aws_iam_policy_document.interface_endpoint.json

  tags = merge(local.emr_tag, {
    Name = "${var.name_prefix}-emr-service-cell01"
  })
}

# Least privilege (review 01 minor 6): the EMR management guide ("Amazon EMR-managed security group
# for service access (private subnets)") says the 443 ingress is "from the cluster instances" and
# lists the CIDR of the cluster's VPC as one way to write it. The only clients of this endpoint are
# the cluster instances, so the rule names their two security groups instead of the whole CIDR
# (same shape as the 7.x rules above). If the canary shows the cluster cannot reach the service,
# the documented fallback is the CIDR form (cidr_ipv4 = var.vpc_cidr).
resource "aws_vpc_security_group_ingress_rule" "emr_service_https_from_nodes" {
  for_each = var.emr8_service_endpoint ? {
    master = aws_security_group.emr_master.id
    core   = aws_security_group.emr_core.id
  } : {}

  security_group_id            = aws_security_group.emr_service.id
  referenced_security_group_id = each.value
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
  description                  = "EMR8: ${each.key} nodes to the EMR service endpoint"
}

resource "aws_vpc_security_group_egress_rule" "emr_nodes_to_service_https" {
  for_each = var.emr8_service_endpoint ? {
    master = aws_security_group.emr_master.id
    core   = aws_security_group.emr_core.id
  } : {}

  security_group_id            = each.value
  referenced_security_group_id = aws_security_group.emr_service.id
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
  description                  = "EMR8: ${each.key} nodes to the EMR service endpoint"
}
