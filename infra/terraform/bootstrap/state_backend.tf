# Terraform state backend for this environment: the state bucket and its own customer-managed KMS
# key (phase-13 D-02 item 14, D-03 item 6). Created by the human's bootstrap apply, in the bootstrap
# state, which a stack cleanup never touches.
#
# One bucket and one key PER ENVIRONMENT (not one shared bucket): the dev and staging bootstraps are
# separate states, so a shared key policy would need cross-state wiring (and KMS refuses key
# policies that name roles which do not exist yet). Staging is never applied in this account, so
# its bucket and key are only created if the human ever bootstraps staging.
#
# Layout of the bucket:
#   <env>/terraform.tfstate            the stack state (S3 backend key, native lock <key>.tflock)
#   bootstrap/<env>/terraform.tfstate  this bootstrap's own state after `init -migrate-state`
# Only the tf-apply, tf-cleanup and tf-plan roles write the stack key or its lock object, and
# only ops-read reads the stack key: see the policies in main.tf (exact keys, no prefix wildcard).
# Nothing in the stack (task roles, loaders, EMR) can reach the bucket: the permissions boundary
# denies s3:* on it.
#
# Protection: prevent_destroy on the bucket and the key; no lifecycle expiry; the key carries the
# tag Environment=shared so that no tag-scoped (Environment=<env>) grant of the stack roles,
# including the cleanup role's ScheduleKeyDeletion, can ever match it (closes residual R3 of
# review-4, whose open action was tagging the human-created key).

locals {
  # The tag value that no environment grant matches (the stack grants match dev or staging).
  state_key_tag   = "shared"
  arn_state_alias = "arn:${local.partition}:kms:${var.region}:${local.account_id}:alias/scholarchain-tfstate-${local.env}"

  # The four Terraform identities by name (constructed, so tests read exact principals). The key
  # policy is applied after the roles exist (depends_on below): KMS rejects unknown principals.
  state_writer_role_arns = [
    "arn:${local.partition}:iam::${local.account_id}:role/${local.prefix}-tf-apply",
    "arn:${local.partition}:iam::${local.account_id}:role/${local.prefix}-tf-cleanup",
    "arn:${local.partition}:iam::${local.account_id}:role/${local.prefix}-tf-plan",
  ]
  state_reader_role_arns = [
    "arn:${local.partition}:iam::${local.account_id}:role/${local.prefix}-ops-read",
  ]
  state_s3_service = "s3.${var.region}.amazonaws.com"

  # Key policy: the account administration statement (the standard form: the human's administrator
  # works through IAM, and so does break-glass recovery) plus exactly what the four roles need to
  # read and write the state objects through S3 SSE-KMS.
  #   tf-apply, tf-cleanup  Decrypt + GenerateDataKey (read and write the state, write the lock)
  #   tf-plan               Decrypt + GenerateDataKey (reads state, writes the lock object only)
  #   ops-read              Decrypt only (reads the state object)
  # DescribeKey (metadata, no data access) for all four.
  state_key_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid       = "AccountAdministration"
        Effect    = "Allow"
        Principal = { AWS = "arn:${local.partition}:iam::${local.account_id}:root" }
        Action    = "kms:*"
        Resource  = "*"
      },
      {
        Sid       = "StateWritersUseTheKeyThroughS3"
        Effect    = "Allow"
        Principal = { AWS = local.state_writer_role_arns }
        Action    = ["kms:Decrypt", "kms:GenerateDataKey"]
        Resource  = "*"
        Condition = {
          StringEquals = {
            "kms:ViaService"    = local.state_s3_service
            "kms:CallerAccount" = local.account_id
          }
        }
      },
      {
        Sid       = "StateReadersUseTheKeyThroughS3"
        Effect    = "Allow"
        Principal = { AWS = local.state_reader_role_arns }
        Action    = ["kms:Decrypt"]
        Resource  = "*"
        Condition = {
          StringEquals = {
            "kms:ViaService"    = local.state_s3_service
            "kms:CallerAccount" = local.account_id
          }
        }
      },
      {
        Sid       = "TerraformRolesDescribeTheKey"
        Effect    = "Allow"
        Principal = { AWS = concat(local.state_writer_role_arns, local.state_reader_role_arns) }
        Action    = ["kms:DescribeKey"]
        Resource  = "*"
      },
    ]
  })

  # Bucket policy: TLS 1.2 or later only. (Encryption: the bucket default is SSE-KMS with the key
  # above; access is through the identity policies of the four roles and the human's administrator.)
  state_bucket_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid       = "DenyInsecureTransport"
        Effect    = "Deny"
        Principal = "*"
        Action    = "s3:*"
        Resource  = [local.arn_state_bucket, "${local.arn_state_bucket}/*"]
        Condition = { Bool = { "aws:SecureTransport" = "false" } }
      },
      {
        Sid       = "DenyTlsBelow12"
        Effect    = "Deny"
        Principal = "*"
        Action    = "s3:*"
        Resource  = [local.arn_state_bucket, "${local.arn_state_bucket}/*"]
        Condition = { NumericLessThan = { "s3:TlsVersion" = "1.2" } }
      },
    ]
  })
}

