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

output "visibility_timeout_seconds" {
  description = "Work queue visibility timeout in seconds (the embedder must be started with the same value)."
  value       = aws_sqs_queue.work.visibility_timeout_seconds
}

output "max_receive_count" {
  description = "Redrive maxReceiveCount of the work queue (the embedder must be started with the same value)."
  value       = var.max_receive_count
}
