# ECS cluster, Fargate task definitions and services for `api`, `embedding-worker` and (Phase 15)
# `embedder` (contract C-4: one consolidated api service, one worker; Phase 15 D-01 item 9 adds
# the embedder as a third independently scaling service). One image, tagged with a Git SHA (var.image_tag), pulled from the immutable ECR
# repository. Tasks run in the private application subnets with no public IP.
#
# Bounded capacity: desired counts default to 0 (no image exists before the first push), and the
# autoscaling maximums are variables with small defaults. Raising any maximum is a human gate
# (docs/agents.md escalation rule 6). desired_count is owned by autoscaling after creation.
#
# Internal service discovery: the api service registers in a private Cloud Map namespace and, when
# api_target_group_arn is set, behind the INTERNAL ALB target group (modules/alb). There is no
# public ingress. The three loader task definitions (graph, run, vector) are one-off Fargate
# tasks started by the bounded-pipeline state machine (modules/pipeline) or by the approved
# scripts; they have no service and cost nothing while they are not running.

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
  image = "${var.repository_url}:${var.image_tag}"

  api_env    = [for k in sort(keys(var.api_environment)) : { name = k, value = var.api_environment[k] }]
  worker_env = [for k in sort(keys(var.worker_environment)) : { name = k, value = var.worker_environment[k] }]
  loader_env = [for k in sort(keys(var.loader_environment)) : { name = k, value = var.loader_environment[k] }]

  # The stage timeout must exceed the long poll (wait x 1000 + 1000); the core default is 30000.
  embedder_environment_full = merge(var.embedder_environment, {
    SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS = tostring(max(30000, var.embedder_wait_seconds * 1000 + 5000))
  })
  embedder_env = [for k in sort(keys(local.embedder_environment_full)) : { name = k, value = local.embedder_environment_full[k] }]
  # The queue contract is passed explicitly so the startup check passes (values from the messaging
  # module through the stack, never literals here).
  embedder_args = concat([
    "--visibility-timeout-seconds", tostring(var.embedder_visibility_timeout_seconds),
    "--max-receive-count", tostring(var.embedder_max_receive_count),
    "--concurrency", tostring(var.embedder_concurrency),
    "--receive-batch", tostring(var.embedder_receive_batch),
    "--wait-seconds", tostring(var.embedder_wait_seconds),
    # Per-task Bedrock request budget (storage S7, D-07 item 14): 13/min x 4 tasks = 52 of the fixed 60 RPM Titan V2 quota.
    "--max-requests-per-minute", tostring(var.embedder_max_requests_per_minute),
  ], var.embedder_command == null ? [] : var.embedder_command)
  # The embedder runs from the same services image as the loaders, with the same entry-point
  # override (java, the image's JVM flags, -cp, the main class; build-engineer report 28).
  embedder_entry_point = concat(["java"], var.loader_jvm_flags, ["-cp", "/app/app.jar", var.embedder_main_class])

  # The loader entry points (modules/storage, package scholarchain.storage.cli, 13-S1). The image
  # ENTRYPOINT runs the services jar with -jar, so each loader task definition overrides the
  # entry point to put the jar on the class path and name the loader main class. The command is
  # supplied per run-task override (--output-root s3://<curated>/graph/env=<env>/scope=<scope>/run=<dir>).
  loader_main_classes = {
    graph  = "scholarchain.storage.cli.GraphLoaderMain"
    run    = "scholarchain.storage.cli.RunLoaderMain"
    vector = "scholarchain.storage.cli.VectorLoaderMain"
  }
}

resource "aws_ecs_cluster" "this" {
  #checkov:skip=CKV_AWS_65: Container Insights is var.container_insights (off by default) because it adds CloudWatch cost; ECS service metrics and the ALB metrics are on the dashboard
  name = var.cluster_name

  setting {
    name  = "containerInsights"
    value = var.container_insights ? "enabled" : "disabled"
  }

  # With Container Insights on, ECS writes to this group. It is created first, here, so that it has
  # a retention and Terraform (and the cleanup) owns and deletes it; otherwise ECS would create it
  # outside Terraform with no expiry (UNVERIFIED: that ECS writes to a group that already exists).
  depends_on = [aws_cloudwatch_log_group.container_insights]
}

