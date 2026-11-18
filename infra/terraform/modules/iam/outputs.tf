output "execution_role_arn" {
  description = "ECS task execution role ARN."
  value       = aws_iam_role.execution.arn
}

output "api_task_role_arn" {
  description = "api task role ARN. Also the graph reader credential reference (tf:neptune_reader_role_arn)."
  value       = aws_iam_role.api.arn
}

output "worker_task_role_arn" {
  description = "embedding-worker task role ARN."
  value       = aws_iam_role.worker.arn
}

output "embedder_task_role_arn" {
  description = "embedder task role ARN."
  value       = aws_iam_role.embedder.arn
}

output "graph_loader_role_arn" {
  description = "Graph loader role ARN (tf:neptune_loader_role_arn; SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN)."
  value       = aws_iam_role.graph_loader.arn
}

output "run_loader_role_arn" {
  description = "Run and S3 loader role ARN."
  value       = aws_iam_role.run_loader.arn
}

output "vector_loader_role_arn" {
  description = "Vector loader role ARN."
  value       = aws_iam_role.vector_loader.arn
}

output "graph_count_role_arn" {
  description = "Graph count one-off task role ARN (read-only graph counts, PutObject on the restored-counts prefix)."
  value       = aws_iam_role.graph_count.arn
}

output "deploy_role_arn" {
  description = "Application deployment role ARN, or null when no trusted principal was given."
  value       = try(aws_iam_role.deploy[0].arn, null)
}

output "role_permissions_boundaries" {
  description = "permissions_boundary attribute of every IAM role of this module, by role (pinned by the terraform tests: all must equal the stack boundary)."
  value = merge(
    {
      execution     = aws_iam_role.execution.permissions_boundary
      api           = aws_iam_role.api.permissions_boundary
      worker        = aws_iam_role.worker.permissions_boundary
      embedder      = aws_iam_role.embedder.permissions_boundary
      graph_loader  = aws_iam_role.graph_loader.permissions_boundary
      run_loader    = aws_iam_role.run_loader.permissions_boundary
      vector_loader = aws_iam_role.vector_loader.permissions_boundary
      graph_count   = aws_iam_role.graph_count.permissions_boundary
    },
    { for r in aws_iam_role.deploy : "deploy" => r.permissions_boundary },
  )
}
