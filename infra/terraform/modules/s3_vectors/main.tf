# S3 Vectors: one vector bucket per environment and the five indexes per (environment, run scope).
# Indexes are created ONLY here (Phase 7 D-40); the loader and the reader only verify them
# (modules/storage/README.md "S3 Vectors indexes: the exact spec Terraform must create").
#
# Index dimension, distance metric and the non-filterable metadata keys are immutable once the
# index exists, so a change here is a replacement (new index), never an edit. Index mode
# (ENHANCED vs default) is not an argument of aws_s3vectors_index in the pinned provider
# (6.71.0), so it is not set here; see the report (open issue).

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
  vector_bucket_name = "${var.project}-${var.environment}-vectors-${data.aws_caller_identity.current.account_id}"

  index_types = toset(var.index_types)

  # Exactly these two keys are non-filterable (README: evidenceIds, textHash).
  non_filterable_keys = ["evidenceIds", "textHash"]
}

# prevent_destroy must be a literal: bucket and indexes exist as protected (staging) and
# unprotected (dev) variants chosen by var.protect_stateful (README, "Protected and unprotected
# variants").
resource "aws_s3vectors_vector_bucket" "protected" {
  count = var.protect_stateful ? 1 : 0

  vector_bucket_name = local.vector_bucket_name

  # Encryption cannot be changed after creation.
  encryption_configuration {
    sse_type    = "aws:kms"
    kms_key_arn = var.kms_key_arn
  }

  force_destroy = false

  lifecycle {
    prevent_destroy = true

    precondition {
      condition     = length(local.vector_bucket_name) >= 3 && length(local.vector_bucket_name) <= 63
      error_message = "The vector bucket name must be 3 to 63 characters."
    }
  }
}

resource "aws_s3vectors_vector_bucket" "unprotected" {
  count = var.protect_stateful ? 0 : 1

  vector_bucket_name = local.vector_bucket_name

  encryption_configuration {
    sse_type    = "aws:kms"
    kms_key_arn = var.kms_key_arn
  }

  force_destroy = false

  lifecycle {
    precondition {
      condition     = length(local.vector_bucket_name) >= 3 && length(local.vector_bucket_name) <= 63
      error_message = "The vector bucket name must be 3 to 63 characters."
    }
  }
}

locals {
  vector_bucket = one(concat(aws_s3vectors_vector_bucket.protected[*], aws_s3vectors_vector_bucket.unprotected[*]))

  # The claim read by VectorIndexGuard (README "Tags (the claim)").
  index_tags = {
    for t in local.index_types : t => {
      "scholarchain:claim-version" = "s3v-index-scope-v1"
      "scholarchain:environment"   = var.environment
      "scholarchain:run-scope"     = var.run_scope
      "scholarchain:index-type"    = t
    }
  }
}

resource "aws_s3vectors_index" "protected" {
  for_each = var.protect_stateful ? local.index_types : toset([])

  vector_bucket_name = local.vector_bucket.vector_bucket_name
  index_name         = "${each.value}-${var.environment}-${var.run_scope}"
  data_type          = "float32"
  dimension          = var.embedding_dimension
  distance_metric    = var.embedding_distance_metric

  metadata_configuration {
    non_filterable_metadata_keys = local.non_filterable_keys
  }

  tags = local.index_tags[each.value]

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_s3vectors_index" "unprotected" {
  for_each = var.protect_stateful ? toset([]) : local.index_types

  vector_bucket_name = local.vector_bucket.vector_bucket_name
  index_name         = "${each.value}-${var.environment}-${var.run_scope}"
  data_type          = "float32"
  dimension          = var.embedding_dimension
  distance_metric    = var.embedding_distance_metric

  metadata_configuration {
    non_filterable_metadata_keys = local.non_filterable_keys
  }

  tags = local.index_tags[each.value]
}

locals {
  index = merge(aws_s3vectors_index.protected, aws_s3vectors_index.unprotected)
}
