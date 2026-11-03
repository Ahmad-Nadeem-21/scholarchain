# DynamoDB tables, integration contract section 4.1. Name: <prefix>-<env>-<scope>-<logical>.
# All keys are strings; no secondary indexes are coded; on-demand billing (bounded, bursty load,
# no capacity history); SSE with the environment KMS key.
#
# Durable tables are split into protected and unprotected variants (prevent_destroy must be a literal):
#   durable    run-ledger, entity-link-cache, artifact-registry, evidence-bundle (audit or only
#              runtime source): PITR on, prevent_destroy in staging only, no TTL
#   session    query-session (disposable working state): TTL on expiresAt, PITR off, destroyable

terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.71.0"
    }
  }
}

locals {
  table_prefix = "${var.table_prefix}-${var.environment}-${var.run_scope}"

  durable = {
    "run-ledger"        = { hash_key = "runId", range_key = "sk" }
    "entity-link-cache" = { hash_key = "entityId", range_key = "sk" }
    "artifact-registry" = { hash_key = "runId", range_key = "sk" }
    "evidence-bundle"   = { hash_key = "bundleId", range_key = "sk" }
  }
}

# prevent_destroy must be a literal, so the durable tables exist as two mutually exclusive
# resources chosen by var.protect_stateful (README, "Protected and unprotected variants").
resource "aws_dynamodb_table" "durable_protected" {
  for_each = var.protect_stateful ? local.durable : {}

  name         = "${local.table_prefix}-${each.key}"
  billing_mode = "PAY_PER_REQUEST"
  hash_key     = each.value.hash_key
  range_key    = each.value.range_key

  deletion_protection_enabled = var.deletion_protection

  attribute {
    name = each.value.hash_key
    type = "S"
  }

  attribute {
    name = each.value.range_key
    type = "S"
  }

  point_in_time_recovery {
    enabled = true
  }

  server_side_encryption {
    enabled     = true
    kms_key_arn = var.kms_key_arn
  }

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_dynamodb_table" "durable_unprotected" {
  for_each = var.protect_stateful ? {} : local.durable

  name         = "${local.table_prefix}-${each.key}"
  billing_mode = "PAY_PER_REQUEST"
  hash_key     = each.value.hash_key
  range_key    = each.value.range_key

  deletion_protection_enabled = var.deletion_protection

  attribute {
    name = each.value.hash_key
    type = "S"
  }

  attribute {
    name = each.value.range_key
    type = "S"
  }

  point_in_time_recovery {
    enabled = true
  }

  server_side_encryption {
    enabled     = true
    kms_key_arn = var.kms_key_arn
  }
}

locals {
  durable_tables = merge(aws_dynamodb_table.durable_protected, aws_dynamodb_table.durable_unprotected)
}

resource "aws_dynamodb_table" "session" {
  #checkov:skip=CKV_AWS_28: query-session is disposable working state with a TTL (contract 4.1); point-in-time recovery is on for the four durable tables
  name         = "${local.table_prefix}-query-session"
  billing_mode = "PAY_PER_REQUEST"
  hash_key     = "sessionId"
  range_key    = "sk"

  deletion_protection_enabled = var.deletion_protection

  attribute {
    name = "sessionId"
    type = "S"
  }

  attribute {
    name = "sk"
    type = "S"
  }

  # expiresAt is epoch seconds (QuerySession.scala).
  ttl {
    attribute_name = "expiresAt"
    enabled        = true
  }

  point_in_time_recovery {
    enabled = false
  }

  server_side_encryption {
    enabled     = true
    kms_key_arn = var.kms_key_arn
  }
}