resource "aws_cloudwatch_log_group" "container_insights" {
  #checkov:skip=CKV_AWS_158: written by ECS Container Insights through its service-linked role, which the environment key policy does not name; short retention instead (var.container_insights_log_retention_days)
  #checkov:skip=CKV_AWS_338: retention is var.container_insights_log_retention_days (7 by default), these are throwaway performance events of a short experiment session
  count = var.container_insights ? 1 : 0

  name              = "/aws/ecs/containerinsights/${var.cluster_name}/performance"
  retention_in_days = var.container_insights_log_retention_days
}

resource "aws_ecs_cluster_capacity_providers" "this" {
  cluster_name       = aws_ecs_cluster.this.name
  capacity_providers = ["FARGATE"]

  default_capacity_provider_strategy {
    capacity_provider = "FARGATE"
    weight            = 1
  }
}

resource "aws_service_discovery_private_dns_namespace" "this" {
  name        = "${var.cluster_name}.internal"
  description = "Internal service discovery for ${var.cluster_name}"
  vpc         = var.vpc_id
}

resource "aws_service_discovery_service" "api" {
  name = "api"

  dns_config {
    namespace_id   = aws_service_discovery_private_dns_namespace.this.id
    routing_policy = "MULTIVALUE"

    dns_records {
      ttl  = 10
      type = "A"
    }
  }

  # Provider 6.x does not read HealthCheckCustomConfig back into state (the API's FailureThreshold
  # is deprecated and always 1), so any configured block would force replacement on every plan.
  # The block is kept for create-time behaviour (ECS custom health status on a re-created service)
  # and ignored afterwards. Never remove ignore_changes while the api service is registered: a
  # forced DeleteService fails with ResourceInUse.
  health_check_custom_config {}

  lifecycle {
    ignore_changes = [health_check_custom_config]
  }
}

# ---------------------------------------------------------------------------------------------
# api
# ---------------------------------------------------------------------------------------------

resource "aws_ecs_task_definition" "api" {
  family                   = "${var.cluster_name}-api"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = var.api_cpu
  memory                   = var.api_memory
  execution_role_arn       = var.execution_role_arn
  task_role_arn            = var.api_task_role_arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = var.cpu_architecture
  }

  volume {
    name = "tmp"
  }

  container_definitions = jsonencode([
    merge(
      {
        name                   = "api"
        image                  = local.image
        essential              = true
        readonlyRootFilesystem = true
        portMappings = [
          {
            containerPort = var.http_port
            protocol      = "tcp"
          }
        ]
        environment = local.api_env
        mountPoints = [
          {
            sourceVolume  = "tmp"
            containerPath = "/tmp"
            readOnly      = false
          }
        ]
        logConfiguration = {
          logDriver = "awslogs"
          options = {
            "awslogs-group"         = var.log_group_names["api"]
            "awslogs-region"        = var.region
            "awslogs-stream-prefix" = "api"
          }
        }
      },
      var.api_command == null ? {} : { command = var.api_command }
    )
  ])
}

resource "aws_ecs_service" "api" {
  name            = "${var.cluster_name}-api"
  cluster         = aws_ecs_cluster.this.id
  task_definition = aws_ecs_task_definition.api.arn
  desired_count   = var.api_desired_count
  launch_type     = "FARGATE"

  platform_version                   = "LATEST"
  deployment_minimum_healthy_percent = 100
  deployment_maximum_percent         = 200
  enable_execute_command             = false
  propagate_tags                     = "SERVICE"

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  network_configuration {
    subnets          = var.app_subnet_ids
    security_groups  = [var.api_security_group_id]
    assign_public_ip = false
  }

  service_registries {
    registry_arn = aws_service_discovery_service.api.arn
  }

  # Register the tasks with the internal ALB target group (health check /readyz).
  dynamic "load_balancer" {
    for_each = var.api_target_group_arn == null ? [] : [var.api_target_group_arn]
    content {
      target_group_arn = load_balancer.value
      container_name   = "api"
      container_port   = var.http_port
    }
  }

  health_check_grace_period_seconds = var.api_target_group_arn == null ? null : var.api_health_check_grace_seconds

  lifecycle {
    ignore_changes = [desired_count]
  }

  depends_on = [aws_ecs_cluster_capacity_providers.this]
}

