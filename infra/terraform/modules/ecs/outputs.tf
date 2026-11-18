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

output "embedder_service_name" {
  description = "embedder service name."
  value       = aws_ecs_service.embedder.name
}

output "embedder_task_definition_arn" {
  description = "embedder task definition ARN."
  value       = aws_ecs_task_definition.embedder.arn
}

output "embedder_entry_point" {
  description = "Container entry point of the embedder (java, JVM flags, -cp, main class)."
  value       = local.embedder_entry_point
}

output "embedder_scaling" {
  description = "Embedder scaling bounds and step policy parameters (pinned by the terraform tests)."
  value = {
    min_tasks              = aws_appautoscaling_target.embedder.min_capacity
    max_tasks              = aws_appautoscaling_target.embedder.max_capacity
    scale_out_alarm        = aws_cloudwatch_metric_alarm.embedder_scale_out.alarm_name
    scale_in_alarm         = aws_cloudwatch_metric_alarm.embedder_scale_in.alarm_name
    scale_out_cooldown_sec = aws_appautoscaling_policy.embedder_scale_out.step_scaling_policy_configuration[0].cooldown
    scale_in_cooldown_sec  = aws_appautoscaling_policy.embedder_scale_in.step_scaling_policy_configuration[0].cooldown
    # The container arguments (queue contract, concurrency, request budget): shown in the dev root output so the
    # plan reviewer and the tests see --max-receive-count and --max-requests-per-minute without opening the task definition.
    command = local.embedder_args
  }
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

output "enqueue_task_definition_family" {
  description = "Family of the one-off EnqueueMain task (runs under the vector loader task role); null when no vector loader role was given. Run with aws ecs run-task and a command override."
  value       = try(aws_ecs_task_definition.enqueue[0].family, null)
}

output "enqueue_task_definition_arn" {
  description = "ARN (with revision) of the one-off EnqueueMain task definition, or null."
  value       = try(aws_ecs_task_definition.enqueue[0].arn, null)
}

output "graph_count_task_definition_family" {
  description = "Family of the one-off GraphCountMain task, or null when no graph count role was given."
  value       = try(aws_ecs_task_definition.graph_count[0].family, null)
}

output "graph_count_container_name" {
  description = "Container name of the GraphCountMain task."
  value       = length(aws_ecs_task_definition.graph_count) == 1 ? "graph-count" : null
}

output "graph_count_environment" {
  description = "The environment entries of the GraphCountMain container (pinned by the terraform tests)."
  value       = var.graph_count_environment
}

output "enqueue_container_name" {
  description = "Container name of the EnqueueMain task (the run-task command override names it)."
  value       = length(aws_ecs_task_definition.enqueue) == 1 ? "enqueue" : null
}