resource "aws_kms_key" "state" {
  #checkov:skip=CKV_AWS_109: a KMS key policy is attached to one key: Resource * means that key, and the account-root statement is the documented standard form
  #checkov:skip=CKV_AWS_111: a KMS key policy is attached to one key: Resource * means that key; the role statements are limited by kms:ViaService and kms:CallerAccount
  #checkov:skip=CKV_AWS_356: a KMS key policy is attached to one key: Resource * means that key
  description             = "ScholarChain ${local.env} Terraform state key (state bucket ${var.state_bucket_name}); shared tag so no environment grant reaches it"
  enable_key_rotation     = true
  deletion_window_in_days = 30
  policy                  = local.state_key_policy

  tags = {
    Environment = local.state_key_tag
  }

  lifecycle {
    prevent_destroy = true
  }

  # KMS refuses a key policy that names a role which does not exist yet.
  depends_on = [
    aws_iam_role.apply,
    aws_iam_role.cleanup,
    aws_iam_role.plan,
    aws_iam_role.ops_read,
  ]
}

resource "aws_kms_alias" "state" {
  name          = "alias/scholarchain-tfstate-${local.env}"
  target_key_id = aws_kms_key.state.key_id
}

resource "aws_s3_bucket" "state" {
  #checkov:skip=CKV_AWS_18: the state bucket is written only by the four Terraform identities; object-level access is in CloudTrail, and a log bucket would be one more stateful resource that a cleanup could confuse with the stack's
  #checkov:skip=CKV2_AWS_62: no event-driven consumer of state bucket events exists
  #checkov:skip=CKV_AWS_144: single-Region course environment; the bucket is versioned and cross-Region replication has no recovery requirement
  bucket = var.state_bucket_name

  tags = {
    Environment = local.state_key_tag
  }

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_s3_bucket_versioning" "state" {
  bucket = aws_s3_bucket.state.id

  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_public_access_block" "state" {
  bucket = aws_s3_bucket.state.id

  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "state" {
  bucket = aws_s3_bucket.state.id

  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "state" {
  bucket = aws_s3_bucket.state.id

  rule {
    bucket_key_enabled = true

    apply_server_side_encryption_by_default {
      sse_algorithm     = "aws:kms"
      kms_master_key_id = aws_kms_key.state.arn
    }
  }
}

# No expiry of any kind: state and its versions are kept. The only rule aborts abandoned multipart
# uploads (an incomplete upload is not state).
resource "aws_s3_bucket_lifecycle_configuration" "state" {
  bucket = aws_s3_bucket.state.id

  rule {
    id     = "abort-incomplete-multipart-uploads"
    status = "Enabled"

    filter {}

    abort_incomplete_multipart_upload {
      days_after_initiation = 7
    }
  }

  depends_on = [aws_s3_bucket_versioning.state]
}

resource "aws_s3_bucket_policy" "state" {
  bucket = aws_s3_bucket.state.id
  policy = local.state_bucket_policy

  depends_on = [aws_s3_bucket_public_access_block.state]
}
