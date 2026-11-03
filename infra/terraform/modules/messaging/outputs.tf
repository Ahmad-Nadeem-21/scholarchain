output "queue_url" {
  description = "Work queue URL (tf:embedding_queue_url)."
  value       = aws_sqs_queue.work.url
}

output "queue_arn" {
  description = "Work queue ARN (tf:embedding_queue_arn)."
  value       = aws_sqs_queue.work.arn
}

output "queue_name" {
  description = "Work queue name."
  value       = aws_sqs_queue.work.name
}

output "dlq_url" {
  description = "Dead-letter queue URL."
  value       = aws_sqs_queue.dlq.url
}

output "dlq_arn" {
  description = "Dead-letter queue ARN."
  value       = aws_sqs_queue.dlq.arn
}

output "dlq_name" {
  description = "Dead-letter queue name."
  value       = aws_sqs_queue.dlq.name
}