resource "aws_appautoscaling_target" "api" {
  service_namespace  = "ecs"
  scalable_dimension = "ecs:service:DesiredCount"
  resource_id        = "service/${aws_ecs_cluster.this.name}/${aws_ecs_service.api.name}"
  min_capacity       = var.api_min_tasks
  max_capacity       = var.api_max_tasks
}

resource "aws_appautoscaling_policy" "api_cpu" {
  name               = "${var.cluster_name}-api-cpu"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = aws_appautoscaling_target.api.service_namespace
  scalable_dimension = aws_appautoscaling_target.api.scalable_dimension
  resource_id        = aws_appautoscaling_target.api.resource_id

  target_tracking_scaling_policy_configuration {
    target_value       = 60
    scale_in_cooldown  = 300
    scale_out_cooldown = 60

    predefined_metric_specification {
      predefined_metric_type = "ECSServiceAverageCPUUtilization"
    }
  }
}

# ---------------------------------------------------------------------------------------------
# embedding-worker
# ---------------------------------------------------------------------------------------------

resource "aws_ecs_task_definition" "worker" {
  family                   = "${var.cluster_name}-embedding-worker"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = var.worker_cpu
  memory                   = var.worker_memory
  execution_role_arn       = var.execution_role_arn
  task_role_arn            = var.worker_task_role_arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = var.cpu_architecture
  }

  volume {
    name = "tmp"
  }

  container_definitions = jsonencode([
    merge(
      {
        name                   = "embedding-worker"
        image                  = local.image
        essential              = true
        readonlyRootFilesystem = true
        environment            = local.worker_env
        mountPoints = [
          {
            sourceVolume  = "tmp"
            containerPath = "/tmp"
            readOnly      = false
          }
        ]
        logConfiguration = {
          logDriver = "awslogs"
          options = {
            "awslogs-group"         = var.log_group_names["embedding-worker"]
            "awslogs-region"        = var.region
            "awslogs-stream-prefix" = "embedding-worker"
          }
        }
      },
      var.worker_command == null ? {} : { command = var.worker_command }
    )
  ])
}

resource "aws_ecs_service" "worker" {
  name            = "${var.cluster_name}-embedding-worker"
  cluster         = aws_ecs_cluster.this.id
  task_definition = aws_ecs_task_definition.worker.arn
  desired_count   = var.worker_desired_count
  launch_type     = "FARGATE"

  platform_version                   = "LATEST"
  deployment_minimum_healthy_percent = 100
  deployment_maximum_percent         = 200
  enable_execute_command             = false
  propagate_tags                     = "SERVICE"

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  network_configuration {
    subnets          = var.app_subnet_ids
    security_groups  = [var.worker_security_group_id]
    assign_public_ip = false
  }

  lifecycle {
    ignore_changes = [desired_count]
  }

  depends_on = [aws_ecs_cluster_capacity_providers.this]
}

resource "aws_appautoscaling_target" "worker" {
  service_namespace  = "ecs"
  scalable_dimension = "ecs:service:DesiredCount"
  resource_id        = "service/${aws_ecs_cluster.this.name}/${aws_ecs_service.worker.name}"
  min_capacity       = var.worker_min_tasks
  max_capacity       = var.worker_max_tasks
}

# Backlog-driven scaling on the visible message count of the work queue. dev switches it off
# (var.worker_backlog_scaling_enabled): the worker has no entry point of its own and the embedder
# service drains the queue.
resource "aws_appautoscaling_policy" "worker_backlog" {
  count = var.worker_backlog_scaling_enabled ? 1 : 0

  name               = "${var.cluster_name}-worker-backlog"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = aws_appautoscaling_target.worker.service_namespace
  scalable_dimension = aws_appautoscaling_target.worker.scalable_dimension
  resource_id        = aws_appautoscaling_target.worker.resource_id

  target_tracking_scaling_policy_configuration {
    target_value       = var.worker_backlog_target
    scale_in_cooldown  = 300
    scale_out_cooldown = 60

    customized_metric_specification {
      namespace   = "AWS/SQS"
      metric_name = "ApproximateNumberOfMessagesVisible"
      statistic   = "Average"

      dimensions {
        name  = "QueueName"
        value = var.queue_name
      }
    }
  }
}

