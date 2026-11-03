# One customer-managed KMS key per environment (integration contract section 2.2, alias
# alias/scholarchain-<env>). It encrypts the S3 buckets, DynamoDB tables, the S3 vector bucket,
# SQS queues, the Neptune cluster, CloudWatch log groups and the Secrets Manager secret.
#
# Key policy: the account root delegates to IAM (the standard key-policy form, so the roles in
# the iam module carry the actual kms:Decrypt / GenerateDataKey grants), plus two service
# statements that cannot be expressed in IAM: the S3 Vectors indexing service principal
# (https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-data-encryption.html) and
# CloudWatch Logs for the log groups of this account.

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
data "aws_partition" "current" {}

data "aws_iam_policy_document" "key" {
  #checkov:skip=CKV_AWS_109: a KMS key policy is attached to one key: Resource * means that key, and the account-root delegation statement is the documented standard form
  #checkov:skip=CKV_AWS_111: a KMS key policy is attached to one key: Resource * means that key; service statements are limited by SourceAccount and encryption-context conditions
  #checkov:skip=CKV_AWS_356: a KMS key policy is attached to one key: Resource * means that key
  statement {
    sid       = "AccountRootDelegatesToIam"
    effect    = "Allow"
    actions   = ["kms:*"]
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = ["arn:${data.aws_partition.current.partition}:iam::${data.aws_caller_identity.current.account_id}:root"]
    }
  }

  statement {
    sid       = "S3VectorsIndexingService"
    effect    = "Allow"
    actions   = ["kms:Decrypt"]
    resources = ["*"]
    principals {
      type        = "Service"
      identifiers = ["indexing.s3vectors.amazonaws.com"]
    }
    condition {
      test     = "ArnLike"
      variable = "aws:SourceArn"
      values   = ["arn:${data.aws_partition.current.partition}:s3vectors:${var.region}:${data.aws_caller_identity.current.account_id}:bucket/*"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [data.aws_caller_identity.current.account_id]
    }
    condition {
      test     = "ForAnyValue:StringEquals"
      variable = "kms:EncryptionContextKeys"
      values   = ["aws:s3vectors:arn", "aws:s3vectors:resource-id"]
    }
  }

  # CloudWatch alarms publish to the KMS-encrypted alarm SNS topic
  # (https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/cloudwatch-and-sns-kms.html).
  statement {
    sid       = "CloudWatchAlarmsPublishToEncryptedTopic"
    effect    = "Allow"
    actions   = ["kms:Decrypt", "kms:GenerateDataKey*"]
    resources = ["*"]
    principals {
      type        = "Service"
      identifiers = ["cloudwatch.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [data.aws_caller_identity.current.account_id]
    }
  }

  statement {
    sid    = "CloudWatchLogsForThisAccount"
    effect = "Allow"
    actions = [
      "kms:Encrypt*",
      "kms:Decrypt*",
      "kms:ReEncrypt*",
      "kms:GenerateDataKey*",
      "kms:Describe*",
    ]
    resources = ["*"]
    principals {
      type        = "Service"
      identifiers = ["logs.${var.region}.amazonaws.com"]
    }
    condition {
      test     = "ArnLike"
      variable = "kms:EncryptionContext:aws:logs:arn"
      values   = ["arn:${data.aws_partition.current.partition}:logs:${var.region}:${data.aws_caller_identity.current.account_id}:log-group:*"]
    }
  }
}

# prevent_destroy must be a literal, so the key exists as two mutually exclusive resources chosen
# by var.protect_stateful (see infra/terraform/README.md, "Protected and unprotected variants").
# staging uses `protected`; dev uses `unprotected`. The tier of an environment never changes:
# switching it moves the resource to another address, which a plan shows as destroy plus create.
resource "aws_kms_key" "protected" {
  count = var.protect_stateful ? 1 : 0

  description             = "ScholarChain ${var.environment} data key (S3, DynamoDB, S3 Vectors, SQS, Neptune, logs, secret)"
  enable_key_rotation     = true
  deletion_window_in_days = var.deletion_window_days
  policy                  = data.aws_iam_policy_document.key.json

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_kms_key" "unprotected" {
  count = var.protect_stateful ? 0 : 1

  description             = "ScholarChain ${var.environment} data key (S3, DynamoDB, S3 Vectors, SQS, Neptune, logs, secret)"
  enable_key_rotation     = true
  deletion_window_in_days = var.deletion_window_days
  policy                  = data.aws_iam_policy_document.key.json
}

locals {
  key = one(concat(aws_kms_key.protected[*], aws_kms_key.unprotected[*]))
}

resource "aws_kms_alias" "env" {
  name          = "alias/${var.project}-${var.environment}"
  target_key_id = local.key.key_id
}
