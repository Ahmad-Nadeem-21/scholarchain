output "cluster_name" {
  description = "ECS cluster name."
  value       = aws_ecs_cluster.this.name
}

output "cluster_arn" {
  description = "ECS cluster ARN."
  value       = aws_ecs_cluster.this.arn
}

output "api_service_name" {
  description = "api service name."
  value       = aws_ecs_service.api.name
}

output "worker_service_name" {
  description = "embedding-worker service name."
  value       = aws_ecs_service.worker.name
}

output "api_task_definition_arn" {
  description = "api task definition ARN."
  value       = aws_ecs_task_definition.api.arn
}

output "worker_task_definition_arn" {
  description = "embedding-worker task definition ARN."
  value       = aws_ecs_task_definition.worker.arn
}

output "loader_task_definition_arns" {
  description = "Loader task definition ARNs by loader (graph, run, vector), with revision."
  value       = { for k, t in aws_ecs_task_definition.loader : k => t.arn }
}

output "loader_task_definition_families" {
  description = "Loader task definition families by loader."
  value       = { for k, t in aws_ecs_task_definition.loader : k => t.family }
}

output "loader_entry_points" {
  description = "Container entry point of each loader task definition (java, JVM flags, -cp, main class). The command is supplied per run-task override."
  value       = { for k in sort(keys(local.loader_main_classes)) : k => concat(["java"], var.loader_jvm_flags, ["-cp", "/app/app.jar", local.loader_main_classes[k]]) if contains(keys(aws_ecs_task_definition.loader), k) }
}

output "loader_container_names" {
  description = "Loader container names by loader (the pipeline container overrides name them)."
  value       = { for k, t in aws_ecs_task_definition.loader : k => "${k}-loader" }
}

output "service_discovery_name" {
  description = "Internal DNS name of the api service."
  value       = "api.${aws_service_discovery_private_dns_namespace.this.name}"
}