# ---------------------------------------------------------------------------------------------
# embedder (Phase 15 D-01 item 9, D-03 change set 2): the third independently deployable runtime
# service. It drains the embedding work queue from the services image (entry point override like
# the loaders) and scales on backlog by STEP scaling, from 0 to var.embedder_max_tasks (4):
#
#   scale out   ApproximateNumberOfMessagesVisible >= 1 -> +1 task; >= 100 -> +2 tasks
#               (one alarm, threshold 1, two steps: [1,100) and [100,inf)); cooldown 60-120 s
#   scale in    visible + in-flight (NotVisible) < 1 for 5 consecutive minutes (metric math) ->
#               exact capacity 0; cooldown 300 s
#
# Application Auto Scaling re-runs a step policy every evaluation period while its alarm stays in
# ALARM, so a standing backlog keeps adding tasks, one cooldown apart, up to the maximum. The
# alarms act only on the scaling policies (no SNS action: scaling is not a notification).
# ---------------------------------------------------------------------------------------------

resource "aws_ecs_task_definition" "embedder" {
  family                   = "${var.cluster_name}-embedder"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = var.embedder_cpu
  memory                   = var.embedder_memory
  execution_role_arn       = var.execution_role_arn
  task_role_arn            = var.embedder_task_role_arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = var.cpu_architecture
  }

  volume {
    name = "tmp"
  }

  container_definitions = jsonencode([
    merge(
      {
        name                   = "embedder"
        image                  = local.image
        essential              = true
        readonlyRootFilesystem = true
        environment            = local.embedder_env
        entryPoint             = local.embedder_entry_point
        stopTimeout            = var.embedder_stop_timeout_seconds
        mountPoints = [
          {
            sourceVolume  = "tmp"
            containerPath = "/tmp"
            readOnly      = false
          }
        ]
        logConfiguration = {
          logDriver = "awslogs"
          options = {
            "awslogs-group"         = var.log_group_names["embedder"]
            "awslogs-region"        = var.region
            "awslogs-stream-prefix" = "embedder"
          }
        }
      },
      { command = local.embedder_args }
    )
  ])
}

resource "aws_ecs_service" "embedder" {
  name            = "${var.cluster_name}-embedder"
  cluster         = aws_ecs_cluster.this.id
  task_definition = aws_ecs_task_definition.embedder.arn
  desired_count   = var.embedder_desired_count
  launch_type     = "FARGATE"

  platform_version                   = "LATEST"
  deployment_minimum_healthy_percent = 100
  deployment_maximum_percent         = 200
  enable_execute_command             = false
  propagate_tags                     = "SERVICE"

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  network_configuration {
    subnets          = var.app_subnet_ids
    security_groups  = [var.embedder_security_group_id]
    assign_public_ip = false
  }

  lifecycle {
    ignore_changes = [desired_count]
  }

  depends_on = [aws_ecs_cluster_capacity_providers.this]
}

resource "aws_appautoscaling_target" "embedder" {
  service_namespace  = "ecs"
  scalable_dimension = "ecs:service:DesiredCount"
  resource_id        = "service/${aws_ecs_cluster.this.name}/${aws_ecs_service.embedder.name}"
  min_capacity       = var.embedder_min_tasks
  max_capacity       = var.embedder_max_tasks
}

resource "aws_appautoscaling_policy" "embedder_scale_out" {
  name               = "${var.cluster_name}-embedder-scale-out"
  policy_type        = "StepScaling"
  service_namespace  = aws_appautoscaling_target.embedder.service_namespace
  scalable_dimension = aws_appautoscaling_target.embedder.scalable_dimension
  resource_id        = aws_appautoscaling_target.embedder.resource_id

  step_scaling_policy_configuration {
    adjustment_type         = "ChangeInCapacity"
    cooldown                = var.embedder_scale_out_cooldown_seconds
    metric_aggregation_type = "Maximum"

    # Interval bounds are relative to the alarm threshold (var.embedder_scale_out_threshold):
    # [threshold, large backlog) adds one task, [large backlog, infinity) adds two.
    step_adjustment {
      metric_interval_lower_bound = "0"
      metric_interval_upper_bound = tostring(var.embedder_large_backlog - var.embedder_scale_out_threshold)
      scaling_adjustment          = 1
    }

    step_adjustment {
      metric_interval_lower_bound = tostring(var.embedder_large_backlog - var.embedder_scale_out_threshold)
      scaling_adjustment          = 2
    }
  }

  lifecycle {
    precondition {
      condition     = var.embedder_large_backlog > var.embedder_scale_out_threshold
      error_message = "embedder_large_backlog must be greater than embedder_scale_out_threshold."
    }
  }
}

