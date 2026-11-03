# Data lake, integration contract section 3, Option A (C-1 approved): one raw bucket per
# environment (raw keys carry no scope), and one curated bucket plus one artifact bucket per
# (environment, run scope). The graph, rag and semantic-context areas are prefixes of the curated
# bucket; the report, log and run areas are prefixes of the artifact bucket (KeyLayout.scala).
#
# Every bucket: public access blocked (all four settings), bucket-owner-enforced ownership,
# SSE-KMS with the environment key and a bucket key, TLS-only bucket policy, lifecycle rules and
# prevent_destroy (staging variant). Versioning is on for curated and artifact (contract section 3.3), off for raw.
# Server access logging goes to the environment access-log bucket (modules/access_logs).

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
  account_id = data.aws_caller_identity.current.account_id

  buckets = {
    raw = {
      name       = "${var.project}-${var.environment}-raw-${local.account_id}"
      versioning = false
    }
    curated = {
      name       = "${var.project}-${var.environment}-${var.run_scope}-curated-${local.account_id}"
      versioning = true
    }
    artifact = {
      name       = "${var.project}-${var.environment}-${var.run_scope}-artifact-${local.account_id}"
      versioning = true
    }
  }

  versioned = { for k, v in local.buckets : k => v if v.versioning }
}

# prevent_destroy must be a literal, so each bucket exists in one of two mutually exclusive
# resources chosen by var.protect_stateful (README, "Protected and unprotected variants").
resource "aws_s3_bucket" "protected" {
  #checkov:skip=CKV2_AWS_62: no event-driven consumer of bucket events exists in the design (batch stages exchange data through S3 prefixes)
  #checkov:skip=CKV_AWS_144: single-Region course environment; cross-Region replication has no recovery requirement and doubles storage cost
  #checkov:skip=CKV2_AWS_6: public access block exists for every data-lake bucket (aws_s3_bucket_public_access_block.this, for_each over local.bucket); the checkov graph does not resolve the for_each link, and environments/*/tests/stateful_tier.tftest.hcl asserts three blocks
  #checkov:skip=CKV2_AWS_61: lifecycle configurations exist for raw, curated and artifact (aws_s3_bucket_lifecycle_configuration.*); the checkov graph does not resolve the link through local.bucket
  #checkov:skip=CKV_AWS_145: default encryption is SSE-KMS with the environment key (aws_s3_bucket_server_side_encryption_configuration.this, for_each over local.bucket); the checkov graph does not resolve the link
  #checkov:skip=CKV_AWS_18: server access logging is configured for every data-lake bucket (aws_s3_bucket_logging.this, for_each over local.bucket); the checkov graph does not resolve the link
  #checkov:skip=CKV_AWS_21: versioning is on for curated and artifact (aws_s3_bucket_versioning.this); the raw bucket is deliberately unversioned (contract 3.3: raw snapshots are immutable inputs)
  for_each = var.protect_stateful ? local.buckets : {}

  bucket = each.value.name

  # Buckets hold the only copy of raw snapshots, curated outputs and graded evidence.
  force_destroy = false

  lifecycle {
    prevent_destroy = true

    precondition {
      condition     = length(each.value.name) <= 63
      error_message = "Bucket name ${each.value.name} exceeds 63 characters."
    }
  }
}

resource "aws_s3_bucket" "unprotected" {
  #checkov:skip=CKV2_AWS_62: no event-driven consumer of bucket events exists in the design (batch stages exchange data through S3 prefixes)
  #checkov:skip=CKV_AWS_144: single-Region course environment; cross-Region replication has no recovery requirement and doubles storage cost
  #checkov:skip=CKV2_AWS_6: public access block exists for every data-lake bucket (aws_s3_bucket_public_access_block.this, for_each over local.bucket); the checkov graph does not resolve the for_each link, and environments/*/tests/stateful_tier.tftest.hcl asserts three blocks
  #checkov:skip=CKV2_AWS_61: lifecycle configurations exist for raw, curated and artifact (aws_s3_bucket_lifecycle_configuration.*); the checkov graph does not resolve the link through local.bucket
  #checkov:skip=CKV_AWS_145: default encryption is SSE-KMS with the environment key (aws_s3_bucket_server_side_encryption_configuration.this, for_each over local.bucket); the checkov graph does not resolve the link
  #checkov:skip=CKV_AWS_18: server access logging is configured for every data-lake bucket (aws_s3_bucket_logging.this, for_each over local.bucket); the checkov graph does not resolve the link
  #checkov:skip=CKV_AWS_21: versioning is on for curated and artifact (aws_s3_bucket_versioning.this); the raw bucket is deliberately unversioned (contract 3.3: raw snapshots are immutable inputs)
  for_each = var.protect_stateful ? {} : local.buckets

  bucket = each.value.name

  # Emptying a bucket before destroy is the cleanup script's explicit, confirmed step.
  force_destroy = false

  lifecycle {
    precondition {
      condition     = length(each.value.name) <= 63
      error_message = "Bucket name ${each.value.name} exceeds 63 characters."
    }
  }
}

