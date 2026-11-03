# SQS embedding work queue and its dead-letter queue (contract section 4.4). Standard queues
# (the work key makes duplicates idempotent), SSE-KMS, TLS-only queue policy, visibility timeout
# 300 s, maxReceiveCount 3, message size capped at the 8 KiB ScholarChain bound. The DLQ is
# readable and is never purged by an agent.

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
  queue_name = "${var.name_prefix}-embedding-work"
}

resource "aws_sqs_queue" "dlq" {
  name                              = "${local.queue_name}-dlq"
  message_retention_seconds         = var.dlq_retention_seconds
  max_message_size                  = 8192
  kms_master_key_id                 = var.kms_key_arn
  kms_data_key_reuse_period_seconds = 300
}

resource "aws_sqs_queue" "work" {
  name                              = local.queue_name
  visibility_timeout_seconds        = var.visibility_timeout_seconds
  message_retention_seconds         = var.retention_seconds
  max_message_size                  = 8192
  kms_master_key_id                 = var.kms_key_arn
  kms_data_key_reuse_period_seconds = 300

  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.dlq.arn
    maxReceiveCount     = var.max_receive_count
  })
}

resource "aws_sqs_queue_redrive_allow_policy" "dlq" {
  queue_url = aws_sqs_queue.dlq.id

  redrive_allow_policy = jsonencode({
    redrivePermission = "byQueue"
    sourceQueueArns   = [aws_sqs_queue.work.arn]
  })
}

data "aws_iam_policy_document" "tls_only" {
  for_each = {
    work = aws_sqs_queue.work
    dlq  = aws_sqs_queue.dlq
  }

  statement {
    sid       = "DenyInsecureTransport"
    effect    = "Deny"
    actions   = ["sqs:*"]
    resources = [each.value.arn]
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

resource "aws_sqs_queue_policy" "tls_only" {
  for_each = {
    work = aws_sqs_queue.work
    dlq  = aws_sqs_queue.dlq
  }

  queue_url = each.value.id
  policy    = data.aws_iam_policy_document.tls_only[each.key].json
}