resource "aws_cloudwatch_metric_alarm" "embedder_scale_out" {
  alarm_name          = "${var.cluster_name}-embedder-backlog-scale-out"
  alarm_description   = "Embedding work is waiting: the visible message count is at or above ${var.embedder_scale_out_threshold}. Triggers the embedder scale-out step policy (+1, or +2 at ${var.embedder_large_backlog} or more). No notification."
  namespace           = "AWS/SQS"
  metric_name         = "ApproximateNumberOfMessagesVisible"
  statistic           = "Maximum"
  period              = 60
  evaluation_periods  = 1
  threshold           = var.embedder_scale_out_threshold
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_appautoscaling_policy.embedder_scale_out.arn]
  dimensions          = { QueueName = var.queue_name }
}

resource "aws_appautoscaling_policy" "embedder_scale_in" {
  name               = "${var.cluster_name}-embedder-scale-in"
  policy_type        = "StepScaling"
  service_namespace  = aws_appautoscaling_target.embedder.service_namespace
  scalable_dimension = aws_appautoscaling_target.embedder.scalable_dimension
  resource_id        = aws_appautoscaling_target.embedder.resource_id

  step_scaling_policy_configuration {
    adjustment_type         = "ExactCapacity"
    cooldown                = var.embedder_scale_in_cooldown_seconds
    metric_aggregation_type = "Maximum"

    # The alarm is "idle count < 1" (threshold 1), so a breaching value of 0 is 1 below the
    # threshold: the single step covers every difference below 0.
    step_adjustment {
      metric_interval_upper_bound = "0"
      scaling_adjustment          = 0
    }
  }
}

# visible + in-flight < 1 means both are 0. Evaluated on 1-minute periods, all of the last
# var.embedder_idle_minutes datapoints must breach. Missing data does not breach: a queue that
# reports nothing never scales the service in (SQS reports zeros for a recently used queue).
resource "aws_cloudwatch_metric_alarm" "embedder_scale_in" {
  alarm_name          = "${var.cluster_name}-embedder-idle-scale-in"
  alarm_description   = "The embedding queue has had no visible and no in-flight message for ${var.embedder_idle_minutes} minutes. Triggers the embedder scale-in policy (exact capacity 0). No notification."
  evaluation_periods  = var.embedder_idle_minutes
  datapoints_to_alarm = var.embedder_idle_minutes
  threshold           = 1
  comparison_operator = "LessThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_appautoscaling_policy.embedder_scale_in.arn]

  metric_query {
    id          = "idle"
    expression  = "visible + inflight"
    label       = "visible plus in-flight messages"
    return_data = true
  }

  metric_query {
    id = "visible"
    metric {
      namespace   = "AWS/SQS"
      metric_name = "ApproximateNumberOfMessagesVisible"
      period      = 60
      stat        = "Maximum"
      dimensions  = { QueueName = var.queue_name }
    }
  }

  metric_query {
    id = "inflight"
    metric {
      namespace   = "AWS/SQS"
      metric_name = "ApproximateNumberOfMessagesNotVisible"
      period      = 60
      stat        = "Maximum"
      dimensions  = { QueueName = var.queue_name }
    }
  }
}

# ---------------------------------------------------------------------------------------------
# Loader task definitions (contract C-7: ECS one-off tasks, three roles). One image, one role per
# task definition. The entry point selects the loader main class (local.loader_main_classes); the
# container command comes from the pipeline input or the run-task override; var.loader_commands may
# set a default.
# ---------------------------------------------------------------------------------------------

resource "aws_ecs_task_definition" "loader" {
  for_each = var.loader_task_role_arns

  family                   = "${var.cluster_name}-${each.key}-loader"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = var.loader_cpu
  memory                   = var.loader_memory
  execution_role_arn       = var.execution_role_arn
  task_role_arn            = each.value

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = var.cpu_architecture
  }

  volume {
    name = "tmp"
  }

  container_definitions = jsonencode([
    merge(
      {
        name                   = "${each.key}-loader"
        image                  = local.image
        essential              = true
        readonlyRootFilesystem = true
        environment            = local.loader_env
        mountPoints = [
          {
            sourceVolume  = "tmp"
            containerPath = "/tmp"
            readOnly      = false
          }
        ]
        logConfiguration = {
          logDriver = "awslogs"
          options = {
            "awslogs-group"         = var.log_group_names["loader"]
            "awslogs-region"        = var.region
            "awslogs-stream-prefix" = "${each.key}-loader"
          }
        }
      },
      {
        entryPoint = concat(["java"], var.loader_jvm_flags, ["-cp", "/app/app.jar", local.loader_main_classes[each.key]])
      },
      lookup(var.loader_commands, each.key, null) == null ? {} : { command = var.loader_commands[each.key] }
    )
  ])
}

