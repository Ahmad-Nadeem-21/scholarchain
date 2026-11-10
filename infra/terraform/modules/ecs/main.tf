# ECS cluster, Fargate task definitions and services for `api` and `embedding-worker`
# (contract C-4: one consolidated api service, one worker; split later if scaling evidence
# requires it). One image, tagged with a Git SHA (var.image_tag), pulled from the immutable ECR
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

# Backlog-driven scaling on the visible message count of the work queue.
resource "aws_appautoscaling_policy" "worker_backlog" {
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