locals {
  bucket = merge(aws_s3_bucket.protected, aws_s3_bucket.unprotected)
}

resource "aws_s3_bucket_public_access_block" "this" {
  for_each = local.bucket

  bucket                  = each.value.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "this" {
  for_each = local.bucket

  bucket = each.value.id

  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "this" {
  for_each = local.bucket

  bucket = each.value.id

  rule {
    bucket_key_enabled = true

    apply_server_side_encryption_by_default {
      sse_algorithm     = "aws:kms"
      kms_master_key_id = var.kms_key_arn
    }
  }
}

resource "aws_s3_bucket_versioning" "this" {
  for_each = { for k, v in local.bucket : k => v if contains(keys(local.versioned), k) }

  bucket = each.value.id

  versioning_configuration {
    status = "Enabled"
  }
}

data "aws_iam_policy_document" "tls_only" {
  for_each = local.bucket

  statement {
    sid       = "DenyInsecureTransport"
    effect    = "Deny"
    actions   = ["s3:*"]
    resources = [each.value.arn, "${each.value.arn}/*"]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "Bool"
      variable = "aws:SecureTransport"
      values   = ["false"]
    }
  }
}

resource "aws_s3_bucket_policy" "tls_only" {
  for_each = local.bucket

  bucket = each.value.id
  policy = data.aws_iam_policy_document.tls_only[each.key].json

  depends_on = [aws_s3_bucket_public_access_block.this]
}

# ---------------------------------------------------------------------------------------------
# Lifecycle rules. No rule expires current objects of raw, curated run outputs, reports, run
# records or evidence bundles: they are provenance and graded evidence.
# ---------------------------------------------------------------------------------------------

resource "aws_s3_bucket_lifecycle_configuration" "raw" {
  bucket = local.bucket["raw"].id

  rule {
    id     = "abort-incomplete-multipart"
    status = "Enabled"

    filter {}

    abort_incomplete_multipart_upload {
      days_after_initiation = var.multipart_abort_days
    }
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "curated" {
  bucket = local.bucket["curated"].id

  rule {
    id     = "abort-incomplete-multipart"
    status = "Enabled"

    filter {}

    abort_incomplete_multipart_upload {
      days_after_initiation = var.multipart_abort_days
    }
  }

  rule {
    id     = "expire-noncurrent-versions"
    status = "Enabled"

    filter {}

    noncurrent_version_expiration {
      noncurrent_days = var.noncurrent_version_days
    }
  }

  # Neptune bulk-load staging files are a disposable copy of graph/ outputs.
  rule {
    id     = "expire-neptune-staging"
    status = "Enabled"

    filter {
      prefix = "graph/env=${var.environment}/scope=${var.run_scope}/staging/"
    }

    expiration {
      days = var.staging_expiry_days
    }
  }

  depends_on = [aws_s3_bucket_versioning.this]
}

resource "aws_s3_bucket_lifecycle_configuration" "artifact" {
  bucket = local.bucket["artifact"].id

  rule {
    id     = "abort-incomplete-multipart"
    status = "Enabled"

    filter {}

    abort_incomplete_multipart_upload {
      days_after_initiation = var.multipart_abort_days
    }
  }

  rule {
    id     = "expire-noncurrent-versions"
    status = "Enabled"

    filter {}

    noncurrent_version_expiration {
      noncurrent_days = var.noncurrent_version_days
    }
  }

  rule {
    id     = "expire-operational-logs"
    status = "Enabled"

    filter {
      prefix = "logs/env=${var.environment}/scope=${var.run_scope}/"
    }

    expiration {
      days = var.log_expiry_days
    }
  }

  depends_on = [aws_s3_bucket_versioning.this]
}

# ---------------------------------------------------------------------------------------------
# Server access logging to the environment access-log bucket (SSE-S3 target; S3 server access
# logs cannot be delivered to a KMS-encrypted bucket).
# ---------------------------------------------------------------------------------------------

resource "aws_s3_bucket_logging" "this" {
  for_each = local.bucket

  bucket        = each.value.id
  target_bucket = var.access_log_bucket_name
  target_prefix = "s3/${each.value.id}/"
}