# ---------------------------------------------------------------------------------------------
# Enqueue task definition (Phase 15 D-03, storage report 37): EnqueueMain is a ONE-OFF task run by
# the human (aws ecs run-task) for experiment C. It runs under the EXISTING vector loader task role
# (SendMessage, vector reads, S3 reads: no IAM change) from the same services image, with the loader
# entry-point pattern. The command is supplied per run-task override:
#   --output-root s3://<curated>/graph/env=<env>/scope=<scope>/run=<run dir> --max-items <1..20000> [--ignore-stored]
# No service, no cost while it is not running.
# ---------------------------------------------------------------------------------------------

# ---------------------------------------------------------------------------------------------
# Graph count task definition (Phase 15 infra-a7, storage report 71): GraphCountMain is a ONE-OFF READ-ONLY task the
# S2 session runs after the Neptune restore (scripts/run-bounded-pipeline.sh count-restored-graph). Its own task role
# (modules/iam graph_count), the loader security group (Neptune admits it), and an environment of exactly six
# entries: no writer role, no bulk-load role. Command per run-task override:
#   --output s3://<curated>/graph/env=<env>/scope=<scope>/staging/restored-counts/<run id>.tsv
# The program's own budget is 1200 s in total by default (per query 120 s); the script allows the task 1800 s. Fargate
# has no task time limit of its own. No service, no cost while it is not running.
# ---------------------------------------------------------------------------------------------

locals {
  graph_count_env = [for k in sort(keys(var.graph_count_environment)) : { name = k, value = var.graph_count_environment[k] }]
}

resource "aws_ecs_task_definition" "graph_count" {
  count = var.graph_count_enabled ? 1 : 0

  family                   = "${var.cluster_name}-graph-count"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = var.loader_cpu
  memory                   = var.loader_memory
  execution_role_arn       = var.execution_role_arn
  task_role_arn            = var.graph_count_task_role_arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = var.cpu_architecture
  }

  volume {
    name = "tmp"
  }

  container_definitions = jsonencode([
    {
      name                   = "graph-count"
      image                  = local.image
      essential              = true
      readonlyRootFilesystem = true
      environment            = local.graph_count_env
      entryPoint             = concat(["java"], var.loader_jvm_flags, ["-cp", "/app/app.jar", "scholarchain.storage.cli.GraphCountMain"])
      mountPoints = [
        {
          sourceVolume  = "tmp"
          containerPath = "/tmp"
          readOnly      = false
        }
      ]
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = var.log_group_names["loader"]
          "awslogs-region"        = var.region
          "awslogs-stream-prefix" = "graph-count"
        }
      }
    }
  ])
}

resource "aws_ecs_task_definition" "enqueue" {
  count = contains(keys(var.loader_task_role_arns), "vector") ? 1 : 0

  family                   = "${var.cluster_name}-enqueue"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = var.loader_cpu
  memory                   = var.loader_memory
  execution_role_arn       = var.execution_role_arn
  task_role_arn            = var.loader_task_role_arns["vector"]

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = var.cpu_architecture
  }

  volume {
    name = "tmp"
  }

  container_definitions = jsonencode([
    {
      name                   = "enqueue"
      image                  = local.image
      essential              = true
      readonlyRootFilesystem = true
      environment            = local.loader_env
      entryPoint             = concat(["java"], var.loader_jvm_flags, ["-cp", "/app/app.jar", "scholarchain.storage.cli.EnqueueMain"])
      mountPoints = [
        {
          sourceVolume  = "tmp"
          containerPath = "/tmp"
          readOnly      = false
        }
      ]
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          "awslogs-group"         = var.log_group_names["loader"]
          "awslogs-region"        = var.region
          "awslogs-stream-prefix" = "enqueue"
        }
      }
    }
  ])
}
