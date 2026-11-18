# Observability foundation: encrypted CloudWatch log groups for the services, loaders and the
# pipeline state machine, the KMS-encrypted alarm SNS topic (with optional e-mail subscriptions),
# and the dead-letter alarm. Dashboards and the wider alarm set live in modules/monitoring,
# which needs the load balancer, services and state machine to exist.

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
  services = toset(["api", "embedding-worker", "embedder", "loader"])
}

resource "aws_cloudwatch_log_group" "service" {
  #checkov:skip=CKV_AWS_338: retention is var.log_retention_days (30 by default) for cost in a course environment; raise it by variable for a longer-lived environment
  for_each = local.services

  name              = "/scholarchain/${var.environment}/${var.run_scope}/${each.value}"
  retention_in_days = var.log_retention_days
  kms_key_id        = var.kms_key_arn
}

# Step Functions delivers execution logs to a vended-logs name so that the account's resource
# policy size limit is not consumed by one policy statement per group.
resource "aws_cloudwatch_log_group" "pipeline" {
  #checkov:skip=CKV_AWS_338: retention is var.log_retention_days (30 by default) for cost in a course environment; raise it by variable for a longer-lived environment
  name              = "/aws/vendedlogs/states/${var.name_prefix}-pipeline"
  retention_in_days = var.log_retention_days
  kms_key_id        = var.kms_key_arn
}

# Alarm notifications. The topic is encrypted with the environment key (the key policy lets
# CloudWatch publish). The e-mail addresses are supplied at plan time outside source control.
resource "aws_sns_topic" "alarms" {
  name              = "${var.name_prefix}-alarms"
  kms_master_key_id = var.kms_key_arn
}

resource "aws_sns_topic_subscription" "email" {
  for_each = toset(var.alarm_emails)

  topic_arn = aws_sns_topic.alarms.arn
  protocol  = "email"
  endpoint  = each.value
}

locals {
  all_alarm_actions = concat([aws_sns_topic.alarms.arn], var.alarm_actions)
}

resource "aws_cloudwatch_metric_alarm" "dlq_not_empty" {
  alarm_name          = "${var.name_prefix}-embedding-dlq-not-empty"
  alarm_description   = "Embedding work was dead-lettered; inspect the DLQ (never purge it)."
  namespace           = "AWS/SQS"
  metric_name         = "ApproximateNumberOfMessagesVisible"
  statistic           = "Maximum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.all_alarm_actions

  dimensions = {
    QueueName = var.dlq_name
  }
}
