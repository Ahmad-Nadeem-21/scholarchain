output "log_group_names" {
  description = "Log group names by service."
  value       = { for k, g in aws_cloudwatch_log_group.service : k => g.name }
}

output "log_group_arns" {
  description = "Log group ARNs by service."
  value       = { for k, g in aws_cloudwatch_log_group.service : k => g.arn }
}

output "pipeline_log_group_arn" {
  description = "Log group ARN for the pipeline state machine."
  value       = aws_cloudwatch_log_group.pipeline.arn
}

output "alarm_topic_arn" {
  description = "Alarm SNS topic ARN."
  value       = aws_sns_topic.alarms.arn
}

output "alarm_actions" {
  description = "Alarm action ARNs used by every alarm (the topic plus any extra actions)."
  value       = local.all_alarm_actions
}
