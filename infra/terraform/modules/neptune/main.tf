# Neptune Serverless, one cluster per (environment, run scope) (contract section 4.2, C-5).
#
# IAM database authentication is on and there is no master password anywhere: Neptune data access
# is by IAM only (runtime readers hold neptune-db:ReadDataViaQuery only; the loader roles are in
# the iam module). The cluster is in the private data subnets and its security group admits only
# the api and loader task groups. Capacity is bounded by var.max_ncu (default well below the
# service maximum of 128 NCU).
#
# Cost: Neptune Serverless bills per NCU-hour while an instance exists, with a minimum of
# var.min_ncu (1.0 NCU; the service minimum). This is the main reason teardown after every AWS
# session is mandatory (Phase 10 D-02 C-11).

terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.71.0"
    }
  }
}

data "aws_caller_identity" "current" {}

locals {
  cluster_identifier = "${var.name_prefix}-graph"
  staging_prefix     = "graph/env=${var.environment}/scope=${var.run_scope}/staging"

  # The parameter group family is the first two parts of the engine version (neptune<major>.<minor>).
  # Deriving it makes a family/version mismatch impossible (the first smoke apply failed with
  # InvalidParameterCombination: a neptune1.3 group with a 1.4.x engine; phase-14 D-10).
  parameter_group_family = "neptune${join(".", slice(split(".", var.engine_version), 0, 2))}"
}

resource "aws_neptune_subnet_group" "this" {
  name        = "${local.cluster_identifier}-subnets"
  description = "Private data subnets for ${local.cluster_identifier}"
  subnet_ids  = var.data_subnet_ids
}

# The family follows the engine line: neptune1.3 for 1.3.x, neptune1.4 for 1.4.x
# (https://docs.aws.amazon.com/neptune/latest/userguide/parameter-groups.html; the 1.4.x release
# notes still mention neptune1.3, and the first smoke apply showed the service rejects that
# combination). The family is part of the NAME, so a family change creates a differently named
# group first (create_before_destroy) and deletes the old one after the cluster has switched:
# there is never a name collision, and a group in use is never deleted.
resource "aws_neptune_cluster_parameter_group" "this" {
  name        = "${local.cluster_identifier}-params-${replace(local.parameter_group_family, ".", "-")}"
  family      = local.parameter_group_family
  description = "Audit logging and a bounded query timeout for ${local.cluster_identifier}"

  lifecycle {
    create_before_destroy = true
  }

  parameter {
    name  = "neptune_enable_audit_log"
    value = "1"
  }

  parameter {
    name  = "neptune_query_timeout"
    value = tostring(var.query_timeout_ms)
  }
}

# Service role the cluster assumes for the bulk loader (read-only on the staging prefix).
data "aws_iam_policy_document" "bulk_load_assume" {
  statement {
    sid     = "NeptuneAssume"
    effect  = "Allow"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["rds.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [data.aws_caller_identity.current.account_id]
    }
  }
}

data "aws_iam_policy_document" "bulk_load" {
  statement {
    sid       = "ReadStagingObjects"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["${var.curated_bucket_arn}/${local.staging_prefix}/*"]
  }

  statement {
    sid       = "ListStagingPrefix"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [var.curated_bucket_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["${local.staging_prefix}/*", local.staging_prefix]
    }
  }

  statement {
    sid       = "DecryptStagingObjects"
    effect    = "Allow"
    actions   = ["kms:Decrypt"]
    resources = [var.kms_key_arn]
  }
}

resource "aws_iam_role" "bulk_load" {
  name                 = "${local.cluster_identifier}-bulk-load"
  description          = "Neptune bulk loader: read-only access to the staging prefix (contract 7.3)"
  assume_role_policy   = data.aws_iam_policy_document.bulk_load_assume.json
  permissions_boundary = var.permissions_boundary_arn
}

resource "aws_iam_role_policy" "bulk_load" {
  name   = "read-staging-prefix"
  role   = aws_iam_role.bulk_load.id
  policy = data.aws_iam_policy_document.bulk_load.json
}

resource "aws_neptune_cluster" "this" {
  #checkov:skip=CKV2_AWS_58: deletion protection is var.deletion_protection: true in staging, false in dev by decision (phase-11 D-02 item 4) so session teardown can remove the cluster; a final snapshot is taken in staging only (phase-11 D-04 m5)
  cluster_identifier = local.cluster_identifier
  engine             = "neptune"
  engine_version     = var.engine_version

  neptune_subnet_group_name            = aws_neptune_subnet_group.this.name
  neptune_cluster_parameter_group_name = aws_neptune_cluster_parameter_group.this.name
  vpc_security_group_ids               = [var.security_group_id]

  port                                = var.port
  iam_database_authentication_enabled = true
  iam_roles                           = [aws_iam_role.bulk_load.arn]

  storage_encrypted = true
  kms_key_arn       = var.kms_key_arn

  # Phase 15 D-08 item 1: S2 restores the graph from the final snapshot that S1's teardown kept
  # (null = a new empty cluster, the default). The snapshot must be encrypted with kms_key_arn
  # (the same environment key, which must not be in a deletion window) and its engine version must be
  # at most var.engine_version. Only used at creation: set it in the plan that CREATES the cluster
  # and keep the same value for the life of that cluster (UNVERIFIED: that the provider ignores a
  # later change; read the plan before any apply that touches it).
  snapshot_identifier = var.snapshot_identifier

  backup_retention_period = var.backup_retention_days
  copy_tags_to_snapshot   = true
  deletion_protection     = var.deletion_protection
  # dev skips the final snapshot (phase-11 D-04 m5): a snapshot is never deleted by teardown and
  # would bill storage after every session. staging keeps one. When it is kept, the identifier is
  # fixed at creation (ignore_changes below) and unique per creation, so repeated teardowns do not
  # collide.
  skip_final_snapshot            = var.skip_final_snapshot
  final_snapshot_identifier      = var.skip_final_snapshot ? null : "${local.cluster_identifier}-final-${formatdate("YYYYMMDDhhmmss", timestamp())}"
  enable_cloudwatch_logs_exports = ["audit"]
  apply_immediately              = false

  serverless_v2_scaling_configuration {
    min_capacity = var.min_ncu
    max_capacity = var.max_ncu
  }

  lifecycle {
    ignore_changes = [final_snapshot_identifier]

    precondition {
      condition     = var.max_ncu >= var.min_ncu
      error_message = "max_ncu must be at least min_ncu."
    }
  }
}

resource "aws_neptune_cluster_instance" "writer" {
  identifier         = "${local.cluster_identifier}-1"
  cluster_identifier = aws_neptune_cluster.this.id
  engine             = "neptune"
  instance_class     = "db.serverless"
  apply_immediately  = false
}
